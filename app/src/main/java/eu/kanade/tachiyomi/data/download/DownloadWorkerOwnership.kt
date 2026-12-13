package eu.kanade.tachiyomi.data.download

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import java.util.UUID

/**
 * Request admission and logical Worker ownership only. Downloader supplies its existing monitor
 * so ticket checks and generation changes can share one critical section.
 *
 * Reserving a successor fences an older Work request's late start without disabling the current
 * runtime owner's policy checks. Claiming that successor then revokes the previous owner.
 */
internal class DownloadWorkerOwnership(private val monitor: Any) {
    private var hasRequested = false
    private var latestRequestedId: UUID? = null
    private var attemptWorkId: UUID? = null
    private var highestSeenAttempt = -1
    private var currentLease: Lease? = null

    internal class Lease internal constructor(val workId: UUID, val runAttemptCount: Int, val parentJob: Job) {
        private val revocation = CompletableDeferred<Unit>()
        val revoked: Deferred<Unit> get() = revocation

        internal fun revoke() {
            revocation.complete(Unit)
        }
    }

    /** Reserve before enqueue. The current owner continues to control its existing generation. */
    fun reserve(workId: UUID): Unit = synchronized(monitor) {
        reserveLocked(workId)
    }

    /** Only nonblocking submission belongs here; waiting for enqueue completion would hold Downloader's monitor. */
    fun reserveAndSubmit(workId: UUID, submit: () -> Unit): Unit = synchronized(monitor) {
        reserveLocked(workId)
        submit()
    }

    private fun reserveLocked(workId: UUID) {
        if (attemptWorkId != workId) {
            attemptWorkId = workId
            highestSeenAttempt = -1
        }
        hasRequested = true
        latestRequestedId = workId
    }

    /** A fresh process can adopt its first framework-restored request; an explicit stop cannot. */
    fun claim(workId: UUID, runAttemptCount: Int, parentJob: Job): Lease? = synchronized(monitor) {
        require(runAttemptCount >= 0) { "Invalid download Worker attempt count" }
        parentJob.ensureActive()
        if (!hasRequested) {
            reserveLocked(workId)
        }
        if (latestRequestedId != workId) return@synchronized null
        if (runAttemptCount < highestSeenAttempt) return@synchronized null
        highestSeenAttempt = runAttemptCount

        val previous = currentLease
        val next = Lease(workId, runAttemptCount, parentJob)
        currentLease = next
        // Completion callbacks may re-enter this monitor. Publish first and never assign afterward.
        previous?.revoke()
        next
    }

    /** Initial generation start additionally requires the latest requested ticket. */
    fun mayStart(lease: Lease): Boolean = synchronized(monitor) {
        currentLease === lease && lease.parentJob.isActive && latestRequestedId == lease.workId
    }

    /** A pending successor does not disable policy enforcement on the still-current generation. */
    fun mayControl(lease: Lease): Boolean = synchronized(monitor) {
        currentLease === lease && lease.parentJob.isActive
    }

    /** Cleanup must still recognize its owner after cancellation of the Worker parent Job. */
    fun isCurrent(lease: Lease): Boolean = synchronized(monitor) {
        currentLease === lease
    }

    /** Releasing an old attempt cannot clear a newer owner or its pending request ticket. */
    fun release(lease: Lease): Unit = synchronized(monitor) {
        if (currentLease === lease) {
            currentLease = null
            lease.revoke()
        }
    }

    /** Keep a stop fence distinct from the never-initialized state used for cold restoration. */
    fun stopRequests(): Unit = stopAndSubmit {}

    /** Submit cancellation before revocation can synchronously reserve and enqueue a successor. */
    fun stopAndSubmit(cancel: () -> Unit): Unit = synchronized(monitor) {
        hasRequested = true
        latestRequestedId = null
        val previous = currentLease
        currentLease = null
        try {
            cancel()
        } finally {
            previous?.revoke()
        }
    }
}
