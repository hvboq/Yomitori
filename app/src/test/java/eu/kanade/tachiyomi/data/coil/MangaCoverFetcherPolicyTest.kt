package eu.kanade.tachiyomi.data.coil

import coil3.Extras
import coil3.ImageLoader
import coil3.fetch.SourceFetchResult
import coil3.request.CachePolicy
import coil3.request.Options
import eu.kanade.tachiyomi.source.online.HttpSource
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

class MangaCoverFetcherPolicyTest {

    @Test
    fun `resolveHttpCoverHeaders attaches source headers only for exact same-origin URLs`() {
        val headers = Headers.Builder()
            .add("Authorization", "Bearer secret-token")
            .add("Cookie", "session=secret")
            .add("Referer", "https://source.example/")
            .build()

        assertEquals(
            headers,
            MangaCoverFetcher.resolveHttpCoverHeaders(
                coverUrl = "https://SOURCE.EXAMPLE:443/covers/1.jpg",
                sourceBaseUrl = "https://source.example",
                sourceHeaders = headers,
            ),
        )
        assertNull(
            MangaCoverFetcher.resolveHttpCoverHeaders(
                coverUrl = "https://atn.gold-usergeneratedcontent.net/avifbigtn/0/05/000050.avif",
                sourceBaseUrl = "https://hitomi.la",
                sourceHeaders = headers,
            ),
        )
        assertNull(
            MangaCoverFetcher.resolveHttpCoverHeaders(
                coverUrl = "https://cdn.source.example/covers/1.jpg",
                sourceBaseUrl = "https://source.example",
                sourceHeaders = headers,
            ),
        )
        assertNull(
            MangaCoverFetcher.resolveHttpCoverHeaders(
                coverUrl = "http://source.example/covers/1.jpg",
                sourceBaseUrl = "https://source.example",
                sourceHeaders = headers,
            ),
        )
        assertNull(
            MangaCoverFetcher.resolveHttpCoverHeaders(
                coverUrl = "https://source.example:8443/covers/1.jpg",
                sourceBaseUrl = "https://source.example",
                sourceHeaders = headers,
            ),
        )
        assertNull(
            MangaCoverFetcher.resolveHttpCoverHeaders(
                coverUrl = "https://source.example@evil.example/covers/1.jpg",
                sourceBaseUrl = "https://source.example",
                sourceHeaders = headers,
            ),
        )
        assertNull(
            MangaCoverFetcher.resolveHttpCoverHeaders(
                coverUrl = "https://source.example./covers/1.jpg",
                sourceBaseUrl = "https://source.example",
                sourceHeaders = headers,
            ),
        )
    }

    @Test
    fun `non-local source rejects local path, file URI, and content URI covers`() {
        val tempDir = Files.createTempDirectory("cover-policy-").toFile()
        try {
            val localFile = File(tempDir, "secret.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val forbiddenUrls = listOf(
                localFile.absolutePath,
                "file://${localFile.absolutePath}",
                "FILE://${localFile.absolutePath}",
                "content://com.android.externalstorage.documents/document/primary%3Asecret.jpg",
                "CONTENT://com.android.externalstorage.documents/document/primary%3Asecret.jpg",
            )
            for (forbidden in forbiddenUrls) {
                val fetcher = createFetcher(
                    url = forbidden,
                    isLocalSource = false,
                    source = null,
                    customCoverFile = File(tempDir, "nonexistent-custom"),
                )
                assertThrows(IllegalArgumentException::class.java) {
                    runBlocking { fetcher.fetch() }
                }
            }

            // LocalSource still opens local path covers
            val localFetcher = createFetcher(
                url = localFile.absolutePath,
                isLocalSource = true,
                source = null,
                customCoverFile = File(tempDir, "nonexistent-custom"),
            )
            val result = runBlocking { localFetcher.fetch() }
            assertTrue(result is SourceFetchResult)
            (result as SourceFetchResult).source.close()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `httpLoader uses source client with headers on same origin and empty headers on cross origin`() {
        val tempDir = Files.createTempDirectory("cover-http-").toFile()
        val observedRequests = mutableListOf<Request>()
        val sourceClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                observedRequests += req
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("img".toResponseBody())
                    .build()
            }
            .build()
        val source = object : HttpSource() {
            override val name: String = "Synthetic"
            override val lang: String = "en"
            override val baseUrl: String = "https://source.example"
            override val supportsLatest: Boolean = false
            override val client: OkHttpClient = sourceClient

            override fun headersBuilder(): Headers.Builder = Headers.Builder()
                .add("Authorization", "Bearer secret-source-token")
                .add("X-Custom-Auth", "custom-secret")
        }
        try {
            val sameOriginFetcher = createFetcher(
                url = "https://source.example/covers/1.jpg",
                isLocalSource = false,
                source = source,
                customCoverFile = File(tempDir, "nonexistent-custom"),
            )
            val sameResult = runBlocking { sameOriginFetcher.fetch() } as SourceFetchResult
            sameResult.source.close()

            val crossOriginFetcher = createFetcher(
                url = "https://cdn.other.example/covers/1.jpg",
                isLocalSource = false,
                source = source,
                customCoverFile = File(tempDir, "nonexistent-custom"),
            )
            val crossResult = runBlocking { crossOriginFetcher.fetch() } as SourceFetchResult
            crossResult.source.close()

            assertEquals(2, observedRequests.size)
            assertEquals("Bearer secret-source-token", observedRequests[0].header("Authorization"))
            assertEquals("custom-secret", observedRequests[0].header("X-Custom-Auth"))

            assertNull(observedRequests[1].header("Authorization"))
            assertNull(observedRequests[1].header("X-Custom-Auth"))
        } finally {
            sourceClient.dispatcher.executorService.shutdown()
            sourceClient.connectionPool.evictAll()
            tempDir.deleteRecursively()
        }
    }

    private fun createFetcher(
        url: String,
        isLocalSource: Boolean,
        source: HttpSource?,
        customCoverFile: File,
    ): MangaCoverFetcher {
        val options = Options(
            context = mockk(relaxed = true),
            diskCachePolicy = CachePolicy.DISABLED,
            networkCachePolicy = CachePolicy.ENABLED,
            extras = Extras.EMPTY,
        )
        val imageLoader = mockk<ImageLoader>(relaxed = true) {
            every { diskCache } returns null
        }
        return MangaCoverFetcher(
            url = url,
            isLibraryManga = false,
            options = options,
            coverFileLazy = lazy { null },
            customCoverFileLazy = lazy { customCoverFile },
            diskCacheKeyLazy = lazy { url },
            sourceLazy = lazy { source },
            callFactoryLazy = lazy { error("Should use source.client") },
            imageLoader = imageLoader,
            isLocalSource = isLocalSource,
        )
    }
}
