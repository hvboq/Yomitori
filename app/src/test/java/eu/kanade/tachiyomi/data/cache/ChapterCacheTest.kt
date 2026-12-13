package eu.kanade.tachiyomi.data.cache

import android.content.Context
import com.jakewharton.disklrucache.DiskLruCache
import eu.kanade.tachiyomi.util.storage.DiskUtil
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import okhttp3.MediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

class ChapterCacheTest {

    private class SpyResponseBody(private val payload: ByteArray) : ResponseBody() {
        val closeCount = AtomicInteger(0)
        private val bufferedSource = object : Source {
            private var offset = 0

            override fun read(sink: Buffer, byteCount: Long): Long {
                if (offset >= payload.size) return -1L
                val count = minOf(byteCount, (payload.size - offset).toLong()).toInt()
                sink.write(payload, offset, count)
                offset += count
                return count.toLong()
            }

            override fun timeout(): Timeout = Timeout.NONE

            override fun close() {
                closeCount.incrementAndGet()
            }
        }.buffer()

        override fun contentType(): MediaType? = null
        override fun contentLength(): Long = payload.size.toLong()
        override fun source(): BufferedSource = bufferedSource
    }

    @Test
    fun `putImageToCache throws IOException and closes response body when key is already being edited`(
        @TempDir tempDir: Path,
    ) {
        val context = mockk<Context>(relaxed = true) {
            every { cacheDir } returns tempDir.toFile()
        }
        val cache = ChapterCache(context, Json)
        val diskCacheField = ChapterCache::class.java.getDeclaredField("diskCache").apply {
            isAccessible = true
        }
        val diskCache = diskCacheField.get(cache) as DiskLruCache
        val url = "https://example.invalid/page-001.jpg"
        val key = DiskUtil.hashKeyForDisk(url)
        val existingEditor = diskCache.edit(key)
        checkNotNull(existingEditor)

        val body = SpyResponseBody("image-bytes".toByteArray())
        val response = Response.Builder()
            .request(Request.Builder().url(url).build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body)
            .build()

        try {
            assertThrows(IOException::class.java) {
                cache.putImageToCache(url, response)
            }
            body.closeCount.get() shouldBe 1
            cache.isImageInCache(url) shouldBe false
        } finally {
            existingEditor.abortUnlessCommitted()
            diskCache.close()
        }
    }

    @Test
    fun `putImageToCache commits and persists image bytes`(@TempDir tempDir: Path) {
        val context = mockk<Context>(relaxed = true) {
            every { cacheDir } returns tempDir.toFile()
        }
        val cache = ChapterCache(context, Json)
        val diskCacheField = ChapterCache::class.java.getDeclaredField("diskCache").apply {
            isAccessible = true
        }
        val diskCache = diskCacheField.get(cache) as DiskLruCache
        val url = "https://example.invalid/page-002.jpg"
        val payload = "persisted-image-payload".toByteArray()
        val body = SpyResponseBody(payload)
        val response = Response.Builder()
            .request(Request.Builder().url(url).build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body)
            .build()

        try {
            cache.putImageToCache(url, response)
            body.closeCount.get() shouldBe 1
            cache.isImageInCache(url) shouldBe true
            cache.getImageFile(url).readBytes() shouldBe payload
        } finally {
            diskCache.close()
        }
    }
}
