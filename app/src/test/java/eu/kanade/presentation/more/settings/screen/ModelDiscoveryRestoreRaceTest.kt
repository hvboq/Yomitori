package eu.kanade.presentation.more.settings.screen

import eu.kanade.tachiyomi.data.backup.TranslationSettingsRestoreFence
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import li.joye.yakuyomi.engine.LlmModels
import li.joye.yakuyomi.engine.ModelInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ModelDiscoveryRestoreRaceTest {
    private class Rig(scope: CoroutineScope) {
        val source = AtomicReference(sourceA())
        val model = AtomicReference("initial-model")
        val response = CompletableDeferred<List<String>>()
        val controller = ModelDiscoveryController(
            scope,
            currentSource = source::get,
            loadModels = { LlmModels.ListResult(response.await().map { ModelInfo(it, it) }) },
            onEmpty = { error("Fixture models must not be empty") },
        )
    }

    @Test
    fun `restore cannot change the source between selection validation and its model write`() = runTest {
        val fence = TranslationSettingsRestoreFence.application
        assertEquals(0, fence.state.value.activeRestores)
        val rig = Rig(backgroundScope)
        val aboutToBegin = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val workerFailure = AtomicReference<Throwable?>(null)
        val worker = Thread {
            try {
                aboutToBegin.countDown()
                fence.beginRestore().use {
                    rig.source.set(sourceB())
                    rig.model.set("restored-b")
                    entered.countDown()
                    release.await()
                }
            } catch (error: Throwable) {
                workerFailure.set(error)
            }
        }.apply {
            name = "model-discovery-restore-fixture"
            isDaemon = true
        }
        var sourceAtCommit: ModelDiscoverySource? = null
        var selected = false
        try {
            rig.controller.fetch()
            runCurrent()
            rig.response.complete(listOf("model-a"))
            runCurrent()
            val picker = requireNotNull(rig.controller.state.value.picker)

            selected = rig.controller.select(picker, "model-a") { model ->
                worker.start()
                assertTrue(aboutToBegin.await(WAIT_SECONDS, TimeUnit.SECONDS), "Restore worker did not start")
                awaitRestoreEntryOrMonitorBlock(worker, entered)
                sourceAtCommit = rig.source.get()
                rig.model.set(model)
            }
        } finally {
            release.countDown()
            if (worker.state != Thread.State.NEW) {
                worker.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
                if (worker.isAlive) {
                    worker.interrupt()
                    worker.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
                }
            }
            rig.controller.close()
            assertFalse(worker.isAlive, "Restore worker must terminate during fixture cleanup")
            assertEquals(0, fence.state.value.activeRestores, "Fixture must close its restore lease")
        }

        assertNull(workerFailure.get(), "Restore worker failed")
        assertTrue(selected)
        assertTrue(sourceAtCommit?.matches(sourceA()) == true, SOURCE_CHANGED_BEFORE_COMMIT)
        assertTrue(rig.source.get().matches(sourceB()))
        assertEquals("restored-b", rig.model.get(), SOURCE_CHANGED_BEFORE_COMMIT)
    }

    @Test
    fun `an active restore rejects an already captured picker before source values change`() = runTest {
        val fence = TranslationSettingsRestoreFence.application
        assertEquals(0, fence.state.value.activeRestores)
        val rig = Rig(backgroundScope)
        try {
            rig.controller.fetch()
            runCurrent()
            rig.response.complete(listOf("model-a"))
            runCurrent()
            val picker = requireNotNull(rig.controller.state.value.picker)

            fence.beginRestore().use {
                assertEquals(1, fence.state.value.activeRestores)
                assertTrue(rig.source.get().matches(sourceA()))
                assertFalse(
                    rig.controller.select(picker, "model-a", rig.model::set),
                    "MODEL_DISCOVERY_ACTIVE_RESTORE_ACCEPTED_CAPTURED_PICKER",
                )
                assertEquals("initial-model", rig.model.get())
            }
        } finally {
            rig.controller.close()
            assertEquals(0, fence.state.value.activeRestores, "Fixture must close its restore lease")
        }
    }

    @Test
    fun `selection validates the source inside the same fence as its model write`() = runTest {
        val fence = TranslationSettingsRestoreFence.application
        assertEquals(0, fence.state.value.activeRestores)
        val source = AtomicReference(sourceA())
        val model = AtomicReference("initial-model")
        val response = CompletableDeferred<List<String>>()
        val aboutToBegin = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val workerFailure = AtomicReference<Throwable?>(null)
        val worker = Thread {
            try {
                aboutToBegin.countDown()
                fence.beginRestore().use {
                    source.set(sourceB())
                    model.set("restored-b")
                    entered.countDown()
                    release.await()
                }
            } catch (error: Throwable) {
                workerFailure.set(error)
            }
        }.apply {
            name = "model-discovery-validation-restore-fixture"
            isDaemon = true
        }
        var armValidationRead = false
        var validationReadObserved = false
        val controller = ModelDiscoveryController(
            backgroundScope,
            currentSource = {
                val captured = source.get()
                if (armValidationRead) {
                    armValidationRead = false
                    validationReadObserved = true
                    worker.start()
                    assertTrue(aboutToBegin.await(WAIT_SECONDS, TimeUnit.SECONDS), "Restore worker did not start")
                    awaitRestoreEntryOrFenceMonitorBlock(worker, entered)
                }
                captured
            },
            loadModels = { LlmModels.ListResult(response.await().map { ModelInfo(it, it) }) },
            onEmpty = { error("Fixture models must not be empty") },
        )
        var sourceAtCommit: ModelDiscoverySource? = null
        var selected = false
        try {
            controller.fetch()
            runCurrent()
            response.complete(listOf("model-a"))
            runCurrent()
            val picker = requireNotNull(controller.state.value.picker)

            armValidationRead = true
            selected = controller.select(picker, "model-a") { selectedModel ->
                sourceAtCommit = source.get()
                model.set(selectedModel)
            }
        } finally {
            release.countDown()
            if (worker.state != Thread.State.NEW) {
                worker.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
                if (worker.isAlive) {
                    worker.interrupt()
                    worker.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
                }
            }
            controller.close()
            assertFalse(worker.isAlive, "Restore worker must terminate during fixture cleanup")
            assertEquals(0, fence.state.value.activeRestores, "Fixture must close its restore lease")
        }

        val marker = "MODEL_DISCOVERY_SOURCE_VALIDATION_OUTSIDE_SELECTION_FENCE"
        assertNull(workerFailure.get(), "Restore worker failed")
        assertTrue(validationReadObserved, "Fixture must intercept selection source validation")
        assertTrue(selected, marker)
        assertTrue(sourceAtCommit?.matches(sourceA()) == true, marker)
        assertTrue(source.get().matches(sourceB()))
        assertEquals("restored-b", model.get(), marker)
    }

    @Test
    fun `a completed restore invalidates its old picker even when source values are unchanged`() = runTest {
        val fence = TranslationSettingsRestoreFence.application
        assertEquals(0, fence.state.value.activeRestores)
        val rig = Rig(backgroundScope)
        try {
            rig.controller.fetch()
            runCurrent()
            rig.response.complete(listOf("model-a"))
            runCurrent()
            val oldPicker = requireNotNull(rig.controller.state.value.picker)

            fence.beginRestore().use { assertTrue(rig.source.get().matches(sourceA())) }
            assertFalse(
                rig.controller.select(oldPicker, "model-a", rig.model::set),
                "MODEL_DISCOVERY_COMPLETED_RESTORE_REVIVED_OLD_PICKER",
            )
            assertEquals("initial-model", rig.model.get())

            rig.controller.fetch()
            runCurrent()
            val freshPicker = requireNotNull(rig.controller.state.value.picker)
            assertTrue(freshPicker !== oldPicker)
            assertTrue(rig.controller.select(freshPicker, "model-a", rig.model::set))
            assertEquals("model-a", rig.model.get())
        } finally {
            rig.controller.close()
            assertEquals(0, fence.state.value.activeRestores)
        }
    }

    private fun awaitRestoreEntryOrMonitorBlock(worker: Thread, entered: CountDownLatch) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (entered.count != 0L && worker.state != Thread.State.BLOCKED) {
            assertTrue(worker.isAlive, "Restore worker exited before reaching the restore fence")
            assertTrue(System.nanoTime() < deadline, "Restore worker neither entered nor blocked on the fence")
            Thread.yield()
        }
    }

    private fun awaitRestoreEntryOrFenceMonitorBlock(worker: Thread, entered: CountDownLatch) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (entered.count != 0L) {
            if (
                worker.state == Thread.State.BLOCKED && worker.stackTrace.any {
                    it.className == TranslationSettingsRestoreFence::class.java.name && it.methodName == "beginRestore"
                }
            ) {
                return
            }
            assertTrue(worker.isAlive, "Restore worker exited before reaching the restore fence")
            assertTrue(System.nanoTime() < deadline, "Restore worker neither entered nor blocked on the fence")
            Thread.yield()
        }
    }

    private companion object {
        const val WAIT_SECONDS = 5L
        const val SOURCE_CHANGED_BEFORE_COMMIT = "MODEL_DISCOVERY_RESTORE_CHANGED_SOURCE_BEFORE_SELECTION_COMMIT"

        fun sourceA() = ModelDiscoverySource("custom", "", "dummy-a")
        fun sourceB() = ModelDiscoverySource("sakura", "", "dummy-b")
    }
}
