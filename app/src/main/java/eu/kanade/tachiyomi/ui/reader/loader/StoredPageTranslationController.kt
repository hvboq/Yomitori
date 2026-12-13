package eu.kanade.tachiyomi.ui.reader.loader

import eu.kanade.tachiyomi.data.translation.PageProcessingReason
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * A downloaded HTTP page uses its existing URI and transaction. No image is downloaded or copied
 * into the online cache. The callbacks keep storage/model dependencies outside the command owner.
 */
internal class StoredPageTranslationController(
    override val owner: PageLoader,
    private val owns: (ReaderPage) -> Boolean,
    private val identity: (ReaderPage) -> String?,
    private val resolve: (ReaderPage) -> OnlineTranslatedPageLoader.StoredPage?,
    private val completed: (OnlineTranslatedPageLoader.StoredPage) -> Boolean,
    private val translate: suspend (OnlineTranslatedPageLoader.StoredPage, Boolean) -> PageTranslator.SinglePageOutcome,
    private val refresh: suspend (ReaderPage, PageTranslator.SinglePageOutcome?) -> Unit,
    private val pending: suspend (ReaderPage) -> Boolean = { false },
    private val pendingEnabled: () -> Boolean = { true },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : SelectedPageTranslationController {
    private class Authority(val page: ReaderPage, val identity: String) {
        override fun equals(other: Any?): Boolean =
            other is Authority && page === other.page && identity == other.identity
        override fun hashCode(): Int = 31 * System.identityHashCode(page) + identity.hashCode()
    }

    private data class Request(
        val page: ReaderPage,
        val identity: String,
        val translate: Boolean,
        val explicitRetry: Boolean,
        val generation: Long,
        val retryVersion: Long,
        val showPending: Boolean,
    ) {
        val authority = Authority(page, identity)
    }

    private class StoredSourceImageException(message: String) : IOException(message)

    private sealed interface Command {
        data class Select(val request: Request) : Command
        data class Stop(val done: CompletableDeferred<Unit>? = null) : Command
    }

    private data class Terminal(
        val stage: OnlineTranslatedPageLoader.Stage,
        val result: PageTranslator.SinglePageResult,
        val failureCode: TranslationFailureCode? = null,
        val skipReason: PageProcessingReason? = null,
        val failureHttpCode: Int? = null,
    )

    private val monitor = Any()
    private val operationMutex = Mutex()
    private val commands = Channel<Command>(Channel.UNLIMITED)
    private val attempted = mutableSetOf<Authority>()
    private val terminal = mutableMapOf<Authority, Terminal>()
    private val explicitlyStopped = mutableSetOf<Authority>()
    private var generation = 0L
    private var selected: ReaderPage? = null
    private var requested: Request? = null
    private var recycled = false
    private val mutableProgress = MutableStateFlow<OnlineTranslatedPageLoader.Progress?>(null)
    override val progress = mutableProgress.asStateFlow()

    private val controller = scope.launch {
        var active: Job? = null
        var acknowledgement: CompletableDeferred<Unit>? = null
        try {
            for (command in commands) {
                if (command is Command.Select && !isCurrent(command.request)) continue
                acknowledgement = (command as? Command.Stop)?.done
                active?.cancelAndJoin()
                active = null
                when (command) {
                    is Command.Select -> {
                        if (!isCurrent(command.request)) continue
                        if (!command.request.translate) {
                            operationMutex.withLock {
                                attempted.remove(command.request.authority)
                                terminal.remove(command.request.authority)
                            }
                        }
                        mutableProgress.value = null
                        active = scope.launch { process(command.request) }
                    }
                    is Command.Stop -> {
                        operationMutex.withLock { }
                        mutableProgress.value = null
                        command.done?.complete(Unit)
                        acknowledgement = null
                    }
                }
            }
        } finally {
            commands.close()
            withContext(NonCancellable) {
                active?.cancelAndJoin()
                operationMutex.withLock { }
                mutableProgress.value = null
                acknowledgement?.complete(Unit)
                while (true) {
                    val pending = commands.tryReceive().getOrNull() ?: break
                    (pending as? Command.Stop)?.done?.complete(Unit)
                }
            }
        }
    }

    override fun select(page: ReaderPage, translate: Boolean, explicitRetry: Boolean, retryVersion: Long) {
        synchronized(monitor) {
            if (recycled || owner.isRecycled || !owns(page)) return
            val authority = identity(page) ?: return
            val showPending = pendingEnabled()
            val old = requested
            if (old?.page === page && old.identity == authority && old.translate == translate &&
                old.retryVersion == retryVersion && old.showPending == showPending &&
                (!explicitRetry || (retryVersion > 0L && old.explicitRetry))
            ) {
                return
            }
            generation++
            selected = page
            if (explicitRetry) explicitlyStopped.remove(Authority(page, authority))
            val next = Request(page, authority, translate, explicitRetry, generation, retryVersion, showPending)
            requested = next
            commands.trySend(Command.Select(next))
        }
    }

    override fun stop() {
        synchronized(monitor) {
            if (recycled) return
            selected?.let { page -> identity(page)?.let { explicitlyStopped.add(Authority(page, it)) } }
            generation++
            requested = null
            commands.trySend(Command.Stop())
        }
    }

    override suspend fun stopAndJoin(keepSelection: Boolean): Long {
        val done = CompletableDeferred<Unit>()
        val (version, submitted) = synchronized(monitor) {
            generation++
            requested = null
            if (!keepSelection) selected = null
            generation to commands.trySend(Command.Stop(done)).isSuccess
        }
        if (submitted) done.await() else controller.join()
        return version
    }

    override suspend fun withExclusivePageOperation(page: ReaderPage, block: suspend () -> Boolean): Boolean {
        val target = page.sourcePage
        val authority = identity(target) ?: return false
        if (synchronized(monitor) { recycled || owner.isRecycled || selected == null || !owns(target) }) return false
        val version = stopAndJoin(keepSelection = true)
        return operationMutex.withLock {
            currentCoroutineContext().ensureActive()
            if (synchronized(monitor) {
                    recycled || owner.isRecycled || selected == null || generation != version ||
                        !owns(target) || identity(target) != authority
                }
            ) {
                return@withLock false
            }
            // Restoration/re-render is a user choice. Revisiting this page must not undo it.
            synchronized(monitor) { explicitlyStopped.add(Authority(target, authority)) }
            block()
        }
    }

    override fun onStoredPageChanged(page: ReaderPage) {
        val signal = synchronized(monitor) {
            if (recycled || owner.isRecycled || !owns(page)) return
            val authority = identity(page) ?: return
            Authority(page, authority) to generation
        }
        // Do not block the command reader behind a current operation: Select/Stop must still be
        // able to cancel it. The same mutex makes the read-only reconciliation part of handoff.
        scope.launch {
            operationMutex.withLock {
                val (authority, version) = signal
                if (synchronized(monitor) {
                        recycled || owner.isRecycled || !owns(page) || identity(page) != authority.identity ||
                            (selected === page && generation != version)
                    }
                ) {
                    return@withLock
                }
                val passive = synchronized(monitor) {
                    requested?.takeIf { !it.translate && it.page === page && it.generation == version }
                }
                if (passive != null) {
                    val hasPending = try {
                        passive.showPending && pendingEnabled() &&
                            synchronized(monitor) { authority !in explicitlyStopped } && pending(page)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Exception) {
                        false
                    }
                    currentCoroutineContext().ensureActive()
                    synchronized(monitor) {
                        if (!isCurrent(passive)) return@withLock
                        attempted.add(authority)
                        terminal.remove(authority)
                        if (hasPending && pendingEnabled()) {
                            publish(
                                passive,
                                OnlineTranslatedPageLoader.Stage.STORED_PARTIAL,
                                PageTranslator.SinglePageResult.PARTIAL,
                            )
                        } else {
                            mutableProgress.value = null
                        }
                    }
                    return@withLock
                }
                val isComplete = try {
                    resolve(page)?.let(completed) == true
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // An unreadable external commit must revoke stale diagnostic success,
                    // not crash a reader or start automatic inference as a recovery guess.
                    false
                }
                attempted.add(authority)
                if (isComplete) {
                    terminal[authority] = Terminal(
                        OnlineTranslatedPageLoader.Stage.FINISHED,
                        PageTranslator.SinglePageResult.TRANSLATED,
                    )
                } else {
                    terminal.remove(authority)
                }
                synchronized(monitor) {
                    if (selected === page && generation == version) {
                        // An external commit is not the terminal result of an old manual retry.
                        mutableProgress.value = null
                    }
                }
            }
        }
    }

    fun recycle() {
        synchronized(monitor) {
            if (recycled) return
            recycled = true
            generation++
            requested = null
            selected = null
            commands.close()
        }
        scope.cancel()
    }

    private fun isCurrent(request: Request): Boolean = synchronized(monitor) {
        !recycled && !owner.isRecycled && requested?.generation == request.generation &&
            selected === request.page && owns(request.page) && identity(request.page) == request.identity
    }

    private fun update(request: Request, value: Terminal) {
        publish(request, value.stage, value.result, value.failureCode, value.skipReason, value.failureHttpCode)
    }

    private fun publish(
        request: Request,
        stage: OnlineTranslatedPageLoader.Stage,
        result: PageTranslator.SinglePageResult? = null,
        failureCode: TranslationFailureCode? = null,
        skipReason: PageProcessingReason? = null,
        failureHttpCode: Int? = null,
    ) {
        synchronized(monitor) {
            if ((
                    request.translate ||
                        (
                            stage == OnlineTranslatedPageLoader.Stage.STORED_PARTIAL &&
                                request.showPending && pendingEnabled()
                            )
                    ) && isCurrent(request)
            ) {
                mutableProgress.value = OnlineTranslatedPageLoader.Progress(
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
    }

    private suspend fun process(request: Request) = operationMutex.withLock {
        var started = false
        var outcome: PageTranslator.SinglePageOutcome? = null
        try {
            if (!isCurrent(request)) return@withLock
            if (!request.translate && (!request.showPending || !pendingEnabled())) return@withLock
            if (!request.explicitRetry &&
                synchronized(monitor) { request.authority in explicitlyStopped }
            ) {
                return@withLock
            }
            if (request.translate) publish(request, OnlineTranslatedPageLoader.Stage.WAITING_IMAGE)
            request.page.statusFlow.first { it == Page.State.Ready || it is Page.State.Error }
                .let { if (it is Page.State.Error) throw StoredSourceImageException("Stored page unavailable") }
            currentCoroutineContext().ensureActive()
            if (!isCurrent(request)) return@withLock
            if (!request.translate) {
                val hasPending = pending(request.page)
                currentCoroutineContext().ensureActive()
                if (hasPending && pendingEnabled()) {
                    publish(
                        request,
                        OnlineTranslatedPageLoader.Stage.STORED_PARTIAL,
                        PageTranslator.SinglePageResult.PARTIAL,
                    )
                }
                return@withLock
            }
            val stored = resolve(request.page) ?: throw StoredSourceImageException("Stored page unavailable")
            if (!request.explicitRetry) {
                if (completed(stored)) {
                    update(
                        request,
                        Terminal(OnlineTranslatedPageLoader.Stage.FINISHED, PageTranslator.SinglePageResult.TRANSLATED),
                    )
                    return@withLock
                }
                if (request.authority in attempted) {
                    val previous = terminal[request.authority]?.takeUnless {
                        // Completion can be revoked by restore/context change at the same URI.
                        // A previous successful terminal is not current completion authority.
                        it.result == PageTranslator.SinglePageResult.TRANSLATED
                    }
                    if (previous != null) {
                        update(request, previous)
                    } else {
                        synchronized(monitor) { if (isCurrent(request)) mutableProgress.value = null }
                    }
                    return@withLock
                }
            }
            currentCoroutineContext().ensureActive()
            if (!isCurrent(request)) return@withLock
            attempted.add(request.authority)
            started = true
            publish(request, OnlineTranslatedPageLoader.Stage.TRANSLATING)
            val translated = translate(stored, request.explicitRetry)
            outcome = translated
            currentCoroutineContext().ensureActive()
            val result = translated.result
            val value = Terminal(
                stage = when (result) {
                    PageTranslator.SinglePageResult.TRANSLATED,
                    PageTranslator.SinglePageResult.PARTIAL,
                    PageTranslator.SinglePageResult.SKIPPED,
                    -> OnlineTranslatedPageLoader.Stage.FINISHED
                    else -> OnlineTranslatedPageLoader.Stage.FAILED
                },
                result = result,
                skipReason = translated.skipReason,
                failureCode = translated.failureCode.takeIf {
                    result == PageTranslator.SinglePageResult.NOT_TRANSLATED
                },
                failureHttpCode = translated.failureHttpCode.takeIf {
                    result == PageTranslator.SinglePageResult.NOT_TRANSLATED
                },
            )
            terminal[request.authority] = value
            update(request, value)
        } catch (error: CancellationException) {
            attempted.remove(request.authority)
            terminal.remove(request.authority)
            throw error
        } catch (_: StoredSourceImageException) {
            if (!request.translate) return@withLock
            val failure = Terminal(
                OnlineTranslatedPageLoader.Stage.FAILED,
                PageTranslator.SinglePageResult.NOT_TRANSLATED,
                failureCode = TranslationFailureCode.SOURCE_IMAGE_UNAVAILABLE,
            )
            if (started) terminal[request.authority] = failure
            update(request, failure)
        } catch (_: Exception) {
            if (!request.translate) return@withLock
            val failure =
                Terminal(OnlineTranslatedPageLoader.Stage.FAILED, PageTranslator.SinglePageResult.NOT_TRANSLATED)
            if (started) terminal[request.authority] = failure
            update(request, failure)
        } finally {
            if (started) {
                withContext(NonCancellable) {
                    try {
                        refresh(request.page, outcome)
                    } catch (_: Exception) {
                        // Display cleanup cannot replace the operation's cancellation or result.
                    }
                }
            }
        }
    }
}
