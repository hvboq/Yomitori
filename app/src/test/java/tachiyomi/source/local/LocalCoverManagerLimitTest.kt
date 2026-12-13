package tachiyomi.source.local

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.model.SManga
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.source.local.image.LocalCoverManager
import tachiyomi.source.local.io.LocalSourceFileSystem
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path

class LocalCoverManagerLimitTest {

    @Test
    fun `raw cover enforces byte cap cleans up temp files and preserves existing cover on failure`(
        @TempDir tempDir: Path,
    ) {
        LocalCoverManager.MAX_COVER_BYTES shouldBe 32L * 1024 * 1024

        val root = File(tempDir.toFile(), "alias/../storage")
        File(tempDir.toFile(), "alias").mkdir()
        root.mkdir()
        val localDir = File(root, "local").apply { mkdirs() }
        val bookDir = File(localDir, "Raw Book").apply { mkdirs() }
        File(bookDir, ".nomedia").createNewFile()
        val originalBytes = "original-raw-cover".toByteArray()
        val coverFile = File(bookDir, "cover.jpg").apply { writeBytes(originalBytes) }

        val storageBaseUni = fileUniFile(root)
        val localUni = fileUniFile(localDir, parent = storageBaseUni)
        val storageManager = mockk<StorageManager> {
            every { getBaseDirectory() } returns storageBaseUni
            every { getLocalSourceDirectory() } returns localUni
        }
        val fileSystem = LocalSourceFileSystem(storageManager)
        val context = mockk<Context>(relaxed = true)
        val coverManager = LocalCoverManager(
            context = context,
            fileSystem = fileSystem,
            maxCoverBytes = 64L,
            wrapRawFile = { fileUniFile(it) },
            isImage = { true },
        )

        val originalUri = coverFile.toURI().toString()
        val manga = SManga.create().apply {
            url = "Raw Book"
            title = "Raw Book"
            thumbnail_url = originalUri
        }

        // 1. Oversized stream stops early, closes input, removes temp file, and preserves existing cover.
        val oversized = CountingInputStream(ByteArray(4096) { 0x31 })
        shouldThrow<IOException> { coverManager.update(manga, oversized) }
        oversized.bytesRead shouldBeLessThanOrEqual 65
        oversized.closed shouldBe true
        coverFile.readBytes() shouldBe originalBytes
        manga.thumbnail_url shouldBe originalUri
        bookDir.list().orEmpty().filter { it.startsWith(".yomitori-cover-") } shouldBe emptyList()

        // 2. Mid-stream read failure removes temp file and preserves existing cover.
        val failing = FailingInputStream(ByteArray(32) { 0x32 }, failAfterBytes = 12)
        shouldThrow<IOException> { coverManager.update(manga, failing) }
        failing.closed shouldBe true
        coverFile.readBytes() shouldBe originalBytes
        manga.thumbnail_url shouldBe originalUri
        bookDir.list().orEmpty().filter { it.startsWith(".yomitori-cover-") } shouldBe emptyList()

        // 3. Exact limit cover succeeds and leaves no temp file behind.
        val exactBytes = ByteArray(64) { 0x2A }
        val updated = coverManager.update(manga, ByteArrayInputStream(exactBytes))
        updated.shouldNotBeNull()
        coverFile.readBytes() shouldBe exactBytes
        updated.uri.toString() shouldBe originalUri
        coverManager.find(manga.url)?.uri.toString() shouldBe originalUri
        manga.thumbnail_url shouldBe updated.uri.toString()
        bookDir.list().orEmpty().filter { it.startsWith(".yomitori-cover-") } shouldBe emptyList()
    }

    @Test
    fun `saf cover bounds staging write failure rollback and recovery backup copy`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val cacheDir = File(root, "cache").apply { mkdirs() }
        val noBackupDir = File(root, "no-backup").apply { mkdirs() }

        val originalBytes = "original-saf-cover".toByteArray()
        val replacementBytes = "replacement-saf-cover".toByteArray()
        var safCoverBytes = originalBytes
        var reportedLength = originalBytes.size.toLong()
        var openOutputCalls = 0
        var failNextWrite = false
        var lastExistingReadStream: CountingInputStream? = null

        val coverUri = safUri("primary:Yomitori/local/Saf Book/cover.jpg")
        val nomediaFile = safUniFile(".nomedia", "primary:Yomitori/local/Saf Book/.nomedia", isDir = false)
        val coverUniFile = mockk<UniFile>(relaxed = true) {
            every { name } returns "cover.jpg"
            every { filePath } returns null
            every { uri } returns coverUri
            every { exists() } returns true
            every { isDirectory } returns false
            every { isFile } returns true
            every { length() } answers { reportedLength }
            every { openInputStream() } answers {
                CountingInputStream(safCoverBytes).also { lastExistingReadStream = it }
            }
        }
        val mangaDir = safUniFile(
            fileName = "Saf Book",
            docId = "primary:Yomitori/local/Saf Book",
            isDir = true,
            children = listOf(coverUniFile, nomediaFile),
        )
        val localDir = safUniFile(
            fileName = "local",
            docId = "primary:Yomitori/local",
            isDir = true,
            children = listOf(mangaDir),
        )
        val storageBase = safUniFile(
            fileName = "Yomitori",
            docId = "primary:Yomitori",
            isDir = true,
            children = listOf(localDir),
        )
        val storageManager = mockk<StorageManager> {
            every { getBaseDirectory() } returns storageBase
            every { getLocalSourceDirectory() } returns localDir
        }
        val contentResolver = mockk<ContentResolver> {
            every { openOutputStream(coverUri, "wt") } answers {
                openOutputCalls++
                // Real SAF providers may truncate immediately on "wt".
                safCoverBytes = byteArrayOf()
                if (failNextWrite) {
                    failNextWrite = false
                    object : OutputStream() {
                        private val buffer = ByteArrayOutputStream()

                        override fun write(b: Int) {
                            buffer.write(b)
                            safCoverBytes = buffer.toByteArray()
                            throw IOException("Simulated SAF write failure")
                        }

                        override fun write(b: ByteArray, off: Int, len: Int) {
                            if (len > 0) {
                                buffer.write(b, off, minOf(len, 4))
                                safCoverBytes = buffer.toByteArray()
                            }
                            throw IOException("Simulated SAF write failure")
                        }
                    }
                } else {
                    object : ByteArrayOutputStream() {
                        override fun close() {
                            super.close()
                            safCoverBytes = toByteArray()
                            reportedLength = safCoverBytes.size.toLong()
                        }
                    }
                }
            }
        }
        val context = mockk<Context>(relaxed = true) {
            every { this@mockk.cacheDir } returns cacheDir
            every { noBackupFilesDir } returns noBackupDir
            every { this@mockk.contentResolver } returns contentResolver
        }
        val coverManager = LocalCoverManager(
            context = context,
            fileSystem = LocalSourceFileSystem(storageManager),
            maxCoverBytes = 64L,
            wrapRawFile = { fileUniFile(it) },
            isImage = { true },
        )
        val manga = SManga.create().apply {
            url = "Saf Book"
            title = "Saf Book"
            thumbnail_url = coverUri.toString()
        }

        // 1. Oversized incoming stream fails during staging before touching the SAF target.
        val oversized = CountingInputStream(ByteArray(4096) { 0x41 })
        shouldThrow<IOException> { coverManager.update(manga, oversized) }
        oversized.bytesRead shouldBeLessThanOrEqual 65
        oversized.closed shouldBe true
        safCoverBytes shouldBe originalBytes
        openOutputCalls shouldBe 0
        cacheDir.list().orEmpty().toList() shouldBe emptyList()
        noBackupDir.list().orEmpty().toList() shouldBe emptyList()

        // 2. Write failure after SAF truncation restores the previous cover via bounded recovery copy.
        failNextWrite = true
        shouldThrow<IOException> { coverManager.update(manga, ByteArrayInputStream(replacementBytes)) }
        safCoverBytes shouldBe originalBytes
        manga.thumbnail_url shouldBe coverUri.toString()
        cacheDir.list().orEmpty().toList() shouldBe emptyList()
        noBackupDir.list().orEmpty().toList() shouldBe emptyList()

        // 3. Oversized existing SAF cover (reported length > limit) fails before opening target for write.
        val callsBeforeOversizedBackup = openOutputCalls
        safCoverBytes = ByteArray(100) { 0x51 }
        reportedLength = 100L
        shouldThrow<IOException> { coverManager.update(manga, ByteArrayInputStream(replacementBytes)) }
        openOutputCalls shouldBe callsBeforeOversizedBackup
        safCoverBytes.size shouldBe 100
        cacheDir.list().orEmpty().toList() shouldBe emptyList()
        noBackupDir.list().orEmpty().toList() shouldBe emptyList()

        // 4. Oversized existing SAF cover with unknown length (-1) stops reading at limit + 1 and skips target write.
        safCoverBytes = ByteArray(256) { 0x52 }
        reportedLength = -1L
        shouldThrow<IOException> { coverManager.update(manga, ByteArrayInputStream(replacementBytes)) }
        lastExistingReadStream.shouldNotBeNull().bytesRead shouldBeLessThanOrEqual 65
        openOutputCalls shouldBe callsBeforeOversizedBackup
        safCoverBytes.size shouldBe 256
        cacheDir.list().orEmpty().toList() shouldBe emptyList()
        noBackupDir.list().orEmpty().toList() shouldBe emptyList()

        // 5. Valid SAF cover within limit replaces target and cleans up recovery and staging files.
        safCoverBytes = originalBytes
        reportedLength = originalBytes.size.toLong()
        val updated = coverManager.update(manga, ByteArrayInputStream(replacementBytes))
        updated.shouldNotBeNull()
        safCoverBytes shouldBe replacementBytes
        manga.thumbnail_url shouldBe coverUri.toString()
        cacheDir.list().orEmpty().toList() shouldBe emptyList()
        noBackupDir.list().orEmpty().toList() shouldBe emptyList()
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
            every { delete() } answers { file.delete() }
            every { openInputStream() } answers { file.inputStream() }
            every { listFiles() } answers {
                file.listFiles()?.map { child -> fileUniFile(child, this@mockk) }?.toTypedArray()
            }
            every { findFile(any()) } answers {
                val child = File(file, firstArg<String>())
                if (child.exists()) fileUniFile(child, this@mockk) else null
            }
        }
    }

    private fun safUri(docId: String): Uri = mockk(relaxed = true) {
        every { scheme } returns "content"
        every { authority } returns "com.android.externalstorage.documents"
        every { path } returns "/tree/primary%3AYomitori/document/$docId"
        every { this@mockk.toString() } returns
            "content://com.android.externalstorage.documents/tree/primary%3AYomitori/document/$docId"
    }

    private fun safUniFile(
        fileName: String,
        docId: String,
        isDir: Boolean,
        children: List<UniFile> = emptyList(),
    ): UniFile {
        val fakeUri = safUri(docId)
        return mockk(relaxed = true) {
            every { name } returns fileName
            every { filePath } returns null
            every { uri } returns fakeUri
            every { exists() } returns true
            every { isDirectory } returns isDir
            every { isFile } returns !isDir
            every { listFiles() } returns children.toTypedArray()
            every { findFile(any()) } answers {
                val target = firstArg<String>()
                children.firstOrNull { it.name == target }
            }
        }
    }

    private class CountingInputStream(private val data: ByteArray) : InputStream() {
        var bytesRead: Int = 0
            private set
        var closed: Boolean = false
            private set

        override fun read(): Int {
            if (bytesRead >= data.size) return -1
            return data[bytesRead++].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (bytesRead >= data.size) return -1
            val count = minOf(len, data.size - bytesRead)
            data.copyInto(b, off, bytesRead, bytesRead + count)
            bytesRead += count
            return count
        }

        override fun close() {
            closed = true
        }
    }

    private class FailingInputStream(
        private val data: ByteArray,
        private val failAfterBytes: Int,
    ) : InputStream() {
        private var offset = 0
        var closed: Boolean = false
            private set

        override fun read(): Int {
            if (offset >= failAfterBytes) throw IOException("Simulated read failure")
            if (offset >= data.size) return -1
            return data[offset++].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (offset >= failAfterBytes) throw IOException("Simulated read failure")
            if (offset >= data.size) return -1
            val count = minOf(len, failAfterBytes - offset, data.size - offset)
            data.copyInto(b, off, offset, offset + count)
            offset += count
            return count
        }

        override fun close() {
            closed = true
        }
    }
}
