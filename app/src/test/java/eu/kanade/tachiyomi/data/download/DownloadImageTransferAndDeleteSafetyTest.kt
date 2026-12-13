package eu.kanade.tachiyomi.data.download

import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.translation.TranslationManager
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

class DownloadImageTransferAndDeleteSafetyTest {

    @Test
    fun `saveDownloadImageResponse enforces max image byte cap on declared, partial, and unbounded streams`(
        @TempDir tempDir: Path,
    ) = runBlocking<Unit> {
        MAX_DOWNLOAD_IMAGE_BYTES shouldBe 192L * 1024 * 1024

        val context = mockk<Context>(relaxed = true)
        val root = tempDir.toFile()
        val cap = 64L

        // 1. Declared Content-Length > cap is rejected before writing to disk.
        val declaredFile = File(root, "declared.jpg").apply { createNewFile() }
        val declaredResponse = responseWithStream(
            code = 200,
            declaredLength = cap + 1,
            streamBytes = cap + 1,
        )
        shouldThrow<InvalidDownloadResponse> {
            saveDownloadImageResponse(context, declaredResponse, fileUniFile(declaredFile), 0L, maxImageBytes = cap)
        }
        declaredFile.length() shouldBe 0L

        // 2. Partial HTTP 206 whose Content-Range total exceeds cap is rejected before appending.
        val partialFile = File(root, "partial.jpg").apply { writeBytes(ByteArray(32) { 1 }) }
        val partialResponse = responseWithStream(
            code = 206,
            declaredLength = 40L,
            streamBytes = 40L,
            contentRange = "bytes 32-71/72",
        )
        shouldThrow<InvalidDownloadResponse> {
            saveDownloadImageResponse(context, partialResponse, fileUniFile(partialFile), 32L, maxImageBytes = cap)
        }
        partialFile.length() shouldBe 32L

        // 3. Unbounded chunked stream (contentLength = -1) aborts right after cap + 1 bytes.
        val chunkedFile = File(root, "chunked.jpg").apply { createNewFile() }
        var bytesProduced = 0L
        val chunkedResponse = responseWithStream(
            code = 200,
            declaredLength = -1L,
            streamBytes = 1024L * 1024L,
            onProduce = { bytesProduced += it },
        )
        shouldThrow<InvalidDownloadResponse> {
            saveDownloadImageResponse(context, chunkedResponse, fileUniFile(chunkedFile), 0L, maxImageBytes = cap)
        }
        (bytesProduced <= 8192L) shouldBe true
        (chunkedFile.length() <= cap) shouldBe true

        // 4. Exact cap succeeds cleanly.
        val exactFile = File(root, "exact.jpg").apply { createNewFile() }
        val exactResponse = responseWithStream(
            code = 200,
            declaredLength = -1L,
            streamBytes = cap,
        )
        val transfer = saveDownloadImageResponse(
            context,
            exactResponse,
            fileUniFile(exactFile),
            0L,
            maxImageBytes = cap,
        )
        transfer.complete shouldBe true
        exactFile.length() shouldBe cap
    }

    @Test
    fun `deleteDownloadTargetSafely removes trees, unlinks child symlinks safely, and refuses symlink roots`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val outsideDir = File(root, "outside-secret").apply { mkdirs() }
        val outsideKeep = File(outsideDir, "keep.png").apply { writeText("must-not-delete") }

        val mangaDir = File(root, "downloads/Source/Manga").apply { mkdirs() }
        val chapterDir = File(mangaDir, "Chapter 1").apply { mkdirs() }
        File(chapterDir, "001.png").writeText("page1")
        val nestedLinkDir = File(chapterDir, "linked-dir")
        Files.createSymbolicLink(nestedLinkDir.toPath(), outsideDir.toPath())

        val mangaUni = fileUniFile(mangaDir)
        val chapterUni = fileUniFile(chapterDir, mangaUni)

        // Deleting chapterDir removes 001.png, unlinks linked-dir, and leaves outside-secret/keep.png untouched.
        DownloadManager.deleteDownloadTargetSafely(mangaUni, chapterUni) shouldBe true
        chapterDir.exists() shouldBe false
        outsideDir.exists() shouldBe true
        outsideKeep.exists() shouldBe true
        outsideKeep.readText() shouldBe "must-not-delete"

        // Symlinked chapter root itself must be refused (neither external dir nor link deleted).
        val linkedChapterRoot = File(mangaDir, "Linked Chapter")
        Files.createSymbolicLink(linkedChapterRoot.toPath(), outsideDir.toPath())
        val linkedChapterUni = fileUniFile(linkedChapterRoot, mangaUni)
        DownloadManager.deleteDownloadTargetSafely(mangaUni, linkedChapterUni) shouldBe false
        Files.isSymbolicLink(linkedChapterRoot.toPath()) shouldBe true
        outsideKeep.exists() shouldBe true
        outsideKeep.readText() shouldBe "must-not-delete"

        // Uncontained target outside parent is refused.
        val unrelatedDir = File(root, "other-dir").apply { mkdirs() }
        val unrelatedFile = File(unrelatedDir, "keep.txt").apply { writeText("stay") }
        DownloadManager.deleteDownloadTargetSafely(mangaUni, fileUniFile(unrelatedDir)) shouldBe false
        unrelatedFile.exists() shouldBe true
    }

    @Test
    fun `renamedArchiveBackupName preserves both legacy and truncated NAME_MAX backup names`() {
        val uuid = "12345678-1234-1234-1234-1234567890ab"
        DownloadManager.renamedArchiveBackupName(
            currentBackupName = "ch1.cbz.yomitori-original-$uuid.bak",
            oldArchiveName = "ch1.cbz",
            newArchiveName = "ch1-renamed.cbz",
        ) shouldBe "ch1-renamed.cbz.yomitori-original-$uuid.bak"

        val longOld = "한".repeat(78) + ".cbz"
        val longNew = "가".repeat(78) + ".cbz"
        val truncatedBackup = TranslationManager.buildArchiveBackupName(longOld, uuid)
        val renamed = DownloadManager.renamedArchiveBackupName(truncatedBackup, longOld, longNew)!!
        renamed shouldBe TranslationManager.buildArchiveBackupName(longNew, uuid)
        renamed.toByteArray(Charsets.UTF_8).size shouldBeLessThanOrEqual 255

        // Unrelated files are ignored.
        DownloadManager.renamedArchiveBackupName("other.cbz.yomitori-original-$uuid.bak", "ch1.cbz", "ch2.cbz")
            .shouldBeNull()
        DownloadManager.renamedArchiveBackupName("ch1.cbz.bak", "ch1.cbz", "ch2.cbz").shouldBeNull()
    }

    private fun responseWithStream(
        code: Int,
        declaredLength: Long,
        streamBytes: Long,
        contentRange: String? = null,
        onProduce: (Long) -> Unit = {},
    ): Response {
        val source = object : Source {
            private var remaining = streamBytes
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (remaining <= 0L) return -1L
                val toWrite = minOf(byteCount, remaining, 8192L)
                sink.write(ByteArray(toWrite.toInt()) { 'x'.code.toByte() })
                remaining -= toWrite
                onProduce(toWrite)
                return toWrite
            }

            override fun timeout(): Timeout = Timeout.NONE
            override fun close() = Unit
        }.buffer()

        val body = object : ResponseBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = declaredLength
            override fun source(): BufferedSource = source
        }
        val builder = Response.Builder()
            .request(Request.Builder().url("https://example.test/page.jpg").build())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 206) "Partial Content" else "OK")
            .body(body)
        if (contentRange != null) {
            builder.header("Content-Range", contentRange)
        }
        return builder.build()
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
            every { openOutputStream(any()) } answers { FileOutputStream(file, firstArg<Boolean>()) }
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
}
