package eu.kanade.tachiyomi.data.translation

import kotlinx.coroutines.CancellationException
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream

class DiagnosticExportSessionTest {
    @Test
    fun `picker receives frozen original bytes even if the caller changes its page data`() {
        val session = DiagnosticExportSession()
        val input = byteArrayOf(1, 2, 3)
        val prepared = checkNotNull(session.prepare(input))
        input.fill(9)
        assertTrue(session.markLaunched(prepared.token))
        assertArrayEquals(byteArrayOf(1, 2, 3), session.takeForWrite(prepared.token))
        assertNull(session.takeForWrite(prepared.token))
    }

    @Test
    fun `stale results and a new request cannot replace an outstanding picker document`() {
        val session = DiagnosticExportSession()
        val prepared = checkNotNull(session.prepare(byteArrayOf(1)))
        assertFalse(session.markLaunched("stale"))
        assertNull(session.takeForWrite(prepared.token))
        assertTrue(session.markLaunched(prepared.token))
        assertNull(session.prepare(byteArrayOf(2)))
        assertFalse(session.cancel("stale"))
        assertNull(session.takeForWrite("stale"))
        assertFalse(session.markLaunched(prepared.token))
        assertArrayEquals(byteArrayOf(1), session.takeForWrite(prepared.token))
    }

    @Test
    fun `dialog dismissal cancels preparation but keeps a launched picker until its own result`() {
        val session = DiagnosticExportSession()
        val first = checkNotNull(session.prepare(byteArrayOf(1)))
        session.cancelPrepared()
        assertFalse(session.markLaunched(first.token))
        val second = checkNotNull(session.prepare(byteArrayOf(2)))
        assertTrue(session.markLaunched(second.token))
        session.cancelPrepared()
        assertArrayEquals(byteArrayOf(2), session.takeForWrite(second.token))
    }

    @Test
    fun `cancel and process state loss never regenerate or write a report`() {
        val session = DiagnosticExportSession()
        val prepared = checkNotNull(session.prepare(byteArrayOf(1)))
        assertTrue(session.markLaunched(prepared.token))
        assertTrue(session.cancel(prepared.token))
        assertNull(session.takeForWrite(prepared.token))
        val next = checkNotNull(session.prepare(byteArrayOf(2)))
        session.markLaunched(next.token)
        session.clear()
        assertNull(session.takeForWrite(next.token))
        assertNull(DiagnosticExportSession().takeForWrite(next.token))
    }

    @Test
    fun `oversized pending documents are rejected before a picker can launch`() {
        assertThrows<IllegalArgumentException> {
            DiagnosticExportSession(maximumBytes = 2).prepare(byteArrayOf(1, 2, 3))
        }
    }

    @Test
    fun `success closes output before returning and clears its owned memory`() {
        var closed = false
        val output = object : ByteArrayOutputStream() {
            override fun close() {
                closed = true
                super.close()
            }
        }
        val bytes = byteArrayOf(1, 2, 3)
        writeDiagnosticDocument(bytes) { output }
        assertTrue(closed)
        assertArrayEquals(byteArrayOf(1, 2, 3), output.toByteArray())
        assertArrayEquals(ByteArray(3), bytes)
    }

    @Test
    fun `a null output is failure and does not keep its document bytes`() {
        val bytes = byteArrayOf(1)
        try {
            writeDiagnosticDocument(bytes) { null }
            error("Expected IOException")
        } catch (_: IOException) {
            assertArrayEquals(ByteArray(1), bytes)
        }
    }

    @Test
    fun `a close failure cannot be announced as success`() {
        val failure = IOException("close fixture")
        val bytes = byteArrayOf(1)
        val output = object : ByteArrayOutputStream() {
            override fun close() = throw failure
        }
        try {
            writeDiagnosticDocument(bytes) { output }
            error("Expected close failure")
        } catch (actual: IOException) {
            assertSame(failure, actual)
            assertArrayEquals(ByteArray(1), bytes)
        }
    }

    @Test
    fun `write failure keeps close failure suppressed and cancellation and fatal identity survive`() {
        for (failure in listOf(
            IOException("write fixture"),
            CancellationException("cancel fixture"),
            AssertionError("fatal fixture"),
        )) {
            val closeFailure = IOException("close fixture")
            var closes = 0
            val output = object : OutputStream() {
                override fun write(value: Int) = throw failure
                override fun close() {
                    closes++
                    throw closeFailure
                }
            }
            val bytes = byteArrayOf(1)
            try {
                writeDiagnosticDocument(bytes) { output }
                error("Expected write failure")
            } catch (actual: Throwable) {
                assertSame(failure, actual)
                assertTrue(closes == 1)
                assertArrayEquals(arrayOf(closeFailure), actual.suppressed)
                assertArrayEquals(ByteArray(1), bytes)
            }
        }
    }
}
