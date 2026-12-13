package mihon.archive

import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mihon.core.archive.archiveReader
import mihon.core.archive.epubReader
import mihon.translation.failureEncoded
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.image.LocalCoverManager
import tachiyomi.source.local.io.LocalSourceFileSystem
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class ArchiveOwnerReleaseTest {
    @Test
    fun localEpubCoverFallsBackFromUnusableDeclarations() = withLocalCoverFixture { fixture ->
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val source = LocalSource(context, fixture.fileSystem, fixture.covers)
        val manga = SManga.create().apply {
            url = fixture.directory.name
            title = url
        }
        val book = File(fixture.directory, "chapter.epub")
        val cover = File(fixture.directory, "cover.jpg")
        val page = failureEncoded(Color.BLUE)
        val legacy = failureEncoded(Color.GREEN)
        val modern = failureEncoded(Color.RED)
        fun verify(label: String, modernHref: String?, legacyId: String, expected: ByteArray) {
            val markedItem = modernHref?.let {
                """<item id="new" href="$it" media-type="image/png" properties="custom:a cover-image"/>"""
            }.orEmpty()
            val packageXml = """
                <package><metadata><meta name="cover" content="$legacyId"/></metadata><manifest>
                  <item id="old" href="old.png" media-type="IMAGE/PNG"/>
                  <item id="decoy" href="decoy.png" media-type="image/png" properties="not-cover-image"/>
                  $markedItem
                  <item id="page" href="page.xhtml" media-type="application/xhtml+xml"/>
                </manifest><spine><itemref idref="page"/></spine></package>
            """.trimIndent()
            ZipOutputStream(book.outputStream()).use { zip ->
                for ((path, bytes) in listOf(
                    "content.opf" to packageXml.toByteArray(),
                    "page.xhtml" to """<html><body><img src="page.png"/></body></html>""".toByteArray(),
                    "new.png" to modern,
                    "old.png" to legacy,
                    "page.png" to page,
                    "decoy.png" to failureEncoded(Color.YELLOW),
                    "unrecognized.png" to "not a picture".toByteArray(),
                )) {
                    zip.putNextEntry(ZipEntry("OEBPS/$path"))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
            runBlocking { source.getMangaUpdate(manga, emptyList(), fetchDetails = false, fetchChapters = true) }
            assertArrayEquals(label, expected, cover.readBytes())
            check(cover.delete())
        }
        verify("EPUB 3 cover takes precedence over the legacy ID", "new.png", "old", modern)
        verify("Legacy metadata alone can identify the cover", null, "old", legacy)
        verify("Missing declared entry falls back to the legacy cover", "missing.png", "old", legacy)
        verify("Unrecognized cover bytes fall back to the legacy cover", "unrecognized.png", "old", legacy)
        verify("No usable declaration falls back to the first page", "unrecognized.png", "absent", page)
        val manual = failureEncoded(Color.MAGENTA)
        cover.writeBytes(manual)
        verify("An existing local cover survives the chapter refresh", "new.png", "old", manual)
    }

    @Test
    fun epubOpensEncodedReferencesWithoutDecodingTheBaseTwice() = withFixture { context, root ->
        val file = File(root, "links.epub")
        val packageDir = "Book %20"
        val packagePath = "$packageDir/volume 1.opf"
        val images = listOf(
            "$packageDir/img/한+2 #.png",
            "$packageDir/img/100% raw.png",
            "$packageDir/img/modern only.png",
            "$packageDir/img/preferred.png",
        )
        val pages = """
            <package><manifest><item id="p" href="text/page%201.xhtml" media-type="application/xhtml+xml"/></manifest>
            <spine><itemref idref="p"/></spine></package>
        """.trimIndent()
        val html = """
            <html><body><img src="../img/%ED%95%9C+2%20%23.png#view"/>
            <svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink">
              <image xlink:href="../img/100% raw.png"/>
              <image href="../img/modern%20only.png"/>
              <image href="../img/preferred.png" xlink:href="../img/100% raw.png"/>
              <image href="" xlink:href="../img/100% raw.png"/>
              <image href="#local"/><image href="?query"/><image/>
            </svg></body></html>
        """.trimIndent()
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                fun entry(name: String, value: String) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(value.toByteArray())
                    zip.closeEntry()
                }
                entry(
                    "META-INF/container.xml",
                    """<container><rootfile full-path="Book%20%2520/volume%201.opf"/></container>""",
                )
                entry(packagePath, pages)
                entry("$packageDir/text/page 1.xhtml", html)
                images.forEachIndexed { index, path -> entry(path, "image-$index") }
            }
            checkNotNull(UniFile.fromFile(file)).epubReader(context).use { epub ->
                assertEquals(packagePath, epub.getPackageHref())
                assertEquals(images, epub.getImagesFromPages())
                images.forEachIndexed { index, path ->
                    assertArrayEquals("image-$index".toByteArray(), epub.getInputStream(path)?.use { it.readBytes() })
                }
            }
        } finally {
            check(file.delete())
        }
    }

    @Test
    fun epubConstructionFailureReleasesMapping() = withFixture { context, root ->
        val file = File.createTempFile("archive-owner-", ".epub", root)
        try {
            file.writeText("Neutral text fixture without an archive format.")
            val book = checkNotNull(UniFile.fromFile(file))
            val mapping = ArchiveFixtureMapping(file)
            book.archiveReader(context).use {
                mapping.requireMapped("CONTROL_FIXTURE_MAPPED")
            }
            assertEquals("CONTROL_FIXTURE_UNMAPPED", 0, mapping.count())

            assertThrows(IOException::class.java) { book.epubReader(context).close() }
            assertEquals("EPUB_INITIALIZATION_FAILURE_RELEASES_MAPPING", 0, mapping.count())
        } finally {
            check(file.delete())
        }
    }

    @Test
    fun coverTargetCreationFailureClosesInput() = withLocalCoverFixture { fixture ->
        val collision = File(fixture.directory, "cover.jpg")
        check(collision.mkdir())
        val manga = SManga.create().apply { url = fixture.directory.name }
        val mangaDirectory = checkNotNull(fixture.fileSystem.getMangaDirectory(manga.url))
        assertNull("COVER_DIRECTORY_EXCLUDED_FROM_LOOKUP", fixture.covers.find(manga.url))
        assertNull("COVER_DIRECTORY_REJECTED_AS_FILE_TARGET", mangaDirectory.createFile(collision.name))
        val input = CoverInput(object : InputStream() {
            override fun read(): Int = error("Cover directory collision must fail before reading")
        })

        val failure = assertThrows(Exception::class.java) { fixture.covers.update(manga, input) }
        assertTrue(
            "COVER_TARGET_FAILURE_EXPECTED_TYPE: ${failure.javaClass.name}",
            failure is IOException || failure is NullPointerException,
        )
        assertEquals("COVER_CREATION_FAILURE_CLOSES_INPUT_ONCE", 1, input.closes)
        assertNull("COVER_TARGET_FAILURE_LEAVES_THUMBNAIL_URL_NULL", manga.thumbnail_url)
        assertTrue("COVER_DIRECTORY_PRESERVED", collision.isDirectory)
        assertEquals("NO_LEFTOVER_TEMP_COVER_FILES", listOf(collision.name), fixture.nonNoMediaNames())
    }

    @Test
    fun coverUpdateReadingSameExistingFilePreservesExactBytes() = withLocalCoverFixture { fixture ->
        val originalPng = failureEncoded(Color.BLUE)
        val coverFile = File(fixture.directory, "cover.jpg").apply { writeBytes(originalPng) }
        val manga = SManga.create().apply { url = fixture.directory.name }
        val existing = checkNotNull(fixture.covers.find(manga.url))
        val input = CoverInput(existing.openInputStream())

        val updated = checkNotNull(fixture.covers.update(manga, input))

        assertEquals("SELF_READ_CLOSES_INPUT_ONCE", 1, input.closes)
        assertTrue("SELF_READ_TARGET_FILE_EXISTS", coverFile.isFile)
        assertArrayEquals("SELF_READ_MUST_PRESERVE_EXACT_PNG", originalPng, coverFile.readBytes())
        assertEquals("SELF_READ_UPDATES_THUMBNAIL_URL", updated.uri.toString(), manga.thumbnail_url)
        assertEquals("SELF_READ_COVER_LOOKUP_MATCHES", updated.uri, fixture.covers.find(manga.url)?.uri)
        assertTrue("SELF_READ_CREATES_NOMEDIA", File(fixture.directory, ".nomedia").isFile)
        assertEquals("NO_LEFTOVER_TEMP_FILES_AFTER_SELF_READ", listOf(coverFile.name), fixture.nonNoMediaNames())
    }

    @Test
    fun coverUpdatePrefixFailurePreservesExistingCoverAndAllowsRetry() = withLocalCoverFixture { fixture ->
        val previous = failureEncoded(Color.BLUE)
        File(fixture.directory, "cover.jpg").writeBytes(previous)
        verifyFailedInputAndRetry(fixture, previous)
    }

    @Test
    fun coverUpdateFirstCoverPrefixFailureLeavesNoPartialFileAndAllowsRetry() = withLocalCoverFixture { fixture ->
        verifyFailedInputAndRetry(fixture, null)
    }

    @Test(timeout = 30_000)
    fun manualCoverWinsWhileChapterRefreshIsReadingTheFirstPage() = withLocalCoverFixture { f ->
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val source = LocalSource(target, f.fileSystem, f.covers)
        val book = f.directory
        fun manga() = SManga.create().apply {
            url = book.name
            title = book.name
        }
        val firstPage = failureEncoded(Color.BLUE)
        val custom = failureEncoded(Color.RED)
        val cover = File(book, "cover.jpg")
        val chapter = File(book, "1").apply { check(mkdir()) }
        val page = File(chapter, "page.png")
        Os.mkfifo(page.path, OsConstants.S_IRUSR or OsConstants.S_IWUSR)
        // The writer keeps the FIFO open while the automatic copy is blocked waiting for the rest of the page.
        val writer = Os.open(page.path, OsConstants.O_RDWR or OsConstants.O_NONBLOCK, 0)
        runBlocking {
            val refresh = async(Dispatchers.IO) {
                source.getMangaUpdate(manga(), emptyList(), fetchDetails = false, fetchChapters = true)
            }
            try {
                val prefix = 16
                assertEquals(prefix, Os.write(writer, firstPage, 0, prefix))
                withTimeout(10_000) {
                    while (book.listFiles().orEmpty().none {
                            it.name.startsWith(".yomitori-cover-") &&
                                it.length() == prefix.toLong()
                        }
                    ) {
                        delay(20)
                    }
                }
                val chosen = checkNotNull(f.covers.update(manga(), custom.inputStream()))
                assertEquals(Uri.fromFile(cover), chosen.uri)
                assertArrayEquals(custom, cover.readBytes())
                assertEquals(firstPage.size - prefix, Os.write(writer, firstPage, prefix, firstPage.size - prefix))
            } finally {
                Os.close(writer)
            }
            assertEquals(Uri.fromFile(cover).toString(), refresh.await().manga.thumbnail_url)
        }
        assertArrayEquals("A late automatic cover must keep the committed user cover", custom, cover.readBytes())
        val noReader = assertThrows(ErrnoException::class.java) {
            Os.close(Os.open(page.path, OsConstants.O_WRONLY or OsConstants.O_NONBLOCK, 0))
        }
        assertEquals(OsConstants.ENXIO, noReader.errno)
        check(page.delete() && cover.delete())
        page.writeBytes(firstPage)
        runBlocking { source.getMangaUpdate(manga(), emptyList(), fetchDetails = false, fetchChapters = true) }
        assertArrayEquals(firstPage, cover.readBytes())
        f.covers.update(manga(), custom.inputStream())
        assertArrayEquals(custom, cover.readBytes())
        assertTrue(book.listFiles().orEmpty().none { it.name.startsWith(".yomitori-cover-") })
    }

    private fun verifyFailedInputAndRetry(fixture: LocalCoverFixture, previous: ByteArray?) {
        val file = File(fixture.directory, "cover.jpg")
        val manga = SManga.create().apply { url = fixture.directory.name }
        val uri = fixture.covers.find(manga.url)?.uri?.toString()
        manga.thumbnail_url = uri
        val replacement = failureEncoded(Color.GREEN)
        val prefix = replacement.copyOf(replacement.size / 2)
        for (input in listOf(
            CoverInput(prefix.inputStream(), failOnEof = true),
            CoverInput(byteArrayOf().inputStream()),
        )) {
            assertThrows(IOException::class.java) { fixture.covers.update(manga, input) }
            assertEquals(1, input.closes)
            assertEquals(uri, manga.thumbnail_url)
            assertEquals(uri, fixture.covers.find(manga.url)?.uri?.toString())
            if (previous == null) {
                assertFalse(file.exists())
                assertTrue(fixture.nonNoMediaNames().isEmpty())
            } else {
                assertArrayEquals(previous, file.readBytes())
                assertEquals(listOf(file.name), fixture.nonNoMediaNames())
            }
        }
        val retry = CoverInput(replacement.inputStream())
        val cover = checkNotNull(fixture.covers.update(manga, retry))
        assertEquals(1, retry.closes)
        assertEquals(cover.uri.toString(), manga.thumbnail_url)
        assertArrayEquals(replacement, file.readBytes())
        assertEquals(listOf(file.name), fixture.nonNoMediaNames())
    }

    private fun withLocalCoverFixture(block: (LocalCoverFixture) -> Unit) = withFixture { context, root ->
        val local = File(root, "local")
        val directory = File(local, "fixture")
        var storageScope: CoroutineScope? = null
        try {
            check(directory.mkdirs())
            val folder = object : FolderProvider {
                override fun directory(): File = root
                override fun path(): String = Uri.fromFile(root).toString()
            }
            val storage = StorageManager(context, StoragePreferences(folder, InMemoryPreferenceStore()))
            storageScope = StorageManager::class.java.getDeclaredField("scope").apply { isAccessible = true }
                .get(storage) as CoroutineScope
            val fileSystem = LocalSourceFileSystem(storage)
            val covers = LocalCoverManager(context, fileSystem)
            block(LocalCoverFixture(directory, fileSystem, covers))
        } finally {
            storageScope?.cancel()
            check(local.canonicalFile == File(root.canonicalFile, "local"))
            if (local.exists()) check(local.deleteRecursively())
        }
    }

    private fun withFixture(test: (Context, File) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(InstrumentationRegistry.getArguments().getString("archiveOwnerRelease") == "true") {
            "ARCHIVE_OWNER_RELEASE_EXPLICIT_OPT_IN_REQUIRED"
        }
        val parent = context.cacheDir.canonicalFile
        val root = Files.createTempDirectory(parent.toPath(), "archive-owner-release-").toFile()
        try {
            test(context, root)
        } finally {
            check(root.parentFile == parent && root.canonicalFile == root && root.delete())
        }
    }

    private class LocalCoverFixture(
        val directory: File,
        val fileSystem: LocalSourceFileSystem,
        val covers: LocalCoverManager,
    ) {
        fun nonNoMediaNames(): List<String> =
            directory.list().orEmpty().filterNot { it == ".nomedia" }.sorted()
    }

    private class CoverInput(stream: InputStream, private val failOnEof: Boolean = false) : FilterInputStream(stream) {
        var closes = 0
            private set

        private fun checked(result: Int): Int {
            if (result < 0 && failOnEof) throw IOException("Interrupted cover input")
            return result
        }

        override fun read(): Int = checked(super.read())
        override fun read(b: ByteArray, off: Int, len: Int): Int = checked(super.read(b, off, len))

        override fun close() {
            closes++
            super.close()
        }
    }
}
