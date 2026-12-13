package eu.kanade.tachiyomi.data.backup

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.Closeable

/** Coordinates short settings accesses with the lifetime of app-preference restoration. */
class TranslationSettingsRestoreFence {
    data class State(val activeRestores: Int, val revision: Long)

    private val monitor = Any()
    private var activeRestores = 0
    private var revision = 0L
    private val mutableState = MutableStateFlow(State(activeRestores, revision))
    val state: StateFlow<State> = mutableState.asStateFlow()

    /** The returned lease spans suspending restore work without holding [monitor]. */
    fun beginRestore(): Closeable = synchronized(monitor) {
        val lease = RestoreLease()
        activeRestores++
        publish()
        lease
    }

    /** Runs the complete synchronous check/write only when no restore owns a lease. */
    fun <T> withIdleAccess(block: () -> T): T? = synchronized(monitor) {
        if (activeRestores != 0) null else block()
    }

    private fun publish() {
        revision++
        mutableState.value = State(activeRestores, revision)
    }

    private inner class RestoreLease : Closeable {
        private var closed = false

        override fun close() = synchronized(monitor) {
            if (!closed) {
                closed = true
                activeRestores--
                publish()
            }
        }
    }

    companion object {
        val application = TranslationSettingsRestoreFence()
    }
}
