package eu.kanade.tachiyomi

import eu.kanade.tachiyomi.data.translation.BinaryMaskPngEncoder
import eu.kanade.tachiyomi.data.translation.CompletionManifestCodec
import eu.kanade.tachiyomi.data.translation.CompletionManifestStore
import eu.kanade.tachiyomi.data.translation.PartialPageStore
import eu.kanade.tachiyomi.data.translation.PngIntegrity
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.SChapter
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.runBlocking
import mihon.core.archive.ArchiveReader
import mihon.core.archive.EpubReader
import mihon.source.hitomi.HitomiProtocol
import mihon.source.hitomi.HitomiSource
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO

class Cycle3And4ImprovementsTest {

    @Test
    fun `BinaryMaskPngEncoder produces valid 1-bit PNG across odd widths and multi-strip heights`() {
        for ((w, h) in listOf(1 to 1, 7 to 5, 8 to 9, 9 to 70, 313 to 130)) {
            val expected = BooleanArray(w * h) { idx ->
                val x = idx % w
                val y = idx / w
                ((x * 17 + y * 31) % 7 == 0) || (x == w - 1 && y % 3 == 0)
            }
            val sourceArgb = IntArray(w * h) { idx ->
                if (expected[idx]) (0xFF shl 24) or 0x000080 else (0xFF shl 24) or 0xFFFF7F
            }
            val pngBytes = BinaryMaskPngEncoder.encodePixels(w, h) { y, rows, dst ->
                System.arraycopy(sourceArgb, y * w, dst, 0, rows * w)
            }

            PngIntegrity.hasCompleteChunks(ByteArrayInputStream(pngBytes), 4 * 1024 * 1024) shouldBe true
            val decoded = ImageIO.read(ByteArrayInputStream(pngBytes))
            decoded.width shouldBe w
            decoded.height shouldBe h
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val rgb = decoded.getRGB(x, y) and 0xFFFFFF
                    val isWhite = rgb == 0xFFFFFF
                    if (!isWhite) rgb shouldBe 0x000000
                    isWhite shouldBe expected[y * w + x]
                }
            }
        }
    }

    @Test
    fun `PartialPageStore commit uses PrefixListingIo with zero unfiltered scans and single original read`() {
        val pageName = "001.png"
        val origName = "001.orig.png"
        val origBytes = "original-page-bytes".toByteArray()
        val out1 = "partial-output-1".toByteArray()
        val out2 = "final-output-2".toByteArray()
        val maskBytes = BinaryMaskPngEncoder.encodePixels(32, 32) { _, rows, dst ->
            dst.fill(-0x1000000, 0, rows * 32)
        }
        val materials = LinkedHashMap<String, ByteArray>().apply { put(origName, origBytes) }
        var visiblePage = origBytes.copyOf()
        var unfilteredCalls = 0
        var prefixCalls = 0
        var origReads = 0
        var prevOutReads = 0
        var trackedPrevOutName: String? = null

        val io = object : PartialPageStore.PrefixListingIo {
            override fun materialNames(): Set<String> {
                unfilteredCalls++
                return materials.keys.toSet()
            }

            override fun materialNamesWithPrefix(prefix: String): Set<String> {
                prefixCalls++
                return materials.keys.filterTo(LinkedHashSet()) { it.startsWith(prefix) }
            }

            override fun readMaterial(name: String, maxBytes: Int): ByteArray? {
                if (name == origName) origReads++
                if (name == trackedPrevOutName) prevOutReads++
                return materials[name]?.copyOf()
            }

            override fun createMaterial(name: String, bytes: ByteArray): Boolean {
                materials[name] = bytes.copyOf()
                return true
            }

            override fun deleteMaterial(name: String): Boolean {
                materials.remove(name)
                return true
            }

            override fun readPage(name: String, maxBytes: Int): ByteArray? =
                if (name == pageName) visiblePage.copyOf() else null

            override fun replacePage(name: String, bytes: ByteArray): Boolean {
                if (name != pageName) return false
                visiblePage = bytes.copyOf()
                return true
            }
        }

        val store = PartialPageStore(io)
        val descriptor = PartialPageStore.Original(
            origName,
            PartialPageStore.sha256(origBytes),
            origBytes.size.toLong(),
        )
        val state1 = store.commit(
            pageName = pageName,
            original = descriptor,
            width = 32,
            height = 32,
            progressPayload = """{"v":1}""",
            outputBytes = out1,
            rawMaskBytes = maskBytes,
            baseRevision = null,
            complete = false,
            preloadedPartialNames = emptySet(),
        )
        unfilteredCalls shouldBe 0
        trackedPrevOutName = state1.outputSnapshotName
        origReads = 0
        prevOutReads = 0

        val preloaded = materials.keys.filterTo(LinkedHashSet()) { it.startsWith("partial-") }
        val state2 = store.commit(
            pageName = pageName,
            original = descriptor,
            width = 32,
            height = 32,
            progressPayload = """{"v":2}""",
            outputBytes = out2,
            rawMaskBytes = maskBytes,
            baseRevision = state1.revision,
            complete = true,
            preloadedPartialNames = preloaded,
        )
        unfilteredCalls shouldBe 0
        origReads shouldBe 1
        prevOutReads shouldBe 1
        state2.complete shouldBe true
        store.readRawMask(state2).contentEquals(maskBytes) shouldBe true
        prefixCalls shouldBeLessThan 6
    }

    @Test
    fun `CompletionManifestStore reuses preloadedInitialFiles while keeping all verifiedWrite readbacks`() {
        val files = LinkedHashMap<String, ByteArray>()
        files[CompletionManifestCodec.PRIMARY] = CompletionManifestCodec.encode(setOf("001.png"))
        var reads = 0
        val store = CompletionManifestStore(
            readFiles = {
                reads++
                files.mapValues { it.value.copyOf() }
            },
            write = { name, bytes ->
                files[name] = bytes.copyOf()
                true
            },
            delete = { name -> files.remove(name) },
        )
        val preloaded = files.mapValues { it.value.copyOf() }
        store.commit(setOf("001.png", "002.png"), preloadedInitialFiles = preloaded)
        // Only the 3 verifiedWrite readbacks run; initial snapshot read is not duplicated.
        reads shouldBe 3
        CompletionManifestCodec.resolve(files) shouldBe setOf("001.png", "002.png")
    }

    @Test
    fun `EpubReader single-pass decodes container full-path and scans cover spine lazily`() {
        val entries = mapOf(
            "META-INF/container.xml" to """
                <?xml version="1.0"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles>
                    <rootfile full-path="Book%20%2520/content.opf" media-type="application/oebps-package+xml"/>
                  </rootfiles>
                </container>
            """.trimIndent().toByteArray(),
            "Book %20/content.opf" to """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="3.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>Special Path</dc:title></metadata>
                  <manifest>
                    <item id="p1" href="text/p1.xhtml" media-type="application/xhtml+xml"/>
                    <item id="p2" href="text/missing.xhtml" media-type="application/xhtml+xml"/>
                    <item id="img1" href="images/cover.png" media-type="image/png"/>
                  </manifest>
                  <spine>
                    <itemref idref="p1"/>
                    <itemref idref="p2"/>
                  </spine>
                </package>
            """.trimIndent().toByteArray(),
            "Book %20/text/p1.xhtml" to """
                <html xmlns="http://www.w3.org/1999/xhtml"><body><img src="../images/cover.png"/></body></html>
            """.trimIndent().toByteArray(),
            "Book %20/images/cover.png" to byteArrayOf(1, 2, 3, 4),
        )
        val requestedStreams = mutableListOf<String>()
        val archive = mockk<ArchiveReader>(relaxed = true)
        every { archive.getInputStream(any()) } answers {
            val name = firstArg<String>()
            requestedStreams += name
            entries[name]?.inputStream()
        }

        val epub = EpubReader(archive)
        epub.getPackageHref() shouldBe "Book %20/content.opf"
        // Spine page 2 ("missing.xhtml") is absent, yet lazy getCoverImagePath stops on page 1 without failing.
        epub.getCoverImagePath { it.endsWith("cover.png") } shouldBe "Book %20/images/cover.png"
        ("Book %20/text/missing.xhtml" in requestedStreams) shouldBe false
    }

    @Test
    fun `HitomiProtocol node validates truncated buffers and HitomiSource preserves direct image extensions`() =
        runBlocking {
            // Empty and truncated B-tree node buffers throw IllegalArgumentException instead of BufferUnderflowException.
            shouldThrow<IllegalArgumentException> { HitomiProtocol.node(byteArrayOf()) }
            shouldThrow<IllegalArgumentException> { HitomiProtocol.node(byteArrayOf(0, 0, 0, 1, 0, 0, 0, 8, 1, 2)) }
            val truncatedBody = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
                .putInt(1).putInt(1).put(0x41).put(byteArrayOf(0, 0, 0)).array()
            shouldThrow<IllegalArgumentException> { HitomiProtocol.node(truncatedBody) }

            val galleryBody = """
                var galleryinfo = {
                  "id": 9001,
                  "title": "Direct Extension Fixture",
                  "files": [
                    {"hash": "aaaa1111", "name": "001.gif", "hasavif": 0, "haswebp": 0},
                    {"hash": "bbbb2222", "name": "002.PNG", "hasavif": 0, "haswebp": 0},
                    {"hash": "cccc3333", "name": "003.jpg", "hasavif": 0, "haswebp": 1},
                    {"hash": "dddd4444", "name": "004.jpeg", "hasavif": 1, "haswebp": 1},
                    {"hash": "eeee5555", "name": "005.bmp", "hasavif": 0, "haswebp": 0}
                  ]
                };
            """.trimIndent()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(galleryBody.toResponseBody())
                    .build()
            }.build()

            try {
                val network = mockk<NetworkHelper>()
                every { network.client } returns client
                every { network.defaultUserAgentProvider() } returns "fixture"
                val source = spyk(HitomiSource(network))
                every { source.dpiBypassEnabled } returns false

                val chapter = SChapter.create().apply { url = "/reader/9001.html" }
                val pages = source.getPageList(chapter)
                pages.map { it.url } shouldBe listOf(
                    "aaaa1111.gif",
                    "bbbb2222.png",
                    "cccc3333.webp",
                    "dddd4444.avif",
                    "eeee5555.avif",
                )
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
}
