package mihon.extension

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageInfo
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.cash.sqldelight.async.coroutines.awaitAsList
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteConfiguration
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteDatabaseType
import com.eygraber.sqldelight.androidx.driver.AndroidxSqliteDriver
import com.eygraber.sqldelight.androidx.driver.FileProvider
import eu.kanade.domain.extension.interactor.TrustExtension
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.backup.models.BackupExtensionStore
import eu.kanade.tachiyomi.data.backup.restore.restorers.ExtensionStoreRestorer
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.NetworkPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import mihon.data.extension.repository.ExtensionStoreRepositoryImpl
import mihon.data.extension.service.ExtensionStoreService
import mihon.domain.extension.model.ExtensionStore
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.data.Chapters
import tachiyomi.data.Database
import tachiyomi.data.DateColumnAdapter
import tachiyomi.data.History
import tachiyomi.data.Mangas
import tachiyomi.data.MemoColumnAdapter
import tachiyomi.data.StringListColumnAdapter
import tachiyomi.data.UpdateStrategyColumnAdapter
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class ExtensionStoreSqlMigrationTest {

    private companion object {
        val KEY_A = "a1".repeat(32)
        val KEY_B = "b2".repeat(32)
        val KEY_C = "c3".repeat(32)
        val KEY_RESTORED = "d4".repeat(32)
        val KEY_EXPLICIT_EXT = "e5".repeat(32)
    }

    @Test
    fun preChangeDatabaseMigrationLeavesStoreKeysUnapprovedWhilePreservingExplicitExtensionTrust() = runBlocking {
        // Legacy DB rows have no provenance distinguishing user-approved keys from restored or auto-rotated ones,
        // so migration 14.sqm keeps hashes/metadata for review while starting every migrated store unapproved.
        Fixture().use { fx ->
            fx.seedPreChangeV14Database(
                listOf(
                    "https://legacy-valid.invalid/index.json" to KEY_A,
                    "https://legacy-sentinel.invalid/repo.json" to ExtensionStore.NO_SIGNING_KEY,
                    "https://legacy-blank.invalid/repo.json" to "   ",
                ),
            )
            fx.open()
            fx.trust.trust(pkgName = "ext.explicit", versionCode = 1L, signatureHash = KEY_EXPLICIT_EXT)

            assertEquals(15L, Database.Schema.version)
            val rows = fx.database.extension_storeQueries.getAll().awaitAsList().associateBy { it.index_url }
            assertEquals(KEY_A, rows.getValue("https://legacy-valid.invalid/index.json").signing_key)
            assertFalse(rows.getValue("https://legacy-valid.invalid/index.json").is_signing_key_trusted)
            assertNull(rows.getValue("https://legacy-valid.invalid/index.json").pending_signing_key)
            assertFalse(rows.getValue("https://legacy-sentinel.invalid/repo.json").is_signing_key_trusted)
            assertFalse(rows.getValue("https://legacy-blank.invalid/repo.json").is_signing_key_trusted)

            // Unapproved migrated store keys are not trusted, while explicit per-extension trust remains active.
            assertFalse(fx.isSignerTrusted(KEY_A))
            assertTrue(fx.isSignerTrusted(KEY_EXPLICIT_EXT, pkgName = "ext.explicit", versionCode = 1))

            // Exact manual approval of the displayed migrated fingerprint trusts that store key.
            assertTrue(fx.repository.approveSigningKey("https://legacy-valid.invalid/index.json", KEY_B).isFailure)
            assertFalse(fx.isSignerTrusted(KEY_A))
            assertTrue(fx.repository.approveSigningKey("https://legacy-valid.invalid/index.json", KEY_A).isSuccess)
            assertTrue(fx.isSignerTrusted(KEY_A))
        }
    }

    @Test
    fun refreshPreservesPinnedSignerAcrossKeyChangeRestoreAndExplicitApproval() = runBlocking {
        InMemoryHttpsStoreServer().use { server ->
            Fixture(server.client).use { fx ->
                fx.open()
                val storeUrl = server.url("/store-a/repo.json")
                val storeV2Url = server.url("/store-a/v2/index.json")
                val restoredUrl = server.url("/restored/repo.json")
                val restoredV2Url = server.url("/restored/v2/index.json")

                // Adding a new store pins and trusts its signing key; same-key refresh updates metadata.
                server.respond("/store-a/repo.json") { v2Json("Store A v1", KEY_A) }
                assertTrue(fx.repository.insert(storeUrl).isSuccess)
                assertTrue(fx.isSignerTrusted(KEY_A))

                server.respond("/store-a/repo.json") { v2Json("Store A v2", KEY_A) }
                fx.repository.refreshAll()
                val afterSameKey = fx.repository.getAll().single()
                assertEquals("Store A v2", afterSameKey.name)
                assertEquals(KEY_A, afterSameKey.signingKey)
                assertTrue(afterSameKey.isSigningKeyTrusted)

                // Key change (even with index_v2 redirect) keeps pinned key, metadata, and URL, recording pending key.
                server.respond("/store-a/repo.json") { legacyJson("Tampered", KEY_B, indexV2 = storeV2Url) }
                server.respond("/store-a/v2/index.json") { v2Json("Tampered v2", KEY_B) }
                fx.repository.refreshAll()
                val afterChange = fx.repository.getAll().single()
                assertEquals(storeUrl, afterChange.indexUrl)
                assertEquals("Store A v2", afterChange.name)
                assertEquals(KEY_A, afterChange.signingKey)
                assertEquals(KEY_B, afterChange.pendingSigningKey)
                assertTrue(fx.isSignerTrusted(KEY_A))
                assertFalse(fx.isSignerTrusted(KEY_B))

                // Exact explicit approval rejects wrong key, accepts KEY_B, and lets next refresh migrate index_v2.
                assertTrue(fx.repository.approveSigningKey(storeUrl, KEY_C).isFailure)
                assertTrue(fx.repository.approveSigningKey(storeUrl, KEY_B).isSuccess)
                assertFalse(fx.isSignerTrusted(KEY_A))
                assertTrue(fx.isSignerTrusted(KEY_B))

                fx.repository.refreshAll()
                val afterApprovedMigration = fx.repository.getAll().single()
                assertEquals(storeV2Url, afterApprovedMigration.indexUrl)
                assertEquals(KEY_B, afterApprovedMigration.signingKey)
                assertTrue(afterApprovedMigration.isSigningKeyTrusted)
                assertNull(afterApprovedMigration.pendingSigningKey)

                // Backup restore preserves already-pinned store and keeps a newly restored store untrusted on refresh.
                val restorer = ExtensionStoreRestorer(fx.database)
                restorer(backupStore(storeV2Url, name = "Backup Override", signingKey = KEY_C))
                restorer(backupStore(restoredUrl, name = "Restored", signingKey = KEY_RESTORED))
                server.respond("/restored/repo.json") { legacyJson("Restored", KEY_RESTORED, indexV2 = restoredV2Url) }
                server.respond("/restored/v2/index.json") { v2Json("Restored v2", KEY_RESTORED) }
                fx.repository.refreshAll()
                fx.reopen()

                val stores = fx.repository.getAll().associateBy { it.indexUrl }
                assertEquals(KEY_B, stores.getValue(storeV2Url).signingKey)
                assertTrue(stores.getValue(storeV2Url).isSigningKeyTrusted)
                assertEquals(KEY_RESTORED, stores.getValue(restoredV2Url).signingKey)
                assertFalse(stores.getValue(restoredV2Url).isSigningKeyTrusted)
                assertTrue(fx.isSignerTrusted(KEY_B))
                assertFalse(fx.isSignerTrusted(KEY_C))
                assertFalse(fx.isSignerTrusted(KEY_RESTORED))
            }
        }
    }

    @Test
    fun refreshRejectsCollidingUrlMigrationAndConcurrentStaleResult() = runBlocking {
        InMemoryHttpsStoreServer().use { server ->
            Fixture(server.client).use { fx ->
                fx.open()
                val storeAUrl = server.url("/a/repo.json")
                val storeBUrl = server.url("/b/index.json")

                server.respond("/a/repo.json") { v2Json("Store A", KEY_A) }
                server.respond("/b/index.json") { v2Json("Store B", KEY_B) }
                assertTrue(fx.repository.insert(storeAUrl).isSuccess)
                assertTrue(fx.repository.insert(storeBUrl).isSuccess)

                // Store A tries to migrate onto existing Store B's URL: collision must leave both untouched.
                server.respond("/a/repo.json") { legacyJson("Store A", KEY_A, indexV2 = storeBUrl) }
                server.respond("/b/index.json") { v2Json("Store A Colliding", KEY_A) }
                fx.repository.refreshAll()
                val afterCollision = fx.repository.getAll().associateBy { it.indexUrl }
                assertEquals(setOf(storeAUrl, storeBUrl), afterCollision.keys)
                assertEquals(KEY_A, afterCollision.getValue(storeAUrl).signingKey)
                assertEquals(KEY_B, afterCollision.getValue(storeBUrl).signingKey)

                // Stage pending KEY_C on Store B, then race a slow stale refresh against remove(A) + approve(B, KEY_C).
                server.respond("/a/repo.json") { v2Json("Store A", KEY_A) }
                server.respond("/b/index.json") { v2Json("Store B", KEY_C) }
                fx.repository.refreshAll()
                assertEquals(KEY_C, fx.repository.getAll().single { it.indexUrl == storeBUrl }.pendingSigningKey)

                val refreshPaused = CountDownLatch(1)
                val releaseRefresh = CountDownLatch(1)
                server.respond("/a/repo.json") {
                    refreshPaused.countDown()
                    check(releaseRefresh.await(10, TimeUnit.SECONDS))
                    v2Json("Store A Resurrected", KEY_A)
                }
                server.respond("/b/index.json") {
                    check(releaseRefresh.await(10, TimeUnit.SECONDS))
                    v2Json("Store B Stale", KEY_B)
                }

                val refreshJob = launch(Dispatchers.IO) { fx.repository.refreshAll() }
                assertTrue(refreshPaused.await(10, TimeUnit.SECONDS))

                fx.repository.remove(storeAUrl)
                assertTrue(fx.repository.approveSigningKey(storeBUrl, KEY_C).isSuccess)
                releaseRefresh.countDown()
                refreshJob.join()

                val remaining = fx.repository.getAll()
                assertEquals(listOf(storeBUrl), remaining.map { it.indexUrl })
                assertEquals(KEY_C, remaining.single().signingKey)
                assertTrue(remaining.single().isSigningKeyTrusted)
                assertNull(remaining.single().pendingSigningKey)
                assertFalse(fx.isSignerTrusted(KEY_A))
                assertTrue(fx.isSignerTrusted(KEY_C))
            }
        }
    }

    private fun backupStore(indexUrl: String, name: String, signingKey: String) = BackupExtensionStore(
        indexUrl = indexUrl,
        name = name,
        badgeLabel = name,
        signingKey = signingKey,
        contactWebsite = "https://backup.invalid",
        contactDiscord = null,
        isLegacy = false,
        extensionListUrl = null,
    )

    private fun v2Json(name: String, signingKey: String): String {
        return """{"name":"$name","badgeLabel":"$name","signingKey":"$signingKey",""" +
            """"contact":{"website":"https://store.invalid","discord":null},""" +
            """"extensionList":null,"extensionListUrl":null}"""
    }

    private fun legacyJson(name: String, signingKey: String, indexV2: String?): String {
        val v2Field = indexV2?.let { "\"$it\"" } ?: "null"
        return """{"index_v2":$v2Field,"meta":{"name":"$name","shortName":"$name",""" +
            """"website":"https://store.invalid","signingKeyFingerprint":"$signingKey"}}"""
    }

    private class Fixture(
        private val storeClient: OkHttpClient? = null,
    ) : AutoCloseable {
        private val baseContext = InstrumentationRegistry.getInstrumentation().targetContext
        private val namespace = "ext-trust-sql-${UUID.randomUUID()}"
        private val dbName = "$namespace.db"
        private val prefsName = "$namespace-prefs"
        private val cacheRoot = File(baseContext.cacheDir.canonicalFile, namespace).apply { check(mkdirs()) }
        private val isolatedContext = object : ContextWrapper(baseContext) {
            override fun getCacheDir(): File = cacheRoot
            override fun getExternalCacheDir(): File = cacheRoot
        }
        private val dbFile = baseContext.getDatabasePath(dbName).apply { parentFile!!.mkdirs() }
        private val prefs = baseContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        private val prefStore = AndroidPreferenceStore(isolatedContext, prefs)
        private val network = NetworkHelper(isolatedContext, NetworkPreferences(prefStore))
        private var driver: AndroidxSqliteDriver? = null
        lateinit var database: Database
            private set
        lateinit var repository: ExtensionStoreRepositoryImpl
            private set
        lateinit var trust: TrustExtension
            private set

        fun seedPreChangeV14Database(stores: List<Pair<String, String>>) {
            SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { legacyDb ->
                legacyDb.execSQL(
                    """
                    CREATE TABLE extension_store(
                        index_url TEXT NOT NULL PRIMARY KEY,
                        name TEXT NOT NULL,
                        badge_label TEXT NOT NULL,
                        signing_key TEXT NOT NULL,
                        contact_website TEXT NOT NULL,
                        contact_discord TEXT,
                        is_legacy INTEGER NOT NULL,
                        extension_list_url TEXT
                    )
                    """.trimIndent(),
                )
                val insertSql =
                    "INSERT INTO extension_store(" +
                        "index_url, name, badge_label, signing_key, " +
                        "contact_website, contact_discord, is_legacy, extension_list_url" +
                        ") VALUES (?, ?, ?, ?, ?, NULL, 0, NULL)"
                stores.forEachIndexed { idx, (url, key) ->
                    legacyDb.execSQL(insertSql, arrayOf(url, "Store $idx", "Store $idx", key, url))
                }
                legacyDb.version = 14
            }
        }

        fun open() {
            val newDriver = AndroidxSqliteDriver(
                driver = BundledSQLiteDriver(),
                databaseType = AndroidxSqliteDatabaseType.FileProvider(baseContext, dbName),
                schema = Database.Schema,
                configuration = AndroidxSqliteConfiguration(isForeignKeyConstraintsEnabled = true),
            )
            driver = newDriver
            database = Database(
                driver = newDriver,
                historyAdapter = History.Adapter(last_readAdapter = DateColumnAdapter),
                mangasAdapter = Mangas.Adapter(
                    genreAdapter = StringListColumnAdapter,
                    update_strategyAdapter = UpdateStrategyColumnAdapter,
                    memoAdapter = MemoColumnAdapter,
                ),
                chaptersAdapter = Chapters.Adapter(memoAdapter = MemoColumnAdapter),
            )
            val json = Json { ignoreUnknownKeys = true }
            val service = storeClient?.let {
                ExtensionStoreService.createWithClient(it, json, ProtoBuf)
            } ?: ExtensionStoreService(network, json, ProtoBuf)
            repository = ExtensionStoreRepositoryImpl(service, database)
            trust = TrustExtension(repository, SourcePreferences(prefStore))
        }

        fun reopen() {
            driver?.close()
            open()
        }

        suspend fun isSignerTrusted(
            fingerprint: String,
            pkgName: String = "ext.sql.fixture",
            versionCode: Int = 1,
        ): Boolean {
            val pkg = PackageInfo().apply {
                packageName = pkgName
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    longVersionCode = versionCode.toLong()
                } else {
                    @Suppress("DEPRECATION")
                    this.versionCode = versionCode
                }
            }
            return trust.isTrusted(pkg, listOf(fingerprint))
        }

        override fun close() {
            runCatching { driver?.close() }
            runCatching { network.client.dispatcher.cancelAll() }
            runCatching { network.client.connectionPool.evictAll() }
            runCatching { network.client.cache?.close() }
            baseContext.deleteSharedPreferences(prefsName)
            listOf(dbFile, File("${dbFile.path}-wal"), File("${dbFile.path}-shm"), File("${dbFile.path}-journal"))
                .forEach { it.delete() }
            cacheRoot.deleteRecursively()
        }
    }

    private class InMemoryHttpsStoreServer : AutoCloseable {
        private val handlers = ConcurrentHashMap<String, () -> String>()
        val client: OkHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                check(request.url.isHttps) { "Expected HTTPS request, got ${request.url}" }
                check(request.url.host == HOST) { "Unexpected fixture host: ${request.url.host}" }
                val handler = handlers[request.url.encodedPath]
                val (code, message, payload) = if (handler != null) {
                    Triple(200, "OK", handler().toByteArray(Charsets.UTF_8))
                } else {
                    Triple(404, "Not Found", ByteArray(0))
                }
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message(message)
                    .header("Content-Type", "application/json")
                    .body(payload.toResponseBody())
                    .build()
            }
            .build()

        fun url(path: String): String = "https://$HOST$path"

        fun respond(path: String, body: () -> String) {
            handlers[path] = body
        }

        override fun close() {
            runCatching { client.dispatcher.cancelAll() }
            runCatching { client.dispatcher.executorService.shutdown() }
            runCatching { client.connectionPool.evictAll() }
        }

        private companion object {
            const val HOST = "store-fixture.invalid"
        }
    }
}
