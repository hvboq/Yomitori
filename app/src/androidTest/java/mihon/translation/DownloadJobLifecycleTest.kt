package mihon.translation

import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import androidx.work.workDataOf
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadJob
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.DownloadStore
import eu.kanade.tachiyomi.data.download.Downloader
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.download.shouldResumeDownload
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.system.activeNetworkState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.repository.CategoryRepository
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
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.repository.TrackRepository
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.fullType
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.lang.reflect.Proxy
import java.lang.reflect.Type
import java.nio.file.Files
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Actual framework Worker and Downloader, with a scripted page-list cancellation boundary. */
@RunWith(AndroidJUnit4::class)
class DownloadJobLifecycleTest {
    @Test(timeout = 90_000)
    fun generationFailureFailsItsWorkerOnlyAfterOwnedDownloaderDrain(): Unit = runBlocking {
        lifecycleCase(
            "generationFailureFailsItsWorkerOnlyAfterOwnedDownloaderDrain",
            frameworkCancel = false,
            generationFailure = true,
        )
    }

    @Test(timeout = 90_000)
    fun reasonStopFinishesItsWorkerAndUnsubscribesNetworkPolicy(): Unit = runBlocking {
        lifecycleCase("reasonStopFinishesItsWorkerAndUnsubscribesNetworkPolicy", frameworkCancel = false)
    }

    @Test(timeout = 90_000)
    fun frameworkCancellationWaitsForItsOwnedDownloaderCleanup(): Unit = runBlocking {
        lifecycleCase("frameworkCancellationWaitsForItsOwnedDownloaderCleanup", frameworkCancel = true)
    }

    @Test(timeout = 90_000)
    fun pauseAtPageListReturnKeepsStoppedChapterQueuedAndRetryable(): Unit = runBlocking {
        lifecycleCase(
            "pauseAtPageListReturnKeepsStoppedChapterQueuedAndRetryable",
            frameworkCancel = false,
            pauseAtPageListReturn = true,
        )
    }
}

private suspend fun lifecycleCase(
    method: String,
    frameworkCancel: Boolean,
    pauseAtPageListReturn: Boolean = false,
    generationFailure: Boolean = false,
) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val target = instrumentation.targetContext
    check(target.packageName == "app.yomitori.yakuyomi.audit") { "WORKER_LIFECYCLE_ISOLATED_PACKAGE_REQUIRED" }
    check(InstrumentationRegistry.getArguments().getString("downloadJobLifecycleAudit") == "true") {
        "WORKER_LIFECYCLE_EXPLICIT_OPT_IN_REQUIRED"
    }
    NativeDiagnosticIdleGuard.requireIdle(target)
    check(target.activeNetworkState().isOnline) { "WORKER_LIFECYCLE_VALIDATED_NETWORK_REQUIRED" }
    val report = JSONObject().put("schemaVersion", 1).put("testMethod", method)
        .put("actualDefaultDownloadJob", true).put("actualActivity", false)
        .put("scriptedPageListGate", !pauseAtPageListReturn && !generationFailure)
        .put("scriptedPauseAtPageListReturn", pauseAtPageListReturn)
        .put("scriptedGenerationPreferenceFailure", generationFailure)
        .put("httpRequests", 0).put("imagesDownloaded", 0).put("actualRetryStart", 0)
        .put("nativeInference", false).put("liveHitomiOrLlmRequests", 0)
        .put("uniqueReplaceCalls", 0).put("cancelAllCalls", 0).put("pruneCalls", 0)
        .put("frameworkEnqueueCalls", 0).put("workerSuccessClaimed", false)
        .put("existingRawPreferencesExact", false).put("fixtureCleanupPassed", false)
        .put("terminal", false).put("passed", false)
    val admission = try {
        LifecycleAdmission.capture(target, report)
    } catch (error: Throwable) {
        report.put("terminal", true).put("passed", false).put("fixtureNotCreated", true)
            .put("failurePhase", "admission").put("failureClass", error.javaClass.simpleName)
        instrumentation.sendStatus(2, Bundle().apply { putString("downloadJobLifecycleEvidence", report.toString()) })
        throw error
    }
    val before = lifecycleStablePreferences(target)
    report.put("existingPreferenceFileCount", before.size)
    var fixture: LifecycleFixture? = null
    var observed: LifecycleObservation? = null
    var pauseObserved: LifecyclePauseObservation? = null
    var generationObserved: LifecycleGenerationFailureObservation? = null
    var failure: Throwable? = null
    try {
        check(!(pauseAtPageListReturn && generationFailure))
        fixture = LifecycleFixture(target, admission, pauseAtPageListReturn, generationFailure)
        fixture.prepare(report)
        if (generationFailure) {
            generationObserved = fixture.observeGenerationFailure(report)
        } else if (pauseAtPageListReturn) {
            pauseObserved = fixture.observePauseAtPageListReturn(report)
        } else {
            observed = fixture.observe(frameworkCancel, report)
        }
    } catch (error: Throwable) {
        failure = error
    } finally {
        withContext(NonCancellable) {
            var cleanupFailure: Throwable? = null
            suspend fun cleanup(action: suspend () -> Unit) {
                try {
                    action()
                } catch (error: Throwable) {
                    cleanupFailure = lifecycleFailure(cleanupFailure, error)
                }
            }
            cleanup { fixture?.close(report) }
            cleanup {
                val after = lifecycleStablePreferences(target)
                try {
                    assertEquals("WORKER_LIFECYCLE_ORIGINAL_PREF_INVENTORY", before.keys, after.keys)
                    before.forEach { (name, bytes) ->
                        assertArrayEquals("WORKER_LIFECYCLE_ORIGINAL_PREF_BYTES", bytes, after[name])
                    }
                    report.put("existingRawPreferencesExact", true)
                } finally {
                    lifecycleWipe(after)
                }
            }
            cleanup {
                NativeDiagnosticIdleGuard.requireIdle(target)
                report.put("nativeAndDefaultManagersIdleAfterCleanup", true)
            }
            cleanupFailure?.let { failure = lifecycleFailure(failure, it) }
            report.put("fixtureCleanupPassed", cleanupFailure == null)
        }
    }
    lifecycleWipe(before)
    if (failure == null) {
        try {
            if (generationFailure) {
                val result = requireNotNull(generationObserved)
                assertTrue(
                    "WORKER_GENERATION_FAILURE_MUST_FAIL_AFTER_DRAIN",
                    result.workState == WorkInfo.State.FAILED && result.cleanupStartedAutomatically &&
                        !result.workerFinishedWhileCleanupBlocked && result.workerAndGenerationDrained &&
                        result.sentinelVisible && result.generationFailureIsIllegalArgument &&
                        result.handlerFailuresMatchGenerationFailure && result.uncaughtHandlerCalls == 0 &&
                        result.finalStatus == Download.State.QUEUE && result.sameChapterQueued &&
                        result.retryEligibleByProductionPolicy && !result.downloaderRunning &&
                        result.policySubscribers == 0,
                )
            } else if (pauseAtPageListReturn) {
                val result = requireNotNull(pauseObserved)
                assertTrue(
                    "PAUSE_AT_PAGE_LIST_RETURN_MUST_KEEP_STOPPED_CHAPTER_QUEUED",
                    result.finalStatus == Download.State.QUEUE && result.sameChapterQueued &&
                        result.retryEligibleByProductionPolicy && !result.downloaderRunning &&
                        result.workerAndGenerationDrained && result.workFinished && result.policySubscribers == 0,
                )
            } else if (frameworkCancel) {
                val result = requireNotNull(observed)
                assertTrue(
                    "WORKER_CANCEL_MUST_DRAIN_OWNED_WRITER",
                    result.cleanupStartedAutomatically && !result.workerFinishedWhileCleanupBlocked &&
                        result.bothCompletedAfterRelease && result.sentinelVisible && result.policySubscribers == 0,
                )
            } else {
                val result = requireNotNull(observed)
                assertTrue(
                    "WORKER_REASON_STOP_MUST_FINISH",
                    result.bothCompletedAfterRelease && result.workFinished && result.policySubscribers == 0,
                )
            }
        } catch (error: Throwable) {
            failure = error
        }
    }
    report.put("terminal", true).put("passed", failure == null)
    failure?.let { report.put("failureClass", it.javaClass.simpleName) }
    instrumentation.sendStatus(2, Bundle().apply { putString("downloadJobLifecycleEvidence", report.toString()) })
    failure?.let { throw it }
}

private data class LifecycleObservation(
    val cleanupStartedAutomatically: Boolean,
    val workerFinishedWhileCleanupBlocked: Boolean,
    val bothCompletedAfterRelease: Boolean,
    val workFinished: Boolean,
    val policySubscribers: Int,
    val sentinelVisible: Boolean,
)

private data class LifecyclePauseBoundary(
    val download: Download,
    val sourceJobActiveBeforePause: Boolean,
    val sourceJobActiveAfterPause: Boolean,
    val generationActiveBeforePause: Boolean,
    val immediateStatus: Download.State,
)

private data class LifecyclePauseObservation(
    val finalStatus: Download.State,
    val sameChapterQueued: Boolean,
    val retryEligibleByProductionPolicy: Boolean,
    val downloaderRunning: Boolean,
    val workerAndGenerationDrained: Boolean,
    val workFinished: Boolean,
    val policySubscribers: Int,
)

private data class LifecycleGenerationFailureObservation(
    val workState: WorkInfo.State,
    val cleanupStartedAutomatically: Boolean,
    val workerFinishedWhileCleanupBlocked: Boolean,
    val workerAndGenerationDrained: Boolean,
    val sentinelVisible: Boolean,
    val generationFailureIsIllegalArgument: Boolean,
    val handlerFailuresMatchGenerationFailure: Boolean,
    val uncaughtHandlerCalls: Int,
    val finalStatus: Download.State,
    val sameChapterQueued: Boolean,
    val retryEligibleByProductionPolicy: Boolean,
    val downloaderRunning: Boolean,
    val policySubscribers: Int,
)

private class LifecycleFixture(
    private val target: Context,
    private val admission: LifecycleAdmission,
    private val pauseAtPageListReturn: Boolean,
    private val generationFailure: Boolean,
) {
    private val prefix = "download-job-lifecycle-" + UUID.randomUUID()
    private val names = ConcurrentHashMap.newKeySet<String>()
    private val owners = mutableListOf<Any>()
    private val leases = mutableListOf<LifecycleFactoryLease>()
    private val sourceEntered = CompletableDeferred<Unit>()
    private val imageUrlEntered = CompletableDeferred<Unit>()
    private val generationFailureCause = CompletableDeferred<Throwable?>()
    private val uncaughtGenerationFailures = Collections.synchronizedList(mutableListOf<Throwable>())
    private var originalGenerationScope: CoroutineScope? = null
    private var replacementGenerationScope: CoroutineScope? = null
    private val imageUrlCalls = AtomicInteger()
    private val cleanupEntered = CompletableDeferred<Unit>()
    private val releaseCleanup = CompletableDeferred<Unit>()
    private val workerEntered = CompletableDeferred<Job>()
    private val pausedAtPageListReturn = CompletableDeferred<LifecyclePauseBoundary>()
    private val sourceCalls = AtomicInteger()
    private val actualPauseCalls = AtomicInteger()
    private val cleanupCalls = AtomicInteger()
    private val httpCalls = AtomicInteger()
    private val forbiddenTranslations = AtomicInteger()
    private val client = OkHttpClient.Builder().addInterceptor {
        httpCalls.incrementAndGet()
        error("WORKER_LIFECYCLE_HTTP_MUST_NOT_START")
    }.build()
    private lateinit var root: File
    private lateinit var sentinel: File
    private lateinit var context: Context
    private lateinit var manager: DownloadManager
    private lateinit var downloader: Downloader
    private lateinit var sources: LifecycleSources
    private lateinit var preferences: DownloadPreferences
    private lateinit var tracking: LifecyclePreferenceStore
    private lateinit var originalInitializer: Deferred<Unit>
    private lateinit var recordingInitializer: Deferred<Unit>
    private var requestId: UUID? = null

    @Volatile
    private var capturedWorker: Job? = null
    private var capturedGeneration: Job? = null
    private var cache: ChapterCache? = null
    private var enqueued = false
    private var workerDrained = false
    private var privateScopesDrained = false

    suspend fun prepare(report: JSONObject) {
        admission.assertPreserved(null, JSONObject())
        root = File(target.cacheDir.canonicalFile, prefix)
        check(!root.exists() && root.mkdir() && root.canonicalFile.parentFile == target.cacheDir.canonicalFile)
        val files = File(root, "files").apply { check(mkdir()) }
        val cacheDir = File(root, "cache").apply { check(mkdir()) }
        sentinel = File(root, "owned-cleanup-completed")
        context = object : ContextWrapper(target) {
            override fun getFilesDir(): File = files
            override fun getCacheDir(): File = cacheDir
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                check(mode == Context.MODE_PRIVATE && name.matches(Regex("[A-Za-z0-9_.-]{1,128}")))
                val owned = "$prefix-$name"
                names += owned
                return target.getSharedPreferences(owned, mode)
            }
        }
        tracking = LifecyclePreferenceStore(AndroidPreferenceStore(context))
        preferences = DownloadPreferences(tracking).apply {
            downloadOnlyOverWifi.set(false)
            parallelSourceLimit.set(1)
            parallelPageLimit.set(1)
            splitTallImages.set(false)
        }
        withTimeout(5_000) {
            assertFalse(preferences.downloadOnlyOverWifi.get())
            assertFalse(preferences.downloadOnlyOverWifi.changes().first())
            assertEquals(1, preferences.parallelSourceLimit.get())
            assertEquals(1, preferences.parallelSourceLimit.changes().first())
        }
        assertEquals(0, policySubscribers())
        report.put("reactivePreferenceInitialEmissionsVerified", true)

        val sourceId = (UUID.randomUUID().leastSignificantBits and Long.MAX_VALUE).coerceAtLeast(10_000_000)
        val source = object : HttpSource() {
            override val id = sourceId
            override val name = "Neutral Worker lifecycle source"
            override val lang = "ja"
            override val baseUrl = "http://127.0.0.1"
            override val supportsLatest = false
            override val client = this@LifecycleFixture.client
            override suspend fun getPageList(chapter: SChapter): List<Page> {
                check(chapter.url == "/owned-lifecycle-chapter")
                assertEquals("WORKER_LIFECYCLE_SINGLE_SOURCE_CALL", 1, sourceCalls.incrementAndGet())
                sourceEntered.complete(Unit)
                if (generationFailure) {
                    return listOf(Page(0, "/owned-lifecycle-page", null))
                }
                if (pauseAtPageListReturn) {
                    val sourceJob = requireNotNull(currentCoroutineContext()[Job])
                    val generation = requireNotNull(lifecycleField(downloader, "downloaderJob").get(downloader) as Job?)
                    capturedGeneration = generation
                    val download = manager.queueState.value.single()
                    check(download.chapter.url == chapter.url && download.source === this)
                    val activeBefore = sourceJob.isActive
                    val generationActiveBefore = generation.isActive
                    check(actualPauseCalls.incrementAndGet() == 1)
                    manager.pauseDownloads()
                    // No suspension follows pause: the cancelled source returns into the product's page-list boundary.
                    val boundary = LifecyclePauseBoundary(
                        download,
                        activeBefore,
                        sourceJob.isActive,
                        generationActiveBefore,
                        download.status,
                    )
                    pausedAtPageListReturn.complete(boundary)
                    assertTrue("WORKER_PAUSE_PAGE_LIST_SOURCE_WAS_ACTIVE", boundary.sourceJobActiveBeforePause)
                    assertFalse("WORKER_PAUSE_PAGE_LIST_SOURCE_IS_CANCELLED", boundary.sourceJobActiveAfterPause)
                    assertEquals(
                        "WORKER_PAUSE_PAGE_LIST_IMMEDIATE_QUEUE",
                        Download.State.QUEUE,
                        boundary.immediateStatus,
                    )
                    return listOf(Page(0, "/owned-lifecycle-page", "http://127.0.0.1/owned-lifecycle-page"))
                }
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        cleanupEntered.complete(Unit)
                        releaseCleanup.await()
                        check(sentinel.parentFile == root && !sentinel.exists())
                        sentinel.writeBytes(byteArrayOf(0x31, 0x72, 0x45))
                        cleanupCalls.incrementAndGet()
                    }
                }
            }

            override suspend fun getImageUrl(page: Page): String {
                check(generationFailure && page.index == 0 && page.url == "/owned-lifecycle-page")
                assertEquals("WORKER_GENERATION_FAILURE_SINGLE_IMAGE_URL_CALL", 1, imageUrlCalls.incrementAndGet())
                val download = manager.queueState.value.single()
                check(download.source === this && download.status == Download.State.DOWNLOADING)
                imageUrlEntered.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) {
                        cleanupEntered.complete(Unit)
                        releaseCleanup.await()
                        check(sentinel.parentFile == root && !sentinel.exists())
                        sentinel.writeBytes(byteArrayOf(0x31, 0x72, 0x45))
                        cleanupCalls.incrementAndGet()
                    }
                }
            }
        }
        sources = LifecycleSources(source, false)
        val readySources = LifecycleSources(source, true)
        val manga = Manga.create().copy(
            id = (UUID.randomUUID().mostSignificantBits and Long.MAX_VALUE).coerceAtLeast(10_000_000),
            source = source.id,
            title = "Neutral Worker lifecycle manga",
            url = "/owned-lifecycle",
        )
        val chapter = Chapter.create().copy(
            id = manga.id xor 0x3000000000000000L,
            mangaId = manga.id,
            name = "Neutral lifecycle chapter",
            url = "/owned-lifecycle-chapter",
        )
        val getManga = GetManga(
            lifecycleRepository<MangaRepository> { method, arguments ->
                check(method == "getMangaById" && arguments?.get(0) == manga.id)
                manga
            },
        )
        val getChapter = GetChapter(
            lifecycleRepository<ChapterRepository> { method, arguments ->
                check(method == "getChapterById" && arguments?.get(0) == chapter.id)
                chapter
            },
        )
        val categories = GetCategories(
            lifecycleRepository<CategoryRepository> { _, _ ->
                error("WORKER_LIFECYCLE_CATEGORIES_MUST_NOT_START")
            },
        )
        val tracks = GetTracks(
            lifecycleRepository<TrackRepository> { _, _ ->
                error("WORKER_LIFECYCLE_TRACKS_MUST_NOT_START")
            },
        )
        val folder = object : FolderProvider {
            override fun directory(): File = files
            override fun path(): String = files.toURI().toString()
        }
        val storage = StorageManager(context, StoragePreferences(folder, InMemoryPreferenceStore())).also(owners::add)
        val provider = DownloadProvider(context, storage, LibraryPreferences(InMemoryPreferenceStore()))
        val downloads = DownloadCache(context, provider, readySources, Injekt.get(), storage).also(owners::add)
        val chapterCache = ChapterCache(context, Injekt.get()).also { cache = it }
        DownloadStore(context, sources, Injekt.get(), getManga, getChapter)
            .addAll(listOf(Download(source, manga, chapter)))
        check(context.getSharedPreferences("active_downloads", Context.MODE_PRIVATE).edit().commit())
        lease(fullType<SourceManager>().type) { sources }
        lease(fullType<DownloadPreferences>().type) { preferences }
        lease(fullType<ChapterCache>().type) { chapterCache }
        lease(fullType<GetManga>().type) { getManga }
        lease(fullType<GetChapter>().type) { getChapter }
        lease(fullType<GetCategories>().type) { categories }
        lease(fullType<GetTracks>().type) { tracks }
        lease(fullType<TranslationManager>().type) {
            forbiddenTranslations.incrementAndGet()
            error("WORKER_LIFECYCLE_TRANSLATION_MANAGER_MUST_NOT_START")
        }
        manager = DownloadManager(context, provider, downloads, categories, sources, preferences)
        downloader = lifecycleField(manager, "downloader").get(manager) as Downloader
        owners += downloader
        if (generationFailure) {
            val originalScope = lifecycleField(downloader, "scope").get(downloader) as CoroutineScope
            originalGenerationScope = originalScope
            check(requireNotNull(originalScope.coroutineContext[Job]).isActive)
            // Only this fixture's private Downloader generation scope is replaced. Its original
            // initialization still belongs to the original private scope and is drained separately.
            val handler = CoroutineExceptionHandler { _, error ->
                uncaughtGenerationFailures.add(error)
            }
            val replacementScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + handler)
            replacementGenerationScope = replacementScope
            lifecycleField(downloader, "scope").set(downloader, replacementScope)
            check(lifecycleField(downloader, "scope").get(downloader) === replacementScope)
            report.put("ownedGenerationScopeHandlerInstalled", true)
                .put("defaultOrSharedScopeReplaced", false)
        }
        @Suppress("UNCHECKED_CAST")
        val initializer = lifecycleField(downloader, "initialization").get(downloader) as Deferred<Unit>
        originalInitializer = initializer
        recordingInitializer = object : Deferred<Unit> by initializer {
            override suspend fun await() {
                val job = requireNotNull(currentCoroutineContext()[Job])
                check(job !== initializer)
                check(capturedWorker == null || capturedWorker === job) {
                    "WORKER_LIFECYCLE_ONLY_ONE_PARENT_MAY_AWAIT_OWN_INITIALIZATION"
                }
                capturedWorker = job
                workerEntered.complete(job)
                initializer.await()
            }
        }
        lifecycleField(downloader, "initialization").set(downloader, recordingInitializer)
        check(lifecycleField(downloader, "initialization").get(downloader) === recordingInitializer)
        lease(fullType<DownloadManager>().type) { manager }
        withTimeout(5_000) { while (sources.subscribers != 1) delay(10) }
        report.put("initializationDeferredDelegationInstalled", true)
    }

    suspend fun observe(frameworkCancel: Boolean, report: JSONObject): LifecycleObservation {
        val fixtureJob = currentCoroutineContext()[Job]
        val request = OneTimeWorkRequestBuilder<DownloadJob>().addTag(prefix)
            .setInputData(workDataOf("retry_errors" to false)).build()
        requestId = request.id
        enqueued = true
        report.put("frameworkEnqueueCalls", 1)
        admission.work.enqueue(request).result.get(5, TimeUnit.SECONDS)
        val parent = withTimeout(15_000) { workerEntered.await() }
        capturedWorker = parent
        assertTrue("WORKER_LIFECYCLE_REAL_PARENT_JOB_ACTIVE", parent.isActive)
        assertTrue("WORKER_LIFECYCLE_PARENT_IS_NOT_FIXTURE", parent !== fixtureJob && parent !== originalInitializer)
        awaitInfo { it.state == WorkInfo.State.RUNNING }
        assertFalse("WORKER_LIFECYCLE_SOURCE_NOT_READY_BEFORE_CAPTURE", sources.isInitialized.value)
        assertEquals("WORKER_LIFECYCLE_NO_SOURCE_BEFORE_READY", 0, sourceCalls.get())
        assertFalse("WORKER_LIFECYCLE_NO_DOWNLOAD_BEFORE_READY", manager.isRunning)
        sources.register()
        withTimeout(15_000) { sourceEntered.await() }
        val generation = requireNotNull(lifecycleField(downloader, "downloaderJob").get(downloader) as Job?)
        capturedGeneration = generation
        assertTrue("WORKER_LIFECYCLE_GENERATION_INDEPENDENT_FROM_WORKER", generation !== parent)
        assertTrue("WORKER_LIFECYCLE_GENERATION_ACTIVE", generation.isActive)
        withTimeout(5_000) { while (policySubscribers() != 1) delay(10) }
        assertTrue("WORKER_LIFECYCLE_CAPTURED_PARENT_SPANS_REAL_DOWNLOAD", parent.isActive)
        report.put("actualWorkerParentCapturedBeforeSourceReady", true)
            .put("actualWorkerParentDifferentFromFixture", true)
            .put("capturedParentSpansDownloadAndPolicyCollection", true)
            .put("sourceCalls", sourceCalls.get()).put("policySubscribersBeforeAction", policySubscribers())
            .put("actualDownloaderGenerationCaptured", true)

        var cleanupStarted: Boolean
        var workerFinishedWhileBlocked: Boolean
        if (frameworkCancel) {
            admission.work.cancelWorkById(request.id).result.get(5, TimeUnit.SECONDS)
            awaitInfo { it.state == WorkInfo.State.CANCELLED }
            cleanupStarted = lifecycleWithin(2_000) { cleanupEntered.isCompleted }
            workerFinishedWhileBlocked = parent.isCompleted
            report.put("ownFrameworkWorkCancelled", true)
        } else {
            manager.downloaderStop("Neutral lifecycle policy stop")
            withTimeout(5_000) { cleanupEntered.await() }
            cleanupStarted = true
            workerFinishedWhileBlocked = parent.isCompleted
            assertFalse("WORKER_REASON_STOP_WAITS_FOR_OWN_CLEANUP", generation.isCompleted)
        }
        releaseCleanup.complete(Unit)
        val bothCompleted = lifecycleWithin(2_000) {
            parent.isCompleted && generation.isCompleted && info().state.isFinished
        }
        val state = info().state
        val policyCount = policySubscribers()
        val sentinelVisible = sentinel.isFile && sentinel.readBytes().contentEquals(byteArrayOf(0x31, 0x72, 0x45))
        report.put("cleanupStartedAutomatically", cleanupStarted)
            .put("workerFinishedWhileCleanupBlocked", workerFinishedWhileBlocked)
            .put("workerCompletedAfterRelease", parent.isCompleted)
            .put("downloadGenerationCompletedAfterRelease", generation.isCompleted)
            .put("bothCompletedAfterRelease", bothCompleted)
            .put("workStateBeforeFixtureCleanup", state.name).put("workFinishedBeforeFixtureCleanup", state.isFinished)
            .put("policySubscribersAfterRelease", policyCount)
            .put("sentinelVisibleBeforeFixtureForcedCleanup", sentinelVisible)
            .put("sourceCleanupCallsBeforeFixtureCleanup", cleanupCalls.get())
            .put("httpRequests", httpCalls.get())
            .put("translationManagerFactoryInvocations", forbiddenTranslations.get())
        assertEquals("WORKER_LIFECYCLE_NO_HTTP", 0, httpCalls.get())
        assertEquals("WORKER_LIFECYCLE_NO_TRANSLATION_MANAGER", 0, forbiddenTranslations.get())
        return LifecycleObservation(
            cleanupStarted,
            workerFinishedWhileBlocked,
            bothCompleted,
            state.isFinished,
            policyCount,
            sentinelVisible,
        )
    }

    suspend fun observePauseAtPageListReturn(report: JSONObject): LifecyclePauseObservation {
        check(pauseAtPageListReturn)
        val fixtureJob = currentCoroutineContext()[Job]
        val request = OneTimeWorkRequestBuilder<DownloadJob>().addTag(prefix)
            .setInputData(workDataOf("retry_errors" to false)).build()
        requestId = request.id
        enqueued = true
        report.put("frameworkEnqueueCalls", 1)
        admission.work.enqueue(request).result.get(5, TimeUnit.SECONDS)
        val parent = withTimeout(15_000) { workerEntered.await() }
        capturedWorker = parent
        assertTrue("WORKER_LIFECYCLE_REAL_PARENT_JOB_ACTIVE", parent.isActive)
        assertTrue("WORKER_LIFECYCLE_PARENT_IS_NOT_FIXTURE", parent !== fixtureJob && parent !== originalInitializer)
        awaitInfo { it.state == WorkInfo.State.RUNNING }
        assertFalse("WORKER_LIFECYCLE_SOURCE_NOT_READY_BEFORE_CAPTURE", sources.isInitialized.value)
        assertEquals("WORKER_LIFECYCLE_NO_SOURCE_BEFORE_READY", 0, sourceCalls.get())
        assertFalse("WORKER_LIFECYCLE_NO_DOWNLOAD_BEFORE_READY", manager.isRunning)
        report.put("actualWorkerParentCapturedBeforeSourceReady", true)
            .put("actualWorkerParentDifferentFromFixture", true)
        sources.register()
        val boundary = withTimeout(15_000) { pausedAtPageListReturn.await() }
        val generation = requireNotNull(capturedGeneration)
        assertTrue("WORKER_LIFECYCLE_GENERATION_INDEPENDENT_FROM_WORKER", generation !== parent)
        assertTrue("WORKER_PAUSE_PAGE_LIST_GENERATION_WAS_ACTIVE", boundary.generationActiveBeforePause)
        assertTrue("WORKER_PAUSE_PAGE_LIST_SOURCE_WAS_ACTIVE", boundary.sourceJobActiveBeforePause)
        assertFalse("WORKER_PAUSE_PAGE_LIST_SOURCE_IS_CANCELLED", boundary.sourceJobActiveAfterPause)
        assertEquals("WORKER_PAUSE_PAGE_LIST_IMMEDIATE_QUEUE", Download.State.QUEUE, boundary.immediateStatus)
        val drained = lifecycleWithin(2_000) {
            parent.isCompleted && generation.isCompleted && info().state.isFinished
        }
        val state = info().state
        val finalStatus = boundary.download.status
        val queue = manager.queueState.value
        val sameChapterQueued = queue.size == 1 && queue.single() === boundary.download
        val retryEligible = shouldResumeDownload(finalStatus, retryErrors = false)
        val downloaderRunning = manager.isRunning
        val policyCount = policySubscribers()
        report.put("actualDownloaderGenerationCaptured", true)
            .put("sourceJobActiveBeforePause", boundary.sourceJobActiveBeforePause)
            .put("sourceJobActiveAfterPause", boundary.sourceJobActiveAfterPause)
            .put("actualPauseDownloadsCalls", actualPauseCalls.get())
            .put("sourceCalls", sourceCalls.get()).put("neutralPageListReturnCount", 1)
            .put("chapterStateImmediatelyAfterPause", boundary.immediateStatus.name)
            .put("chapterStateAfterWorkerDrain", finalStatus.name)
            .put("sameChapterStillInOwnedQueue", sameChapterQueued)
            .put("retryEligibleByProductionPolicy", retryEligible).put("retryErrorsPolicyArgument", false)
            .put("actualRetryStart", 0).put("actualActivity", false).put("uniqueReplaceCalls", 0)
            .put("downloaderRunningBeforeFixtureCleanup", downloaderRunning)
            .put("workerCompletedAfterSourceReturn", parent.isCompleted)
            .put("downloadGenerationCompletedAfterSourceReturn", generation.isCompleted)
            .put("workerAndGenerationDrainedBeforeFixtureCleanup", drained)
            .put("workStateBeforeFixtureCleanup", state.name).put("workFinishedBeforeFixtureCleanup", state.isFinished)
            .put("ownWorkInfoCancelledBeforeFixtureCleanup", state == WorkInfo.State.CANCELLED)
            .put("policySubscribersAfterSourceReturn", policyCount)
            .put("httpRequests", httpCalls.get())
            .put("translationManagerFactoryInvocations", forbiddenTranslations.get())
        assertEquals("WORKER_PAUSE_PAGE_LIST_SINGLE_ACTUAL_PAUSE", 1, actualPauseCalls.get())
        assertEquals("WORKER_LIFECYCLE_SINGLE_SOURCE_CALL", 1, sourceCalls.get())
        assertEquals("WORKER_LIFECYCLE_NO_HTTP", 0, httpCalls.get())
        assertEquals("WORKER_LIFECYCLE_NO_TRANSLATION_MANAGER", 0, forbiddenTranslations.get())
        return LifecyclePauseObservation(
            finalStatus,
            sameChapterQueued,
            retryEligible,
            downloaderRunning,
            drained,
            state.isFinished,
            policyCount,
        )
    }

    suspend fun observeGenerationFailure(report: JSONObject): LifecycleGenerationFailureObservation {
        check(generationFailure && !pauseAtPageListReturn)
        val fixtureJob = currentCoroutineContext()[Job]
        val request = OneTimeWorkRequestBuilder<DownloadJob>().addTag(prefix)
            .setInputData(workDataOf("retry_errors" to false)).build()
        requestId = request.id
        enqueued = true
        report.put("frameworkEnqueueCalls", 1)
        admission.work.enqueue(request).result.get(5, TimeUnit.SECONDS)
        val parent = withTimeout(15_000) { workerEntered.await() }
        capturedWorker = parent
        assertTrue("WORKER_LIFECYCLE_REAL_PARENT_JOB_ACTIVE", parent.isActive)
        assertTrue("WORKER_LIFECYCLE_PARENT_IS_NOT_FIXTURE", parent !== fixtureJob && parent !== originalInitializer)
        awaitInfo { it.state == WorkInfo.State.RUNNING }
        assertFalse("WORKER_LIFECYCLE_SOURCE_NOT_READY_BEFORE_CAPTURE", sources.isInitialized.value)
        assertEquals("WORKER_LIFECYCLE_NO_SOURCE_BEFORE_READY", 0, sourceCalls.get())
        assertFalse("WORKER_LIFECYCLE_NO_DOWNLOAD_BEFORE_READY", manager.isRunning)
        sources.register()
        withTimeout(15_000) { imageUrlEntered.await() }
        val download = manager.queueState.value.single()
        val generation = requireNotNull(lifecycleField(downloader, "downloaderJob").get(downloader) as Job?)
        capturedGeneration = generation
        assertTrue("WORKER_GENERATION_FAILURE_REAL_GENERATION_ACTIVE", generation.isActive && generation !== parent)
        assertTrue(
            "WORKER_GENERATION_FAILURE_OWNED_SCOPE_CONTAINS_GENERATION",
            requireNotNull(requireNotNull(replacementGenerationScope).coroutineContext[Job]).children.any {
                it === generation
            },
        )
        assertEquals("WORKER_GENERATION_FAILURE_ACTUAL_DOWNLOADING", Download.State.DOWNLOADING, download.status)
        withTimeout(5_000) { while (policySubscribers() != 1) delay(10) }
        generation.invokeOnCompletion { cause -> generationFailureCause.complete(cause) }
        report.put("actualWorkerParentCapturedBeforeSourceReady", true)
            .put("actualWorkerParentDifferentFromFixture", true)
            .put("capturedParentSpansDownloadAndPolicyCollection", true)
            .put("actualDownloaderGenerationCaptured", true)
            .put("sourceCalls", sourceCalls.get()).put("imageUrlCalls", imageUrlCalls.get())
            .put("policySubscribersBeforeAction", policySubscribers())
            .put("chapterStateBeforeGenerationFailure", download.status.name)

        // This is the real AndroidPreference changes() stream and real take(parallelCount)
        // generation path, not a synthetic throwing Flow or a page-list exception.
        preferences.parallelSourceLimit.set(-1)
        assertEquals(
            "WORKER_GENERATION_FAILURE_OWN_INVALID_PREFERENCE_STORED",
            -1,
            preferences.parallelSourceLimit.get(),
        )
        withTimeout(5_000) {
            assertEquals(-1, preferences.parallelSourceLimit.changes().first())
            cleanupEntered.await()
        }
        val workerFinishedWhileBlocked = parent.isCompleted
        val workStateWhileBlocked = info().state
        val generationFinishedWhileBlocked = generation.isCompleted
        report.put("ownedParallelSourceLimitChangedToInvalid", true)
            .put("realPreferenceFlowAndGenerationTakeUsed", true)
            .put("cleanupStartedAutomatically", true)
            .put("workerFinishedWhileCleanupBlocked", workerFinishedWhileBlocked)
            .put("workStateWhileCleanupBlocked", workStateWhileBlocked.name)
            .put("generationFinishedWhileCleanupBlocked", generationFinishedWhileBlocked)
        assertFalse("WORKER_GENERATION_FAILURE_GENERATION_WAITS_FOR_CHILD_CLEANUP", generationFinishedWhileBlocked)
        releaseCleanup.complete(Unit)
        withTimeout(15_000) {
            generation.join()
            parent.join()
            awaitInfo { it.state.isFinished }
        }
        val cause = withTimeout(5_000) { generationFailureCause.await() }
        val handlers = synchronized(uncaughtGenerationFailures) { uncaughtGenerationFailures.toList() }
        val handlerIdentity = handlers.all { it === cause }
        val state = info().state
        val finalStatus = download.status
        val queue = manager.queueState.value
        val sameChapterQueued = queue.size == 1 && queue.single() === download
        val retryEligible = shouldResumeDownload(finalStatus, retryErrors = false)
        val policyCount = policySubscribers()
        val stopped = !manager.isRunning
        val drained = parent.isCompleted && generation.isCompleted && state.isFinished
        val sentinelVisible = sentinel.isFile && sentinel.readBytes().contentEquals(byteArrayOf(0x31, 0x72, 0x45))
        val illegalArgument = cause is IllegalArgumentException
        report.put("generationCompletionFailureClass", cause?.javaClass?.simpleName ?: JSONObject.NULL)
            .put("generationCompletionIsIllegalArgumentException", illegalArgument)
            .put("generationFailureRetainedByActualCompletionCallback", illegalArgument)
            .put("uncaughtGenerationHandlerCalls", handlers.size)
            .put("uncaughtHandlerFailuresMatchGenerationCompletionIdentity", handlerIdentity)
            .put("sourceCleanupCallsBeforeFixtureCleanup", cleanupCalls.get())
            .put("sentinelVisibleBeforeFixtureForcedCleanup", sentinelVisible)
            .put("workerCompletedAfterRelease", parent.isCompleted)
            .put("downloadGenerationCompletedAfterRelease", generation.isCompleted)
            .put("workerAndGenerationDrainedBeforeFixtureCleanup", drained)
            .put("workStateBeforeFixtureCleanup", state.name)
            .put("workFinishedBeforeFixtureCleanup", state.isFinished)
            .put("workerFailureReportedBeforeFixtureCleanup", state == WorkInfo.State.FAILED)
            .put("workerSuccessReportedBeforeFixtureCleanup", state == WorkInfo.State.SUCCEEDED)
            .put("chapterStateAfterWorkerDrain", finalStatus.name)
            .put("sameChapterStillInOwnedQueue", sameChapterQueued)
            .put("retryEligibleByProductionPolicy", retryEligible)
            .put("retryErrorsPolicyArgument", false)
            .put("downloaderRunningBeforeFixtureCleanup", !stopped)
            .put("policySubscribersAfterRelease", policyCount)
            .put("httpRequests", httpCalls.get())
            .put("translationManagerFactoryInvocations", forbiddenTranslations.get())
        assertEquals("WORKER_LIFECYCLE_SINGLE_SOURCE_CALL", 1, sourceCalls.get())
        assertEquals("WORKER_GENERATION_FAILURE_SINGLE_IMAGE_URL_CALL", 1, imageUrlCalls.get())
        assertEquals("WORKER_GENERATION_FAILURE_SINGLE_CHILD_CLEANUP", 1, cleanupCalls.get())
        assertEquals("WORKER_LIFECYCLE_NO_HTTP", 0, httpCalls.get())
        assertEquals("WORKER_LIFECYCLE_NO_TRANSLATION_MANAGER", 0, forbiddenTranslations.get())
        return LifecycleGenerationFailureObservation(
            state,
            true,
            workerFinishedWhileBlocked,
            drained,
            sentinelVisible,
            illegalArgument,
            handlerIdentity,
            handlers.size,
            finalStatus,
            sameChapterQueued,
            retryEligible,
            !stopped,
            policyCount,
        )
    }

    suspend fun close(report: JSONObject) {
        var failure: Throwable? = null
        suspend fun cleanup(action: suspend () -> Unit) {
            try {
                action()
            } catch (error: Throwable) {
                failure = lifecycleFailure(failure, error)
            }
        }
        // The baseline does not own or cancel its Downloader, so fixture cleanup must do that explicitly.
        cleanup {
            if (enqueued) admission.work.cancelWorkById(requireNotNull(requestId)).result.get(5, TimeUnit.SECONDS)
            if (::downloader.isInitialized) downloader.pause()
            releaseCleanup.complete(Unit)
            if (::sources.isInitialized) sources.register()
            withTimeout(15_000) {
                if (enqueued && capturedWorker == null) {
                    while (capturedWorker == null &&
                        info().state !in setOf(WorkInfo.State.FAILED, WorkInfo.State.SUCCEEDED)
                    ) {
                        delay(10)
                    }
                }
                capturedGeneration?.join()
                capturedWorker?.join()
                if (enqueued) awaitInfo { it.state.isFinished }
            }
            workerDrained = !enqueued || capturedWorker?.isCompleted == true ||
                (capturedWorker == null && info().state in setOf(WorkInfo.State.FAILED, WorkInfo.State.SUCCEEDED))
            check(workerDrained && capturedGeneration?.isCompleted != false)
            report.put("ownedWorkerCoroutineDrained", true)
        }
        cleanup {
            if (
                ::downloader.isInitialized && ::originalInitializer.isInitialized &&
                ::recordingInitializer.isInitialized
            ) {
                check(workerDrained || !enqueued) { "WORKER_LIFECYCLE_REFUSES_RESTORE_BEFORE_WORKER_DRAIN" }
                check(lifecycleField(downloader, "initialization").get(downloader) === recordingInitializer)
                lifecycleField(downloader, "initialization").set(downloader, originalInitializer)
                report.put("initializationDelegateRestored", true)
            }
        }
        cleanup {
            val jobs = owners.map {
                requireNotNull((lifecycleField(it, "scope").get(it) as CoroutineScope).coroutineContext[Job])
            } + listOfNotNull(
                originalGenerationScope?.coroutineContext?.get(Job),
                replacementGenerationScope?.coroutineContext?.get(Job),
            )
            jobs.forEach { it.cancel() }
            withTimeout(15_000) { jobs.forEach { it.join() } }
            check(jobs.all { it.isCompleted })
            privateScopesDrained = true
            report.put("ownedPrivateJobsDrained", true).put("ownedDownloadGenerationDrained", true)
            val originalScope = originalGenerationScope
            val replacementScope = replacementGenerationScope
            if (originalScope != null && replacementScope != null) {
                check(generationFailure && lifecycleField(downloader, "scope").get(downloader) === replacementScope)
                check(requireNotNull(originalScope.coroutineContext[Job]).isCompleted)
                check(requireNotNull(replacementScope.coroutineContext[Job]).isCompleted)
                lifecycleField(downloader, "scope").set(downloader, originalScope)
                check(lifecycleField(downloader, "scope").get(downloader) === originalScope)
                report.put("ownedOriginalAndReplacementGenerationScopesDrained", true)
                    .put("ownedGenerationScopeRestoredAfterDrain", true)
            }
        }
        cleanup {
            check(privateScopesDrained || owners.isEmpty())
            check(!::preferences.isInitialized || policySubscribers() == 0)
            report.put("networkPolicyPreferenceUnsubscribedAfterCleanup", true)
            client.dispatcher.executorService.shutdown()
            check(client.dispatcher.executorService.awaitTermination(5, TimeUnit.SECONDS))
            client.connectionPool.evictAll()
            cache?.let { (lifecycleField(it, "diskCache").get(it) as Closeable).close() }
        }
        cleanup {
            check(workerDrained || !enqueued)
            check(privateScopesDrained || owners.isEmpty())
            val notifications = target.getSystemService(NotificationManager::class.java)
            val ownedIds = setOf(Notifications.ID_DOWNLOAD_CHAPTER_PROGRESS, Notifications.ID_DOWNLOAD_CHAPTER_ERROR)
            // Admission required no active notifications; only this owned downloader was allowed to run.
            notifications.activeNotifications.filter { it.id in ownedIds && it.tag == null }
                .forEach { notifications.cancel(it.id) }
            report.put("ownedDownloaderNotificationsRemovedAfterDrain", true)
        }
        for (lease in leases.asReversed()) {
            cleanup {
                check(workerDrained || !enqueued) { "WORKER_LIFECYCLE_REFUSES_DI_RESTORE_BEFORE_WORKER_DRAIN" }
                check(privateScopesDrained || owners.isEmpty())
                lease.close()
            }
        }
        report.put("dependencyFactoriesRestored", failure == null)
        cleanup {
            check(workerDrained || !enqueued)
            check(privateScopesDrained || owners.isEmpty())
            for (name in names) {
                check(name.startsWith("$prefix-"))
                check(target.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit())
                check(target.deleteSharedPreferences(name))
            }
            if (::root.isInitialized) {
                check(root.canonicalFile == root.absoluteFile && root.parentFile == target.cacheDir.canonicalFile)
                val entries = root.walkTopDown().toList()
                check(entries.size <= 100 && entries.all { it.canonicalFile == it.absoluteFile })
                check(root.deleteRecursively() && !root.exists())
            }
            report.put("ownedFilesAndPreferencesRemoved", true)
        }
        cleanup {
            withTimeout(5_000) { while (lifecycleNotifications(target).isNotEmpty()) delay(10) }
            admission.assertPreserved(if (enqueued) requestId else null, report)
        }
        failure?.let { throw it }
    }

    private fun info() = requireNotNull(
        admission.work.getWorkInfoById(requireNotNull(requestId)).get(5, TimeUnit.SECONDS),
    )

    private suspend fun awaitInfo(predicate: (WorkInfo) -> Boolean): WorkInfo = withTimeout(15_000) {
        while (true) {
            val value = info()
            if (predicate(value)) return@withTimeout value
            delay(10)
        }
        @Suppress("UNREACHABLE_CODE")
        error("Unreachable WorkInfo wait")
    }

    private fun policySubscribers() = tracking.active(preferences.downloadOnlyOverWifi.key())

    private fun lease(type: Type, factory: () -> Any) {
        leases += LifecycleFactoryLease(type, factory)
    }
}

private class LifecyclePreferenceStore(private val actual: PreferenceStore) : PreferenceStore by actual {
    private val subscribers = ConcurrentHashMap<String, AtomicInteger>()
    override fun getBoolean(key: String, defaultValue: Boolean): Preference<Boolean> {
        val preference = actual.getBoolean(key, defaultValue)
        val active = subscribers.getOrPut(key) { AtomicInteger() }
        return object : Preference<Boolean> by preference {
            override fun changes(): Flow<Boolean> = flow {
                active.incrementAndGet()
                try {
                    emitAll(preference.changes())
                } finally {
                    active.decrementAndGet()
                }
            }
        }
    }
    fun active(key: String) = subscribers[key]?.get() ?: 0
}

private class LifecycleSources(private val source: HttpSource, initiallyReady: Boolean) : SourceManager {
    private val ready = MutableStateFlow(initiallyReady)
    private val visible = MutableStateFlow<List<Source>>(if (initiallyReady) listOf(source) else emptyList())
    val subscribers: Int get() = ready.subscriptionCount.value
    override val isInitialized: StateFlow<Boolean> = ready.asStateFlow()
    override val sources: Flow<List<Source>> = visible
    override fun get(sourceKey: Long): Source? {
        check(sourceKey == source.id)
        check(ready.value) { "WORKER_LIFECYCLE_SOURCE_LOOKUP_BEFORE_READY" }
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

private data class LifecycleStamp(
    val state: WorkInfo.State,
    val tags: Set<String>,
    val output: Data,
    val progress: Data,
    val attempts: Int,
    val generation: Int,
    val constraints: Constraints,
    val initialDelayMillis: Long,
    val periodicity: WorkInfo.PeriodicityInfo?,
    val nextScheduleTimeMillis: Long,
    val stopReason: Int,
) {
    constructor(info: WorkInfo) : this(
        info.state, info.tags.toSet(), info.outputData, info.progress, info.runAttemptCount, info.generation,
        info.constraints, info.initialDelayMillis, info.periodicityInfo, info.nextScheduleTimeMillis, info.stopReason,
    )
}

private class LifecycleAdmission private constructor(
    private val target: Context,
    val work: WorkManager,
    private val original: Map<UUID, LifecycleStamp>,
    private val unique: Map<UUID, LifecycleStamp>,
    private val lastCancelAll: Long,
) {
    fun assertPreserved(ownedId: UUID?, report: JSONObject) {
        val current = lifecycleWork(work).filterKeys { it != ownedId }
        val currentUnique = work.getWorkInfosForUniqueWork("Downloader").get(5, TimeUnit.SECONDS)
            .associate { it.id to LifecycleStamp(it) }
        report.put("existingWorkAtPreservationCheck", lifecycleWorkDiagnostic(current, System.currentTimeMillis()))
        assertTrue(
            "WORKER_LIFECYCLE_OTHER_WORK_PUBLIC_VALUES_EXACT",
            original == current,
        )
        assertTrue(
            "WORKER_LIFECYCLE_UNIQUE_DOWNLOADER_RECORDS_EXACT",
            unique == currentUnique,
        )
        assertEquals(lastCancelAll, work.getLastCancelAllTimeMillis().get(5, TimeUnit.SECONDS))
        assertTrue(lifecycleNotifications(target).isEmpty())
        report.put("allOtherWorkIdsAndPublicValuesExact", true).put("uniqueDownloaderRecordsExact", true)
            .put("cancelAllTimeUnchanged", true).put("originalNotificationsPreserved", true)
    }
    companion object {
        fun capture(target: Context, report: JSONObject): LifecycleAdmission {
            val work = WorkManager.getInstance(target)
            val original = lifecycleWork(work)
            val unique = work.getWorkInfosForUniqueWork("Downloader").get(5, TimeUnit.SECONDS)
                .associate { it.id to LifecycleStamp(it) }
            val now = System.currentTimeMillis()
            val notifications = lifecycleNotifications(target).size
            val requiredHeadroomMillis = 90_000L + 60_000L
            val unsafe = original.values.count { stamp ->
                !stamp.state.isFinished && !(
                    stamp.state == WorkInfo.State.ENQUEUED && stamp.periodicity != null &&
                        lifecycleKnownPeriodicKind(stamp.tags) != null &&
                        stamp.nextScheduleTimeMillis != Long.MAX_VALUE &&
                        stamp.nextScheduleTimeMillis >= now + requiredHeadroomMillis
                    )
            }
            val accepted = unsafe == 0 && unique.values.all { it.state.isFinished } && notifications == 0
            val safelyDeferred = original.values.count { !it.state.isFinished } - unsafe
            report.put("existingWorkAtAdmission", lifecycleWorkDiagnostic(original, now))
                .put("admissionRequiredScheduleHeadroomMillis", requiredHeadroomMillis)
                .put("admissionUnsafeUnfinishedWorkCount", unsafe)
                .put("admissionSafelyDeferredPeriodicWorkCount", safelyDeferred)
                .put("admissionUniqueDownloaderUnfinishedCount", unique.values.count { !it.state.isFinished })
                .put("admissionActiveNotificationCount", notifications)
                .put("admissionPassed", accepted)
            check(accepted) { "WORKER_LIFECYCLE_EXISTING_WORK_OR_NOTIFICATION_BUSY" }
            return LifecycleAdmission(
                target,
                work,
                original,
                unique,
                work.getLastCancelAllTimeMillis().get(5, TimeUnit.SECONDS),
            )
        }
    }
}

// These are the only PeriodicWorkRequest builders in the application. Pending unknown work is never admitted.
private val lifecyclePeriodicKinds = mapOf(
    "eu.kanade.tachiyomi.data.backup.create.BackupCreateJob" to "automatic_backup",
    "eu.kanade.tachiyomi.data.library.LibraryUpdateJob" to "automatic_library_update",
    "eu.kanade.tachiyomi.data.translation.TranslationHeartbeatJob" to "translation_heartbeat",
)

private fun lifecycleKnownPeriodicKind(tags: Set<String>): String? {
    val matching = lifecyclePeriodicKinds.filterKeys { it in tags }.values
    return matching.singleOrNull()
}

/** Only fixed product categories and aggregate scheduling numbers; no work IDs, tags, Data, or inputs are exported. */
private fun lifecycleWorkDiagnostic(values: Map<UUID, LifecycleStamp>, now: Long): JSONObject {
    val groups = values.values.groupBy { stamp ->
        val kind = lifecycleKnownPeriodicKind(stamp.tags) ?: when {
            DownloadJob::class.java.name in stamp.tags -> "downloader"
            "eu.kanade.tachiyomi.data.translation.TranslationJob" in stamp.tags -> "translator"
            stamp.periodicity != null -> "other_periodic"
            else -> "other_one_time"
        }
        Triple(kind, stamp.state, stamp.periodicity != null)
    }
    val summarized = JSONArray()
    groups.entries.sortedBy { "${it.key.first}:${it.key.second.name}:${it.key.third}" }.forEach { (key, stamps) ->
        val scheduled = stamps.map { it.nextScheduleTimeMillis }.filter { it > 0 && it != Long.MAX_VALUE }
        summarized.put(
            JSONObject().put("kind", key.first).put("state", key.second.name).put("periodic", key.third)
                .put("count", stamps.size).put("finiteScheduleCount", scheduled.size)
                .put("minimumNextScheduleInMillis", scheduled.minOrNull()?.minus(now) ?: JSONObject.NULL)
                .put("maximumNextScheduleInMillis", scheduled.maxOrNull()?.minus(now) ?: JSONObject.NULL),
        )
    }
    return JSONObject().put("total", values.size)
        .put("running", values.values.count { it.state == WorkInfo.State.RUNNING })
        .put("unfinished", values.values.count { !it.state.isFinished }).put("groups", summarized)
}

private fun lifecycleWork(work: WorkManager) = work.getWorkInfos(
    WorkQuery.Builder.fromStates(WorkInfo.State.entries.toList()).build(),
).get(5, TimeUnit.SECONDS).associate { it.id to LifecycleStamp(it) }

private fun lifecycleNotifications(context: Context) = context.getSystemService(NotificationManager::class.java)
    .activeNotifications.mapTo(mutableSetOf()) { it.key }

private class LifecycleFactoryLease(private val type: Type, private val replacement: () -> Any) : Closeable {
    private val registrar = Injekt.registrar

    @Suppress("UNCHECKED_CAST")
    private val factories = registrar.javaClass.getDeclaredField("factories").apply { isAccessible = true }
        .get(registrar) as ConcurrentHashMap<Type, () -> Any>
    private val original = checkNotNull(factories[type])
    init {
        check(registrar.javaClass.name == "dev.mihon.injekt.PatchedDefaultRegister")
        check(factories.replace(type, original, replacement))
    }
    override fun close() {
        check(factories.replace(type, replacement, original))
    }
}

private inline fun <reified T> lifecycleRepository(crossinline lookup: (String, Array<out Any?>?) -> Any): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { proxy, method, arguments ->
        when (method.name) {
            "equals" -> proxy === arguments?.get(0)
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "Owned Worker lifecycle repository"
            else -> lookup(method.name, arguments)
        }
    } as T

private fun lifecycleField(owner: Any, name: String) =
    owner.javaClass.getDeclaredField(name).apply { isAccessible = true }

private suspend fun lifecycleWithin(milliseconds: Long, condition: () -> Boolean): Boolean =
    withTimeoutOrNull(milliseconds) {
        while (!condition()) delay(10)
        true
    } ?: false

private fun lifecycleFailure(previous: Throwable?, next: Throwable): Throwable =
    previous?.apply { if (this !== next) addSuppressed(next) } ?: next

private suspend fun lifecycleStablePreferences(context: Context): Map<String, ByteArray> = withTimeout(10_000) {
    var previous = emptyMap<String, ByteArray>()
    var captured = false
    try {
        while (true) {
            val current = lifecycleRawPreferences(context)
            if (captured && previous.keys == current.keys && previous.all { (name, bytes) ->
                    bytes.contentEquals(current[name])
                }
            ) {
                lifecycleWipe(previous)
                return@withTimeout current
            }
            lifecycleWipe(previous)
            previous = current
            captured = true
            delay(100)
        }
        @Suppress("UNREACHABLE_CODE")
        error("Unreachable preference capture")
    } finally {
        lifecycleWipe(previous)
    }
}

private fun lifecycleRawPreferences(context: Context): Map<String, ByteArray> {
    val directory = File(context.applicationInfo.dataDir, "shared_prefs").canonicalFile
    check(directory.isDirectory && !Files.isSymbolicLink(directory.toPath()))
    val files = requireNotNull(directory.listFiles()).sortedBy { it.name }
    check(files.size <= 256)
    val result = linkedMapOf<String, ByteArray>()
    try {
        var total = 0
        for (file in files) {
            check(file.isFile && !Files.isSymbolicLink(file.toPath()) && file.canonicalFile.parentFile == directory)
            val raw = file.inputStream().use { input ->
                LifecycleBytes().use { output ->
                    val buffer = ByteArray(8192)
                    try {
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            check(output.size() + count <= 4 * 1024 * 1024)
                            output.write(buffer, 0, count)
                        }
                        output.toByteArray()
                    } finally {
                        buffer.fill(0)
                        output.wipe()
                    }
                }
            }
            result[file.name] = raw
            total += raw.size
            check(total <= 32 * 1024 * 1024)
        }
        check(files.map { it.name } == requireNotNull(directory.listFiles()).map { it.name }.sorted())
        return result
    } catch (error: Throwable) {
        lifecycleWipe(result)
        throw error
    }
}

private class LifecycleBytes : ByteArrayOutputStream() {
    fun wipe() {
        buf.fill(0)
        reset()
    }
}

private fun lifecycleWipe(values: Map<String, ByteArray>) = values.values.forEach { it.fill(0) }
