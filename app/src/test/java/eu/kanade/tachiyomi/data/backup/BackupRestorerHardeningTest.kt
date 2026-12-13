package eu.kanade.tachiyomi.data.backup

import android.content.Context
import android.net.Uri
import app.cash.sqldelight.Query
import app.cash.sqldelight.SuspendingTransactionWithoutReturn
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import eu.kanade.tachiyomi.data.backup.create.BackupOptions
import eu.kanade.tachiyomi.data.backup.create.creators.MangaBackupCreator
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupExtensionStore
import eu.kanade.tachiyomi.data.backup.models.BackupHistory
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.StringPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import eu.kanade.tachiyomi.data.backup.restore.BackupRestoreCallbacks
import eu.kanade.tachiyomi.data.backup.restore.BackupRestorer
import eu.kanade.tachiyomi.data.backup.restore.RestoreOptions
import eu.kanade.tachiyomi.data.backup.restore.restorers.ExtensionStoreRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.MangaRestorer
import eu.kanade.tachiyomi.data.backup.restore.restorers.PreferenceRestorer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.data.Database
import tachiyomi.data.Excluded_scanlatorsQueries
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.model.Category
import tachiyomi.domain.history.interactor.GetHistory
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.translation.service.TranslationPreferences

class BackupRestorerHardeningTest {

    private class MutableBackupPreferenceStore : PreferenceStore by InMemoryPreferenceStore() {
        private val ints = mutableMapOf<String, Preference<Int>>()
        private val strings = mutableMapOf<String, Preference<String>>()
        private val stringSets = mutableMapOf<String, Preference<Set<String>>>()

        override fun getInt(key: String, defaultValue: Int): Preference<Int> =
            ints.getOrPut(key) { InMemoryPreferenceStore.InMemoryPreference(key, null, defaultValue) }

        override fun getString(key: String, defaultValue: String): Preference<String> =
            strings.getOrPut(key) { InMemoryPreferenceStore.InMemoryPreference(key, null, defaultValue) }

        override fun getStringSet(key: String, defaultValue: Set<String>): Preference<Set<String>> =
            stringSets.getOrPut(key) { InMemoryPreferenceStore.InMemoryPreference(key, null, defaultValue) }

        override fun getAll(): Map<String, *> = buildMap {
            ints.filterValues { it.isSet() }.forEach { (k, v) -> put(k, v.get()) }
            strings.filterValues { it.isSet() }.forEach { (k, v) -> put(k, v.get()) }
            stringSets.filterValues { it.isSet() }.forEach { (k, v) -> put(k, v.get()) }
        }
    }

    private fun stringQuery(items: List<String>): Query<String> = object : Query<String>({ cursor ->
        cursor.getString(0)!!
    }) {
        override fun addListener(listener: Query.Listener) = Unit
        override fun removeListener(listener: Query.Listener) = Unit
        override fun <R> execute(mapper: (SqlCursor) -> QueryResult<R>): QueryResult<R> {
            var row = -1
            val cursor = object : SqlCursor {
                override fun next(): QueryResult<Boolean> {
                    row++
                    return QueryResult.Value(row < items.size)
                }
                override fun getString(index: Int): String = items[row]
                override fun getLong(index: Int): Long? = null
                override fun getBytes(index: Int): ByteArray? = null
                override fun getDouble(index: Int): Double? = null
                override fun getBoolean(index: Int): Boolean? = null
            }
            return mapper(cursor)
        }
    }

    @Test
    fun `TranslationPreferences exposes all live and night-read category preference keys`() {
        val prefs = TranslationPreferences(MutableBackupPreferenceStore())
        TranslationPreferences.categoryPreferenceKeys shouldBe setOf(
            prefs.liveTranslateCategories.key(),
            prefs.liveTranslateCategoriesExclude.key(),
            prefs.nightReadCategories.key(),
            prefs.nightReadCategoriesExclude.key(),
        )
    }

    @Test
    fun `PreferenceRestorer remaps translation category keys and skips app-state keys`() = runTest {
        val store = MutableBackupPreferenceStore()
        val storageKey = Preference.appStateKey("storage_dir")
        store.getString(storageKey).set("content://local-device/tree/primary")

        val getCategories = mockk<GetCategories>()
        coEvery { getCategories.await() } returns listOf(
            Category(id = 100L, name = "Action", order = 0L, flags = 0L),
            Category(id = 200L, name = "Raw", order = 1L, flags = 0L),
        )
        val restorer = PreferenceRestorer(
            context = mockk<Context>(),
            getCategories = getCategories,
            preferenceStore = store,
            sourcePreferenceStoreResolver = { error("unused") },
            onAppPreferencesRestored = {},
        )

        val backupCategories = listOf(
            BackupCategory(name = "Action", order = 0L, id = 1L),
            BackupCategory(name = "Raw", order = 1L, id = 2L),
        )
        val backupPreferences = listOf(
            BackupPreference(storageKey, StringPreferenceValue("content://foreign-device/tree/bad")),
            BackupPreference("translation_live_categories", StringSetPreferenceValue(setOf("1"))),
            BackupPreference("translation_live_categories_exclude", StringSetPreferenceValue(setOf("2"))),
            BackupPreference("nightread_categories", StringSetPreferenceValue(setOf("1"))),
            BackupPreference("nightread_categories_exclude", StringSetPreferenceValue(setOf("2"))),
        )

        restorer.restoreApp(backupPreferences, backupCategories)

        store.getString(storageKey).get() shouldBe "content://local-device/tree/primary"
        store.getStringSet("translation_live_categories").get() shouldBe setOf("100")
        store.getStringSet("translation_live_categories_exclude").get() shouldBe setOf("200")
        store.getStringSet("nightread_categories").get() shouldBe setOf("100")
        store.getStringSet("nightread_categories_exclude").get() shouldBe setOf("200")

        // Sentinel default_category (-1 / 0), system category "0", and full replacement of stale category sets.
        store.getInt("default_category").set(5)
        store.getStringSet("library_update_categories").set(setOf("999"))
        store.getStringSet("translation_live_categories").set(setOf("888"))
        restorer.restoreApp(
            listOf(
                BackupPreference("default_category", eu.kanade.tachiyomi.data.backup.models.IntPreferenceValue(-1)),
                BackupPreference("library_update_categories", StringSetPreferenceValue(setOf("0", "1"))),
                BackupPreference("translation_live_categories", StringSetPreferenceValue(emptySet())),
            ),
            backupCategories,
        )
        store.getInt("default_category").get() shouldBe -1
        store.getStringSet("library_update_categories").get() shouldBe setOf("0", "100")
        store.getStringSet("translation_live_categories").get() shouldBe emptySet()
    }

    @Test
    fun `mergeBackupHistory deduplicates by url with max lastRead and non-negative max readDuration`() {
        val merged = MangaRestorer.mergeBackupHistory(
            listOf(
                BackupHistory(url = "/ch/1", lastRead = 2000L, readDuration = 300L),
                BackupHistory(url = "/ch/1", lastRead = 1000L, readDuration = 500L),
                BackupHistory(url = "/ch/1", lastRead = 3000L, readDuration = -50L),
                BackupHistory(url = "/ch/2", lastRead = 500L, readDuration = -10L),
            ),
        )
        merged shouldBe listOf(
            BackupHistory(url = "/ch/1", lastRead = 3000L, readDuration = 500L),
            BackupHistory(url = "/ch/2", lastRead = 500L, readDuration = 0L),
        )
    }

    @Test
    fun `MangaBackupCreator deduplicates excluded scanlators`() = runTest {
        val database = mockk<Database>()
        val excludedQueries = mockk<Excluded_scanlatorsQueries>()
        every { database.excluded_scanlatorsQueries } returns excludedQueries
        every { excludedQueries.getExcludedScanlatorsByMangaId(7L) } returns stringQuery(
            listOf("Alpha", "Beta", "Alpha", "Gamma", "Beta"),
        )
        val creator = MangaBackupCreator(
            database = database,
            getCategories = mockk<GetCategories>(),
            getHistory = mockk<GetHistory>(),
        )
        val manga = Manga.create().copy(id = 7L, title = "Sample", url = "/sample", source = 1L)
        val options = BackupOptions(
            libraryEntries = true,
            categories = false,
            chapters = false,
            tracking = false,
            history = false,
            appSettings = false,
            sourceSettings = false,
        )

        val result = creator(listOf(manga), options)
        result.single().excludedScanlators shouldBe listOf("Alpha", "Beta", "Gamma")
    }

    @Test
    fun `BackupRestorer rethrows CancellationException from extensionStoreRestorer`() = runTest {
        val database = mockk<Database>()
        coEvery {
            database.transaction(any(), any<suspend SuspendingTransactionWithoutReturn.() -> Unit>())
        } coAnswers {
            secondArg<suspend SuspendingTransactionWithoutReturn.() -> Unit>().invoke(mockk(relaxed = true))
        }
        val firstRepoEntered = CompletableDeferred<Unit>()
        val extensionStoreRestorer = mockk<ExtensionStoreRestorer>()
        coEvery { extensionStoreRestorer.invoke(any()) } coAnswers {
            val store = firstArg<BackupExtensionStore>()
            if (store.name == "Repo 1") {
                firstRepoEntered.complete(Unit)
                awaitCancellation()
            }
        }

        val decoder = mockk<BackupDecoder>()
        val uri = mockk<Uri>()
        fun store(name: String, url: String) = BackupExtensionStore(
            indexUrl = url,
            name = name,
            badgeLabel = name,
            signingKey = "key",
            contactWebsite = "https://repo.invalid",
            contactDiscord = null,
            isLegacy = false,
            extensionListUrl = null,
        )
        every { decoder.decode(uri) } returns Backup(
            backupManga = emptyList(),
            backupExtensionStores = listOf(
                store("Repo 1", "https://repo1.invalid/index.min.json"),
                store("Repo 2", "https://repo2.invalid/index.min.json"),
            ),
        )

        var completed = false
        val callbacks = object : BackupRestoreCallbacks {
            override fun showRestoreProgress(content: String, progress: Int, maxAmount: Int, sync: Boolean) = Unit
            override fun showRestoreComplete(
                time: Long,
                errorCount: Int,
                path: String?,
                file: String?,
                sync: Boolean,
            ) {
                completed = true
            }
        }
        val restorer = BackupRestorer(
            context = mockk<Context>(relaxed = true),
            callbacks = callbacks,
            isSync = false,
            database = database,
            categoriesRestorer = mockk(relaxed = true),
            preferenceRestorer = mockk(relaxed = true),
            extensionStoreRestorer = extensionStoreRestorer,
            mangaRestorer = mockk(relaxed = true),
            invalidateDownloadCache = {},
            decoder = decoder,
        )

        val options = RestoreOptions(
            libraryEntries = false,
            categories = false,
            appSettings = false,
            extensionStores = true,
            sourceSettings = false,
        )
        val job = async { restorer.restore(uri = uri, options = options) }
        firstRepoEntered.await()
        job.cancel()
        shouldThrow<CancellationException> { job.await() }
        completed shouldBe false
        coVerify(exactly = 1) { extensionStoreRestorer.invoke(any()) }

        // Direct CancellationException inside extensionStoreRestorer aborts the store batch without recording errors.
        val silentRestorer = mockk<ExtensionStoreRestorer>()
        coEvery { silentRestorer.invoke(any()) } throws CancellationException("store cancelled")
        var observedErrors = -1
        val secondRestorer = BackupRestorer(
            context = mockk<Context>(relaxed = true),
            callbacks = object : BackupRestoreCallbacks {
                override fun showRestoreProgress(content: String, progress: Int, maxAmount: Int, sync: Boolean) = Unit
                override fun showRestoreComplete(
                    time: Long,
                    errorCount: Int,
                    path: String?,
                    file: String?,
                    sync: Boolean,
                ) {
                    observedErrors = errorCount
                }
            },
            isSync = false,
            database = database,
            categoriesRestorer = mockk(relaxed = true),
            preferenceRestorer = mockk(relaxed = true),
            extensionStoreRestorer = silentRestorer,
            mangaRestorer = mockk(relaxed = true),
            invalidateDownloadCache = {},
            decoder = decoder,
        )
        secondRestorer.restore(uri = uri, options = options)
        observedErrors shouldBe 0
        coVerify(exactly = 1) { silentRestorer.invoke(any()) }
    }
}
