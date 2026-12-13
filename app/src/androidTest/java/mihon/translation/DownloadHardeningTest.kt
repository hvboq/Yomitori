package mihon.translation

import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.core.app.NotificationManagerCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.DownloadStore
import eu.kanade.tachiyomi.data.download.Downloader
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.data.translation.TranslationCache
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.data.translation.TranslationStatsStore
import eu.kanade.tachiyomi.data.translation.TranslationStore
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.repository.CategoryRepository
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.repository.TrackRepository
import tachiyomi.domain.translation.service.TranslationPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.fullType
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.lang.reflect.Proxy
import java.lang.reflect.Type
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Isolated real-ART regression tests for Wave 2 download hardening:
 * cold-start reorder/move-to-front preservation, targeted-retry cancellation isolation,
 * multi-alias + CBZ `.bak` deletion + session output clearing, download-to-translation
 * restore ordering, pending deleter live DB reload, and non-fatal staging dir failures.
 */
@RunWith(AndroidJUnit4::class)
class DownloadHardeningTest {

    @Test(timeout = 60_000)
    fun coldStartMoveToFrontAndUpdateQueuePreserveUnrestoredStoreAndErrorStatus(): Unit = runBlocking {
        withHardeningFixture(startSourcesReady = false) { f ->
            val ch1 = f.chapter(1, "Ch 1")
            val ch2 = f.chapter(2, "Ch 2")
            val ch3 = f.chapter(3, "Ch 3")
            val chCompleted = f.chapter(4, "Ch Completed")
            f.registerChapters(ch1, ch2, ch3, chCompleted)

            // Seed persisted queue before Downloader initialization finishes.
            f.seedStore(Download(f.source, f.manga, ch1), Download(f.source, f.manga, ch2))
            f.createManager()

            // Before sources become ready, moveToFrontOrEnqueue and updateQueue must not wipe
            // un-restored store entries.
            assertTrue(f.downloader.moveToFrontOrEnqueue(Download(f.source, f.manga, ch3)))
            assertEquals(listOf(ch3.id), f.downloader.queueState.value.map { it.chapter.id })

            f.sources.register()
            withTimeout(10_000) { f.downloader.awaitInitialization() }
            assertEquals(
                "UNRESTORED_STORE_MUST_SURVIVE_COLD_START_MUTATION",
                listOf(ch3.id, ch1.id, ch2.id),
                f.downloader.queueState.value.map { it.chapter.id },
            )

            // Reordering with a stale snapshot must preserve ERROR status, drop completed items,
            // and keep concurrently present rows instead of losing them.
            val live1 = f.downloader.queueState.value.first { it.chapter.id == ch1.id }
            val live2 = f.downloader.queueState.value.first { it.chapter.id == ch2.id }
            live1.status = Download.State.ERROR
            f.downloader.updateQueue(listOf(live2, live1, Download(f.source, f.manga, chCompleted)))

            assertEquals(
                "STALE_REORDER_NEVER_RESURRECTS_OR_DROPS",
                listOf(ch2.id, ch1.id, ch3.id),
                f.downloader.queueState.value.map { it.chapter.id },
            )
            assertEquals(
                "REORDER_PRESERVES_ERROR_STATUS",
                Download.State.ERROR,
                f.downloader.queueState.value.first { it.chapter.id == ch1.id }.status,
            )
        }
    }

    @Test(timeout = 60_000)
    fun removeFromDownloadQueuePreservesUnrelatedErrorAndResetsPausedCleanly(): Unit = runBlocking {
        withHardeningFixture(startSourcesReady = true) { f ->
            val ch1 = f.chapter(1, "Ch Error")
            val ch2 = f.chapter(2, "Ch Active")
            f.registerChapters(ch1, ch2)
            val entered = CompletableDeferred<Unit>()
            f.pageListHandler = { chapter ->
                if (chapter.url == ch2.url) {
                    entered.complete(Unit)
                    awaitCancellation()
                }
                error("UNRELATED_ERROR_CHAPTER_MUST_NOT_RETRY")
            }
            f.createManager()
            withTimeout(10_000) { f.downloader.awaitInitialization() }

            f.manager.downloadChapters(f.manga, listOf(ch1, ch2), autoStart = false)
            val d1 = f.manager.queueState.value.first { it.chapter.id == ch1.id }
            val d2 = f.manager.queueState.value.first { it.chapter.id == ch2.id }
            d1.status = Download.State.ERROR

            assertTrue(f.downloader.start(retryErrors = false))
            withTimeout(10_000) { entered.await() }

            // Cancelling active ch2 must stop cleanly without flipping ch1 ERROR -> QUEUE or
            // leaving downloader.isPaused stuck true.
            f.manager.cancelQueuedDownloads(listOf(d2))
            withTimeout(10_000) {
                while (f.downloader.isRunning) delay(10)
            }
            assertEquals(listOf(ch1.id), f.manager.queueState.value.map { it.chapter.id })
            assertEquals(Download.State.ERROR, d1.status)
            assertFalse(f.downloader.isPaused)
        }
    }

    @Test(timeout = 60_000)
    fun deleteChaptersRemovesAllAliasesAndCbzBackupsAndDeleteMangaClearsSessionOutputs(): Unit = runBlocking {
        withHardeningFixture(startSourcesReady = true) { f ->
            val ch1 = f.chapter(1, "Ch Multi")
            val ch2 = f.chapter(2, "Ch Keep")
            f.registerChapters(ch1, ch2)
            f.createManager()
            withTimeout(10_000) { f.downloader.awaitInitialization() }

            val mangaDir = File(
                f.filesDir,
                "downloads/${f.provider.getSourceDirName(f.source)}/${f.provider.getMangaDirName(f.manga.title)}",
            ).apply { check(mkdirs()) }
            val dirName = f.provider.getChapterDirName(ch1.name, ch1.scanlator, ch1.url)
            val looseDir = File(mangaDir, dirName).apply { check(mkdir()) }
            File(looseDir, "001.png").writeBytes(f.pngBytes)
            val cbz = File(mangaDir, "$dirName.cbz")
            writeCbz(cbz, "001.png", f.pngBytes)
            val backup = File(mangaDir, "$dirName.cbz.yomitori-original-test.bak").apply {
                writeBytes(cbz.readBytes())
            }
            val dir2 = File(mangaDir, f.provider.getChapterDirName(ch2.name, ch2.scanlator, ch2.url))
                .apply { check(mkdir()) }
            File(dir2, "001.png").writeBytes(f.pngBytes)

            val (_, foundTargets) = f.provider.findChapterDirs(listOf(ch1), f.manga, f.source)
            assertEquals(
                "FIND_CHAPTER_DIRS_INCLUDES_ALL_READABLE_ALIASES_AND_BAK",
                setOf(looseDir.name, cbz.name, backup.name),
                foundTargets.mapNotNull { it.name }.toSet(),
            )

            f.manager.deleteChapters(listOf(ch1), f.manga, f.source)
            withTimeout(10_000) {
                while (looseDir.exists() || cbz.exists() || backup.exists()) delay(20)
            }
            assertFalse(
                "NO_ZOMBIE_ALIAS_AFTER_DELETE",
                f.manager.isChapterDownloaded(ch1.name, ch1.scanlator, ch1.url, f.manga.title, f.source.id, true),
            )
            assertTrue("UNRELATED_CHAPTER_PRESERVED", dir2.isDirectory)

            // Seed session translated/night markers for ch2 and verify deleteManga clears them.
            f.seedSessionOutputs(ch2.id, f.manga.id)
            assertTrue(ch2.id in f.translations.translatedIds.value)
            assertTrue(ch2.id in f.translations.nightDoneIds.value)

            f.manager.deleteManga(f.manga, f.source)
            withTimeout(10_000) {
                while (mangaDir.exists() || ch2.id in f.translations.translatedIds.value) delay(20)
            }
            assertFalse("DELETE_MANGA_CLEARS_TRANSLATED_IDS", ch2.id in f.translations.translatedIds.value)
            assertFalse("DELETE_MANGA_CLEARS_NIGHT_DONE_IDS", ch2.id in f.translations.nightDoneIds.value)
        }
    }

    @Test(timeout = 60_000)
    fun downloadChapterAwaitsTranslationRestoreBeforeChoosingLooseFolder(): Unit = runBlocking {
        withHardeningFixture(startSourcesReady = true) { f ->
            val ch1 = f.chapter(1, "Ch Pending Night")
            val chOther = f.chapter(2, "Ch Restore Gate")
            f.registerChapters(ch1, chOther)
            f.downloadPreferences.saveChaptersAsCBZ.set(true)
            f.translationPreferences.translationMasterEnabled.set(false)
            f.translationPreferences.translationEnabled.set(false)
            f.translationPreferences.nightReadEnabled.set(false)

            // Persist pendingTranslate + pendingNight marks before process restart, plus an
            // unrelated errored queue row so restore() invokes getManga.await().
            val preStore = TranslationStore(f.context)
            preStore.save(
                items = listOf(
                    TranslationStore.Saved(
                        mangaId = f.manga.id,
                        chapterId = chOther.id,
                        method = "boxfill",
                        reRenderMethod = null,
                        errored = true,
                    ),
                ),
                paused = true,
                nightPaused = false,
                marks = TranslationStore.PendingMarks(
                    translate = mapOf(ch1.id to System.currentTimeMillis()),
                    night = mapOf(ch1.id to System.currentTimeMillis()),
                ),
            )
            preStore.flushPendingWrites()

            // Gate TranslationManager's DB restore so downloadChapter reaches publication while
            // restore is still in flight.
            val restoreGate = CompletableDeferred<Unit>()
            val restoreEntered = CompletableDeferred<Unit>()
            f.mangaLookupHook = {
                restoreEntered.complete(Unit)
                restoreGate.await()
            }

            f.createManager()
            withTimeout(10_000) { f.downloader.awaitInitialization() }
            f.translations.restoreAsync()
            withTimeout(10_000) { restoreEntered.await() }

            f.manager.downloadChapters(f.manga, listOf(ch1), autoStart = false)
            assertTrue(f.downloader.start(retryErrors = false))

            // Give downloadChapter time to download page 1 and pause on translationManager.ensureRestored().
            delay(300)
            assertFalse(
                "MUST_NOT_PUBLISH_CBZ_BEFORE_TRANSLATION_RESTORE",
                f.provider.findChapterDir(ch1.name, ch1.scanlator, ch1.url, f.manga.title, f.source) != null,
            )

            restoreGate.complete(Unit)
            withTimeout(15_000) {
                while (f.manager.queueState.value.isNotEmpty() || f.downloader.isRunning) delay(20)
            }

            val published = f.provider.findReadableDownloadedChapterDir(
                ch1.name,
                ch1.scanlator,
                ch1.url,
                f.manga.title,
                f.source,
            )
            assertNotNull("CHAPTER_PUBLISHED", published)
            assertTrue("PENDING_NIGHT_KEPT_LOOSE_FOLDER_NOT_CBZ", published!!.isDirectory)
            assertFalse("PENDING_TRANSLATE_CONSUMED", f.translations.isPendingTranslate(ch1.id))
            assertTrue(
                "PENDING_TRANSLATE_RETAINED_IN_QUEUE",
                f.translations.queueState.value.any { it.chapter.id == ch1.id },
            )
        }
    }

    @Test(timeout = 60_000)
    fun deletePendingChaptersRetainsWhenSourceMissingAndRespectsLiveBookmarkAndRedownload(): Unit = runBlocking {
        withHardeningFixture(startSourcesReady = false) { f ->
            val chRedownloaded = f.chapter(1, "Ch Redownload").copy(read = true, bookmark = false)
            val chBookmarked = f.chapter(2, "Ch Bookmark").copy(read = true, bookmark = false)
            val chToDelete = f.chapter(3, "Ch Delete").copy(read = true, bookmark = false)
            f.registerChapters(chRedownloaded, chBookmarked, chToDelete)
            f.downloadPreferences.removeBookmarkedChapters.set(false)
            f.createManager()

            val mangaDir = File(
                f.filesDir,
                "downloads/${f.provider.getSourceDirName(f.source)}/${f.provider.getMangaDirName(f.manga.title)}",
            ).apply { check(mkdirs()) }
            val dir1 = f.createReadableDir(mangaDir, chRedownloaded)
            val dir2 = f.createReadableDir(mangaDir, chBookmarked)
            val dir3 = f.createReadableDir(mangaDir, chToDelete)

            f.manager.enqueueChaptersToDelete(listOf(chRedownloaded, chBookmarked, chToDelete), f.manga)

            // Source is not ready yet: deletePendingChapters must NOT discard pending deletions.
            f.manager.deletePendingChapters()
            delay(250)
            assertTrue("DIR3_STILL_EXISTS_WHILE_SOURCE_UNREADY", dir3.isDirectory)

            // Now user bookmarks chBookmarked and re-queues chRedownloaded, then sources become ready.
            f.registerChapters(chRedownloaded, chBookmarked.copy(bookmark = true), chToDelete)
            f.sources.register()
            withTimeout(10_000) { f.downloader.awaitInitialization() }
            f.manager.downloadChapters(f.manga, listOf(chRedownloaded), autoStart = false)

            f.manager.deletePendingChapters()
            withTimeout(10_000) {
                while (dir3.exists()) delay(20)
            }
            delay(200)
            assertTrue("REDOWNLOADED_CHAPTER_SURVIVES_PENDING_DELETE", dir1.isDirectory)
            assertTrue("NEWLY_BOOKMARKED_CHAPTER_SURVIVES_PENDING_DELETE", dir2.isDirectory)
            assertFalse("ELIGIBLE_READ_CHAPTER_DELETED", dir3.exists())
        }
    }

    @Test(timeout = 60_000)
    fun tmpDirCreationFailureMarksOnlyFailedChapterErrorWithoutAbortingOtherSource(): Unit = runBlocking {
        withHardeningFixture(startSourcesReady = true) { f ->
            val badChapter = f.chapter(1, "Bad Staging")
            val goodManga = f.manga.copy(id = f.manga.id + 1, source = f.secondSource.id, title = "Second Manga")
            val goodChapter = Chapter.create().copy(
                id = badChapter.id + 100,
                mangaId = goodManga.id,
                name = "Good Chapter",
                url = "/good/1",
                sourceOrder = 1,
            )
            f.registerManga(goodManga)
            f.registerChapters(badChapter, goodChapter)
            f.downloadPreferences.parallelSourceLimit.set(2)
            f.createManager()
            withTimeout(10_000) { f.downloader.awaitInitialization() }

            // Create a regular file colliding with "<chapterDirname>_tmp" so createDirectory returns null!
            val badMangaDir = File(
                f.filesDir,
                "downloads/${f.provider.getSourceDirName(f.source)}/${f.provider.getMangaDirName(f.manga.title)}",
            ).apply { check(mkdirs()) }
            val blockingFile = File(
                badMangaDir,
                f.provider.getChapterDirName(badChapter.name, badChapter.scanlator, badChapter.url) +
                    Downloader.TMP_DIR_SUFFIX,
            )
            blockingFile.writeBytes(byteArrayOf(1, 2, 3))
            check(blockingFile.isFile)

            f.manager.downloadChapters(f.manga, listOf(badChapter), autoStart = false)
            f.manager.downloadChapters(goodManga, listOf(goodChapter), autoStart = false)
            assertTrue(f.downloader.start(retryErrors = false))

            withTimeout(15_000) {
                while (f.downloader.isRunning) delay(20)
            }

            val remaining = f.manager.queueState.value
            assertEquals("ONLY_BAD_CHAPTER_REMAINS", listOf(badChapter.id), remaining.map { it.chapter.id })
            assertEquals("BAD_CHAPTER_MARKED_ERROR", Download.State.ERROR, remaining.single().status)
            assertNotNull(
                "OTHER_SOURCE_COMPLETED_NORMALLY",
                f.provider.findReadableDownloadedChapterDir(
                    goodChapter.name,
                    goodChapter.scanlator,
                    goodChapter.url,
                    goodManga.title,
                    f.secondSource,
                ),
            )
        }
    }

    @Test(timeout = 30_000)
    fun deleteChaptersWhileSiblingQueuedPreservesMangaDirectoryAndNoOpRenamePreservesQueue(): Unit = runBlocking {
        withHardeningFixture(startSourcesReady = true) { f ->
            val ch1 = f.chapter(1, "Downloaded Chapter")
            val ch2 = f.chapter(2, "Queued Chapter")
            f.registerChapters(ch1, ch2)
            f.createManager()
            withTimeout(10_000) { f.downloader.awaitInitialization() }

            val sourceDir = File(f.filesDir, "downloads/${f.provider.getSourceDirName(f.source)}")
            val mangaDir = File(sourceDir, f.provider.getMangaDirName(f.manga.title)).apply { check(mkdirs()) }
            val ch1Dir = f.createReadableDir(mangaDir, ch1)
            f.cache.invalidateCache()

            f.manager.downloadChapters(f.manga, listOf(ch2), autoStart = false)
            assertEquals(listOf(ch2.id), f.manager.queueState.value.map { it.chapter.id })

            f.manager.renameManga(f.manga, f.manga.title)
            assertEquals(
                "NO_OP_RENAME_MUST_PRESERVE_QUEUED_CHAPTER",
                listOf(ch2.id),
                f.manager.queueState.value.map { it.chapter.id },
            )

            f.manager.deleteChapters(listOf(ch1), f.manga, f.source)
            withTimeout(10_000) {
                while (ch1Dir.exists()) delay(20)
            }
            delay(100)
            assertTrue("EMPTY_MANGA_DIR_MUST_SURVIVE_WHILE_SIBLING_QUEUED", mangaDir.isDirectory)
            assertEquals(listOf(ch2.id), f.manager.queueState.value.map { it.chapter.id })
        }
    }

    private suspend fun withHardeningFixture(
        startSourcesReady: Boolean,
        block: suspend (HardeningFixture) -> Unit,
    ) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = HardeningFixture(target, startSourcesReady)
        var failure: Throwable? = null
        try {
            fixture.prepare()
            block(fixture)
        } catch (error: Throwable) {
            failure = error
        } finally {
            withContext(NonCancellable) {
                try {
                    fixture.close()
                } catch (cleanup: Throwable) {
                    if (failure == null) failure = cleanup else failure!!.addSuppressed(cleanup)
                }
            }
        }
        failure?.let { throw it }
    }
}

private class HardeningFixture(
    private val target: Context,
    private val startSourcesReady: Boolean,
) {
    private val uuid = UUID.randomUUID()
    private val prefix = "dl-hardening-$uuid"
    private val root = File(target.cacheDir.canonicalFile, prefix).apply { check(mkdir()) }
    val filesDir = File(root, "files").apply { check(mkdir()) }
    private val cacheDir = File(root, "cache").apply { check(mkdir()) }
    private val prefNames = ConcurrentHashMap.newKeySet<String>()
    val context: Context = object : ContextWrapper(target) {
        override fun getFilesDir(): File = this@HardeningFixture.filesDir
        override fun getCacheDir(): File = this@HardeningFixture.cacheDir
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val owned = "$prefix-$name"
            prefNames += owned
            return target.getSharedPreferences(owned, mode)
        }
    }

    val pngBytes: ByteArray = ByteArrayOutputStream().use { out ->
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        try {
            bmp.eraseColor(Color.WHITE)
            check(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
        } finally {
            bmp.recycle()
        }
        out.toByteArray()
    }

    @Volatile
    var pageListHandler: (suspend (SChapter) -> List<Page>)? = null

    @Volatile
    var mangaLookupHook: (suspend () -> Unit)? = null

    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Length", pngBytes.size.toString())
            .body(pngBytes.toResponseBody("image/png".toMediaType()))
            .build()
    }.build()

    val source: HttpSource = object : HttpSource() {
        override val id = (uuid.leastSignificantBits and Long.MAX_VALUE).coerceAtLeast(20_000_000L)
        override val name = "Hardening Source A"
        override val lang = "ja"
        override val baseUrl = "http://127.0.0.1"
        override val supportsLatest = false
        override val client = this@HardeningFixture.client
        override suspend fun getPageList(chapter: SChapter): List<Page> {
            pageListHandler?.let { return it(chapter) }
            return listOf(Page(0, "$baseUrl/p0", "$baseUrl/p0.png"))
        }
    }

    val secondSource: HttpSource = object : HttpSource() {
        override val id = source.id + 1
        override val name = "Hardening Source B"
        override val lang = "ja"
        override val baseUrl = "http://127.0.0.1"
        override val supportsLatest = false
        override val client = this@HardeningFixture.client
        override suspend fun getPageList(chapter: SChapter): List<Page> =
            listOf(Page(0, "$baseUrl/p0", "$baseUrl/p0.png"))
    }

    val sources = HardeningSourceManager(listOf(source, secondSource), startSourcesReady)

    val manga: Manga = Manga.create().copy(
        id = (uuid.mostSignificantBits and Long.MAX_VALUE).coerceAtLeast(20_000_000L),
        source = source.id,
        title = "Hardening Manga $uuid",
        url = "/hardening/$uuid",
    )

    private val mangas = ConcurrentHashMap<Long, Manga>().apply { put(manga.id, manga) }
    private val chapters = ConcurrentHashMap<Long, Chapter>()

    val downloadPreferences = DownloadPreferences(
        AndroidPreferenceStore(context, context.getSharedPreferences("dl_prefs", Context.MODE_PRIVATE)),
    ).apply {
        saveChaptersAsCBZ.set(false)
        splitTallImages.set(false)
        parallelPageLimit.set(1)
        parallelSourceLimit.set(1)
    }

    val translationPreferences = TranslationPreferences(
        AndroidPreferenceStore(context, context.getSharedPreferences("tx_prefs", Context.MODE_PRIVATE)),
    ).apply {
        translationMasterEnabled.set(false)
        translationEnabled.set(false)
        liveTranslate.set(false)
        nightReadEnabled.set(false)
    }

    private val getManga = GetManga(
        proxyRepo<MangaRepository> { method, args ->
            if (method == "getMangaById") {
                mangaLookupHook?.invoke()
                mangas[args?.get(0) as Long]
            } else {
                error("Unexpected MangaRepository.$method")
            }
        },
    )
    private val getChapter = GetChapter(
        proxyRepo<ChapterRepository> { method, args ->
            if (method == "getChapterById") {
                chapters[args?.get(0) as Long]
            } else {
                error("Unexpected ChapterRepository.$method")
            }
        },
    )
    private val getCategories = GetCategories(
        proxyRepo<CategoryRepository> { method, _ ->
            if (method == "getCategoriesByMangaId") emptyList<Any>() else error("Unexpected CategoryRepository.$method")
        },
    )
    private val getTracks = GetTracks(
        proxyRepo<TrackRepository> { method, _ ->
            if (method == "getTracksByMangaId") emptyList<Any>() else error("Unexpected TrackRepository.$method")
        },
    )

    lateinit var provider: DownloadProvider
    lateinit var cache: DownloadCache
    lateinit var translations: TranslationManager
    lateinit var translationCache: TranslationCache
    lateinit var manager: DownloadManager
    lateinit var downloader: Downloader

    private val leases = mutableListOf<HardeningLease>()
    private val scopeOwners = mutableListOf<Any>()
    private val preExistingNotifications: Set<Int> = target.getSystemService(NotificationManager::class.java)
        ?.activeNotifications?.map { it.id }?.toSet().orEmpty()
    private var chapterCache: ChapterCache? = null
    private var engine: TranslationEngineService? = null

    fun chapter(index: Int, name: String): Chapter = Chapter.create().copy(
        id = (manga.id xor (0x2000000000000000L + index)),
        mangaId = manga.id,
        name = name,
        url = "/ch/$index",
        sourceOrder = index.toLong(),
    )

    fun registerManga(m: Manga) {
        mangas[m.id] = m
    }

    fun registerChapters(vararg items: Chapter) {
        items.forEach { chapters[it.id] = it }
    }

    fun createReadableDir(mangaDir: File, ch: Chapter): File {
        val dir = File(mangaDir, provider.getChapterDirName(ch.name, ch.scanlator, ch.url)).apply { check(mkdir()) }
        File(dir, "001.png").writeBytes(pngBytes)
        return dir
    }

    fun seedStore(vararg downloads: Download) {
        val store = DownloadStore(context, sources, Injekt.get(), getManga, getChapter)
        store.addAll(downloads.toList())
        check(context.getSharedPreferences("active_downloads", Context.MODE_PRIVATE).edit().commit())
    }

    fun seedSessionOutputs(chapterId: Long, mangaId: Long) {
        @Suppress("UNCHECKED_CAST")
        val translated = hardeningField(translations, "_translatedIds") as MutableStateFlow<Set<Long>>

        @Suppress("UNCHECKED_CAST")
        val nightDone = hardeningField(translations, "_nightDoneIds") as MutableStateFlow<Set<Long>>

        @Suppress("UNCHECKED_CAST")
        val map = hardeningField(translations, "sessionChapterManga") as MutableMap<Long, Long>
        translated.value = translated.value + chapterId
        nightDone.value = nightDone.value + chapterId
        map[chapterId] = mangaId
    }

    fun prepare() {
        val folder = object : FolderProvider {
            override fun directory(): File = filesDir
            override fun path(): String = Uri.fromFile(filesDir).toString()
        }
        val storage = StorageManager(context, StoragePreferences(folder, InMemoryPreferenceStore()))
            .also(scopeOwners::add)
        provider = DownloadProvider(context, storage, LibraryPreferences(InMemoryPreferenceStore()))
        val readySources = HardeningSourceManager(listOf(source, secondSource), true)
        cache = DownloadCache(context, provider, readySources, Injekt.get(), storage).also(scopeOwners::add)
        chapterCache = ChapterCache(context, Injekt.get())

        lease(fullType<SourceManager>().type, sources)
        lease(fullType<DownloadPreferences>().type, downloadPreferences)
        lease(fullType<DownloadProvider>().type, provider)
        lease(fullType<ChapterCache>().type, requireNotNull(chapterCache))
        lease(fullType<GetManga>().type, getManga)
        lease(fullType<GetChapter>().type, getChapter)
        lease(fullType<GetCategories>().type, getCategories)
        lease(fullType<GetTracks>().type, getTracks)
        lease(fullType<TranslationPreferences>().type, translationPreferences)
        lease(fullType<TranslationStatsStore>().type, TranslationStatsStore(context))
        engine = TranslationEngineService(context).also {
            scopeOwners += it
            lease(fullType<TranslationEngineService>().type, it)
        }
        translationCache = TranslationCache(context, provider, readySources, translationPreferences)
            .also(scopeOwners::add)
        lease(fullType<TranslationCache>().type, translationCache)
        translations = TranslationManager(context).also {
            scopeOwners += it
            lease(fullType<TranslationManager>().type, it)
        }
    }

    fun createManager() {
        manager = DownloadManager(
            context = context,
            provider = provider,
            cache = cache,
            getCategories = getCategories,
            sourceManager = sources,
            downloadPreferences = downloadPreferences,
            getChapter = getChapter,
        )
        downloader = hardeningField(manager, "downloader") as Downloader
        scopeOwners += downloader
        lease(fullType<DownloadManager>().type, manager)
    }

    suspend fun close() {
        sources.register()
        for (owner in scopeOwners.asReversed()) {
            val scope = hardeningField(owner, "scope") as CoroutineScope
            withTimeout(10_000) { requireNotNull(scope.coroutineContext[Job]).cancelAndJoin() }
        }
        engine?.shutdown()
        chapterCache?.let { (hardeningField(it, "diskCache") as Closeable).close() }
        leases.asReversed().forEach(Closeable::close)
        val notifications = NotificationManagerCompat.from(target)
        listOf(
            Notifications.ID_DOWNLOAD_CHAPTER_PROGRESS,
            Notifications.ID_DOWNLOAD_CHAPTER_ERROR,
            Notifications.ID_TRANSLATION_PROGRESS,
            Notifications.ID_MODEL_DOWNLOAD,
        ).filter { it !in preExistingNotifications }.forEach(notifications::cancel)
        for (name in prefNames) {
            target.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
            target.deleteSharedPreferences(name)
        }
        root.deleteRecursively()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private fun lease(type: Type, value: Any) {
        leases += HardeningLease(type, value)
    }
}

private fun writeCbz(target: File, entryName: String, bytes: ByteArray) {
    ZipOutputStream(target.outputStream()).use { zip ->
        zip.putNextEntry(ZipEntry(entryName))
        zip.write(bytes)
        zip.closeEntry()
    }
}

private class HardeningSourceManager(
    private val list: List<HttpSource>,
    initiallyReady: Boolean,
) : SourceManager {
    private val ready = MutableStateFlow(initiallyReady)
    private val visible = MutableStateFlow<List<Source>>(if (initiallyReady) list else emptyList())
    override val isInitialized: StateFlow<Boolean> = ready.asStateFlow()
    override val sources: Flow<List<Source>> = visible
    override fun get(sourceKey: Long): Source? = visible.value.firstOrNull { it.id == sourceKey }
    override fun getOrStub(sourceKey: Long): Source = get(sourceKey) ?: StubSource(sourceKey, "ja", "Stub")
    override fun getAll(): List<Source> = visible.value
    override fun getOnlineSources(): List<HttpSource> = visible.value.filterIsInstance<HttpSource>()
    override fun getStubSources(): List<StubSource> = emptyList()
    fun register() {
        visible.value = list
        ready.value = true
    }
}

private inline fun <reified T> proxyRepo(
    crossinline handler: suspend (String, Array<out Any?>?) -> Any?,
): T = Proxy.newProxyInstance(
    T::class.java.classLoader,
    arrayOf(T::class.java),
) { _, method, args ->
    if (args != null && args.isNotEmpty() && args.last() is kotlin.coroutines.Continuation<*>) {
        val cont = args.last()
        val realArgs = args.copyOf(args.size - 1)
        val suspendFn: suspend () -> Any? = { handler(method.name, realArgs) }
        val invokeMethod = suspendFn.javaClass.methods.first {
            it.name == "invoke" && it.parameterTypes.size == 1
        }
        invokeMethod.invoke(suspendFn, cont)
    } else {
        runBlocking { handler(method.name, args) }
    }
} as T

private class HardeningLease(private val type: Type, instance: Any) : Closeable {
    private val registrar = Injekt.registrar

    @Suppress("UNCHECKED_CAST")
    private val factories = registrar.javaClass.getDeclaredField("factories").apply { isAccessible = true }
        .get(registrar) as ConcurrentHashMap<Type, () -> Any>
    private val original = checkNotNull(factories[type])
    private val replacement: () -> Any = { instance }

    init {
        check(factories.replace(type, original, replacement))
    }

    override fun close() {
        check(factories.replace(type, replacement, original))
    }
}

private fun hardeningField(owner: Any, name: String): Any =
    checkNotNull(owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner))
