package eu.kanade.tachiyomi.data.download

import android.content.ContentResolver
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import com.hippo.unifile.UniFile
import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.domain.manga.model.getComicInfo
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.download.model.DownloadFailure
import eu.kanade.tachiyomi.data.download.model.DownloadFailureCode
import eu.kanade.tachiyomi.data.download.model.DownloadStorageException
import eu.kanade.tachiyomi.data.download.model.EmptyDownloadPagesException
import eu.kanade.tachiyomi.data.download.model.formatDownloadFailure
import eu.kanade.tachiyomi.data.library.LibraryUpdateNotifier
import eu.kanade.tachiyomi.data.notification.NotificationHandler
import eu.kanade.tachiyomi.data.translation.PendingTranslationDispatch
import eu.kanade.tachiyomi.data.translation.TranslationCache
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.UnmeteredSource
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.storage.DiskUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapMerge
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.core.archive.ZipWriter
import nl.adaptivity.xmlutil.serialization.XML
import okio.ByteString
import okio.HashingSink
import okio.blackholeSink
import okio.buffer
import okio.source
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.storage.sha256
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.TallImageSplit
import tachiyomi.core.common.util.system.logcat
import tachiyomi.core.metadata.comicinfo.COMIC_INFO_FILE
import tachiyomi.core.metadata.comicinfo.ComicInfo
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.seconds

/**
 * This class is the one in charge of downloading chapters.
 *
 * Its queue contains the list of chapters to download.
 */
class Downloader internal constructor(
    private val context: Context,
    private val provider: DownloadProvider,
    private val cache: DownloadCache,
    private val sourceManager: SourceManager = Injekt.get(),
    private val chapterCache: ChapterCache = Injekt.get(),
    private val downloadPreferences: DownloadPreferences = Injekt.get(),
    private val xml: XML = Injekt.get(),
    private val getCategories: GetCategories = Injekt.get(),
    private val getTracks: GetTracks = Injekt.get(),
    private val store: DownloadStore = DownloadStore(context),
    private val notifierFactory: () -> DownloadNotifier = { DownloadNotifier(context) },
    private val availableStorageSpace: (UniFile) -> Long = DiskUtil::getAvailableStorageSpace,
    private val formatFailure: (DownloadFailure) -> String = { formatDownloadFailure(context, it) },
    private val stopDownloadJob: () -> Unit = { DownloadJob.stop(context) },
) {

    private val chapterContent = DownloadedChapterContent(context)
    private val chapterPublisher = DownloadedChapterPublisher(context)

    /**
     * Queue where active downloads are kept.
     */
    private val _queueState = MutableStateFlow<List<Download>>(emptyList())
    val queueState = _queueState.asStateFlow()
    private val retryRevision = MutableStateFlow(0L)
    private val explicitlyRetriedIds = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    /**
     * Notifier for the downloader state and progress.
     */
    private val notifier by lazy { notifierFactory() }

    // Yakuyomi M4：翻譯引擎 glue（下載完成後就地翻譯頁圖）
    private val translationManager: TranslationManager by lazy { Injekt.get() }
    private val translationCache: TranslationCache by lazy { Injekt.get() }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var downloaderJob: Job? = null

    // Keep every draining generation independently: a cancelled, not-yet-started successor must
    // not lose the original writer from a pause/start/pause/start sequence.
    private val downloaderGenerations = mutableSetOf<Job>()
    private val workerOwnership = DownloadWorkerOwnership(this)
    private var currentWorkerSession: WorkerSession? = null

    internal class WorkerSession internal constructor(internal val lease: DownloadWorkerOwnership.Lease) {
        // Guarded by the owning Downloader's monitor. Completed generations remove themselves,
        // but their failures stay with this session even after a successor revokes its lease.
        internal val jobs = mutableSetOf<Job>()
        internal val terminalCallbacks = mutableSetOf<CompletableDeferred<Unit>>()
        internal val failures = DownloadWorkerFailure()
        internal var closingJobs: List<Job>? = null
        internal var closingCallbacks: List<CompletableDeferred<Unit>>? = null
    }

    /**
     * Whether the downloader is running.
     */
    val isRunning: Boolean
        get() = downloaderJob?.isActive ?: false

    /**
     * Whether the downloader is paused
     */
    @Volatile
    var isPaused: Boolean = false

    // Persists an explicit user pause after publishStopped() consumes isPaused, until resumed or cleared.
    @Volatile
    private var userPaused: Boolean = false

    // Guarded by this Downloader's existing monitor. These suppress only snapshot candidates;
    // a later explicit admission is already in the live queue and always wins the restore merge.
    private var initializationPending = true
    internal val isInitializationPending: Boolean
        @Synchronized
        get() = initializationPending
    private val removedChapterIdsDuringInitialization = mutableSetOf<Long>()
    private val removedMangaIdsDuringInitialization = mutableSetOf<Long>()
    private var discardRestoredDownloads = false

    private val initialization: Deferred<Unit>

    init {
        initialization = scope.async(Dispatchers.Main, start = CoroutineStart.UNDISPATCHED) {
            sourceManager.isInitialized.first { it }
            val chapters = async(Dispatchers.IO) { store.restore() }
            restoreQueue(chapters.await())
        }
        initialization.invokeOnCompletion { error ->
            finishInitialization()
            if (error != null && error !is CancellationException) {
                logcat(LogPriority.ERROR, error) { "Failed to restore download queue" }
            }
        }
    }

    suspend fun awaitInitialization() {
        initialization.await()
    }

    @Synchronized
    internal fun reserveWorker(workId: UUID, submit: () -> Unit) {
        workerOwnership.reserveAndSubmit(workId, submit)
    }

    @Synchronized
    internal fun claimWorker(workId: UUID, runAttemptCount: Int, parentJob: Job): WorkerSession? {
        val lease = workerOwnership.claim(workId, runAttemptCount, parentJob) ?: return null
        // Revocation callbacks may have re-entered claimWorker and installed a newer owner.
        if (!workerOwnership.isCurrent(lease)) return null
        val session = WorkerSession(lease)
        currentWorkerSession = session
        val predecessors = downloaderGenerations.toList()
        downloaderJob = null
        predecessors.forEach { job ->
            session.jobs += job
            job.invokeOnCompletion { synchronized(this@Downloader) { session.jobs.remove(job) } }
            job.cancel()
        }
        return session
    }

    @Synchronized
    internal fun startWorker(
        session: WorkerSession,
        retryErrors: Boolean,
        stopReason: () -> String?,
    ): Boolean {
        if (currentWorkerSession !== session || !workerOwnership.mayStart(session.lease)) return false
        val reason = stopReason()
        if (reason != null) {
            notifier.onWarning(reason)
            return false
        }
        return if (isRunning) true else start(retryErrors)
    }

    @Synchronized
    internal fun stopWorker(session: WorkerSession, reason: String): Boolean {
        if (currentWorkerSession !== session || !workerOwnership.mayControl(session.lease)) return false
        if (downloaderJob == null) {
            if (!workerOwnership.mayStart(session.lease)) return false
            notifier.onWarning(reason)
            return true
        }
        if (!isRunning) return false
        stopGeneration(reason)
        return true
    }

    internal suspend fun awaitWorker(session: WorkerSession) {
        while (true) {
            val generation = synchronized(this) {
                if (currentWorkerSession !== session || !workerOwnership.isCurrent(session.lease)) return
                downloaderJob
            } ?: return
            val joined = select {
                generation.onJoin { true }
                session.lease.revoked.onAwait { false }
                session.failures.signalled.onAwait { false }
            }
            if (!joined) return
            synchronized(this) {
                if (currentWorkerSession !== session || !workerOwnership.isCurrent(session.lease)) return
                // A reorder can replace a generation under the same monitor while join suspends.
                if (downloaderJob === generation) return
            }
        }
    }

    internal suspend fun finishWorker(session: WorkerSession) = withContext(NonCancellable) {
        val (jobs, callbacks) = synchronized(this@Downloader) {
            if (session.closingJobs == null) {
                session.closingJobs = session.jobs.toList()
                session.closingCallbacks = session.terminalCallbacks.toList()
                if (currentWorkerSession === session) {
                    currentWorkerSession = null
                    downloaderJob = null
                }
            }
            requireNotNull(session.closingJobs) to requireNotNull(session.closingCallbacks)
        }
        // Never take a snapshot of a newer owner's jobs after releasing the monitor.
        jobs.forEach { it.cancel() }
        jobs.forEach { it.join() }
        // Job.join can resume before a separately registered completion callback returns.
        // Wait for this session's failure recording, not a successor's adopted predecessors.
        callbacks.forEach { it.await() }
        synchronized(this@Downloader) {
            // A canceled writer can still change its row while draining native or provider work.
            // Restore only after it has ended, and only if no successor owns those rows now.
            for (download in queueState.value.filter { it.status == Download.State.DOWNLOADING }) {
                if (
                    !workerOwnership.isCurrent(session.lease) ||
                    currentWorkerSession != null || downloaderJob != null
                ) {
                    break
                }
                if (download.status == Download.State.DOWNLOADING && queueState.value.any { it === download }) {
                    download.status = Download.State.QUEUE
                }
            }
            workerOwnership.release(session.lease)
        }
        // Report failure only after provider cleanup, state restoration, and lease release.
        session.failures.throwIfPresent()
    }

    /**
     * Starts the downloader. It doesn't do anything if it's already running or there isn't anything
     * to download.
     *
     * @return true if the downloader is started, false otherwise.
     */
    @Synchronized
    fun start(retryErrors: Boolean = true): Boolean {
        if (isRunning || queueState.value.isEmpty()) {
            return false
        }

        val pending = queueState.value.filter { shouldResumeDownload(it.status, retryErrors) }
        if (pending.isEmpty()) return false
        isPaused = false
        userPaused = false
        launchDownloaderJob(pending, retryErrors)

        return pending.isNotEmpty()
    }

    /** Wake only the explicitly selected failed chapter, preserving all other error states. */
    @Synchronized
    fun retryFailedChapter(chapterId: Long): Boolean {
        val target = queueState.value.firstOrNull { it.chapter.id == chapterId } ?: return false
        if (target.status != Download.State.ERROR) return false
        explicitlyRetriedIds.add(chapterId)
        if (target.pages?.isEmpty() == true) {
            target.pages = null
        }
        target.status = Download.State.QUEUE
        PendingTranslationDispatch.clearStoppedForDownloadCancellation(listOf(chapterId))
        isPaused = false
        userPaused = false
        // Status belongs to each Download, not queueState. A new signal is needed even when the
        // queue list remains equal, otherwise an already running collector can miss this retry.
        retryRevision.update { it + 1 }
        return true
    }

    /**
     * Reset matching failed downloads (or all failed downloads when [chapterIds] is null) back to
     * [Download.State.QUEUE] and wake any active collector.
     *
     * @return true when a worker should be started to process queued work.
     */
    @Synchronized
    fun retryFailedDownloads(chapterIds: Set<Long>? = null): Boolean {
        val targets = queueState.value.filter {
            it.status == Download.State.ERROR && (chapterIds == null || it.chapter.id in chapterIds)
        }
        if (targets.isEmpty()) return false
        targets.forEach { target ->
            explicitlyRetriedIds.add(target.chapter.id)
            if (target.pages?.isEmpty() == true) {
                target.pages = null
            }
            target.status = Download.State.QUEUE
        }
        PendingTranslationDispatch.clearStoppedForDownloadCancellation(targets.map { it.chapter.id })
        isPaused = false
        userPaused = false
        retryRevision.update { it + 1 }
        return !isRunning && queueState.value.any { it.status == Download.State.QUEUE }
    }

    /**
     * Stops the downloader.
     */
    @Synchronized
    fun stop(reason: String? = null) {
        val jobs = downloaderGenerations.toList()
        // Detach before revocation: its callbacks may synchronously install a successor.
        downloaderJob = null
        currentWorkerSession = null
        try {
            if (reason == null) {
                workerOwnership.stopAndSubmit(stopDownloadJob)
            } else {
                workerOwnership.stopRequests()
            }
        } finally {
            jobs.forEach { it.cancel() }
        }
        publishStopped(reason) { downloaderJob == null && currentWorkerSession == null }
    }

    /** Internal completion never cancels the unique Work that may already have a successor. */
    private fun finishGeneration(owner: Job) {
        if (downloaderJob !== owner) return
        stopGeneration(null)
    }

    private fun stopGeneration(reason: String?) {
        val owner = downloaderJob
        val session = currentWorkerSession
        cancelDownloaderJob()
        publishStopped(reason) { downloaderJob === owner && currentWorkerSession === session }
    }

    private fun publishStopped(reason: String?, stillOwned: () -> Boolean) {
        queueState.value.filter { it.status == Download.State.DOWNLOADING }.forEach { download ->
            if (!stillOwned()) return
            if (download.status == Download.State.DOWNLOADING && queueState.value.any { it === download }) {
                if (reason != null) {
                    download.failWith(DownloadFailure(DownloadFailureCode.NETWORK))
                } else {
                    download.status = Download.State.QUEUE
                }
            }
        }
        if (!stillOwned()) return
        if (reason != null) {
            notifier.onWarning(reason)
            return
        }

        val paused = isPaused && queueState.value.isNotEmpty()
        isPaused = false
        if (paused) {
            notifier.onPaused()
        } else {
            notifier.onComplete()
        }
    }

    /**
     * Pauses the downloader
     */
    @Synchronized
    fun pause() {
        cancelDownloaderJob()
        queueState.value
            .filter { it.status == Download.State.DOWNLOADING }
            .forEach { it.status = Download.State.QUEUE }
        isPaused = true
        userPaused = true
    }

    /**
     * Stops active generations for a queue mutation (reorder/removal) without marking a user pause
     * or showing a "Paused" notification if no runnable items remain afterward.
     */
    @Synchronized
    internal fun pauseForMutation() {
        cancelDownloaderJob()
        queueState.value
            .filter { it.status == Download.State.DOWNLOADING }
            .forEach { it.status = Download.State.QUEUE }
        isPaused = false
    }

    @Synchronized
    internal fun snapshotActiveGenerations(): List<Job> = downloaderGenerations.toList()

    @Synchronized
    internal fun snapshotDrainingGenerations(): List<Job> = downloaderGenerations.filter { it.isCancelled }

    /**
     * Removes everything from the queue.
     */
    @Synchronized
    fun clearQueue() {
        cancelDownloaderJob()
        isPaused = false
        userPaused = false

        val removedIds = _queueState.value.map { it.chapter.id }
        internalClearQueue()
        PendingTranslationDispatch.clearStoppedForDownloadCancellation(removedIds)
        notifier.dismissProgress()
    }

    /**
     * Prepares the subscriptions to start downloading.
     */
    private fun launchDownloaderJob(pending: List<Download>, retryErrors: Boolean) {
        if (isRunning) return
        val predecessors = downloaderGenerations.toList()
        val workerSession = currentWorkerSession
        val completion = workerSession?.let { CompletableDeferred<Unit>() }
        // Worker-owned exceptions are delivered through its final drain. Standalone callers
        // retain the scope's inherited uncaught handler rather than losing an unobserved error.
        val generationContext: CoroutineContext = workerSession?.let { session ->
            CoroutineExceptionHandler { _, error -> session.failures.record(error) }
        } ?: EmptyCoroutineContext
        val next = scope.launch(context = generationContext, start = CoroutineStart.LAZY) {
            try {
                predecessors.forEach { it.join() }
                val owner = requireNotNull(currentCoroutineContext()[Job])
                owner.ensureActive()
                synchronized(this@Downloader) {
                    owner.ensureActive()
                    if (downloaderJob !== owner) return@launch
                    pending.filter { it in queueState.value && shouldResumeDownload(it.status, retryErrors) }
                        .forEach { if (it.status != Download.State.QUEUE) it.status = Download.State.QUEUE }
                    if (queueState.value.none { it.status.value <= Download.State.DOWNLOADING.value }) {
                        finishGeneration(owner)
                        return@launch
                    }
                }
                val activeDownloadsFlow = combine(
                    queueState,
                    downloadPreferences.parallelSourceLimit.changes(),
                    retryRevision,
                ) { a, b, _ -> a to b }.transformLatest { (queue, parallelCount) ->
                    while (true) {
                        val activeDownloads = queue.asSequence()
                            // Ignore completed downloads, leave them in the queue
                            .filter { it.status.value <= Download.State.DOWNLOADING.value }
                            .groupBy { it.source }
                            .toList()
                            .take(parallelCount)
                            .map { (_, downloads) -> downloads.first() }
                        emit(activeDownloads to retryRevision.value)

                        if (activeDownloads.isEmpty()) break
                        // Suspend until a download enters the ERROR state
                        val activeDownloadsErroredFlow =
                            combine(activeDownloads.map(Download::statusFlow)) { states ->
                                states.contains(Download.State.ERROR)
                            }.filter { it }
                        activeDownloadsErroredFlow.first()
                    }
                }
                    .distinctUntilChanged()

                // Use supervisorScope to cancel child jobs when the downloader job is cancelled
                supervisorScope {
                    val downloadJobs = mutableMapOf<Download, Job>()

                    activeDownloadsFlow.collectLatest { (activeDownloads, _) ->
                        // A retry can arrive before the failed coroutine has finished unwinding.
                        // Join it before launching the replacement so both cannot write the same files.
                        activeDownloads.filter { it.chapter.id in explicitlyRetriedIds }.forEach { download ->
                            withContext(NonCancellable) {
                                downloadJobs[download]?.cancelAndJoin()
                                downloadJobs.remove(download)
                                explicitlyRetriedIds.remove(download.chapter.id)
                            }
                        }
                        val downloadJobsToStop = downloadJobs.filter { it.key !in activeDownloads }
                        downloadJobsToStop.forEach { (download, job) ->
                            withContext(NonCancellable) {
                                job.cancelAndJoin()
                                downloadJobs.remove(download)
                                synchronized(this@Downloader) {
                                    if (
                                        download.status == Download.State.DOWNLOADING &&
                                        queueState.value.any { it === download }
                                    ) {
                                        download.status = Download.State.QUEUE
                                    }
                                }
                            }
                        }
                        currentCoroutineContext().ensureActive()
                        val downloadsToStart = activeDownloads.filter { it !in downloadJobs }
                        downloadsToStart.forEach { download ->
                            downloadJobs[download] = launchDownloadJob(download, owner)
                        }
                    }
                }
            } catch (error: Throwable) {
                // Re-throw the same object so generation completion remains exceptional.
                workerSession?.failures?.record(error)
                throw error
            }
        }
        downloaderGenerations += next
        downloaderJob = next
        if (workerSession != null && completion != null) {
            workerSession.jobs += next
            workerSession.terminalCallbacks += completion
        }
        next.invokeOnCompletion { error ->
            try {
                // Also retain a terminal error that arose while a generation was cancelled.
                // Signalling may resume the Worker; do it outside Downloader's monitor.
                workerSession?.failures?.record(error)
            } finally {
                synchronized(this@Downloader) {
                    downloaderGenerations.remove(next)
                    workerSession?.jobs?.remove(next)
                    if (workerSession != null && completion != null) {
                        workerSession.terminalCallbacks.remove(completion)
                    }
                }
                // The last callback action proves failure recording and bookkeeping finished.
                completion?.complete(Unit)
            }
        }
        next.start()
    }

    private fun CoroutineScope.launchDownloadJob(download: Download, owner: Job) = launchIO {
        try {
            downloadChapter(download)
        } catch (e: Throwable) {
            if (e is CancellationException || e is Error) throw e
            currentCoroutineContext().ensureActive()
            logcat(LogPriority.ERROR, e)
            val failure = DownloadFailure.fromThrowable(e)
            download.failWith(failure)
            synchronized(this@Downloader) {
                if (downloaderJob === owner) {
                    notifier.onError(
                        formatFailure(failure),
                        download.chapter.name,
                        download.manga.title,
                        download.manga.id,
                    )
                }
            }
        } finally {
            synchronized(this@Downloader) {
                // A later callback may suspend after publication. Finalize the exact committed row
                // even on cancellation, without removing or stopping an accepted replacement.
                if (download.status == Download.State.DOWNLOADED && queueState.value.any { it === download }) {
                    removeFromQueue(download)
                }
                if (downloaderJob === owner && owner.isActive && areAllDownloadsFinished()) finishGeneration(owner)
            }
        }
    }

    /**
     * Destroys the downloader subscriptions.
     */
    private fun cancelDownloaderJob() {
        downloaderGenerations.toList().forEach { it.cancel() }
    }

    /**
     * Creates a download object for every chapter and adds them to the downloads queue.
     *
     * @param manga the manga of the chapters to download.
     * @param chapters the list of chapters to download.
     * @param autoStart whether to start the downloader after enqueing the chapters.
     */
    fun queueChapters(manga: Manga, chapters: List<Chapter>, autoStart: Boolean) {
        if (chapters.isEmpty()) return

        val source = sourceManager.get(manga.source) as? HttpSource ?: return
        val chaptersToQueue = chapters.asSequence()
            // Filter out those already downloaded.
            .filter {
                provider.findReadableDownloadedChapterDir(it.name, it.scanlator, it.url, manga.title, source) == null
            }
            // Add chapters to queue from the start.
            .sortedByDescending { it.sourceOrder }
            // Create a download for each one.
            .map { Download(source, manga, it) }
            .toList()

        if (chaptersToQueue.isNotEmpty()) {
            // Source/provider lookups above can take time. Recheck membership only at admission,
            // using the same monitor as restore, removal, clearing, and queue replacement.
            val shouldStart = synchronized(this) {
                val added = addAllToQueue(chaptersToQueue)
                added && autoStart && !isRunning && !userPaused
            }

            // Start downloader if needed
            if (shouldStart) {
                val queuedDownloads = queueState.value.count { it.source !is UnmeteredSource }
                val maxDownloadsFromSource = queueState.value
                    .groupBy { it.source }
                    .filterKeys { it !is UnmeteredSource }
                    .maxOfOrNull { it.value.size }
                    ?: 0
                if (
                    queuedDownloads > DOWNLOADS_QUEUED_WARNING_THRESHOLD ||
                    maxDownloadsFromSource > CHAPTERS_PER_SOURCE_QUEUE_WARNING_THRESHOLD
                ) {
                    notifier.onWarning(
                        context.stringResource(
                            MR.strings.download_queue_size_warning,
                            context.stringResource(MR.strings.app_name),
                        ),
                        WARNING_NOTIF_TIMEOUT_MS,
                        NotificationHandler.openUrl(context, LibraryUpdateNotifier.HELP_WARNING_URL),
                    )
                }
                DownloadJob.start(context, retryErrors = false)
            }
        }
    }

    /**
     * Downloads a chapter.
     *
     * @param download the chapter to be downloaded.
     */
    private suspend fun downloadChapter(download: Download) {
        val executingJob = requireNotNull(currentCoroutineContext()[Job])
        try {
            val mangaDir = provider.getMangaDir(download.manga.title, download.source).getOrElse { e ->
                val failure = DownloadFailure.fromThrowable(e, defaultIoIsStorage = true)
                download.failWith(failure)
                notifier.onError(
                    formatFailure(failure),
                    download.chapter.name,
                    download.manga.title,
                    download.manga.id,
                )
                return
            }

            val availSpace = availableStorageSpace(mangaDir)
            if (availSpace != -1L && availSpace < MIN_DISK_SPACE) {
                val failure = DownloadFailure(DownloadFailureCode.DISK_FULL)
                download.failWith(failure)
                notifier.onError(
                    formatFailure(failure),
                    download.chapter.name,
                    download.manga.title,
                    download.manga.id,
                )
                return
            }

            val chapterDirname = provider.getChapterDirName(
                download.chapter.name,
                download.chapter.scanlator,
                download.chapter.url,
            )

            val tmpDir = mangaDir.createDirectory(chapterDirname + TMP_DIR_SUFFIX)
                ?: throw DownloadStorageException("Cannot create download staging directory")
            // If the page list already exists, start from the file
            val pageList = download.pages ?: run {
                // Otherwise, pull page list from network and add them to download object
                val pages = download.source.getPageList(download.chapter.toSChapter())

                if (pages.isEmpty()) {
                    throw EmptyDownloadPagesException(context.stringResource(MR.strings.page_list_empty_error))
                }
                // Don't trust index from source
                val reIndexedPages = pages.mapIndexed { index, page -> Page(index, page.url, page.imageUrl, page.uri) }
                download.pages = reIndexedPages
                reIndexedPages
            }

            // Pause cancels this Job and restores the row under the same monitor.
            // Keep cancellation admission and status publication atomic with that restore.
            synchronized(this@Downloader) {
                executingJob.ensureActive()
                download.status = Download.State.DOWNLOADING
            }

            // Start downloading images, consider we can have downloaded images already
            pageList.asFlow().flatMapMerge(concurrency = downloadPreferences.parallelPageLimit.get()) { page ->
                flow {
                    // Fetch image URL if necessary
                    if (page.imageUrl.isNullOrEmpty()) {
                        page.status = Page.State.LoadPage
                        try {
                            page.imageUrl = download.source.getImageUrl(page)
                        } catch (e: Throwable) {
                            if (e is CancellationException || e is Error) throw e
                            currentCoroutineContext().ensureActive()
                            page.status = Page.State.Error(e)
                        }
                    }

                    withIOContext { getOrDownloadImage(page, download, tmpDir) }
                    emit(page)
                }
                    .flowOn(Dispatchers.IO)
            }
                .collect {
                    // Do when page is downloaded.
                    notifier.onProgressChange(download)
                }

            if (download.downloadedImages != pageList.size) {
                val pageErrors = pageList.mapNotNull { (it.status as? Page.State.Error)?.error }
                val summary = DownloadFailure.mergePageFailures(pageErrors, pageList.size)
                download.failWith(summary)
                notifier.onError(
                    formatFailure(summary),
                    download.chapter.name,
                    download.manga.title,
                    download.manga.id,
                )
                return
            }

            val inventory = try {
                createComicInfoFile(
                    tmpDir,
                    download.manga,
                    download.chapter,
                    download.source,
                )

                // Never hide preserved originals behind a new readable alias, or replace a body
                // which appeared while this download was in progress. A UI presence=false result
                // alone is not authority to move or overwrite an existing container.
                provider.getValidChapterDirNames(
                    download.chapter.name,
                    download.chapter.scanlator,
                    download.chapter.url,
                )
                    .mapNotNull { mangaDir.findFile(it) }
                    .distinctBy { it.uri }
                    .forEach(chapterContent::requireMetadataOnly)

                // Only publish a fully downloaded staging container to an unoccupied destination.
                // Yakuyomi：閱讀器要「下載完產生夜讀版」的章一律存鬆散資料夾（夜讀檔要逐檔放在章節夾的 .yakuyomi 子夾）
                downloadInventory(download, tmpDir)
                    ?: throw InvalidDownloadResponse("The staged chapter no longer matches its downloaded pages")
            } catch (error: IOException) {
                if (error is InvalidDownloadResponse || error is DownloadStorageException) throw error
                throw DownloadStorageException("Failed to prepare staged download output", error)
            }
            // Ensure persisted pendingTranslate/pendingNight marks from before process death are
            // restored before choosing loose-folder vs CBZ packaging and post-download handoff.
            translationManager.ensureRestored()
            currentCoroutineContext().ensureActive()
            // Once published, the download leaves the queue. Finish the cache update and hand off
            // translation/night requests even if pause arrives while addChapter waits for its mutex.
            withContext(NonCancellable) {
                val publishedChapter = try {
                    val chapter = if (downloadPreferences.saveChaptersAsCBZ.get() &&
                        !translationManager.isPendingNight(download.chapter.id)
                    ) {
                        val finalName = if (mangaDir.findFile("$chapterDirname.cbz") == null) {
                            "$chapterDirname.cbz"
                        } else {
                            "${chapterDirname}_dl.cbz"
                        }
                        archiveChapter(mangaDir, finalName, tmpDir, inventory)
                    } else {
                        val finalName = if (mangaDir.findFile(chapterDirname) == null) {
                            chapterDirname
                        } else {
                            "${chapterDirname}_dl"
                        }
                        chapterPublisher.publish(mangaDir, tmpDir, finalName)
                    }
                    // New source images invalidate only this chapter's old derived-output indicators.
                    translationManager.forgetChapterOutputs(listOf(download.chapter.id))
                    translationCache.invalidate(download.manga.id)
                    cache.addChapter(
                        chapter.name ?: throw DownloadStorageException("Cannot identify the published chapter"),
                        mangaDir,
                        download.manga,
                        chapter,
                    )
                    chapter
                } catch (error: IOException) {
                    if (error is InvalidDownloadResponse || error is DownloadStorageException) throw error
                    throw DownloadStorageException("Failed to publish downloaded chapter", error)
                }

                download.status = Download.State.DOWNLOADED
                try {
                    if (publishedChapter.isDirectory) DiskUtil.createNoMediaFile(publishedChapter, context)

                    val translationOutcome = translationManager.onDownloadedForTranslationOutcome(
                        download.manga,
                        download.chapter,
                    )
                    if (translationOutcome != PendingTranslationDispatch.Outcome.ENQUEUED &&
                        translationManager.autoNightEligible() &&
                        !translationManager.willLiveTranslate(download.manga)
                    ) {
                        // Translated chapters schedule night rendering after their images are replaced.
                        translationManager.nightRenderAuto(download.manga, listOf(download.chapter))
                    }
                    translationManager.onDownloadedForNight(download.manga, download.chapter)
                } catch (error: Throwable) {
                    if (error is CancellationException || error is Error) throw error
                    logcat(LogPriority.ERROR, error) {
                        "Post-publication handoff failed for chapter ${download.chapter.id}"
                    }
                }
            }
        } catch (error: Throwable) {
            if (error is CancellationException || error is Error) throw error
            currentCoroutineContext().ensureActive()
            // If the page list threw, it will resume here
            logcat(LogPriority.ERROR, error)
            if (download.status != Download.State.DOWNLOADED) {
                val failure = DownloadFailure.fromThrowable(error)
                download.failWith(failure)
                notifier.onError(
                    formatFailure(failure),
                    download.chapter.name,
                    download.manga.title,
                    download.manga.id,
                )
            }
        }
    }

    /**
     * Gets the image from the filesystem if it exists or downloads it otherwise.
     *
     * @param page the page to download.
     * @param download the download of the page.
     * @param tmpDir the temporary directory of the download.
     */
    private suspend fun getOrDownloadImage(page: Page, download: Download, tmpDir: UniFile) {
        // If the image URL is empty, do nothing
        if (page.imageUrl.isNullOrEmpty()) {
            return
        }

        val digitCount = (download.pages?.size ?: 0).toString().length.coerceAtLeast(3)
        val filename = "%0${digitCount}d".format(Locale.ENGLISH, page.number)

        try {
            val staged = stagingPageImages(tmpDir, filename)
            val original = staged.original
            val hasSplitParts = original == null && (staged.images.isNotEmpty() || staged.receipt != null)
            val retrying = page.status is Page.State.Error
            val rejected = if (hasSplitParts) {
                !hasContiguousJpegParts(staged.images, filename, staged.receipt?.count)
            } else {
                retrying && staged.receipt == null && original != null &&
                    ImageUtil.findImageType { original.openInputStream() } == null
            }
            if (rejected && !retrying) {
                throw InvalidDownloadResponse("Staged split image is incomplete or unreadable")
            }

            // A legacy prefix can look complete after its last part disappears. Refresh it from the source.
            val legacy = hasSplitParts && staged.receipt == null
            val resumeSplit = hasSplitParts && !rejected && !legacy
            val readyFile = if (resumeSplit) {
                staged.images.getValue(splitPartName(filename, 1))
            } else {
                val file = when {
                    rejected || legacy -> downloadImage(
                        page,
                        download.source,
                        tmpDir,
                        filename,
                        rejectedImages = staged.versions(),
                    )
                    original != null -> original
                    chapterCache.isImageInCache(
                        page.imageUrl!!,
                    ) -> copyImageFromCache(chapterCache.getImageFile(page.imageUrl!!), tmpDir, filename)
                        ?: downloadImage(page, download.source, tmpDir, filename, forceFullResponse = true)
                    else -> downloadImage(page, download.source, tmpDir, filename)
                }
                currentCoroutineContext().ensureActive()
                splitTallImageIfNeeded(tmpDir, filename, file, staged.receipt.takeIf { original != null })
            }
            currentCoroutineContext().ensureActive()
            if (!readyFile.exists()) throw IOException("Downloaded image is unavailable after splitting")
            if (!resumeSplit) getImageExtension(readyFile)
            currentCoroutineContext().ensureActive()
            page.uri = readyFile.uri
            page.progress = 100
            page.status = Page.State.Ready
        } catch (e: Throwable) {
            if (e is CancellationException || e is Error) throw e
            currentCoroutineContext().ensureActive()
            // Mark this page as error and allow to download the remaining
            page.uri = null
            page.progress = 0
            page.status = Page.State.Error(e)
        }
    }

    /**
     * Downloads the image from network to a file in tmpDir.
     *
     * @param page the page to download.
     * @param source the source of the page.
     * @param tmpDir the temporary directory of the download.
     * @param filename the filename of the image.
     */
    private suspend fun downloadImage(
        page: Page,
        source: HttpSource,
        tmpDir: UniFile,
        filename: String,
        rejectedImages: Map<String, StagedVersion> = emptyMap(),
        forceFullResponse: Boolean = false,
    ): UniFile {
        val replacesStagedImages = rejectedImages.isNotEmpty()
        var requireFullResponse = forceFullResponse || replacesStagedImages ||
            (page.status as? Page.State.Error)?.error is InvalidDownloadResponse
        page.status = Page.State.DownloadImage
        page.progress = 0
        return flow {
            val file = tmpDir.findFile("$filename.tmp")
                ?: tmpDir.createFile("$filename.tmp")
                ?: throw IOException("Cannot create download temporary file")

            try {
                val offset = if (requireFullResponse) 0L else file.length()
                source.getImage(page, offset).use {
                    val transfer = saveDownloadImageResponse(context, it, file, offset)
                    requireFullResponse = replacesStagedImages || transfer.needsFullResponse
                    if (!transfer.complete) throw IOException("Image response did not reach a known representation end")
                    currentCoroutineContext().ensureActive()
                    val extension = getImageExtension(file)
                    currentCoroutineContext().ensureActive()
                    if (replacesStagedImages) retireRejectedStagingImages(tmpDir, filename, rejectedImages)
                    currentCoroutineContext().ensureActive()
                    renameDownloadedImage(tmpDir, file, "$filename.$extension")
                }
            } catch (e: HttpException) {
                if (e.code == 416) {
                    requireFullResponse = true
                }
                throw e
            }
            emit(file)
        }
            // Retry 3 times, waiting 2, 4 and 8 seconds between attempts.
            .retryWhen { error, attempt ->
                if (error !is CancellationException && error !is Error &&
                    error !is InvalidDownloadResponse && attempt < 3
                ) {
                    delay((2L shl attempt.toInt()).seconds)
                    true
                } else {
                    false
                }
            }
            .first()
    }

    /**
     * Copies the image from cache to file in tmpDir, or returns null for unrecognized cached bytes.
     *
     * @param cacheFile the file from cache.
     * @param tmpDir the temporary directory of the download.
     * @param filename the filename of the image.
     */
    private suspend fun copyImageFromCache(cacheFile: File, tmpDir: UniFile, filename: String): UniFile? {
        if (ImageUtil.findImageType { cacheFile.inputStream() } == null) return null
        // Delete temp file if it exists
        tmpDir.findFile("$filename.tmp")?.delete()
        val tmpFile = tmpDir.createFile("$filename.tmp") ?: return null
        cacheFile.inputStream().use { input ->
            tmpFile.openOutputStream().use { output ->
                input.copyTo(output)
            }
        }
        currentCoroutineContext().ensureActive()
        val extension = ImageUtil.findImageType { tmpFile.openInputStream() } ?: return null
        currentCoroutineContext().ensureActive()
        renameDownloadedImage(tmpDir, tmpFile, "$filename.${extension.extension}")
        cacheFile.delete()
        return tmpFile
    }

    private data class StagedVersion(val uri: Uri, val sha256: ByteString) {
        constructor(file: UniFile) : this(file.uri, file.sha256())
    }

    private data class StagedPage(
        val images: Map<String, UniFile>,
        val original: UniFile?,
        val receipt: TallImageSplit.Receipt?,
    ) {
        suspend fun versions(): Map<String, StagedVersion> = buildMap {
            images.forEach { (name, file) ->
                currentCoroutineContext().ensureActive()
                put(name, StagedVersion(file))
            }
            receipt?.file?.let { put(checkNotNull(it.name), StagedVersion(it)) }
        }
    }

    private fun stagingPageImages(directory: UniFile, pagePrefix: String): StagedPage {
        val children = directory.listFiles()?.toList() ?: throw IOException("Cannot inspect staging images")
        val receipt = TallImageSplit.receipt(children, pagePrefix)
        val splitName = Regex(Regex.escape(pagePrefix) + "__[0-9]{3,}[.]jpg")
        val files = children.filter {
            val name = it.name ?: return@filter false
            splitName.matches(name) || (name.substringBeforeLast('.') == pagePrefix && ImageUtil.isImage(name))
        }
        if (files.any { !it.isFile }) throw IOException("Staging image is no longer a file")
        val named = files.associateBy { checkNotNull(it.name) }
        if (named.size != files.size || files.map { it.uri }.toSet().size != files.size) {
            throw IOException("Staging image identities are ambiguous")
        }
        val originals = named.filterKeys { it.substringBeforeLast('.') == pagePrefix }
        val original = originals.values.singleOrNull()
        if (originals.size > 1 || (original != null && named.size > 1 && receipt == null)) {
            throw IOException("Staging page contains conflicting image names")
        }
        if (original == null && receipt != null && children.any { it.name == receipt.workName }) {
            throw IOException("Unfinished split image has no original")
        }
        return StagedPage(named, original, receipt)
    }

    private suspend fun hasContiguousJpegParts(files: Map<String, UniFile>, pagePrefix: String, count: Int?): Boolean =
        files.size >= 2 && (count == null || files.size == count) && (1..files.size).all { index ->
            currentCoroutineContext().ensureActive()
            files[splitPartName(pagePrefix, index)]?.let { isReadableSplitPart(it) } == true
        }

    private suspend fun isReadableSplitPart(file: UniFile): Boolean {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        file.openInputStream().use { BitmapFactory.decodeStream(it, null, options) }
        if (options.outMimeType != "image/jpeg" || options.outWidth <= 0 || options.outHeight <= 0) return false

        // A truncated JPEG can still report valid bounds. Check the encoder's end marker.
        return file.openInputStream().source().buffer().use { input ->
            while (input.request(DEFAULT_BUFFER_SIZE + 2L)) {
                currentCoroutineContext().ensureActive()
                input.skip(DEFAULT_BUFFER_SIZE.toLong())
            }
            if (input.buffer.size < 2) return@use false
            input.skip(input.buffer.size - 2)
            input.readShort().toInt() and 0xffff == 0xffd9
        }
    }

    private suspend fun retireRejectedStagingImages(
        directory: UniFile,
        pagePrefix: String,
        expected: Map<String, StagedVersion>,
    ) {
        val staged = stagingPageImages(directory, pagePrefix)
        // External storage can replace bytes in place while the HTTP response is in flight.
        if (staged.versions() != expected) throw InvalidDownloadResponse("Staging images changed during retry")
        val files = staged.images
        val readable = when {
            staged.original != null -> ImageUtil.findImageType { staged.original.openInputStream() } != null
            staged.receipt != null -> hasContiguousJpegParts(files, pagePrefix, staged.receipt.count)
            else -> false
        }
        if (readable) throw IOException("Rejected staging image changed during retry")

        val firstPartName = splitPartName(pagePrefix, 1)
        val firstPart = files[firstPartName]
        // Keep an invalid first part until its tails are gone. Retire a readable first part
        // before its invalid group can be mistaken for a complete split after interruption.
        val tailNames = files.keys.filterNot { it == firstPartName }
        val retirementOrder = when {
            firstPart == null -> tailNames
            isReadableSplitPart(firstPart) -> listOf(firstPartName) + tailNames
            else -> tailNames + firstPartName
        }
        for (name in retirementOrder) {
            currentCoroutineContext().ensureActive()
            val file = directory.findFile(name)
            if (file == null || !file.isFile || StagedVersion(file) != expected.getValue(name)) {
                throw InvalidDownloadResponse("Staging image changed before removal")
            }
            currentCoroutineContext().ensureActive()
            // The provider can report failure after removing the file. Check the name directly.
            file.delete()
            val remaining = directory.listFiles { _, candidate -> candidate == name }
                ?: throw IOException("Cannot verify rejected staging image removal")
            if (remaining.isNotEmpty()) throw IOException("Cannot replace rejected staging image")
        }
        staged.receipt?.file?.let { marker ->
            val name = checkNotNull(marker.name)
            val bound = directory.findFile(name)
            if (bound == null || !bound.isFile || StagedVersion(bound) != expected.getValue(name)) {
                throw InvalidDownloadResponse("Split receipt changed before removal")
            }
            currentCoroutineContext().ensureActive()
            bound.delete()
        }
        val remaining = stagingPageImages(directory, pagePrefix)
        if (remaining.images.isNotEmpty() || remaining.receipt != null) {
            throw IOException("Staging image removal was incomplete")
        }
    }

    private fun renameDownloadedImage(directory: UniFile, image: UniFile, name: String) {
        if (!image.renameTo(name) || image.name != name || directory.findFile(name)?.uri != image.uri) {
            throw InvalidDownloadResponse("Cannot publish the downloaded image")
        }
    }

    /**
     * Uses the closed file's bounded image signature, not a server-provided MIME or a default.
     * A successful HTTP response can still contain an error document instead of an image.
     *
     * @param file the file where the image is already downloaded.
     */
    private fun getImageExtension(file: UniFile): String =
        ImageUtil.findImageType { file.openInputStream() }?.extension
            ?: throw InvalidDownloadResponse("Downloaded image format is not recognized")

    internal suspend fun splitTallImageIfNeeded(
        tmpDir: UniFile,
        filenamePrefix: String,
        imageFile: UniFile,
        receipt: TallImageSplit.Receipt?,
    ): UniFile {
        if (receipt == null && !downloadPreferences.splitTallImages.get()) return imageFile
        if (!ImageUtil.splitTallImage(tmpDir, imageFile, filenamePrefix, receipt)) {
            return imageFile
        }
        if (imageFile.exists()) {
            val children = tmpDir.listFiles()?.toList()
                ?: throw IOException("Cannot inspect staging images")
            val splitName = Regex(Regex.escape(filenamePrefix) + "__[0-9]{3,}[.]jpg")
            val hasSplitArtifacts = TallImageSplit.receipt(children, filenamePrefix) != null ||
                children.any { child ->
                    val name = child.name ?: return@any false
                    splitName.matches(name) || TallImageSplit.isPageWork(name, filenamePrefix)
                }
            if (receipt != null || hasSplitArtifacts) {
                throw InvalidDownloadResponse("Split image left original file intact")
            }
            return imageFile
        }
        return tmpDir.findFile(splitPartName(filenamePrefix, 1))
            ?: throw IOException("Downloaded split image is unavailable")
    }

    private fun splitPartName(pagePrefix: String, index: Int): String =
        "${pagePrefix}__${"%03d".format(Locale.ENGLISH, index)}.jpg"

    private data class ChapterInventory(
        val archiveFiles: Map<String, UniFile>,
        val identities: Map<String, Uri>,
        val hasUnarchivedMaterial: Boolean,
    )

    /** Bind each ready page to exactly one original or its complete committed split. */
    private suspend fun downloadInventory(download: Download, tmpDir: UniFile): ChapterInventory? {
        val pages = download.pages ?: return null
        if (pages.isEmpty() || download.downloadedImages != pages.size) return null

        val prefixFormat = "%0${pages.size.toString().length.coerceAtLeast(3)}d"
        val pagesByPrefix = pages.associateBy { prefixFormat.format(Locale.ENGLISH, it.number) }
        if (pagesByPrefix.size != pages.size) return null

        val files = tmpDir.listFiles() ?: return null
        val identities = mutableMapOf<String, Uri>()
        val seenUris = mutableSetOf<Uri>()
        val groups = mutableMapOf<String, MutableList<UniFile>>()
        val archiveFiles = mutableMapOf<String, UniFile>()
        var hasUnarchivedMaterial = false
        for (file in files) {
            currentCoroutineContext().ensureActive()
            val name = file.name ?: return null
            val uri = file.uri
            if (identities.put(name, uri) != null || !seenUris.add(uri)) return null
            val receiptPrefix = TallImageSplit.receiptPrefix(name)
            if (TallImageSplit.isWorkName(name)) return null
            val prefix = receiptPrefix
                ?: name.takeIf { ImageUtil.isImage(it) }?.substringBeforeLast('.')?.substringBefore("__")
            val isFile = file.isFile
            if (prefix != null) {
                val page = pagesByPrefix[prefix] ?: return null
                if (!isFile) return rejectStagedPage(page, "Staged page contains a non-file entry")
                groups.getOrPut(prefix) { mutableListOf() }.add(file)
            } else if (chapterContent.isReadableImageFile(file)) {
                return null
            }
            if (isFile && !name.endsWith(".tmp")) {
                archiveFiles[name] = file
            } else if (receiptPrefix == null) {
                hasUnarchivedMaterial = true
            }
        }

        for ((prefix, page) in pagesByPrefix) {
            currentCoroutineContext().ensureActive()
            val group = groups[prefix] ?: return rejectStagedPage(page, "Staged page is missing")
            try {
                val receipt = TallImageSplit.receipt(group, prefix)
                if (receipt == null) {
                    val original = group.singleOrNull()
                    if (original == null || original.name?.substringBeforeLast('.') != prefix ||
                        original.uri != page.uri || ImageUtil.findImageType { original.openInputStream() } == null
                    ) {
                        return rejectStagedPage(page, "Staged page has no verifiable original or split")
                    }
                } else {
                    if (group.size - 1 != receipt.count || archiveFiles[splitPartName(prefix, 1)]?.uri != page.uri) {
                        return rejectStagedPage(page, "Staged split image is incomplete or unreadable")
                    }
                    for (index in 1..receipt.count) {
                        val part = archiveFiles[splitPartName(prefix, index)]
                        if (part == null || !isReadableSplitPart(part)) {
                            return rejectStagedPage(page, "Staged split image is incomplete or unreadable")
                        }
                    }
                }
            } catch (error: IOException) {
                return rejectStagedPage(page, "Cannot verify the staged page", error)
            }
        }
        return ChapterInventory(archiveFiles, identities, hasUnarchivedMaterial)
    }

    private suspend fun rejectStagedPage(page: Page, message: String, cause: IOException? = null): ChapterInventory? {
        currentCoroutineContext().ensureActive()
        val error = InvalidDownloadResponse(message)
        if (cause != null) error.initCause(cause)
        page.uri = null
        page.progress = 0
        page.status = Page.State.Error(error)
        return null
    }

    /**
     * Archive the chapter pages as a CBZ.
     */
    private fun archiveChapter(
        mangaDir: UniFile,
        finalName: String,
        tmpDir: UniFile,
        inventory: ChapterInventory,
    ): UniFile {
        // New random staging names avoid truncating an earlier or user-provided archive.
        val stagedName = ".yomitori-download-${UUID.randomUUID()}$TMP_DIR_SUFFIX"
        if (mangaDir.findFile(stagedName) != null) throw IOException("Archive staging name collision")
        val zip = mangaDir.createFile(stagedName) ?: throw IOException("Cannot create the staged archive")
        if (zip.name != stagedName || mangaDir.findFile(stagedName)?.uri != zip.uri) {
            throw IOException("The archive provider changed the staging name")
        }
        try {
            ZipWriter(context, zip).use { writer ->
                for ((name, file) in inventory.archiveFiles) {
                    if (!file.isFile || file.name != name || file.uri != inventory.identities.getValue(name)) {
                        throw IOException("An expected archive member changed before writing")
                    }
                    writer.write(file)
                }
            }
        } catch (error: Throwable) {
            // Only a write-stage failure is unambiguously our unfinished archive. A publication
            // failure below may already have renamed it and must retain its existing safety rules.
            try {
                if (zip.name == stagedName && mangaDir.findFile(stagedName)?.uri == zip.uri) {
                    if (!zip.delete()) throw IOException("Cannot remove the unfinished download archive")
                }
            } catch (cleanup: Exception) {
                error.addSuppressed(cleanup)
            }
            throw error
        }
        val published = chapterPublisher.publish(mangaDir, zip, finalName)
        // Leave staging intact when some of its contents were not archived or if another writer changed it.
        if (!inventory.hasUnarchivedMaterial) {
            try {
                discardArchivedStaging(tmpDir, inventory, published)
            } catch (error: Exception) {
                logcat(LogPriority.WARN, error) { "Failed to dispose of an archived staging directory" }
            }
        }
        return published
    }

    private fun discardArchivedStaging(
        directory: UniFile,
        inventory: ChapterInventory,
        archive: UniFile,
    ) {
        val archivedHashes = mutableMapOf<String, ByteString>()
        ZipInputStream(archive.openInputStream().buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val file = inventory.archiveFiles[entry.name] ?: return
                if (entry.isDirectory || entry.name in archivedHashes || !file.isFile) return
                val staged = HashingSink.sha256(blackholeSink())
                val size = file.openInputStream().source().buffer().use { it.readAll(staged) }
                val source = zip.source().buffer()
                val digest = HashingSink.sha256(blackholeSink())
                digest.buffer().use { it.write(source, size) }
                val hash = digest.hash
                if (!source.exhausted() || hash != staged.hash) return
                archivedHashes[entry.name] = hash
            }
        }
        if (archivedHashes.size != inventory.archiveFiles.size) return

        fun matches(file: UniFile, name: String): Boolean {
            if (!file.isFile || file.uri != inventory.identities[name]) return false
            val hash = archivedHashes[name]
            // Split receipts are the only unarchived files eligible for cleanup and must still be empty.
            return if (hash == null) file.openInputStream().use { it.read() == -1 } else file.sha256() == hash
        }

        val children = directory.listFiles() ?: return
        if (children.size != inventory.identities.size ||
            children.associate { it.name to it.uri } != inventory.identities
        ) {
            return
        }
        for (file in children) {
            val name = file.name ?: return
            if (name !in archivedHashes && !matches(file, name)) return
        }

        // A writer can edit an earlier page while we verify the rest of a large chapter.
        for (name in inventory.identities.keys) {
            val bound = directory.findFile(name) ?: return
            if (!matches(bound, name) || !bound.delete()) return
        }
        val uri = directory.uri
        when (uri.scheme) {
            ContentResolver.SCHEME_FILE -> {
                val path = File(uri.path ?: return).toPath()
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) Files.delete(path)
            }
            ContentResolver.SCHEME_CONTENT -> {
                // UniFile can report an empty listing when the provider query failed.
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                    uri,
                    DocumentsContract.getDocumentId(uri),
                )
                val projection = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val empty = context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    !cursor.moveToFirst() && !cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) &&
                        cursor.extras.getString(DocumentsContract.EXTRA_ERROR) == null
                }
                if (empty == true) directory.delete()
            }
        }
    }

    /**
     * Creates a ComicInfo.xml file inside the given directory.
     */
    private suspend fun createComicInfoFile(
        dir: UniFile,
        manga: Manga,
        chapter: Chapter,
        source: HttpSource,
    ) {
        val categories = getCategories.await(manga.id).map { it.name.trim() }.takeUnless { it.isEmpty() }
        val urls = getTracks.await(manga.id)
            .mapNotNull { track ->
                track.remoteUrl.takeUnless { url -> url.isBlank() }?.trim()
            }
            .plus(source.getChapterUrl(chapter.toSChapter()).trim())
            .distinct()

        val comicInfo = getComicInfo(
            manga,
            chapter,
            urls,
            categories,
            source.name,
        )

        // Remove the old file
        dir.findFile(COMIC_INFO_FILE)?.delete()
        val comicInfoFile = dir.createFile(COMIC_INFO_FILE)
            ?: throw IOException("Cannot create $COMIC_INFO_FILE")
        comicInfoFile.openOutputStream().use {
            val comicInfoString = xml.encodeToString(ComicInfo.serializer(), comicInfo)
            it.write(comicInfoString.toByteArray())
        }
    }

    /**
     * Returns true if all the queued downloads are in DOWNLOADED or ERROR state.
     */
    private fun areAllDownloadsFinished(): Boolean {
        return queueState.value.none { it.status.value <= Download.State.DOWNLOADING.value }
    }

    @Synchronized
    private fun finishInitialization() {
        // This is the shared initializer's terminal callback, not an individual awaiter's cancel.
        // Failure keeps its original exception and the store's surviving serialized entries.
        initializationPending = false
        removedChapterIdsDuringInitialization.clear()
        removedMangaIdsDuringInitialization.clear()
        discardRestoredDownloads = false
    }

    @Synchronized
    private fun restoreQueue(restored: List<Download>) {
        val current = _queueState.value
        val chapterIds = current.mapTo(mutableSetOf<Long>()) { it.chapter.id }
        val missing = if (discardRestoredDownloads) {
            emptyList()
        } else {
            restored.filter {
                it.chapter.id !in removedChapterIdsDuringInitialization &&
                    it.manga.id !in removedMangaIdsDuringInitialization &&
                    chapterIds.add(it.chapter.id)
            }
        }
        missing.forEach { it.status = Download.State.QUEUE }
        val merged = current + missing
        // One editor replaces the successful snapshot merge. restore() itself is load-only,
        // so a failing initializer never first erases the serialized queue.
        store.replaceAll(merged)
        _queueState.value = merged
    }

    @Synchronized
    private fun addAllToQueue(downloads: List<Download>): Boolean {
        val current = _queueState.value
        val existingById = current.associateBy { it.chapter.id }
        val chapterIds = current.mapTo(mutableSetOf<Long>()) { it.chapter.id }
        val accepted = downloads.filter { chapterIds.add(it.chapter.id) }
        val retried = downloads.mapNotNull { candidate ->
            existingById[candidate.chapter.id]?.takeIf { it.status == Download.State.ERROR }
        }.distinctBy { it.chapter.id }
        if (accepted.isEmpty() && retried.isEmpty()) return false

        accepted.forEach { it.status = Download.State.QUEUE }
        if (retried.isNotEmpty()) {
            retried.forEach { target ->
                explicitlyRetriedIds.add(target.chapter.id)
                if (target.pages?.isEmpty() == true) {
                    target.pages = null
                }
                target.status = Download.State.QUEUE
            }
            retryRevision.update { it + 1 }
        }
        PendingTranslationDispatch.clearStoppedForDownloadCancellation(
            (accepted + retried).map { it.chapter.id },
        )
        if (accepted.isNotEmpty()) {
            // Normal admission remains a delta write; only the initializer replaces the whole store.
            store.addAll(accepted)
            _queueState.value = current + accepted
        }
        return true
    }

    @Synchronized
    private fun removeFromQueue(download: Download) {
        val current = _queueState.value
        // A late completion must never remove the persisted key of a replacement object.
        if (current.none { it === download }) return
        if (initializationPending) removedChapterIdsDuringInitialization.add(download.chapter.id)
        explicitlyRetriedIds.remove(download.chapter.id)
        store.remove(download)
        _queueState.value = current.filterNot { it === download }
        resetRemovedDownloadStatuses(listOf(download))
    }

    @Synchronized
    fun removeFromQueue(chapters: List<Chapter>) {
        val chapterIds = chapters.mapTo(mutableSetOf<Long>()) { it.id }
        if (chapterIds.isEmpty()) return
        if (initializationPending) removedChapterIdsDuringInitialization.addAll(chapterIds)
        explicitlyRetriedIds.removeAll(chapterIds)
        val current = _queueState.value
        val removed = current.filter { it.chapter.id in chapterIds }
        // A pending restore can own a serialized row which has not reached the live queue yet.
        store.removeChapterIds(chapterIds)
        _queueState.value = current.filterNot { it.chapter.id in chapterIds }
        resetRemovedDownloadStatuses(removed)
        PendingTranslationDispatch.clearStoppedForDownloadCancellation(chapterIds)
    }

    @Synchronized
    fun removeFromQueue(manga: Manga) {
        if (initializationPending) removedMangaIdsDuringInitialization.add(manga.id)
        val current = _queueState.value
        val removed = current.filter { it.manga.id == manga.id }
        removed.forEach { explicitlyRetriedIds.remove(it.chapter.id) }
        store.removeMangaId(manga.id)
        _queueState.value = current.filterNot { it.manga.id == manga.id }
        resetRemovedDownloadStatuses(removed)
        PendingTranslationDispatch.clearStoppedForDownloadCancellation(removed.map { it.chapter.id })
    }

    @Synchronized
    private fun internalClearQueue() {
        if (initializationPending) discardRestoredDownloads = true
        val removed = _queueState.value
        explicitlyRetriedIds.clear()
        store.clear()
        _queueState.value = emptyList()
        resetRemovedDownloadStatuses(removed)
    }

    @Synchronized
    private fun resetRemovedDownloadStatuses(downloads: List<Download>) {
        // StateFlow publication can synchronously re-enter a public queue method. A subscriber
        // may explicitly re-add the very same object before this old-removal cleanup runs.
        downloads.forEach { download ->
            if (
                _queueState.value.none { it === download } &&
                (download.status == Download.State.DOWNLOADING || download.status == Download.State.QUEUE)
            ) {
                download.status = Download.State.NOT_DOWNLOADED
            }
        }
    }

    private fun persistLiveQueueOrderLocked(reordered: List<Download>) {
        if (initializationPending) {
            store.updateLiveOrderBeforeRestore(reordered)
        } else {
            store.replaceAll(reordered)
        }
    }

    private fun resumeAfterMutationLocked() {
        if (_queueState.value.isEmpty() || !start(retryErrors = false)) {
            stop()
        }
    }

    private fun sameQueueOrder(first: List<Download>, second: List<Download>): Boolean =
        first.size == second.size && first.indices.all { first[it] === second[it] }

    /**
     * Atomically moves an existing queued chapter to index 0 (resetting its own ERROR status if
     * explicitly requested) or admits a new chapter at index 0 without wiping un-restored rows.
     * Returns true when a worker should be started to process queued work.
     */
    @Synchronized
    fun moveToFrontOrEnqueue(download: Download): Boolean {
        val current = _queueState.value
        val existing = current.firstOrNull { it.chapter.id == download.chapter.id }
        val target = existing ?: download
        var statusChanged = false
        if (existing == null) {
            target.status = Download.State.QUEUE
            PendingTranslationDispatch.clearStoppedForDownloadCancellation(listOf(target.chapter.id))
            statusChanged = true
        } else if (existing.status == Download.State.ERROR) {
            explicitlyRetriedIds.add(existing.chapter.id)
            if (existing.pages?.isEmpty() == true) {
                existing.pages = null
            }
            existing.status = Download.State.QUEUE
            PendingTranslationDispatch.clearStoppedForDownloadCancellation(listOf(existing.chapter.id))
            retryRevision.update { it + 1 }
            statusChanged = true
        }

        val reordered = ArrayList<Download>(current.size + if (existing == null) 1 else 0).apply {
            add(target)
            for (live in current) {
                if (live.chapter.id != target.chapter.id) add(live)
            }
        }
        val orderChanged = !sameQueueOrder(reordered, current)
        if (orderChanged) {
            val wasRunning = isRunning
            if (wasRunning) {
                pauseForMutation()
            }
            persistLiveQueueOrderLocked(reordered)
            _queueState.value = reordered
            if (wasRunning) {
                resumeAfterMutationLocked()
            }
        }
        if (statusChanged || orderChanged) {
            isPaused = false
            userPaused = false
        }
        return !isRunning && reordered.any { it.status == Download.State.QUEUE }
    }

    /**
     * Atomically prepends [downloads] to the front of the queue without wiping un-restored rows,
     * losing concurrently added chapters, or resetting unrelated ERROR rows.
     * Returns true when a worker should be started to process queued work.
     */
    @Synchronized
    fun prependDownloads(downloads: List<Download>): Boolean {
        if (downloads.isEmpty()) return false
        val current = _queueState.value
        val currentById = current.associateBy { it.chapter.id }
        val seen = HashSet<Long>(downloads.size + current.size)
        val front = ArrayList<Download>(downloads.size)
        val newlyAddedIds = mutableListOf<Long>()
        for (download in downloads) {
            val chapterId = download.chapter.id
            if (!seen.add(chapterId)) continue
            val live = currentById[chapterId]
            if (live != null) {
                front.add(live)
            } else {
                download.status = Download.State.QUEUE
                front.add(download)
                newlyAddedIds.add(chapterId)
            }
        }
        if (front.isEmpty()) return false
        if (newlyAddedIds.isNotEmpty()) {
            PendingTranslationDispatch.clearStoppedForDownloadCancellation(newlyAddedIds)
        }
        val reordered = ArrayList<Download>(front.size + current.size).apply {
            addAll(front)
            for (live in current) {
                if (seen.add(live.chapter.id)) add(live)
            }
        }
        if (!sameQueueOrder(reordered, current)) {
            val wasRunning = isRunning
            if (wasRunning) {
                pauseForMutation()
            }
            persistLiveQueueOrderLocked(reordered)
            _queueState.value = reordered
            if (wasRunning) {
                resumeAfterMutationLocked()
            }
        }
        return !isRunning && !userPaused && reordered.any { it.status == Download.State.QUEUE }
    }

    @Synchronized
    fun updateQueue(downloads: List<Download>) {
        if (downloads.isEmpty()) {
            clearQueue()
            stop()
            return
        }

        val current = _queueState.value
        val currentById = current.associateBy { it.chapter.id }
        val seen = HashSet<Long>(current.size)
        val reordered = ArrayList<Download>(current.size)
        for (download in downloads) {
            val live = currentById[download.chapter.id] ?: continue
            if (seen.add(live.chapter.id)) {
                reordered.add(live)
            }
        }
        for (live in current) {
            if (seen.add(live.chapter.id)) {
                reordered.add(live)
            }
        }
        if (reordered.isEmpty() || sameQueueOrder(reordered, current)) return

        val wasRunning = isRunning
        if (wasRunning) {
            pauseForMutation()
        }
        persistLiveQueueOrderLocked(reordered)
        _queueState.value = reordered
        if (wasRunning) {
            resumeAfterMutationLocked()
        }
    }

    companion object {
        const val TMP_DIR_SUFFIX = "_tmp"
        const val WARNING_NOTIF_TIMEOUT_MS = 30_000L
        const val CHAPTERS_PER_SOURCE_QUEUE_WARNING_THRESHOLD = 15
        private const val DOWNLOADS_QUEUED_WARNING_THRESHOLD = 30
    }
}

// Arbitrary minimum required space to start a download: 200 MB
private const val MIN_DISK_SPACE = 200L * 1024 * 1024
