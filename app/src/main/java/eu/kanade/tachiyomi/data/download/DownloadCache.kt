package eu.kanade.tachiyomi.data.download

import android.app.Application
import android.content.Context
import androidx.core.net.toUri
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.source.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.protobuf.ProtoBuf
import logcat.LogPriority
import tachiyomi.core.common.storage.extension
import tachiyomi.core.common.storage.nameWithoutExtension
import tachiyomi.core.common.util.lang.launchIO
import tachiyomi.core.common.util.lang.launchNonCancellable
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * Cache where we dump the downloads directory from the filesystem. This class is needed because
 * directory checking is expensive and it slows down the app. The cache is invalidated by the time
 * defined in [renewInterval] as we don't have any control over the filesystem and the user can
 * delete the folders at any time without the app noticing.
 */
class DownloadCache(
    private val context: Context,
    private val provider: DownloadProvider = Injekt.get(),
    private val sourceManager: SourceManager = Injekt.get(),
    private val extensionManager: ExtensionManager = Injekt.get(),
    private val storageManager: StorageManager = Injekt.get(),
    private val chapterContent: DownloadedChapterContent = DownloadedChapterContent(context),
    private val initializationTimeout: Duration = 30.seconds,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _changes: Channel<Unit> = Channel(Channel.UNLIMITED)
    val changes = _changes.receiveAsFlow()
        .onStart { emit(Unit) }
        .shareIn(scope, SharingStarted.Lazily, 1)

    /**
     * The interval after which this cache should be invalidated. 1 hour shouldn't cause major
     * issues, as the cache is only used for UI feedback.
     */
    private val renewInterval = 1.hours.inWholeMilliseconds

    /**
     * The last time the cache was refreshed.
     */
    @Volatile
    private var lastRenew = 0L

    @Volatile
    private var mutatedSinceInit = false

    @Volatile
    private var invalidationGeneration = 0L
    private val renewalLock = Any()
    private var renewalJob: Job? = null

    private val _isInitializing = MutableStateFlow(false)
    internal val isInitializingState: StateFlow<Boolean> = _isInitializing.asStateFlow()
    val isInitializing = _isInitializing
        .debounce(1.seconds) // Don't notify if it finishes quickly enough
        .stateIn(scope, SharingStarted.WhileSubscribed(), false)

    internal val diskCacheFile: File
        get() = File(context.cacheDir, "dl_index_cache_v4")

    private val rootDownloadsDirMutex = Mutex()
    private var scanSessionId = 0L
    private var activeScanSessionId: Long? = null
    private val pendingScanDeltas = mutableListOf<CacheDelta>()

    @Volatile
    private var rootDownloadsDir = RootDirectory(storageManager.getDownloadsDirectory())

    init {
        // Attempt to read cache file
        scope.launch {
            rootDownloadsDirMutex.withLock {
                if (mutatedSinceInit || lastRenew != 0L) return@withLock
                try {
                    if (diskCacheFile.exists()) {
                        val diskCache = diskCacheFile.inputStream().use {
                            ProtoBuf.decodeFromByteArray<RootDirectory>(it.readBytes())
                        }
                        if (mutatedSinceInit || lastRenew != 0L) return@withLock
                        // Old content-blind indexes and indexes from another storage root must
                        // never establish DOWNLOADED. Even a current index is only a list of
                        // candidates: body files can have disappeared while the app was closed.
                        restoreDiskCache(diskCache)?.let {
                            rootDownloadsDir = it
                            lastRenew = System.currentTimeMillis()
                        }
                    }
                } catch (e: Throwable) {
                    if (e is CancellationException || e is Error) throw e
                    logcat(LogPriority.ERROR, e) { "Failed to initialize from disk cache" }
                    diskCacheFile.delete()
                }
            }
        }

        storageManager.changes
            .onEach { invalidateCache() }
            .launchIn(scope)
    }

    /**
     * Returns true if the chapter is downloaded.
     *
     * @param chapterName the name of the chapter to query.
     * @param chapterScanlator scanlator of the chapter to query
     * @param chapterUrl the url of the chapter to query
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
        skipCache: Boolean,
    ): Boolean {
        if (skipCache) {
            val source = sourceManager.getOrStub(sourceId)
            return provider.findReadableDownloadedChapterDir(
                chapterName,
                chapterScanlator,
                chapterUrl,
                mangaTitle,
                source,
            ) != null
        }

        renewCache()
        if (!isCurrentStorageRoot()) return false

        val sourceDir = rootDownloadsDir.sourceDirs[sourceId]
        if (sourceDir != null) {
            val mangaDir = sourceDir.mangaDirs[provider.getMangaDirName(mangaTitle)]
            if (mangaDir != null) {
                return provider.getValidChapterDirNames(
                    chapterName,
                    chapterScanlator,
                    chapterUrl,
                ).any { it in mangaDir.chapterDirs }
            }
        }
        return false
    }

    /**
     * Returns the amount of downloaded chapters.
     */
    fun getTotalDownloadCount(): Int {
        renewCache()
        if (!isCurrentStorageRoot()) return 0

        return rootDownloadsDir.sourceDirs.values.sumOf { sourceDir ->
            sourceDir.mangaDirs.values.sumOf { mangaDir ->
                mangaDir.chapterDirs.size
            }
        }
    }

    /**
     * Returns the amount of downloaded chapters for a manga.
     *
     * @param manga the manga to check.
     */
    fun getDownloadCount(manga: Manga): Int {
        renewCache()
        if (!isCurrentStorageRoot()) return 0

        val sourceDir = rootDownloadsDir.sourceDirs[manga.source]
        if (sourceDir != null) {
            val mangaDir = sourceDir.mangaDirs[provider.getMangaDirName(manga.title)]
            if (mangaDir != null) {
                return mangaDir.chapterDirs.size
            }
        }
        return 0
    }

    /**
     * Adds a chapter that has just been download to this cache.
     *
     * @param chapterDirName the downloaded chapter's directory name.
     * @param mangaUniFile the directory of the manga.
     * @param manga the manga of the chapter.
     */
    suspend fun addChapter(
        chapterDirName: String,
        mangaUniFile: UniFile,
        manga: Manga,
        publishedChapter: UniFile? = null,
    ) {
        rootDownloadsDirMutex.withLock {
            mutatedSinceInit = true
            val source = sourceManager.get(manga.source) ?: return
            // Use a handle read back from the actual publication, not a successful-rename assumption.
            val chapter = publishedChapter ?: sequenceOf(chapterDirName, "$chapterDirName.cbz")
                .mapNotNull { mangaUniFile.findFile(it) }
                .firstOrNull(chapterContent::hasReadablePage)
                ?: return
            val actualName = chapter.name ?: return
            if (mangaUniFile.findFile(actualName)?.uri != chapter.uri || !chapterContent.hasReadablePage(chapter)) {
                return
            }
            if (provider.findMangaDir(manga.title, source)?.uri != mangaUniFile.uri) return
            if (!isCurrentStorageRoot()) {
                rootDownloadsDir = RootDirectory(storageManager.getDownloadsDirectory())
                lastRenew = 0L
                activeScanSessionId = null
                pendingScanDeltas.clear()
            }

            // Populate child maps before publishing so unsynchronized readers never see torn 0-chapter entries.
            val chapterCacheName = chapter.cacheChapterName()
            val mangaDirName = provider.getMangaDirName(manga.title)
            val existingSourceDir = rootDownloadsDir.sourceDirs[manga.source]
            val sourceUniFile = existingSourceDir?.dir ?: provider.findSourceDir(source) ?: return
            applyAddChapterLocked(
                root = rootDownloadsDir,
                sourceId = manga.source,
                sourceUniFile = sourceUniFile,
                mangaDirName = mangaDirName,
                mangaUniFile = mangaUniFile,
                chapterCacheName = chapterCacheName,
            )
            if (activeScanSessionId != null) {
                pendingScanDeltas += CacheDelta.AddChapter(
                    sourceId = manga.source,
                    sourceUniFile = sourceUniFile,
                    mangaDirName = mangaDirName,
                    mangaUniFile = mangaUniFile,
                    chapterCacheName = chapterCacheName,
                )
            }
        }

        notifyChanges()
    }

    /**
     * Removes a chapter that has been deleted from this cache.
     *
     * @param chapter the chapter to remove.
     * @param manga the manga of the chapter.
     */
    suspend fun removeChapter(chapter: Chapter, manga: Manga) {
        rootDownloadsDirMutex.withLock {
            mutatedSinceInit = true
            val mangaDirName = provider.getMangaDirName(manga.title)
            val names = provider.getValidChapterDirNames(chapter.name, chapter.scanlator, chapter.url)
            if (activeScanSessionId != null) {
                pendingScanDeltas += CacheDelta.RemoveChapters(manga.source, mangaDirName, names)
            }
            if (!applyRemoveChaptersLocked(rootDownloadsDir, manga.source, mangaDirName, names)) {
                return
            }
        }

        notifyChanges()
    }

    /**
     * Removes a list of chapters that have been deleted from this cache.
     *
     * @param chapters the list of chapter to remove.
     * @param manga the manga of the chapter.
     */
    suspend fun removeChapters(chapters: List<Chapter>, manga: Manga) {
        rootDownloadsDirMutex.withLock {
            mutatedSinceInit = true
            val mangaDirName = provider.getMangaDirName(manga.title)
            val names = chapters.flatMap { provider.getValidChapterDirNames(it.name, it.scanlator, it.url) }
            if (activeScanSessionId != null) {
                pendingScanDeltas += CacheDelta.RemoveChapters(manga.source, mangaDirName, names)
            }
            if (!applyRemoveChaptersLocked(rootDownloadsDir, manga.source, mangaDirName, names)) {
                return
            }
        }

        notifyChanges()
    }

    /**
     * Removes a manga that has been deleted from this cache.
     *
     * @param manga the manga to remove.
     */
    suspend fun removeManga(manga: Manga) {
        rootDownloadsDirMutex.withLock {
            mutatedSinceInit = true
            val mangaDirName = provider.getMangaDirName(manga.title)
            if (activeScanSessionId != null) {
                pendingScanDeltas += CacheDelta.RemoveManga(manga.source, mangaDirName)
            }
            val sourceDir = rootDownloadsDir.sourceDirs[manga.source] ?: return
            if (sourceDir.mangaDirs.containsKey(mangaDirName)) {
                sourceDir.mangaDirs -= mangaDirName
            }
        }

        notifyChanges()
    }

    /**
     * Renames a manga in this cache.
     *
     * @param manga the manga being renamed.
     * @param mangaUniFile the manga's new directory.
     * @param newTitle the manga's new title.
     */
    suspend fun renameManga(manga: Manga, mangaUniFile: UniFile, newTitle: String) {
        rootDownloadsDirMutex.withLock {
            mutatedSinceInit = true
            val oldMangaDirName = provider.getMangaDirName(manga.title)
            val newMangaDirName = provider.getMangaDirName(newTitle)
            if (activeScanSessionId != null) {
                pendingScanDeltas += CacheDelta.RenameManga(
                    sourceId = manga.source,
                    oldMangaDirName = oldMangaDirName,
                    mangaUniFile = mangaUniFile,
                    newMangaDirName = newMangaDirName,
                )
            }
            if (!applyRenameMangaLocked(
                    root = rootDownloadsDir,
                    sourceId = manga.source,
                    oldMangaDirName = oldMangaDirName,
                    mangaUniFile = mangaUniFile,
                    newMangaDirName = newMangaDirName,
                    skipIfBothMissing = false,
                )
            ) {
                return
            }
        }

        notifyChanges()
    }

    suspend fun removeSource(source: Source) {
        rootDownloadsDirMutex.withLock {
            mutatedSinceInit = true
            if (activeScanSessionId != null) {
                pendingScanDeltas += CacheDelta.RemoveSource(source.id)
            }
            rootDownloadsDir.sourceDirs -= source.id
        }

        notifyChanges()
    }

    fun invalidateCache() {
        mutatedSinceInit = true
        synchronized(renewalLock) {
            invalidationGeneration++
            lastRenew = 0L
            renewalJob?.cancel()
            renewalJob = null
        }
        diskCacheFile.delete()
        renewCache()
    }

    /**
     * Renews the downloads cache.
     */
    private fun renewCache() {
        val scanSucceeded = AtomicBoolean(false)
        val job: Job = synchronized(renewalLock) {
            // Avoid renewing cache if in the process nor too often
            if ((isCurrentStorageRoot() && lastRenew + renewInterval >= System.currentTimeMillis()) ||
                renewalJob?.isActive == true
            ) {
                return
            }
            val startedAfterClear = lastRenew == 0L
            val startInvalidationGen = invalidationGeneration
            scope.launchIO {
                val currentJob = coroutineContext[Job]
                var mySessionId: Long? = null
                try {
                    if (startedAfterClear) {
                        _isInitializing.emit(true)
                    }

                    suspend fun awaitSources() {
                        extensionManager.isInitialized.first { it }
                        sourceManager.isInitialized.first { it }
                    }
                    if (withTimeoutOrNull(initializationTimeout) { awaitSources() } == null) {
                        synchronized(renewalLock) {
                            if (renewalJob === currentJob) _isInitializing.value = false
                        }
                        // Keep the index visible and resume this renewal when both services are ready.
                        awaitSources()
                    }
                    val sources = getSources()
                    val sourceMap = sources.associate { provider.getSourceDirName(it).lowercase() to it.id }

                    val targetRoot = rootDownloadsDirMutex.withLock {
                        coroutineContext.ensureActive()
                        if (invalidationGeneration != startInvalidationGen) {
                            throw CancellationException("Download cache invalidated before scan start")
                        }
                        val dir = storageManager.getDownloadsDirectory()
                        val id = ++scanSessionId
                        activeScanSessionId = id
                        pendingScanDeltas.clear()
                        mySessionId = id
                        dir
                    }

                    val updatedRootDir = RootDirectory(
                        targetRoot,
                        bodyValidationVersion = BODY_VALIDATION_VERSION,
                    )

                    updatedRootDir.sourceDirs = updatedRootDir.dir?.listFiles().orEmpty()
                        .filter { it.isDirectory && !it.name.isNullOrBlank() }
                        .mapNotNull { dir ->
                            val sourceId = sourceMap[dir.name!!.lowercase()]
                            sourceId?.let { it to SourceDirectory(dir) }
                        }
                        .toMap()

                    updatedRootDir.sourceDirs.values.map { sourceDir ->
                        async {
                            sourceDir.mangaDirs = sourceDir.dir?.listFiles().orEmpty()
                                .filter { it.isDirectory && !it.name.isNullOrBlank() }
                                .associate { it.name!! to MangaDirectory(it) }

                            sourceDir.mangaDirs.values.forEach { mangaDir ->
                                val chapterDirs = mangaDir.dir?.listFiles().orEmpty()
                                    .mapNotNull {
                                        when {
                                            // Ignore incomplete downloads
                                            it.name?.endsWith(Downloader.TMP_DIR_SUFFIX) == true -> null
                                            // Folder of images
                                            it.isDirectory && chapterContent.hasReadablePage(it) -> it.name
                                            // CBZ files
                                            it.isFile &&
                                                it.extension == "cbz" &&
                                                chapterContent.hasReadablePage(it) -> it.nameWithoutExtension
                                            // Anything else is irrelevant
                                            else -> null
                                        }
                                    }
                                    .toMutableSet()

                                mangaDir.chapterDirs = chapterDirs
                            }
                        }
                    }
                        .awaitAll()

                    var committed = false
                    rootDownloadsDirMutex.withLock {
                        coroutineContext.ensureActive()
                        if (activeScanSessionId != mySessionId ||
                            invalidationGeneration != startInvalidationGen ||
                            updatedRootDir.dir?.uri != storageManager.getDownloadsDirectory()?.uri
                        ) {
                            return@withLock
                        }
                        for (delta in pendingScanDeltas) {
                            applyDelta(updatedRootDir, delta)
                        }
                        pendingScanDeltas.clear()
                        activeScanSessionId = null
                        mutatedSinceInit = true
                        rootDownloadsDir = updatedRootDir
                        committed = true
                    }
                    if (committed) {
                        scanSucceeded.set(true)
                        synchronized(renewalLock) {
                            if (renewalJob === currentJob) {
                                lastRenew = System.currentTimeMillis()
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Error) {
                    throw e
                } catch (e: Exception) {
                    logcat(LogPriority.ERROR, e) { "DownloadCache: failed to create cache" }
                } finally {
                    val sessionToClear = mySessionId
                    if (sessionToClear != null) {
                        withContext(NonCancellable) {
                            rootDownloadsDirMutex.withLock {
                                if (activeScanSessionId == sessionToClear) {
                                    activeScanSessionId = null
                                    pendingScanDeltas.clear()
                                }
                            }
                        }
                    }
                    synchronized(renewalLock) {
                        if (renewalJob === currentJob) {
                            _isInitializing.value = false
                        }
                    }
                }
            }.also { renewalJob = it }
        }

        job.invokeOnCompletion(onCancelling = true) { exception ->
            if (exception != null && exception !is CancellationException) {
                logcat(LogPriority.ERROR, exception) { "DownloadCache: failed to create cache" }
            }
            val succeeded = exception == null && scanSucceeded.get()
            synchronized(renewalLock) {
                if (renewalJob === job && !succeeded) {
                    lastRenew = 0L
                }
            }
            notifyChanges(persistDiskCache = succeeded)
        }

        // Mainly to notify the indexing notifier UI without persisting an unscanned tree.
        notifyChanges(persistDiskCache = false)
    }

    private fun getSources(): List<Source> {
        return sourceManager.getOnlineSources() + sourceManager.getStubSources()
    }

    private fun isCurrentStorageRoot(): Boolean =
        rootDownloadsDir.dir?.uri == storageManager.getDownloadsDirectory()?.uri

    private fun restoreDiskCache(saved: RootDirectory): RootDirectory? {
        val currentRoot = storageManager.getDownloadsDirectory()
        if (saved.bodyValidationVersion != BODY_VALIDATION_VERSION || saved.dir?.uri != currentRoot?.uri) return null

        val sourceDirs = mutableMapOf<Long, SourceDirectory>()
        for ((sourceId, savedSource) in saved.sourceDirs) {
            val sourceName = savedSource.dir?.name ?: continue
            val sourceDir = currentRoot.findDirectChild(sourceName)?.takeIf { it.isDirectory } ?: continue
            val mangaDirs = mutableMapOf<String, MangaDirectory>()
            for ((mangaName, savedManga) in savedSource.mangaDirs) {
                val mangaDir = sourceDir.findDirectChild(mangaName)?.takeIf { it.isDirectory } ?: continue
                val chapterNames = savedManga.chapterDirs.mapNotNull { name ->
                    sequenceOf(name, "$name.cbz")
                        .mapNotNull { mangaDir.findDirectChild(it) }
                        .firstOrNull(chapterContent::hasReadablePage)
                        ?.cacheChapterName()
                }.toMutableSet()
                mangaDirs[mangaName] = MangaDirectory(mangaDir, chapterNames)
            }
            sourceDirs[sourceId] = SourceDirectory(sourceDir, mangaDirs)
        }
        return RootDirectory(currentRoot, sourceDirs, BODY_VALIDATION_VERSION)
    }

    private fun UniFile?.findDirectChild(name: String): UniFile? {
        if (name.isBlank() || name in listOf(".", "..") || name.any { it == '/' || it == '\\' || it == '\u0000' }) {
            return null
        }
        return this?.findFile(name)
    }

    private fun UniFile.cacheChapterName(): String =
        if (isFile && extension == "cbz") nameWithoutExtension.orEmpty() else name.orEmpty()

    private fun notifyChanges(persistDiskCache: Boolean = true) {
        scope.launchNonCancellable {
            _changes.send(Unit)
        }
        if (persistDiskCache) {
            updateDiskCache()
        }
    }

    private val diskCacheLock = Any()
    private val diskCacheWriteMutex = Mutex()
    private var updateDiskCacheJob: Job? = null
    internal fun updateDiskCache(debounceMs: Long = 1.seconds.inWholeMilliseconds) {
        synchronized(diskCacheLock) {
            updateDiskCacheJob?.cancel()
            updateDiskCacheJob = scope.launchIO {
                if (debounceMs > 0L) delay(debounceMs)
                ensureActive()
                try {
                    writeDiskCacheSnapshot()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    if (e is Error) throw e
                    logcat(
                        priority = LogPriority.ERROR,
                        throwable = e,
                        message = { "Failed to write disk cache file" },
                    )
                }
            }
        }
    }

    internal suspend fun writeDiskCacheSnapshot() {
        diskCacheWriteMutex.withLock {
            coroutineContext.ensureActive()
            val bytes = rootDownloadsDirMutex.withLock {
                if (rootDownloadsDir.bodyValidationVersion == BODY_VALIDATION_VERSION) {
                    ProtoBuf.encodeToByteArray(rootDownloadsDir)
                } else {
                    null
                }
            } ?: return@withLock
            coroutineContext.ensureActive()
            writeDiskCacheAtomically(bytes)
        }
    }

    private fun writeDiskCacheAtomically(bytes: ByteArray) {
        val target = diskCacheFile
        val parent = target.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmpFile = File(parent, "${target.name}.tmp")
        try {
            tmpFile.writeBytes(bytes)
            if (tmpFile.renameTo(target)) {
                return
            }
            if (target.exists() && target.delete() && tmpFile.renameTo(target)) {
                return
            }
            target.writeBytes(bytes)
            tmpFile.delete()
        } catch (e: Throwable) {
            tmpFile.delete()
            throw e
        }
    }

    private sealed interface CacheDelta {
        data class AddChapter(
            val sourceId: Long,
            val sourceUniFile: UniFile,
            val mangaDirName: String,
            val mangaUniFile: UniFile,
            val chapterCacheName: String,
        ) : CacheDelta

        data class RemoveChapters(
            val sourceId: Long,
            val mangaDirName: String,
            val chapterDirNames: List<String>,
        ) : CacheDelta

        data class RemoveManga(
            val sourceId: Long,
            val mangaDirName: String,
        ) : CacheDelta

        data class RenameManga(
            val sourceId: Long,
            val oldMangaDirName: String,
            val mangaUniFile: UniFile,
            val newMangaDirName: String,
        ) : CacheDelta

        data class RemoveSource(
            val sourceId: Long,
        ) : CacheDelta
    }

    private fun applyDelta(root: RootDirectory, delta: CacheDelta) {
        when (delta) {
            is CacheDelta.AddChapter -> applyAddChapterLocked(
                root = root,
                sourceId = delta.sourceId,
                sourceUniFile = delta.sourceUniFile,
                mangaDirName = delta.mangaDirName,
                mangaUniFile = delta.mangaUniFile,
                chapterCacheName = delta.chapterCacheName,
            )
            is CacheDelta.RemoveChapters -> applyRemoveChaptersLocked(
                root = root,
                sourceId = delta.sourceId,
                mangaDirName = delta.mangaDirName,
                names = delta.chapterDirNames,
            )
            is CacheDelta.RemoveManga -> {
                val sourceDir = root.sourceDirs[delta.sourceId] ?: return
                if (sourceDir.mangaDirs.containsKey(delta.mangaDirName)) {
                    sourceDir.mangaDirs -= delta.mangaDirName
                }
            }
            is CacheDelta.RenameManga -> applyRenameMangaLocked(
                root = root,
                sourceId = delta.sourceId,
                oldMangaDirName = delta.oldMangaDirName,
                mangaUniFile = delta.mangaUniFile,
                newMangaDirName = delta.newMangaDirName,
                skipIfBothMissing = true,
            )
            is CacheDelta.RemoveSource -> {
                root.sourceDirs -= delta.sourceId
            }
        }
    }

    private fun applyAddChapterLocked(
        root: RootDirectory,
        sourceId: Long,
        sourceUniFile: UniFile,
        mangaDirName: String,
        mangaUniFile: UniFile,
        chapterCacheName: String,
    ) {
        val existingSourceDir = root.sourceDirs[sourceId]
        if (existingSourceDir == null) {
            val mangaDir = MangaDirectory(mangaUniFile, setOf(chapterCacheName))
            val sourceDir = SourceDirectory(sourceUniFile, mapOf(mangaDirName to mangaDir))
            root.sourceDirs += sourceId to sourceDir
        } else {
            val existingMangaDir = existingSourceDir.mangaDirs[mangaDirName]
            if (existingMangaDir == null) {
                val mangaDir = MangaDirectory(mangaUniFile, setOf(chapterCacheName))
                existingSourceDir.mangaDirs += mangaDirName to mangaDir
            } else {
                existingMangaDir.chapterDirs += chapterCacheName
            }
        }
    }

    private fun applyRemoveChaptersLocked(
        root: RootDirectory,
        sourceId: Long,
        mangaDirName: String,
        names: List<String>,
    ): Boolean {
        val sourceDir = root.sourceDirs[sourceId] ?: return false
        val mangaDir = sourceDir.mangaDirs[mangaDirName] ?: return false
        names.forEach { name ->
            if (name in mangaDir.chapterDirs) {
                mangaDir.chapterDirs -= name
            }
        }
        return true
    }

    private fun applyRenameMangaLocked(
        root: RootDirectory,
        sourceId: Long,
        oldMangaDirName: String,
        mangaUniFile: UniFile,
        newMangaDirName: String,
        skipIfBothMissing: Boolean,
    ): Boolean {
        val sourceDir = root.sourceDirs[sourceId] ?: return false
        val currentMangaDirs = sourceDir.mangaDirs
        if (skipIfBothMissing &&
            !currentMangaDirs.containsKey(oldMangaDirName) &&
            !currentMangaDirs.containsKey(newMangaDirName)
        ) {
            return false
        }
        val oldChapterDirs = currentMangaDirs[oldMangaDirName]?.chapterDirs.orEmpty()
        val existingNew = if (newMangaDirName == oldMangaDirName) {
            null
        } else {
            currentMangaDirs[newMangaDirName]
        }
        val mergedChapters = if (existingNew != null) {
            existingNew.chapterDirs + oldChapterDirs
        } else {
            oldChapterDirs
        }
        val updatedMangaDir = MangaDirectory(mangaUniFile, mergedChapters)
        sourceDir.mangaDirs = (currentMangaDirs - oldMangaDirName) + (newMangaDirName to updatedMangaDir)
        return true
    }

    private companion object {
        const val BODY_VALIDATION_VERSION = 1
    }
}

/**
 * Class to store the files under the root downloads directory.
 */
@Serializable
private class RootDirectory(
    @Serializable(with = UniFileAsStringSerializer::class)
    val dir: UniFile?,
    @Volatile
    var sourceDirs: Map<Long, SourceDirectory> = mapOf(),
    val bodyValidationVersion: Int = 0,
)

/**
 * Class to store the files under a source directory.
 */
@Serializable
private class SourceDirectory(
    @Serializable(with = UniFileAsStringSerializer::class)
    val dir: UniFile?,
    @Volatile
    var mangaDirs: Map<String, MangaDirectory> = mapOf(),
)

/**
 * Class to store the files under a manga directory.
 */
@Serializable
private class MangaDirectory(
    @Serializable(with = UniFileAsStringSerializer::class)
    val dir: UniFile?,
    @Volatile
    var chapterDirs: Set<String> = setOf(),
)

private object UniFileAsStringSerializer : KSerializer<UniFile?> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("UniFile", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: UniFile?) {
        return if (value == null) {
            encoder.encodeNull()
        } else {
            encoder.encodeString(value.uri.toString())
        }
    }

    override fun deserialize(decoder: Decoder): UniFile? {
        return if (decoder.decodeNotNullMark()) {
            UniFile.fromUri(Injekt.get<Application>(), decoder.decodeString().toUri())
        } else {
            decoder.decodeNull()
        }
    }
}
