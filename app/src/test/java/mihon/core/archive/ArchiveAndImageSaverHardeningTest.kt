package mihon.core.archive

import android.content.Context
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.saver.ImageSaver
import eu.kanade.tachiyomi.util.storage.DiskUtil
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import tachiyomi.domain.manga.model.Manga
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files

class ArchiveAndImageSaverHardeningTest {

    @Test
    fun `archive entry filters yakuyomi hidden dotfiles and macOS metadata while keeping pages`() {
        val rejected = listOf(
            ".yakuyomi/001.orig.png",
            ".YAKUYOMI/state.wip",
            "chapter/.yakuyomi/001.json",
            ".yakuyomi_cache/001.png",
            "__MACOSX/001.png",
            "chapter/__macosx/._001.png",
            ".__MACOSX/001.png",
            "._001.png",
            ".001.png",
            ".yakuyomi_backup.png",
            "dir\\.yakuyomi\\001.png",
        )
        for (name in rejected) {
            ArchiveEntry(name, isFile = true).isTranslationMaterial() shouldBe true
        }

        val kept = listOf(
            "001.png",
            "dir/001.png",
            "./001.png",
            "chapter 1/page_001.jpg",
        )
        for (name in kept) {
            ArchiveEntry(name, isFile = true).isTranslationMaterial() shouldBe false
        }
    }

    @Test
    fun `image saver reserves extension bytes for long CJK names`() {
        val longTitle = "한".repeat(120)
        for (extension in listOf("png", "jpg", "webp")) {
            val filename = ImageSaver.buildImageFilename(longTitle, extension)
            filename.endsWith(".$extension") shouldBe true
            (filename.toByteArray(Charsets.UTF_8).size <= DiskUtil.MAX_FILE_NAME_BYTES) shouldBe true
        }

        ImageSaver.buildImageFilename("...", "png") shouldBe "(invalid).png"
        ImageSaver.buildImageFilename("chapter/1:2", "jpg") shouldBe "chapter_1_2.jpg"
    }

    @Test
    fun `legacy staged save avoids clobbering existing files and cleans up temp file on failure`() = temporary { root ->
        val existingBytes = "original image bytes".toByteArray()
        val replacementBytes = "second image bytes".toByteArray()

        val first = ImageSaver.saveStagedToDirectory(existingBytes.inputStream(), root, "same.png")
        first.name shouldBe "same.png"
        first.readBytes().toList() shouldBe existingBytes.toList()

        val failingInput = object : InputStream() {
            private var sent = 0

            override fun read(): Int {
                if (sent >= 4) throw IOException("Injected mid-copy failure")
                sent++
                return 0x42
            }
        }
        shouldThrow<IOException> {
            ImageSaver.saveStagedToDirectory(failingInput, root, "same.png")
        }
        first.readBytes().toList() shouldBe existingBytes.toList()
        root.listFiles().orEmpty().map { it.name }.sorted() shouldBe listOf("same.png")

        val second = ImageSaver.saveStagedToDirectory(replacementBytes.inputStream(), root, "same.png")
        second.name shouldBe "same (1).png"
        first.readBytes().toList() shouldBe existingBytes.toList()
        second.readBytes().toList() shouldBe replacementBytes.toList()
        root.listFiles().orEmpty().map { it.name }.sorted() shouldBe listOf("same (1).png", "same.png")
    }

    @Test
    fun `cover cache recreates deleted custom cover directory before writing`() = temporary { root ->
        val context = mockk<Context>()
        every { context.getExternalFilesDir(any()) } returns null
        every { context.filesDir } returns root

        val cache = CoverCache(context)
        val customDir = File(root, "covers/custom")
        customDir.deleteRecursively() shouldBe true
        customDir.exists() shouldBe false

        val manga = Manga.create().copy(id = 42L)
        val coverBytes = "synthetic cover bytes".toByteArray()
        cache.setCustomCoverToCache(manga, coverBytes.inputStream())

        customDir.isDirectory shouldBe true
        cache.getCustomCoverFile(manga.id).readBytes().toList() shouldBe coverBytes.toList()
        customDir.listFiles().orEmpty().none { it.name.endsWith(".tmp") } shouldBe true
    }

    @Test
    fun `epub reader resolves lexical zip paths and falls back to first usable page cover`() {
        val packageXml = """
            <package>
              <metadata><meta name="cover" content="legacy"/></metadata>
              <manifest>
                <item id="modern" href="/OEBPS/images/broken.png" media-type="image/png" properties="cover-image"/>
                <item id="legacy" href="images/legacy-broken.png" media-type="image/png"/>
                <item id="p1" href="text/page1.xhtml" media-type="application/xhtml+xml"/>
              </manifest>
              <spine><itemref idref="p1"/></spine>
            </package>
        """.trimIndent()
        val pageXhtml = """
            <html><body>
              <img src="/OEBPS/images/unusable-first.png"/>
              <img src="../../../escape/usable-cover.png"/>
              <svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink">
                <image href="" xlink:href="../images/skipped-by-empty-href.png"/>
              </svg>
            </body></html>
        """.trimIndent()
        val entries = mapOf(
            "META-INF/container.xml" to """<container><rootfile full-path="/etc/content.opf"/></container>""",
            "etc/content.opf" to packageXml,
            "etc/text/page1.xhtml" to pageXhtml,
            "escape/usable-cover.png" to "valid-image",
        )
        val epub = fakeEpubReader(entries)

        epub.getPackageHref() shouldBe "etc/content.opf"
        epub.getImagesFromPages() shouldBe listOf(
            "OEBPS/images/unusable-first.png",
            "escape/usable-cover.png",
        )
        epub.getCoverImagePath { path -> path == "escape/usable-cover.png" } shouldBe "escape/usable-cover.png"
    }

    @Test
    fun `epub reader preserves single-pass percent decoding for package href`() {
        val entries = mapOf(
            "META-INF/container.xml" to
                """<container><rootfile full-path="Book%20%2520/volume%201.opf"/></container>""",
        )
        val epub = fakeEpubReader(entries)

        epub.getPackageHref() shouldBe "Book %20/volume 1.opf"
    }

    private fun fakeEpubReader(entries: Map<String, String>): EpubReader {
        val reader = mockk<ArchiveReader>(relaxed = true)
        every { reader.getInputStream(any()) } answers {
            entries[firstArg()]?.toByteArray()?.inputStream()
        }
        return EpubReader(reader)
    }

    private fun temporary(block: (File) -> Unit) {
        val root = Files.createTempDirectory("archive-image-saver-hardening").toFile()
        try {
            block(root)
        } finally {
            root.deleteRecursively()
        }
    }
}
