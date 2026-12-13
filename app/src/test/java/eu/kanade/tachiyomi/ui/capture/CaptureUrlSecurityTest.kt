package eu.kanade.tachiyomi.ui.capture

import android.net.Uri
import com.hippo.unifile.UniFile
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

class CaptureUrlSecurityTest {

    @Test
    fun `sanitizeCaptureWebUrl allows only clean http and https URLs with hosts`() {
        sanitizeCaptureWebUrl("https://example.test/manga/1?p=2#top") shouldBe
            "https://example.test/manga/1?p=2#top"
        sanitizeCaptureWebUrl("  http://example.test:8080/ch1  ") shouldBe
            "http://example.test:8080/ch1"
        sanitizeCaptureWebUrl("HTTPS://Example.TEST/read") shouldBe
            "HTTPS://Example.TEST/read"

        val rejected = listOf(
            null,
            "",
            "   ",
            "about:blank",
            "javascript:alert(1)",
            "JAVASCRIPT:alert(document.cookie)",
            "file:///etc/hosts",
            "FILE:///data/data/app.yomitori.yakuyomi/files/secret",
            "content://app.yomitori.yakuyomi.provider/int_files/diagnostics/report.json",
            "data:text/html,<script>alert(1)</script>",
            "intent://scan/#Intent;scheme=zxing;end",
            "INTENT://evil/#Intent;end",
            "httpfoo://example.test/page",
            "https://",
            "https://example.test/path\nX-Injected: 1",
            "https://example.test/path\r\n",
            "https://example.test/path\u0000",
            "https://example.test/path\u007F",
            "https://example.test/\tbad",
        )
        for (raw in rejected) {
            sanitizeCaptureWebUrl(raw).shouldBeNull()
        }
    }

    @Test
    fun `normalizeCaptureAddressInput prepends https only for bare hosts and blocks non-http schemes`() {
        normalizeCaptureAddressInput("example.test") shouldBe "https://example.test"
        normalizeCaptureAddressInput("example.test/chapter/1") shouldBe "https://example.test/chapter/1"
        normalizeCaptureAddressInput("example.test:8080/ch1") shouldBe "https://example.test:8080/ch1"
        normalizeCaptureAddressInput("localhost:8080/manga") shouldBe "https://localhost:8080/manga"
        normalizeCaptureAddressInput("http://example.test/ch1") shouldBe "http://example.test/ch1"
        normalizeCaptureAddressInput("https://example.test/ch1") shouldBe "https://example.test/ch1"

        val rejected = listOf(
            null,
            "",
            "   ",
            "about:blank",
            "javascript:alert(1)",
            "javascript:1234",
            "data:text/html,<h1>x</h1>",
            "file:///etc/passwd",
            "content://app.yomitori.yakuyomi.provider/int_files/a",
            "intent://foo/#Intent;end",
            "INTENT://foo/#Intent;end",
            "httpfoo://example.test/x",
            "example.test\njavascript:alert(1)",
        )
        for (input in rejected) {
            normalizeCaptureAddressInput(input).shouldBeNull()
        }
    }

    @Test
    fun `decideCaptureWebViewNavigation blocks unsafe schemes everywhere and isolates subframes and POST`() {
        val unsafeUrls = listOf(
            null,
            "javascript:alert(1)",
            "file:///etc/hosts",
            "content://app.yomitori.yakuyomi.provider/int_files/a",
            "data:text/html,<svg/onload=alert(1)>",
            "intent://foo",
            "INTENT://foo",
            "httpfoo://example.test",
            "about:blank",
        )
        for (url in unsafeUrls) {
            decideCaptureWebViewNavigation(url, isForMainFrame = true) shouldBe CaptureWebNavigationDecision.BLOCK
            decideCaptureWebViewNavigation(url, isForMainFrame = false) shouldBe CaptureWebNavigationDecision.BLOCK
        }

        // Safe HTTP(S) subframes must load normally without hijacking the main frame.
        decideCaptureWebViewNavigation(
            url = "https://cdn.example.test/embed.html",
            isForMainFrame = false,
            method = "GET",
            currentMainUrl = "https://example.test/chapter/1",
        ) shouldBe CaptureWebNavigationDecision.ALLOW_DEFAULT

        // Main-frame POST must not be converted into a GET loadUrl call.
        decideCaptureWebViewNavigation(
            url = "https://example.test/login",
            isForMainFrame = true,
            method = "POST",
            currentMainUrl = "https://example.test/login-form",
        ) shouldBe CaptureWebNavigationDecision.ALLOW_DEFAULT

        // Main-frame GET to a new safe HTTP(S) URL uses custom main-frame load.
        decideCaptureWebViewNavigation(
            url = "https://example.test/chapter/2",
            isForMainFrame = true,
            method = "GET",
            currentMainUrl = "https://example.test/chapter/1",
        ) shouldBe CaptureWebNavigationDecision.LOAD_MAIN_FRAME

        // Reloading the identical main-frame URL lets WebView handle it directly.
        decideCaptureWebViewNavigation(
            url = "https://example.test/chapter/1",
            isForMainFrame = true,
            method = "GET",
            currentMainUrl = "https://example.test/chapter/1",
        ) shouldBe CaptureWebNavigationDecision.ALLOW_DEFAULT
    }

    @Test
    fun `readMeta and readMangaMeta drop non-http stored URLs while preserving valid https URLs`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val mangaDir = File(root, "Book").apply { mkdirs() }
        val chapterDir = File(mangaDir, "Chapter 1").apply { mkdirs() }

        File(mangaDir, MANGA_META_FILE).writeText("""{"url":"javascript:alert(1)"}""")
        File(chapterDir, CAPTURE_META_FILE).writeText(
            """{"pages":{""" +
                """"001":{"url":"https://example.test/p1"},""" +
                """"002":{"url":"file:///etc/hosts"},""" +
                """"003":{"url":"content://app.yomitori.yakuyomi.provider/int_files/a"},""" +
                """"004":{"url":"javascript:alert(2)"},""" +
                """"005":{"url":"http://example.test/p5"}""" +
                """}}""",
        )

        val mangaUni = fileUniFile(mangaDir)
        val chapterUni = fileUniFile(chapterDir, parent = mangaUni)

        readMangaMeta(mangaUni).shouldBeNull()
        readMeta(chapterUni) shouldBe mapOf(
            "001" to "https://example.test/p1",
            "005" to "http://example.test/p5",
        )

        // Valid manga meta is still returned.
        File(mangaDir, MANGA_META_FILE).writeText("""{"url":"https://example.test/book"}""")
        readMangaMeta(mangaUni) shouldBe "https://example.test/book"
    }

    @Test
    fun `readCaptureSidecarUrl enforces scheme allowlist, 64 KiB cap, and raw symlink containment`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val outside = File(root, "outside").apply { mkdirs() }
        val outsideUrl = File(outside, "secret.url").apply { writeText("https://outside.invalid/secret") }
        val chapterDir = File(root, "Chapter 1").apply { mkdirs() }

        val validSidecar = File(chapterDir, "001.url").apply { writeText("https://example.test/p1\n") }
        val unsafeSidecar = File(chapterDir, "002.url").apply { writeText("javascript:alert(1)\n") }
        val oversizedSidecar = File(chapterDir, "003.url").apply {
            writeBytes(ByteArray(MAX_CAPTURE_SIDECAR_BYTES + 1) { 'a'.code.toByte() })
        }
        val symlinkSidecar = File(chapterDir, "004.url")
        Files.createSymbolicLink(symlinkSidecar.toPath(), outsideUrl.toPath())

        val chapterUni = fileUniFile(chapterDir)
        readCaptureSidecarUrl(chapterUni, fileUniFile(validSidecar, chapterUni), "001.url") shouldBe
            "https://example.test/p1"
        readCaptureSidecarUrl(chapterUni, fileUniFile(unsafeSidecar, chapterUni), "002.url").shouldBeNull()
        shouldThrow<IOException> {
            readCaptureSidecarUrl(chapterUni, fileUniFile(oversizedSidecar, chapterUni), "003.url")
        }
        shouldThrow<IOException> {
            readCaptureSidecarUrl(chapterUni, fileUniFile(symlinkSidecar, chapterUni), "004.url")
        }

        // Unknown-size SAF stream exceeding 64 KiB stops right past the cap.
        var streamed = 0L
        val safDir = safUniFile("Chapter 1", "primary:Yomitori/local/Book/Chapter 1", isDir = true)
        val safSidecar = safUniFile(
            fileName = "005.url",
            docId = "primary:Yomitori/local/Book/Chapter 1/005.url",
            isDir = false,
            declaredLength = 0L,
            streamProvider = {
                object : InputStream() {
                    private var remaining = MAX_CAPTURE_SIDECAR_BYTES + 4096
                    override fun read(): Int {
                        if (remaining <= 0) return -1
                        remaining--
                        streamed++
                        return 'x'.code
                    }
                }
            },
        )
        shouldThrow<IOException> { readCaptureSidecarUrl(safDir, safSidecar, "005.url") }
        (streamed <= MAX_CAPTURE_SIDECAR_BYTES + 1L) shouldBe true
    }

    @Test
    fun `readBoundedCaptureCoverBytes rejects symlinks and streams exceeding 32 MiB`(@TempDir tempDir: Path) {
        val root = tempDir.toFile()
        val outside = File(root, "outside").apply { mkdirs() }
        val secret = File(outside, "secret.jpg").apply { writeBytes("secret".toByteArray()) }
        val mangaDir = File(root, "Book").apply { mkdirs() }
        val linkedCover = File(mangaDir, "cover.jpg")
        Files.createSymbolicLink(linkedCover.toPath(), secret.toPath())

        val mangaUni = fileUniFile(mangaDir)
        shouldThrow<IOException> {
            readBoundedCaptureCoverBytes(mangaUni, fileUniFile(linkedCover, mangaUni))
        }

        val safDir = safUniFile("Book", "primary:Yomitori/local/Book", isDir = true)
        val safOversizedCover = safUniFile(
            fileName = "cover.jpg",
            docId = "primary:Yomitori/local/Book/cover.jpg",
            isDir = false,
            declaredLength = MAX_CAPTURE_COVER_BYTES.toLong() + 1L,
            streamProvider = { ByteArrayInputStream(byteArrayOf(1, 2, 3)) },
        )
        shouldThrow<IOException> {
            readBoundedCaptureCoverBytes(safDir, safOversizedCover)
        }
    }

    @Test
    fun `toCaptureFailure propagates CancellationException and Error while mapping Exception`() {
        shouldThrow<CancellationException> { CancellationException("cancelled").toCaptureFailure() }
        shouldThrow<OutOfMemoryError> { OutOfMemoryError("oom").toCaptureFailure() }
        shouldThrow<AssertionError> { AssertionError("assert").toCaptureFailure() }

        val mapped = IOException("disk full").toCaptureFailure()
        mapped.reason shouldBe CaptureSaveError.WRITE
        mapped.message shouldBe "disk full"
    }

    private fun fileUniFile(file: File, parent: UniFile? = null): UniFile {
        val fakeUri = mockk<Uri>(relaxed = true) {
            every { scheme } returns "file"
            every { path } returns file.path
            every { authority } returns ""
            every { this@mockk.toString() } returns file.toURI().toString()
        }
        return mockk(relaxed = true) {
            every { name } returns file.name
            every { filePath } returns file.path
            every { uri } returns fakeUri
            every { parentFile } returns parent
            every { exists() } answers { file.exists() }
            every { isDirectory } answers { file.isDirectory }
            every { isFile } answers { file.isFile }
            every { length() } answers { file.length() }
            every { openInputStream() } answers { file.inputStream() }
            every { listFiles() } answers {
                file.listFiles()?.map { child -> fileUniFile(child, this@mockk) }?.toTypedArray()
            }
            every { findFile(any()) } answers {
                val child = File(file, firstArg<String>())
                val p = child.toPath()
                if (Files.exists(p, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(p)) {
                    fileUniFile(child, this@mockk)
                } else {
                    null
                }
            }
        }
    }

    private fun safUniFile(
        fileName: String,
        docId: String,
        isDir: Boolean,
        declaredLength: Long = 0L,
        authorityName: String = "com.example.saf.documents",
        streamProvider: (() -> InputStream)? = null,
    ): UniFile {
        val fakeUri = mockk<Uri>(relaxed = true) {
            every { scheme } returns "content"
            every { authority } returns authorityName
            every { path } returns "/tree/primary%3AYomitori/document/$docId"
            every { this@mockk.toString() } returns "content://$authorityName/tree/primary%3AYomitori/document/$docId"
        }
        return mockk(relaxed = true) {
            every { name } returns fileName
            every { filePath } returns null
            every { uri } returns fakeUri
            every { exists() } returns true
            every { isDirectory } returns isDir
            every { isFile } returns !isDir
            every { length() } returns declaredLength
            if (streamProvider != null) {
                every { openInputStream() } answers { streamProvider() }
            }
        }
    }
}
