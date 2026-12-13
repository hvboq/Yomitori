package eu.kanade.tachiyomi.data.download.model

import eu.kanade.tachiyomi.data.download.InvalidDownloadResponse
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.online.HttpSource
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.mockk
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

class DownloadFailureTest {

    @Test
    fun `fromThrowable classifies HTTP status bands and unwraps nested cause`() {
        DownloadFailure.fromThrowable(HttpException(401)) shouldBe
            DownloadFailure(DownloadFailureCode.HTTP_AUTH, httpStatus = 401)
        DownloadFailure.fromThrowable(HttpException(403)) shouldBe
            DownloadFailure(DownloadFailureCode.HTTP_AUTH, httpStatus = 403)
        DownloadFailure.fromThrowable(HttpException(404)) shouldBe
            DownloadFailure(DownloadFailureCode.HTTP_NOT_FOUND, httpStatus = 404)
        DownloadFailure.fromThrowable(HttpException(429)) shouldBe
            DownloadFailure(DownloadFailureCode.HTTP_RATE_LIMIT, httpStatus = 429)
        DownloadFailure.fromThrowable(HttpException(503)) shouldBe
            DownloadFailure(DownloadFailureCode.HTTP_SERVER, httpStatus = 503)
        DownloadFailure.fromThrowable(IOException("wrapper", HttpException(400))) shouldBe
            DownloadFailure(DownloadFailureCode.HTTP_CLIENT, httpStatus = 400)
    }

    @Test
    fun `fromThrowable classifies non-HTTP download failures and guards raw messages`() {
        val secretUrl = "https://secret.example/token=abc123"
        val failures = listOf(
            DownloadFailure.fromThrowable(InvalidDownloadResponse(secretUrl)) to DownloadFailureCode.INVALID_IMAGE,
            DownloadFailure.fromThrowable(EmptyDownloadPagesException(secretUrl)) to DownloadFailureCode.NO_PAGES,
            DownloadFailure.fromThrowable(DownloadStorageException(secretUrl)) to DownloadFailureCode.STORAGE,
            DownloadFailure.fromThrowable(UnknownHostException(secretUrl)) to DownloadFailureCode.DNS,
            DownloadFailure.fromThrowable(SSLException(secretUrl)) to DownloadFailureCode.TLS,
            DownloadFailure.fromThrowable(InterruptedIOException(secretUrl)) to DownloadFailureCode.TIMEOUT,
            DownloadFailure.fromThrowable(SocketException(secretUrl)) to DownloadFailureCode.NETWORK,
            DownloadFailure.fromThrowable(IOException(secretUrl), defaultIoIsStorage = true) to
                DownloadFailureCode.STORAGE,
            DownloadFailure.fromThrowable(RuntimeException(secretUrl)) to DownloadFailureCode.UNKNOWN,
        )

        failures.forEach { (failure, expectedCode) ->
            failure.code shouldBe expectedCode
            failure.httpStatus shouldBe null
            failure.badgeText() shouldNotContain "secret.example"
            failure.badgeText() shouldNotContain "abc123"
        }
    }

    @Test
    fun `badgeText validates httpStatus bounds and appends multi-page ratio only when meaningful`() {
        DownloadFailure(DownloadFailureCode.HTTP_AUTH, httpStatus = 403).badgeText() shouldBe
            "[DL_HTTP_AUTH · HTTP 403]"
        DownloadFailure(
            DownloadFailureCode.HTTP_SERVER,
            httpStatus = 502,
            failedPages = 3,
            totalPages = 10,
        ).badgeText() shouldBe
            "[DL_HTTP_SERVER · HTTP 502] (3/10)"
        DownloadFailure(DownloadFailureCode.UNKNOWN, httpStatus = 999).badgeText() shouldBe
            "[DL_UNKNOWN]"
        DownloadFailure(DownloadFailureCode.NO_PAGES, failedPages = 1, totalPages = 1).badgeText() shouldBe
            "[DL_NO_PAGES]"
    }

    @Test
    fun `mergePageFailures preserves single HTTP code or collapses mixed codes to MULTIPLE`() {
        DownloadFailure.mergePageFailures(
            errors = listOf(HttpException(429), HttpException(429)),
            totalPages = 12,
        ) shouldBe DownloadFailure(
            code = DownloadFailureCode.HTTP_RATE_LIMIT,
            httpStatus = 429,
            failedPages = 2,
            totalPages = 12,
        )

        DownloadFailure.mergePageFailures(
            errors = listOf(HttpException(404), SocketException("reset")),
            totalPages = 8,
        ) shouldBe DownloadFailure(
            code = DownloadFailureCode.MULTIPLE,
            httpStatus = null,
            failedPages = 2,
            totalPages = 8,
        )
    }

    @Test
    fun `Download failWith attaches failure and transitioning away from ERROR clears it`() {
        val download = Download(
            source = mockk<HttpSource>(relaxed = true),
            manga = Manga.create().copy(id = 10L),
            chapter = Chapter.create().copy(id = 20L, mangaId = 10L),
        )
        val expected = DownloadFailure(DownloadFailureCode.HTTP_SERVER, httpStatus = 502)

        download.failWith(expected)
        download.status shouldBe Download.State.ERROR
        download.failure shouldBe expected

        download.status = Download.State.QUEUE
        download.status shouldBe Download.State.QUEUE
        download.failure shouldBe null
    }
}
