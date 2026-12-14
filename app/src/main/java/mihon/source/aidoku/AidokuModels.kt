package mihon.source.aidoku

internal enum class AidokuMangaStatus(val code: Int) {
    UNKNOWN(0),
    ONGOING(1),
    COMPLETED(2),
    CANCELLED(3),
    HIATUS(4),
    ;

    companion object {
        fun fromCode(code: Int): AidokuMangaStatus = entries.find { it.code == code } ?: UNKNOWN
    }
}

internal enum class AidokuContentRating(val code: Int) {
    UNKNOWN(0),
    SAFE(1),
    SUGGESTIVE(2),
    NSFW(3),
    ;

    companion object {
        fun fromCode(code: Int): AidokuContentRating = entries.find { it.code == code } ?: UNKNOWN
    }
}

internal enum class AidokuViewer(val code: Int) {
    UNKNOWN(0),
    LEFT_TO_RIGHT(1),
    RIGHT_TO_LEFT(2),
    VERTICAL(3),
    WEBTOON(4),
    ;

    companion object {
        fun fromCode(code: Int): AidokuViewer = entries.find { it.code == code } ?: UNKNOWN
    }
}

internal enum class AidokuUpdateStrategy(val code: Int) {
    ALWAYS(0),
    NEVER(1),
    ;

    companion object {
        fun fromCode(code: Int): AidokuUpdateStrategy = entries.find { it.code == code } ?: ALWAYS
    }
}

internal enum class AidokuListingKind(val code: Int) {
    DEFAULT(0),
    LIST(1),
    ;

    companion object {
        fun fromCode(code: Int): AidokuListingKind = entries.find { it.code == code } ?: DEFAULT
    }
}

internal data class AidokuListing(
    val id: String,
    val name: String,
    val kind: AidokuListingKind = AidokuListingKind.DEFAULT,
)

internal data class AidokuChapter(
    val key: String,
    val title: String? = null,
    val chapterNumber: Float? = null,
    val volumeNumber: Float? = null,
    val dateUploaded: Long? = null,
    val scanlators: List<String>? = null,
    val url: String? = null,
    val language: String? = null,
    val thumbnail: String? = null,
    val locked: Boolean = false,
)

internal data class AidokuManga(
    val key: String,
    val title: String,
    val cover: String? = null,
    val artists: List<String>? = null,
    val authors: List<String>? = null,
    val description: String? = null,
    val url: String? = null,
    val tags: List<String>? = null,
    val status: AidokuMangaStatus = AidokuMangaStatus.UNKNOWN,
    val contentRating: AidokuContentRating = AidokuContentRating.UNKNOWN,
    val viewer: AidokuViewer = AidokuViewer.UNKNOWN,
    val updateStrategy: AidokuUpdateStrategy = AidokuUpdateStrategy.ALWAYS,
    val nextUpdateTime: Long? = null,
    val chapters: List<AidokuChapter>? = null,
)

internal data class AidokuMangaPageResult(
    val entries: List<AidokuManga>,
    val hasNextPage: Boolean,
)

internal sealed interface AidokuPageContent {
    data class Url(val url: String, val context: Map<String, String>? = null) : AidokuPageContent
    data class Text(val text: String) : AidokuPageContent
    data class Image(val rid: Int) : AidokuPageContent
    data class Zip(val url: String, val filePath: String) : AidokuPageContent
}

internal data class AidokuPage(
    val content: AidokuPageContent,
    val thumbnail: String? = null,
    val hasDescription: Boolean = false,
    val description: String? = null,
)

internal sealed interface AidokuFilterValue {
    data class Text(val id: String, val value: String) : AidokuFilterValue
    data class Sort(val id: String, val index: Int, val ascending: Boolean) : AidokuFilterValue
    data class Check(val id: String, val value: Int) : AidokuFilterValue
    data class Select(val id: String, val value: String) : AidokuFilterValue
    data class MultiSelect(val id: String, val included: List<String>, val excluded: List<String>) : AidokuFilterValue
    data class Range(val id: String, val from: Float?, val to: Float?) : AidokuFilterValue
}

internal data class AidokuImageRequest(
    val url: String?,
    val headers: Map<String, String>,
)

internal data class AidokuImageResponse(
    val code: Int,
    val headers: Map<String, String>,
    val request: AidokuImageRequest,
    val imageRid: Int,
)

internal data class AidokuDeepLinkResult(
    val mangaKey: String? = null,
    val chapterKey: String? = null,
    val listing: AidokuListing? = null,
)

internal sealed interface AidokuPathOp {
    data class MoveTo(val x: Float, val y: Float) : AidokuPathOp
    data class LineTo(val x: Float, val y: Float) : AidokuPathOp
    data class QuadTo(val cpX: Float, val cpY: Float, val x: Float, val y: Float) : AidokuPathOp
    data class CubicTo(
        val x: Float,
        val y: Float,
        val cx1: Float,
        val cy1: Float,
        val cx2: Float,
        val cy2: Float,
    ) : AidokuPathOp
    data class Arc(
        val x: Float,
        val y: Float,
        val radius: Float,
        val startAngle: Float,
        val sweepAngle: Float,
    ) : AidokuPathOp
    data object Close : AidokuPathOp
}

internal data class AidokuColor(
    val red: Float,
    val green: Float,
    val blue: Float,
    val alpha: Float,
)

internal enum class AidokuLineCap(val code: Int) {
    ROUND(0),
    SQUARE(1),
    BUTT(2),
    ;

    companion object {
        fun fromCode(code: Int): AidokuLineCap = entries.find { it.code == code } ?: BUTT
    }
}

internal enum class AidokuLineJoin(val code: Int) {
    ROUND(0),
    BEVEL(1),
    MITER(2),
    ;

    companion object {
        fun fromCode(code: Int): AidokuLineJoin = entries.find { it.code == code } ?: MITER
    }
}

internal data class AidokuStrokeStyle(
    val color: AidokuColor,
    val width: Float,
    val cap: AidokuLineCap,
    val join: AidokuLineJoin,
    val miterLimit: Float,
    val dashArray: List<Float>,
    val dashOffset: Float,
)

internal object AidokuPostcard {
    fun encodeString(value: String): ByteArray = PostcardWriter(value.length + 8).apply {
        writeString(value)
    }.toByteArray()

    fun decodeString(bytes: ByteArray): String = PostcardReader(bytes).readString()

    fun encodeListing(listing: AidokuListing): ByteArray = PostcardWriter().apply {
        writeListing(this, listing)
    }.toByteArray()

    fun decodeListing(bytes: ByteArray): AidokuListing = readListing(PostcardReader(bytes))

    fun decodeListings(bytes: ByteArray): List<AidokuListing> = PostcardReader(bytes).let { r ->
        r.readList { readListing(r) }
    }

    fun encodeManga(manga: AidokuManga): ByteArray = PostcardWriter().apply {
        writeManga(this, manga)
    }.toByteArray()

    fun decodeManga(bytes: ByteArray): AidokuManga = readManga(PostcardReader(bytes))

    fun decodeMangaPageResult(bytes: ByteArray): AidokuMangaPageResult = readMangaPageResult(PostcardReader(bytes))

    fun encodeChapter(chapter: AidokuChapter): ByteArray = PostcardWriter().apply {
        writeChapter(this, chapter)
    }.toByteArray()

    fun decodePages(bytes: ByteArray): List<AidokuPage> = PostcardReader(bytes).let { r ->
        r.readList { readPage(r) }
    }

    fun encodeFilterValues(filters: List<AidokuFilterValue>): ByteArray = PostcardWriter().apply {
        writeList(filters) { filter -> writeFilterValue(this, filter) }
    }.toByteArray()

    fun encodePageContext(context: Map<String, String>): ByteArray = PostcardWriter().apply {
        writeMap(context) { k, v ->
            writeString(k)
            writeString(v)
        }
    }.toByteArray()

    fun encodeImageResponse(response: AidokuImageResponse): ByteArray = PostcardWriter().apply {
        writeU16(response.code)
        writeMap(response.headers) { k, v ->
            writeString(k)
            writeString(v)
        }
        writeOption(response.request.url) { writeString(it) }
        writeMap(response.request.headers) { k, v ->
            writeString(k)
            writeString(v)
        }
        writeVarInt(response.imageRid)
    }.toByteArray()

    fun encodeStringList(list: List<String>): ByteArray = PostcardWriter().apply {
        writeList(list) { writeString(it) }
    }.toByteArray()

    fun decodeStringList(bytes: ByteArray): List<String> = PostcardReader(bytes).let { r ->
        r.readList { r.readString() }
    }

    fun decodeOptionString(bytes: ByteArray): String? = PostcardReader(bytes).let { r ->
        r.readOption { r.readString() }
    }

    fun decodeBool(bytes: ByteArray): Boolean = PostcardReader(bytes).readBool()

    fun decodeI32(bytes: ByteArray): Int = PostcardReader(bytes).readVarInt()

    fun decodeF32(bytes: ByteArray): Float = PostcardReader(bytes).readF32()

    fun decodeDeepLinkResult(bytes: ByteArray): AidokuDeepLinkResult? = PostcardReader(bytes).let { r ->
        r.readOption {
            AidokuDeepLinkResult(
                mangaKey = r.readOption { r.readString() },
                chapterKey = r.readOption { r.readString() },
                listing = r.readOption { readListing(r) },
            )
        }
    }

    fun decodePathOps(bytes: ByteArray): List<AidokuPathOp> {
        val reader = PostcardReader(bytes)
        val ops = reader.readList {
            when (val tag = reader.readVarUInt()) {
                0 -> AidokuPathOp.MoveTo(reader.readF32(), reader.readF32())
                1 -> AidokuPathOp.LineTo(reader.readF32(), reader.readF32())
                2 -> AidokuPathOp.QuadTo(reader.readF32(), reader.readF32(), reader.readF32(), reader.readF32())
                3 -> AidokuPathOp.CubicTo(
                    reader.readF32(),
                    reader.readF32(),
                    reader.readF32(),
                    reader.readF32(),
                    reader.readF32(),
                    reader.readF32(),
                )
                4 -> AidokuPathOp.Arc(
                    reader.readF32(),
                    reader.readF32(),
                    reader.readF32(),
                    reader.readF32(),
                    reader.readF32(),
                )
                5 -> AidokuPathOp.Close
                else -> throw PostcardFormatException("Invalid PathOp tag: $tag")
            }
        }
        // Path also serializes `ptr: Option<i32>` in aidoku-rs if #[serde(skip)] wasn't on ptr?
        // Note: check aidoku-rs canvas.rs: Path has `#[serde(skip)] pub ptr: Option<Ptr>`. Nothing follows `ops`.
        return ops
    }

    fun decodeStrokeStyle(bytes: ByteArray): AidokuStrokeStyle {
        val reader = PostcardReader(bytes)
        val color = AidokuColor(reader.readF32(), reader.readF32(), reader.readF32(), reader.readF32())
        val width = reader.readF32()
        val cap = AidokuLineCap.fromCode(reader.readVarUInt())
        val join = AidokuLineJoin.fromCode(reader.readVarUInt())
        val miterLimit = reader.readF32()
        val dashArray = reader.readList { reader.readF32() }
        val dashOffset = reader.readF32()
        return AidokuStrokeStyle(color, width, cap, join, miterLimit, dashArray, dashOffset)
    }

    private fun writeListing(w: PostcardWriter, listing: AidokuListing) {
        w.writeString(listing.id)
        w.writeString(listing.name)
        w.writeVarUInt(listing.kind.code)
    }

    private fun readListing(r: PostcardReader): AidokuListing {
        val id = r.readString()
        val name = r.readString()
        val kind = AidokuListingKind.fromCode(r.readVarUInt())
        return AidokuListing(id = id, name = name, kind = kind)
    }

    private fun writeChapter(w: PostcardWriter, ch: AidokuChapter) {
        w.writeString(ch.key)
        w.writeOption(ch.title) { w.writeString(it) }
        w.writeOption(ch.chapterNumber) { w.writeF32(it) }
        w.writeOption(ch.volumeNumber) { w.writeF32(it) }
        w.writeOption(ch.dateUploaded) { w.writeVarLong(it) }
        w.writeOption(ch.scanlators) { list -> w.writeList(list) { w.writeString(it) } }
        w.writeOption(ch.url) { w.writeString(it) }
        w.writeOption(ch.language) { w.writeString(it) }
        w.writeOption(ch.thumbnail) { w.writeString(it) }
        w.writeBool(ch.locked)
    }

    private fun readChapter(r: PostcardReader): AidokuChapter {
        return AidokuChapter(
            key = r.readString(),
            title = r.readOption { r.readString() },
            chapterNumber = r.readOption { r.readF32() },
            volumeNumber = r.readOption { r.readF32() },
            dateUploaded = r.readOption { r.readVarLong() },
            scanlators = r.readOption { r.readList { r.readString() } },
            url = r.readOption { r.readString() },
            language = r.readOption { r.readString() },
            thumbnail = r.readOption { r.readString() },
            locked = r.readBool(),
        )
    }

    private fun writeManga(w: PostcardWriter, m: AidokuManga) {
        w.writeString(m.key)
        w.writeString(m.title)
        w.writeOption(m.cover) { w.writeString(it) }
        w.writeOption(m.artists) { list -> w.writeList(list) { w.writeString(it) } }
        w.writeOption(m.authors) { list -> w.writeList(list) { w.writeString(it) } }
        w.writeOption(m.description) { w.writeString(it) }
        w.writeOption(m.url) { w.writeString(it) }
        w.writeOption(m.tags) { list -> w.writeList(list) { w.writeString(it) } }
        w.writeVarUInt(m.status.code)
        w.writeVarUInt(m.contentRating.code)
        w.writeVarUInt(m.viewer.code)
        w.writeVarUInt(m.updateStrategy.code)
        w.writeOption(m.nextUpdateTime) { w.writeVarLong(it) }
        w.writeOption(m.chapters) { list -> w.writeList(list) { writeChapter(w, it) } }
    }

    private fun readManga(r: PostcardReader): AidokuManga {
        return AidokuManga(
            key = r.readString(),
            title = r.readString(),
            cover = r.readOption { r.readString() },
            artists = r.readOption { r.readList { r.readString() } },
            authors = r.readOption { r.readList { r.readString() } },
            description = r.readOption { r.readString() },
            url = r.readOption { r.readString() },
            tags = r.readOption { r.readList { r.readString() } },
            status = AidokuMangaStatus.fromCode(r.readVarUInt()),
            contentRating = AidokuContentRating.fromCode(r.readVarUInt()),
            viewer = AidokuViewer.fromCode(r.readVarUInt()),
            updateStrategy = AidokuUpdateStrategy.fromCode(r.readVarUInt()),
            nextUpdateTime = r.readOption { r.readVarLong() },
            chapters = r.readOption { r.readList { readChapter(r) } },
        )
    }

    private fun readMangaPageResult(r: PostcardReader): AidokuMangaPageResult {
        val entries = r.readList { readManga(r) }
        val hasNextPage = r.readBool()
        return AidokuMangaPageResult(entries = entries, hasNextPage = hasNextPage)
    }

    private fun readPage(r: PostcardReader): AidokuPage {
        val content = when (val kind = r.readVarUInt()) {
            0 -> {
                val url = r.readString()
                val context = r.readOption {
                    r.readMap { r.readString() to r.readString() }
                }
                AidokuPageContent.Url(url = url, context = context)
            }
            1 -> AidokuPageContent.Text(r.readString())
            2 -> AidokuPageContent.Image(r.readVarInt())
            3 -> AidokuPageContent.Zip(r.readString(), r.readString())
            else -> throw PostcardFormatException("Invalid PageContent discriminant: $kind")
        }
        val thumbnail = r.readOption { r.readString() }
        val hasDescription = r.readBool()
        val description = r.readOption { r.readString() }
        return AidokuPage(
            content = content,
            thumbnail = thumbnail,
            hasDescription = hasDescription,
            description = description,
        )
    }

    private fun writeFilterValue(w: PostcardWriter, fv: AidokuFilterValue) {
        when (fv) {
            is AidokuFilterValue.Text -> {
                w.writeVarUInt(0)
                w.writeString(fv.id)
                w.writeString(fv.value)
            }
            is AidokuFilterValue.Sort -> {
                w.writeVarUInt(1)
                w.writeString(fv.id)
                w.writeVarInt(fv.index)
                w.writeBool(fv.ascending)
            }
            is AidokuFilterValue.Check -> {
                w.writeVarUInt(2)
                w.writeString(fv.id)
                w.writeVarInt(fv.value)
            }
            is AidokuFilterValue.Select -> {
                w.writeVarUInt(3)
                w.writeString(fv.id)
                w.writeString(fv.value)
            }
            is AidokuFilterValue.MultiSelect -> {
                w.writeVarUInt(4)
                w.writeString(fv.id)
                w.writeList(fv.included) { w.writeString(it) }
                w.writeList(fv.excluded) { w.writeString(it) }
            }
            is AidokuFilterValue.Range -> {
                w.writeVarUInt(5)
                w.writeString(fv.id)
                w.writeOption(fv.from) { w.writeF32(it) }
                w.writeOption(fv.to) { w.writeF32(it) }
            }
        }
    }
}
