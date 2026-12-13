package eu.kanade.tachiyomi.data.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Retains failures of generations created by one Worker session, including after revocation.
 * A new session may join predecessor jobs without adopting this state or their failures.
 */
internal class DownloadWorkerFailure {
    private val lock = Any()
    private val recorded = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    private var retained: Throwable? = null
    private val signal = CompletableDeferred<Unit>()

    val signalled: Deferred<Unit> get() = signal

    /** Expected generation cancellation is not a Worker failure. */
    fun record(cause: Throwable?) {
        if (cause == null || cause is CancellationException) return
        synchronized(lock) {
            if (recorded.add(cause)) retained = combine(retained, cause)
        }
        signal.complete(Unit)
    }

    /** Called only after the owning session has drained its jobs and completion callbacks. */
    fun throwIfPresent() {
        val failure = synchronized(lock) { retained }
        if (failure != null) throw failure
    }

    companion object {
        /**
         * Preserve an existing caller cancellation or fatal signal. Otherwise a fatal cleanup
         * error takes precedence over an ordinary primary failure. Retain the other original
         * object as suppressed, without adding the same object twice or suppressing itself.
         */
        fun combine(primary: Throwable?, secondary: Throwable): Throwable {
            if (primary == null) return secondary
            if (primary === secondary) return primary
            val result = if (primary !is CancellationException && primary !is Error && secondary is Error) {
                secondary
            } else {
                primary
            }
            val other = if (result === primary) secondary else primary
            if (result.suppressed.none { it === other }) result.addSuppressed(other)
            return result
        }
    }
}
