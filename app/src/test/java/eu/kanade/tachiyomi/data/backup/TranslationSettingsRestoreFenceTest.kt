package eu.kanade.tachiyomi.data.backup

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TranslationSettingsRestoreFenceTest {
    @Test
    fun `nested leases reject idle access until their idempotent closes finish`() {
        val fence = TranslationSettingsRestoreFence()
        var accesses = 0
        assertEquals(1, fence.withIdleAccess { ++accesses })
        val first = fence.beginRestore()
        val second = fence.beginRestore()
        try {
            assertEquals(TranslationSettingsRestoreFence.State(2, 2), fence.state.value)
            assertNull(fence.withIdleAccess { ++accesses })
            first.close()
            assertEquals(TranslationSettingsRestoreFence.State(1, 3), fence.state.value)
            first.close()
            assertEquals(TranslationSettingsRestoreFence.State(1, 3), fence.state.value)
            assertNull(fence.withIdleAccess { ++accesses })
            assertEquals(1, accesses)
            second.close()
            assertEquals(TranslationSettingsRestoreFence.State(0, 4), fence.state.value)
            assertEquals(2, fence.withIdleAccess { ++accesses })
        } finally {
            first.close()
            second.close()
        }
        assertEquals(TranslationSettingsRestoreFence.State(0, 4), fence.state.value)
    }

    @Test
    fun `an idle access failure preserves its exception and unlocks another thread`() {
        val fence = TranslationSettingsRestoreFence()
        val expected = IllegalStateException("fixture idle access failure")
        val actual = assertThrows<IllegalStateException> {
            fence.withIdleAccess<Unit> { throw expected }
        }
        assertSame(expected, actual)
        val executor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "restore-fence-after-failure").apply { isDaemon = true }
        }
        try {
            val acquired = executor.submit<Boolean> {
                fence.beginRestore().use {
                    assertEquals(1, fence.state.value.activeRestores)
                    true
                }
            }.get(5, TimeUnit.SECONDS)
            assertTrue(acquired)
            assertEquals(0, fence.state.value.activeRestores)
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "Fixture worker must terminate")
        }
    }
}
