package eu.kanade.tachiyomi.data.download

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.translation.DownloadLookupDiagnostic
import eu.kanade.tachiyomi.data.translation.DownloadLookupRootState
import eu.kanade.tachiyomi.data.translation.DownloadLookupScanlatorState
import eu.kanade.tachiyomi.data.translation.diagnosticLookupStringSha256
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.util.lang.Hash.md5
import eu.kanade.tachiyomi.util.storage.DiskUtil
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.storage.displayablePath
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException

/**
 * This class is used to provide the directories where the downloads should be saved.
 * It uses the following path scheme: /<root downloads dir>/<source name>/<manga>/<chapter>
 *
 * @param context the application context.
 */
class DownloadProvider(
    private val context: Context,
    private val storageManager: StorageManager = Injekt.get(),
    private val libraryPreferences: LibraryPreferences = Injekt.get(),
) {

    private val chapterContent = DownloadedChapterContent(context)

    private val downloadsDir: UniFile?
        get() = storageManager.getDownloadsDirectory()

    /**
     * Returns the download directory for a manga. For internal use only.
     *
     * @param mangaTitle the title of the manga to query.
     * @param source the source of the manga.
     */
    internal fun getMangaDir(mangaTitle: String, source: Source): Result<UniFile> {
        val downloadsDir = downloadsDir
        if (downloadsDir == null) {
            logcat(LogPriority.ERROR) { "Failed to create download directory" }
            return Result.failure(
                IOException(context.stringResource(MR.strings.storage_failed_to_create_download_directory)),
            )
        }

        val sourceDirName = getSourceDirName(source)
        val sourceDir = downloadsDir.createDirectory(sourceDirName)
        if (sourceDir == null) {
            val displayablePath = downloadsDir.displayablePath + "/$sourceDirName"
            logcat(LogPriority.ERROR) { "Failed to create source download directory: $displayablePath" }
            return Result.failure(
                IOException(context.stringResource(MR.strings.storage_failed_to_create_directory, displayablePath)),
            )
        }

        val mangaDirName = getMangaDirName(mangaTitle)
        val mangaDir = sourceDir.createDirectory(mangaDirName)
        if (mangaDir == null) {
            val displayablePath = sourceDir.displayablePath + "/$mangaDirName"
            logcat(LogPriority.ERROR) { "Failed to create manga download directory: $displayablePath" }
            return Result.failure(
                IOException(context.stringResource(MR.strings.storage_failed_to_create_directory, displayablePath)),
            )
        }

        return Result.success(mangaDir)
    }

    /**
     * Returns the download directory for a source if it exists.
     *
     * @param source the source to query.
     */
    fun findSourceDir(source: Source): UniFile? {
        return downloadsDir?.findFile(getSourceDirName(source))
    }

    /**
     * Returns the download directory for a manga if it exists.
     *
     * @param mangaTitle the title of the manga to query.
     * @param source the source of the manga.
     */
    fun findMangaDir(mangaTitle: String, source: Source): UniFile? {
        val sourceDir = findSourceDir(source)
        return sourceDir?.findFile(getMangaDirName(mangaTitle))
    }

    /**
     * Returns the download directory for a chapter if it exists.
     *
     * @param chapterName the name of the chapter to query.
     * @param chapterScanlator scanlator of the chapter to query
     * @param mangaTitle the title of the manga to query.
     * @param source the source of the chapter.
     */
    fun findChapterDir(
        chapterName: String,
        chapterScanlator: String?,
        chapterUrl: String,
        mangaTitle: String,
        source: Source,
    ): UniFile? {
        val mangaDir = findMangaDir(mangaTitle, source)
        return findChapterCandidates(mangaDir, chapterName, chapterScanlator, chapterUrl).let { candidates ->
            // Prefer a readable alias (e.g. CBZ beside an old metadata-only folder). Keep the
            // fallback for original-only recovery and metadata operations when no body survives.
            preferredChapterCandidate(candidates)
        }
    }

    /** A fallback-free lookup for download state, queue exclusion, and actual reader pages. */
    fun findReadableDownloadedChapterDir(
        chapterName: String,
        chapterScanlator: String?,
        chapterUrl: String,
        mangaTitle: String,
        source: Source,
    ): UniFile? {
        return findChapterCandidates(findMangaDir(mangaTitle, source), chapterName, chapterScanlator, chapterUrl)
            .firstOrNull(chapterContent::hasReadablePage)
    }

    private fun findChapterCandidates(
        mangaDir: UniFile?,
        chapterName: String,
        chapterScanlator: String?,
        chapterUrl: String,
    ): List<UniFile> {
        return getValidChapterDirNames(chapterName, chapterScanlator, chapterUrl)
            .mapNotNull { mangaDir?.findFile(it) }
            .distinctBy { it.uri }
    }

    private fun preferredChapterCandidate(candidates: List<UniFile>): UniFile? {
        // A single existing path is already the generic metadata/recovery fallback. Only
        // competing aliases need body inspection here; authoritative callers use the resolver above.
        if (candidates.size <= 1) return candidates.firstOrNull()
        return candidates.firstOrNull(chapterContent::hasReadablePage) ?: candidates.firstOrNull()
    }

    /**
     * Returns a list of downloaded directories for the chapters that exist.
     *
     * @param chapters the chapters to query.
     * @param manga the manga of the chapter.
     * @param source the source of the chapter.
     */
    fun findChapterDirs(chapters: List<Chapter>, manga: Manga, source: Source): Pair<UniFile?, List<UniFile>> {
        val mangaDir = findMangaDir(manga.title, source) ?: return null to emptyList()
        val files = mutableListOf<UniFile>()
        val deletedCbzNames = mutableSetOf<String>()
        for (chapter in chapters) {
            val candidates = findChapterCandidates(mangaDir, chapter.name, chapter.scanlator, chapter.url)
            val readable = candidates.filter(chapterContent::hasReadablePage)
            val targets = readable.ifEmpty { candidates.take(1) }
            files.addAll(targets)
            targets.forEach { target ->
                val name = target.name
                if (target.isFile && name != null && name.endsWith(".cbz", ignoreCase = true)) {
                    deletedCbzNames.add(name)
                }
            }
        }
        if (deletedCbzNames.isNotEmpty()) {
            mangaDir.listFiles().orEmpty()
                .filter { sibling ->
                    val name = sibling.name
                    sibling.isFile && name != null && deletedCbzNames.any { cbz ->
                        name.startsWith("$cbz.yomitori-original-") && name.endsWith(".bak")
                    }
                }
                .forEach { files.add(it) }
        }
        return mangaDir to files.distinctBy { it.uri }
    }

    /**
     * Returns the download directory name for a source.
     *
     * @param source the source to query.
     */
    fun getSourceDirName(
        source: Source,
        disallowNonAsciiFilenames: Boolean = libraryPreferences.disallowNonAsciiFilenames.get(),
    ): String {
        return DiskUtil.buildValidFilename(
            source.toString(),
            disallowNonAscii = disallowNonAsciiFilenames,
        )
    }

    /**
     * Returns the download directory name for a manga.
     *
     * @param mangaTitle the title of the manga to query.
     */
    fun getMangaDirName(
        mangaTitle: String,
        disallowNonAsciiFilenames: Boolean = libraryPreferences.disallowNonAsciiFilenames.get(),
    ): String {
        return DiskUtil.buildValidFilename(
            mangaTitle,
            disallowNonAscii = disallowNonAsciiFilenames,
        )
    }

    /**
     * Returns the chapter directory name for a chapter.
     *
     * @param chapterName the name of the chapter to query.
     * @param chapterScanlator scanlator of the chapter to query.
     * @param chapterUrl url of the chapter to query.
     */
    fun getChapterDirName(
        chapterName: String,
        chapterScanlator: String?,
        chapterUrl: String,
        disallowNonAsciiFilenames: Boolean = libraryPreferences.disallowNonAsciiFilenames.get(),
    ): String {
        var dirName = sanitizeChapterName(chapterName)
        if (!chapterScanlator.isNullOrBlank()) {
            dirName = chapterScanlator + "_" + dirName
        }
        // Subtract 7 bytes for hash and underscore, 4 bytes for .cbz
        dirName = DiskUtil.buildValidFilename(dirName, DiskUtil.MAX_FILE_NAME_BYTES - 11, disallowNonAsciiFilenames)
        dirName += "_" + md5(chapterUrl).take(6)
        return dirName
    }

    /**
     * Returns list of names that might have been previously used as
     * the directory name for a chapter.
     * Add to this list if naming pattern ever changes.
     *
     * @param chapterName the name of the chapter to query.
     * @param chapterScanlator scanlator of the chapter to query.
     * @param chapterUrl url of the chapter to query.
     */
    private fun getLegacyChapterDirNames(
        chapterName: String,
        chapterScanlator: String?,
        chapterUrl: String,
        disallowNonAsciiFilenames: Boolean,
    ): List<String> {
        val sanitizedChapterName = sanitizeChapterName(chapterName)
        val chapterNameV1 = DiskUtil.buildValidFilename(
            when {
                !chapterScanlator.isNullOrBlank() -> "${chapterScanlator}_$sanitizedChapterName"
                else -> sanitizedChapterName
            },
        )

        // Get the filename that would be generated if the user were
        // using the other value for the disallow non-ASCII
        // filenames setting. This ensures that chapters downloaded
        // before the user changed the setting can still be found.
        val otherChapterDirName =
            getChapterDirName(
                chapterName,
                chapterScanlator,
                chapterUrl,
                !disallowNonAsciiFilenames,
            )

        return buildList(3) {
            // Chapter name without hash (unable to handle duplicate
            // chapter names)
            add(chapterNameV1)
            add(otherChapterDirName)
            add("${otherChapterDirName}_dl")
        }
    }

    /**
     * Return the new name for the chapter (in case it's empty or blank)
     *
     * @param chapterName the name of the chapter
     */
    private fun sanitizeChapterName(chapterName: String): String {
        return chapterName.ifBlank {
            "Chapter"
        }
    }

    fun isChapterDirNameChanged(oldChapter: Chapter, newChapter: Chapter): Boolean {
        return getChapterDirName(oldChapter.name, oldChapter.scanlator, oldChapter.url) !=
            getChapterDirName(newChapter.name, newChapter.scanlator, newChapter.url)
    }

    /**
     * Returns valid downloaded chapter directory names.
     *
     * @param chapter the domain chapter object.
     */
    fun getValidChapterDirNames(
        chapterName: String,
        chapterScanlator: String?,
        chapterUrl: String,
        disallowNonAsciiFilenames: Boolean = libraryPreferences.disallowNonAsciiFilenames.get(),
    ): List<String> {
        val chapterDirName = getChapterDirName(chapterName, chapterScanlator, chapterUrl, disallowNonAsciiFilenames)
        val legacyChapterDirNames =
            getLegacyChapterDirNames(chapterName, chapterScanlator, chapterUrl, disallowNonAsciiFilenames)

        return buildList {
            // Folder of images
            add(chapterDirName)
            // Archived chapters
            add("$chapterDirName.cbz")

            // A fresh body can coexist with an older metadata-only canonical container.
            // Neither downloading nor publishing may relocate that existing user container.
            add("${chapterDirName}_dl")
            add("${chapterDirName}_dl.cbz")

            // any legacy names
            legacyChapterDirNames.forEach {
                add(it)
                add("$it.cbz")
            }
        }
    }

    /**
     * Current read-only lookup, not the lookup that originally selected the Reader's loader.
     * Existing naming rules and alias order are reused with one frozen ASCII preference. No
     * directory creation, cache invalidation, journal recovery, image decode, or inference occurs.
     * Body presence has the normal resolver's limited name/header semantics, not full decode proof.
     */
    internal fun captureReadOnlyDiagnosticLookup(
        chapterName: String,
        chapterScanlator: String?,
        chapterUrl: String,
        mangaTitle: String,
        source: Source,
    ): DownloadLookupDiagnostic {
        val disallowNonAscii = libraryPreferences.disallowNonAsciiFilenames.get()
        val sourceName = getSourceDirName(source, disallowNonAscii)
        val mangaName = getMangaDirName(mangaTitle, disallowNonAscii)
        val candidates = getValidChapterDirNames(chapterName, chapterScanlator, chapterUrl, disallowNonAscii)
        val root = storageManager.peekDownloadsDirectory()
        val rootUri = root?.uri
        val sourceDirectory = root?.findFile(sourceName)?.takeIf { it.isDirectory }
        val mangaDirectory = sourceDirectory?.findFile(mangaName)?.takeIf { it.isDirectory }
        val match = probeReadOnlyDownloadCandidates(
            candidates,
            find = { mangaDirectory?.findFile(it) },
            identity = { it.uri },
            readable = chapterContent::hasReadablePage,
        )
        check(
            storageManager.peekDownloadsDirectory()?.uri == rootUri &&
                libraryPreferences.disallowNonAsciiFilenames.get() == disallowNonAscii,
        ) { "Diagnostic download lookup changed" }
        return DownloadLookupDiagnostic(
            rootState = if (root == null) DownloadLookupRootState.ABSENT else DownloadLookupRootState.PRESENT,
            rootUriSha256 = rootUri?.toString()?.let(::diagnosticLookupStringSha256),
            sourceFolderNameSha256 = diagnosticLookupStringSha256(sourceName),
            mangaFolderNameSha256 = diagnosticLookupStringSha256(mangaName),
            chapterNameSha256 = diagnosticLookupStringSha256(chapterName),
            chapterUrlSha256 = diagnosticLookupStringSha256(chapterUrl),
            scanlatorState = when {
                chapterScanlator == null -> DownloadLookupScanlatorState.NULL
                chapterScanlator.isBlank() -> DownloadLookupScanlatorState.BLANK
                else -> DownloadLookupScanlatorState.VALUE
            },
            scanlatorSha256 = chapterScanlator?.let(::diagnosticLookupStringSha256),
            disallowNonAscii = disallowNonAscii,
            orderedCandidateNameSha256 = candidates.map(::diagnosticLookupStringSha256),
            found = match.found,
            readable = match.firstReadableCandidateOrdinal != null,
            firstReadableCandidateOrdinal = match.firstReadableCandidateOrdinal,
        )
    }

    /** Same metadata/recovery candidate preference as findChapterDir, without creating storage. */
    internal fun findChapterDirReadOnly(
        chapterName: String,
        chapterScanlator: String?,
        chapterUrl: String,
        mangaTitle: String,
        source: Source,
    ): UniFile? {
        val disallowNonAscii = libraryPreferences.disallowNonAsciiFilenames.get()
        val root = storageManager.peekDownloadsDirectory()
        val rootUri = root?.uri
        val sourceDirectory = root?.findFile(getSourceDirName(source, disallowNonAscii))?.takeIf { it.isDirectory }
        val mangaDirectory = sourceDirectory?.findFile(getMangaDirName(mangaTitle, disallowNonAscii))
            ?.takeIf { it.isDirectory }
        val candidates = getValidChapterDirNames(chapterName, chapterScanlator, chapterUrl, disallowNonAscii)
            .mapNotNull { mangaDirectory?.findFile(it) }
            .distinctBy { it.uri }
        val preferred = preferredChapterCandidate(candidates)
        check(
            storageManager.peekDownloadsDirectory()?.uri == rootUri &&
                libraryPreferences.disallowNonAsciiFilenames.get() == disallowNonAscii,
        ) { "Diagnostic chapter lookup changed" }
        return preferred
    }
}
