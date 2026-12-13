package eu.kanade.tachiyomi.data.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class DownloadWorkerFailureTest {
    @Test
    fun `normal completion and generation cancellation do not signal failure`() {
        val failures = DownloadWorkerFailure()
        failures.record(null)
        failures.record(CancellationException("owned generation stopped"))

        assertFalse(failures.signalled.isCompleted)
        failures.throwIfPresent()
    }

    @Test
    fun `ordinary failure wakes a suspended waiter and retains its original object`() = runTest {
        val failures = DownloadWorkerFailure()
        val observed = CompletableDeferred<Unit>()
        val waiter = backgroundScope.launch {
            failures.signalled.await()
            observed.complete(Unit)
        }
        runCurrent()
        assertFalse(observed.isCompleted)

        val original = IOException("owned test failure")
        failures.record(original)
        observed.await()

        assertSame(original, assertThrows(IOException::class.java) { failures.throwIfPresent() })
        assertTrue(original.suppressed.isEmpty())
        waiter.join()
    }

    @Test
    fun `body and handler recording the same failure do not suppress it against itself`() {
        val failures = DownloadWorkerFailure()
        val original = IllegalArgumentException("owned test failure")
        repeat(3) { failures.record(original) }

        assertSame(original, assertThrows(IllegalArgumentException::class.java) { failures.throwIfPresent() })
        assertTrue(original.suppressed.isEmpty())
    }

    @Test
    fun `later ordinary failure preserves the first failure and both original objects`() {
        val failures = DownloadWorkerFailure()
        val first = IOException("first")
        val second = IllegalStateException("second")
        failures.record(first)
        failures.record(second)
        failures.record(second)

        assertSame(first, assertThrows(IOException::class.java) { failures.throwIfPresent() })
        assertEquals(1, first.suppressed.size)
        assertSame(second, first.suppressed.single())
    }

    @Test
    fun `fatal failure takes precedence over ordinary failures in either record order`() {
        for (fatalFirst in listOf(false, true)) {
            val failures = DownloadWorkerFailure()
            val ordinary = IOException("ordinary")
            val fatal = AssertionError("synthetic fatal")
            listOf(ordinary, fatal).let { if (fatalFirst) it.reversed() else it }.forEach(failures::record)

            assertSame(fatal, assertThrows(AssertionError::class.java) { failures.throwIfPresent() })
            assertEquals(1, fatal.suppressed.size)
            assertSame(ordinary, fatal.suppressed.single())
        }
    }

    @Test
    fun `all synthetic fatal categories retain identity instead of becoming ordinary failures`() {
        val fatalSignals = listOf(
            AssertionError("synthetic"),
            OutOfMemoryError("synthetic"),
            LinkageError("synthetic"),
            StackOverflowError("synthetic"),
        )
        for (fatal in fatalSignals) {
            val failures = DownloadWorkerFailure()
            failures.record(IOException("ordinary"))
            failures.record(fatal)

            assertSame(fatal, assertThrows(fatal.javaClass) { failures.throwIfPresent() })
        }
    }

    @Test
    fun `duplicate handler failure already nested below promoted fatal is not added again`() {
        val failures = DownloadWorkerFailure()
        val first = IOException("first")
        val second = IllegalStateException("second")
        val fatal = AssertionError("synthetic fatal")
        failures.record(first)
        failures.record(second)
        failures.record(fatal)
        failures.record(second)

        assertSame(fatal, assertThrows(AssertionError::class.java) { failures.throwIfPresent() })
        assertEquals(1, fatal.suppressed.size)
        assertSame(first, fatal.suppressed.single())
        assertSame(second, first.suppressed.single())
    }

    @Test
    fun `later fatal preserves first fatal identity and retains later original error once`() {
        val failures = DownloadWorkerFailure()
        val first = LinkageError("first synthetic fatal")
        val second = AssertionError("second synthetic fatal")
        failures.record(first)
        failures.record(second)
        failures.record(second)

        assertSame(first, assertThrows(LinkageError::class.java) { failures.throwIfPresent() })
        assertEquals(1, first.suppressed.size)
        assertSame(second, first.suppressed.single())
    }

    @Test
    fun `concurrent ordinary and fatal records preserve fatal identity and both causes`() {
        val failures = DownloadWorkerFailure()
        val ordinary = IOException("ordinary")
        val fatal = AssertionError("synthetic fatal")
        val barrier = CyclicBarrier(2)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val calls = listOf(ordinary, fatal).map { error ->
                executor.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    failures.record(error)
                }
            }
            calls.forEach { it.get(5, TimeUnit.SECONDS) }

            assertTrue(failures.signalled.isCompleted)
            assertSame(fatal, assertThrows(AssertionError::class.java) { failures.throwIfPresent() })
            assertEquals(1, fatal.suppressed.size)
            assertSame(ordinary, fatal.suppressed.single())
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `a successor session does not inherit predecessor failure state`() {
        val old = DownloadWorkerFailure()
        val successor = DownloadWorkerFailure()
        val original = IOException("old session")
        old.record(original)

        assertSame(original, assertThrows(IOException::class.java) { old.throwIfPresent() })
        assertFalse(successor.signalled.isCompleted)
        successor.throwIfPresent()
    }

    @Test
    fun `parent cancellation retains identity with a fatal drain error suppressed once`() {
        val cancellation = CancellationException("framework stopped Worker")
        val fatal = AssertionError("synthetic drain fatal")

        assertSame(cancellation, DownloadWorkerFailure.combine(cancellation, fatal))
        assertSame(cancellation, DownloadWorkerFailure.combine(cancellation, fatal))
        assertEquals(1, cancellation.suppressed.size)
        assertSame(fatal, cancellation.suppressed.single())
    }

    @Test
    fun `fatal drain error replaces an ordinary primary while retaining its original object`() {
        val primary = IOException("worker operation")
        val fatal = LinkageError("synthetic drain fatal")

        assertSame(fatal, DownloadWorkerFailure.combine(primary, fatal))
        assertSame(primary, fatal.suppressed.single())
    }

    @Test
    fun `ordinary drain error cannot replace an existing fatal primary`() {
        val primary = AssertionError("synthetic primary fatal")
        val drain = IOException("drain")

        assertSame(primary, DownloadWorkerFailure.combine(primary, drain))
        assertSame(drain, primary.suppressed.single())
    }

    @Test
    fun `combining the same primary and drain error never suppresses itself`() {
        val original = AssertionError("synthetic")

        assertSame(original, DownloadWorkerFailure.combine(original, original))
        assertTrue(original.suppressed.isEmpty())
    }

    @Test
    fun `owned handler receives failures while standalone launch retains its inherited handler`() = runTest {
        val failures = DownloadWorkerFailure()
        val inheritedCalls = AtomicInteger()
        val inheritedFailure = AtomicReference<Throwable>()
        val inherited = CoroutineExceptionHandler { _, error ->
            inheritedFailure.set(error)
            inheritedCalls.incrementAndGet()
        }
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler) + inherited)
        try {
            val owned = IOException("owned")
            scope.launch(CoroutineExceptionHandler { _, error -> failures.record(error) }) { throw owned }
            runCurrent()

            assertEquals(0, inheritedCalls.get())
            assertSame(owned, assertThrows(IOException::class.java) { failures.throwIfPresent() })

            val standalone = IOException("standalone")
            scope.launch { throw standalone }
            runCurrent()

            assertEquals(1, inheritedCalls.get())
            assertSame(standalone, inheritedFailure.get())
        } finally {
            requireNotNull(scope.coroutineContext[Job]).cancelAndJoin()
        }
    }

    @Test
    fun `failure signal followed by drain cancellation retains original generation cause`() = runTest {
        val failures = DownloadWorkerFailure()
        val allowRethrow = CompletableDeferred<Unit>()
        val completed = CompletableDeferred<Throwable?>()
        val original = IllegalArgumentException("owned generation")
        val scope = CoroutineScope(
            SupervisorJob() + StandardTestDispatcher(testScheduler) +
                CoroutineExceptionHandler { _, error -> failures.record(error) },
        )
        try {
            val generation = scope.launch {
                try {
                    throw original
                } catch (error: Throwable) {
                    failures.record(error)
                    // Force the Worker-drain interleaving between recording and rethrowing.
                    withContext(NonCancellable) { allowRethrow.await() }
                    throw error
                }
            }
            generation.invokeOnCompletion { completed.complete(it) }
            runCurrent()
            assertTrue(failures.signalled.isCompleted)

            generation.cancel()
            assertFalse(generation.isCompleted)
            allowRethrow.complete(Unit)
            generation.join()

            assertSame(original, completed.await())
            assertSame(original, assertThrows(IllegalArgumentException::class.java) { failures.throwIfPresent() })
            assertTrue(original.suppressed.isEmpty())
        } finally {
            allowRethrow.complete(Unit)
            requireNotNull(scope.coroutineContext[Job]).cancelAndJoin()
        }
    }

    @Test
    fun `generation catch preserves its received error and signals after child cleanup drains`() = runTest {
        val failures = DownloadWorkerFailure()
        val cleanupEntered = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        val completed = CompletableDeferred<Throwable?>()
        val caughtByGeneration = CompletableDeferred<Throwable>()
        val original = IllegalArgumentException("owned generation")
        val scope = CoroutineScope(
            SupervisorJob() + StandardTestDispatcher(testScheduler) +
                CoroutineExceptionHandler { _, error -> failures.record(error) },
        )
        try {
            val generation = scope.launch {
                try {
                    supervisorScope {
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            try {
                                awaitCancellation()
                            } finally {
                                withContext(NonCancellable) {
                                    cleanupEntered.complete(Unit)
                                    releaseCleanup.await()
                                }
                            }
                        }
                        throw original
                    }
                } catch (error: Throwable) {
                    // supervisorScope may recover the stacktrace before this owned boundary.
                    caughtByGeneration.complete(error)
                    failures.record(error)
                    throw error
                }
            }
            generation.invokeOnCompletion { completed.complete(it) }
            runCurrent()
            cleanupEntered.await()

            assertFalse(generation.isCompleted)
            assertFalse(caughtByGeneration.isCompleted)
            assertFalse(failures.signalled.isCompleted)

            releaseCleanup.complete(Unit)
            generation.join()

            val received = caughtByGeneration.await()
            // Recovery is owned by coroutines, not by DownloadWorkerFailure. A recovered
            // exception must remain linked to the exact upstream instance through its cause.
            if (received !== original) assertSame(original, received.cause)
            assertSame(received, completed.await())
            assertSame(received, assertThrows(IllegalArgumentException::class.java) { failures.throwIfPresent() })
            assertTrue(original.suppressed.isEmpty())
            assertTrue(received.suppressed.isEmpty())
        } finally {
            releaseCleanup.complete(Unit)
            requireNotNull(scope.coroutineContext[Job]).cancelAndJoin()
        }
    }
}
