package eu.kanade.tachiyomi.data.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class DownloadWorkerOwnershipTest {
    private class Rig(val monitor: Any = Any()) : AutoCloseable {
        val ownership = DownloadWorkerOwnership(monitor)
        private val parents = mutableListOf<Job>()

        fun parent(): Job = Job().also(parents::add)

        fun claim(id: UUID = UUID.randomUUID(), runAttemptCount: Int = 0): DownloadWorkerOwnership.Lease {
            ownership.reserve(id)
            return requireNotNull(ownership.claim(id, runAttemptCount, parent()))
        }

        override fun close() {
            parents.forEach { it.cancel() }
        }
    }

    @Test
    fun `cold framework request can claim without an in-process reservation`() {
        Rig().use { r ->
            val id = UUID.randomUUID()
            val parent = r.parent()
            val lease = requireNotNull(r.ownership.claim(id, 7, parent))

            assertSame(parent, lease.parentJob)
            assertTrue(lease.workId == id)
            assertEquals(7, lease.runAttemptCount)
            assertTrue(r.ownership.mayStart(lease))
            assertTrue(r.ownership.mayControl(lease))
            assertFalse(lease.revoked.isCompleted)
            assertNull(r.ownership.claim(id, 6, r.parent()))
        }
    }

    @Test
    fun `explicit stop does not become cold adoption and a later reservation can resume`() {
        Rig().use { r ->
            r.ownership.stopRequests()
            assertNull(r.ownership.claim(UUID.randomUUID(), 0, r.parent()))

            val next = r.claim()
            assertTrue(r.ownership.mayStart(next))
        }
    }

    @Test
    fun `latest reservation rejects a live older worker after its suspension`() = runTest {
        Rig().use { r ->
            val oldId = UUID.randomUUID()
            val nextId = UUID.randomUUID()
            val resume = CompletableDeferred<Unit>()
            val observed = CompletableDeferred<DownloadWorkerOwnership.Lease?>()
            r.ownership.reserve(oldId)
            val worker = backgroundScope.launch(StandardTestDispatcher(testScheduler)) {
                resume.await()
                observed.complete(r.ownership.claim(oldId, 0, requireNotNull(currentCoroutineContext()[Job])))
                awaitCancellation()
            }
            try {
                runCurrent()
                r.ownership.reserve(nextId)
                assertTrue(worker.isActive)
                resume.complete(Unit)
                runCurrent()

                assertNull(observed.await())
                val next = requireNotNull(r.ownership.claim(nextId, 0, r.parent()))
                assertTrue(r.ownership.mayStart(next))
            } finally {
                worker.cancelAndJoin()
            }
        }
    }

    @Test
    fun `pending successor keeps old runtime policy control but fences its initial start`() {
        Rig().use { r ->
            val old = r.claim()
            val nextId = UUID.randomUUID()
            r.ownership.reserve(nextId)

            assertTrue(r.ownership.isCurrent(old))
            assertTrue(r.ownership.mayControl(old))
            assertFalse(r.ownership.mayStart(old))
            assertFalse(old.revoked.isCompleted)

            val next = requireNotNull(r.ownership.claim(nextId, 0, r.parent()))
            assertTrue(old.revoked.isCompleted)
            assertFalse(r.ownership.mayControl(old))
            assertTrue(r.ownership.mayControl(next))
        }
    }

    @Test
    fun `claim wakes the previous revocation waiter without cancelling either parent`() = runTest {
        Rig().use { r ->
            val old = r.claim()
            var revokedObserved = false
            val waiter = backgroundScope.launch(StandardTestDispatcher(testScheduler)) {
                old.revoked.await()
                revokedObserved = true
            }
            try {
                runCurrent()
                assertFalse(revokedObserved)
                val next = r.claim()
                runCurrent()

                assertTrue(revokedObserved)
                assertTrue(old.parentJob.isActive)
                assertTrue(next.parentJob.isActive)
                assertTrue(r.ownership.isCurrent(next))
            } finally {
                waiter.cancelAndJoin()
            }
        }
    }

    @Test
    fun `old release preserves the pending request and the successor owner`() {
        Rig().use { r ->
            val old = r.claim()
            val nextId = UUID.randomUUID()
            r.ownership.reserve(nextId)
            r.ownership.release(old)
            assertTrue(old.revoked.isCompleted)

            val next = requireNotNull(r.ownership.claim(nextId, 0, r.parent()))
            r.ownership.release(old)
            assertTrue(r.ownership.isCurrent(next))
            assertTrue(r.ownership.mayStart(next))
            assertFalse(next.revoked.isCompleted)
        }
    }

    @Test
    fun `cancelled claimant cannot steal the current owner or cold adoption`() {
        Rig().use { r ->
            val cancelled = r.parent().also { it.cancel() }
            assertThrows(CancellationException::class.java) {
                r.ownership.claim(UUID.randomUUID(), 0, cancelled)
            }

            val current = requireNotNull(r.ownership.claim(UUID.randomUUID(), 0, r.parent()))
            val nextId = UUID.randomUUID()
            r.ownership.reserve(nextId)
            assertThrows(CancellationException::class.java) {
                r.ownership.claim(nextId, 0, cancelled)
            }

            assertTrue(r.ownership.isCurrent(current))
            assertTrue(r.ownership.mayControl(current))
            assertFalse(current.revoked.isCompleted)
        }
    }

    @Test
    fun `same Work id on a new attempt has distinct cleanup ownership`() {
        Rig().use { r ->
            val old = r.claim()
            val next = requireNotNull(r.ownership.claim(old.workId, 0, r.parent()))

            assertNotSame(old, next)
            assertTrue(old.revoked.isCompleted)
            r.ownership.release(old)
            assertTrue(r.ownership.isCurrent(next))
            assertTrue(r.ownership.mayStart(next))
        }
    }

    @Test
    fun `duplicate claim on the same parent still separates old and new cleanup tokens`() {
        Rig().use { r ->
            val old = r.claim()
            val next = requireNotNull(r.ownership.claim(old.workId, 0, old.parentJob))

            assertNotSame(old, next)
            assertTrue(old.revoked.isCompleted)
            r.ownership.release(old)
            assertTrue(r.ownership.isCurrent(next))
            assertFalse(next.revoked.isCompleted)
        }
    }

    @Test
    fun `cancelled parent still owns cleanup but cannot start or control downloads`() {
        Rig().use { r ->
            val lease = r.claim()
            lease.parentJob.cancel()

            assertTrue(r.ownership.isCurrent(lease))
            assertFalse(r.ownership.mayStart(lease))
            assertFalse(r.ownership.mayControl(lease))
            r.ownership.release(lease)
            r.ownership.release(lease)
            assertFalse(r.ownership.isCurrent(lease))
            assertTrue(lease.revoked.isCompleted)
        }
    }

    @Test
    fun `revocation callback can claim newer work without the enclosing claim restoring its lease`() {
        Rig().use { r ->
            val old = r.claim()
            val middleId = UUID.randomUUID()
            val newestId = UUID.randomUUID()
            var newest: DownloadWorkerOwnership.Lease? = null
            old.revoked.invokeOnCompletion {
                r.ownership.reserve(newestId)
                newest = r.ownership.claim(newestId, 0, r.parent())
            }
            r.ownership.reserve(middleId)
            val middle = requireNotNull(r.ownership.claim(middleId, 0, r.parent()))

            assertTrue(middle.revoked.isCompleted)
            assertFalse(r.ownership.isCurrent(middle))
            assertTrue(r.ownership.mayStart(requireNotNull(newest)))
            r.ownership.release(old)
            r.ownership.release(middle)
            assertTrue(r.ownership.isCurrent(requireNotNull(newest)))
        }
    }

    @Test
    fun `revocation callback reservation survives the enclosing claim`() {
        Rig().use { r ->
            val old = r.claim()
            val middleId = UUID.randomUUID()
            val newestId = UUID.randomUUID()
            old.revoked.invokeOnCompletion { r.ownership.reserve(newestId) }
            r.ownership.reserve(middleId)
            val middle = requireNotNull(r.ownership.claim(middleId, 0, r.parent()))

            assertTrue(r.ownership.isCurrent(middle))
            assertTrue(r.ownership.mayControl(middle))
            assertFalse(r.ownership.mayStart(middle))
            r.ownership.release(old)
            val newest = requireNotNull(r.ownership.claim(newestId, 0, r.parent()))
            assertTrue(r.ownership.mayStart(newest))
        }
    }

    @Test
    fun `release and stop publish their empty state before revocation callbacks reenter`() {
        Rig().use { r ->
            val released = r.claim()
            var afterRelease: DownloadWorkerOwnership.Lease? = null
            released.revoked.invokeOnCompletion { afterRelease = r.claim() }
            r.ownership.release(released)
            assertTrue(r.ownership.mayStart(requireNotNull(afterRelease)))

            var afterStop: DownloadWorkerOwnership.Lease? = null
            requireNotNull(afterRelease).revoked.invokeOnCompletion { afterStop = r.claim() }
            r.ownership.stopRequests()
            assertTrue(r.ownership.mayStart(requireNotNull(afterStop)))
        }
    }

    @Test
    fun `higher attempt rejects an older active parent on the same Work id`() {
        Rig().use { r ->
            val old = r.claim(runAttemptCount = 2)
            val next = requireNotNull(r.ownership.claim(old.workId, 3, r.parent()))

            assertTrue(old.parentJob.isActive)
            assertNull(r.ownership.claim(old.workId, 2, old.parentJob))
            assertTrue(r.ownership.isCurrent(next))
            assertTrue(r.ownership.mayStart(next))
        }
    }

    @Test
    fun `release and same UUID reservation retain the highest observed attempt`() {
        Rig().use { r ->
            val finished = r.claim(runAttemptCount = 4)
            r.ownership.release(finished)
            r.ownership.reserve(finished.workId)

            assertNull(r.ownership.claim(finished.workId, 3, r.parent()))
            val next = requireNotNull(r.ownership.claim(finished.workId, 4, r.parent()))
            assertTrue(r.ownership.mayStart(next))
        }
    }

    @Test
    fun `stopping and reserving the same UUID does not erase its attempt floor`() {
        Rig().use { r ->
            val stopped = r.claim(runAttemptCount = 5)
            r.ownership.stopRequests()
            r.ownership.reserve(stopped.workId)

            assertNull(r.ownership.claim(stopped.workId, 4, r.parent()))
            val next = requireNotNull(r.ownership.claim(stopped.workId, 6, r.parent()))
            assertTrue(r.ownership.mayStart(next))
        }
    }

    @Test
    fun `a different UUID starts with its own attempt count`() {
        Rig().use { r ->
            r.claim(runAttemptCount = 8)
            val nextId = UUID.randomUUID()
            r.ownership.reserve(nextId)

            val next = requireNotNull(r.ownership.claim(nextId, 0, r.parent()))
            assertEquals(0, next.runAttemptCount)
            assertTrue(r.ownership.mayStart(next))
        }
    }

    @Test
    fun `negative attempts neither adopt a cold request nor replace its current owner`() {
        Rig().use { r ->
            assertThrows(IllegalArgumentException::class.java) {
                r.ownership.claim(UUID.randomUUID(), -1, r.parent())
            }
            val current = requireNotNull(r.ownership.claim(UUID.randomUUID(), 3, r.parent()))
            assertThrows(IllegalArgumentException::class.java) {
                r.ownership.claim(current.workId, -1, r.parent())
            }

            assertTrue(r.ownership.isCurrent(current))
            assertFalse(current.revoked.isCompleted)
        }
    }

    @Test
    fun `cancelled higher attempt cannot advance the attempt fence`() {
        Rig().use { r ->
            val current = r.claim(runAttemptCount = 3)
            val cancelled = r.parent().also { it.cancel() }
            assertThrows(CancellationException::class.java) {
                r.ownership.claim(current.workId, 9, cancelled)
            }

            val next = requireNotNull(r.ownership.claim(current.workId, 4, r.parent()))
            assertTrue(r.ownership.mayStart(next))
        }
    }

    @Test
    fun `two thread reservation and submission use the supplied Downloader monitor in command order`() {
        Rig().use { r ->
            val firstId = UUID.randomUUID()
            val nextId = UUID.randomUUID()
            val firstInsideSubmit = CountDownLatch(1)
            val allowFirstSubmit = CountDownLatch(1)
            val nextAttemptedMonitor = CountDownLatch(1)
            val nextEnteredMonitor = CountDownLatch(1)
            val submissions = Collections.synchronizedList(mutableListOf<UUID>())
            val threadFailure = AtomicReference<Throwable>()
            val first = Thread({
                try {
                    r.ownership.reserveAndSubmit(firstId) {
                        firstInsideSubmit.countDown()
                        // Test-only gate models preemption immediately before the nonblocking enqueue call.
                        check(allowFirstSubmit.await(5, TimeUnit.SECONDS))
                        submissions += firstId
                    }
                } catch (failure: Throwable) {
                    threadFailure.compareAndSet(null, failure)
                }
            }, "download-submit-first").apply { isDaemon = true }
            val next = Thread({
                try {
                    nextAttemptedMonitor.countDown()
                    synchronized(r.monitor) {
                        nextEnteredMonitor.countDown()
                        r.ownership.reserveAndSubmit(nextId) { submissions += nextId }
                    }
                } catch (failure: Throwable) {
                    threadFailure.compareAndSet(null, failure)
                }
            }, "download-submit-next").apply { isDaemon = true }

            try {
                first.start()
                assertTrue(firstInsideSubmit.await(5, TimeUnit.SECONDS))
                next.start()
                assertTrue(nextAttemptedMonitor.await(5, TimeUnit.SECONDS))
                awaitBlocked(next)
                assertEquals(1L, nextEnteredMonitor.count)
                assertTrue(submissions.isEmpty())
            } finally {
                allowFirstSubmit.countDown()
                first.join(5_000)
                next.join(5_000)
            }
            assertFalse(first.isAlive)
            assertFalse(next.isAlive)
            assertNull(threadFailure.get())
            assertEquals(listOf(firstId, nextId), submissions.toList())
            assertNull(r.ownership.claim(firstId, 0, r.parent()))
            assertTrue(r.ownership.mayStart(requireNotNull(r.ownership.claim(nextId, 0, r.parent()))))
        }
    }

    @Test
    fun `submission completion or failure never overwrites a reentrant reservation`() {
        for (failSubmission in listOf(false, true)) {
            Rig().use { r ->
                val current = r.claim()
                val submittedId = UUID.randomUUID()
                val newestId = UUID.randomUUID()
                val failure = IllegalStateException("Synthetic enqueue rejection")
                val thrown = runCatching {
                    r.ownership.reserveAndSubmit(submittedId) {
                        r.ownership.reserve(newestId)
                        if (failSubmission) throw failure
                    }
                }.exceptionOrNull()

                if (failSubmission) assertSame(failure, thrown) else assertNull(thrown)
                assertTrue(r.ownership.mayControl(current))
                assertFalse(r.ownership.mayStart(current))
                assertNull(r.ownership.claim(submittedId, 0, r.parent()))
                val next = requireNotNull(r.ownership.claim(newestId, 0, r.parent()))
                assertTrue(r.ownership.mayStart(next))
            }
        }
    }

    @Test
    fun `cancellation is submitted before old revocation can submit a successor`() {
        Rig().use { r ->
            val current = r.claim()
            val nextId = UUID.randomUUID()
            val events = mutableListOf<String>()
            var next: DownloadWorkerOwnership.Lease? = null
            current.revoked.invokeOnCompletion {
                events += "revoked"
                r.ownership.reserveAndSubmit(nextId) { events += "successor-submit" }
                next = r.ownership.claim(nextId, 0, r.parent())
            }

            r.ownership.stopAndSubmit { events += "cancel-submit" }

            assertEquals(listOf("cancel-submit", "revoked", "successor-submit"), events)
            assertTrue(r.ownership.mayStart(requireNotNull(next)))
        }
    }

    @Test
    fun `cancellation submission reentry is retained and its failure still revokes the old owner`() {
        for (failSubmission in listOf(false, true)) {
            Rig().use { r ->
                val current = r.claim()
                val nextId = UUID.randomUUID()
                var next: DownloadWorkerOwnership.Lease? = null
                val failure = IllegalStateException("Synthetic cancellation rejection")
                val thrown = runCatching {
                    r.ownership.stopAndSubmit {
                        r.ownership.reserveAndSubmit(nextId) {}
                        next = r.ownership.claim(nextId, 0, r.parent())
                        assertFalse(current.revoked.isCompleted)
                        if (failSubmission) throw failure
                    }
                }.exceptionOrNull()

                if (failSubmission) assertSame(failure, thrown) else assertNull(thrown)
                assertTrue(current.revoked.isCompleted)
                assertTrue(r.ownership.mayStart(requireNotNull(next)))
            }
        }
    }

    private fun awaitBlocked(thread: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (thread.isAlive && thread.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
            Thread.yield()
        }
        assertEquals(Thread.State.BLOCKED, thread.state)
    }
}
