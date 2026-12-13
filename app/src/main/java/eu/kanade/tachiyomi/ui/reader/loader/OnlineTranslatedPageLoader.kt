package eu.kanade.tachiyomi.ui.reader.loader

import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.translation.PageProcessingReason
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import eu.kanade.tachiyomi.data.translation.toGlossaryKey
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.translation.service.TranslationPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.ConcurrentHashMap

/** HTTP image loading and selected-page OCR are deliberately different entry points. */
internal class OnlineTranslatedPageLoader(
    private val delegate: HttpPageLoader,
    private val chapter: ReaderChapter,
    private val manga: Manga,
    private val context: Context,
    cache: OnlinePageCache? = null,
    private val translate: (suspend (StoredPage) -> PageTranslator.SinglePageOutcome)? = null,
) : PageLoader(), SelectedPageTranslationController {
    override val owner: PageLoader get() = this
    data class StoredPage(val chapterDir: UniFile, val pageFile: UniFile)

    enum class Stage { WAITING_IMAGE, CAPTURING, TRANSLATING, FINISHED, FAILED, STORED_PARTIAL }

    data class Progress(
        val page: ReaderPage,
        val stage: Stage,
        val result: PageTranslator.SinglePageResult? = null,
        val retryVersion: Long = 0L,
        val failureCode: TranslationFailureCode? = null,
        val skipReason: PageProcessingReason? = null,
        val failureHttpCode: Int? = null,
    ) {
        val pageIndex: Int get() = page.index

        /** Bind progress to the selection that requested it, before showing state or a result. */
        fun matchesSelection(
            selectedPage: ReaderPage,
            retryVersion: Long,
            activeLoader: PageLoader,
            activeChapter: ReaderChapter?,
            currentChapter: ReaderChapter?,
        ): Boolean = page === selectedPage && this.retryVersion == retryVersion &&
            activeChapter != null && currentChapter === activeChapter &&
            page.chapter === activeChapter && page.chapter.pageLoader === activeLoader
    }

    private enum class SourceRetry { FAILED_LOAD, CACHED_IMAGE }

    private data class Request(
        val page: ReaderPage,
        val translate: Boolean,
        val explicitRetry: Boolean,
        val generation: Long,
        val retryVersion: Long,
        val showPending: Boolean,
        val sourceRetry: SourceRetry?,
    )

    private data class TerminalResult(
        val stage: Stage,
        val result: PageTranslator.SinglePageResult? = null,
        val failureCode: TranslationFailureCode? = null,
        val skipReason: PageProcessingReason? = null,
        val failureHttpCode: Int? = null,
    )

    private sealed interface Command {
        data class Select(val request: Request) : Command
        data class Stop(
            val complete: CompletableDeferred<Unit>? = null,
            val releaseSelection: Boolean = false,
        ) : Command
    }

    private data class DisplayVersion(val fileKey: Any?, val bytes: Long, val modified: FileTime)

    private class Captured(val page: ReaderPage, val entry: OnlinePageCache.Entry) {
        // Accessed on the main thread when attaching the display stream.
        var displayVersion: DisplayVersion? = null
    }

    private val translator = PageTranslator(context)

    // Failure to create the translation cache must not prevent the HTTP original from loading.
    private val cacheStore by lazy { cache ?: OnlinePageCache(context) }
    private val translationPreferences: TranslationPreferences = Injekt.get()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val commands = Channel<Command>(Channel.UNLIMITED)
    private val monitor = Any()
    private val captureMutex = Mutex()
    private val operationMutex = Mutex()
    private val captured = mutableMapOf<Int, Captured>()
    private val attempted = ConcurrentHashMap.newKeySet<String>()
    private val terminalResults = ConcurrentHashMap<String, TerminalResult>()
    private val explicitlyStopped = mutableSetOf<Int>()
    private var generation = 0L
    private var requested: Request? = null
    private var selectedPage: ReaderPage? = null
    private var selectedLease: OnlinePageCache.Lease? = null
    private var pages: List<ReaderPage> = emptyList()
    private val mutableProgress = MutableStateFlow<Progress?>(null)
    override val progress: StateFlow<Progress?> = mutableProgress.asStateFlow()

    override var isLocal: Boolean = false

    /** A command is acknowledged only after the previous owned coroutine/native call has drained. */
    private val controller = scope.launch {
        var active: Job? = null
        var pendingAcknowledgement: CompletableDeferred<Unit>? = null
        try {
            for (command in commands) {
                if (command is Command.Select && !isCurrent(command.request)) continue
                pendingAcknowledgement = (command as? Command.Stop)?.complete
                active?.cancelAndJoin()
                active = null
                when (command) {
                    is Command.Select -> {
                        // A newer request may arrive while the previous native call drains.
                        if (!isCurrent(command.request)) continue
                        if (!command.request.translate) {
                            captured(command.request.page)?.entry?.directory?.path?.let {
                                attempted.remove(it)
                                terminalResults.remove(it)
                            }
                        }
                        releaseSelected()
                        mutableProgress.value = null
                        active = scope.launch { process(command.request) }
                    }
                    is Command.Stop -> {
                        // Manual re-rendering belongs to this loader too. A chapter handoff
                        // must wait for its transactional write/native call to drain.
                        operationMutex.withLock { }
                        mutableProgress.value = null
                        if (command.releaseSelection) releaseSelected()
                        command.complete?.complete(Unit)
                        pendingAcknowledgement = null
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                active?.cancelAndJoin()
                operationMutex.withLock { }
                releaseSelected()
                mutableProgress.value = null
                // recycle() can cancel the controller after a Stop was dequeued but before
                // its drain completed. That caller still needs its acknowledgement.
                pendingAcknowledgement?.complete(Unit)
                while (true) {
                    val pending = commands.tryReceive().getOrNull() ?: break
                    (pending as? Command.Stop)?.complete?.complete(Unit)
                }
            }
        }
    }

    override suspend fun getPages(): List<ReaderPage> = delegate.getPages().onEach { it.chapter = chapter }.also {
        synchronized(monitor) { pages = it }
    }

    override suspend fun loadPage(page: ReaderPage) {
        val target = page.sourcePage
        val hit = captured(target)
        if (hit != null && cacheStore.exists(hit.entry)) {
            val held = runCatchingNonFatal { cacheStore.retain(hit.entry) }
            if (held != null) {
                held.use {
                    attach(hit, reload = false)
                    if (page !== target) {
                        withContext(Dispatchers.Main.immediate) {
                            page.status = Page.State.Ready
                        }
                    }
                    awaitCancellation()
                }
            }
        }
        if (hit != null) {
            forgetExpired(hit)
            withContext(Dispatchers.Main.immediate) {
                target.clearOriginalPreview()
                target.uri = null
                target.stream = null
                target.status = Page.State.Queue
            }
        }
        if (page !== target) {
            coroutineScope {
                launch(Dispatchers.Main.immediate) {
                    target.statusFlow.collect { state ->
                        page.status = state
                        if (state == Page.State.Ready) page.reload()
                    }
                }
                delegate.loadPage(target)
            }
            return
        }
        delegate.loadPage(target)
    }

    /** Explicit image refresh never reruns OCR on an already captured authority. */
    override fun retryPage(page: ReaderPage) {
        val target = page.sourcePage
        val hit = captured(target)
        val held = hit?.let { runCatchingNonFatal { cacheStore.retain(it.entry) } }
        if (hit != null && held != null) {
            var launched = false
            try {
                scope.launch {
                    held.use {
                        // Existing manual writes drain this owner first. Keep their method/original
                        // choice instead of undoing it automatically when the user revisits the page.
                        synchronized(monitor) {
                            if (requested == null && selectedPage === target) explicitlyStopped.add(target.index)
                        }
                        attach(hit, reload = true)
                        if (page !== target) {
                            withContext(Dispatchers.Main.immediate) {
                                page.status = Page.State.Ready
                                page.reload()
                            }
                        }
                    }
                }
                launched = true
            } finally {
                if (!launched) held.close()
            }
        } else {
            held?.close()
            if (hit != null) {
                forgetExpired(hit)
            }
            target.clearOriginalPreview()
            target.uri = null
            target.stream = null
            target.status = Page.State.Queue
            if (page !== target) {
                page.status = Page.State.Queue
                scope.launch {
                    val state = target.statusFlow.first { it == Page.State.Ready || it is Page.State.Error }
                    withContext(Dispatchers.Main.immediate) {
                        page.status = state
                        if (state == Page.State.Ready) page.reload()
                    }
                }
            }
            delegate.retryPage(target)
            synchronized(monitor) {
                requested?.takeIf { it.page === target }?.let { old ->
                    selectLocked(
                        target,
                        old.translate,
                        explicitRetry = true,
                        retryVersion = old.retryVersion,
                        sourceRetry = null,
                    )
                }
            }
        }
    }

    /** Only the reader's selected-page event (or explicit retry) may request page inference. */
    override fun select(page: ReaderPage, translate: Boolean, explicitRetry: Boolean, retryVersion: Long) {
        synchronized(monitor) {
            val sourceRetry = if (translate && explicitRetry) {
                when (page.status) {
                    Page.State.Ready -> SourceRetry.CACHED_IMAGE
                    is Page.State.Error -> SourceRetry.FAILED_LOAD
                    else -> null
                }
            } else {
                null
            }
            selectLocked(page, translate, explicitRetry, retryVersion, sourceRetry)
        }
    }

    private fun selectLocked(
        page: ReaderPage,
        translate: Boolean,
        explicitRetry: Boolean,
        retryVersion: Long,
        sourceRetry: SourceRetry?,
    ) {
        if (isRecycled || pages.getOrNull(page.index) !== page) return
        val old = requested
        val showPending = !translate && translationPreferences.translationMasterEnabled.get()
        if (!explicitRetry && old?.page === page && old.translate == translate &&
            old.retryVersion == retryVersion && old.showPending == showPending
        ) {
            return
        }
        generation++
        selectedPage = page
        if (explicitRetry) explicitlyStopped.remove(page.index)
        val next = Request(page, translate, explicitRetry, generation, retryVersion, showPending, sourceRetry)
        requested = next
        // The non-blocking enqueue must have the same order as the state change.
        commands.trySend(Command.Select(next))
    }

    /** Preserve the visible-page lease while stopping inference; the Stop UI waits for drain. */
    override fun stop() {
        synchronized(monitor) {
            if (isRecycled) return
            selectedPage?.let { explicitlyStopped.add(it.index) }
            generation++
            requested = null
            commands.trySend(Command.Stop())
        }
    }

    /** Chapter/reader ownership handoff. A new loader must not infer before this returns. */
    override suspend fun stopAndJoin(keepSelection: Boolean): Long {
        val done = CompletableDeferred<Unit>()
        val (stoppedGeneration, submitted) = synchronized(monitor) {
            generation++
            requested = null
            if (!keepSelection) selectedPage = null
            generation to commands.trySend(Command.Stop(done, releaseSelection = !keepSelection)).isSuccess
        }
        if (submitted) {
            done.await()
        } else {
            controller.join()
        }
        return stoppedGeneration
    }

    /** Exact memory-bound URI resolution; it never searches arbitrary private/user paths. */
    fun resolvePage(page: ReaderPage): StoredPage? {
        val hit = captured(page) ?: return null
        if (page.uri != hit.entry.uri || !cacheStore.exists(hit.entry)) return null
        return StoredPage(hit.entry.chapterDir, hit.entry.pageFile)
    }

    fun retainPage(page: ReaderPage, touch: Boolean = true): Closeable? {
        val hit = captured(page) ?: return null
        if (page.uri != hit.entry.uri) return null
        return runCatchingNonFatal { cacheStore.retain(hit.entry, touch) }
    }

    /** Manual storage/native operations share the selected-page drain and disk reservation. */
    suspend fun withPageOperation(
        page: ReaderPage,
        expectedUri: Uri? = null,
        block: suspend (StoredPage) -> Boolean,
    ): Boolean {
        val target = page.sourcePage
        if (synchronized(monitor) {
                isRecycled || selectedPage == null ||
                    (selectedPage !== target && pages.getOrNull(target.index) !== target)
            }
        ) {
            return false
        }
        if (expectedUri != null && captured(target)?.entry?.uri != expectedUri) return false
        val operationGeneration = stopAndJoin(keepSelection = true)
        return operationMutex.withLock {
            currentCoroutineContext().ensureActive()
            if (synchronized(monitor) {
                    isRecycled || selectedPage == null ||
                        (selectedPage !== target && pages.getOrNull(target.index) !== target) ||
                        generation != operationGeneration
                }
            ) {
                return@withLock false
            }
            val hit = captured(target) ?: return@withLock false
            if (expectedUri != null && hit.entry.uri != expectedUri) return@withLock false
            // Restoration/re-render is a user choice; revisiting or toggling live-translate must
            // not automatically undo it or resurrect a stale PARTIAL badge.
            synchronized(monitor) { explicitlyStopped.add(target.index) }
            attempted.remove(hit.entry.directory.path)
            terminalResults.remove(hit.entry.directory.path)
            cacheStore.retain(hit.entry).use {
                cacheStore.reserveProcessing(hit.entry).use {
                    cacheStore.invalidateCompletion(hit.entry)
                    block(StoredPage(hit.entry.chapterDir, hit.entry.pageFile)).also { complete ->
                        if (complete) runCatchingNonFatal { cacheStore.recordCompletion(hit.entry) }
                    }
                }
            }
        }
    }

    override suspend fun withExclusivePageOperation(page: ReaderPage, block: suspend () -> Boolean): Boolean =
        withPageOperation(page) { block() }

    private suspend fun ReaderPage.awaitOriginalImage() {
        val state = statusFlow.first { it == Page.State.Ready || it is Page.State.Error }
        if (state is Page.State.Error) {
            throw OnlineSourceImageException(
                "Original online page failed to load",
                state.error,
            )
        }
    }

    /** Capture-only entry for selected-page menus. It never initializes a model or calls an API. */
    suspend fun ensurePage(page: ReaderPage): StoredPage? = captureSelectedPage(page, null)

    private suspend fun captureSelectedPage(page: ReaderPage, request: Request?): StoredPage? = captureMutex.withLock {
        if (isRecycled || synchronized(monitor) { selectedPage !== page }) return@withLock null
        page.awaitOriginalImage()
        currentCoroutineContext().ensureActive()
        val previous = captured(page)
        val existing = previous?.takeIf { cacheStore.exists(it.entry) }
        if (previous != null && existing == null) forgetExpired(previous)
        val hit = if (existing != null) {
            currentCoroutineContext().ensureActive()
            if (isRecycled || synchronized(monitor) { selectedPage !== page }) return@withLock null
            if (selectedLease?.entry?.directory != existing.entry.directory) {
                selectedLease?.close()
                selectedLease = cacheStore.retain(existing.entry)
            }
            existing
        } else {
            val wasCached = delegate.ensureCached(page)
            if (!wasCached) {
                page.awaitOriginalImage()
                currentCoroutineContext().ensureActive()
                if (isRecycled || synchronized(monitor) { selectedPage !== page }) return@withLock null
            }
            val identity = OnlinePageCache.sha(
                listOf(
                    "online-reader-v1",
                    manga.source.toString(),
                    manga.url,
                    chapter.chapter.url,
                    page.index.toString(),
                    page.url,
                ).joinToString("") { "${it.length}:$it" },
            )
            suspend fun captureOriginal() = cacheStore.capture(identity) { delegate.openOriginalStream(page) }

            val held = try {
                captureOriginal()
            } catch (invalid: OnlineSourceImageException) {
                currentCoroutineContext().ensureActive()
                if (!wasCached || request?.sourceRetry != SourceRetry.CACHED_IMAGE || !isCurrent(request)) throw invalid
                // The HTTP cache can hold a successful response whose body isn't a usable image.
                delegate.refreshInvalidOriginal(page)
                page.awaitOriginalImage()
                currentCoroutineContext().ensureActive()
                if (!isCurrent(request)) return@withLock null
                captureOriginal()
            }
            if (isRecycled || synchronized(monitor) { selectedPage !== page }) {
                held.close()
                return@withLock null
            }
            selectedLease?.close()
            selectedLease = held
            Captured(page, held.entry).also { synchronized(monitor) { captured[page.index] = it } }
        }
        synchronized(monitor) {
            captured.values.filter { it.page !== page && !cacheStore.exists(it.entry) }.forEach(::forgetExpired)
        }
        attach(hit, reload = false)
        StoredPage(hit.entry.chapterDir, hit.entry.pageFile)
    }

    private suspend fun process(request: Request) = operationMutex.withLock {
        processLocked(request)
    }

    private suspend fun processLocked(request: Request) {
        var attemptKey: String? = null
        try {
            update(request, Stage.WAITING_IMAGE)
            if (request.sourceRetry == SourceRetry.FAILED_LOAD && request.page.status is Page.State.Error) {
                captured(request.page)?.let { attach(it, reload = true) }
                if (request.page.status is Page.State.Error && isCurrent(request)) {
                    delegate.retryPage(request.page)
                }
            }
            request.page.awaitOriginalImage()
            currentCoroutineContext().ensureActive()
            if (!isCurrent(request)) return
            update(request, Stage.CAPTURING)
            val stored = captureSelectedPage(request.page, request) ?: return
            val hit = captured(request.page) ?: return
            if (!request.translate) {
                if (request.showPending && synchronized(monitor) { request.page.index !in explicitlyStopped } &&
                    PageTranslator.hasPendingOcr(context, stored.chapterDir, stored.pageFile)
                ) {
                    update(request, Stage.STORED_PARTIAL, PageTranslator.SinglePageResult.PARTIAL)
                }
                return
            }
            if (!request.explicitRetry && synchronized(monitor) { request.page.index in explicitlyStopped }) {
                if (isCurrent(request)) mutableProgress.value = null
                return
            }
            val key = hit.entry.directory.path
            if (!request.explicitRetry) {
                if (translator.isPageTranslated(stored.chapterDir, stored.pageFile.name!!)) {
                    val result = PageTranslator.SinglePageResult.TRANSLATED
                    terminalResults.replace(key, TerminalResult(Stage.FINISHED, result))
                    update(request, Stage.FINISHED, result)
                    return
                }
                if (key in attempted) {
                    val previous = terminalResults[key]
                    if (previous?.result == PageTranslator.SinglePageResult.TRANSLATED) {
                        // A manual restore may revoke a formerly completed page between visits.
                        synchronized(monitor) { if (isCurrent(request)) mutableProgress.value = null }
                        return
                    }
                    update(
                        request,
                        previous?.stage ?: Stage.FAILED,
                        previous?.result ?: PageTranslator.SinglePageResult.NOT_TRANSLATED,
                        previous?.failureCode,
                        previous?.skipReason,
                        previous?.failureHttpCode,
                    )
                    return
                }
            }
            attempted += key
            attemptKey = key
            currentCoroutineContext().ensureActive()
            if (!isCurrent(request)) return
            cacheStore.retain(hit.entry).use {
                cacheStore.reserveProcessing(hit.entry).use {
                    val before = if (translate != null) OnlinePageCache.sha(hit.entry.page) else null
                    var displayChanged = false
                    var attached = false
                    update(request, Stage.TRANSLATING)
                    try {
                        cacheStore.invalidateCompletion(hit.entry)
                        val outcome = translate?.invoke(stored) ?: translator.translateSinglePageDetailed(
                            stored.chapterDir,
                            manga.toGlossaryKey(),
                            checkNotNull(stored.pageFile.name),
                            // The translation menu assigns a positive retry version. Image retries preserve it.
                            if (request.retryVersion > 0L) {
                                translationPreferences.inpaintMethod.get()
                            } else {
                                translationPreferences.liveInpaintMethod.get()
                            },
                        )
                        displayChanged = if (translate == null) {
                            outcome.displayChanged
                        } else {
                            outcome.displayChanged ||
                                (cacheStore.exists(hit.entry) && OnlinePageCache.sha(hit.entry.page) != before)
                        }
                        val result = outcome.result
                        val failureCode = outcome.failureCode.takeIf {
                            result == PageTranslator.SinglePageResult.NOT_TRANSLATED
                        }
                        val failureHttpCode = outcome.failureHttpCode.takeIf {
                            result == PageTranslator.SinglePageResult.NOT_TRANSLATED
                        }
                        currentCoroutineContext().ensureActive()
                        if (displayChanged && cacheStore.exists(hit.entry)) {
                            attach(hit, reload = true, clearPreview = true)
                            attached = true
                        }
                        if (result == PageTranslator.SinglePageResult.TRANSLATED) {
                            runCatchingNonFatal { cacheStore.recordCompletion(hit.entry) }
                        }
                        if (result == PageTranslator.SinglePageResult.TRANSLATED ||
                            result == PageTranslator.SinglePageResult.PARTIAL ||
                            (result == PageTranslator.SinglePageResult.SKIPPED && outcome.displayChanged)
                        ) {
                            withContext(Dispatchers.Main.immediate) {
                                if (isCurrent(request)) request.page.clearOriginalPreview()
                            }
                        }
                        val final = when (result) {
                            PageTranslator.SinglePageResult.TRANSLATED,
                            PageTranslator.SinglePageResult.PARTIAL,
                            PageTranslator.SinglePageResult.SKIPPED,
                            -> Stage.FINISHED
                            else -> if (translator.isPageTranslated(stored.chapterDir, stored.pageFile.name!!)) {
                                Stage.FINISHED
                            } else {
                                Stage.FAILED
                            }
                        }
                        terminalResults[key] = TerminalResult(
                            final,
                            result,
                            failureCode,
                            outcome.skipReason,
                            failureHttpCode,
                        )
                        update(request, final, result, failureCode, outcome.skipReason, failureHttpCode)
                    } finally {
                        if (!attached) {
                            withContext(NonCancellable) {
                                val changedOnExit = displayChanged ||
                                    (
                                        before != null && cacheStore.exists(hit.entry) &&
                                            OnlinePageCache.sha(hit.entry.page) != before
                                        )
                                if (changedOnExit && cacheStore.exists(hit.entry)) {
                                    attach(hit, reload = true, clearPreview = true)
                                }
                            }
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            attemptKey?.let {
                attempted.remove(it)
                terminalResults.remove(it)
            }
            throw cancelled
        } catch (_: OnlineSourceImageException) {
            attemptKey?.let {
                terminalResults[it] = TerminalResult(
                    Stage.FAILED,
                    PageTranslator.SinglePageResult.NOT_TRANSLATED,
                    TranslationFailureCode.SOURCE_IMAGE_UNAVAILABLE,
                )
            }
            update(
                request,
                Stage.FAILED,
                PageTranslator.SinglePageResult.NOT_TRANSLATED,
                TranslationFailureCode.SOURCE_IMAGE_UNAVAILABLE,
            )
        } catch (_: OnlinePageCache.TooManyPixels) {
            attemptKey?.let {
                terminalResults[it] = TerminalResult(Stage.FAILED, PageTranslator.SinglePageResult.TOO_LARGE)
            }
            update(request, Stage.FAILED, PageTranslator.SinglePageResult.TOO_LARGE)
        } catch (_: OnlinePageCache.TooLarge) {
            attemptKey?.let { terminalResults[it] = TerminalResult(Stage.FAILED) }
            // This is the private online-cache bound, not PageTranslator's different pixel cap.
            update(request, Stage.FAILED, PageTranslator.SinglePageResult.NOT_TRANSLATED)
        } catch (_: Exception) {
            attemptKey?.let { terminalResults[it] = TerminalResult(Stage.FAILED) }
            update(request, Stage.FAILED, PageTranslator.SinglePageResult.NOT_TRANSLATED)
        } finally {
            runCatchingNonFatal { cacheStore.trim() }
        }
    }

    private inline fun <T> runCatchingNonFatal(block: () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private fun isCurrent(request: Request) = synchronized(monitor) {
        !isRecycled && requested?.generation == request.generation && selectedPage === request.page
    }

    private fun update(
        request: Request,
        stage: Stage,
        result: PageTranslator.SinglePageResult? = null,
        failureCode: TranslationFailureCode? = null,
        skipReason: PageProcessingReason? = null,
        failureHttpCode: Int? = null,
    ) {
        synchronized(monitor) {
            if (!isCurrent(request)) return
            if (!request.translate &&
                (stage != Stage.STORED_PARTIAL || !translationPreferences.translationMasterEnabled.get())
            ) {
                return
            }
            mutableProgress.value = Progress(
                request.page,
                stage,
                result,
                request.retryVersion,
                failureCode,
                skipReason,
                failureHttpCode,
            )
        }
    }

    private fun captured(page: ReaderPage): Captured? = synchronized(monitor) {
        captured[page.index]?.takeIf { it.page === page }
    }

    private fun forgetExpired(hit: Captured) {
        synchronized(monitor) {
            if (captured.remove(hit.page.index, hit)) {
                // Re-creation at the same identity/source hash is a new cache authority. A previous
                // successful attempt must not be mistaken for a manual original restore.
                attempted.remove(hit.entry.directory.path)
                terminalResults.remove(hit.entry.directory.path)
            }
        }
    }

    private suspend fun attach(
        hit: Captured,
        reload: Boolean,
        clearPreview: Boolean = false,
    ) {
        val version = withContext(Dispatchers.IO) {
            runCatchingNonFatal {
                val attributes = Files.readAttributes(
                    hit.entry.page.toPath(),
                    BasicFileAttributes::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                )
                DisplayVersion(attributes.fileKey(), attributes.size(), attributes.lastModifiedTime())
            }
        }
        withContext(Dispatchers.Main.immediate) {
            val valid = synchronized(monitor) {
                !isRecycled && captured[hit.page.index] === hit && pages.getOrNull(hit.page.index) === hit.page
            }
            if (!valid || !cacheStore.exists(hit.entry)) return@withContext
            val page = hit.page
            val authorityChanged = page.uri != hit.entry.uri
            val replacesReadyImage = authorityChanged && page.status == Page.State.Ready
            // A different writer can publish new pixels at the same URI while the holder is retained.
            val displayChanged = hit.displayVersion != null && hit.displayVersion != version
            if (version != null) hit.displayVersion = version
            if (authorityChanged || clearPreview) page.clearOriginalPreview()
            page.stream = { cacheStore.open(hit.entry) }
            page.uri = hit.entry.uri
            page.status = Page.State.Ready
            if (reload || replacesReadyImage || (displayChanged && !page.isOriginalPreview)) page.reload()
        }
    }

    private suspend fun releaseSelected() = captureMutex.withLock {
        selectedLease?.close()
        selectedLease = null
    }

    override fun recycle() {
        super.recycle()
        synchronized(monitor) {
            generation++
            requested = null
            selectedPage = null
        }
        commands.close()
        scope.cancel()
        delegate.recycle()
    }
}
