package mihon.nightread

import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.nightread.NightConcurrency.MB
import eu.kanade.tachiyomi.data.nightread.NightGovernor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.NcnnForwardAbortedException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread

/**
 * Runtime Android OS thread-priority and lock-contention tests for [NightGovernor.forwardHook].
 * Exercises real Android [Process.myTid], [Process.setThreadPriority], and [Process.getThreadPriority]
 * on isolated `app.yomitori.yakuyomi.audit` without loading native NCNN models.
 */
@RunWith(AndroidJUnit4::class)
class NightGovernorContentionInstrumentationTest {

    @Test
    fun twoNightWorkersSerializeLockedForwardAndSecondAbortsPromptlyOnYield() {
        runBlocking {
            assertAuditPackage()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val busy = MutableStateFlow(false)
                val governor = NightGovernor(
                    scope = scope,
                    busy = busy,
                    pagesCap = { 2 },
                    heapFree = { 512 * MB },
                    maxMemory = 512 * MB,
                    thermalThrottled = { false },
                    setNice = { tid, nice -> Process.setThreadPriority(tid, nice) },
                    myTid = Process::myTid,
                    now = SystemClock::elapsedRealtime,
                    log = {},
                    gc = {},
                )
                val gate = governor.openChapter()
                val a1 = checkNotNull(gate.admit(10 * MB) { false })
                val a2 = checkNotNull(gate.admit(10 * MB) { false })

                val worker1InBlock = CountDownLatch(1)
                val releaseWorker1 = CountDownLatch(1)
                val worker2Ready = CountDownLatch(1)
                val concurrentInBlock = AtomicInteger(0)
                val maxConcurrent = AtomicInteger(0)
                val tid1Ref = AtomicInteger(-1)
                val tid2Ref = AtomicInteger(-1)
                val worker1NiceAfterForward = AtomicInteger(Int.MIN_VALUE)
                val worker2NiceOnAbort = AtomicInteger(Int.MIN_VALUE)
                val worker2EnteredBlock = AtomicBoolean(false)
                val worker1Failure = AtomicReference<Throwable?>(null)
                val worker2Failure = AtomicReference<Throwable?>(null)
                val slot2Ceil = AtomicInteger(-1)

                val t1 = thread(name = "yaku-audit-night-1") {
                    try {
                        val work1 = governor.newWork { !gate.keep(a1) }
                        runBlocking(governor.workElement(work1)) {
                            val slot1 = governor.enter()
                            work1.slot = slot1
                            tid1Ref.set(slot1.tid)
                            try {
                                governor.forwardHook.aroundLockedForward {
                                    val c = concurrentInBlock.incrementAndGet()
                                    maxConcurrent.accumulateAndGet(c, ::maxOf)
                                    worker1InBlock.countDown()
                                    try {
                                        assertTrue(
                                            "Worker 1 release latch timed out",
                                            releaseWorker1.await(5, TimeUnit.SECONDS),
                                        )
                                    } finally {
                                        concurrentInBlock.decrementAndGet()
                                    }
                                }
                                worker1NiceAfterForward.set(Process.getThreadPriority(Process.myTid()))
                            } finally {
                                governor.exit(slot1)
                            }
                        }
                    } catch (t: Throwable) {
                        worker1Failure.set(t)
                    }
                }
                assertTrue("Worker 1 failed to enter forward block", worker1InBlock.await(5, TimeUnit.SECONDS))

                val t2 = thread(name = "yaku-audit-night-2") {
                    val work2 = governor.newWork { !gate.keep(a2) }
                    runBlocking(governor.workElement(work2)) {
                        val slot2 = governor.enter()
                        work2.slot = slot2
                        tid2Ref.set(slot2.tid)
                        try {
                            worker2Ready.countDown()
                            governor.forwardHook.aroundLockedForward {
                                worker2EnteredBlock.set(true)
                                val c = concurrentInBlock.incrementAndGet()
                                maxConcurrent.accumulateAndGet(c, ::maxOf)
                                concurrentInBlock.decrementAndGet()
                            }
                        } catch (e: NcnnForwardAbortedException) {
                            worker2NiceOnAbort.set(Process.getThreadPriority(Process.myTid()))
                            worker2Failure.set(e)
                        } catch (t: Throwable) {
                            worker2Failure.set(t)
                        } finally {
                            slot2Ceil.set(slot2.ceil)
                            governor.exit(slot2)
                        }
                    }
                }
                assertTrue("Worker 2 failed to start", worker2Ready.await(5, TimeUnit.SECONDS))
                awaitTimedWaiting(t2)

                assertFalse("Worker 2 must not overlap Worker 1 inside forward block", worker2EnteredBlock.get())
                assertEquals("Worker 1 must stay at nice 0 in EXCLUSIVE", 0, Process.getThreadPriority(tid1Ref.get()))
                assertEquals("Worker 2 must start at nice 0 in EXCLUSIVE", 0, Process.getThreadPriority(tid2Ref.get()))

                // Trigger YIELD while Worker 1 still holds nightForwardLock.
                busy.value = true
                withTimeout(2_000) { governor.mode.first { it == NightGovernor.Mode.YIELD } }

                assertEquals(
                    "Worker 1 in inference must retain nice 0 during YIELD",
                    0,
                    Process.getThreadPriority(tid1Ref.get()),
                )

                val abortStartNs = System.nanoTime()
                t2.join(400)
                val abortElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - abortStartNs)
                assertFalse("Worker 2 must abort promptly while Worker 1 is still active", t2.isAlive)
                assertTrue("Worker 2 abort latency ($abortElapsedMs ms) exceeded 400ms", abortElapsedMs < 400L)
                assertTrue(
                    "Worker 2 must fail with NcnnForwardAbortedException, got ${worker2Failure.get()}",
                    worker2Failure.get() is NcnnForwardAbortedException,
                )
                assertFalse("Worker 2 must never enter forward block", worker2EnteredBlock.get())
                assertEquals(
                    "Worker 2 OS priority must drop to YIELD_NICE while waiting",
                    NightGovernor.YIELD_NICE,
                    worker2NiceOnAbort.get(),
                )
                assertEquals("Contended waiter must not raise ceiling before aborting", 0, slot2Ceil.get())

                releaseWorker1.countDown()
                t1.join(5_000)
                assertFalse("Worker 1 thread must terminate", t1.isAlive)
                assertNull("Worker 1 unexpected failure: ${worker1Failure.get()}", worker1Failure.get())
                assertEquals("Mutual exclusion inside forward block violated", 1, maxConcurrent.get())
                assertEquals(
                    "Worker 1 must restore nice to YIELD_NICE upon exiting forward",
                    NightGovernor.YIELD_NICE,
                    worker1NiceAfterForward.get(),
                )

                gate.release(a1)
                gate.release(a2)
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun governorHookHandsOffFairSharedLockToHighPriorityTranslationWithoutWorker2Interference() {
        runBlocking {
            assertAuditPackage()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val busy = MutableStateFlow(false)
                val governor = NightGovernor(
                    scope = scope,
                    busy = busy,
                    pagesCap = { 2 },
                    heapFree = { 512 * MB },
                    maxMemory = 512 * MB,
                    thermalThrottled = { false },
                    setNice = { tid, nice -> Process.setThreadPriority(tid, nice) },
                    myTid = Process::myTid,
                    now = SystemClock::elapsedRealtime,
                    log = {},
                    gc = {},
                )
                val gate = governor.openChapter()
                val a1 = checkNotNull(gate.admit(10 * MB) { false })
                val a2 = checkNotNull(gate.admit(10 * MB) { false })

                val sharedEngineLock = ReentrantLock(true)
                val events = Collections.synchronizedList(ArrayList<String>())
                val worker1HoldingEngineLock = CountDownLatch(1)
                val releaseWorker1 = CountDownLatch(1)
                val worker2Ready = CountDownLatch(1)
                val worker1NiceAfter = AtomicInteger(Int.MIN_VALUE)
                val worker2NiceOnAbort = AtomicInteger(Int.MIN_VALUE)
                val worker2EnteredSharedLock = AtomicBoolean(false)
                val translationNiceInLock = AtomicInteger(Int.MIN_VALUE)
                val worker1Failure = AtomicReference<Throwable?>(null)
                val worker2Failure = AtomicReference<Throwable?>(null)
                val translationFailure = AtomicReference<Throwable?>(null)
                val slot2Ceil = AtomicInteger(-1)

                val t1 = thread(name = "yaku-audit-night-handoff-1") {
                    try {
                        val work1 = governor.newWork { !gate.keep(a1) }
                        runBlocking(governor.workElement(work1)) {
                            val slot1 = governor.enter()
                            work1.slot = slot1
                            try {
                                governor.forwardHook.aroundLockedForward {
                                    sharedEngineLock.lock()
                                    try {
                                        events += "night1-enter"
                                        worker1HoldingEngineLock.countDown()
                                        assertTrue(
                                            "Worker 1 release latch timed out",
                                            releaseWorker1.await(5, TimeUnit.SECONDS),
                                        )
                                        events += "night1-exit"
                                    } finally {
                                        sharedEngineLock.unlock()
                                    }
                                }
                                worker1NiceAfter.set(Process.getThreadPriority(Process.myTid()))
                            } finally {
                                governor.exit(slot1)
                            }
                        }
                    } catch (t: Throwable) {
                        worker1Failure.set(t)
                    }
                }
                assertTrue(
                    "Worker 1 failed to acquire shared engine lock",
                    worker1HoldingEngineLock.await(5, TimeUnit.SECONDS),
                )

                val t2 = thread(name = "yaku-audit-night-handoff-2") {
                    val work2 = governor.newWork { !gate.keep(a2) }
                    runBlocking(governor.workElement(work2)) {
                        val slot2 = governor.enter()
                        work2.slot = slot2
                        try {
                            worker2Ready.countDown()
                            governor.forwardHook.aroundLockedForward {
                                sharedEngineLock.lock()
                                try {
                                    worker2EnteredSharedLock.set(true)
                                    events += "night2-enter"
                                } finally {
                                    sharedEngineLock.unlock()
                                }
                            }
                        } catch (e: NcnnForwardAbortedException) {
                            worker2NiceOnAbort.set(Process.getThreadPriority(Process.myTid()))
                            worker2Failure.set(e)
                        } catch (t: Throwable) {
                            worker2Failure.set(t)
                        } finally {
                            slot2Ceil.set(slot2.ceil)
                            governor.exit(slot2)
                        }
                    }
                }
                assertTrue("Worker 2 failed to start", worker2Ready.await(5, TimeUnit.SECONDS))
                awaitTimedWaiting(t2)

                // Third high-priority thread simulating Translation requesting sharedEngineLock during YIELD.
                val t3 = thread(name = "yaku-audit-translation-hi") {
                    try {
                        Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
                        sharedEngineLock.lock()
                        try {
                            translationNiceInLock.set(Process.getThreadPriority(Process.myTid()))
                            events += "translation-enter"
                            Thread.sleep(30)
                            events += "translation-exit"
                        } finally {
                            sharedEngineLock.unlock()
                        }
                    } catch (t: Throwable) {
                        translationFailure.set(t)
                    }
                }
                val queueDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (!sharedEngineLock.hasQueuedThread(t3) && System.nanoTime() < queueDeadline) {
                    Thread.sleep(5)
                }
                assertTrue(
                    "Translation thread must be queued on sharedEngineLock",
                    sharedEngineLock.hasQueuedThread(t3),
                )

                busy.value = true
                withTimeout(2_000) { governor.mode.first { it == NightGovernor.Mode.YIELD } }

                t2.join(1_000)
                assertFalse("Worker 2 must abort on YIELD without blocking Translation", t2.isAlive)
                assertTrue(
                    "Worker 2 must abort with NcnnForwardAbortedException",
                    worker2Failure.get() is NcnnForwardAbortedException,
                )
                assertFalse("Worker 2 must never acquire sharedEngineLock", worker2EnteredSharedLock.get())
                assertEquals(
                    "Worker 2 OS priority must be YIELD_NICE",
                    NightGovernor.YIELD_NICE,
                    worker2NiceOnAbort.get(),
                )
                assertEquals("Worker 2 must not boost nice before aborting", 0, slot2Ceil.get())

                releaseWorker1.countDown()
                t1.join(5_000)
                t3.join(5_000)
                assertFalse("Worker 1 must finish cleanly", t1.isAlive)
                assertFalse("Translation thread must finish cleanly", t3.isAlive)
                assertNull("Worker 1 failed: ${worker1Failure.get()}", worker1Failure.get())
                assertNull("Translation thread failed: ${translationFailure.get()}", translationFailure.get())

                assertEquals(
                    "Translation must receive sharedEngineLock immediately after Worker 1",
                    listOf("night1-enter", "night1-exit", "translation-enter", "translation-exit"),
                    events.toList(),
                )
                assertEquals("Translation thread must run at default priority", 0, translationNiceInLock.get())
                assertEquals(
                    "Worker 1 must restore OS priority to YIELD_NICE after releasing lock",
                    NightGovernor.YIELD_NICE,
                    worker1NiceAfter.get(),
                )

                gate.release(a1)
                gate.release(a2)
            } finally {
                scope.cancel()
            }
        }
    }

    private fun assertAuditPackage() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("Use the isolated audit package", AUDIT_PACKAGE, context.packageName)
    }

    private fun awaitTimedWaiting(worker: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (worker.state != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
            Thread.sleep(5)
        }
    }

    private companion object {
        const val AUDIT_PACKAGE = "app.yomitori.yakuyomi.audit"
    }
}
