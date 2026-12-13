package mihon.translation

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.DownloadStore
import eu.kanade.tachiyomi.data.download.Downloader
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Response
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.fullType
import uy.kohesive.injekt.api.get
import java.io.Closeable
import java.io.File
import java.lang.reflect.Proxy
import java.lang.reflect.Type
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Actual constructor/store restoration only; no Worker, download start, Activity or model inference. */
@RunWith(AndroidJUnit4::class)
class DownloaderStartupRestoreTest {
    @Test(timeout = 60_000)
    fun restoredDatabaseLookupsRunOffTheMainThread(): Unit = runBlocking {
        startupCase("restoredDatabaseLookupsRunOffTheMainThread") { fixture, report ->
            fixture.verifyDatabaseLookupThreads(report)
        }
    }

    @Test(timeout = 60_000)
    fun serializedQueueWaitsForSourceRegistrationBeforeRestoreWithoutStartingDownloads(): Unit = runBlocking {
        startupCase(
            "serializedQueueWaitsForSourceRegistrationBeforeRestoreWithoutStartingDownloads",
        ) { fixture, report ->
            fixture.verifyRestoration(report)
        }
    }

    @Test(timeout = 60_000)
    fun cancelledInitializationAwaiterDoesNotCancelTheSharedRestoredQueue(): Unit = runBlocking {
        startupCase("cancelledInitializationAwaiterDoesNotCancelTheSharedRestoredQueue") { fixture, report ->
            fixture.verifyCancelledAwaiter(report)
        }
    }

    @Test(timeout = 60_000)
    fun initializationFailureReachesEveryAwaiterWithoutClearingTheSerializedQueue(): Unit = runBlocking {
        val expected = StartupLookupFailure(Any())
        startupCase(
            "initializationFailureReachesEveryAwaiterWithoutClearingTheSerializedQueue",
            expected,
        ) { fixture, report ->
            fixture.verifyFailurePropagation(expected, report)
        }
    }

    @Test(timeout = 60_000)
    fun sourcePublicationAdmissionKeepsOneRestoredChapter(): Unit = runBlocking {
        startupCase(
            "sourcePublicationAdmissionKeepsOneRestoredChapter",
            streamPrefix = "DOWNLOADER_ADMISSION_FIXTURE",
        ) { fixture, report ->
            fixture.verifySourcePublicationAdmission(report)
        }
    }

    @Test(timeout = 60_000)
    fun chapterCancelledBeforeSourceRegistrationIsNotRestored(): Unit = runBlocking {
        startupCase(
            "chapterCancelledBeforeSourceRegistrationIsNotRestored",
            streamPrefix = "DOWNLOADER_STARTUP_CANCEL_FIXTURE",
        ) { fixture, report ->
            fixture.verifyChapterCancellationBeforeSourceRegistration(report)
        }
    }

    private suspend fun startupCase(
        method: String,
        lookupFailure: StartupLookupFailure? = null,
        streamPrefix: String = "DOWNLOADER_STARTUP_RESTORE_FIXTURE",
        block: suspend (StartupRestoreFixture, JSONObject) -> Unit,
    ) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        check(target.packageName == "app.yomitori.yakuyomi.audit") { "Isolated audit installation required" }
        check(InstrumentationRegistry.getArguments().getString("downloaderStartupRestore") == "true") {
            "Explicit downloaderStartupRestore opt-in required"
        }
        NativeDiagnosticIdleGuard.requireIdle(target)
        val before = startupPreferences(target)
        val report = JSONObject().put("schemaVersion", 1).put("terminal", false).put("passed", false)
            .put("actualDownloaderConstructor", true).put("actualDownloadStore", true)
            .put("delayedSourceManager", true).put("workerOrDownloadStartCalls", 0)
            .put("actualActivity", false).put("modelInferenceCalls", 0).put("testMethod", method)
        val fixture = StartupRestoreFixture(target, lookupFailure)
        var failure: Throwable? = null
        try {
            fixture.prepare()
            block(fixture, report)
        } catch (error: Throwable) {
            failure = error
        } finally {
            withContext(NonCancellable) {
                var cleanupFailure: Throwable? = null
                suspend fun cleanup(action: suspend () -> Unit) {
                    try {
                        action()
                    } catch (error: Throwable) {
                        cleanupFailure = startupFailure(cleanupFailure, error)
                    }
                }
                cleanup {
                    fixture.close()
                    report.put("ownedJobsDrained", true).put("dependencyFactoriesRestored", true)
                        .put("ownedFilesAndPreferencesRemoved", true)
                }
                cleanup {
                    assertEquals("STARTUP_EXISTING_RAW_PREFERENCES_EXACT", before, startupPreferences(target))
                    report.put("existingRawPreferencesExact", true)
                }
                cleanup {
                    NativeDiagnosticIdleGuard.requireIdle(target)
                    report.put("idleGuardPassed", true)
                }
                cleanupFailure?.let { failure = startupFailure(failure, it) }
                report.put("fixtureCleanupPassed", cleanupFailure == null)
                report.put("terminal", true).put("passed", failure == null)
                failure?.let { report.put("failureClass", it.javaClass.simpleName) }
                InstrumentationRegistry.getInstrumentation().sendStatus(
                    2,
                    Bundle().apply { putString("stream", "$streamPrefix $report\n") },
                )
            }
        }
        failure?.let { throw it }
    }
}

private class StartupRestoreFixture(
    private val target: Context,
    sourceLookupFailure: StartupLookupFailure? = null,
) {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val uuid = UUID.randomUUID()
    private val prefix = "downloader-startup-$uuid"
    private val root = File(target.cacheDir.canonicalFile, prefix).apply { check(mkdir()) }
    private val cacheDir = File(root, "cache").apply { check(mkdir()) }
    private val filesDir = File(root, "files").apply { check(mkdir()) }
    private val preferenceNames = ConcurrentHashMap.newKeySet<String>()
    private val context = object : ContextWrapper(target) {
        override fun getCacheDir(): File = this@StartupRestoreFixture.cacheDir
        override fun getFilesDir(): File = this@StartupRestoreFixture.filesDir
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val ownedName = "$prefix-$name"
            preferenceNames += ownedName
            return target.getSharedPreferences(ownedName, mode)
        }
    }
    private val httpAttempts = AtomicInteger()
    private val source = object : HttpSource() {
        override val id = (uuid.leastSignificantBits and Long.MAX_VALUE).coerceAtLeast(10_000_000L)
        override val name = "Neutral startup source"
        override val lang = "ja"
        override val baseUrl = "http://127.0.0.1"
        override val supportsLatest = false
        override val client = OkHttpClient.Builder().addInterceptor {
            httpAttempts.incrementAndGet()
            error("STARTUP_HTTP_MUST_NEVER_START")
        }.build()
        override fun pageListParse(response: Response): List<Page> = error("STARTUP_PAGE_LIST_MUST_NEVER_START")
    }
    private val sources = StartupSources(source, sourceLookupFailure)
    private val manga = Manga.create().copy(
        id = (uuid.mostSignificantBits and Long.MAX_VALUE).coerceAtLeast(10_000_000L),
        source = source.id,
        title = "Neutral startup manga",
        url = "/owned-startup",
    )
    private val chapter = Chapter.create().copy(
        id = manga.id xor 0x3000000000000000L,
        mangaId = manga.id,
        name = "Neutral startup chapter",
        url = "/owned-chapter",
    )
    private val mangaReads = AtomicInteger()
    private val chapterReads = AtomicInteger()
    private val mangaReadsOnMain = AtomicInteger()
    private val chapterReadsOnMain = AtomicInteger()
    private val mangaRepository = startupRepository<MangaRepository> { method, arguments ->
        check(method == "getMangaById" && arguments?.get(0) == manga.id) { "STARTUP_UNOWNED_MANGA_LOOKUP" }
        mangaReads.incrementAndGet()
        if (Looper.myLooper() == Looper.getMainLooper()) mangaReadsOnMain.incrementAndGet()
        manga
    }
    private val chapterRepository = startupRepository<ChapterRepository> { method, arguments ->
        check(method == "getChapterById" && arguments?.get(0) == chapter.id) { "STARTUP_UNOWNED_CHAPTER_LOOKUP" }
        chapterReads.incrementAndGet()
        if (Looper.myLooper() == Looper.getMainLooper()) chapterReadsOnMain.incrementAndGet()
        chapter
    }
    private val getManga = GetManga(mangaRepository)
    private val getChapter = GetChapter(chapterRepository)
    private val leases = mutableListOf<StartupFactoryLease>()
    private val scopeOwners = mutableListOf<Any>()
    private var chapterCache: ChapterCache? = null
    private var downloader: Downloader? = null
    private var beforeWork: Map<UUID, WorkInfo.State>? = null
    private lateinit var preferences: SharedPreferences
    private lateinit var preferenceFile: File
    private lateinit var originalEntries: Map<String, Any?>
    private lateinit var originalBytes: ByteArray

    suspend fun prepare() {
        val work = WorkManager.getInstance(target).getWorkInfosForUniqueWork("Downloader").get(5, TimeUnit.SECONDS)
        check(work.all { it.state.isFinished }) { "Existing downloader work must be finished" }
        beforeWork = work.associate { it.id to it.state }
        // The cache must never subscribe to the delayed flow used by the actual Downloader.
        val readySources = Injekt.get<SourceManager>()
        withTimeout(10_000) { readySources.isInitialized.first { it } }
        check(readySources !== sources)
        val folder = object : FolderProvider {
            override fun directory(): File = filesDir
            override fun path(): String = filesDir.toURI().toString()
        }
        val storage = StorageManager(context, StoragePreferences(folder, InMemoryPreferenceStore()))
            .also(scopeOwners::add)
        val provider = DownloadProvider(context, storage, LibraryPreferences(InMemoryPreferenceStore()))
        val cache = DownloadCache(context, provider, readySources, Injekt.get(), storage).also(scopeOwners::add)
        val json = Injekt.get<kotlinx.serialization.json.Json>()
        val ownedChapterCache = ChapterCache(context, json).also { chapterCache = it }
        preferences = context.getSharedPreferences("active_downloads", Context.MODE_PRIVATE)
        preferenceFile = File(target.applicationInfo.dataDir, "shared_prefs/$prefix-active_downloads.xml")
        val store = DownloadStore(context, sources, json, getManga, getChapter)
        store.addAll(listOf(Download(source, manga, chapter)))
        check(preferences.edit().commit()) // Flush the real store's asynchronous apply before the raw snapshot.
        check(preferenceFile.isFile)
        originalEntries = preferences.all.toMap()
        originalBytes = preferenceFile.readBytes()
        assertEquals("STARTUP_ONE_REAL_SERIALIZED_ENTRY", setOf(chapter.id.toString()), originalEntries.keys)
        assertTrue("STARTUP_REAL_SERIALIZED_BODY", originalEntries.values.single() is String)
        leases += StartupFactoryLease(fullType<SourceManager>().type, sources)
        leases += StartupFactoryLease(fullType<GetManga>().type, getManga)
        leases += StartupFactoryLease(fullType<GetChapter>().type, getChapter)
        downloader = Downloader(
            context,
            provider,
            cache,
            sourceManager = sources,
            chapterCache = ownedChapterCache,
            downloadPreferences = DownloadPreferences(InMemoryPreferenceStore()),
        ).also(scopeOwners::add)
    }

    suspend fun verifyRestoration(report: JSONObject) {
        val actual = requireNotNull(downloader)
        // An old constructor performs an early lookup; a fixed constructor uniquely subscribes here.
        // No cache, test collector or other fixture uses this delayed SourceManager's ready flow.
        withTimeout(5_000) {
            while (sources.beforeReadyLookups.get() == 0 && sources.readySubscribers == 0) delay(10)
        }
        if (sources.beforeReadyLookups.get() > 0) {
            // The lookup precedes clear(). Observe the actual memory change, not merely that lookup.
            withTimeout(5_000) { while (preferences.all == originalEntries) delay(10) }
        }
        instrumentation.waitForIdleSync()
        // Memory clear and disk persistence are separate observations; commit waits for earlier apply writes.
        check(preferences.edit().commit())
        val entriesPreserved = preferences.all == originalEntries
        val bytesPreserved = preferenceFile.readBytes().contentEquals(originalBytes)
        report.put("observedBeforeReadyLookup", sources.beforeReadyLookups.get())
            .put("uniqueReadySubscribersBeforeRegistration", sources.readySubscribers)
            .put("serializedEntryPreservedBeforeReady", entriesPreserved)
            .put("serializedDiskBytesPreservedBeforeReady", bytesPreserved)
            .put("mangaReadsBeforeReady", mangaReads.get()).put("httpAttemptsBeforeReady", httpAttempts.get())
        assertFalse("STARTUP_SOURCE_STILL_UNINITIALIZED", sources.isInitialized.value)
        assertTrue("STARTUP_QUEUE_NOT_VISIBLE_BEFORE_SOURCE_READY", actual.queueState.value.isEmpty())
        assertEquals("STARTUP_NO_SOURCE_LOOKUP_BEFORE_READY", 0, sources.beforeReadyLookups.get())
        assertEquals("STARTUP_RESTORE_NOT_CALLED_BEFORE_READY", 0, mangaReads.get())
        assertEquals("STARTUP_EXACT_OWN_INITIALIZATION_WAITER", 1, sources.readySubscribers)
        assertEquals("STARTUP_SERIALIZED_ENTRY_PRESERVED_BEFORE_READY", originalEntries, preferences.all)
        assertArrayEquals(
            "STARTUP_SERIALIZED_DISK_BYTES_PRESERVED_BEFORE_READY",
            originalBytes,
            preferenceFile.readBytes(),
        )

        sources.register()
        val restored = withTimeout(5_000) { actual.queueState.first { it.size == 1 } }.single()
        instrumentation.waitForIdleSync()
        check(preferences.edit().commit())
        assertSame("STARTUP_EXACT_REGISTERED_HTTP_SOURCE", source, restored.source)
        assertEquals("STARTUP_EXACT_OWN_MANGA", manga, restored.manga)
        assertEquals("STARTUP_EXACT_OWN_CHAPTER", chapter, restored.chapter)
        assertEquals("STARTUP_RESTORED_QUEUE_STATE", Download.State.QUEUE, restored.status)
        assertEquals("STARTUP_RESTORED_PROGRESS_ZERO", 0, restored.progress)
        assertEquals("STARTUP_RESTORED_IMAGES_ZERO", 0, restored.downloadedImages)
        assertEquals("STARTUP_NO_PAGE_LIST_CREATED", null, restored.pages)
        assertFalse("STARTUP_RESTORATION_DOES_NOT_START_DOWNLOADING", actual.isRunning)
        assertEquals("STARTUP_EXACT_MANGA_READ", 1, mangaReads.get())
        assertEquals("STARTUP_EXACT_CHAPTER_READ", 1, chapterReads.get())
        assertEquals("STARTUP_EXACT_READY_SOURCE_LOOKUP", 1, sources.readyLookups.get())
        assertEquals("STARTUP_COMPLETED_INITIALIZATION_UNSUBSCRIBED", 0, sources.readySubscribers)
        assertEquals("STARTUP_SERIALIZED_ITEM_RESTORED_ONCE", originalEntries, preferences.all)
        assertEquals("STARTUP_NO_HTTP_ATTEMPTS", 0, httpAttempts.get())
        report.put("registeredThenRestoredQueueItems", 1).put("queueProgress", restored.progress)
            .put("downloadStarted", false).put("httpAttempts", 0)
    }

    suspend fun verifyDatabaseLookupThreads(report: JSONObject) {
        verifyRestoration(report)
        report.put("mangaReadsOnMain", mangaReadsOnMain.get())
            .put("chapterReadsOnMain", chapterReadsOnMain.get())
        assertEquals("STARTUP_MANGA_LOOKUP_MUST_NOT_RUN_ON_MAIN", 0, mangaReadsOnMain.get())
        assertEquals("STARTUP_CHAPTER_LOOKUP_MUST_NOT_RUN_ON_MAIN", 0, chapterReadsOnMain.get())
    }

    suspend fun verifyCancelledAwaiter(report: JSONObject): Unit = coroutineScope {
        val actual = requireNotNull(downloader)
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { actual.awaitInitialization() }
        val survivor = async(start = CoroutineStart.UNDISPATCHED) { actual.awaitInitialization() }
        try {
            withTimeout(5_000) { while (sources.readySubscribers != 1) delay(10) }
            assertFalse("STARTUP_FIRST_AWAITER_PENDING", cancelled.isCompleted)
            assertFalse("STARTUP_SECOND_AWAITER_PENDING", survivor.isCompleted)
            cancelled.cancelAndJoin()
            assertTrue("STARTUP_FIRST_AWAITER_CANCELLED", cancelled.isCancelled)
            assertFalse("STARTUP_SECOND_AWAITER_SURVIVES_CALLER_CANCELLATION", survivor.isCompleted)
            assertEquals("STARTUP_SHARED_INITIALIZER_STILL_WAITING", 1, sources.readySubscribers)
            assertEquals("STARTUP_CANCELLATION_DOES_NOT_READ_STORE", 0, mangaReads.get())
            verifyRestoration(report)
            withTimeout(5_000) { survivor.await() }
            withTimeout(5_000) { actual.awaitInitialization() }
            assertEquals("STARTUP_SURVIVOR_DOES_NOT_REPLAY_RESTORE", 1, mangaReads.get())
            assertEquals("STARTUP_SURVIVOR_KEEPS_EXACT_QUEUE", 1, actual.queueState.value.size)
            report.put("publicAwaitCalls", 3).put("cancelledAwaiters", 1).put("successfulAwaiters", 2)
                .put("survivingAwaitersCompleted", 1)
                .put("sharedInitializerSurvivedAwaiterCancellation", true)
        } finally {
            withContext(NonCancellable) {
                sources.register()
                cancelled.cancelAndJoin()
                survivor.cancelAndJoin()
            }
        }
    }

    suspend fun verifyFailurePropagation(expected: StartupLookupFailure, report: JSONObject): Unit = coroutineScope {
        val actual = requireNotNull(downloader)
        val first = async(start = CoroutineStart.UNDISPATCHED) { startupAwaitFailure(actual) }
        val second = async(start = CoroutineStart.UNDISPATCHED) { startupAwaitFailure(actual) }
        try {
            withTimeout(5_000) { while (sources.readySubscribers != 1) delay(10) }
            assertFalse("STARTUP_FAILURE_FIRST_AWAITER_PENDING", first.isCompleted)
            assertFalse("STARTUP_FAILURE_SECOND_AWAITER_PENDING", second.isCompleted)
            assertEquals("STARTUP_FAILURE_DOES_NOT_READ_BEFORE_READY", 0, mangaReads.get())
            assertEquals("STARTUP_FAILURE_STORE_PENDING_BEFORE_READY", originalEntries, preferences.all)
            sources.register()
            assertSame("STARTUP_FIRST_AWAITER_ORIGINAL_FAILURE", expected, withTimeout(5_000) { first.await() })
            assertSame("STARTUP_SECOND_AWAITER_ORIGINAL_FAILURE", expected, withTimeout(5_000) { second.await() })
            assertSame(
                "STARTUP_LATER_AWAITER_ORIGINAL_FAILURE",
                expected,
                withTimeout(5_000) {
                    startupAwaitFailure(actual)
                },
            )
            instrumentation.waitForIdleSync()
            check(preferences.edit().commit())
            assertEquals("STARTUP_FAILURE_ATTEMPTED_ONCE", 1, mangaReads.get())
            assertEquals("STARTUP_FAILURE_LOOKUP_ATTEMPTED_ONCE", 1, sources.readyLookups.get())
            assertEquals("STARTUP_FAILURE_DID_NOT_READ_CHAPTER", 0, chapterReads.get())
            assertEquals("STARTUP_FAILURE_NO_EARLY_SOURCE_LOOKUP", 0, sources.beforeReadyLookups.get())
            assertEquals("STARTUP_FAILURE_UNSUBSCRIBED", 0, sources.readySubscribers)
            assertTrue("STARTUP_FAILURE_NO_PARTIAL_QUEUE", actual.queueState.value.isEmpty())
            assertFalse("STARTUP_FAILURE_NO_DOWNLOAD_STARTED", actual.isRunning)
            assertEquals("STARTUP_FAILURE_SERIALIZED_ENTRY_RETAINED", originalEntries, preferences.all)
            assertArrayEquals("STARTUP_FAILURE_DISK_BYTES_RETAINED", originalBytes, preferenceFile.readBytes())
            assertEquals("STARTUP_FAILURE_HTTP_ZERO", 0, httpAttempts.get())
            report.put("publicAwaitCalls", 3).put("originalFailureDeliveredToAwaiters", 3)
                .put("initializerAttempts", mangaReads.get()).put("failureLeftSerializedQueueIntact", true)
                .put("failedInitializationQueueItems", actual.queueState.value.size)
                .put("sourceReadyLookups", sources.readyLookups.get())
                .put("sourceLookupsBeforeReady", sources.beforeReadyLookups.get())
                .put("mangaReads", mangaReads.get()).put("chapterReads", chapterReads.get())
                .put("serializedEntryPreservedAfterFailure", preferences.all == originalEntries)
                .put(
                    "serializedDiskBytesPreservedAfterFailure",
                    preferenceFile.readBytes().contentEquals(originalBytes),
                )
                .put("downloadStarted", actual.isRunning).put("httpAttempts", httpAttempts.get())
        } finally {
            withContext(NonCancellable) {
                sources.register()
                first.cancelAndJoin()
                second.cancelAndJoin()
            }
        }
    }

    suspend fun verifySourcePublicationAdmission(report: JSONObject): Unit = coroutineScope {
        val actual = requireNotNull(downloader)
        val initialization = async(start = CoroutineStart.UNDISPATCHED) { actual.awaitInitialization() }
        try {
            withTimeout(5_000) { while (sources.readySubscribers != 1) delay(10) }
            report.put("beforeReadySubscriberCount", sources.readySubscribers)
            assertFalse("STARTUP_ADMISSION_SOURCE_NOT_READY", sources.isInitialized.value)
            assertEquals("STARTUP_ADMISSION_EXACT_READY_WAITER", 1, sources.readySubscribers)
            assertTrue("STARTUP_ADMISSION_INITIAL_QUEUE_EMPTY", actual.queueState.value.isEmpty())
            assertEquals("STARTUP_ADMISSION_INITIAL_SERIALIZED_ENTRY", originalEntries, preferences.all)
            assertEquals("STARTUP_ADMISSION_INITIAL_MANGA_READS", 0, mangaReads.get())
            assertEquals("STARTUP_ADMISSION_INITIAL_CHAPTER_READS", 0, chapterReads.get())
            assertEquals("STARTUP_ADMISSION_INITIAL_HTTP_ZERO", 0, httpAttempts.get())
            assertFalse("STARTUP_ADMISSION_INITIALIZER_PENDING", initialization.isCompleted)

            var immediate: StartupAdmissionSnapshot? = null
            var mainFailure: Throwable? = null
            instrumentation.runOnMainSync {
                try {
                    // The continuation cannot run between these two synchronous calls in this Main turn.
                    sources.register()
                    actual.queueChapters(manga, listOf(chapter), autoStart = false)
                    val queued = actual.queueState.value
                    immediate = StartupAdmissionSnapshot(
                        queueItems = queued.size,
                        uniqueChapterIds = queued.map { it.chapter.id }.toSet().size,
                        serializedKeys = preferences.all.size,
                        mangaReads = mangaReads.get(),
                        chapterReads = chapterReads.get(),
                        initializerPending = !initialization.isCompleted,
                        httpAttempts = httpAttempts.get(),
                        onlyOwnedChapter = queued.all { it.manga == manga && it.chapter == chapter },
                        onlyOwnedPreferenceKey = preferences.all.keys == setOf(chapter.id.toString()),
                        downloadStarted = actual.isRunning,
                    )
                } catch (error: Throwable) {
                    mainFailure = error
                }
            }
            mainFailure?.let { throw it }
            val observed = requireNotNull(immediate)
            report.put("sameMainTurnPublicationAndAdmission", true)
                .put("immediateQueueItems", observed.queueItems)
                .put("immediateUniqueChapterIds", observed.uniqueChapterIds)
                .put("immediateSerializedKeys", observed.serializedKeys)
                .put("immediateMangaReads", observed.mangaReads)
                .put("immediateChapterReads", observed.chapterReads)
                .put("initializerPending", observed.initializerPending)
            assertEquals("STARTUP_ADMISSION_IMMEDIATE_QUEUE_ONE", 1, observed.queueItems)
            assertEquals("STARTUP_ADMISSION_IMMEDIATE_UNIQUE_CHAPTER_ONE", 1, observed.uniqueChapterIds)
            assertEquals("STARTUP_ADMISSION_IMMEDIATE_SERIALIZED_KEY_ONE", 1, observed.serializedKeys)
            assertEquals("STARTUP_ADMISSION_IMMEDIATE_MANGA_READS_ZERO", 0, observed.mangaReads)
            assertEquals("STARTUP_ADMISSION_IMMEDIATE_CHAPTER_READS_ZERO", 0, observed.chapterReads)
            assertTrue("STARTUP_ADMISSION_IMMEDIATE_INITIALIZER_PENDING", observed.initializerPending)
            assertTrue("STARTUP_ADMISSION_IMMEDIATE_OWNED_CHAPTER", observed.onlyOwnedChapter)
            assertTrue("STARTUP_ADMISSION_IMMEDIATE_OWNED_PREFERENCE_KEY", observed.onlyOwnedPreferenceKey)
            assertEquals("STARTUP_ADMISSION_IMMEDIATE_HTTP_ZERO", 0, observed.httpAttempts)
            assertFalse("STARTUP_ADMISSION_IMMEDIATE_NO_DOWNLOAD", observed.downloadStarted)

            withTimeout(5_000) { initialization.await() }
            instrumentation.waitForIdleSync()
            check(preferences.edit().commit()) // UUID store only: flush restore/re-admission apply writes.
            val finalQueue = actual.queueState.value
            val finalUnique = finalQueue.map { it.chapter.id }.toSet().size
            report.put("finalQueueItems", finalQueue.size).put("finalUniqueChapterIds", finalUnique)
                .put("finalSerializedKeys", preferences.all.size)
                .put("restoreMangaReads", mangaReads.get()).put("restoreChapterReads", chapterReads.get())
                .put("httpAttempts", httpAttempts.get()).put("downloadStarted", actual.isRunning)
            assertEquals("STARTUP_ADMISSION_FINAL_UNIQUE_CHAPTER_ONE", 1, finalUnique)
            assertEquals("STARTUP_ADMISSION_FINAL_SERIALIZED_KEY_ONE", 1, preferences.all.size)
            assertEquals(
                "STARTUP_ADMISSION_FINAL_OWNED_PREFERENCE_KEY",
                setOf(chapter.id.toString()),
                preferences.all.keys,
            )
            assertTrue(
                "STARTUP_ADMISSION_FINAL_OWNED_CHAPTER",
                finalQueue.all { it.manga == manga && it.chapter == chapter },
            )
            assertTrue("STARTUP_ADMISSION_FINAL_QUEUED_ONLY", finalQueue.all { it.status == Download.State.QUEUE })
            assertTrue("STARTUP_ADMISSION_FINAL_NO_PROGRESS", finalQueue.all { it.progress == 0 && it.pages == null })
            assertEquals("STARTUP_ADMISSION_RESTORE_MANGA_READ_ONCE", 1, mangaReads.get())
            assertEquals("STARTUP_ADMISSION_RESTORE_CHAPTER_READ_ONCE", 1, chapterReads.get())
            assertEquals("STARTUP_ADMISSION_FINAL_HTTP_ZERO", 0, httpAttempts.get())
            assertFalse("STARTUP_ADMISSION_FINAL_NO_DOWNLOAD", actual.isRunning)
            // Emit the actual 2/1/1 baseline observation before this final expected regression assertion.
            assertEquals("STARTUP_NO_DUPLICATE_AFTER_SOURCE_PUBLICATION", 1, finalQueue.size)
        } finally {
            withContext(NonCancellable) {
                sources.register()
                initialization.cancelAndJoin()
            }
        }
    }

    suspend fun verifyChapterCancellationBeforeSourceRegistration(report: JSONObject): Unit = coroutineScope {
        val actual = requireNotNull(downloader)
        val initialization = async(start = CoroutineStart.UNDISPATCHED) { actual.awaitInitialization() }
        try {
            withTimeout(5_000) { while (sources.readySubscribers != 1) delay(10) }
            report.put("beforeReadySubscriberCount", sources.readySubscribers)
                .put("initialQueueItems", actual.queueState.value.size)
                .put("initialSerializedKeys", preferences.all.size)
            assertFalse("STARTUP_CANCEL_SOURCE_NOT_READY", sources.isInitialized.value)
            assertEquals("STARTUP_CANCEL_EXACT_READY_WAITER", 1, sources.readySubscribers)
            assertTrue("STARTUP_CANCEL_INITIAL_QUEUE_EMPTY", actual.queueState.value.isEmpty())
            assertEquals("STARTUP_CANCEL_INITIAL_SERIALIZED_ENTRY", originalEntries, preferences.all)
            assertEquals("STARTUP_CANCEL_INITIAL_MANGA_READS", 0, mangaReads.get())
            assertEquals("STARTUP_CANCEL_INITIAL_CHAPTER_READS", 0, chapterReads.get())
            assertEquals("STARTUP_CANCEL_INITIAL_HTTP_ZERO", 0, httpAttempts.get())
            assertFalse("STARTUP_CANCEL_INITIALIZER_PENDING", initialization.isCompleted)

            var immediate: StartupCancellationSnapshot? = null
            var mainFailure: Throwable? = null
            instrumentation.runOnMainSync {
                try {
                    actual.removeFromQueue(listOf(chapter))
                    val queued = actual.queueState.value
                    immediate = StartupCancellationSnapshot(
                        queueItems = queued.size,
                        uniqueChapterIds = queued.map { it.chapter.id }.toSet().size,
                        serializedKeys = preferences.all.size,
                        mangaReads = mangaReads.get(),
                        chapterReads = chapterReads.get(),
                        initializerPending = !initialization.isCompleted,
                        sourceStillUninitialized = !sources.isInitialized.value,
                        onlyOwnedPreferenceKeys = preferences.all.keys.all { it == chapter.id.toString() },
                        httpAttempts = httpAttempts.get(),
                        downloadStarted = actual.isRunning,
                    )
                } catch (error: Throwable) {
                    mainFailure = error
                }
            }
            mainFailure?.let { throw it }
            val observed = requireNotNull(immediate)
            report.put("cancellationBeforeSourceReady", observed.sourceStillUninitialized)
                .put("afterCancellationQueueItems", observed.queueItems)
                .put("afterCancellationUniqueChapterIds", observed.uniqueChapterIds)
                .put("afterCancellationSerializedKeys", observed.serializedKeys)
                .put("afterCancellationMangaReads", observed.mangaReads)
                .put("afterCancellationChapterReads", observed.chapterReads)
                .put("initializerPendingAfterCancellation", observed.initializerPending)
                .put("sourceStillUninitializedAfterCancellation", observed.sourceStillUninitialized)
            assertEquals("STARTUP_CANCEL_IMMEDIATE_QUEUE_EMPTY", 0, observed.queueItems)
            assertEquals("STARTUP_CANCEL_IMMEDIATE_UNIQUE_CHAPTER_EMPTY", 0, observed.uniqueChapterIds)
            assertEquals("STARTUP_CANCEL_IMMEDIATE_MANGA_READS_ZERO", 0, observed.mangaReads)
            assertEquals("STARTUP_CANCEL_IMMEDIATE_CHAPTER_READS_ZERO", 0, observed.chapterReads)
            assertTrue("STARTUP_CANCEL_IMMEDIATE_INITIALIZER_PENDING", observed.initializerPending)
            assertTrue("STARTUP_CANCEL_IMMEDIATE_SOURCE_NOT_READY", observed.sourceStillUninitialized)
            assertTrue("STARTUP_CANCEL_IMMEDIATE_ONLY_OWNED_PREFERENCE_KEYS", observed.onlyOwnedPreferenceKeys)
            assertEquals("STARTUP_CANCEL_IMMEDIATE_HTTP_ZERO", 0, observed.httpAttempts)
            assertFalse("STARTUP_CANCEL_IMMEDIATE_NO_DOWNLOAD", observed.downloadStarted)

            sources.register()
            withTimeout(5_000) { initialization.await() }
            instrumentation.waitForIdleSync()
            check(preferences.edit().commit()) // UUID store only: flush cancellation and restoration apply writes.
            val finalQueue = actual.queueState.value
            val finalIds = finalQueue.map { it.chapter.id }.toSet()
            report.put("finalQueueItems", finalQueue.size).put("finalUniqueChapterIds", finalIds.size)
                .put("finalSerializedKeys", preferences.all.size)
                .put("restoreMangaReads", mangaReads.get()).put("restoreChapterReads", chapterReads.get())
                .put("httpAttempts", httpAttempts.get()).put("downloadStarted", actual.isRunning)
            assertEquals("STARTUP_CANCEL_FINAL_UNIQUE_CHAPTERS_MATCH_QUEUE", finalQueue.size, finalIds.size)
            assertEquals("STARTUP_CANCEL_FINAL_SERIALIZED_COUNT_MATCHES_QUEUE", finalQueue.size, preferences.all.size)
            assertEquals(
                "STARTUP_CANCEL_FINAL_SERIALIZED_KEYS_MATCH_QUEUE",
                finalIds.map { it.toString() }.toSet(),
                preferences.all.keys,
            )
            assertTrue(
                "STARTUP_CANCEL_FINAL_ONLY_OWNED_CHAPTER",
                finalQueue.all { it.manga == manga && it.chapter == chapter },
            )
            assertTrue("STARTUP_CANCEL_FINAL_QUEUED_ONLY", finalQueue.all { it.status == Download.State.QUEUE })
            assertTrue("STARTUP_CANCEL_FINAL_NO_PROGRESS", finalQueue.all { it.progress == 0 && it.pages == null })
            assertEquals("STARTUP_CANCEL_FINAL_HTTP_ZERO", 0, httpAttempts.get())
            assertFalse("STARTUP_CANCEL_FINAL_NO_DOWNLOAD", actual.isRunning)
            // Record the actual baseline's restored item before this final expected regression assertion.
            assertEquals("STARTUP_CANCELLED_CHAPTER_MUST_NOT_BE_RESTORED", 0, finalQueue.size)
        } finally {
            withContext(NonCancellable) {
                sources.register()
                initialization.cancelAndJoin()
            }
        }
    }

    suspend fun close() {
        var failure: Throwable? = null
        suspend fun cleanup(action: suspend () -> Unit) {
            try {
                action()
            } catch (error: Throwable) {
                failure = startupFailure(failure, error)
            }
        }
        // Every cleanup step is attempted after setup or drain failure; no failure may bypass later owners.
        cleanup { sources.register() }
        cleanup { instrumentation.waitForIdleSync() }
        cleanup { withTimeout(5_000) { while (sources.readySubscribers != 0) delay(10) } }
        cleanup { instrumentation.waitForIdleSync() }
        for (owner in scopeOwners.asReversed()) {
            cleanup {
                val scope = startupField(owner, "scope") as CoroutineScope
                withTimeout(5_000) { requireNotNull(scope.coroutineContext[Job]).cancelAndJoin() }
            }
        }
        cleanup { chapterCache?.let { (startupField(it, "diskCache") as Closeable).close() } }
        leases.asReversed().forEach { lease -> cleanup { lease.close() } }
        cleanup {
            beforeWork?.let { expected ->
                val actual = WorkManager.getInstance(target).getWorkInfosForUniqueWork("Downloader")
                    .get(5, TimeUnit.SECONDS).associate { it.id to it.state }
                assertEquals("STARTUP_WORKER_GRAPH_UNCHANGED", expected, actual)
            }
        }
        for (name in preferenceNames) {
            cleanup {
                check(name.startsWith("$prefix-"))
                check(target.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit())
                check(target.deleteSharedPreferences(name))
            }
        }
        cleanup {
            check(root.canonicalFile == root.absoluteFile && root.parentFile == target.cacheDir.canonicalFile)
            check(root.name == prefix && root.name.startsWith("downloader-startup-"))
            val entries = root.walkTopDown().toList()
            check(entries.size <= 100 && entries.all { it.canonicalFile == it.absoluteFile })
            check(root.deleteRecursively() && !root.exists())
        }
        cleanup {
            source.client.dispatcher.executorService.shutdown()
            source.client.connectionPool.evictAll()
            source.client.cache?.close()
            assertEquals("STARTUP_NO_HTTP_DURING_CLEANUP", 0, httpAttempts.get())
        }
        failure?.let { throw it }
    }
}

private data class StartupAdmissionSnapshot(
    val queueItems: Int,
    val uniqueChapterIds: Int,
    val serializedKeys: Int,
    val mangaReads: Int,
    val chapterReads: Int,
    val initializerPending: Boolean,
    val httpAttempts: Int,
    val onlyOwnedChapter: Boolean,
    val onlyOwnedPreferenceKey: Boolean,
    val downloadStarted: Boolean,
)

private data class StartupCancellationSnapshot(
    val queueItems: Int,
    val uniqueChapterIds: Int,
    val serializedKeys: Int,
    val mangaReads: Int,
    val chapterReads: Int,
    val initializerPending: Boolean,
    val sourceStillUninitialized: Boolean,
    val onlyOwnedPreferenceKeys: Boolean,
    val httpAttempts: Int,
    val downloadStarted: Boolean,
)

private class StartupSources(
    private val source: HttpSource,
    private val lookupFailure: StartupLookupFailure?,
) : SourceManager {
    private val ready = MutableStateFlow(false)
    private val visible = MutableStateFlow<List<Source>>(emptyList())
    val beforeReadyLookups = AtomicInteger()
    val readyLookups = AtomicInteger()
    val readySubscribers: Int get() = ready.subscriptionCount.value
    override val isInitialized: StateFlow<Boolean> = ready.asStateFlow()
    override val sources: Flow<List<Source>> = visible
    override fun get(sourceKey: Long): Source? {
        check(sourceKey == source.id) { "STARTUP_UNOWNED_SOURCE_LOOKUP" }
        if (!ready.value) {
            beforeReadyLookups.incrementAndGet()
            return null
        }
        readyLookups.incrementAndGet()
        lookupFailure?.let { throw it }
        return source
    }
    override fun getOrStub(sourceKey: Long): Source = requireNotNull(get(sourceKey))
    override fun getAll(): List<Source> = visible.value
    override fun getOnlineSources(): List<HttpSource> = visible.value.filterIsInstance<HttpSource>()
    override fun getStubSources(): List<StubSource> = emptyList()
    fun register() {
        visible.value = listOf(source)
        ready.value = true
    }
}

// An owned constructor token prevents coroutine stacktrace recovery from copying this sentinel.
private class StartupLookupFailure(val owner: Any) : IllegalStateException("STARTUP_CONTROLLED_SOURCE_LOOKUP_FAILURE")

private suspend fun startupAwaitFailure(downloader: Downloader): StartupLookupFailure? = try {
    downloader.awaitInitialization()
    null
} catch (error: StartupLookupFailure) {
    error
}

private class StartupFactoryLease(private val type: Type, private val value: Any) : Closeable {
    private val registrar = Injekt.registrar

    @Suppress("UNCHECKED_CAST")
    private val factories = registrar.javaClass.getDeclaredField("factories").apply { isAccessible = true }
        .get(registrar) as ConcurrentHashMap<Type, () -> Any>
    private val original = checkNotNull(factories[type])
    private val replacement: () -> Any = { value }
    init {
        check(registrar.javaClass.name == "dev.mihon.injekt.PatchedDefaultRegister")
        check(factories.replace(type, original, replacement))
        assertSame("STARTUP_SCOPED_FACTORY_INSTALLED", replacement, factories[type])
    }
    override fun close() {
        check(factories.replace(type, replacement, original)) { "Owned startup factory changed before restoration" }
        assertSame("STARTUP_ORIGINAL_FACTORY_RESTORED", original, factories[type])
    }
}

private inline fun <reified T> startupRepository(crossinline lookup: (String, Array<out Any?>?) -> Any): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { proxy, method, arguments ->
        when (method.name) {
            "equals" -> proxy === arguments?.get(0)
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "Owned startup repository"
            else -> lookup(method.name, arguments)
        }
    } as T

private fun startupField(owner: Any, name: String): Any =
    requireNotNull(owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner))

private fun startupFailure(previous: Throwable?, next: Throwable): Throwable {
    if (previous == null) return next
    fun fatal(error: Throwable) = error is VirtualMachineError || error is ThreadDeath || error is LinkageError
    if (fatal(next) && !fatal(previous)) {
        next.addSuppressed(previous)
        return next
    }
    if (previous !== next) previous.addSuppressed(next)
    return previous
}

private fun startupPreferences(context: Context): Map<String, String> =
    File(context.applicationInfo.dataDir, "shared_prefs").walkTopDown().filter { it.isFile }.associate {
        it.name to MessageDigest.getInstance("SHA-256").digest(it.readBytes())
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 255) }
    }
