package eu.kanade.tachiyomi.data.backup.restore

import android.content.Context
import android.content.res.Resources
import android.net.Uri
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.data.backup.BackupDecoder
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSourcePreferences
import eu.kanade.tachiyomi.data.backup.models.BooleanPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.IntPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.restore.restorers.PreferenceRestorer
import eu.kanade.tachiyomi.network.NetworkPreferences
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.i18n.MR

class RestorePrivateSettingsTest {

    private class MutablePreferenceStore : PreferenceStore by InMemoryPreferenceStore() {
        private val strings = mutableMapOf<String, Preference<String>>()
        private val booleans = mutableMapOf<String, Preference<Boolean>>()
        private val ints = mutableMapOf<String, Preference<Int>>()

        override fun getString(key: String, defaultValue: String): Preference<String> =
            strings.getOrPut(key) { InMemoryPreferenceStore.InMemoryPreference(key, null, defaultValue) }

        override fun getBoolean(key: String, defaultValue: Boolean): Preference<Boolean> =
            booleans.getOrPut(key) { InMemoryPreferenceStore.InMemoryPreference(key, null, defaultValue) }

        override fun getInt(key: String, defaultValue: Int): Preference<Int> =
            ints.getOrPut(key) { InMemoryPreferenceStore.InMemoryPreference(key, null, defaultValue) }

        override fun getAll(): Map<String, *> = buildMap {
            strings.filterValues { it.isSet() }.forEach { (k, v) -> put(k, v.get()) }
            booleans.filterValues { it.isSet() }.forEach { (k, v) -> put(k, v.get()) }
            ints.filterValues { it.isSet() }.forEach { (k, v) -> put(k, v.get()) }
        }
    }

    @Test
    fun `RestoreOptions defaults privateSettings to false and round-trips including legacy arrays`() {
        val defaults = RestoreOptions()
        defaults.libraryEntries shouldBe true
        defaults.categories shouldBe true
        defaults.appSettings shouldBe true
        defaults.extensionStores shouldBe true
        defaults.sourceSettings shouldBe true
        defaults.privateSettings shouldBe false
        defaults.asBooleanArray().toList() shouldBe listOf(true, true, true, true, true, false)
        RestoreOptions.fromBooleanArray(defaults.asBooleanArray()) shouldBe defaults

        val custom = RestoreOptions(
            libraryEntries = false,
            categories = true,
            appSettings = true,
            extensionStores = false,
            sourceSettings = false,
            privateSettings = true,
        )
        RestoreOptions.fromBooleanArray(custom.asBooleanArray()) shouldBe custom

        val legacy = BooleanArray(5) { it % 2 == 0 }
        RestoreOptions.fromBooleanArray(legacy) shouldBe RestoreOptions(
            libraryEntries = true,
            categories = false,
            appSettings = true,
            extensionStores = false,
            sourceSettings = true,
            privateSettings = false,
        )
    }

    @Test
    fun `RestoreOptions privateSettings entry tracks app or source settings and cannot restore alone`() {
        RestoreOptions(
            libraryEntries = false,
            categories = false,
            appSettings = false,
            extensionStores = false,
            sourceSettings = false,
            privateSettings = true,
        ).canRestore() shouldBe false

        val entry = RestoreOptions.options.single { it.label == MR.strings.private_settings }
        entry.getter(RestoreOptions()) shouldBe false
        entry.setter(RestoreOptions(), true).privateSettings shouldBe true
        entry.enabled(RestoreOptions(appSettings = true, sourceSettings = true)) shouldBe true
        entry.enabled(RestoreOptions(appSettings = true, sourceSettings = false)) shouldBe true
        entry.enabled(RestoreOptions(appSettings = false, sourceSettings = true)) shouldBe true
        entry.enabled(RestoreOptions(appSettings = false, sourceSettings = false)) shouldBe false
    }

    @Test
    fun `security and network preference keys match private restore guards`() {
        val store = MutablePreferenceStore()
        val security = SecurityPreferences(store)
        val network = NetworkPreferences(store)
        val translation = TranslationPreferences(store)

        security.useAuthenticator.key() shouldBe "use_biometric_lock"
        security.lockAppAfter.key() shouldBe "lock_app_after"
        security.secureScreen.key() shouldBe "secure_screen_v2"
        security.hideNotificationContent.key() shouldBe "hide_notification_content"
        network.verboseLogging.key() shouldBe "verbose_logging"
        network.dohProvider.key() shouldBe "doh_provider"
        translation.diagnosticLog.key() shouldBe "translation_diagnostic_log"
        translation.privacyAcknowledged.key() shouldBe "translation_privacy_ack"
    }

    @Test
    fun `PreferenceRestorer skips all expanded device security and diagnostic keys by default`() = runTest {
        val appStore = MutablePreferenceStore()
        appStore.getBoolean("use_biometric_lock").set(true)
        appStore.getInt("lock_app_after").set(5)
        appStore.getString("secure_screen_v2").set("ALWAYS")
        appStore.getBoolean("hide_notification_content").set(true)
        appStore.getBoolean("verbose_logging").set(false)
        appStore.getBoolean("translation_diagnostic_log").set(false)
        appStore.getInt("doh_provider").set(1)
        appStore.getBoolean("translation_privacy_ack").set(false)
        appStore.getString("translation_api_base").set("https://existing.invalid/v1")

        val restorer = PreferenceRestorer(
            context = mockk(relaxed = true),
            getCategories = mockk(relaxed = true),
            preferenceStore = appStore,
            sourcePreferenceStoreResolver = { error("unused") },
            onAppPreferencesRestored = {},
        )

        val backupPrefs = listOf(
            BackupPreference("use_biometric_lock", BooleanPreferenceValue(false)),
            BackupPreference("lock_app_after", IntPreferenceValue(-1)),
            BackupPreference("secure_screen_v2", StringPreferenceValue("NEVER")),
            BackupPreference("hide_notification_content", BooleanPreferenceValue(false)),
            BackupPreference("verbose_logging", BooleanPreferenceValue(true)),
            BackupPreference("translation_diagnostic_log", BooleanPreferenceValue(true)),
            BackupPreference("doh_provider", IntPreferenceValue(4)),
            BackupPreference("translation_privacy_ack", BooleanPreferenceValue(true)),
            BackupPreference("translation_api_base", StringPreferenceValue("https://restored.invalid/v1")),
            BackupPreference("translation_model", StringPreferenceValue("restored-model")),
        )

        restorer.restoreApp(
            preferences = backupPrefs,
            backupCategories = null,
            includePrivatePreferences = false,
        )

        // Default restore still restores translation_api_base and translation_model.
        appStore.getString("translation_api_base").get() shouldBe "https://restored.invalid/v1"
        appStore.getString("translation_model").get() shouldBe "restored-model"

        // All expanded device security and diagnostic keys remain protected.
        appStore.getBoolean("use_biometric_lock").get() shouldBe true
        appStore.getInt("lock_app_after").get() shouldBe 5
        appStore.getString("secure_screen_v2").get() shouldBe "ALWAYS"
        appStore.getBoolean("hide_notification_content").get() shouldBe true
        appStore.getBoolean("verbose_logging").get() shouldBe false
        appStore.getBoolean("translation_diagnostic_log").get() shouldBe false
        appStore.getInt("doh_provider").get() shouldBe 1
        appStore.getBoolean("translation_privacy_ack").isSet() shouldBe false

        // Without endpoint change, DEVICE_SECURITY_AND_DIAGNOSTIC_KEYS still blocks translation_privacy_ack by default.
        appStore.getBoolean("translation_privacy_ack").set(false)
        restorer.restoreApp(
            preferences = listOf(
                BackupPreference("translation_privacy_ack", BooleanPreferenceValue(true)),
            ),
            backupCategories = null,
            includePrivatePreferences = false,
        )
        appStore.getBoolean("translation_privacy_ack").get() shouldBe false

        // Even with includePrivatePreferences = true, changing endpoint clears & drops translation_privacy_ack.
        appStore.getBoolean("translation_privacy_ack").set(true)
        restorer.restoreApp(
            preferences = backupPrefs.map {
                if (it.key == "translation_api_base") {
                    BackupPreference("translation_api_base", StringPreferenceValue("https://another.invalid/v1"))
                } else {
                    it
                }
            },
            backupCategories = null,
            includePrivatePreferences = true,
        )

        appStore.getBoolean("use_biometric_lock").get() shouldBe false
        appStore.getInt("lock_app_after").get() shouldBe -1
        appStore.getString("secure_screen_v2").get() shouldBe "NEVER"
        appStore.getBoolean("hide_notification_content").get() shouldBe false
        appStore.getBoolean("verbose_logging").get() shouldBe true
        appStore.getBoolean("translation_diagnostic_log").get() shouldBe true
        appStore.getInt("doh_provider").get() shouldBe 4
        appStore.getBoolean("translation_privacy_ack").isSet() shouldBe false
    }

    @Test
    fun `PreferenceRestorer defaults to skipping private tracker and device security keys`() = runTest {
        val appStore = MutablePreferenceStore()
        val sourceStore = MutablePreferenceStore()
        val trackerTokenKey = Preference.privateKey("track_token_1")
        val sourcePrivateKey = Preference.privateKey("source_cookie")

        appStore.getString(trackerTokenKey).set("local-tracker-token")
        appStore.getBoolean("use_biometric_lock").set(true)
        appStore.getBoolean("verbose_logging").set(false)
        sourceStore.getString(sourcePrivateKey).set("local-source-cookie")

        val restorer = PreferenceRestorer(
            context = mockk(relaxed = true),
            getCategories = mockk(relaxed = true),
            preferenceStore = appStore,
            sourcePreferenceStoreResolver = { sourceStore },
            onAppPreferencesRestored = {},
        )

        restorer.restoreApp(
            preferences = listOf(
                BackupPreference(trackerTokenKey, StringPreferenceValue("backup-tracker-token")),
                BackupPreference("use_biometric_lock", BooleanPreferenceValue(false)),
                BackupPreference("verbose_logging", BooleanPreferenceValue(true)),
                BackupPreference("translation_model", StringPreferenceValue("restored-model")),
            ),
            backupCategories = null,
        )
        restorer.restoreSource(
            preferences = listOf(
                BackupSourcePreferences(
                    sourceKey = "source_123",
                    prefs = listOf(
                        BackupPreference(sourcePrivateKey, StringPreferenceValue("backup-source-cookie")),
                        BackupPreference("source_normal", StringPreferenceValue("restored-source-normal")),
                    ),
                ),
            ),
        )

        appStore.getString("translation_model").get() shouldBe "restored-model"
        sourceStore.getString("source_normal").get() shouldBe "restored-source-normal"
        appStore.getString(trackerTokenKey).get() shouldBe "local-tracker-token"
        appStore.getBoolean("use_biometric_lock").get() shouldBe true
        appStore.getBoolean("verbose_logging").get() shouldBe false
        sourceStore.getString(sourcePrivateKey).get() shouldBe "local-source-cookie"
    }

    @Test
    fun `BackupRestorer preserves private and device flags by default and restores only when enabled`() = runTest {
        val appStore = MutablePreferenceStore()
        val sourceStore = MutablePreferenceStore()
        val trackerTokenKey = Preference.privateKey("track_token_1")
        val trackerPasswordKey = Preference.privateKey("pref_mangasync_password_1")
        val sourcePrivateKey = Preference.privateKey("source_cookie")
        val appStateKey = Preference.appStateKey("storage_dir")

        appStore.getString(trackerTokenKey).set("existing-tracker-token")
        appStore.getString(trackerPasswordKey).set("existing-tracker-password")
        appStore.getBoolean("use_biometric_lock").set(true)
        appStore.getBoolean("verbose_logging").set(false)
        appStore.getString(appStateKey).set("content://local-device/tree/primary")
        appStore.getString("translation_api_key_enc__openai").set("existing-openai-key")
        appStore.getString("translation_model").set("existing-model")
        sourceStore.getString(sourcePrivateKey).set("existing-source-cookie")
        sourceStore.getString("source_normal").set("existing-source-normal")

        val backup = Backup(
            backupManga = emptyList(),
            backupPreferences = listOf(
                BackupPreference(trackerTokenKey, StringPreferenceValue("untrusted-tracker-token")),
                BackupPreference(trackerPasswordKey, StringPreferenceValue("untrusted-tracker-password")),
                BackupPreference("use_biometric_lock", BooleanPreferenceValue(false)),
                BackupPreference("verbose_logging", BooleanPreferenceValue(true)),
                BackupPreference(appStateKey, StringPreferenceValue("content://untrusted-device/tree/bad")),
                BackupPreference("translation_api_key", StringPreferenceValue("untrusted-legacy-key")),
                BackupPreference("translation_api_key_enc__openai", StringPreferenceValue("untrusted-openai-key")),
                BackupPreference("translation_model", StringPreferenceValue("restored-model")),
            ),
            backupSourcePreferences = listOf(
                BackupSourcePreferences(
                    sourceKey = "source_123",
                    prefs = listOf(
                        BackupPreference(sourcePrivateKey, StringPreferenceValue("untrusted-source-cookie")),
                        BackupPreference("source_normal", StringPreferenceValue("restored-source-normal")),
                    ),
                ),
            ),
        )

        val resources = mockk<Resources>(relaxed = true)
        every { resources.getString(any()) } returns ""
        val context = mockk<Context>(relaxed = true)
        every { context.resources } returns resources
        every { context.getString(any()) } returns ""
        val decoder = mockk<BackupDecoder>()
        val uri = mockk<Uri>()
        every { decoder.decode(uri) } returns backup

        fun newRestorer() = BackupRestorer(
            context = context,
            callbacks = object : BackupRestoreCallbacks {
                override fun showRestoreProgress(content: String, progress: Int, maxAmount: Int, sync: Boolean) = Unit

                override fun showRestoreComplete(
                    time: Long,
                    errorCount: Int,
                    path: String?,
                    file: String?,
                    sync: Boolean,
                ) = Unit
            },
            isSync = false,
            database = mockk(relaxed = true),
            categoriesRestorer = mockk(relaxed = true),
            preferenceRestorer = PreferenceRestorer(
                context = context,
                getCategories = mockk(relaxed = true),
                preferenceStore = appStore,
                sourcePreferenceStoreResolver = { key ->
                    key shouldBe "source_123"
                    sourceStore
                },
                onAppPreferencesRestored = {},
            ),
            extensionStoreRestorer = mockk(relaxed = true),
            mangaRestorer = mockk(relaxed = true),
            invalidateDownloadCache = {},
            decoder = decoder,
        )

        val defaultOptions = RestoreOptions(
            libraryEntries = false,
            categories = false,
            appSettings = true,
            extensionStores = false,
            sourceSettings = true,
        )
        newRestorer().restore(uri, defaultOptions)

        appStore.getString("translation_model").get() shouldBe "restored-model"
        sourceStore.getString("source_normal").get() shouldBe "restored-source-normal"
        appStore.getString(trackerTokenKey).get() shouldBe "existing-tracker-token"
        appStore.getString(trackerPasswordKey).get() shouldBe "existing-tracker-password"
        appStore.getBoolean("use_biometric_lock").get() shouldBe true
        appStore.getBoolean("verbose_logging").get() shouldBe false
        sourceStore.getString(sourcePrivateKey).get() shouldBe "existing-source-cookie"
        appStore.getString(appStateKey).get() shouldBe "content://local-device/tree/primary"
        appStore.getString("translation_api_key").isSet() shouldBe false
        appStore.getString("translation_api_key_enc__openai").get() shouldBe "existing-openai-key"

        newRestorer().restore(uri, defaultOptions.copy(privateSettings = true))

        appStore.getString(trackerTokenKey).get() shouldBe "untrusted-tracker-token"
        appStore.getString(trackerPasswordKey).get() shouldBe "untrusted-tracker-password"
        appStore.getBoolean("use_biometric_lock").get() shouldBe false
        appStore.getBoolean("verbose_logging").get() shouldBe true
        sourceStore.getString(sourcePrivateKey).get() shouldBe "untrusted-source-cookie"
        appStore.getString(appStateKey).get() shouldBe "content://local-device/tree/primary"
        appStore.getString("translation_api_key").isSet() shouldBe false
        appStore.getString("translation_api_key_enc__openai").get() shouldBe "existing-openai-key"
    }
}
