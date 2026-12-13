package mihon.core.archive

import android.content.Context
import android.graphics.Bitmap
import coil3.Extras
import coil3.decode.ImageSource
import coil3.request.Options
import coil3.size.Scale
import coil3.size.Size
import eu.kanade.tachiyomi.data.coil.TachiyomiImageDecoder
import eu.kanade.tachiyomi.data.download.DownloadedChapterContent
import eu.kanade.tachiyomi.ui.reader.loader.EpubPageLoader
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okio.Buffer
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class ArchiveReaderSecurityTest {

    @Test
    fun `findFileEntry skips non-file entries with matching names and enforces entry cap`() {
        val entries = listOf(
            ArchiveEntry("001.png", isFile = false),
            ArchiveEntry("001.png", isFile = true),
            ArchiveEntry("002.png", isFile = true),
        )
        var index = 0
        val found = ArchiveReader.findFileEntry(
            nextEntry = { entries.getOrNull(index++) },
            entryName = "001.png",
            maxEntries = 10,
        )
        found?.isFile shouldBe true
        index shouldBe 2

        val onlyNonFile = listOf(ArchiveEntry("001.png", isFile = false))
        var idx2 = 0
        ArchiveReader.findFileEntry(
            nextEntry = { onlyNonFile.getOrNull(idx2++) },
            entryName = "001.png",
            maxEntries = 10,
        ) shouldBe null

        var idx3 = 0
        shouldThrow<IOException> {
            ArchiveReader.findFileEntry(
                nextEntry = { entries.getOrNull(idx3++) },
                entryName = "002.png",
                maxEntries = 2,
            )
        }
    }

    @Test
    fun `boundedEntriesSequence enforces MAX_ARCHIVE_ENTRIES default and custom entry limits`() {
        ArchiveReader.MAX_ARCHIVE_ENTRIES shouldBe 50_000

        var produced = 0
        val seq = ArchiveReader.boundedEntriesSequence(
            nextEntry = { ArchiveEntry("entry-${++produced}.png", isFile = true) },
            maxEntries = 3,
        )
        shouldThrow<IOException> {
            seq.toList()
        }
        produced shouldBe 4
    }

    @Test
    fun `DownloadedChapterContent inspects archive in single linear pass without getInputStream`() {
        val zipBytes = buildZip(
            listOf(
                ZipFixture(".yakuyomi/001.orig.png", bytes = PNG_HEADER),
                ZipFixture("notes.txt", bytes = "not-an-image".toByteArray()),
                ZipFixture("001", bytes = PNG_HEADER + byteArrayOf(1, 2, 3)),
            ),
        )
        val fake = fakeZipArchiveReader(zipBytes)
        val inspector = DownloadedChapterContent(mockk<Context>(relaxed = true))

        val result = inspector.inspectArchiveReader(fake.reader) { stream ->
            val header = ByteArray(PNG_HEADER.size)
            val count = stream.read(header)
            count == PNG_HEADER.size && header.contentEquals(PNG_HEADER)
        }

        result.hasPage shouldBe true
        result.hasRecoveryMaterial shouldBe true
        fake.forEachEntryCalls shouldBe 1
        fake.getInputStreamCalls shouldBe 0
    }

    @Test
    fun `EpubReader extracts spine images in a single pass preserving spine order`() {
        val opf = """
            <package>
              <manifest>
                <item id="p1" href="text/p1.xhtml" media-type="application/xhtml+xml"/>
                <item id="p2" href="text/p2.xhtml" media-type="application/xhtml+xml"/>
              </manifest>
              <spine>
                <itemref idref="p1"/>
                <itemref idref="p2"/>
              </spine>
            </package>
        """.trimIndent()
        val p1 = """<html><body><img src="../img/001.png"/></body></html>"""
        val p2 = """<html><body><img src="../img/002.png"/></body></html>"""
        // Store p2 before p1 and place a non-file entry with p1's exact name ahead of the file entry.
        val entries = listOf(
            ArchiveFixture(
                "META-INF/container.xml",
                bytes = """<container><rootfile full-path="OEBPS/content.opf"/></container>""".toByteArray(),
            ),
            ArchiveFixture("OEBPS/content.opf", bytes = opf.toByteArray()),
            ArchiveFixture("OEBPS/text/p2.xhtml", bytes = p2.toByteArray()),
            ArchiveFixture("OEBPS/text/p1.xhtml", bytes = byteArrayOf(), isFile = false),
            ArchiveFixture("OEBPS/text/p1.xhtml", bytes = p1.toByteArray()),
        )
        val fake = fakeEntryArchiveReader(entries)
        val epub = EpubReader(fake.reader)

        val images = epub.getImagesFromPages()
        images shouldBe listOf("OEBPS/img/001.png", "OEBPS/img/002.png")
        fake.forEachEntryCalls shouldBe 1
        // getInputStream is only used for separator probe, container.xml, and content.opf (never spine XHTML).
        fake.requestedStreams.none { it.endsWith(".xhtml") } shouldBe true
    }

    @Test
    fun `EpubPageLoader throws IOException instead of NPE for missing EPUB image entries`() = runTest {
        val epubReader = mockk<EpubReader> {
            every { getImagesFromPages() } returns listOf("OEBPS/img/missing.png")
            every { getInputStream("OEBPS/img/missing.png") } returns null
        }
        val loader = EpubPageLoader(epubReader)
        val pages = loader.getPages()
        pages.size shouldBe 1

        shouldThrow<IOException> {
            pages.single().stream!!.invoke()
        }
    }

    @Test
    fun `TachiyomiImageDecoder recycles native decoder on invalid bounds, decode error, and null bitmap`() = runTest {
        val options = mockk<Options> {
            every { extras } returns Extras.EMPTY
            every { size } returns Size.ORIGINAL
            every { scale } returns Scale.FIT
        }

        fun newSource(): ImageSource = mockk {
            every { sourceOrNull() } returns Buffer().writeUtf8("fake-image")
        }

        // 1. Invalid dimensions (width <= 0) must still recycle.
        var recycledInvalidBounds = 0
        val invalidBoundsDecoder = TachiyomiImageDecoder(newSource(), options) { _, _, _ ->
            object : TachiyomiImageDecoder.DecoderHandle {
                override val width: Int = 0
                override val height: Int = 100
                override fun decode(sampleSize: Int): Bitmap? = error("should not decode")
                override fun recycle() {
                    recycledInvalidBounds++
                }
            }
        }
        shouldThrow<IllegalStateException> { invalidBoundsDecoder.decode() }
        recycledInvalidBounds shouldBe 1

        // 2. Exception thrown during decode() must still recycle.
        var recycledDecodeThrow = 0
        val throwingDecoder = TachiyomiImageDecoder(newSource(), options) { _, _, _ ->
            object : TachiyomiImageDecoder.DecoderHandle {
                override val width: Int = 100
                override val height: Int = 100
                override fun decode(sampleSize: Int): Bitmap? = throw IOException("corrupt frame")
                override fun recycle() {
                    recycledDecodeThrow++
                }
            }
        }
        shouldThrow<IOException> { throwingDecoder.decode() }
        recycledDecodeThrow shouldBe 1

        // 3. Null bitmap returned by decode() must still recycle and throw IllegalStateException.
        var recycledNullBitmap = 0
        val nullBitmapDecoder = TachiyomiImageDecoder(newSource(), options) { _, _, _ ->
            object : TachiyomiImageDecoder.DecoderHandle {
                override val width: Int = 100
                override val height: Int = 100
                override fun decode(sampleSize: Int): Bitmap? = null
                override fun recycle() {
                    recycledNullBitmap++
                }
            }
        }
        shouldThrow<IllegalStateException> { nullBitmapDecoder.decode() }
        recycledNullBitmap shouldBe 1
    }

    private data class ArchiveFixture(
        val name: String,
        val bytes: ByteArray,
        val isFile: Boolean = true,
    )

    private data class ZipFixture(
        val name: String,
        val bytes: ByteArray,
        val isDir: Boolean = false,
    )

    private class FakeZipArchiveReader(
        val reader: ArchiveReader,
        val requestedStreams: MutableList<String>,
        private val forEachCalls: () -> Int,
    ) {
        val getInputStreamCalls: Int get() = requestedStreams.size
        val forEachEntryCalls: Int get() = forEachCalls()
    }

    private fun fakeEntryArchiveReader(entries: List<ArchiveFixture>): FakeZipArchiveReader {
        val requestedStreams = mutableListOf<String>()
        var forEachCount = 0
        val reader = mockk<ArchiveReader>(relaxed = true)
        fun runScan(maxEntries: Int, action: (ArchiveEntry, () -> InputStream) -> Unit) {
            forEachCount++
            var index = -1
            var currentBytes = byteArrayOf()
            var offset = 0
            val stream = object : InputStream() {
                override fun read(): Int {
                    if (offset >= currentBytes.size) return -1
                    return currentBytes[offset++].toInt() and 0xff
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (offset >= currentBytes.size) return -1
                    val count = minOf(len, currentBytes.size - offset)
                    currentBytes.copyInto(b, off, offset, offset + count)
                    offset += count
                    return count
                }
            }
            ArchiveReader.scanEntries(
                nextEntry = {
                    val fixture = entries.getOrNull(++index) ?: return@scanEntries null
                    currentBytes = fixture.bytes
                    offset = 0
                    ArchiveEntry(fixture.name, fixture.isFile)
                },
                currentStream = stream,
                maxEntries = maxEntries,
                action = action,
            )
        }
        every { reader.forEachEntry(any<Int>(), any()) } answers {
            runScan(firstArg(), secondArg())
        }
        every { reader.forEachEntry(any()) } answers {
            runScan(ArchiveReader.MAX_ENTRIES, firstArg())
        }
        every { reader.getInputStream(any()) } answers {
            val target = firstArg<String>()
            requestedStreams += target
            entries.firstOrNull { it.isFile && it.name == target }?.bytes?.let(::ByteArrayInputStream)
        }
        return FakeZipArchiveReader(reader, requestedStreams) { forEachCount }
    }

    private fun fakeZipArchiveReader(zipBytes: ByteArray): FakeZipArchiveReader {
        val requestedStreams = mutableListOf<String>()
        var forEachCount = 0
        val reader = mockk<ArchiveReader>(relaxed = true)
        every { reader.forEachEntry(any<Int>(), any()) } answers {
            forEachCount++
            val maxEntries = firstArg<Int>()
            val action = secondArg<(ArchiveEntry, () -> InputStream) -> Unit>()
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
                ArchiveReader.scanEntries(
                    nextEntry = { zip.nextEntry?.let { ArchiveEntry(it.name, !it.isDirectory) } },
                    currentStream = zip,
                    maxEntries = maxEntries,
                    action = action,
                )
            }
        }
        every { reader.forEachEntry(any()) } answers {
            forEachCount++
            val action = firstArg<(ArchiveEntry, () -> InputStream) -> Unit>()
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
                ArchiveReader.scanEntries(
                    nextEntry = { zip.nextEntry?.let { ArchiveEntry(it.name, !it.isDirectory) } },
                    currentStream = zip,
                    maxEntries = ArchiveReader.MAX_ENTRIES,
                    action = action,
                )
            }
        }
        every { reader.getInputStream(any()) } answers {
            val target = firstArg<String>()
            requestedStreams += target
            readZipFileEntry(zipBytes, target)?.let(::ByteArrayInputStream)
        }
        return FakeZipArchiveReader(reader, requestedStreams) { forEachCount }
    }

    private fun buildZip(entries: List<ZipFixture>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for (fixture in entries) {
                val entryName = if (fixture.isDir && !fixture.name.endsWith("/")) {
                    "${fixture.name}/"
                } else {
                    fixture.name
                }
                zip.putNextEntry(ZipEntry(entryName))
                if (!fixture.isDir) {
                    zip.write(fixture.bytes)
                }
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun readZipFileEntry(zipBytes: ByteArray, entryName: String): ByteArray? {
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: return null
                if (!entry.isDirectory && entry.name == entryName) {
                    return zip.readBytes()
                }
            }
        }
    }

    private companion object {
        val PNG_HEADER = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    }
}
