package eu.kanade.tachiyomi.data.coil

import coil3.Extras
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.disk.DiskCache
import coil3.fetch.SourceFetchResult
import coil3.request.CachePolicy
import coil3.request.Options
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class MangaCoverFetcherCloseTest {
    private class SpyResponseBody(private val payload: ByteArray) : ResponseBody() {
        val closeCount = AtomicInteger()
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

    private fun testOptions(): Options = mockk {
        every { extras } returns Extras.EMPTY
        every { diskCachePolicy } returns CachePolicy.ENABLED
        every { networkCachePolicy } returns CachePolicy.ENABLED
    }

    private fun testClient(body: ResponseBody): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body)
                .build()
        }
        .build()

    @Test
    fun `cover cache path closes response body before returning file result`() = runBlocking<Unit> {
        val tempDir = Files.createTempDirectory("manga-cover-cache").toFile()
        val payload = "cover-cache-bytes".toByteArray()
        val spyBody = SpyResponseBody(payload)
        val client = testClient(spyBody)
        try {
            val coverFile = File(tempDir, "library-cover.jpg")
            val customCoverFile = File(tempDir, "custom-cover.jpg")
            val imageLoader = mockk<ImageLoader> {
                every { diskCache } returns null
            }
            val fetcher = MangaCoverFetcher(
                url = "https://example.test/cover.jpg",
                isLibraryManga = true,
                options = testOptions(),
                coverFileLazy = lazyOf(coverFile),
                customCoverFileLazy = lazyOf(customCoverFile),
                diskCacheKeyLazy = lazyOf("cover-key"),
                sourceLazy = lazyOf(null),
                callFactoryLazy = lazyOf(client),
                imageLoader = imageLoader,
            )

            val result = fetcher.fetch() as SourceFetchResult
            result.dataSource shouldBe DataSource.DISK
            coverFile.readBytes().toList() shouldBe payload.toList()
            spyBody.closeCount.get() shouldBe 1
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `disk cache path closes response body before returning snapshot result`() = runBlocking<Unit> {
        val tempDir = Files.createTempDirectory("manga-disk-cache").toFile()
        val payload = "disk-cache-bytes".toByteArray()
        val spyBody = SpyResponseBody(payload)
        val client = testClient(spyBody)
        try {
            val cachePath = File(tempDir, "snapshot.bin").toOkioPath()
            val snapshot = mockk<DiskCache.Snapshot>(relaxed = true) {
                every { data } returns cachePath
            }
            val editor = mockk<DiskCache.Editor>(relaxed = true) {
                every { data } returns cachePath
                every { commitAndOpenSnapshot() } returns snapshot
            }
            val fakeDiskCache = mockk<DiskCache> {
                every { fileSystem } returns FileSystem.SYSTEM
                every { openSnapshot("disk-key") } returns null
                every { openEditor("disk-key") } returns editor
            }
            val imageLoader = mockk<ImageLoader> {
                every { diskCache } returns fakeDiskCache
            }
            val fetcher = MangaCoverFetcher(
                url = "https://example.test/cover.jpg",
                isLibraryManga = false,
                options = testOptions(),
                coverFileLazy = lazyOf(null),
                customCoverFileLazy = lazyOf(File(tempDir, "custom.jpg")),
                diskCacheKeyLazy = lazyOf("disk-key"),
                sourceLazy = lazyOf(null),
                callFactoryLazy = lazyOf(client),
                imageLoader = imageLoader,
            )

            val result = fetcher.fetch() as SourceFetchResult
            result.dataSource shouldBe DataSource.NETWORK
            File(tempDir, "snapshot.bin").readBytes().toList() shouldBe payload.toList()
            spyBody.closeCount.get() shouldBe 1
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `uncached stream path transfers response body ownership to returned image source`() = runBlocking<Unit> {
        val tempDir = Files.createTempDirectory("manga-uncached").toFile()
        val payload = "stream-bytes".toByteArray()
        val spyBody = SpyResponseBody(payload)
        val client = testClient(spyBody)
        try {
            val imageLoader = mockk<ImageLoader> {
                every { diskCache } returns null
            }
            val fetcher = MangaCoverFetcher(
                url = "https://example.test/cover.jpg",
                isLibraryManga = false,
                options = testOptions(),
                coverFileLazy = lazyOf(null),
                customCoverFileLazy = lazyOf(File(tempDir, "custom.jpg")),
                diskCacheKeyLazy = lazyOf("stream-key"),
                sourceLazy = lazyOf(null),
                callFactoryLazy = lazyOf(client),
                imageLoader = imageLoader,
            )

            val result = fetcher.fetch() as SourceFetchResult
            result.dataSource shouldBe DataSource.NETWORK
            spyBody.closeCount.get() shouldBe 0
            result.source.source().use { it.readByteArray() }.toList() shouldBe payload.toList()
            spyBody.closeCount.get() shouldBe 1
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `cancellation and errors during caching close response body before rethrowing`() = runBlocking<Unit> {
        for (failure in listOf<Throwable>(CancellationException("Cancelled"), AssertionError("Synthetic error"))) {
            val tempDir = Files.createTempDirectory("manga-cover-failure").toFile()
            val spyBody = SpyResponseBody("bytes".toByteArray())
            val client = testClient(spyBody)
            try {
                val cachePath = File(tempDir, "snapshot.bin").toOkioPath()
                val editor = mockk<DiskCache.Editor>(relaxed = true) {
                    every { data } returns cachePath
                    every { commitAndOpenSnapshot() } throws failure
                }
                val fakeDiskCache = mockk<DiskCache> {
                    every { fileSystem } returns FileSystem.SYSTEM
                    every { openSnapshot("fail-key") } returns null
                    every { openEditor("fail-key") } returns editor
                }
                val imageLoader = mockk<ImageLoader> {
                    every { diskCache } returns fakeDiskCache
                }
                val fetcher = MangaCoverFetcher(
                    url = "https://example.test/cover.jpg",
                    isLibraryManga = false,
                    options = testOptions(),
                    coverFileLazy = lazyOf(null),
                    customCoverFileLazy = lazyOf(File(tempDir, "custom.jpg")),
                    diskCacheKeyLazy = lazyOf("fail-key"),
                    sourceLazy = lazyOf(null),
                    callFactoryLazy = lazyOf(client),
                    imageLoader = imageLoader,
                )

                val thrown = shouldThrow<Throwable> { fetcher.fetch() }
                thrown shouldBe failure
                spyBody.closeCount.get() shouldBe 1
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
                tempDir.deleteRecursively()
            }
        }
    }
}
