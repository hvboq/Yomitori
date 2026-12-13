package eu.kanade.tachiyomi.data.coil

import coil3.util.Logger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

class SafeCoilLoggerTest {

    private data class RecordedLog(
        val tag: String,
        val level: Logger.Level,
        val message: String?,
        val throwable: Throwable?,
    )

    @Test
    fun `respects dynamic toggle and redacts URLs and raw throwable messages`() {
        val enabled = AtomicBoolean(false)
        val recorded = mutableListOf<RecordedLog>()
        val delegate = object : Logger {
            override var minLevel: Logger.Level = Logger.Level.Debug
            override fun log(tag: String, level: Logger.Level, message: String?, throwable: Throwable?) {
                recorded += RecordedLog(tag, level, message, throwable)
            }
        }
        val logger = SafeCoilLogger(isEnabled = enabled::get, delegate = delegate)

        logger.log(
            tag = "RealImageLoader",
            level = Logger.Level.Info,
            message = "NETWORK - https://kavita.example/api/image?apiKey=SECRET_KEY",
            throwable = null,
        )
        assertTrue(recorded.isEmpty())

        enabled.set(true)
        logger.log(
            tag = "RealImageLoader",
            level = Logger.Level.Error,
            message = "Failed - Manga(thumbnailUrl=https://u:p@host:8443/thumb.jpg?token=SECRET_TOKEN#frag)",
            throwable = IOException("HTTP 401 https://host/thumb.jpg?apiKey=SECRET_EX_KEY"),
        )
        assertEquals(1, recorded.size)
        val entry = recorded.single()
        assertNull(entry.throwable)
        val msg = entry.message.orEmpty()
        assertTrue("https://host:8443" in msg)
        assertFalse("thumb.jpg" in msg)
        assertTrue("(IOException)" in msg)
        assertFalse("SECRET_TOKEN" in msg)
        assertFalse("SECRET_EX_KEY" in msg)
        assertFalse("u:p@" in msg)
        assertFalse("#frag" in msg)
    }
}
