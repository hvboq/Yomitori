package tachiyomi.source.local

import android.content.Context
import android.provider.DocumentsContract
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.UnmeteredSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import logcat.LogPriority
import mihon.core.archive.ArchiveReader
import mihon.core.archive.archiveReader
import mihon.core.archive.epubReader
import nl.adaptivity.xmlutil.core.AndroidXmlReader
import nl.adaptivity.xmlutil.serialization.XML
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.storage.extension
import tachiyomi.core.common.storage.nameWithoutExtension
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.core.metadata.comicinfo.COMIC_INFO_FILE
import tachiyomi.core.metadata.comicinfo.ComicInfo
import tachiyomi.core.metadata.comicinfo.ComicInfoPublishingStatus
import tachiyomi.core.metadata.comicinfo.copyFromComicInfo
import tachiyomi.core.metadata.comicinfo.getComicInfo
import tachiyomi.core.metadata.tachiyomi.MangaDetails
import tachiyomi.domain.chapter.service.ChapterRecognition
import tachiyomi.domain.manga.model.Manga
import tachiyomi.i18n.MR
import tachiyomi.source.local.filter.OrderBy
import tachiyomi.source.local.image.LocalCoverManager
import tachiyomi.source.local.io.Archive
import tachiyomi.source.local.io.Format
import tachiyomi.source.local.io.LocalSourceFileSystem
import tachiyomi.source.local.io.LocalSourcePath
import tachiyomi.source.local.metadata.fillMetadata
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets
import kotlin.time.Duration.Companion.days
import tachiyomi.domain.source.model.Source as DomainSource

class LocalSource(
    private val context: Context,
    private val fileSystem: LocalSourceFileSystem,
    private val coverManager: LocalCoverManager,
    private val maxMetadataBytes: Int = MAX_METADATA_BYTES,
    private val jsonProvider: () -> Json = { Injekt.get() },
    private val xmlProvider: () -> XML = { Injekt.get() },
    private val comicInfoParser: (ByteArray) -> ComicInfo = { bytes ->
        parseComicInfoXml(bytes, xmlProvider())
    },
    private val archiveComicInfoReader: (UniFile, (InputStream) -> Unit) -> Boolean = { chapter, block ->
        chapter.archiveReader(context).use { reader ->
            reader.getInputStream(COMIC_INFO_FILE)?.use { stream ->
                block(stream)
                true
            } ?: false
        }
    },
) : Source, UnmeteredSource {

    private val json: Json by lazy { jsonProvider() }
    private val xml: XML by lazy { xmlProvider() }

    @Suppress("PrivatePropertyName")
    private val PopularFilters = FilterList(OrderBy.Popular(context))

    @Suppress("PrivatePropertyName")
    private val LatestFilters = FilterList(OrderBy.Latest(context))

    override val name: String = context.stringResource(MR.strings.local_source)

    override val id: Long = ID

    override val lang: String = "other"

    override fun toString() = name

    override val supportsLatest: Boolean = true

    // Browse related
    override suspend fun getPopularManga(page: Int) = getSearchManga(page, "", PopularFilters)

    override suspend fun getLatestUpdates(page: Int) = getSearchManga(page, "", LatestFilters)

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage = withIOContext {
        val lastModifiedLimit = if (filters === LatestFilters) {
            System.currentTimeMillis() - LATEST_THRESHOLD
        } else {
            0L
        }

        var mangaDirs = fileSystem.getFilesInBaseDirectory()
            // Filter out files that are hidden and is not a folder
            .filter { it.isDirectory && LocalSourcePath.isValidSegment(it.name.orEmpty()) }
            .distinctBy { it.name }
            .filter {
                if (lastModifiedLimit == 0L && query.isBlank()) {
                    true
                } else if (lastModifiedLimit == 0L) {
                    it.name.orEmpty().contains(query, ignoreCase = true)
                } else {
                    it.lastModified() >= lastModifiedLimit
                }
            }

        filters.forEach { filter ->
            when (filter) {
                is OrderBy.Popular -> {
                    mangaDirs = if (filter.state!!.ascending) {
                        mangaDirs.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name.orEmpty() })
                    } else {
                        mangaDirs.sortedWith(compareByDescending(String.CASE_INSENSITIVE_ORDER) { it.name.orEmpty() })
                    }
                }
                is OrderBy.Latest -> {
                    mangaDirs = if (filter.state!!.ascending) {
                        mangaDirs.sortedBy(UniFile::lastModified)
                    } else {
                        mangaDirs.sortedByDescending(UniFile::lastModified)
                    }
                }
                else -> {
                    /* Do nothing */
                }
            }
        }

        val mangas = mangaDirs
            .map { mangaDir ->
                async {
                    SManga.create().apply {
                        title = mangaDir.name.orEmpty()
                        url = mangaDir.name.orEmpty()

                        // Try to find the cover
                        coverManager.find(mangaDir.name.orEmpty())?.let {
                            thumbnail_url = it.uri.toString()
                        }
                    }
                }
            }
            .awaitAll()

        MangasPage(mangas, false)
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        // A combined refresh can reuse the chapter XML already inspected while finding the series details.
        val inspected = if (fetchDetails && fetchChapters) mutableMapOf<String, ComicInfo?>() else null
        val updatedManga = if (fetchDetails) getMangaDetails(manga, inspected) else manga
        val updatedChapters = if (fetchChapters) getChapterList(updatedManga, inspected.orEmpty()) else chapters
        return SMangaUpdate(updatedManga, updatedChapters)
    }

    // Manga details related
    private suspend fun getMangaDetails(
        manga: SManga,
        inspected: MutableMap<String, ComicInfo?>?,
    ): SManga = withIOContext {
        coverManager.find(manga.url)?.let {
            manga.thumbnail_url = it.uri.toString()
        }

        // Augment manga details based on metadata files
        try {
            if (fileSystem.getMangaDirectory(manga.url) == null) {
                error("${manga.url} is not a valid directory")
            }
            val mangaDirFiles = fileSystem.getFilesInMangaDirectory(manga.url)

            val comicInfoFile = mangaDirFiles
                .firstOrNull { it.isFile && it.name == COMIC_INFO_FILE }
            val noXmlFile = mangaDirFiles
                .firstOrNull { it.name == ".noxml" }

            if (comicInfoFile != null) {
                comicInfoFile.openInputStream().use { setMangaDetailsFromComicInfoFile(it, manga) }
            } else {
                if (migrateLegacyDetails(manga, mangaDirFiles)) return@withIOContext manga
                // A previous miss says nothing about the current contents of an externally editable chapter.
                val (folders, files) = mangaDirFiles.filter {
                    LocalSourcePath.isValidSegment(it.name.orEmpty())
                }.partition { it.isDirectory }
                val archives = files.filter(Archive::isSupported)
                val copied = copyComicInfoFileFromChapters(archives + folders, manga.url, inspected)
                if (copied == null) {
                    if (noXmlFile == null) createContainedFile(manga.url, ".noxml", allowDotFile = true)
                    return@withIOContext manga
                }
                manga.copyFromComicInfo(copied)
            }
            if (noXmlFile?.isFile == true && noXmlFile.openInputStream().use { it.read() == -1 }) {
                noXmlFile.delete()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Error) {
            throw e
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Error setting manga details from local metadata for ${manga.title}" }
        }

        return@withIOContext manga
    }

    private fun migrateLegacyDetails(manga: SManga, files: List<UniFile>): Boolean {
        val candidates = files.filter {
            it.isFile && it.extension == "json" && it.name != LEGACY_CAPTURE_URL_FILE
        }.sortedBy { it.name != "details.json" }

        for (file in candidates) {
            val bytes = try {
                file.openInputStream().use { readBoundedMetadataBytes(it, maxMetadataBytes) }
            } catch (_: MetadataTooLargeException) {
                continue
            }
            val fields: JsonObject
            val details = try {
                fields = json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
                    ?: continue
                if (fields.none { (key, value) -> key in legacyDetailKeys && value != JsonNull }) continue
                // Other tools also store JSON here. A shared key such as "title" is ambiguous outside details.json.
                if (file.name != "details.json" && fields.keys.any { it !in legacyDetailKeys }) continue
                json.decodeFromJsonElement<MangaDetails>(fields)
            } catch (_: SerializationException) {
                continue
            } catch (_: CharacterCodingException) {
                continue
            }
            if (details.status != null &&
                ComicInfoPublishingStatus.entries.none { it.sMangaModelValue == details.status }
            ) {
                continue
            }
            details.title?.let { manga.title = it }
            details.author?.let { manga.author = it }
            details.artist?.let { manga.artist = it }
            details.description?.let { manga.description = it }
            details.genre?.let { manga.genre = it.joinToString() }
            details.status?.let { manga.status = it }

            val xmlBytes = xml.encodeToString(ComicInfo.serializer(), manga.getComicInfo()).toByteArray()
            if (xmlBytes.size > maxMetadataBytes) throw MetadataTooLargeException(maxMetadataBytes)
            val written = writeNewComicInfo(manga.url, xmlBytes)
            // A custom file name or extra fields may belong to another application.
            if (written != null && file.name == "details.json" && fields.keys.all { it in legacyDetailKeys } &&
                file.openInputStream().use { readBoundedMetadataBytes(it, maxMetadataBytes) }.contentEquals(bytes)
            ) {
                file.delete()
            }
            return true
        }
        return false
    }

    private class MetadataTooLargeException(limit: Int) : IOException(
        "Local metadata exceeds maximum size ($limit bytes)",
    )

    private fun createContainedFile(
        mangaUrl: String,
        fileName: String,
        allowDotFile: Boolean = false,
    ): UniFile? {
        val folder = fileSystem.getMangaDirectory(mangaUrl) ?: return null
        if (!LocalSourcePath.isSafeWriteTarget(folder, fileName, allowDotFile)) return null
        val created = folder.createFile(fileName) ?: return null
        return created.takeIf {
            LocalSourcePath.isContainedChild(folder, it, expectedName = fileName, allowDotFile = allowDotFile)
        }
    }

    private fun writeNewComicInfo(mangaUrl: String, bytes: ByteArray): UniFile? {
        val folder = fileSystem.getMangaDirectory(mangaUrl) ?: return null
        if (!LocalSourcePath.isSafeWriteTarget(folder, COMIC_INFO_FILE) || folder.findFile(COMIC_INFO_FILE) != null) {
            return null
        }
        val rawParent = LocalSourcePath.rawFileOrNull(folder)
        var createdSafUri: android.net.Uri? = null
        val file = if (rawParent != null) {
            val raw = LocalSourcePath.resolveSafeDirectChildFile(rawParent, COMIC_INFO_FILE) ?: return null
            if (!raw.createNewFile()) return null
            folder.findFile(COMIC_INFO_FILE)
        } else {
            // UniFile.createFile can return an existing document. Only write and clean up a newly created one.
            val uri = DocumentsContract.createDocument(context.contentResolver, folder.uri, "text/xml", COMIC_INFO_FILE)
                ?: return null
            createdSafUri = uri
            folder.findFile(COMIC_INFO_FILE)?.takeIf { it.uri == uri }.also { matched ->
                if (matched == null) {
                    runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                }
            }
        } ?: return null
        if (!LocalSourcePath.isContainedChild(folder, file, expectedName = COMIC_INFO_FILE)) {
            if (createdSafUri != null) {
                runCatching { DocumentsContract.deleteDocument(context.contentResolver, createdSafUri) }
            } else {
                runCatching { file.delete() }
            }
            return null
        }
        try {
            file.openOutputStream().use { it.write(bytes) }
            val written = file.openInputStream().use { readBoundedMetadataBytes(it, maxMetadataBytes) }
            if (!written.contentEquals(bytes)) throw IOException("Incomplete ComicInfo.xml write")
            return file
        } catch (e: Throwable) {
            runCatching { file.delete() }.exceptionOrNull()?.let { cleanup ->
                if (cleanup !== e) e.addSuppressed(cleanup)
            }
            throw e
        }
    }

    private fun <T> getComicInfoForChapter(chapter: UniFile, block: (InputStream) -> T): T? {
        return if (chapter.isDirectory) {
            val comicInfo = chapter.findFile(COMIC_INFO_FILE)?.takeIf {
                it.isFile && LocalSourcePath.isContainedChild(chapter, it, expectedName = COMIC_INFO_FILE)
            }
            comicInfo?.openInputStream()?.use(block)
        } else {
            var result: T? = null
            val found = archiveComicInfoReader(chapter) { stream ->
                result = block(stream)
            }
            if (found) result else null
        }
    }

    private fun copyComicInfoFileFromChapters(
        chapters: List<UniFile>,
        mangaUrl: String,
        inspected: MutableMap<String, ComicInfo?>?,
    ): ComicInfo? {
        var readError: Exception? = null
        for (chapter in chapters) {
            val entry = try {
                getComicInfoForChapter(chapter) { stream ->
                    val bytes = readBoundedMetadataBytes(stream, maxMetadataBytes)
                    comicInfoParser(bytes) to bytes
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                readError = e
                continue
            }
            inspected?.put(chapter.uri.toString(), entry?.first)
            if (entry == null) continue
            val (info, bytes) = entry
            if (!info.hasSeriesDetails()) continue
            if (writeNewComicInfo(mangaUrl, bytes) == null) throw IOException("Cannot create series ComicInfo.xml")
            return info
        }
        // A failed inspection is not evidence that every chapter lacks metadata.
        if (readError != null) throw readError
        return null
    }

    private fun ComicInfo.hasSeriesDetails(): Boolean = listOf(
        series?.value, summary?.value, writer?.value, penciller?.value, inker?.value, colorist?.value,
        letterer?.value, coverArtist?.value, genre?.value, tags?.value, categories?.value, publishingStatus?.value,
    ).any { !it.isNullOrBlank() }

    private fun parseComicInfo(stream: InputStream): ComicInfo {
        val bytes = readBoundedMetadataBytes(stream, maxMetadataBytes)
        return comicInfoParser(bytes)
    }

    private fun setMangaDetailsFromComicInfoFile(stream: InputStream, manga: SManga) {
        manga.copyFromComicInfo(parseComicInfo(stream))
    }

    private fun setChapterDetails(comicInfo: ComicInfo, chapter: SChapter) {
        comicInfo.title?.let { chapter.name = it.value }
        comicInfo.number?.value?.toFloatOrNull()?.let { chapter.chapter_number = it }
        comicInfo.translator?.let { chapter.scanlator = it.value }
    }

    // Chapters
    fun getChapterFiles(mangaUrl: String): List<UniFile> {
        if (!LocalSourcePath.isValidSegment(mangaUrl)) {
            return emptyList()
        }
        return fileSystem.getFilesInMangaDirectory(mangaUrl)
            .filter { LocalSourcePath.isValidSegment(it.name.orEmpty()) }
            .filter { it.isDirectory || Archive.isSupported(it) || it.extension.equals("epub", true) }
    }

    private suspend fun getChapterList(
        manga: SManga,
        inspected: Map<String, ComicInfo?>,
    ): List<SChapter> = withIOContext {
        val chapters = getChapterFiles(manga.url)
            .sortedWith { f1, f2 ->
                f1.name.orEmpty().compareToCaseInsensitiveNaturalOrder(f2.name.orEmpty())
            }
            .map { chapterFile ->
                SChapter.create().apply {
                    url = "${manga.url}/${chapterFile.name}"
                    name = if (chapterFile.isDirectory) {
                        chapterFile.name
                    } else {
                        chapterFile.nameWithoutExtension
                    }.orEmpty()
                    date_upload = chapterFile.lastModified()
                    chapter_number = ChapterRecognition
                        .parseChapterNumber(manga.title, this.name, this.chapter_number.toDouble())
                        .toFloat()

                    try {
                        val format = Format.valueOf(chapterFile)
                        if (format is Format.Epub) {
                            format.file.epubReader(context).use { epub ->
                                epub.fillMetadata(manga, this)
                            }
                        } else {
                            val key = chapterFile.uri.toString()
                            val info = if (key in inspected) {
                                inspected[key]
                            } else {
                                getComicInfoForChapter(chapterFile, ::parseComicInfo)
                            }
                            if (info != null) setChapterDetails(info, this)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Error) {
                        throw e
                    } catch (e: Throwable) {
                        logcat(LogPriority.WARN, e) {
                            "Error reading local chapter metadata for ${chapterFile.name}"
                        }
                    }
                }
            }
            .sortedWith { c1, c2 ->
                c2.name.compareToCaseInsensitiveNaturalOrder(c1.name)
            }

        val cover = coverManager.find(manga.url)
        if (cover != null) {
            manga.thumbnail_url = cover.uri.toString()
        } else {
            chapters.lastOrNull()?.let { updateCover(it, manga) }
        }

        chapters
    }

    // Filters
    override fun getFilterList() = FilterList(OrderBy.Popular(context))

    // Unused stuff
    override suspend fun getPageList(chapter: SChapter): List<Page> = throw UnsupportedOperationException("Unused")

    fun getFormat(chapter: SChapter): Format = resolveFormat(chapter, expectedMangaUrl = null)

    fun getFormat(chapter: SChapter, expectedMangaUrl: String): Format =
        resolveFormat(chapter, expectedMangaUrl = expectedMangaUrl)

    private fun resolveFormat(chapter: SChapter, expectedMangaUrl: String?): Format {
        try {
            val chapterFile = fileSystem.getChapterFile(chapter.url, expectedMangaUrl)
                ?: throw Exception(context.stringResource(MR.strings.chapter_not_found))
            return Format.valueOf(chapterFile)
        } catch (e: Format.UnknownFormatException) {
            throw Exception(context.stringResource(MR.strings.local_invalid_format))
        } catch (e: Exception) {
            throw e
        }
    }

    private fun updateCover(chapter: SChapter, manga: SManga): UniFile? {
        return try {
            when (val format = getFormat(chapter, manga.url)) {
                is Format.Directory -> {
                    val entry = format.file.listFiles()
                        ?.sortedWith { f1, f2 ->
                            f1.name.orEmpty().compareToCaseInsensitiveNaturalOrder(
                                f2.name.orEmpty(),
                            )
                        }
                        ?.find {
                            !it.isDirectory &&
                                !it.name.orEmpty().startsWith('.') &&
                                LocalSourcePath.isContainedChild(format.file, it) &&
                                ImageUtil.isImage(it.name) { it.openInputStream() }
                        }

                    entry?.let { coverManager.createIfMissing(manga, it.openInputStream()) }
                }
                is Format.Archive -> {
                    format.file.archiveReader(context).use { reader ->
                        val entryName = findArchiveCoverEntryName(reader)
                        entryName?.let { name ->
                            reader.getInputStream(name)?.use { stream ->
                                coverManager.createIfMissing(manga, stream)
                            }
                        }
                    }
                }
                is Format.Epub -> {
                    format.file.epubReader(context).use { epub ->
                        var probeCount = 0
                        val entry = epub.getCoverImagePath { path ->
                            if (++probeCount > ArchiveReader.MAX_IMAGE_PROBES) {
                                throw IOException("EPUB cover probe limit exceeded (${ArchiveReader.MAX_IMAGE_PROBES})")
                            }
                            epub.getInputStream(path)?.use { ImageUtil.findImageType(it) } != null
                        }

                        entry?.let {
                            epub.getInputStream(it)?.use { stream -> coverManager.createIfMissing(manga, stream) }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Error) {
            throw e
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Error updating cover for ${manga.title}" }
            null
        }
    }

    companion object {
        const val ID = 0L
        const val LEGACY_CAPTURE_URL_FILE = ".yakuyomi_manga.json"
        const val HELP_URL = "https://mihon.app/docs/guides/local-source/"
        const val MAX_METADATA_BYTES = 1 * 1024 * 1024

        private val legacyDetailKeys = MangaDetails.serializer().descriptor.elementNames.toSet()
        private const val METADATA_READ_BUFFER_BYTES = 8 * 1024
        private val LATEST_THRESHOLD = 7.days.inWholeMilliseconds

        fun readBoundedMetadataBytes(
            stream: InputStream,
            maxBytes: Int = MAX_METADATA_BYTES,
        ): ByteArray {
            require(maxBytes >= 0) { "maxBytes must be non-negative" }
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(METADATA_READ_BUFFER_BYTES)
            var total = 0
            while (true) {
                val remaining = maxBytes - total
                val toRead = minOf(buffer.size.toLong(), remaining.toLong() + 1L).toInt()
                val count = stream.read(buffer, 0, toRead)
                if (count < 0) return output.toByteArray()
                if (count == 0) continue
                if (count > remaining) {
                    throw MetadataTooLargeException(maxBytes)
                }
                output.write(buffer, 0, count)
                total += count
            }
        }

        fun findArchiveCoverEntryName(
            reader: ArchiveReader,
            maxEntries: Int = ArchiveReader.MAX_ENTRIES,
            maxImageProbes: Int = ArchiveReader.MAX_IMAGE_PROBES,
            isImageStream: (InputStream) -> Boolean = { ImageUtil.findImageType(it) != null },
        ): String? {
            require(maxImageProbes >= 0) { "maxImageProbes must be non-negative" }
            var bestName: String? = null
            var probeCount = 0
            reader.forEachEntry(maxEntries) { entry, openCurrentStream ->
                if (!entry.isFile || entry.isTranslationMaterial()) return@forEachEntry
                val currentBest = bestName
                if (currentBest != null && entry.name.compareToCaseInsensitiveNaturalOrder(currentBest) >= 0) {
                    return@forEachEntry
                }
                val isImage = ImageUtil.isImage(entry.name) || run {
                    if (++probeCount > maxImageProbes) {
                        throw IOException("Archive image probe limit exceeded ($maxImageProbes)")
                    }
                    openCurrentStream().use(isImageStream)
                }
                if (isImage) {
                    bestName = entry.name
                }
            }
            return bestName
        }

        private fun parseComicInfoXml(bytes: ByteArray, xml: XML): ComicInfo {
            return AndroidXmlReader(ByteArrayInputStream(bytes), StandardCharsets.UTF_8.name()).use {
                xml.decodeFromReader<ComicInfo>(it)
            }
        }
    }
}

fun Manga.isLocal(): Boolean = source == LocalSource.ID

fun Source.isLocal(): Boolean = id == LocalSource.ID

fun DomainSource.isLocal(): Boolean = id == LocalSource.ID
