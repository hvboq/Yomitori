package eu.kanade.tachiyomi.data.download

import android.content.ContentResolver
import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.data.translation.TranslationCache
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import eu.kanade.tachiyomi.util.system.cancelNotification
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.runBlocking
import logcat.LogPriority
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.storage.extension
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import tachiyomi.source.local.io.LocalSourcePath
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.EnumSet
import java.util.UUID

/**
 * This class is used to manage chapter downloads in the application. It must be instantiated once
 * and retrieved through dependency injection. You can use this class to queue new chapters or query
 * downloaded chapters.
 */
class DownloadManager(
    private val context: Context,
    private val provider: DownloadProvider = Injekt.get(),
    private val cache: DownloadCache = Injekt.get(),
    private val getCategories: GetCategories = Injekt.get(),
    private val sourceManager: SourceManager = Injekt.get(),
    private val downloadPreferences: DownloadPreferences = Injekt.get(),
    private val getChapter: GetChapter = Injekt.get(),
    private val downloader: Downloader = Downloader(context, provider, cache),
    private val pendingDeleter: DownloadPendingDeleter = DownloadPendingDeleter(context),
    private val startDownloadJob: (Boolean) -> Unit = { retryErrors ->
        DownloadJob.start(context, retryErrors = retryErrors)
    },
    private val cancelErrorNotification: () -> Unit = {
        context.cancelNotification(Notifications.ID_DOWNLOAD_CHAPTER_ERROR)
    },
) {

    val isRunning: Boolean
        get() = downloader.isRunning

    val queueState
        get() = downloader.queueState

    suspend fun awaitInitialization() = downloader.awaitInitialization()

    // For use by DownloadService only
    fun downloaderStart(retryErrors: Boolean = true) = downloader.start(retryErrors)
    fun downloaderStop(reason: String? = null) = downloader.stop(reason)

    internal fun reserveWorker(workId: UUID, submit: () -> Unit) = downloader.reserveWorker(workId, submit)
    internal fun claimWorker(workId: UUID, runAttemptCount: Int, parentJob: Job) =
        downloader.claimWorker(workId, runAttemptCount, parentJob)
    internal fun startWorker(session: Downloader.WorkerSession, retryErrors: Boolean, stopReason: () -> String?) =
        downloader.startWorker(session, retryErrors, stopReason)
    internal fun stopWorker(session: Downloader.WorkerSession, reason: String) = downloader.stopWorker(session, reason)
    internal suspend fun awaitWorker(session: Downloader.WorkerSession) = downloader.awaitWorker(session)
    internal suspend fun finishWorker(session: Downloader.WorkerSession) = downloader.finishWorker(session)

    val isDownloaderRunning
        get() = DownloadJob.isRunningFlow(context)

    /**
     * Tells the downloader to begin downloads.
     */
    fun startDownloads() {
        if (downloader.isRunning) {
            downloader.retryFailedDownloads(null)
            return
        }

        DownloadJob.start(context)
    }

    fun retryFailedDownloads(downloads: List<Download>) {
        retryFailedChapters(downloads.map { it.chapter.id })
    }

    fun retryFailedChapters(chapterIds: Collection<Long>) {
        val ids = chapterIds.toSet()
        if (ids.isEmpty()) return
        queueState.value
            .asSequence()
            .filter { it.chapter.id in ids && it.status == Download.State.ERROR }
            .groupBy { it.manga.id }
            .forEach { (mangaId, items) ->
                pendingDeleter.removeChapters(items.map { it.chapter.id }, mangaId)
            }
        val shouldStart = downloader.retryFailedDownloads(ids)
        if (queueState.value.none { it.status == Download.State.ERROR }) {
            cancelErrorNotification()
        }
        if (shouldStart) {
            startDownloadJob(false)
        }
    }

    fun retryAllFailedDownloads() {
        queueState.value
            .asSequence()
            .filter { it.status == Download.State.ERROR }
            .groupBy { it.manga.id }
            .forEach { (mangaId, items) ->
                pendingDeleter.removeChapters(items.map { it.chapter.id }, mangaId)
            }
        val (shouldStart, initPending) = synchronized(downloader) {
            val pending = downloader.isInitializationPending
            downloader.retryFailedDownloads(null) to pending
        }
        cancelErrorNotification()
        if (!downloader.isRunning && initPending) {
            startDownloadJob(true)
        } else if (shouldStart) {
            startDownloadJob(false)
        }
    }

    /**
     * Tells the downloader to pause downloads.
     */
    fun pauseDownloads() {
        downloader.pause()
        downloader.stop()
    }

    /**
     * Empties the download queue.
     */
    fun clearQueue() {
        downloader.clearQueue()
        downloader.stop()
    }

    /**
     * Returns the download from queue if the chapter is queued for download
     * else it will return null which means that the chapter is not queued for download
     *
     * @param chapterId the chapter to check.
     */
    fun getQueuedDownloadOrNull(chapterId: Long): Download? {
        return queueState.value.find { it.chapter.id == chapterId }
    }

    fun startDownloadNow(chapterId: Long) {
        val existingDownload = getQueuedDownloadOrNull(chapterId)
        // If not in queue try to start a new download
        val toAdd = existingDownload ?: runBlocking { Download.fromChapterId(chapterId) } ?: return
        if (
            existingDownload == null &&
            provider.findReadableDownloadedChapterDir(
                toAdd.chapter.name,
                toAdd.chapter.scanlator,
                toAdd.chapter.url,
                toAdd.manga.title,
                toAdd.source,
            ) != null
        ) {
            return
        }
        pendingDeleter.removeChapters(listOf(toAdd.chapter.id), toAdd.manga.id)
        val shouldStart = downloader.moveToFrontOrEnqueue(toAdd)
        if (queueState.value.none { it.status == Download.State.ERROR }) {
            cancelErrorNotification()
        }
        if (shouldStart && !downloader.isRunning) {
            startDownloadJob(false)
        }
    }

    /**
     * Reorders the download queue.
     *
     * @param downloads value to set the download queue to
     */
    fun reorderQueue(downloads: List<Download>) {
        downloader.updateQueue(downloads)
    }

    /**
     * Tells the downloader to enqueue the given list of chapters.
     *
     * @param manga the manga of the chapters.
     * @param chapters the list of chapters to enqueue.
     * @param autoStart whether to start the downloader after enqueing the chapters.
     */
    fun downloadChapters(manga: Manga, chapters: List<Chapter>, autoStart: Boolean = true) {
        if (chapters.isNotEmpty()) {
            pendingDeleter.removeChapters(chapters.map { it.id }, manga.id)
        }
        downloader.queueChapters(manga, chapters, autoStart)
    }

    /** Explicit reader action: enqueue a new chapter or retry its error without retrying others. */
    @Synchronized
    fun downloadChapterForReader(manga: Manga, chapter: Chapter) {
        pendingDeleter.removeChapters(listOf(chapter.id), manga.id)
        val existing = getQueuedDownloadOrNull(chapter.id)
        val readyToRun = if (existing == null) {
            downloader.queueChapters(manga, listOf(chapter), autoStart = false)
            getQueuedDownloadOrNull(chapter.id) != null
        } else {
            existing.status == Download.State.QUEUE || downloader.retryFailedChapter(chapter.id)
        }
        if (readyToRun && !downloader.isRunning) {
            DownloadJob.start(context, retryErrors = false)
        }
    }

    /**
     * Tells the downloader to enqueue the given list of downloads at the start of the queue.
     *
     * @param downloads the list of downloads to enqueue.
     */
    fun addDownloadsToStartOfQueue(downloads: List<Download>) {
        if (downloads.isEmpty()) return
        val filtered = downloads.filter { download ->
            getQueuedDownloadOrNull(download.chapter.id) != null ||
                provider.findReadableDownloadedChapterDir(
                    download.chapter.name,
                    download.chapter.scanlator,
                    download.chapter.url,
                    download.manga.title,
                    download.source,
                ) == null
        }
        if (filtered.isEmpty()) return
        filtered.groupBy { it.manga.id }.forEach { (mangaId, items) ->
            pendingDeleter.removeChapters(items.map { it.chapter.id }, mangaId)
        }
        if (downloader.prependDownloads(filtered) && !downloader.isRunning) {
            DownloadJob.start(context, retryErrors = false)
        }
    }

    /**
     * Builds the page list of a downloaded chapter.
     *
     * @param source the source of the chapter.
     * @param manga the manga of the chapter.
     * @param chapter the downloaded chapter.
     * @return the list of pages from the chapter.
     */
    fun buildPageList(source: Source, manga: Manga, chapter: Chapter): List<Page> {
        val chapterDir = provider.findReadableDownloadedChapterDir(
            chapter.name,
            chapter.scanlator,
            chapter.url,
            manga.title,
            source,
        )
        val files = chapterDir?.listFiles().orEmpty()
            .filter {
                !it.name.orEmpty().startsWith('.') &&
                    it.isFile &&
                    ImageUtil.isImage(it.name) { it.openInputStream() }
            }

        if (files.isEmpty()) {
            throw Exception(context.stringResource(MR.strings.page_list_empty_error))
        }

        return files.sortedWith { f1, f2 ->
            f1.name.orEmpty().compareToCaseInsensitiveNaturalOrder(f2.name.orEmpty())
        }
            .mapIndexed { i, file ->
                Page(i, uri = file.uri).apply { status = Page.State.Ready }
            }
    }

    /**
     * Returns true if the chapter is downloaded.
     *
     * @param chapterName the name of the chapter to query.
     * @param chapterScanlator scanlator of the chapter to query
     * @param mangaTitle the title of the manga to query.
     * @param sourceId the id of the source of the chapter.
     * @param skipCache whether to skip the directory cache and check in the filesystem.
     */
    fun isChapterDownloaded(
        chapterName: String,
        chapterScanlator: String?,
        chapterUrl: String,
        mangaTitle: String,
        sourceId: Long,
        skipCache: Boolean = false,
    ): Boolean {
        return cache.isChapterDownloaded(chapterName, chapterScanlator, chapterUrl, mangaTitle, sourceId, skipCache)
    }

    /**
     * Returns the amount of downloaded chapters.
     */
    fun getDownloadCount(): Int {
        return cache.getTotalDownloadCount()
    }

    /**
     * Returns the amount of downloaded chapters for a manga.
     *
     * @param manga the manga to check.
     */
    fun getDownloadCount(manga: Manga): Int {
        return cache.getDownloadCount(manga)
    }

    fun cancelQueuedDownloads(downloads: List<Download>) {
        removeFromDownloadQueue(downloads.map { it.chapter })
    }

    /**
     * Deletes the directories of a list of downloaded chapters.
     *
     * @param chapters the list of chapters to delete.
     * @param manga the manga of the chapters.
     * @param source the source of the chapters.
     */
    fun deleteChapters(chapters: List<Chapter>, manga: Manga, source: Source) {
        launchIO {
            deleteChaptersInternal(chapters, manga, source)
        }
    }

    private suspend fun deleteChaptersInternal(chapters: List<Chapter>, manga: Manga, source: Source) {
        val filteredChapters = getChaptersToDelete(chapters, manga)
        if (filteredChapters.isEmpty()) {
            return
        }

        val draining = removeFromDownloadQueue(filteredChapters)
        draining.forEach { it.join() }

        val chapterIds = filteredChapters.map { it.id }
        val translationManager = Injekt.get<TranslationManager>()
        translationManager.cancelActiveForDeletion(chapterIds)

        val (mangaDir, chapterDirs) = provider.findChapterDirs(filteredChapters, manga, source)
        chapterDirs.forEach { deleteDownloadTargetSafely(mangaDir, it) }
        // Yakuyomi：檔案沒了 → 本 session 記下的「翻成」「夜讀做完」作廢（同 session 重下載時章節列才不會亮著舊狀態）
        translationManager.forgetChapterOutputs(chapterIds)
        cache.removeChapters(filteredChapters, manga)
        Injekt.get<TranslationCache>().invalidate(manga.id) // 已翻章可能被刪 → 失效該本書庫徽章

        // Delete manga directory if empty
        if (mangaDir?.listFiles()?.isEmpty() == true &&
            queueState.value.none { it.manga.id == manga.id }
        ) {
            deleteMangaInternal(manga, source, removeQueued = false)
        }
    }

    /**
     * Deletes the directory of a downloaded manga.
     *
     * @param manga the manga to delete.
     * @param source the source of the manga.
     * @param removeQueued whether to also remove queued downloads.
     */
    fun deleteManga(manga: Manga, source: Source, removeQueued: Boolean = true) {
        launchIO {
            deleteMangaInternal(manga, source, removeQueued)
        }
    }

    private suspend fun deleteMangaInternal(manga: Manga, source: Source, removeQueued: Boolean) {
        if (removeQueued) {
            val draining = removeMangaFromDownloadQueue(manga)
            draining.forEach { it.join() }
        } else if (queueState.value.any { it.manga.id == manga.id }) {
            return
        }
        val translationManager = Injekt.get<TranslationManager>()
        if (removeQueued) {
            translationManager.cancelActiveMangaForDeletion(manga.id)
        }

        val sourceDir = provider.findSourceDir(source)
        val mangaDir = provider.findMangaDir(manga.title, source)
        if (!removeQueued &&
            (queueState.value.any { it.manga.id == manga.id } || mangaDir?.listFiles()?.isEmpty() == false)
        ) {
            return
        }
        if (!removeQueued) {
            translationManager.cancelActiveMangaForDeletion(manga.id)
        }
        mangaDir?.let { deleteDownloadTargetSafely(sourceDir, it) }
        cache.removeManga(manga)
        translationManager.forgetMangaOutputs(manga.id)
        Injekt.get<TranslationCache>().invalidate(manga.id) // 整本刪 → 失效該本書庫徽章
        // 設定 › 夜讀「儲存空間」的結果裡這本的夜讀檔已經不在：下次進設定頁時拿掉
        translationManager.nightStorage.forgetManga(manga)

        // Delete source directory if empty
        if (sourceDir?.listFiles()?.isEmpty() == true &&
            queueState.value.none { it.source.id == source.id }
        ) {
            if (deleteDownloadTargetSafely(sourceDir.parentFile, sourceDir)) {
                cache.removeSource(source)
            }
        }
    }

    private fun removeFromDownloadQueue(chapters: List<Chapter>): List<Job> {
        val chapterIds = chapters.mapTo(mutableSetOf()) { it.id }
        return synchronized(downloader) {
            val wasRunning = downloader.isRunning
            val hadChapters = queueState.value.any { it.chapter.id in chapterIds }
            val cancelledBefore = downloader.snapshotDrainingGenerations()
            val cancelledNow = if (wasRunning && hadChapters) {
                val active = downloader.snapshotActiveGenerations()
                downloader.pauseForMutation()
                active
            } else {
                emptyList()
            }
            downloader.removeFromQueue(chapters)
            if (wasRunning && hadChapters) {
                if (queueState.value.isEmpty() || !downloader.start(retryErrors = false)) {
                    downloader.stop()
                }
            }
            (cancelledBefore + cancelledNow).distinct()
        }
    }

    private fun removeMangaFromDownloadQueue(manga: Manga): List<Job> {
        return synchronized(downloader) {
            val wasRunning = downloader.isRunning
            val hadManga = queueState.value.any { it.manga.id == manga.id }
            val cancelledBefore = downloader.snapshotDrainingGenerations()
            val cancelledNow = if (wasRunning && hadManga) {
                val active = downloader.snapshotActiveGenerations()
                downloader.pauseForMutation()
                active
            } else {
                emptyList()
            }
            downloader.removeFromQueue(manga)
            if (wasRunning && hadManga) {
                if (queueState.value.isEmpty() || !downloader.start(retryErrors = false)) {
                    downloader.stop()
                }
            }
            (cancelledBefore + cancelledNow).distinct()
        }
    }

    /**
     * Adds a list of chapters to be deleted later.
     *
     * @param chapters the list of chapters to delete.
     * @param manga the manga of the chapters.
     */
    suspend fun enqueueChaptersToDelete(chapters: List<Chapter>, manga: Manga) {
        pendingDeleter.addChapters(getChaptersToDelete(chapters, manga), manga)
    }

    /**
     * Triggers the execution of the deletion of pending chapters.
     */
    fun deletePendingChapters() {
        launchIO {
            val pendingChapters = pendingDeleter.peekPendingChapters()
            for ((manga, chapters) in pendingChapters) {
                val source = sourceManager.get(manga.source) ?: continue
                pendingDeleter.removeChapters(chapters.map { it.id }, manga.id)
                val currentChapters = chapters.mapNotNull { entry ->
                    getChapter.await(entry.id)?.takeIf { it.read }
                }
                if (currentChapters.isNotEmpty()) {
                    deleteChaptersInternal(currentChapters, manga, source)
                }
            }
        }
    }

    /**
     * Renames source download folder
     *
     * @param oldSource the old source.
     * @param newSource the new source.
     */
    fun renameSource(oldSource: Source, newSource: Source) {
        val oldFolder = provider.findSourceDir(oldSource) ?: return
        val newName = provider.getSourceDirName(newSource)

        if (oldFolder.name == newName) return

        val capitalizationChanged = oldFolder.name.equals(newName, ignoreCase = true)
        if (capitalizationChanged) {
            val tempName = newName + Downloader.TMP_DIR_SUFFIX
            if (!oldFolder.renameTo(tempName)) {
                logcat(LogPriority.ERROR) { "Failed to rename source download folder: ${oldFolder.name}" }
                return
            }
        }

        if (oldFolder.renameTo(newName)) {
            cache.invalidateCache()
        } else {
            logcat(LogPriority.ERROR) { "Failed to rename source download folder: ${oldFolder.name}" }
        }
    }

    /**
     * Renames manga download folder
     *
     * @param manga the manga
     * @param newTitle the new manga title.
     */
    suspend fun renameManga(manga: Manga, newTitle: String) {
        val source = sourceManager.getOrStub(manga.source)
        val oldName = provider.getMangaDirName(manga.title)
        val newName = provider.getMangaDirName(newTitle)
        if (oldName == newName) return

        // just to be safe, don't allow downloads or translations for this manga while renaming it
        removeMangaFromDownloadQueue(manga).forEach { it.join() }
        Injekt.get<TranslationManager>().cancelActiveMangaForDeletion(manga.id)

        val oldFolder = provider.findMangaDir(manga.title, source) ?: return
        if (oldFolder.name == newName) return

        val capitalizationChanged = oldFolder.name.equals(newName, ignoreCase = true)
        if (capitalizationChanged) {
            val tempName = newName + Downloader.TMP_DIR_SUFFIX
            if (!oldFolder.renameTo(tempName)) {
                logcat(LogPriority.ERROR) { "Failed to rename manga download folder: ${oldFolder.name}" }
                return
            }
        }

        if (oldFolder.renameTo(newName)) {
            cache.renameManga(manga, oldFolder, newTitle)
            Injekt.get<TranslationCache>().invalidate(manga.id)
        } else {
            logcat(LogPriority.ERROR) { "Failed to rename manga download folder: ${oldFolder.name}" }
        }
    }

    /**
     * Renames an already downloaded chapter
     *
     * @param source the source of the manga.
     * @param manga the manga of the chapter.
     * @param oldChapter the existing chapter with the old name.
     * @param newChapter the target chapter with the new name.
     */
    suspend fun renameChapter(source: Source, manga: Manga, oldChapter: Chapter, newChapter: Chapter) {
        val oldNames = provider.getValidChapterDirNames(oldChapter.name, oldChapter.scanlator, oldChapter.url)
        removeFromDownloadQueue(listOf(oldChapter, newChapter)).forEach { it.join() }
        Injekt.get<TranslationManager>().cancelActiveForDeletion(listOf(oldChapter.id, newChapter.id))

        val mangaDir = provider.getMangaDir(manga.title, source).getOrElse { e ->
            logcat(LogPriority.ERROR, e) { "Manga download folder doesn't exist. Skipping renaming after source sync" }
            return
        }

        val oldDownload = provider.findChapterDir(
            oldChapter.name,
            oldChapter.scanlator,
            oldChapter.url,
            manga.title,
            source,
        ) ?: return

        val oldIsCbz = oldDownload.isFile && oldDownload.extension == "cbz"
        val oldFileName = oldDownload.name
        var newName = provider.getChapterDirName(newChapter.name, newChapter.scanlator, newChapter.url)
        if (oldIsCbz) {
            newName += ".cbz"
        }

        if (oldDownload.name == newName) return

        if (oldDownload.renameTo(newName)) {
            if (oldIsCbz && oldFileName != null) {
                mangaDir.listFiles().orEmpty()
                    .filter { sibling -> sibling.isFile }
                    .forEach { sibling ->
                        val currentName = sibling.name ?: return@forEach
                        val renamedBackup = renamedArchiveBackupName(currentName, oldFileName, newName)
                            ?: return@forEach
                        if (!sibling.renameTo(renamedBackup)) {
                            logcat(LogPriority.ERROR) { "Could not rename archive backup: $currentName" }
                        }
                    }
            }
            cache.removeChapter(oldChapter, manga)
            cache.addChapter(newName, mangaDir, manga)
            Injekt.get<TranslationCache>().invalidate(manga.id)
        } else {
            logcat(LogPriority.ERROR) { "Could not rename downloaded chapter: ${oldNames.joinToString()}" }
        }
    }

    private suspend fun getChaptersToDelete(chapters: List<Chapter>, manga: Manga): List<Chapter> {
        // Retrieve the categories that are set to exclude from being deleted on read
        val categoriesToExclude = downloadPreferences.removeExcludeCategories.get().map(String::toLong)

        val categoriesForManga = getCategories.await(manga.id)
            .map { it.id }
            .ifEmpty { listOf(0) }
        val filteredCategoryManga = if (categoriesForManga.intersect(categoriesToExclude).isNotEmpty()) {
            chapters.filterNot { it.read }
        } else {
            chapters
        }

        return if (!downloadPreferences.removeBookmarkedChapters.get()) {
            filteredCategoryManga.filterNot { it.bookmark }
        } else {
            filteredCategoryManga
        }
    }

    fun statusFlow(): Flow<Download> = queueState
        .flatMapLatest { downloads ->
            downloads
                .map { download ->
                    download.statusFlow.drop(1).map { download }
                }
                .merge()
        }
        .onStart {
            emitAll(
                queueState.value.filter { download -> download.status == Download.State.DOWNLOADING }.asFlow(),
            )
        }

    fun progressFlow(): Flow<Download> = queueState
        .flatMapLatest { downloads ->
            downloads
                .map { download ->
                    download.progressFlow.drop(1).map { download }
                }
                .merge()
        }
        .onStart {
            emitAll(
                queueState.value.filter { download -> download.status == Download.State.DOWNLOADING }
                    .asFlow(),
            )
        }

    companion object {
        /**
         * Maps a sibling `.yomitori-original-*.bak` filename from [oldArchiveName] to [newArchiveName],
         * recognizing both full legacy prefixes and `NAME_MAX`-bounded truncated prefixes.
         */
        internal fun renamedArchiveBackupName(
            currentBackupName: String,
            oldArchiveName: String,
            newArchiveName: String,
        ): String? {
            if (!currentBackupName.endsWith(TranslationManager.ARCHIVE_BACKUP_EXT)) return null
            val legacyPrefix = "$oldArchiveName${TranslationManager.ARCHIVE_BACKUP_MARKER}"
            val truncatedPrefix = TranslationManager.archiveBackupPrefix(oldArchiveName)
            val matchedPrefix = when {
                currentBackupName.startsWith(legacyPrefix) -> legacyPrefix
                currentBackupName.startsWith(truncatedPrefix) -> truncatedPrefix
                else -> return null
            }
            val suffix = currentBackupName.removePrefix(matchedPrefix)
            if (suffix.length <= TranslationManager.ARCHIVE_BACKUP_EXT.length) return null
            return "${TranslationManager.archiveBackupPrefix(newArchiveName)}$suffix"
        }

        /**
         * Deletes a downloaded chapter/manga/source entry safely. For SAF (`content://`), delegates
         * to provider `delete()`. For raw `file://`, enforces containment when [parent] is given,
         * refuses symlinked roots, and unlinks child symlinks without descending into symlink targets.
         */
        internal fun deleteDownloadTargetSafely(parent: UniFile?, target: UniFile): Boolean {
            val targetUri = runCatching { target.uri }.getOrNull() ?: return false
            if (targetUri.scheme != ContentResolver.SCHEME_FILE) {
                return target.delete()
            }
            if (parent != null && !LocalSourcePath.isContainedChild(parent, target, allowDotFile = true)) {
                logcat(LogPriority.WARN) { "Refusing to delete uncontained download entry: ${target.name}" }
                return false
            }
            val rawPath = (target.filePath ?: targetUri.path)?.let { File(it).toPath() } ?: return false
            return deleteRawTreeNoFollow(rawPath)
        }

        internal fun deleteRawTreeNoFollow(root: Path): Boolean {
            if (Files.isSymbolicLink(root)) {
                logcat(LogPriority.WARN) { "Refusing to delete symlinked download root: ${root.fileName}" }
                return false
            }
            if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
                return true
            }
            val rootAttrs = try {
                Files.readAttributes(root, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: Exception) {
                return false
            }
            if (!rootAttrs.isDirectory) {
                return try {
                    Files.deleteIfExists(root)
                    true
                } catch (_: Exception) {
                    false
                }
            }
            val realRoot = try {
                root.toRealPath()
            } catch (_: Exception) {
                return false
            }
            var allDeleted = true
            try {
                Files.walkFileTree(
                    realRoot,
                    EnumSet.noneOf(FileVisitOption::class.java),
                    Int.MAX_VALUE,
                    object : SimpleFileVisitor<Path>() {
                        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                            if (attrs.isSymbolicLink) {
                                if (dir != realRoot && dir.parent?.startsWith(realRoot) == true) {
                                    if (!runCatching { Files.deleteIfExists(dir) }.getOrDefault(false)) {
                                        allDeleted = false
                                    }
                                } else {
                                    allDeleted = false
                                }
                                return FileVisitResult.SKIP_SUBTREE
                            }
                            return FileVisitResult.CONTINUE
                        }

                        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                            if (!runCatching { Files.deleteIfExists(file) }.getOrDefault(false)) {
                                allDeleted = false
                            }
                            return FileVisitResult.CONTINUE
                        }

                        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                            allDeleted = false
                            return FileVisitResult.CONTINUE
                        }

                        override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                            if (exc != null) allDeleted = false
                            if (!runCatching { Files.deleteIfExists(dir) }.getOrDefault(false)) {
                                allDeleted = false
                            }
                            return FileVisitResult.CONTINUE
                        }
                    },
                )
            } catch (_: Exception) {
                return false
            }
            return allDeleted && !Files.exists(root, LinkOption.NOFOLLOW_LINKS)
        }
    }
}
