package mihon.translation

import android.content.ContextWrapper
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.cache.CoverCache
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import tachiyomi.domain.manga.model.Manga
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

@RunWith(AndroidJUnit4::class)
class CustomCoverCacheTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @get:Rule val folder = TemporaryFolder(context.cacheDir)

    private val cache by lazy {
        CoverCache(object : ContextWrapper(context) {
            override fun getExternalFilesDir(type: String?): File =
                File(folder.root, requireNotNull(type)).apply { check(isDirectory || mkdirs()) }
        })
    }
    private val manga = Manga.create().copy(id = 1, favorite = true)
    private val file get() = cache.getCustomCoverFile(manga.id)
    private val original = failureEncoded(Color.BLUE)

    @Test
    fun selectingTheExistingCustomCoverPreservesBytesAndClosesInput() {
        file.writeBytes(original)
        val input = CoverInput(file.inputStream())
        try {
            cache.setCustomCoverToCache(manga, input)
            assertArrayEquals(original, file.readBytes())
            assertEquals(1, input.closes)
        } finally {
            if (input.closes == 0) input.close()
        }
    }

    @Test
    fun interruptedReadKeepsPreviousCoverAndDoesNotLeaveTemporaryFiles() {
        file.writeBytes(original)
        val input = object : CoverInput(original.copyOf(13).inputStream()) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                super.read(buffer, offset, length).also { if (it < 0) throw IOException("Interrupted read") }
        }
        assertThrows(IOException::class.java) { cache.setCustomCoverToCache(manga, input) }
        assertArrayEquals(original, file.readBytes())
        assertEquals(1, input.closes)
        assertEquals(listOf(file.name), file.parentFile!!.list()!!.toList())
    }

    @Test
    fun emptyOrFailedCloseLeavesNoFirstCoverAndAllowsRetry() {
        for (input in listOf(
            CoverInput(byteArrayOf().inputStream()),
            object : CoverInput(original.inputStream()) {
                override fun close() {
                    super.close()
                    throw IOException("Failed close")
                }
            },
        )) {
            assertThrows(IOException::class.java) { cache.setCustomCoverToCache(manga, input) }
            assertFalse(file.exists())
            assertEquals(1, input.closes)
            assertEquals(emptyList<String>(), file.parentFile!!.list()!!.toList())
        }
        cache.setCustomCoverToCache(manga, original.inputStream())
        assertArrayEquals(original, file.readBytes())
    }

    private open class CoverInput(input: InputStream) : FilterInputStream(input) {
        var closes = 0
        override fun close() {
            closes++
            super.close()
        }
    }
}
