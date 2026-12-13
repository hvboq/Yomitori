package tachiyomi.source.local

import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.model.SManga
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import nl.adaptivity.xmlutil.XmlDeclMode
import nl.adaptivity.xmlutil.core.XmlVersion
import nl.adaptivity.xmlutil.serialization.XML
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.metadata.comicinfo.ComicInfo
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.source.local.image.LocalCoverManager
import tachiyomi.source.local.io.LocalSourceFileSystem
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path

class LocalSourceComicInfoLimitTest {

    private val testJson = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private val testXml = XML.v1 {
        policy {
            ignoreUnknownChildren()
            autoPolymorphic = true
        }
        xmlDeclMode = XmlDeclMode.Charset
        xmlVersion = XmlVersion.XML10
        setIndent(2)
    }

    @Test
    fun `readBoundedMetadataBytes enforces exact byte cap and stops early`() {
        val exact = ByteArray(64) { 'a'.code.toByte() }
        LocalSource.readBoundedMetadataBytes(ByteArrayInputStream(exact), maxBytes = 64).size shouldBe 64

        val oversized = CountingInputStream(ByteArray(4096) { 'b'.code.toByte() })
        shouldThrow<IOException> {
            LocalSource.readBoundedMetadataBytes(oversized, maxBytes = 64)
        }
        oversized.bytesRead shouldBeLessThanOrEqual 65
    }

    @Test
    fun `archive ComicInfo copy parses before writing and leaves no partial file on limit parse or write failure`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val root = tempDir.toFile()
        val localDir = File(root, "local").apply { mkdirs() }

        // 1. Oversized archive ComicInfo.xml stops early, skips parser, creates neither ComicInfo.xml nor .noxml.
        val oversizedBook = File(localDir, "Oversized Book").apply { mkdirs() }
        File(oversizedBook, "ch1.cbz").writeBytes(byteArrayOf(1, 2, 3))
        val oversizedStream = CountingInputStream(ByteArray(4096) { 'x'.code.toByte() })
        var parserCalls = 0
        val oversizedSource = createLocalSource(
            storageRoot = root,
            localDir = localDir,
            maxMetadataBytes = 128,
            comicInfoParser = {
                parserCalls++
                validComicInfo("Unexpected")
            },
            archiveComicInfoReader = { _, block ->
                block(oversizedStream)
                true
            },
        )
        oversizedSource.getMangaUpdate(manga("Oversized Book"), emptyList(), fetchDetails = true, fetchChapters = false)
        oversizedStream.bytesRead shouldBeLessThanOrEqual 129
        parserCalls shouldBe 0
        File(oversizedBook, "ComicInfo.xml").exists() shouldBe false
        File(oversizedBook, ".noxml").exists() shouldBe false

        // 2. Malformed archive ComicInfo.xml fails before creating top-level ComicInfo.xml.
        val malformedBook = File(localDir, "Malformed Book").apply { mkdirs() }
        File(malformedBook, "ch1.cbz").writeBytes(byteArrayOf(1, 2, 3))
        val malformedSource = createLocalSource(
            storageRoot = root,
            localDir = localDir,
            maxMetadataBytes = 128,
            comicInfoParser = { throw IllegalArgumentException("Malformed XML") },
            archiveComicInfoReader = { _, block ->
                block(ByteArrayInputStream("<ComicInfo><Broken".toByteArray()))
                true
            },
        )
        malformedSource.getMangaUpdate(manga("Malformed Book"), emptyList(), fetchDetails = true, fetchChapters = false)
        File(malformedBook, "ComicInfo.xml").exists() shouldBe false
        File(malformedBook, ".noxml").exists() shouldBe false

        // 3. Write failure cleans up any partially written ComicInfo.xml.
        val writeFailBook = File(localDir, "Write Fail Book").apply { mkdirs() }
        File(writeFailBook, "ch1.cbz").writeBytes(byteArrayOf(1, 2, 3))
        val writeFailSource = createLocalSource(
            storageRoot = root,
            localDir = localDir,
            maxMetadataBytes = 256,
            comicInfoParser = { validComicInfo("Parsed Title") },
            archiveComicInfoReader = { _, block ->
                block(ByteArrayInputStream("<ComicInfo><Series>Parsed Title</Series></ComicInfo>".toByteArray()))
                true
            },
            failWriteOn = { it.name == "ComicInfo.xml" },
        )
        writeFailSource.getMangaUpdate(
            manga("Write Fail Book"),
            emptyList(),
            fetchDetails = true,
            fetchChapters = false,
        )
        File(writeFailBook, "ComicInfo.xml").exists() shouldBe false

        // 4. Valid archive ComicInfo.xml within limit parses and writes top-level ComicInfo.xml.
        val validBook = File(localDir, "Valid Book").apply { mkdirs() }
        File(validBook, "ch1.cbz").writeBytes(byteArrayOf(1, 2, 3))
        val validBytes = "<ComicInfo><Series>Archive Series</Series></ComicInfo>".toByteArray()
        val validSource = createLocalSource(
            storageRoot = root,
            localDir = localDir,
            maxMetadataBytes = 256,
            comicInfoParser = { validComicInfo("Archive Series") },
            archiveComicInfoReader = { _, block ->
                block(ByteArrayInputStream(validBytes))
                true
            },
        )
        val updated = validSource.getMangaUpdate(
            manga("Valid Book"),
            emptyList(),
            fetchDetails = true,
            fetchChapters = false,
        )
        updated.manga.title shouldBe "Archive Series"
        File(validBook, "ComicInfo.xml").readBytes() shouldBe validBytes
        Unit
    }

    @Test
    fun `legacy json enforces the same byte limit and cleans up partial ComicInfo on write failure`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val root = tempDir.toFile()
        val localDir = File(root, "local").apply { mkdirs() }

        // Oversized legacy JSON is rejected before creating ComicInfo.xml and preserves details.json.
        val oversizedBook = File(localDir, "Big Json Book").apply { mkdirs() }
        val bigJson = File(oversizedBook, "details.json").apply {
            writeText("""{"title":"${"A".repeat(512)}"}""")
        }
        val oversizedSource = createLocalSource(root, localDir, maxMetadataBytes = 128)
        val oversizedResult = oversizedSource.getMangaUpdate(
            manga("Big Json Book"),
            emptyList(),
            fetchDetails = true,
            fetchChapters = false,
        )
        oversizedResult.manga.title shouldBe "Big Json Book"
        bigJson.exists() shouldBe true
        File(oversizedBook, "ComicInfo.xml").exists() shouldBe false

        // Valid legacy JSON write failure removes partial ComicInfo.xml and keeps details.json.
        val failWriteBook = File(localDir, "Json Write Fail").apply { mkdirs() }
        val preservedJson = File(failWriteBook, "details.json").apply {
            writeText("""{"title":"Migrated Title"}""")
        }
        val failWriteSource = createLocalSource(
            storageRoot = root,
            localDir = localDir,
            maxMetadataBytes = 4096,
            failWriteOn = { it.name == "ComicInfo.xml" },
        )
        failWriteSource.getMangaUpdate(
            manga("Json Write Fail"),
            emptyList(),
            fetchDetails = true,
            fetchChapters = false,
        )
        File(failWriteBook, "ComicInfo.xml").exists() shouldBe false
        preservedJson.exists() shouldBe true

        // A provider can report a successful close and still expose a truncated XML.
        val truncated = createLocalSource(root, localDir, maxMetadataBytes = 4096, truncateReadback = true)
        truncated.getMangaUpdate(manga("Json Write Fail"), emptyList(), fetchDetails = true, fetchChapters = false)
        preservedJson.readText() shouldBe """{"title":"Migrated Title"}"""
        File(failWriteBook, "ComicInfo.xml").exists() shouldBe false

        val retry = createLocalSource(root, localDir, maxMetadataBytes = 4096)
        retry.getMangaUpdate(manga("Json Write Fail"), emptyList(), fetchDetails = true, fetchChapters = false)
        File(failWriteBook, "ComicInfo.xml").readText().contains("Migrated Title") shouldBe true
        preservedJson.exists() shouldBe false

        // Valid legacy JSON within limit migrates to ComicInfo.xml and removes details.json.
        val okBook = File(localDir, "Valid Json Book").apply { mkdirs() }
        val okJson = File(okBook, "details.json").apply {
            writeText("""{"title":"Migrated Title","author":"Author Name"}""")
        }
        val okSource = createLocalSource(root, localDir, maxMetadataBytes = 4096)
        val okResult = okSource.getMangaUpdate(
            manga("Valid Json Book"),
            emptyList(),
            fetchDetails = true,
            fetchChapters = false,
        )
        okResult.manga.title shouldBe "Migrated Title"
        okResult.manga.author shouldBe "Author Name"
        File(okBook, "ComicInfo.xml").isFile shouldBe true
        okJson.exists() shouldBe false
        Unit
    }

    @Test
    fun `refresh ignores unrelated json and falls back to chapter metadata`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val root = tempDir.toFile()
        val local = File(root, "local").apply { mkdirs() }
        val book = File(local, "Chapter Metadata").apply { mkdir() }
        val sidecars = mapOf(
            "bookmarks.json" to """{"pages":[1,7]}""",
            "notes.json" to """{"title":"Reading list","pages":[4]}""",
            "empty.json" to "{}",
            "nulls.json" to """{"title":null}""",
            "invalid.json" to "{",
            "array.json" to "[1,2]",
            "status.json" to """{"status":200}""",
            "wrong-type.json" to """{"genre":{"favorite":true}}""",
            "oversize.json" to "x".repeat(2048),
        )
        sidecars.forEach { (name, content) -> File(book, name).writeText(content) }
        File(book, "chapter.cbz").createNewFile()
        val xml = "<ComicInfo><Series>From chapter</Series></ComicInfo>".toByteArray()
        val source = createLocalSource(
            root,
            local,
            maxMetadataBytes = 1024,
            comicInfoParser = { validComicInfo("From chapter") },
            archiveComicInfoReader = { _, block ->
                xml.inputStream().use(block)
                true
            },
        )

        val result = source.getMangaUpdate(manga(book.name), emptyList(), fetchDetails = true, fetchChapters = false)
        result.manga.title shouldBe "From chapter"
        File(book, "ComicInfo.xml").readBytes() shouldBe xml
        sidecars.forEach { (name, content) -> File(book, name).readText() shouldBe content }
    }

    @Test
    fun `migration retains original json with custom fields or a custom name`(@TempDir tempDir: Path): Unit =
        runBlocking {
            val root = tempDir.toFile()
            val local = File(root, "local").apply { mkdir() }
            val source = createLocalSource(root, local, maxMetadataBytes = 4096)
            val inputs = mapOf(
                "details.json" to """{"title":"Imported","custom":{"keep":[1,2]}}""",
                "series-notes.json" to """{"title":"Imported","author":"Author"}""",
            )
            for ((name, content) in inputs) {
                val book = File(local, name).apply { mkdir() }
                val input = File(book, name).apply { writeText(content) }
                val result = source.getMangaUpdate(manga(book.name), emptyList(), true, false)
                result.manga.title shouldBe "Imported"
                File(book, "ComicInfo.xml").readText().contains("Imported") shouldBe true
                input.readText() shouldBe content
            }
        }

    @Test
    fun `conventional details win and an edit during XML creation survives`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val root = tempDir.toFile()
        val local = File(root, "local").apply { mkdir() }
        val book = File(local, "Concurrent Edit").apply { mkdir() }
        val alternative = File(book, "older.json").apply { writeText("""{"title":"Other"}""") }
        val input = File(book, "details.json").apply { writeText("""{"title":"At refresh"}""") }
        val edited = """{"title":"New edit","bookmarks":[4]}"""
        val source = createLocalSource(
            root,
            local,
            maxMetadataBytes = 4096,
            failWriteOn = {
                if (it.name == "ComicInfo.xml") input.writeText(edited)
                false
            },
        )
        val result = source.getMangaUpdate(manga(book.name), emptyList(), true, false)
        result.manga.title shouldBe "At refresh"
        File(book, "ComicInfo.xml").readText().contains("At refresh") shouldBe true
        input.readText() shouldBe edited
        alternative.readText() shouldBe """{"title":"Other"}"""
    }

    @Test
    fun `refresh rechecks an unchanged archive after a miss and reads each archive once per update`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val root = tempDir.toFile()
        val local = File(root, "local").apply { mkdir() }
        val book = File(local, "Updated Archive").apply { mkdir() }
        File(book, "cover.jpg").createNewFile()
        File(book, "1.cbz").createNewFile()
        File(book, "2.cbz").createNewFile()
        val probes = mutableListOf<String>()
        val xml = "<ComicInfo><Series>Discovered</Series></ComicInfo>".toByteArray()
        var hasMetadata = false
        val source = createLocalSource(
            root,
            local,
            maxMetadataBytes = 4096,
            comicInfoParser = { validComicInfo("Discovered") },
            archiveComicInfoReader = { file, consume ->
                val name = checkNotNull(file.name)
                probes += name
                (hasMetadata && name == "2.cbz").also { if (it) xml.inputStream().use(consume) }
            },
        )
        source.getMangaUpdate(manga(book.name), emptyList(), true, false).manga.title shouldBe book.name
        File(book, ".noxml").isFile shouldBe true
        probes.sorted() shouldBe listOf("1.cbz", "2.cbz")

        probes.clear()
        source.getMangaUpdate(manga(book.name), emptyList(), true, true)
        probes.sorted() shouldBe listOf("1.cbz", "2.cbz")
        probes.clear()
        hasMetadata = true
        val update = source.getMangaUpdate(manga(book.name), emptyList(), true, true)
        update.manga.title shouldBe "Discovered"
        update.chapters.any { it.name == "Discovered" } shouldBe true
        probes.sorted() shouldBe listOf("1.cbz", "2.cbz")
        File(book, "ComicInfo.xml").readBytes() shouldBe xml
    }

    @Test
    fun `folder ComicInfo becomes available after an empty scan and hidden chapters are ignored`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val root = tempDir.toFile()
        val local = File(root, "local").apply { mkdir() }
        val book = File(local, "Folders").apply { mkdir() }
        val source = createLocalSource(
            root,
            local,
            maxMetadataBytes = 4096,
            comicInfoParser = { validComicInfo("Visible series") },
            archiveComicInfoReader = { _, _ -> error("Unexpected archive lookup") },
        )
        source.getMangaUpdate(manga(book.name), emptyList(), true, false)
        val marker = File(book, ".noxml")
        marker.isFile shouldBe true
        marker.writeText("Keep this note")
        val hidden = File(book, ".private.cbz").apply { mkdir() }
        File(hidden, "ComicInfo.xml").writeText("hidden data")
        source.getMangaUpdate(manga(book.name), emptyList(), true, false).manga.title shouldBe book.name
        File(book, "ComicInfo.xml").exists() shouldBe false
        val xml = "<ComicInfo><Series>Visible series</Series></ComicInfo>"
        File(File(book, "Chapter").apply { mkdir() }, "ComicInfo.xml").writeText(xml)
        source.getMangaUpdate(manga(book.name), emptyList(), true, false).manga.title shouldBe "Visible series"
        File(book, "ComicInfo.xml").readText() shouldBe xml
        marker.readText() shouldBe "Keep this note"
    }

    @Test
    fun `bad and chapter-only archives do not mask a series and pending scans retry on next refresh`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val root = tempDir.toFile()
        val local = File(root, "local").apply { mkdir() }
        val book = File(local, "Mixed Metadata").apply { mkdir() }
        File(book, "one.cbz").createNewFile()
        var payload = "bad"
        val source = createLocalSource(
            root,
            local,
            maxMetadataBytes = 4096,
            comicInfoParser = { bytes ->
                when (bytes.decodeToString()) {
                    "bad" -> throw IllegalArgumentException("Malformed XML")
                    "chapter only" -> validComicInfo("Chapter title").copy(series = null)
                    else -> validComicInfo("Series")
                }
            },
            archiveComicInfoReader = { file, consume ->
                val text = if (file.name == "one.cbz") payload else "series"
                text.byteInputStream().use(consume)
                true
            },
        )
        source.getMangaUpdate(manga(book.name), emptyList(), true, false)
        File(book, ".noxml").exists() shouldBe false
        payload = "chapter only"
        source.getMangaUpdate(manga(book.name), emptyList(), true, false)
        File(book, "ComicInfo.xml").exists() shouldBe false
        File(book, ".noxml").isFile shouldBe true
        payload = "bad"
        File(book, "two.cbz").createNewFile()
        source.getMangaUpdate(manga(book.name), emptyList(), true, false).manga.title shouldBe "Series"
        File(book, "ComicInfo.xml").readText() shouldBe "series"
    }

    @Test
    fun `chapter ComicInfo limit skips oversized chapter metadata and propagates Error and CancellationException`(
        @TempDir tempDir: Path,
    ): Unit = runBlocking {
        val root = tempDir.toFile()
        val localDir = File(root, "local").apply { mkdirs() }
        val bookDir = File(localDir, "Chapters Book").apply { mkdirs() }
        File(bookDir, "cover.jpg").writeBytes(byteArrayOf(1))
        val dirChapter = File(bookDir, "Chapter 1").apply { mkdirs() }
        File(dirChapter, "ComicInfo.xml").writeText("<ComicInfo><Title>${"Z".repeat(512)}</Title></ComicInfo>")
        File(bookDir, "Chapter 2.cbz").writeBytes(byteArrayOf(1, 2, 3))

        val archiveStream = CountingInputStream(ByteArray(4096) { 'y'.code.toByte() })
        var parserCalls = 0
        val limitedSource = createLocalSource(
            storageRoot = root,
            localDir = localDir,
            maxMetadataBytes = 128,
            comicInfoParser = {
                parserCalls++
                validComicInfo("Unexpected")
            },
            archiveComicInfoReader = { _, block ->
                block(archiveStream)
                true
            },
        )
        val chapterUpdate = limitedSource.getMangaUpdate(
            manga("Chapters Book"),
            emptyList(),
            fetchDetails = false,
            fetchChapters = true,
        )
        chapterUpdate.chapters.map { it.name }.sorted() shouldBe listOf("Chapter 1", "Chapter 2")
        archiveStream.bytesRead shouldBeLessThanOrEqual 129
        parserCalls shouldBe 0

        // Error and CancellationException must never be swallowed in getMangaDetails or getChapterList.
        val topLevelBook = File(localDir, "Error Book").apply { mkdirs() }
        File(topLevelBook, "cover.jpg").writeBytes(byteArrayOf(1))
        File(topLevelBook, "ComicInfo.xml").writeText("<ComicInfo/>")
        val errorChapter = File(topLevelBook, "Chapter 1").apply { mkdirs() }
        File(errorChapter, "ComicInfo.xml").writeText("<ComicInfo/>")
        val errorSource = createLocalSource(
            storageRoot = root,
            localDir = localDir,
            maxMetadataBytes = 256,
            comicInfoParser = { throw AssertionError("fatal parser error") },
        )
        shouldThrow<AssertionError> {
            errorSource.getMangaUpdate(manga("Error Book"), emptyList(), fetchDetails = true, fetchChapters = false)
        }
        shouldThrow<AssertionError> {
            errorSource.getMangaUpdate(manga("Error Book"), emptyList(), fetchDetails = false, fetchChapters = true)
        }

        val cancelSource = createLocalSource(
            storageRoot = root,
            localDir = localDir,
            maxMetadataBytes = 256,
            comicInfoParser = { throw CancellationException("cancelled metadata parse") },
        )
        shouldThrow<CancellationException> {
            cancelSource.getMangaUpdate(manga("Error Book"), emptyList(), fetchDetails = true, fetchChapters = false)
        }
        shouldThrow<CancellationException> {
            cancelSource.getMangaUpdate(manga("Error Book"), emptyList(), fetchDetails = false, fetchChapters = true)
        }

        // A directory named ComicInfo.xml is not opened as a top-level metadata file.
        val dirNamedComicInfoBook = File(localDir, "Dir ComicInfo Book").apply { mkdirs() }
        File(dirNamedComicInfoBook, "ComicInfo.xml").mkdirs()
        File(dirNamedComicInfoBook, ".noxml").createNewFile()
        var dirParserCalls = 0
        val dirSource = createLocalSource(
            storageRoot = root,
            localDir = localDir,
            maxMetadataBytes = 256,
            comicInfoParser = {
                dirParserCalls++
                validComicInfo("Unexpected")
            },
        )
        dirSource.getMangaUpdate(manga("Dir ComicInfo Book"), emptyList(), fetchDetails = true, fetchChapters = false)
        dirParserCalls shouldBe 0
        Unit
    }

    private fun createLocalSource(
        storageRoot: File,
        localDir: File,
        maxMetadataBytes: Int,
        comicInfoParser: (ByteArray) -> ComicInfo = { validComicInfo("Parsed") },
        archiveComicInfoReader: (UniFile, (InputStream) -> Unit) -> Boolean = { _, _ -> false },
        failWriteOn: ((File) -> Boolean)? = null,
        truncateReadback: Boolean = false,
    ): LocalSource {
        val storageBaseUni = fileUniFile(storageRoot, failWriteOn = failWriteOn, truncateReadback = truncateReadback)
        val localUni = fileUniFile(localDir, storageBaseUni, failWriteOn, truncateReadback)
        val storageManager = mockk<StorageManager> {
            every { getBaseDirectory() } returns storageBaseUni
            every { getLocalSourceDirectory() } returns localUni
        }
        val fileSystem = LocalSourceFileSystem(storageManager)
        val context = mockk<Context>(relaxed = true)
        return LocalSource(
            context = context,
            fileSystem = fileSystem,
            coverManager = LocalCoverManager(context, fileSystem),
            maxMetadataBytes = maxMetadataBytes,
            jsonProvider = { testJson },
            xmlProvider = { testXml },
            comicInfoParser = comicInfoParser,
            archiveComicInfoReader = archiveComicInfoReader,
        )
    }

    private fun manga(folderName: String): SManga = SManga.create().apply {
        url = folderName
        title = folderName
    }

    private fun validComicInfo(series: String) = ComicInfo(
        title = ComicInfo.Title(series),
        series = ComicInfo.Series(series),
        number = null,
        summary = null,
        writer = null,
        penciller = null,
        inker = null,
        colorist = null,
        letterer = null,
        coverArtist = null,
        translator = null,
        genre = null,
        tags = null,
        web = null,
        publishingStatus = null,
        categories = null,
        source = null,
    )

    private fun fileUniFile(
        file: File,
        parent: UniFile? = null,
        failWriteOn: ((File) -> Boolean)? = null,
        truncateReadback: Boolean = false,
    ): UniFile {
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
            every { delete() } answers { file.delete() }
            every { openInputStream() } answers {
                if (truncateReadback && file.name == "ComicInfo.xml") {
                    ByteArrayInputStream(file.readBytes().copyOf(5))
                } else {
                    file.inputStream()
                }
            }
            every { openOutputStream() } answers {
                if (failWriteOn?.invoke(file) == true) {
                    FailingOutputStream(file)
                } else {
                    file.outputStream()
                }
            }
            every { listFiles() } answers {
                file.listFiles()?.map { fileUniFile(it, this@mockk, failWriteOn, truncateReadback) }?.toTypedArray()
            }
            every { findFile(any()) } answers {
                val child = File(file, firstArg<String>())
                if (child.exists()) fileUniFile(child, this@mockk, failWriteOn, truncateReadback) else null
            }
            every { createFile(any()) } answers {
                val child = File(file, firstArg<String>())
                if (child.exists() || child.createNewFile()) {
                    fileUniFile(child, this@mockk, failWriteOn, truncateReadback)
                } else {
                    null
                }
            }
        }
    }

    private class FailingOutputStream(file: File) : OutputStream() {
        private val delegate = file.outputStream()

        override fun write(b: Int) {
            delegate.write(b)
            throw IOException("Simulated write failure")
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len > 0) {
                delegate.write(b, off, minOf(len, 4))
            }
            throw IOException("Simulated write failure")
        }

        override fun close() {
            delegate.close()
        }
    }

    private class CountingInputStream(private val data: ByteArray) : InputStream() {
        var bytesRead: Int = 0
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
    }
}
