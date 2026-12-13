package eu.kanade.presentation.more.settings.screen

import eu.kanade.tachiyomi.data.backup.TranslationSettingsRestoreFence
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import li.joye.yakuyomi.engine.FailureKind
import li.joye.yakuyomi.engine.LlmModels

/** Only retained in memory; neither credentials nor endpoint values are printable state. */
internal class ModelDiscoverySource(
    val providerId: String,
    val apiBase: String,
    val apiKey: String,
) {
    fun matches(other: ModelDiscoverySource): Boolean =
        providerId == other.providerId && apiBase == other.apiBase && apiKey == other.apiKey

    override fun toString(): String = "ModelDiscoverySource(redacted)"
}

/** Confined to the settings UI thread, including preference writes and selection callbacks. */
internal class ModelDiscoveryController(
    private val scope: CoroutineScope,
    private val currentSource: () -> ModelDiscoverySource,
    private val loadModels: suspend (ModelDiscoverySource) -> LlmModels.ListResult,
    private val onEmpty: (FailureKind?) -> Unit,
) {
    class Picker internal constructor(val models: List<String>, internal val restoreRevision: Long)

    data class State(val fetching: Boolean = false, val picker: Picker? = null)

    private class Request(val generation: Long, val source: ModelDiscoverySource, val restoreRevision: Long)

    private class SourceSnapshot(val source: ModelDiscoverySource, val restoreRevision: Long)

    private val restoreFence = TranslationSettingsRestoreFence.application
    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()

    private var generation = 0L
    private var observedSnapshot = idleSnapshot()
    private var request: Request? = null
    private var job: Job? = null
    private var closed = false

    /** Called before an accepted UI configuration edit, even if it later returns to the old value. */
    fun invalidate() {
        generation++
        request = null
        val previous = job
        job = null
        mutableState.value = State()
        previous?.cancel()
    }

    /** Preference observation also handles changes made outside this screen. */
    fun synchronizeConfiguration() {
        if (closed) return
        val latest = idleSnapshot()
        val previous = observedSnapshot
        if (latest == null || previous == null || previous.restoreRevision != latest.restoreRevision ||
            !previous.source.matches(latest.source)
        ) {
            observedSnapshot = latest
            invalidate()
        }
    }

    fun fetch() {
        if (closed) return
        synchronizeConfiguration()
        if (mutableState.value.fetching) return

        val owner = restoreFence.withIdleAccess {
            val latest = lockedSnapshot()
            observedSnapshot = latest
            Request(++generation, latest.source, latest.restoreRevision).also {
                request = it
                mutableState.value = State(fetching = true)
            }
        }
        if (owner == null) {
            observedSnapshot = null
            invalidate()
            return
        }
        // Install ownership before the coroutine can complete without suspending.
        val launched = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (restoreFence.withIdleAccess { isCurrent(owner, lockedSnapshot()) } != true) {
                    discard(owner)
                    return@launch
                }
                val result = loadModels(owner.source)
                currentCoroutineContext().ensureActive()
                val published = restoreFence.withIdleAccess {
                    if (!isCurrent(owner, lockedSnapshot())) {
                        false
                    } else {
                        if (result.models.isEmpty()) {
                            onEmpty(result.failure)
                        } else {
                            mutableState.value = State(
                                fetching = true,
                                picker = Picker(result.models.map { it.id }, owner.restoreRevision),
                            )
                        }
                        true
                    }
                }
                if (published != true) discard(owner)
            } finally {
                if (request === owner && generation == owner.generation) {
                    job = null
                    val retained = restoreFence.withIdleAccess {
                        if (!isCurrent(owner, lockedSnapshot())) {
                            false
                        } else {
                            mutableState.value = mutableState.value.copy(fetching = false)
                            true
                        }
                    }
                    if (retained != true) discard(owner)
                }
            }
        }
        job = launched
        launched.start()
    }

    /** Re-read preferences here: their flow/recomposition may not have run before a click. */
    fun select(picker: Picker, model: String, onSelected: (String) -> Unit): Boolean {
        val owner = request ?: return false
        if (mutableState.value.picker !== picker || model !in picker.models) return false
        val selected = restoreFence.withIdleAccess {
            if (!isCurrent(owner, lockedSnapshot())) {
                false
            } else {
                onSelected(model)
                true
            }
        }
        if (selected == true) dismiss(picker) else discard(owner)
        return selected == true
    }

    fun dismiss(picker: Picker) {
        if (mutableState.value.picker === picker) invalidate()
    }

    fun close() {
        closed = true
        invalidate()
    }

    private fun idleSnapshot(): SourceSnapshot? = restoreFence.withIdleAccess { lockedSnapshot() }

    // Every caller already holds the fence's synchronous idle-access monitor.
    private fun lockedSnapshot(): SourceSnapshot = SourceSnapshot(currentSource(), restoreFence.state.value.revision)

    private fun isCurrent(owner: Request, latest: SourceSnapshot): Boolean =
        !closed && request === owner && generation == owner.generation &&
            owner.restoreRevision == latest.restoreRevision && owner.source.matches(latest.source)

    private fun discard(owner: Request) {
        if (request === owner) invalidate()
    }
}
