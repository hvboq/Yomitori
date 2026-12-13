package mihon.core.archive

import eu.kanade.tachiyomi.ui.reader.loader.ArchivePageLoader
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import tachiyomi.source.local.LocalSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class ArchiveAndEpubBoundsTest {

    @Test
    fun `normal epub preserves declared cover body images and percent-encoded hrefs within bounds`() {
        val packageDir = "Book %20"
        val packagePath = "$packageDir/volume 1.opf"
        val packageXml = """
            <package>
              <manifest>
                <item id="cover" href="images/cover%200%20%230+c.png" media-type="image/png" properties="cover-image"/>
                <item id="p1" href="text/page%201.xhtml" media-type="application/xhtml+xml"/>
                <item id="p2" href="text/page%202.xhtml" media-type="application/xhtml+xml"/>
              </manifest>
              <spine>
                <itemref idref="p1"/>
                <itemref idref="p2"/>
              </spine>
            </package>
        """.trimIndent()
        val page1 = """<html><body><img src="../img/%ED%95%9C+2%20%23.png#view"/></body></html>"""
        val page2 = """
            <html><body>
              <svg xmlns="http://www.w3.org/2000/svg"><image href="../img/page%202.png"/></svg>
            </body></html>
        """.trimIndent()
        val entries = mapOf(
            "META-INF/container.xml" to
                """<container><rootfile full-path="Book%20%2520/volume%201.opf"/></container>""",
            packagePath to packageXml,
            "$packageDir/text/page 1.xhtml" to page1,
            "$packageDir/text/page 2.xhtml" to page2,
            "$packageDir/images/cover 0 #0+c.png" to "cover-bytes",
        )
        val epub = fakeEpubReader(
            entries = entries,
            maxContainerBytes = entries.getValue("META-INF/container.xml").toByteArray().size,
            maxPackageBytes = packageXml.toByteArray().size,
            maxXhtmlBytes = maxOf(page1.toByteArray().size, page2.toByteArray().size),
            maxTotalXhtmlBytes = (page1.toByteArray().size + page2.toByteArray().size).toLong(),
            maxSpineItems = 2,
        )

        epub.getPackageHref() shouldBe packagePath
        epub.getCoverImagePath { it == "$packageDir/images/cover 0 #0+c.png" } shouldBe
            "$packageDir/images/cover 0 #0+c.png"
        epub.getImagesFromPages() shouldBe listOf(
            "$packageDir/img/한+2 #.png",
            "$packageDir/img/page 2.png",
        )
    }

    @Test
    fun `container with a prefix finds its own rootfile`() {
        val container = """
            <c:container xmlns:c="urn:oasis:names:tc:opendocument:xmlns:container" xmlns:ext="urn:notes">
              <ext:rootfiles><ext:rootfile full-path="unused.opf"/></ext:rootfiles>
              <c:rootfiles><ext:rootfile full-path="other.opf"/><c:rootfile full-path="Book/part%201.opf"/></c:rootfiles>
            </c:container>
        """.trimIndent()
        fakeEpubReader(mapOf("META-INF/container.xml" to container)).getPackageHref() shouldBe "Book/part 1.opf"
    }

    @Test
    fun `qualified package items use the declared cover legacy cover and spine order`() {
        val opf = """
            <p:package xmlns:p="http://www.idpf.org/2007/opf" xmlns:x="urn:extension">
              <x:manifest><x:item id="bad" properties="cover-image" href="wrong.png" media-type="image/png"/></x:manifest>
              <p:metadata><p:meta name="cover" content="legacy"/></p:metadata>
              <p:manifest>
                <x:item id="x" properties="cover-image" href="unused.png" media-type="image/png"/>
                <p:item id="b" href="b.xhtml" media-type="application/xhtml+xml"/>
                <p:item id="cover" href="cover.png" properties="cover-image" media-type="image/png"/>
                <p:item id="legacy" href="legacy.png" media-type="image/png"/>
                <p:item id="a" href="a.xhtml" media-type="application/xhtml+xml"/>
                <x:item id="a" href="unrelated.xhtml" media-type="application/xhtml+xml"/>
              </p:manifest>
              <x:spine><x:itemref idref="b"/></x:spine>
              <p:spine><x:itemref idref="b"/><p:itemref idref="a"/><p:itemref idref="b"/></p:spine>
            </p:package>
        """.trimIndent()
        val epub = fakeEpubReader(
            mapOf(
                "OEBPS/content.opf" to opf,
                "OEBPS/a.xhtml" to """<html><body><img src="one.png"/></body></html>""",
                "OEBPS/b.xhtml" to """<html><body><img src="two.png"/></body></html>""",
            ),
        )
        epub.getImagesFromPages() shouldBe listOf("OEBPS/one.png", "OEBPS/two.png")
        epub.getCoverImagePath { true } shouldBe "OEBPS/cover.png"
        epub.getCoverImagePath { it != "OEBPS/cover.png" } shouldBe "OEBPS/legacy.png"
        epub.getCoverImagePath { it.endsWith("one.png") } shouldBe "OEBPS/one.png"
    }

    @Test
    fun `XHTML page images use the element and link namespaces in document order`() {
        val page = """
            <h:html xmlns:h="http://www.w3.org/1999/xhtml" xmlns:s="http://www.w3.org/2000/svg"
                    xmlns:link="http://www.w3.org/1999/xlink">
              <h:body>
                <img xmlns="urn:other" src="wrong.png"/>
                <img src="missing-namespace.png"/>
                <h:img src="first%20page.png"/>
                <s:svg><s:g>
                  <s:image link:href="second.png"/>
                  <s:image href="third.png" link:href="old.png"/>
                  <s:image href="#part" link:href="unused.png"/>
                  <s:image xmlns:xlink="urn:other" xlink:href="unrelated.png"/>
                </s:g></s:svg>
                <img xmlns="http://www.w3.org/1999/xhtml" src="last.png"/>
              </h:body>
            </h:html>
        """.trimIndent()
        val reader = singlePageEpub(page)
        reader.getImagesFromPages() shouldBe
            listOf("OEBPS/first page.png", "OEBPS/second.png", "OEBPS/third.png", "OEBPS/last.png")
        reader.getCoverImagePath { true } shouldBe "OEBPS/first page.png"
    }

    @Test
    fun `an image without a namespace belongs only to a legacy XHTML document`() {
        val qualified = """<h:html xmlns:h="http://www.w3.org/1999/xhtml">
            <h:body><img src="foreign.png"/></h:body></h:html>"""
        val mixed = """<html><body><img src="legacy.png"/>
            <s:svg xmlns:s="http://www.w3.org/2000/svg"><s:image href="graphic.png"/></s:svg></body></html>"""
        singlePageEpub(qualified).getImagesFromPages() shouldBe emptyList<String>()
        singlePageEpub(mixed).getImagesFromPages() shouldBe listOf("OEBPS/legacy.png", "OEBPS/graphic.png")
    }

    @Test
    fun `legacy HTML image aliases and inline SVG without declarations remain readable`() {
        for (namespace in listOf("", " xmlns=\"http://www.w3.org/1999/xhtml\"")) {
            val page = """<html$namespace><body><IMG SRC="one.png"><image src="two.png"/>
                <svg><image xlink:href="three.png"/></svg></body></html>"""
            val reader = singlePageEpub(page)
            reader.getImagesFromPages() shouldBe listOf("OEBPS/one.png", "OEBPS/two.png", "OEBPS/three.png")
        }
    }

    @Test
    fun `mixed SVG and XHTML spine reads visible raster references in order inside a shared byte budget`() {
        val opf = """
            <package><manifest>
              <item id="later" href="last.xhtml" media-type="application/xhtml+xml"/>
              <item id="first" href="pages/first%20page.xml" media-type="image/svg+xml"/>
            </manifest><spine><itemref idref="first"/><itemref idref="later"/></spine></package>
        """.trimIndent()
        val svg = """
            <s:svg xmlns:s="http://www.w3.org/2000/svg" xmlns:link="http://www.w3.org/1999/xlink">
              <s:defs><s:image href="unused.png"/></s:defs>
              <s:metadata><image xmlns="urn:other" href="unrelated.png"/></s:metadata>
              <s:image href="data:image/png;base64,AA=="/>
              <s:image href="//example.invalid/remote.png"/>
              <s:g><s:image link:href="../one%20image.png"/></s:g>
            </s:svg>
        """.trimIndent()
        val html = """<html><body><img src="two.jpg"/></body></html>"""
        val entries = mapOf(
            "OEBPS/content.opf" to opf,
            "OEBPS/last.xhtml" to html,
            "OEBPS/pages/first page.xml" to svg,
        )
        val total = (html.toByteArray().size + svg.toByteArray().size).toLong()
        val reader = fakeEpubReader(entries, maxTotalXhtmlBytes = total)
        reader.getImagesFromPages() shouldBe listOf("OEBPS/one image.png", "OEBPS/two.jpg")
        reader.getCoverImagePath { true } shouldBe "OEBPS/one image.png"
        shouldThrow<IOException> { fakeEpubReader(entries, maxTotalXhtmlBytes = total - 1).getImagesFromPages() }
        shouldThrow<IOException> {
            fakeEpubReader(entries, maxXhtmlBytes = svg.toByteArray().size - 1).getImagesFromPages()
        }
    }

    @Test
    fun `standalone SVG uses expand at each placement in reading order`() {
        val opf = """
            <package><manifest><item id="p" href="page.svg" media-type="image/svg+xml"/></manifest>
              <spine><itemref idref="p"/></spine></package>
        """.trimIndent()
        val svg = """
            <s:svg xmlns:s="http://www.w3.org/2000/svg" xmlns:l="http://www.w3.org/1999/xlink">
              <s:use href="#sheet" l:href="#unused"/><s:image href="middle.png"/>
              <s:defs>
                <s:image id="unused" href="wrong.png"/>
                <s:symbol id="sheet"><s:g><s:use l:href="#p%C3%A9n"/></s:g></s:symbol>
                <s:image id="pén" href="ink.png"/>
              </s:defs>
              <s:use href="#missing"/><s:use href="other.svg#unused"/><s:use l:href="#sheet"/>
            </s:svg>
        """.trimIndent()
        val reader = fakeEpubReader(mapOf("OEBPS/content.opf" to opf, "OEBPS/page.svg" to svg))
        reader.getImagesFromPages() shouldBe listOf("OEBPS/ink.png", "OEBPS/middle.png", "OEBPS/ink.png")
        reader.getCoverImagePath { true } shouldBe "OEBPS/ink.png"
    }

    @Test
    fun `inline SVG skips unused definitions and preserves the surrounding XHTML order`() {
        val page = """
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:s="http://www.w3.org/2000/svg"><body>
              <img src="first.png"/>
              <s:svg><s:defs>
                <s:image id="unused" href="wrong.png"/>
                <s:g id="loop"><s:use href="#loop"/></s:g>
                <s:image id="shown" href="middle.png"/>
              </s:defs><s:metadata><s:image href="metadata.png"/></s:metadata>
              <s:use href="#loop"/><s:use href="#shown"/></s:svg>
              <img src="last.png"/>
            </body></html>
        """.trimIndent()
        singlePageEpub(page).getImagesFromPages() shouldBe
            listOf("OEBPS/first.png", "OEBPS/middle.png", "OEBPS/last.png")
    }

    @Test
    fun `expanded SVG references respect individual and cumulative limits`() {
        val layer = """<image href="illustrations/volume-one/front-matter/painted-panel.png"/>"""
        val placements = """<use href="#spread"/>""".repeat(12)
        val page = """<svg xmlns="http://www.w3.org/2000/svg"><defs><g id="spread">
            $layer$layer$layer</g></defs>$placements</svg>"""
        fun book(count: Int, perPage: Int, total: Long): EpubReader {
            val manifest = (1..count).joinToString("") {
                """<item id="p$it" href="$it.svg" media-type="image/svg+xml"/>"""
            }
            val spine = (1..count).joinToString("") { """<itemref idref="p$it"/>""" }
            val opf = "<package><manifest>$manifest</manifest><spine>$spine</spine></package>"
            val entries = (1..count).associate { "OEBPS/$it.svg" to page } + ("OEBPS/content.opf" to opf)
            return fakeEpubReader(entries, maxXhtmlBytes = perPage, maxTotalXhtmlBytes = total)
        }
        book(1, perPage = 2500, total = 2500).getImagesFromPages().size shouldBe 36
        shouldThrow<IOException> { book(1, perPage = page.length, total = 2500).getImagesFromPages() }
            .message shouldBe "EPUB SVG reference expansion exceeds page limit"
        shouldThrow<IOException> { book(2, perPage = 2500, total = 2500).getImagesFromPages() }
            .message shouldBe "EPUB SVG reference expansion exceeds book limit"
    }

    @Test
    fun `inline SVG preserves XHTML images inside a placed foreign object`() {
        val page = """
            <html xmlns="http://www.w3.org/1999/xhtml" xmlns:s="http://www.w3.org/2000/svg"><body>
              <s:svg><s:defs><s:g id="frame"><s:foreignObject>
                <div><img src="embedded.png"/></div>
              </s:foreignObject></s:g></s:defs></s:svg>
              <img src="first.png"/><s:svg><s:switch><s:g><s:use href="#frame"/></s:g></s:switch></s:svg>
            </body></html>
        """.trimIndent()
        singlePageEpub(page).getImagesFromPages() shouldBe listOf("OEBPS/first.png", "OEBPS/embedded.png")
    }

    @Test
    fun `foreign spine items resolve to the first supported fallback in reading order`() {
        val opf = """
            <package><manifest>
              <item id="last" href="last.xhtml" media-type="application/xhtml+xml"/>
              <item id="data" href="data.csv" media-type="text/csv" fallback="plain"/>
              <item id="alias" href="other.csv" media-type="text/csv" fallback="plain"/>
              <item id="plain" href="notes.txt" media-type="text/plain" fallback="first"/>
              <item id="first" href="pages/front%20page.svg" media-type="image/svg+xml" fallback="last"/>
              <item id="bad" href="missing.txt" media-type="text/plain" fallback="unknown"/>
              <item id="a" href="a.txt" media-type="text/plain" fallback="b"/>
              <item id="b" href="b.txt" media-type="text/plain" fallback="a"/>
              <item id="self" href="self.txt" media-type="text/plain" fallback="self"/>
              <item id="body" href="body.txt" media-type="text/plain" fallback="last"/>
            </manifest><spine>
              <itemref idref="a"/><itemref idref="bad"/><itemref idref="data"/><itemref idref="b"/>
              <itemref idref="alias"/><itemref idref="self"/><itemref idref="body"/><itemref idref="last"/>
            </spine></package>
        """.trimIndent()
        val first = """<svg xmlns="http://www.w3.org/2000/svg"><image href="../first.png"/></svg>"""
        val last = """<html><body><img src="second.png"/></body></html>"""
        val entries = mapOf(
            "OEBPS/content.opf" to opf,
            "OEBPS/pages/front page.svg" to first,
            "OEBPS/last.xhtml" to last,
        )
        val budget = (first.toByteArray().size + last.toByteArray().size).toLong()
        val epub = fakeEpubReader(entries, maxTotalXhtmlBytes = budget)
        epub.getImagesFromPages() shouldBe listOf("OEBPS/first.png", "OEBPS/second.png")
        epub.getCoverImagePath { true } shouldBe "OEBPS/first.png"
        shouldThrow<IOException> { fakeEpubReader(entries, maxTotalXhtmlBytes = budget - 1).getImagesFromPages() }
        shouldThrow<IOException> { fakeEpubReader(entries, maxSpineItems = 7).getImagesFromPages() }
    }

    @Test
    fun `a supported spine media type takes precedence over its fallback regardless of case`() {
        val opf = """
            <package><manifest>
              <item id="svg" href="page.xml" media-type="IMAGE/SVG+XML; charset=utf-8" fallback="backup"/>
              <item id="backup" href="unused.xhtml" media-type="application/xhtml+xml"/>
            </manifest><spine><itemref idref="svg"/></spine></package>
        """.trimIndent()
        val svg = """<svg xmlns="http://www.w3.org/2000/svg">
            <defs><image href="definition.png"/></defs><image href="page.png"/></svg>"""
        val epub = fakeEpubReader(mapOf("OEBPS/content.opf" to opf, "OEBPS/page.xml" to svg))
        epub.getImagesFromPages() shouldBe listOf("OEBPS/page.png")
    }

    @Test
    fun `epub rejects oversized container opf single xhtml and cumulative xhtml budget early`() {
        // 1. Oversized container.xml stops reading early.
        val oversizedContainer = CountingInputStream(ByteArray(4096) { 'a'.code.toByte() })
        val containerEpub = fakeStreamEpubReader(
            streams = mapOf("META-INF/container.xml" to { oversizedContainer }),
            maxContainerBytes = 64,
        )
        shouldThrow<IOException> { containerEpub.getPackageHref() }
        oversizedContainer.bytesRead shouldBeLessThanOrEqual 65

        // 2. Oversized content.opf stops reading early.
        val oversizedOpf = CountingInputStream(ByteArray(4096) { 'b'.code.toByte() })
        val opfEpub = fakeStreamEpubReader(
            streams = mapOf(
                "META-INF/container.xml" to {
                    """<container><rootfile full-path="OEBPS/content.opf"/></container>""".toByteArray().inputStream()
                },
                "OEBPS/content.opf" to { oversizedOpf },
            ),
            maxPackageBytes = 128,
        )
        shouldThrow<IOException> { opfEpub.getImagesFromPages() }
        oversizedOpf.bytesRead shouldBeLessThanOrEqual 129

        // 3. Oversized single XHTML stops reading early.
        val singleOpf = """
            <package>
              <manifest><item id="p1" href="p1.xhtml" media-type="application/xhtml+xml"/></manifest>
              <spine><itemref idref="p1"/></spine>
            </package>
        """.trimIndent()
        val oversizedPage = CountingInputStream(ByteArray(4096) { 'c'.code.toByte() })
        val singlePageEpub = fakeStreamEpubReader(
            streams = mapOf(
                "OEBPS/content.opf" to { singleOpf.toByteArray().inputStream() },
                "OEBPS/p1.xhtml" to { oversizedPage },
            ),
            maxXhtmlBytes = 64,
            maxTotalXhtmlBytes = 1024L,
        )
        shouldThrow<IOException> { singlePageEpub.getImagesFromPages() }
        oversizedPage.bytesRead shouldBeLessThanOrEqual 65

        // 4. Cumulative XHTML budget stops on the page that crosses maxTotalXhtmlBytes.
        val twoPageOpf = """
            <package>
              <manifest>
                <item id="p1" href="p1.xhtml" media-type="application/xhtml+xml"/>
                <item id="p2" href="p2.xhtml" media-type="application/xhtml+xml"/>
              </manifest>
              <spine>
                <itemref idref="p1"/>
                <itemref idref="p2"/>
              </spine>
            </package>
        """.trimIndent()
        val page1Bytes = """<html><body><img src="001.png"/>${" ".repeat(48)}</body></html>""".toByteArray()
        val page2Stream = CountingInputStream(ByteArray(120) { 'd'.code.toByte() })
        val cumulativeBudget = (page1Bytes.size + 20).toLong()
        val cumulativeEpub = fakeStreamEpubReader(
            streams = mapOf(
                "OEBPS/content.opf" to { twoPageOpf.toByteArray().inputStream() },
                "OEBPS/p1.xhtml" to { page1Bytes.inputStream() },
                "OEBPS/p2.xhtml" to { page2Stream },
            ),
            maxXhtmlBytes = 256,
            maxTotalXhtmlBytes = cumulativeBudget,
        )
        shouldThrow<IOException> { cumulativeEpub.getImagesFromPages() }
        page2Stream.bytesRead shouldBeLessThanOrEqual 21
    }

    @Test
    fun `epub deduplicates duplicate spine paths and rejects excessive spine item counts`() {
        val dupOpf = """
            <package>
              <manifest>
                <item id="p1" href="text/page%201.xhtml" media-type="application/xhtml+xml"/>
                <item id="p1_alias" href="text/./page 1.xhtml" media-type="application/xhtml+xml"/>
                <item id="p2" href="text/page%202.xhtml" media-type="application/xhtml+xml"/>
              </manifest>
              <spine>
                <itemref idref="p1"/>
                <itemref idref="p1"/>
                <itemref idref="p1_alias"/>
                <itemref idref="p2"/>
              </spine>
            </package>
        """.trimIndent()
        val openCounts = mutableMapOf<String, Int>()
        val entries = mapOf(
            "OEBPS/content.opf" to dupOpf,
            "OEBPS/text/page 1.xhtml" to """<html><body><img src="../img/001.png"/></body></html>""",
            "OEBPS/text/page 2.xhtml" to """<html><body><img src="../img/002.png"/></body></html>""",
        )
        val reader = mockk<ArchiveReader>(relaxed = true)
        every { reader.getInputStream(any()) } answers {
            val name = firstArg<String>()
            openCounts[name] = (openCounts[name] ?: 0) + 1
            entries[name]?.toByteArray()?.inputStream()
        }
        val epub = EpubReader(reader, maxSpineItems = 4)

        epub.getImagesFromPages() shouldBe listOf("OEBPS/img/001.png", "OEBPS/img/002.png")
        openCounts["OEBPS/text/page 1.xhtml"] shouldBe 1
        openCounts["OEBPS/text/page 2.xhtml"] shouldBe 1

        // Spine exceeding maxSpineItems fails before opening any XHTML page.
        val pageOpens = mutableListOf<String>()
        val cappedReader = mockk<ArchiveReader>(relaxed = true)
        every { cappedReader.getInputStream(any()) } answers {
            val name = firstArg<String>()
            if (name.endsWith(".xhtml")) pageOpens.add(name)
            entries[name]?.toByteArray()?.inputStream()
        }
        val cappedEpub = EpubReader(cappedReader, maxSpineItems = 3)
        shouldThrow<IOException> { cappedEpub.getImagesFromPages() }
        shouldThrow<IOException> { cappedEpub.getCoverImagePath { true } }
        pageOpens shouldBe emptyList()
    }

    @Test
    fun `archive page loader and local cover scan normal cbz in a single pass without reopening entries`(): Unit =
        runBlocking {
            val zipBytes = buildZip(
                listOf(
                    ZipFixture("dir/", isDir = true, bytes = byteArrayOf()),
                    ZipFixture(".yakuyomi/000.orig.png", bytes = PNG_HEADER),
                    ZipFixture("002.jpg", bytes = byteArrayOf(1, 2, 3)),
                    ZipFixture("001", bytes = PNG_HEADER + byteArrayOf(9, 8, 7)),
                    ZipFixture("notes.txt", bytes = "plain text".toByteArray()),
                    ZipFixture("010.png", bytes = byteArrayOf(4, 5, 6)),
                ),
            )
            val fake = fakeZipArchiveReader(zipBytes)
            val loader = ArchivePageLoader(
                reader = fake.reader,
                maxEntries = 10,
                maxImageProbes = 4,
                isImageStream = ::hasPngMagic,
            )

            val pages = loader.getPages()
            pages.size shouldBe 3
            // Extensionless image detection ran in the single pass without reopening via getInputStream.
            fake.getInputStreamCalls shouldBe 0
            pages[0].stream!!.invoke().use { it.readBytes() } shouldBe (PNG_HEADER + byteArrayOf(9, 8, 7))
            pages[1].stream!!.invoke().use { it.readBytes() } shouldBe byteArrayOf(1, 2, 3)
            pages[2].stream!!.invoke().use { it.readBytes() } shouldBe byteArrayOf(4, 5, 6)

            val coverFake = fakeZipArchiveReader(zipBytes)
            val coverEntry = LocalSource.findArchiveCoverEntryName(
                reader = coverFake.reader,
                maxEntries = 10,
                maxImageProbes = 4,
                isImageStream = ::hasPngMagic,
            )
            coverEntry shouldBe "001"
            coverFake.getInputStreamCalls shouldBe 0
            Unit
        }

    @Test
    fun `archive single-pass scan enforces entry limit probe limit and stream lifetime`(): Unit = runBlocking {
        // 1. EntryBoundInputStream does not close the archive, forbids double-open, and invalidates after advance.
        val sampleZip = buildZip(
            listOf(
                ZipFixture("a", bytes = "first-entry".toByteArray()),
                ZipFixture("b", bytes = "second-entry".toByteArray()),
            ),
        )
        var retainedStream: InputStream? = null
        val observed = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(sampleZip)).use { zip ->
            ArchiveReader.scanEntries(
                nextEntry = { zip.nextEntry?.let { ArchiveEntry(it.name, !it.isDirectory) } },
                currentStream = zip,
                maxEntries = 10,
            ) { entry, openCurrentStream ->
                if (entry.name == "a") {
                    val first = openCurrentStream()
                    retainedStream = first
                    observed.add(readUpTo(first, 5).decodeToString())
                    // Closing the entry stream must not close the underlying archive stream.
                    first.close()
                    shouldThrow<IOException> { first.read() }
                    shouldThrow<IOException> { openCurrentStream() }
                } else {
                    shouldThrow<IOException> { retainedStream!!.read() }
                    openCurrentStream().use { observed.add(it.readBytes().decodeToString()) }
                }
            }
        }
        observed shouldBe listOf("first", "second-entry")

        // 2. Entry limit enforced by both ArchivePageLoader and LocalSource.findArchiveCoverEntryName.
        val manyEntriesZip = buildZip(
            (1..4).map { ZipFixture("00$it.png", bytes = byteArrayOf(it.toByte())) },
        )
        shouldThrow<IOException> {
            ArchivePageLoader(
                reader = fakeZipArchiveReader(manyEntriesZip).reader,
                maxEntries = 3,
                maxImageProbes = 10,
                isImageStream = ::hasPngMagic,
            ).getPages()
        }
        shouldThrow<IOException> {
            LocalSource.findArchiveCoverEntryName(
                reader = fakeZipArchiveReader(manyEntriesZip).reader,
                maxEntries = 3,
                maxImageProbes = 10,
                isImageStream = ::hasPngMagic,
            )
        }

        // 3. Image header probe limit enforced by both ArchivePageLoader and LocalSource.findArchiveCoverEntryName.
        val manyProbesZip = buildZip(
            (1..4).map { ZipFixture("a00$it", bytes = "not-an-image-$it".toByteArray()) },
        )
        var loaderProbes = 0
        shouldThrow<IOException> {
            ArchivePageLoader(
                reader = fakeZipArchiveReader(manyProbesZip).reader,
                maxEntries = 10,
                maxImageProbes = 2,
                isImageStream = { stream ->
                    loaderProbes++
                    hasPngMagic(stream)
                },
            ).getPages()
        }
        loaderProbes shouldBe 2

        var coverProbes = 0
        shouldThrow<IOException> {
            LocalSource.findArchiveCoverEntryName(
                reader = fakeZipArchiveReader(manyProbesZip).reader,
                maxEntries = 10,
                maxImageProbes = 2,
                isImageStream = { stream ->
                    coverProbes++
                    hasPngMagic(stream)
                },
            )
        }
        coverProbes shouldBe 2
        Unit
    }

    @Test
    fun `known mixed-case extensions preserve the single probe for an unknown extension`(): Unit = runBlocking {
        val extensions = listOf("JPG", "PNG", "wEbP", "AVIF", "JPEG", "GIF", "HEIF", "HEIC", "JXL")
        val known = extensions.mapIndexed { i, ext -> ZipFixture("page${9 - i}.$ext", bytes = PNG_HEADER) }
        val bytes = buildZip(known + ZipFixture("first.unknown", bytes = PNG_HEADER))
        var probes = 0
        val probe: (InputStream) -> Boolean = { stream ->
            probes++
            hasPngMagic(stream)
        }
        ArchivePageLoader(fakeZipArchiveReader(bytes).reader, maxImageProbes = 1, isImageStream = probe)
            .getPages().size shouldBe known.size + 1
        probes shouldBe 1
        LocalSource.findArchiveCoverEntryName(
            reader = fakeZipArchiveReader(bytes).reader,
            maxImageProbes = 1,
            isImageStream = probe,
        ) shouldBe "first.unknown"
        probes shouldBe 2
        Unit
    }

    private fun singlePageEpub(markup: String): EpubReader {
        val opf = """
            <package><manifest><item id="p" href="p.xhtml" media-type="application/xhtml+xml"/></manifest>
              <spine><itemref idref="p"/></spine></package>
        """.trimIndent()
        return fakeEpubReader(mapOf("OEBPS/content.opf" to opf, "OEBPS/p.xhtml" to markup))
    }

    private fun fakeEpubReader(
        entries: Map<String, String>,
        maxContainerBytes: Int = EpubReader.MAX_CONTAINER_BYTES,
        maxPackageBytes: Int = EpubReader.MAX_PACKAGE_BYTES,
        maxXhtmlBytes: Int = EpubReader.MAX_XHTML_BYTES,
        maxTotalXhtmlBytes: Long = EpubReader.MAX_TOTAL_XHTML_BYTES,
        maxSpineItems: Int = EpubReader.MAX_SPINE_ITEMS,
    ): EpubReader {
        return fakeStreamEpubReader(
            streams = entries.mapValues { (_, value) -> { value.toByteArray().inputStream() } },
            maxContainerBytes = maxContainerBytes,
            maxPackageBytes = maxPackageBytes,
            maxXhtmlBytes = maxXhtmlBytes,
            maxTotalXhtmlBytes = maxTotalXhtmlBytes,
            maxSpineItems = maxSpineItems,
        )
    }

    private fun fakeStreamEpubReader(
        streams: Map<String, () -> InputStream>,
        maxContainerBytes: Int = EpubReader.MAX_CONTAINER_BYTES,
        maxPackageBytes: Int = EpubReader.MAX_PACKAGE_BYTES,
        maxXhtmlBytes: Int = EpubReader.MAX_XHTML_BYTES,
        maxTotalXhtmlBytes: Long = EpubReader.MAX_TOTAL_XHTML_BYTES,
        maxSpineItems: Int = EpubReader.MAX_SPINE_ITEMS,
    ): EpubReader {
        val reader = mockk<ArchiveReader>(relaxed = true)
        every { reader.getInputStream(any()) } answers {
            streams[firstArg()]?.invoke()
        }
        return EpubReader(
            reader = reader,
            maxContainerBytes = maxContainerBytes,
            maxPackageBytes = maxPackageBytes,
            maxXhtmlBytes = maxXhtmlBytes,
            maxTotalXhtmlBytes = maxTotalXhtmlBytes,
            maxSpineItems = maxSpineItems,
        )
    }

    private data class ZipFixture(
        val name: String,
        val bytes: ByteArray,
        val isDir: Boolean = false,
    )

    private class FakeZipArchiveReader(
        val reader: ArchiveReader,
        private val getCalls: () -> Int,
    ) {
        val getInputStreamCalls: Int get() = getCalls()
    }

    private fun fakeZipArchiveReader(zipBytes: ByteArray): FakeZipArchiveReader {
        var calls = 0
        val reader = mockk<ArchiveReader>(relaxed = true)
        every { reader.forEachEntry(any(), any()) } answers {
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
        every { reader.getInputStream(any()) } answers {
            calls++
            val target = firstArg<String>()
            readZipEntry(zipBytes, target)?.let(::ByteArrayInputStream)
        }
        return FakeZipArchiveReader(reader) { calls }
    }

    private fun buildZip(entries: List<ZipFixture>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for (fixture in entries) {
                zip.putNextEntry(ZipEntry(fixture.name))
                if (!fixture.isDir) {
                    zip.write(fixture.bytes)
                }
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun readZipEntry(zipBytes: ByteArray, entryName: String): ByteArray? {
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: return null
                if (entry.name == entryName) {
                    return zip.readBytes()
                }
            }
        }
    }

    private fun hasPngMagic(stream: InputStream): Boolean {
        val header = readUpTo(stream, PNG_HEADER.size)
        return header.contentEquals(PNG_HEADER)
    }

    private fun readUpTo(stream: InputStream, count: Int): ByteArray {
        val buffer = ByteArray(count)
        var total = 0
        while (total < count) {
            val read = stream.read(buffer, total, count - total)
            if (read < 0) break
            total += read
        }
        return buffer.copyOf(total)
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

    private companion object {
        val PNG_HEADER = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    }
}
