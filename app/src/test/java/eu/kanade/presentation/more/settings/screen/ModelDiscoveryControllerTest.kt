package eu.kanade.presentation.more.settings.screen

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import li.joye.yakuyomi.engine.FailureKind
import li.joye.yakuyomi.engine.LlmModels
import li.joye.yakuyomi.engine.ModelInfo
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ModelDiscoveryControllerTest {
    private class Pending(val source: ModelDiscoverySource) {
        val response = CompletableDeferred<List<String>>()
        var failure: FailureKind? = null
        var exited = false
    }

    private class Rig(scope: CoroutineScope, nonCooperative: Boolean = false) {
        var source = sourceA()
        val calls = mutableListOf<Pending>()
        val selections = mutableListOf<String>()
        val notices = mutableListOf<FailureKind?>()
        val emptyMessages get() = notices.size
        val controller = ModelDiscoveryController(
            scope,
            currentSource = { source },
            loadModels = { captured ->
                val pending = Pending(captured)
                calls += pending
                try {
                    val ids = if (nonCooperative) {
                        withContext(NonCancellable) { pending.response.await() }
                    } else {
                        pending.response.await()
                    }
                    LlmModels.ListResult(ids.map { ModelInfo(it, it) }, pending.failure)
                } finally {
                    pending.exited = true
                }
            },
            onEmpty = { notices += it },
        )

        fun changeFromUi(next: ModelDiscoverySource) {
            controller.invalidate()
            source = next
        }

        fun select(picker: ModelDiscoveryController.Picker, model: String) =
            controller.select(picker, model, selections::add)
    }

    @Test
    fun `current response offers its models and selection writes once`() = runTest {
        val rig = Rig(backgroundScope)
        rig.controller.fetch()
        rig.controller.fetch()
        runCurrent()
        assertEquals(1, rig.calls.size)
        assertTrue(rig.calls.single().source.matches(sourceA()))
        assertTrue(rig.controller.state.value.fetching)
        rig.calls.single().response.complete(listOf("model-a", "model-b"))
        runCurrent()
        val picker = requireNotNull(rig.controller.state.value.picker)
        assertEquals(listOf("model-a", "model-b"), picker.models)
        assertFalse(rig.controller.state.value.fetching)
        assertTrue(rig.select(picker, "model-b"))
        assertFalse(rig.select(picker, "model-b"))
        assertEquals(listOf("model-b"), rig.selections)
        assertNull(rig.controller.state.value.picker)
        assertEquals(0, rig.emptyMessages)
    }

    @Test
    fun `changing any source field rejects a result before its observer runs`() = runTest {
        val changed = listOf(
            ModelDiscoverySource("sakura", "http://source-a.invalid/v1", "credential-a"),
            ModelDiscoverySource("custom", "http://source-b.invalid/v1", "credential-a"),
            ModelDiscoverySource("custom", "http://source-a.invalid/v1", "credential-b"),
        )
        for (next in changed) {
            val rig = Rig(backgroundScope)
            rig.controller.fetch()
            runCurrent()
            rig.source = next
            rig.calls.single().response.complete(listOf("stale-model"))
            runCurrent()
            assertNull(rig.controller.state.value.picker)
            assertFalse(rig.controller.state.value.fetching)
            assertEquals(0, rig.emptyMessages)
            rig.controller.close()
        }
    }

    @Test
    fun `stale DNS failure does not display a failure message`() = runTest {
        val rig = Rig(backgroundScope)
        rig.controller.fetch()
        runCurrent()
        rig.source = sourceB()
        rig.calls.single().failure = FailureKind.DNS
        rig.calls.single().response.complete(emptyList())
        runCurrent()
        assertEquals(0, rig.emptyMessages)
        assertNull(rig.controller.state.value.picker)
        assertFalse(rig.controller.state.value.fetching)
    }

    @Test
    fun `current empty response restores the fetch action and reports empty once`() = runTest {
        val rig = Rig(backgroundScope)
        rig.controller.fetch()
        runCurrent()
        rig.calls.single().response.complete(emptyList())
        runCurrent()
        assertEquals(1, rig.emptyMessages)
        assertFalse(rig.controller.state.value.fetching)
        assertNull(rig.controller.state.value.picker)
        rig.controller.fetch()
        runCurrent()
        assertEquals(2, rig.calls.size)
        rig.controller.close()
        runCurrent()
    }

    @Test
    fun `source observation cancels the old fetch and its finally cannot clear a new fetch`() = runTest {
        val rig = Rig(backgroundScope, nonCooperative = true)
        rig.controller.fetch()
        runCurrent()
        rig.source = sourceB()
        rig.controller.synchronizeConfiguration()
        assertFalse(rig.controller.state.value.fetching)
        rig.controller.fetch()
        runCurrent()
        assertEquals(2, rig.calls.size)
        assertTrue(rig.calls[1].source.matches(sourceB()))
        rig.calls[0].response.complete(listOf("stale-model"))
        runCurrent()
        assertTrue(rig.calls[0].exited)
        assertTrue(rig.controller.state.value.fetching)
        assertNull(rig.controller.state.value.picker)
        rig.calls[1].response.complete(listOf("current-model"))
        runCurrent()
        assertEquals(listOf("current-model"), rig.controller.state.value.picker?.models)
        assertFalse(rig.controller.state.value.fetching)
    }

    @Test
    fun `A to B to A UI edits never revive the first A request`() = runTest {
        val rig = Rig(backgroundScope, nonCooperative = true)
        rig.controller.fetch()
        runCurrent()
        rig.changeFromUi(sourceB())
        rig.changeFromUi(sourceA())
        rig.controller.fetch()
        runCurrent()
        assertEquals(2, rig.calls.size)
        assertTrue(rig.calls.all { it.source.matches(sourceA()) })
        rig.calls[0].response.complete(listOf("old-a-model"))
        runCurrent()
        assertTrue(rig.controller.state.value.fetching)
        assertNull(rig.controller.state.value.picker)
        rig.calls[1].response.complete(listOf("new-a-model"))
        runCurrent()
        assertEquals(listOf("new-a-model"), rig.controller.state.value.picker?.models)
    }

    @Test
    fun `selection reads current configuration before a delayed recomposition`() = runTest {
        val rig = Rig(backgroundScope)
        rig.controller.fetch()
        runCurrent()
        rig.calls.single().response.complete(listOf("model-a"))
        runCurrent()
        val picker = requireNotNull(rig.controller.state.value.picker)
        rig.source = sourceB()
        assertFalse(rig.select(picker, "model-a"))
        assertTrue(rig.selections.isEmpty())
        assertNull(rig.controller.state.value.picker)
    }

    @Test
    fun `old picker callbacks cannot dismiss or select a later picker with the same model id`() = runTest {
        val rig = Rig(backgroundScope)
        rig.controller.fetch()
        runCurrent()
        rig.calls[0].response.complete(listOf("shared-model"))
        runCurrent()
        val old = requireNotNull(rig.controller.state.value.picker)
        rig.controller.fetch()
        runCurrent()
        rig.calls[1].response.complete(listOf("shared-model"))
        runCurrent()
        val current = requireNotNull(rig.controller.state.value.picker)
        rig.controller.dismiss(old)
        assertFalse(rig.select(old, "shared-model"))
        assertSame(current, rig.controller.state.value.picker)
        assertTrue(rig.select(current, "shared-model"))
        assertEquals(listOf("shared-model"), rig.selections)
    }

    @Test
    fun `cancellation clears fetching without reporting an empty response`() = runTest {
        val rig = Rig(backgroundScope)
        rig.controller.fetch()
        runCurrent()
        rig.calls[0].response.completeExceptionally(CancellationException("fixture cancellation"))
        runCurrent()
        assertFalse(rig.controller.state.value.fetching)
        assertEquals(0, rig.emptyMessages)
        rig.controller.fetch()
        runCurrent()
        assertEquals(2, rig.calls.size)
        rig.controller.close()
        runCurrent()
    }

    @Test
    fun `unexpected loader failure clears fetching and preserves the exception`() = runTest {
        val errors = mutableListOf<Throwable>()
        val scope = CoroutineScope(
            SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, error ->
                errors += error
            },
        )
        val expected = IOException("fixture loader failure")
        val controller = ModelDiscoveryController(scope, ::sourceA, { throw expected }, {})
        try {
            controller.fetch()
            runCurrent()
            assertFalse(controller.state.value.fetching)
            assertNull(controller.state.value.picker)
            assertEquals(listOf(expected), errors)
        } finally {
            controller.close()
            scope.cancel()
        }
    }

    @Test
    fun `leaving the screen cancels fetching and late completion cannot reopen it`() = runTest {
        val rig = Rig(backgroundScope, nonCooperative = true)
        rig.controller.fetch()
        runCurrent()
        rig.controller.close()
        rig.calls.single().response.complete(listOf("late-model"))
        runCurrent()
        assertTrue(rig.calls.single().exited)
        assertFalse(rig.controller.state.value.fetching)
        assertNull(rig.controller.state.value.picker)
        rig.controller.fetch()
        runCurrent()
        assertEquals(1, rig.calls.size)
        assertEquals(0, rig.emptyMessages)
    }

    @Test
    fun `models outside the owned picker are not saved and credentials are not printable`() = runTest {
        val rig = Rig(backgroundScope)
        rig.controller.fetch()
        runCurrent()
        rig.calls.single().response.complete(listOf("model-a"))
        runCurrent()
        val picker = requireNotNull(rig.controller.state.value.picker)
        assertFalse(rig.select(picker, "not-listed"))
        assertTrue(rig.selections.isEmpty())
        for (printable in listOf(rig.source.toString(), rig.controller.state.value.toString())) {
            assertFalse(printable.contains("credential-a"))
            assertFalse(printable.contains("source-a.invalid"))
        }
        rig.controller.close()
    }

    private companion object {
        fun sourceA() = ModelDiscoverySource("custom", "http://source-a.invalid/v1", "credential-a")
        fun sourceB() = ModelDiscoverySource("custom", "http://source-b.invalid/v1", "credential-b")
    }
}
