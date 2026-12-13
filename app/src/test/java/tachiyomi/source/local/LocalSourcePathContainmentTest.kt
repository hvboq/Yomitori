package tachiyomi.source.local

import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.model.SChapter
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.storage.deleteWithoutFollowingLinks
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.source.local.image.LocalCoverManager
import tachiyomi.source.local.io.Format
import tachiyomi.source.local.io.LocalSourceFileSystem
import tachiyomi.source.local.io.LocalSourcePath
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

class LocalSourcePathContainmentTest {

    @Test
    fun `path parser validates segments title binding and exact child names`() {
        listOf("Sample Book", "Dr. Stone (2024)", "한국어 만화").forEach {
            LocalSourcePath.isValidSegment(it) shouldBe true
        }
        listOf("", "   ", ".", "..", ".hidden", ".yakuyomi", "a/b", "a\\b", "bad\u0000name", "bad\nname").forEach {
            LocalSourcePath.isValidSegment(it) shouldBe false
        }

        LocalSourcePath.parseChapterUrl("Dr. Stone/Vol. 1 Ch. 01.cbz", "Dr. Stone") shouldBe
            LocalSourcePath.ChapterPath("Dr. Stone", "Vol. 1 Ch. 01.cbz")
        LocalSourcePath.parseChapterUrl("Other Book/Chapter 1", "Sample Book").shouldBeNull()

        listOf(
            "Sample Book",
            "/Sample Book/ch1",
            "Sample Book/",
            "Sample Book/sub/ch1",
            "Sample Book/ch1/",
            "../ch1",
            "Sample Book/..",
            "Sample Book/.",
            "Sample Book/.yakuyomi",
            "Sample Book/a\\b",
            "Sample Book/ch\u00001",
            "  /ch1",
            "Sample Book/  ",
        ).forEach { LocalSourcePath.parseChapterUrl(it).shouldBeNull() }
    }

    @Test
    fun `raw storage resolves regular chapters rejects traversal symlinks and protects write targets`(
        @TempDir tempDir: Path,
    ) {
        val root = tempDir.toFile()
        val outsideDir = File(root, "outside").apply { mkdirs() }
        val outsideArchive = File(outsideDir, "outside.cbz").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val localDir = File(root, "local").apply { mkdirs() }
        val bookDir = File(localDir, "Dr. Stone").apply { mkdirs() }
        val otherDir = File(localDir, "Other Book").apply { mkdirs() }
        val looseChapter = File(bookDir, "Chapter 1").apply { mkdirs() }
        val archiveChapter = File(bookDir, "Vol. 1 Ch. 02.cbz").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val epubChapter = File(bookDir, "Book 3.epub").apply { writeBytes(byteArrayOf(7, 8, 9)) }
        val existingCover = File(bookDir, "cover.jpg").apply { writeBytes(byteArrayOf(1, 2)) }
        File(bookDir, ".yakuyomi").mkdirs()
        File(otherDir, "Chapter 9.cbz").writeBytes(byteArrayOf(9))
        Files.createSymbolicLink(File(localDir, "Linked Book").toPath(), outsideDir.toPath())
        Files.createSymbolicLink(File(bookDir, "Linked.cbz").toPath(), outsideArchive.toPath())
        Files.createSymbolicLink(File(bookDir, "ComicInfo.xml").toPath(), File(outsideDir, "target.xml").toPath())

        val (fileSystem, source) = createRawLocalSource(root, localDir)
        source.getFormat(chapter("Dr. Stone/Chapter 1"), "Dr. Stone")
            .shouldBeInstanceOf<Format.Directory>().file.filePath shouldBe looseChapter.path
        source.getFormat(chapter("Dr. Stone/Vol. 1 Ch. 02.cbz"), "Dr. Stone")
            .shouldBeInstanceOf<Format.Archive>().file.filePath shouldBe archiveChapter.path
        source.getFormat(chapter("Dr. Stone/Book 3.epub"), "Dr. Stone")
            .shouldBeInstanceOf<Format.Epub>().file.filePath shouldBe epubChapter.path

        fileSystem.getMangaDirectory("Linked Book").shouldBeNull()
        fileSystem.getChapterFile("../outside/outside.cbz").shouldBeNull()
        fileSystem.getChapterFile("Dr. Stone/.yakuyomi", "Dr. Stone").shouldBeNull()
        fileSystem.getChapterFile("Other Book/Chapter 9.cbz", "Dr. Stone").shouldBeNull()
        fileSystem.getChapterFile("Dr. Stone/Linked.cbz", "Dr. Stone").shouldBeNull()
        shouldThrow<Exception> { source.getFormat(chapter("Other Book/Chapter 9.cbz"), "Dr. Stone") }
        shouldThrow<Exception> { source.getFormat(chapter("Dr. Stone/Linked.cbz"), "Dr. Stone") }

        source.getChapterFiles("Dr. Stone").mapNotNull { it.name }.sorted() shouldContainExactly listOf(
            "Book 3.epub",
            "Chapter 1",
            "Vol. 1 Ch. 02.cbz",
        )
        val bookUni = fileUniFile(bookDir)
        LocalSourcePath.isSafeWriteTarget(bookUni, existingCover.name) shouldBe true
        LocalSourcePath.isSafeWriteTarget(bookUni, "new-file.xml") shouldBe true
        LocalSourcePath.isSafeWriteTarget(bookUni, "ComicInfo.xml") shouldBe false
        LocalSourcePath.isContainedChild(bookUni, fileUniFile(archiveChapter), "Vol. 1 Ch. 02.cbz") shouldBe true
        LocalSourcePath.isContainedChild(bookUni, fileUniFile(archiveChapter), "vol. 1 ch. 02.cbz") shouldBe false

        val symlinkRoot = File(root, "linked-storage").apply { mkdirs() }
        val linkedLocal = File(symlinkRoot, "local")
        Files.createSymbolicLink(linkedLocal.toPath(), outsideDir.toPath())
        val (unsafeFs, _) = createRawLocalSource(symlinkRoot, linkedLocal)
        unsafeFs.getBaseDirectory().shouldBeNull()
        unsafeFs.getMangaDirectory("Dr. Stone").shouldBeNull()
        unsafeFs.getChapterFile("Dr. Stone/Chapter 1", "Dr. Stone").shouldBeNull()
    }

    @Test
    fun `saf document tree resolves valid chapters enforces exact authority and rejects invalid paths`() {
        val chapterDir = safUniFile("Chapter 1", "primary:Yomitori/local/Dr. Stone/Chapter 1", isDir = true)
        val chapterArchive = safUniFile("Vol. 1.cbz", "primary:Yomitori/local/Dr. Stone/Vol. 1.cbz", isDir = false)
        val foreignChild = safUniFile(
            fileName = "Vol. 1.cbz",
            docId = "primary:Yomitori/local/Dr. Stone/Vol. 1.cbz",
            isDir = false,
            authorityName = "com.example.other.documents",
        )
        val mangaDir = safUniFile(
            fileName = "Dr. Stone",
            docId = "primary:Yomitori/local/Dr. Stone",
            isDir = true,
            children = listOf(chapterDir, chapterArchive),
        )
        val localDir = safUniFile("local", "primary:Yomitori/local", isDir = true, children = listOf(mangaDir))
        val storageBase = safUniFile("Yomitori", "primary:Yomitori", isDir = true, children = listOf(localDir))
        val storageManager = mockk<StorageManager> {
            every { getBaseDirectory() } returns storageBase
            every { getLocalSourceDirectory() } returns localDir
        }
        val fileSystem = LocalSourceFileSystem(storageManager)
        val context = mockk<Context>(relaxed = true)
        val source = LocalSource(context, fileSystem, LocalCoverManager(context, fileSystem))

        source.getFormat(chapter("Dr. Stone/Chapter 1"), "Dr. Stone")
            .shouldBeInstanceOf<Format.Directory>().file shouldBe chapterDir
        source.getFormat(chapter("Dr. Stone/Vol. 1.cbz"), "Dr. Stone")
            .shouldBeInstanceOf<Format.Archive>().file shouldBe chapterArchive

        LocalSourcePath.isContainedChild(mangaDir, foreignChild, "Vol. 1.cbz") shouldBe false
        LocalSourcePath.isContainedChild(mangaDir, chapterDir, "chapter 1") shouldBe false
        fileSystem.getChapterFile("../other/ch1").shouldBeNull()
        fileSystem.getChapterFile("Dr. Stone/sub/ch1", "Dr. Stone").shouldBeNull()
        fileSystem.getChapterFile("Other/Chapter 1", "Dr. Stone").shouldBeNull()

        verify(exactly = 0) { localDir.findFile("..") }
        verify(exactly = 0) { mangaDir.findFile("sub/ch1") }
    }

    @Test
    fun `deleteWithoutFollowingLinks removes local book with symlink while preserving sibling fixture`(
        @TempDir tempDir: Path,
    ) {
        val localDir = File(tempDir.toFile(), "local").apply { mkdirs() }
        val siblingBook = File(localDir, "Sibling Book").apply { mkdirs() }
        val preservedFile = File(siblingBook, "001.png").apply { writeBytes(byteArrayOf(10, 20, 30)) }
        val targetBook = File(localDir, "Target Book").apply { mkdirs() }
        File(targetBook, "ch1.cbz").writeBytes(byteArrayOf(1, 2))
        val linkInsideBook = File(targetBook, "linked-sibling")
        Files.createSymbolicLink(linkInsideBook.toPath(), siblingBook.toPath())

        fileUniFile(targetBook).deleteWithoutFollowingLinks() shouldBe true

        targetBook.exists() shouldBe false
        Files.exists(linkInsideBook.toPath()) shouldBe false
        siblingBook.isDirectory shouldBe true
        preservedFile.readBytes() shouldBe byteArrayOf(10, 20, 30)
    }

    private fun createRawLocalSource(storageRoot: File, localDir: File): Pair<LocalSourceFileSystem, LocalSource> {
        val storageBaseUni = fileUniFile(storageRoot)
        val localUni = fileUniFile(localDir, parent = storageBaseUni)
        val storageManager = mockk<StorageManager> {
            every { getBaseDirectory() } returns storageBaseUni
            every { getLocalSourceDirectory() } returns localUni
        }
        val fileSystem = LocalSourceFileSystem(storageManager)
        val context = mockk<Context>(relaxed = true)
        return fileSystem to LocalSource(context, fileSystem, LocalCoverManager(context, fileSystem))
    }

    private fun chapter(url: String): SChapter = SChapter.create().apply {
        this.url = url
        this.name = url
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

    private fun safUniFile(
        fileName: String,
        docId: String,
        isDir: Boolean,
        children: List<UniFile> = emptyList(),
        authorityName: String = "com.android.externalstorage.documents",
    ): UniFile {
        val fakeUri = mockk<Uri>(relaxed = true) {
            every { scheme } returns "content"
            every { authority } returns authorityName
            every { path } returns "/tree/primary%3AYomitori/document/$docId"
            every { this@mockk.toString() } returns "content://$authorityName/tree/primary%3AYomitori/document/$docId"
        }
        return mockk(relaxed = true) {
            every { name } returns fileName
            every { filePath } returns "/storage/emulated/0/${docId.substringAfter(':')}"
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
}
