package mihon.source.aidoku

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class PostcardCodecTest {

    @Test
    fun `zigzag varints roundtrip boundary integers and longs`() {
        val ints = listOf(0, 1, -1, 63, -64, 64, -65, 16384, -16384, Int.MAX_VALUE, Int.MIN_VALUE)
        val longs = listOf(0L, 1L, -1L, 1234567890123L, -1234567890123L, Long.MAX_VALUE, Long.MIN_VALUE)
        val bytes = PostcardWriter().apply {
            ints.forEach(::writeVarInt)
            longs.forEach(::writeVarLong)
        }.toByteArray()

        val reader = PostcardReader(bytes)
        ints.forEach { expected -> reader.readVarInt() shouldBe expected }
        longs.forEach { expected -> reader.readVarLong() shouldBe expected }
        reader.remaining shouldBe 0
    }

    @Test
    fun `manga chapter and page structs roundtrip cleanly`() {
        val manga = AidokuManga(
            key = "manga/123",
            title = "Sample Title",
            cover = "https://example.org/cover.jpg",
            artists = listOf("Artist A"),
            authors = listOf("Author B"),
            description = "Synopsis text",
            url = "https://example.org/manga/123",
            tags = listOf("Action", "Drama"),
            status = AidokuMangaStatus.ONGOING,
            contentRating = AidokuContentRating.SUGGESTIVE,
            viewer = AidokuViewer.RIGHT_TO_LEFT,
            updateStrategy = AidokuUpdateStrategy.NEVER,
            nextUpdateTime = 1750000000L,
            chapters = listOf(
                AidokuChapter(
                    key = "ch-1",
                    title = "First",
                    chapterNumber = 1.5f,
                    volumeNumber = 1f,
                    dateUploaded = 1749990000L,
                    scanlators = listOf("ScanGroup"),
                    url = "https://example.org/ch/1",
                    language = "ja",
                    thumbnail = null,
                    locked = true,
                ),
            ),
        )

        val decoded = AidokuPostcard.decodeManga(AidokuPostcard.encodeManga(manga))
        decoded shouldBe manga

        // Build binary Page list wire bytes as aidoku-rs encodes Page
        val rawPages = PostcardWriter().apply {
            writeVarUInt(2)
            // Page 0: Url with context
            writeVarUInt(0)
            writeString("https://img.example/1.jpg")
            writeU8(1)
            writeMap(mapOf("key" to "abc", "Referer" to "https://example.org")) { k, v ->
                writeString(k)
                writeString(v)
            }
            writeOption<String>(null) {}
            writeBool(true)
            writeOption("desc") { writeString(it) }
            // Page 1: Image rid
            writeVarUInt(2)
            writeVarInt(42)
            writeOption("thumb") { writeString(it) }
            writeBool(false)
            writeOption<String>(null) {}
        }.toByteArray()

        val pages = AidokuPostcard.decodePages(rawPages)
        pages.size shouldBe 2
        pages[0] shouldBe AidokuPage(
            content = AidokuPageContent.Url(
                url = "https://img.example/1.jpg",
                context = mapOf("key" to "abc", "Referer" to "https://example.org"),
            ),
            thumbnail = null,
            hasDescription = true,
            description = "desc",
        )
        pages[1] shouldBe AidokuPage(
            content = AidokuPageContent.Image(42),
            thumbnail = "thumb",
            hasDescription = false,
            description = null,
        )
    }

    @Test
    fun `filter values image response path ops and stroke style encode and decode accurately`() {
        val filters = listOf(
            AidokuFilterValue.Text("author", "Ada"),
            AidokuFilterValue.Sort("sort", 2, true),
            AidokuFilterValue.Check("avail", 1),
            AidokuFilterValue.Select("type", "manga"),
            AidokuFilterValue.MultiSelect("genres", listOf("a", "b"), listOf("x")),
            AidokuFilterValue.Range("pages", 10f, 50f),
        )
        val encodedFilters = AidokuPostcard.encodeFilterValues(filters)
        val fr = PostcardReader(encodedFilters)
        fr.readVarUInt() shouldBe 6
        fr.readVarUInt() shouldBe 0
        fr.readString() shouldBe "author"
        fr.readString() shouldBe "Ada"
        fr.readVarUInt() shouldBe 1
        fr.readString() shouldBe "sort"
        fr.readVarInt() shouldBe 2
        fr.readBool() shouldBe true

        val pathBytes = PostcardWriter().apply {
            writeVarUInt(4)
            writeVarUInt(0)
            writeF32(1f)
            writeF32(2f)
            writeVarUInt(1)
            writeF32(10f)
            writeF32(20f)
            writeVarUInt(4)
            writeF32(5f)
            writeF32(5f)
            writeF32(3f)
            writeF32(0f)
            writeF32(1.5f)
            writeVarUInt(5)
        }.toByteArray()
        val ops = AidokuPostcard.decodePathOps(pathBytes)
        ops.size shouldBe 4
        ops[0] shouldBe AidokuPathOp.MoveTo(1f, 2f)
        ops[3] shouldBe AidokuPathOp.Close

        val styleBytes = PostcardWriter().apply {
            writeF32(255f)
            writeF32(128f)
            writeF32(0f)
            writeF32(0.5f)
            writeF32(2.5f)
            writeVarUInt(0)
            writeVarUInt(1)
            writeF32(4f)
            writeList(listOf(6f, 3f)) { writeF32(it) }
            writeF32(1f)
        }.toByteArray()
        val style = AidokuPostcard.decodeStrokeStyle(styleBytes)
        style.color shouldBe AidokuColor(255f, 128f, 0f, 0.5f)
        style.cap shouldBe AidokuLineCap.ROUND
        style.join shouldBe AidokuLineJoin.BEVEL
        style.dashArray shouldBe listOf(6f, 3f)
    }

    @Test
    fun `malformed or oversized postcard streams throw PostcardFormatException`() {
        shouldThrow<PostcardFormatException> {
            PostcardReader(byteArrayOf(0x05, 0x41)).readString()
        }
        val hugeCount = PostcardWriter().apply { writeVarUInt(500_000) }.toByteArray()
        shouldThrow<PostcardFormatException> {
            PostcardReader(hugeCount, maxCollectionElements = 1024).readList { 0 }
        }
        shouldThrow<PostcardFormatException> {
            PostcardReader(byteArrayOf(0x02)).readBool()
        }
    }
}
