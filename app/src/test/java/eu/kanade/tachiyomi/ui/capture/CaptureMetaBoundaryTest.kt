package eu.kanade.tachiyomi.ui.capture

import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest

class CaptureMetaBoundaryTest {

    @Test
    fun `bounded read allows exact 2 MiB file and rejects oversized raw and SAF streams without reading past cap`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val mangaDir = File(root, "Book").apply { mkdirs() }
        val chapterDir = File(mangaDir, "Chapter 1").apply { mkdirs() }

        val exactPayload = ByteArray(MAX_CAPTURE_META_BYTES) { 'a'.code.toByte() }
        val exactFile = File(chapterDir, CAPTURE_META_FILE).apply { writeBytes(exactPayload) }
        val oversizedFile = File(mangaDir, MANGA_META_FILE).apply {
            writeBytes(ByteArray(MAX_CAPTURE_META_BYTES + 1) { 'b'.code.toByte() })
        }
        val oversizedChapterDir = File(mangaDir, "Chapter Oversized").apply { mkdirs() }
        File(oversizedChapterDir, CAPTURE_META_FILE).writeBytes(
            ByteArray(MAX_CAPTURE_META_BYTES + 64) {
                'c'.code.toByte()
            },
        )

        val mangaUni = fileUniFile(mangaDir)
        val chapterUni = fileUniFile(chapterDir, parent = mangaUni)
        val oversizedChapterUni = fileUniFile(oversizedChapterDir, parent = mangaUni)

        fileUniFile(exactFile, chapterUni).metadataBytes(chapterUni, CAPTURE_META_FILE) shouldBe exactPayload
        shouldThrow<IOException> {
            fileUniFile(oversizedFile, mangaUni).metadataBytes(mangaUni, MANGA_META_FILE)
        }
        readMangaMeta(mangaUni).shouldBeNull()
        readMeta(oversizedChapterUni) shouldBe emptyMap()

        // Unknown-size SAF stream larger than 2 MiB must stop right after the 2 MiB cap (no OOM).
        var streamedBytes = 0L
        val giantStream = object : InputStream() {
            private val total = (MAX_CAPTURE_META_BYTES + 1024 * 1024).toLong()
            private var pos = 0L

            override fun read(): Int {
                if (pos >= total) return -1
                pos++
                streamedBytes++
                return 'x'.code
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= total) return -1
                val n = minOf(len.toLong(), total - pos).toInt()
                b.fill('x'.code.toByte(), off, off + n)
                pos += n
                streamedBytes += n
                return n
            }
        }
        val safDir = safUniFile(
            fileName = "Chapter 1",
            docId = "primary:Yomitori/local/Book/Chapter 1",
            isDir = true,
        )
        val safOversized = safUniFile(
            fileName = CAPTURE_META_FILE,
            docId = "primary:Yomitori/local/Book/Chapter 1/$CAPTURE_META_FILE",
            isDir = false,
            declaredLength = 0L,
            streamProvider = { giantStream },
        )
        shouldThrow<IOException> {
            safOversized.metadataBytes(safDir, CAPTURE_META_FILE)
        }
        (streamedBytes <= MAX_CAPTURE_META_BYTES + 1L) shouldBe true

        // Normal contained SAF metadata read still succeeds.
        val validSafBytes = """{"url":"https://example.test/book"}""".toByteArray(Charsets.UTF_8)
        val safValid = safUniFile(
            fileName = MANGA_META_FILE,
            docId = "primary:Yomitori/local/Book/$MANGA_META_FILE",
            isDir = false,
            declaredLength = validSafBytes.size.toLong(),
            streamProvider = { ByteArrayInputStream(validSafBytes) },
        )
        safValid.metadataBytes(safDir, MANGA_META_FILE) shouldBe validSafBytes

        // Foreign SAF authority is rejected.
        val safForeign = safUniFile(
            fileName = MANGA_META_FILE,
            docId = "primary:Yomitori/local/Book/$MANGA_META_FILE",
            isDir = false,
            declaredLength = validSafBytes.size.toLong(),
            authorityName = "com.example.other.documents",
            streamProvider = { ByteArrayInputStream(validSafBytes) },
        )
        shouldThrow<IOException> {
            safForeign.metadataBytes(safDir, MANGA_META_FILE)
        }
    }

    @Test
    fun `raw symlink capture metadata is ignored on read and never mutates outside targets on write`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val outsideDir = File(root, "outside").apply { mkdirs() }
        val outsideMangaBytes = """{"url":"https://outside.invalid/book"}""".toByteArray(Charsets.UTF_8)
        val outsideMetaBytes = """{"pages":{"001":{"url":"https://outside.invalid/p1"}}}""".toByteArray(Charsets.UTF_8)
        val outsideManga = File(outsideDir, "outside-manga.json").apply { writeBytes(outsideMangaBytes) }
        val outsideMeta = File(outsideDir, "outside-meta.json").apply { writeBytes(outsideMetaBytes) }
        val outsideDangling = File(outsideDir, "dangling-target.json")
        val outsideMangaSha = sha256Hex(outsideManga)
        val outsideMetaSha = sha256Hex(outsideMeta)

        val mangaDir = File(root, "local/Book").apply { mkdirs() }
        val chapterDir = File(mangaDir, "Chapter 1").apply { mkdirs() }
        val mangaPrimaryLink = File(mangaDir, MANGA_META_FILE)
        val mangaLegacyDangling = File(mangaDir, MANGA_META_FILE_LEGACY)
        val chapterPrimaryLink = File(chapterDir, CAPTURE_META_FILE)
        val chapterBackupDangling = File(chapterDir, "$CAPTURE_META_FILE.previous")
        Files.createSymbolicLink(mangaPrimaryLink.toPath(), outsideManga.toPath())
        Files.createSymbolicLink(mangaLegacyDangling.toPath(), outsideDangling.toPath())
        Files.createSymbolicLink(chapterPrimaryLink.toPath(), outsideMeta.toPath())
        Files.createSymbolicLink(chapterBackupDangling.toPath(), outsideDangling.toPath())

        val realTargetChapter = File(outsideDir, "real-chapter").apply { mkdirs() }
        val realTargetMeta = File(realTargetChapter, CAPTURE_META_FILE).apply { writeBytes(outsideMetaBytes) }
        val linkedChapterDir = File(mangaDir, "Linked Chapter")
        Files.createSymbolicLink(linkedChapterDir.toPath(), realTargetChapter.toPath())

        val context = mockk<Context>(relaxed = true)
        val mangaUni = fileUniFile(mangaDir)
        val chapterUni = fileUniFile(chapterDir, parent = mangaUni)
        val linkedChapterUni = fileUniFile(linkedChapterDir, parent = mangaUni)

        shouldThrow<IOException> {
            fileUniFile(mangaPrimaryLink, mangaUni).metadataBytes(mangaUni, MANGA_META_FILE)
        }
        shouldThrow<IOException> {
            fileUniFile(chapterPrimaryLink, chapterUni).metadataBytes(chapterUni, CAPTURE_META_FILE)
        }
        shouldThrow<IOException> {
            fileUniFile(File(linkedChapterDir, CAPTURE_META_FILE), linkedChapterUni)
                .metadataBytes(linkedChapterUni, CAPTURE_META_FILE)
        }

        readMangaMeta(mangaUni).shouldBeNull()
        readMeta(chapterUni) shouldBe emptyMap()
        readMeta(linkedChapterUni) shouldBe emptyMap()

        writeMangaMeta(context, mangaUni, "https://example.test/overwrite")
        ensureMangaMeta(context, mangaUni, "https://example.test/ensure")
        writeMeta(context, chapterUni, mapOf("001" to "https://example.test/p1"))
        updateMetaUrls(context, chapterUni, mapOf("001" to "https://example.test/p1")) shouldBe false
        updateMetaUrls(context, linkedChapterUni, mapOf("001" to "https://example.test/p1")) shouldBe false

        // Dangling primary symlink alone must also never create external targets.
        val danglingOnlyMangaDir = File(root, "local/Dangling Book").apply { mkdirs() }
        val danglingOnlyPrimary = File(danglingOnlyMangaDir, MANGA_META_FILE)
        Files.createSymbolicLink(danglingOnlyPrimary.toPath(), outsideDangling.toPath())
        val danglingOnlyUni = fileUniFile(danglingOnlyMangaDir)
        readMangaMeta(danglingOnlyUni).shouldBeNull()
        writeMangaMeta(context, danglingOnlyUni, "https://example.test/dangling")

        outsideManga.readBytes() shouldBe outsideMangaBytes
        sha256Hex(outsideManga) shouldBe outsideMangaSha
        outsideMeta.readBytes() shouldBe outsideMetaBytes
        sha256Hex(outsideMeta) shouldBe outsideMetaSha
        realTargetMeta.readBytes() shouldBe outsideMetaBytes
        outsideDangling.exists() shouldBe false
    }

    private fun sha256Hex(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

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
            every { openOutputStream() } answers { file.outputStream() }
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
            every { createFile(any()) } answers {
                val child = File(file, firstArg<String>())
                child.createNewFile()
                fileUniFile(child, this@mockk)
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
