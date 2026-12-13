package eu.kanade.tachiyomi.data.translation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class PendingTranslationDispatchTest {
    @Test
    fun stopBeforeCompletionSuppressesEvenAutomaticTranslationUntilExplicitRestart() {
        val dispatch = PendingTranslationDispatch()
        var pending = false
        var enqueued = false
        dispatch.mark(1) { pending = true }
        dispatch.cancel(1, { pending }) { pending = false }
        assertTrue(
            dispatch.onDownloaded(1) {
                enqueued = true
                true
            },
        )
        assertFalse(enqueued)
        dispatch.mark(1) { pending = true }
        assertTrue(
            dispatch.onDownloaded(1) {
                enqueued = pending
                true
            },
        )
        assertTrue(enqueued)
    }

    @Test
    fun stopWaitsForInFlightCompletionThenCancelsItsEnqueue() {
        val dispatch = PendingTranslationDispatch()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelStarted = CountDownLatch(1)
        val pending = AtomicBoolean(true)
        val enqueued = AtomicBoolean(false)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val completion = executor.submit {
                dispatch.onDownloaded(1) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    enqueued.set(true)
                    pending.set(false)
                    true
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val stop = executor.submit {
                cancelStarted.countDown()
                dispatch.cancel(1, pending::get) {
                    pending.set(false)
                    enqueued.set(false)
                }
            }
            assertTrue(cancelStarted.await(5, TimeUnit.SECONDS))
            assertFalse(stop.isDone)
            release.countDown()
            completion.get(5, TimeUnit.SECONDS)
            stop.get(5, TimeUnit.SECONDS)
            assertFalse(enqueued.get())
            assertFalse(pending.get())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun stopWithoutPendingDoesNotSuppressAnUnrelatedFutureDownload() {
        val dispatch = PendingTranslationDispatch()
        dispatch.cancel(1, { false }) {}
        var invoked = false
        assertFalse(
            dispatch.onDownloaded(1) {
                invoked = true
                false
            },
        )
        assertTrue(invoked)
    }

    @Test
    fun stopBeforeCompletionReportsSuppressedOutcomeSeparatelyFromEnqueued() {
        val dispatch = PendingTranslationDispatch()
        var pending = false
        var enqueued = false
        dispatch.mark(7) { pending = true }
        dispatch.cancel(7, { pending }) { pending = false }

        val outcome = dispatch.onDownloadedOutcome(7) {
            enqueued = true
            true
        }
        assertEquals(PendingTranslationDispatch.Outcome.SUPPRESSED_BY_STOP, outcome)
        assertFalse(enqueued)
    }

    @Test
    fun downloadCancellationClearsStoppedSuppressionSoFutureDownloadCanAutoTranslate() {
        val tracked = PendingTranslationDispatch(trackDownloadCancellation = true)
        val untracked = PendingTranslationDispatch(trackDownloadCancellation = false)
        var trackedPending = false
        var untrackedPending = false
        tracked.mark(99) { trackedPending = true }
        tracked.cancel(99, { trackedPending }) { trackedPending = false }
        untracked.mark(99) { untrackedPending = true }
        untracked.cancel(99, { untrackedPending }) { untrackedPending = false }

        PendingTranslationDispatch.clearStoppedForDownloadCancellation(listOf(99))

        var trackedInvoked = false
        assertEquals(
            PendingTranslationDispatch.Outcome.ENQUEUED,
            tracked.onDownloadedOutcome(99) {
                trackedInvoked = true
                true
            },
        )
        assertTrue(trackedInvoked)

        var untrackedInvoked = false
        assertEquals(
            PendingTranslationDispatch.Outcome.SUPPRESSED_BY_STOP,
            untracked.onDownloadedOutcome(99) {
                untrackedInvoked = true
                true
            },
        )
        assertFalse(untrackedInvoked)
    }
}
