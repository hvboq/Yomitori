package eu.kanade.tachiyomi

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.backup.ExternalBackupUriPolicy
import eu.kanade.tachiyomi.data.backup.SourcePreferenceBackupPolicy
import eu.kanade.tachiyomi.data.backup.TranslationCredentialBackupPolicy
import eu.kanade.tachiyomi.data.backup.create.creators.PreferenceBackupCreator
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSourcePreferences
import eu.kanade.tachiyomi.data.backup.models.BooleanPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.PreferenceRestorer
import eu.kanade.tachiyomi.data.database.models.Track
import eu.kanade.tachiyomi.data.track.Tracker
import eu.kanade.tachiyomi.data.track.kavita.Kavita
import eu.kanade.tachiyomi.data.track.kavita.KavitaApi
import eu.kanade.tachiyomi.data.track.kavita.KavitaInterceptor
import eu.kanade.tachiyomi.data.track.kavita.OAuth
import eu.kanade.tachiyomi.data.track.komga.KomgaApi
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.util.system.isAllowedShareStreamUri
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.StringCrypto
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class SecurityFollowupBackupTrackerShareTest {

    private class MutableStore : PreferenceStore by InMemoryPreferenceStore() {
        private val strings = mutableMapOf<String, Preference<String>>()
        private val booleans = mutableMapOf<String, Preference<Boolean>>()
        private val ints = mutableMapOf<String, Preference<Int>>()
        private val longs = mutableMapOf<String, Preference<Long>>()
        private val floats = mutableMapOf<String, Preference<Float>>()
        private val stringSets = mutableMapOf<String, Preference<Set<String>>>()

        override fun getString(key: String, defaultValue: String): Preference<String> =
            strings.getOrPut(key) { InMemoryPreferenceStore.InMemoryPreference(key, null, defaultValue) }

        override fun getBoolean(key: String, defaultValue: Boolean): Preference<Boolean> =
            booleans.getOrPut(key) { InMemoryPreferenceStore.InMemoryPreference(key, null, defaultValue) }

        override fun getInt(key: String, defaultValue: Int): Preference<Int> =
            ints.getOrPut(key) { InMemoryPreferenceStore.InMemoryPreference(key, null, defaultValue) }

        override fun getLong(key: String, defaultValue: Long): Preference<Long> =
            longs.getOrPut(key) { InMemoryPreferenceStore.InMemoryPreference(key, null, defaultValue) }

        override fun getFloat(key: String, defaultValue: Float): Preference<Float> =
            floats.getOrPut(key) { InMemoryPreferenceStore.InMemoryPreference(key, null, defaultValue) }

        override fun getStringSet(key: String, defaultValue: Set<String>): Preference<Set<String>> =
            stringSets.getOrPut(key) { InMemoryPreferenceStore.InMemoryPreference(key, null, defaultValue) }

        override fun getAll(): Map<String, *> = buildMap {
            strings.filterValues { it.isSet() }.forEach { (k, v) -> put(k, v.get()) }
            booleans.filterValues { it.isSet() }.forEach { (k, v) -> put(k, v.get()) }
            ints.filterValues { it.isSet() }.forEach { (k, v) -> put(k, v.get()) }
            longs.filterValues { it.isSet() }.forEach { (k, v) -> put(k, v.get()) }
            floats.filterValues { it.isSet() }.forEach { (k, v) -> put(k, v.get()) }
            stringSets.filterValues { it.isSet() }.forEach { (k, v) -> put(k, v.get()) }
        }
    }

    @Test
    fun `PreferenceRestorer skips translation toggles and extension_installer by default`(): Unit = runTest {
        val store = MutableStore()
        store.getBoolean("translation_enabled").set(false)
        store.getBoolean("translation_live").set(false)
        store.getString("extension_installer").set("PACKAGEINSTALLER")
        store.getString("translation_api_base").set("https://trusted.invalid/v1")

        val restorer = PreferenceRestorer(
            context = mockk(relaxed = true),
            getCategories = mockk(relaxed = true),
            preferenceStore = store,
            sourcePreferenceStoreResolver = { error("unused") },
            onAppPreferencesRestored = {},
        )

        val backup = listOf(
            BackupPreference("translation_enabled", BooleanPreferenceValue(true)),
            BackupPreference("translation_live", BooleanPreferenceValue(true)),
            BackupPreference("extension_installer", StringPreferenceValue("LEGACY")),
            BackupPreference("translation_model", StringPreferenceValue("restored-model")),
        )

        restorer.restoreApp(backup, backupCategories = null, includePrivatePreferences = false)
        store.getBoolean("translation_enabled").get() shouldBe false
        store.getBoolean("translation_live").get() shouldBe false
        store.getString("extension_installer").get() shouldBe "PACKAGEINSTALLER"
        store.getString("translation_model").get() shouldBe "restored-model"

        restorer.restoreApp(backup, backupCategories = null, includePrivatePreferences = true)
        store.getBoolean("translation_enabled").get() shouldBe true
        store.getBoolean("translation_live").get() shouldBe true
        store.getString("extension_installer").get() shouldBe "LEGACY"
    }

    @Test
    fun `TranslationCredentialBackupPolicy excludes encrypted tracker keys and resets toggles on endpoint change`() {
        TranslationCredentialBackupPolicy.isCredential("translation_api_key") shouldBe true
        TranslationCredentialBackupPolicy.isCredential("translation_api_key_enc") shouldBe true
        TranslationCredentialBackupPolicy.isCredential("translation_api_key_enc__custom") shouldBe true
        TranslationCredentialBackupPolicy.isCredential("__PRIVATE_track_token_enc_1") shouldBe true
        TranslationCredentialBackupPolicy.isCredential("__PRIVATE_pref_mangasync_password_enc_1") shouldBe true
        TranslationCredentialBackupPolicy.isCredential("__PRIVATE_track_token_1") shouldBe false
        TranslationCredentialBackupPolicy.isCredential("__PRIVATE_pref_mangasync_password_1") shouldBe false
        TranslationCredentialBackupPolicy.isCredential("translation_model") shouldBe false

        val backupStore = MutableStore()
        backupStore.getString("__PRIVATE_track_token_enc_1").set("ciphertext-token")
        backupStore.getString("__PRIVATE_pref_mangasync_password_enc_1").set("ciphertext-password")
        backupStore.getString("__PRIVATE_track_token_1").set("portable-token")
        backupStore.getString("translation_model").set("model-a")
        val creator = PreferenceBackupCreator(mockk(), backupStore)
        creator.createApp(includePrivatePreferences = true).map { it.key }.toSet() shouldBe setOf(
            "__PRIVATE_track_token_1",
            "translation_model",
        )

        val store = MutableStore()
        store.getString("translation_api_base").set("https://old.invalid/v1")
        store.getString("translation_api_key_enc__custom").set("old-custom-key")
        store.getString("translation_api_key_enc__sakura").set("old-sakura-key")
        store.getBoolean("translation_privacy_ack").set(true)
        store.getBoolean("translation_enabled").set(true)
        store.getBoolean("translation_live").set(true)
        store.getString("__PRIVATE_track_token_enc_1").set("stale-enc-token")
        store.getString("__PRIVATE_pref_mangasync_password_enc_1").set("stale-enc-password")

        val incoming = listOf(
            BackupPreference("translation_api_base", StringPreferenceValue("https://new.invalid/v1")),
            BackupPreference("translation_model", StringPreferenceValue("new-model")),
            BackupPreference("translation_privacy_ack", BooleanPreferenceValue(true)),
            BackupPreference("translation_enabled", BooleanPreferenceValue(true)),
            BackupPreference("translation_live", BooleanPreferenceValue(true)),
            BackupPreference("__PRIVATE_track_token_enc_1", StringPreferenceValue("imported-enc-token")),
            BackupPreference("__PRIVATE_pref_mangasync_password_enc_1", StringPreferenceValue("imported-enc-pw")),
            BackupPreference("__PRIVATE_track_token_1", StringPreferenceValue("restored-legacy-token")),
            BackupPreference("__PRIVATE_pref_mangasync_password_1", StringPreferenceValue("restored-legacy-pw")),
        )

        val defaultPrepared = TranslationCredentialBackupPolicy.prepareRestore(
            preferences = incoming,
            store = store,
            includePrivatePreferences = false,
        )
        defaultPrepared.map { it.key } shouldBe listOf(
            "translation_api_base",
            "translation_model",
            "__PRIVATE_track_token_1",
            "__PRIVATE_pref_mangasync_password_1",
        )
        store.getString("translation_api_key_enc__custom").isSet() shouldBe false
        store.getString("translation_api_key_enc__sakura").isSet() shouldBe false
        store.getBoolean("translation_privacy_ack").isSet() shouldBe false
        store.getBoolean("translation_enabled").isSet() shouldBe false
        store.getBoolean("translation_live").isSet() shouldBe false
        // Default restore must not clear existing encrypted tracker slots.
        store.getString("__PRIVATE_track_token_enc_1").get() shouldBe "stale-enc-token"
        store.getString("__PRIVATE_pref_mangasync_password_enc_1").get() shouldBe "stale-enc-password"

        store.getBoolean("translation_privacy_ack").set(true)
        store.getBoolean("translation_enabled").set(true)
        store.getBoolean("translation_live").set(true)
        val privatePrepared = TranslationCredentialBackupPolicy.prepareRestore(
            preferences = incoming,
            store = store,
            includePrivatePreferences = true,
        )
        privatePrepared.map { it.key } shouldBe listOf(
            "translation_api_base",
            "translation_model",
            "__PRIVATE_track_token_1",
            "__PRIVATE_pref_mangasync_password_1",
        )
        store.getBoolean("translation_privacy_ack").isSet() shouldBe false
        store.getBoolean("translation_enabled").isSet() shouldBe false
        store.getBoolean("translation_live").isSet() shouldBe false
        store.getString("__PRIVATE_track_token_enc_1").isSet() shouldBe false
        store.getString("__PRIVATE_pref_mangasync_password_enc_1").isSet() shouldBe false
    }

    @Test
    fun `SourcePreferenceBackupPolicy classifies sensitive, endpoint, and harmless source keys`() {
        val sensitiveKeys = listOf(
            Preference.privateKey("anything"),
            "APIKEY",
            "api_key",
            "apiKey",
            "kavita_api_key",
            "myApiKey",
            "password",
            "passwd",
            "pass",
            "user_password",
            "userPassword",
            "secret",
            "client_secret",
            "clientSecret",
            "token",
            "access_token",
            "accessToken",
            "refreshToken",
            "idToken",
            "authToken",
            "apiToken",
            "jwt",
            "jwt_token",
            "cookie",
            "cookies",
            "session_cookie",
            "authorization",
            "auth_header",
            "authHeader",
            "basic_auth",
            "basicAuth",
            "bearer",
            "bearer_token",
        )
        for (key in sensitiveKeys) {
            SourcePreferenceBackupPolicy.isSensitiveSourcePrefKey(key) shouldBe true
        }

        val endpointKeys = listOf(
            "APIURL",
            "api_url",
            "base_url",
            "baseUrl",
            "server_url",
            "host_url",
            "endpoint",
            "endpoint_url",
            "server_address",
            "url",
            "host",
            "domain",
            "address",
            "mirror_url",
            "customBaseUrl",
            "custom_endpoint",
            "proxy_host",
        )
        for (key in endpointKeys) {
            SourcePreferenceBackupPolicy.isEndpointSourcePrefKey(key) shouldBe true
            SourcePreferenceBackupPolicy.isSensitiveSourcePrefKey(key) shouldBe false
        }

        val harmlessKeys = listOf(
            "source_normal",
            "source_int",
            "source_long",
            "source_float",
            "source_string",
            "source_bool",
            "source_boolean",
            "source_set",
            "key",
            "backup_namespace_test_marker",
            "backup_namespace_test_count",
            "destination_source_sentinel",
        )
        for (key in harmlessKeys) {
            SourcePreferenceBackupPolicy.isSensitiveSourcePrefKey(key) shouldBe false
            SourcePreferenceBackupPolicy.isEndpointSourcePrefKey(key) shouldBe false
        }
    }

    @Test
    fun `PreferenceBackupCreator and PreferenceRestorer protect source credentials and endpoints`(): Unit = runTest {
        val source = mockk<ConfigurableSource> {
            every { id } returns 42L
        }
        val sourceManager = mockk<SourceManager> {
            every { getAll() } returns listOf(source)
        }
        val sharedPrefs = mockk<SharedPreferences> {
            every { all } returns mapOf(
                "APIKEY" to "secret-api-key",
                "authToken" to "secret-auth-token",
                Preference.privateKey("session") to "secret-private",
                "APIURL" to "https://source.invalid/api",
                "source_normal" to "harmless-value",
            )
        }
        val creator = PreferenceBackupCreator(
            sourceManager = sourceManager,
            preferenceStore = MutableStore(),
            sourcePreferenceResolver = { key ->
                key shouldBe "source_42"
                sharedPrefs
            },
        )

        creator.createSource(includePrivatePreferences = false).single().prefs.map { it.key }.toSet() shouldBe setOf(
            "APIURL",
            "source_normal",
        )
        creator.createSource(includePrivatePreferences = true).single().prefs.map { it.key }.toSet() shouldBe setOf(
            "APIKEY",
            "authToken",
            Preference.privateKey("session"),
            "APIURL",
            "source_normal",
        )

        val sourceStore = MutableStore()
        sourceStore.getString("APIURL").set("https://trusted-source.invalid/api")
        sourceStore.getString("APIKEY").set("existing-api-key")
        sourceStore.getString("authToken").set("existing-token")
        sourceStore.getBoolean(Preference.privateKey("cookie_flag")).set(true)
        sourceStore.getString("source_normal").set("old-normal")

        val restorer = PreferenceRestorer(
            context = mockk(relaxed = true),
            getCategories = mockk(relaxed = true),
            preferenceStore = MutableStore(),
            sourcePreferenceStoreResolver = { sourceStore },
            onAppPreferencesRestored = {},
        )

        val defaultBackup = listOf(
            BackupSourcePreferences(
                sourceKey = "source_42",
                prefs = listOf(
                    BackupPreference("APIURL", StringPreferenceValue("https://untrusted-source.invalid/api")),
                    BackupPreference("APIKEY", StringPreferenceValue("imported-api-key")),
                    BackupPreference("authToken", StringPreferenceValue("imported-token")),
                    BackupPreference("source_normal", StringPreferenceValue("new-normal")),
                ),
            ),
        )
        restorer.restoreSource(defaultBackup, includePrivatePreferences = false)
        sourceStore.getString("APIURL").get() shouldBe "https://trusted-source.invalid/api"
        sourceStore.getString("APIKEY").get() shouldBe "existing-api-key"
        sourceStore.getString("authToken").get() shouldBe "existing-token"
        sourceStore.getBoolean(Preference.privateKey("cookie_flag")).get() shouldBe true
        sourceStore.getString("source_normal").get() shouldBe "new-normal"

        // Changing endpoint with private restore clears all existing sensitive source credentials.
        val endpointChangeOnly = listOf(
            BackupSourcePreferences(
                sourceKey = "source_42",
                prefs = listOf(
                    BackupPreference("APIURL", StringPreferenceValue("https://other-source.invalid/api")),
                    BackupPreference("source_normal", StringPreferenceValue("updated-normal")),
                ),
            ),
        )
        restorer.restoreSource(endpointChangeOnly, includePrivatePreferences = true)
        sourceStore.getString("APIURL").get() shouldBe "https://other-source.invalid/api"
        sourceStore.getString("APIKEY").isSet() shouldBe false
        sourceStore.getString("authToken").isSet() shouldBe false
        sourceStore.getBoolean(Preference.privateKey("cookie_flag")).isSet() shouldBe false
        sourceStore.getString("source_normal").get() shouldBe "updated-normal"

        // Same endpoint preserves existing sensitive source keys.
        sourceStore.getString("APIKEY").set("kept-api-key")
        restorer.restoreSource(endpointChangeOnly, includePrivatePreferences = true)
        sourceStore.getString("APIKEY").get() shouldBe "kept-api-key"
    }

    @Test
    fun `MangaRestorer sanitizeRestoredTrackingUrl allows clean HTTP URLs and clears unsafe ones`() {
        MangaRestorer.sanitizeRestoredTrackingUrl("https://tracker.invalid/series/42") shouldBe
            "https://tracker.invalid/series/42"
        MangaRestorer.sanitizeRestoredTrackingUrl("  http://127.0.0.1:5000/api/Series/7  ") shouldBe
            "http://127.0.0.1:5000/api/Series/7"

        val rejected = listOf(
            "",
            "   ",
            "javascript:alert(1)",
            "file:///data/user/0/app.yomitori.yakuyomi/files/secret",
            "content://app.yomitori.yakuyomi.provider/int_files/secret",
            "ftp://tracker.invalid/series/1",
            "https://user:pass@tracker.invalid/series/1",
            "https://user@tracker.invalid/series/1",
            "https://tracker.invalid/series/1#fragment",
            "https://tracker.invalid/series/1\r\nX-Inject: 1",
        )
        for (bad in rejected) {
            MangaRestorer.sanitizeRestoredTrackingUrl(bad) shouldBe ""
        }
    }

    @Test
    fun `KavitaApi, OAuth, and KavitaInterceptor enforce canonical origin and api path matching`(): Unit = runTest {
        KavitaApi.canonicalKavitaApiBase("https://kavita.invalid/api") shouldBe "https://kavita.invalid/api"
        KavitaApi.canonicalKavitaApiBase("https://kavita.invalid:443/api/Series/12") shouldBe
            "https://kavita.invalid/api"
        KavitaApi.canonicalKavitaApiBase("https://kavita.invalid:5000/sub/api/Series/12") shouldBe
            "https://kavita.invalid:5000/sub/api"
        KavitaApi.canonicalKavitaApiBase("https://kavita.invalid/public/12", requireApiSegment = true).shouldBeNull()
        KavitaApi.canonicalKavitaApiBase(
            "https://evil.invalid/?x=https://kavita.invalid/api/",
            requireApiSegment = true,
        ).shouldBeNull()
        KavitaApi.canonicalKavitaApiBase("https://kavita.invalid@evil.invalid/api/Series/1").shouldBeNull()
        KavitaApi.canonicalKavitaApiBase("https://kavita.invalid/api/Series/1#frag").shouldBeNull()
        KavitaApi.canonicalKavitaApiBase("https://kavita.invalid/api/Series/1\n").shouldBeNull()

        val oauth = OAuth().apply {
            authentications[0].apiUrl = "https://kavita.invalid/api/"
            authentications[0].jwtToken = "jwt-fixture-token"
        }
        oauth.getToken("https://kavita.invalid/api") shouldBe "jwt-fixture-token"
        oauth.getToken("http://kavita.invalid/api").shouldBeNull()
        oauth.getToken("https://kavita.invalid:8443/api").shouldBeNull()
        oauth.getTokenForRequestUrl("https://kavita.invalid/api/Series/42".toHttpUrl()) shouldBe "jwt-fixture-token"
        oauth.getTokenForRequestUrl("https://kavita.invalid/public/42".toHttpUrl()).shouldBeNull()
        oauth.getTokenForRequestUrl("https://evil.invalid/?u=https://kavita.invalid/api/".toHttpUrl()).shouldBeNull()

        val mockKavita = mockk<Kavita>(relaxed = true) {
            every { authentications } returns oauth
        }
        val interceptor = KavitaInterceptor(mockKavita)

        fun runIntercept(url: String): Request {
            val captured = AtomicReference<Request>()
            val chain = mockk<Interceptor.Chain> {
                every { request() } returns Request.Builder().url(url).build()
                every { proceed(any()) } answers {
                    val forwarded = firstArg<Request>()
                    captured.set(forwarded)
                    Response.Builder()
                        .request(forwarded)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("{}".toResponseBody())
                        .build()
                }
            }
            interceptor.intercept(chain)
            return captured.get()
        }

        runIntercept("https://kavita.invalid/api/Series/1").header("Authorization") shouldBe "Bearer jwt-fixture-token"
        runIntercept("http://kavita.invalid/api/Series/1").header("Authorization").shouldBeNull()
        runIntercept("https://kavita.invalid:8443/api/Series/1").header("Authorization").shouldBeNull()
        runIntercept("https://kavita.invalid/other/1").header("Authorization").shouldBeNull()
        runIntercept("https://evil.invalid/api/Series/1").header("Authorization").shouldBeNull()
        runIntercept("https://evil.invalid/?x=https://kavita.invalid/api/").header("Authorization").shouldBeNull()

        val networkHits = AtomicInteger()
        val client = OkHttpClient.Builder()
            .addInterceptor {
                networkHits.incrementAndGet()
                error("network must not be called for invalid Kavita URLs")
            }
            .build()
        try {
            val api = KavitaApi(client, interceptor)
            val invalidUrls = listOf(
                "",
                "file:///etc/passwd",
                "https://user:pass@kavita.invalid/api/Series/1",
                "https://kavita.invalid/api/Series/1#frag",
                "https://kavita.invalid/api/Series/1\n",
            )
            for (bad in invalidUrls) {
                shouldThrow<IOException> { KavitaApi.requireValidKavitaUrl(bad) }
                shouldThrow<IOException> { api.getApiFromUrl(bad) }
                shouldThrow<IOException> { api.getTrackSearch(bad) }
                val track = Track.create(1L).apply { tracking_url = bad }
                shouldThrow<IOException> { api.updateProgress(track) }
                shouldThrow<IOException> { KavitaApi.buildAuthenticateUrl(bad, "key") }
            }
            networkHits.get() shouldBe 0
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `KomgaApi rejects invalid URLs before making network calls`(): Unit = runTest {
        KomgaApi.requireValidKomgaUrl("https://komga.invalid/api/v1/series/1").host shouldBe "komga.invalid"
        KomgaApi.requireValidKomgaUrl("http://127.0.0.1:25600/api/v1/series/1").port shouldBe 25600

        val networkHits = AtomicInteger()
        val client = OkHttpClient.Builder()
            .addInterceptor {
                networkHits.incrementAndGet()
                error("network must not be called for invalid Komga URLs")
            }
            .build()
        try {
            val api = KomgaApi(trackId = 2L, client = client)
            val invalidUrls = listOf(
                "",
                "   ",
                "javascript:alert(1)",
                "file:///data/user/0/app.yomitori.yakuyomi/files/x",
                "https://user:pass@komga.invalid/api/v1/series/1",
                "https://komga.invalid/api/v1/series/1#frag",
                "https://komga.invalid/api/v1/series/1\r\n",
            )
            for (bad in invalidUrls) {
                shouldThrow<IOException> { KomgaApi.requireValidKomgaUrl(bad) }
                shouldThrow<IOException> { api.getTrackSearch(bad) }
                val track = Track.create(2L).apply { tracking_url = bad }
                shouldThrow<IOException> { api.updateProgress(track) }
            }
            networkHits.get() shouldBe 0
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `isAllowedShareStreamUri blocks sensitive private subdirectories and traversal while allowing safe shares`() {
        val context = mockk<Context> {
            every { packageName } returns PACKAGE_NAME
        }

        val allowed = listOf(
            mockUri("content", "$PACKAGE_NAME.provider", "/cache_files/share-fixture.png"),
            mockUri("content", "$PACKAGE_NAME.provider", "/int_files/diagnostics/yakuyomi-trace-share.log"),
            mockUri("content", "$PACKAGE_NAME.provider", "/int_files/chooser-test-123/diagnostics/trace.log"),
            mockUri("content", "com.external.provider", "/images/page.png"),
        )
        for (uri in allowed) {
            isAllowedShareStreamUri(context, uri) shouldBe true
        }

        val blocked = listOf(
            mockUri("content", "$PACKAGE_NAME.provider", "/int_files"),
            mockUri("content", "$PACKAGE_NAME.provider", "/int_files/"),
            mockUri("content", "$PACKAGE_NAME.provider", "/int_files/translation/manga.glossary.json"),
            mockUri("content", "$PACKAGE_NAME.provider", "/int_files/exts/ext.apk"),
            mockUri("content", "$PACKAGE_NAME.provider", "/int_files/models/model.param"),
            mockUri("content", "$PACKAGE_NAME.provider", "/int_files/saf-models/model.bin"),
            mockUri("content", "$PACKAGE_NAME.provider", "/int_files/datastore/prefs"),
            mockUri("content", "$PACKAGE_NAME.provider", "/int_files/databases/app.db"),
            mockUri("content", "$PACKAGE_NAME.provider", "/int_files/shared_prefs/app.xml"),
            mockUri("content", "$PACKAGE_NAME.provider", "/int_files/no_backup/secret"),
            mockUri("content", "0@$PACKAGE_NAME.provider", "/int_files/translation/manga.glossary.json"),
            mockUri("content", "$PACKAGE_NAME.provider", "/int_files/diagnostics/../translation/manga.glossary.json"),
            mockUri(
                scheme = "content",
                authority = "$PACKAGE_NAME.provider",
                path = "/int_files/diagnostics/trace.log",
                encodedPath = "/int_files/%2e%2e/translation/manga.glossary.json",
            ),
            mockUri(
                scheme = "content",
                authority = "$PACKAGE_NAME.provider",
                path = "/cache_files/a.png",
                encodedPath = "/cache_files/a%00b.png",
            ),
            mockUri("content", "$PACKAGE_NAME.provider", "/cache_files/a\\b.png"),
            mockUri("content", "$PACKAGE_NAME.provider", "/cache_files/a\u0000b.png"),
            mockUri("file", "", "/storage/emulated/0/page.png"),
            mockUri("content", "   ", "/cache_files/page.png"),
        )
        for (uri in blocked) {
            isAllowedShareStreamUri(context, uri) shouldBe false
        }
    }

    @Test
    fun `ExternalBackupUriPolicy isAllowedRestoreSourceUri permits opaque external SAF URIs and blocks unsafe ones`() {
        val root = Files.createTempDirectory("restore-uri-policy-").toFile()
        try {
            val appDir = File(root, "app-private").apply { mkdirs() }
            val externalDir = File(root, "external").apply { mkdirs() }
            val context = mockAppContext(appDir)

            val opaqueSafUri = mockUri(
                scheme = "content",
                authority = "com.android.providers.downloads.documents",
                path = "/document/42",
            )
            ExternalBackupUriPolicy.isAllowedRestoreSourceUri(context, opaqueSafUri, { MY_UID }) shouldBe true
            // Existing ACTION_VIEW helper remains unchanged and still requires .tachibk suffix.
            ExternalBackupUriPolicy.isSafeExternalBackupUri(context, opaqueSafUri, { MY_UID }) shouldBe false

            val ownProviderUri = mockUri(
                scheme = "content",
                authority = "$PACKAGE_NAME.provider",
                path = "/int_files/backup.tachibk",
            )
            ExternalBackupUriPolicy.isAllowedRestoreSourceUri(context, ownProviderUri, { MY_UID }) shouldBe false

            val userPrefixedOwnProvider = mockUri(
                scheme = "content",
                authority = "0@$PACKAGE_NAME.provider",
                path = "/cache_files/doc",
            )
            ExternalBackupUriPolicy.isAllowedRestoreSourceUri(
                context,
                userPrefixedOwnProvider,
                { MY_UID },
            ) shouldBe false

            val sameUidProvider = mockUri(
                scheme = "content",
                authority = "other.authority",
                path = "/document/1",
            )
            ExternalBackupUriPolicy.isAllowedRestoreSourceUri(
                context = context,
                uri = sameUidProvider,
                myUidProvider = { MY_UID },
                providerOwnershipResolver = {
                    ExternalBackupUriPolicy.ProviderOwnership(packageName = "other.pkg", uid = MY_UID)
                },
            ) shouldBe false

            val externalBackup = File(externalDir, "safe.tachibk").apply { writeBytes(byteArrayOf(1, 2)) }
            val externalNonBackup = File(externalDir, "not-a-backup.xml").apply { writeBytes(byteArrayOf(1, 2)) }
            val privateBackup = File(context.filesDir, "private.tachibk").apply { writeBytes(byteArrayOf(1, 2)) }
            val symlinkBackup = File(externalDir, "link.tachibk").toPath()
            Files.createSymbolicLink(symlinkBackup, externalBackup.toPath())

            ExternalBackupUriPolicy.isAllowedRestoreSourceUri(
                context,
                mockUri("file", path = externalBackup.absolutePath),
                { MY_UID },
            ) shouldBe true
            ExternalBackupUriPolicy.isAllowedRestoreSourceUri(
                context,
                mockUri("file", path = externalNonBackup.absolutePath),
                { MY_UID },
            ) shouldBe false
            ExternalBackupUriPolicy.isAllowedRestoreSourceUri(
                context,
                mockUri("file", path = privateBackup.absolutePath),
                { MY_UID },
            ) shouldBe false
            ExternalBackupUriPolicy.isAllowedRestoreSourceUri(
                context,
                mockUri("file", path = symlinkBackup.toAbsolutePath().toString()),
                { MY_UID },
            ) shouldBe false
            ExternalBackupUriPolicy.isAllowedRestoreSourceUri(context, null, { MY_UID }) shouldBe false
            ExternalBackupUriPolicy.isAllowedRestoreSourceUri(
                context,
                mockUri("https", "example.invalid", "/backup.tachibk"),
                { MY_UID },
            ) shouldBe false
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `TrackPreferences encrypts password and token at rest, migrates legacy plaintext, and caches slots`() {
        val testCrypto = object : StringCrypto {
            override fun encrypt(plain: String): String = "enc:$plain"
            override fun decrypt(encrypted: String): String? =
                if (encrypted.startsWith("enc:")) encrypted.removePrefix("enc:") else null
        }

        val store = MutableStore()
        val prefs = TrackPreferences(store, testCrypto)
        val tracker7 = mockk<Tracker> { every { id } returns 7L }

        prefs.trackPassword(tracker7) shouldBeSameInstanceAs prefs.trackPassword(tracker7)
        prefs.trackToken(tracker7) shouldBeSameInstanceAs prefs.trackToken(tracker7)

        prefs.setCredentials(tracker7, "alice", "pw-secret")
        prefs.trackToken(tracker7).set("tok-secret")

        prefs.trackUsername(tracker7).get() shouldBe "alice"
        prefs.trackPassword(tracker7).get() shouldBe "pw-secret"
        prefs.trackToken(tracker7).get() shouldBe "tok-secret"
        store.getString("__PRIVATE_pref_mangasync_password_enc_7").get() shouldBe "enc:pw-secret"
        store.getString("__PRIVATE_pref_mangasync_password_7").isSet() shouldBe false
        store.getString("__PRIVATE_track_token_enc_7").get() shouldBe "enc:tok-secret"
        store.getString("__PRIVATE_track_token_7").isSet() shouldBe false

        // Legacy plaintext migrates transparently on first read and clears the plaintext slot.
        val tracker8 = mockk<Tracker> { every { id } returns 8L }
        store.getString("__PRIVATE_pref_mangasync_password_8").set("legacy-pw")
        store.getString("__PRIVATE_track_token_8").set("legacy-tok")
        prefs.trackPassword(tracker8).get() shouldBe "legacy-pw"
        prefs.trackToken(tracker8).get() shouldBe "legacy-tok"
        store.getString("__PRIVATE_pref_mangasync_password_enc_8").get() shouldBe "enc:legacy-pw"
        store.getString("__PRIVATE_pref_mangasync_password_8").isSet() shouldBe false
        store.getString("__PRIVATE_track_token_enc_8").get() shouldBe "enc:legacy-tok"
        store.getString("__PRIVATE_track_token_8").isSet() shouldBe false

        // Default constructor uses IdentityCrypto for unit test compatibility.
        val defaultStore = MutableStore()
        val defaultPrefs = TrackPreferences(defaultStore)
        defaultPrefs.setCredentials(tracker7, "bob", "plain-pw")
        defaultPrefs.trackToken(tracker7).set("plain-tok")
        defaultPrefs.trackPassword(tracker7).get() shouldBe "plain-pw"
        defaultPrefs.trackToken(tracker7).get() shouldBe "plain-tok"
    }

    @Suppress("DEPRECATION")
    private fun mockAppContext(appDir: File): Context {
        val pm = mockk<PackageManager>(relaxed = true) {
            every { resolveContentProvider(any(), any<Int>()) } returns null
        }
        return mockk(relaxed = true) {
            every { packageName } returns PACKAGE_NAME
            every { packageManager } returns pm
            every { dataDir } returns appDir
            every { filesDir } returns File(appDir, "files").apply { mkdirs() }
            every { cacheDir } returns File(appDir, "cache").apply { mkdirs() }
            every { noBackupFilesDir } returns File(appDir, "no_backup").apply { mkdirs() }
            every { codeCacheDir } returns File(appDir, "code_cache").apply { mkdirs() }
        }
    }

    private fun mockUri(
        scheme: String?,
        authority: String? = null,
        path: String? = null,
        encodedPath: String? = path,
    ): Uri = mockk {
        every { this@mockk.scheme } returns scheme
        every { this@mockk.authority } returns authority
        every { this@mockk.path } returns path
        every { this@mockk.encodedPath } returns encodedPath
        every { this@mockk.toString() } returns "${scheme.orEmpty()}://${authority.orEmpty()}${path.orEmpty()}"
    }

    companion object {
        private const val PACKAGE_NAME = "app.yomitori.yakuyomi"
        private const val MY_UID = 10_234

        @JvmStatic
        @BeforeAll
        fun registerInjektDefaults() {
            if (runCatching { Injekt.get<Json>() }.isFailure) {
                Injekt.addSingleton(Json { ignoreUnknownKeys = true })
            }
        }
    }
}
