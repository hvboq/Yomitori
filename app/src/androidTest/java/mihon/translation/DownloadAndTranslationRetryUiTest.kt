package mihon.translation

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import eu.kanade.presentation.manga.components.ChapterDownloadAction
import eu.kanade.presentation.manga.components.ChapterDownloadIndicator
import eu.kanade.presentation.manga.components.ChapterNightStatus
import eu.kanade.presentation.manga.components.ChapterTranslationState
import eu.kanade.presentation.manga.components.MangaChapterListItem
import eu.kanade.presentation.updates.UpdatesUiModel
import eu.kanade.presentation.updates.updatesUiItems
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadJob
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.Downloader
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.download.model.DownloadFailure
import eu.kanade.tachiyomi.data.download.model.DownloadFailureCode
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.data.translation.ModelDownloadManager
import eu.kanade.tachiyomi.data.translation.TranslationCache
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationHeartbeatJob
import eu.kanade.tachiyomi.data.translation.TranslationJob
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.data.translation.TranslationStatsStore
import eu.kanade.tachiyomi.data.translation.TranslationStore
import eu.kanade.tachiyomi.data.translation.model.QueuePoolKey
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.translation.TranslationFailureHint
import eu.kanade.tachiyomi.ui.updates.UpdatesItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.repository.CategoryRepository
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetFavorites
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaCover
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.repository.TrackRepository
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.domain.updates.model.UpdatesWithRelations
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.fullType
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.lang.reflect.Proxy
import java.lang.reflect.Type
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class DownloadAndTranslationRetryUiTest {

    @get:Rule
    val compose = createComposeRule()

    @Test(timeout = 60_000)
    fun retryFailedDownloadsWakesErrorChapterWhileAnotherSourceIsRunningAndAttachesHttpBadge(): Unit = runBlocking {
        withIsolatedFixture { f ->
            val failSourceA = AtomicBoolean(true)
            val sourceBStarted = CompletableDeferred<Unit>()
            val releaseSourceB = CompletableDeferred<Unit>()

            val sourceA = object : HttpSource() {
                override val id = f.baseId + 1L
                override val name = "Retry Source A"
                override val lang = "ja"
                override val baseUrl = "http://127.0.0.1"
                override val supportsLatest = false
                override val client: OkHttpClient = OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        Response.Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(f.pngBytes.toResponseBody("image/png".toMediaType()))
                            .build()
                    }
                    .build()

                override suspend fun getPageList(chapter: SChapter): List<Page> =
                    listOf(Page(0, "$baseUrl/a/p0", imageUrl = null))

                override suspend fun getImageUrl(page: Page): String {
                    if (failSourceA.get()) {
                        throw HttpException(403)
                    }
                    return "$baseUrl/a/p0.png"
                }

                override fun pageListParse(response: Response): List<Page> = error("Unused")
            }

            val sourceB = object : HttpSource() {
                override val id = f.baseId + 2L
                override val name = "Blocked Source B"
                override val lang = "ja"
                override val baseUrl = "http://127.0.0.1"
                override val supportsLatest = false
                override suspend fun getPageList(chapter: SChapter): List<Page> {
                    sourceBStarted.complete(Unit)
                    releaseSourceB.await()
                    return listOf(Page(0, "$baseUrl/b/p0", imageUrl = "$baseUrl/b/p0.png"))
                }

                override fun pageListParse(response: Response): List<Page> = error("Unused")
            }

            f.registerSources(sourceA, sourceB)
            val mangaA = f.registerManga(sourceA.id, "Manga A", "/manga-a")
            val mangaB = f.registerManga(sourceB.id, "Manga B", "/manga-b")
            val chapterA = f.registerChapter(mangaA, 1, "Chapter A")
            val chapterB = f.registerChapter(mangaB, 1, "Chapter B")

            try {
                f.downloader.queueChapters(mangaA, listOf(chapterA), autoStart = false)
                f.downloader.queueChapters(mangaB, listOf(chapterB), autoStart = false)

                assertTrue(f.downloader.start(retryErrors = false))
                sourceBStarted.await()

                val downloadA = f.awaitDownload {
                    it.chapter.id == chapterA.id && it.status == Download.State.ERROR
                }
                assertTrue("DOWNLOADER_STILL_RUNNING_FOR_B", f.downloader.isRunning)
                assertEquals(
                    DownloadFailure(
                        code = DownloadFailureCode.HTTP_AUTH,
                        httpStatus = 403,
                        failedPages = 1,
                        totalPages = 1,
                    ),
                    downloadA.failure,
                )
                assertEquals("[DL_HTTP_AUTH · HTTP 403]", downloadA.failure?.badgeText())

                failSourceA.set(false)
                // Downloader is already running for Source B, so no new worker start is needed,
                // but the ERROR chapter must still re-queue, clear its failure, and complete.
                assertFalse(f.downloader.retryFailedDownloads(setOf(chapterA.id)))
                assertNull("FAILURE_CLEARED_ON_RETRY", downloadA.failure)
                assertEquals(Download.State.QUEUE, downloadA.status)

                withTimeout(15_000) {
                    while (downloadA.status != Download.State.DOWNLOADED) {
                        delay(25)
                    }
                }
                assertTrue("DOWNLOADER_STILL_ACTIVE_WHILE_B_HELD", f.downloader.isRunning)
            } finally {
                releaseSourceB.complete(Unit)
            }
        }
    }

    @Test(timeout = 60_000)
    fun translationStoreSanitizesHttpCodeAndRetryChapterClearsAllPauseHolds(): Unit = runBlocking {
        withIsolatedFixture { f ->
            val storeSource = object : HttpSource() {
                override val id = f.baseId + 3L
                override val name = "Translation Retry Source"
                override val lang = "ja"
                override val baseUrl = "http://127.0.0.1"
                override val supportsLatest = false
                override fun pageListParse(response: Response): List<Page> = error("Unused")
            }
            f.registerSources(storeSource)
            val manga = f.registerManga(storeSource.id, "Retry Manga", "/retry-manga")
            val chValid = f.registerChapter(manga, 1, "Chapter Valid")
            val chOutOfRange = f.registerChapter(manga, 2, "Chapter OutOfRange")
            val chUnknown = f.registerChapter(manga, 3, "Chapter Unknown")

            val roundTripStore = TranslationStore(
                context = f.context,
                json = Injekt.get(),
                getManga = f.getManga,
                getChapter = f.getChapter,
            )
            roundTripStore.save(
                items = listOf(
                    TranslationStore.Saved(
                        mangaId = manga.id,
                        chapterId = chValid.id,
                        method = "boxfill",
                        reRenderMethod = null,
                        errored = true,
                        failureCode = TranslationFailureCode.SERVER_AUTH,
                        failureHttpCode = 401,
                    ),
                    TranslationStore.Saved(
                        mangaId = manga.id,
                        chapterId = chOutOfRange.id,
                        method = "boxfill",
                        reRenderMethod = null,
                        errored = true,
                        failureCode = TranslationFailureCode.SERVER_HTTP,
                        failureHttpCode = 999,
                    ),
                    TranslationStore.Saved(
                        mangaId = manga.id,
                        chapterId = chUnknown.id,
                        method = "boxfill",
                        reRenderMethod = null,
                        errored = true,
                        failureCode = TranslationFailureCode.UNKNOWN,
                        failureHttpCode = 500,
                    ),
                ),
                paused = false,
                nightPaused = false,
            )
            val restoredList = roundTripStore.restore().associateBy { it.chapter.id }
            assertEquals(TranslationFailureCode.SERVER_AUTH, restoredList[chValid.id]?.failureCode)
            assertEquals(401, restoredList[chValid.id]?.failureHttpCode)
            assertEquals(TranslationFailureCode.SERVER_HTTP, restoredList[chOutOfRange.id]?.failureCode)
            assertNull(restoredList[chOutOfRange.id]?.failureHttpCode)
            assertEquals(TranslationFailureCode.UNKNOWN, restoredList[chUnknown.id]?.failureCode)
            assertNull(restoredList[chUnknown.id]?.failureHttpCode)

            // Seed one failed chapter carrying chapter-level + manga-level pause + HTTP 429.
            roundTripStore.save(
                items = listOf(
                    TranslationStore.Saved(
                        mangaId = manga.id,
                        chapterId = chValid.id,
                        method = "boxfill",
                        reRenderMethod = null,
                        errored = true,
                        mangaPaused = true,
                        paused = true,
                        failureCode = TranslationFailureCode.SERVER_RATE_LIMIT,
                        failureHttpCode = 429,
                    ),
                ),
                paused = false,
                nightPaused = false,
            )

            f.translationPreferences.translationMasterEnabled.set(true)
            f.translationPreferences.translationEnabled.set(true)
            val manager = f.createOwnedTranslationManager()
            manager.ensureRestored()
            manager.pause(night = false)

            val poolKey = QueuePoolKey(manga.id, night = false)
            assertTrue(poolKey in manager.pausedMangas.value)
            assertTrue(manager.isTranslatePaused.value)
            assertEquals(429, manager.queueState.value.single().failureHttpCode)

            val drainMutex = retryField(manager, "drainMutex") as Mutex
            drainMutex.lock()
            try {
                manager.retryChapter(chValid.id, TranslationItem.Kind.TRANSLATE)
                val retried = manager.queueState.value.single()
                assertEquals(TranslationItem.Status.QUEUE, retried.status)
                assertNull(retried.failureCode)
                assertNull(retried.failureHttpCode)
                assertFalse(retried.paused)
                assertFalse(poolKey in manager.pausedMangas.value)
                assertFalse(manager.isTranslatePaused.value)
            } finally {
                drainMutex.unlock()
                manager.clearQueue()
            }
        }
    }

    @Test(timeout = 60_000)
    fun composeChapterUpdatesAndQueueHintsExposeCodesAndOneTapRetryActions() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val config = Configuration(target.resources.configuration).apply { setLocale(Locale.KOREAN) }
        val korean = target.createConfigurationContext(config)

        var chapterAction by mutableStateOf<ChapterDownloadAction?>(null)
        var chapterTranslateClicks = 0
        var chapterNightClicks = 0
        var indicatorAction by mutableStateOf<ChapterDownloadAction?>(null)
        var updatesRetryClicks = 0

        val updateItem = UpdatesItem(
            update = UpdatesWithRelations(
                mangaId = 100L,
                mangaTitle = "업데이트 테스트 작품",
                chapterId = 200L,
                chapterName = "제3화",
                scanlator = null,
                chapterUrl = "/ch/3",
                read = false,
                bookmark = false,
                lastPageRead = 0L,
                sourceId = 1L,
                dateFetch = 0L,
                coverData = MangaCover(
                    mangaId = 100L,
                    sourceId = 1L,
                    isMangaFavorite = false,
                    url = null,
                    lastModified = 0L,
                ),
            ),
            downloadStateProvider = { Download.State.ERROR },
            downloadProgressProvider = { 0 },
            downloadFailureProvider = { DownloadFailure(DownloadFailureCode.TIMEOUT) },
        )

        compose.setContent {
            CompositionLocalProvider(LocalConfiguration provides config, LocalContext provides korean) {
                MaterialTheme {
                    Surface(modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
                        Column {
                            MangaChapterListItem(
                                title = "제1화",
                                date = "2026-12-02",
                                readProgress = null,
                                scanlator = null,
                                read = false,
                                bookmark = false,
                                selected = false,
                                downloadIndicatorEnabled = true,
                                downloadStateProvider = { Download.State.ERROR },
                                downloadProgressProvider = { 0 },
                                chapterSwipeStartAction = LibraryPreferences.ChapterSwipeAction.ToggleRead,
                                chapterSwipeEndAction = LibraryPreferences.ChapterSwipeAction.Download,
                                onLongClick = {},
                                onClick = {},
                                onDownloadClick = { chapterAction = it },
                                onTranslate = { chapterTranslateClicks++ },
                                translationStateProvider = { ChapterTranslationState.ERROR },
                                translationProgressProvider = { 0 },
                                onNightRender = { chapterNightClicks++ },
                                nightStateProvider = { ChapterNightStatus.ERROR },
                                nightProgressProvider = { null },
                                onChapterSwipe = {},
                                downloadFailureProvider = {
                                    DownloadFailure(DownloadFailureCode.HTTP_AUTH, httpStatus = 403)
                                },
                                translationFailureCodeProvider = { TranslationFailureCode.SERVER_RATE_LIMIT },
                                translationFailureHttpCodeProvider = { 429 },
                                nightFailureCodeProvider = { TranslationFailureCode.STORAGE },
                            )
                            ChapterDownloadIndicator(
                                enabled = true,
                                downloadStateProvider = { Download.State.ERROR },
                                downloadProgressProvider = { 0 },
                                onClick = { indicatorAction = it },
                            )
                            LazyColumn {
                                updatesUiItems(
                                    uiModels = listOf(UpdatesUiModel.Item(updateItem)),
                                    selectionMode = false,
                                    onUpdateSelected = { _, _, _ -> },
                                    onClickCover = {},
                                    onClickUpdate = {},
                                    onDownloadChapter = { _, action ->
                                        if (action == ChapterDownloadAction.START) {
                                            updatesRetryClicks++
                                        }
                                    },
                                )
                            }
                            TranslationFailureHint(
                                failureCode = TranslationFailureCode.SERVER_AUTH,
                                httpCode = 401,
                            )
                        }
                    }
                }
            }
        }

        val dlAuthText = "[DL_HTTP_AUTH · HTTP 403] ${korean.stringResource(MR.strings.download_failure_http_auth)}"
        compose.onNodeWithText(dlAuthText, useUnmergedTree = true).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(ChapterDownloadAction.START, chapterAction) }

        val txRateText = "[SERVER_RATE_LIMIT · HTTP 429] ${korean.stringResource(
            MR.strings.translation_failure_server_rate_limit,
        )}"
        compose.onNodeWithText(txRateText, useUnmergedTree = true).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, chapterTranslateClicks) }

        val nightStorageText = "[STORAGE] ${korean.stringResource(MR.strings.translation_failure_storage)}"
        compose.onNodeWithText(nightStorageText, useUnmergedTree = true).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, chapterNightClicks) }

        val dlTimeoutText = "[DL_TIMEOUT] ${korean.stringResource(MR.strings.download_failure_timeout)}"
        compose.onNodeWithText(dlTimeoutText, useUnmergedTree = true).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, updatesRetryClicks) }

        // Separate ChapterDownloadIndicator: 1-tap retry.
        compose.onAllNodes(
            androidx.compose.ui.test.hasContentDescription(korean.stringResource(MR.strings.chapter_error)),
        )[1]
            .performClick()
        compose.runOnIdle {
            assertEquals(ChapterDownloadAction.START, indicatorAction)
            indicatorAction = null
        }

        // Standalone TranslationFailureHint badge and localized body.
        compose.onNodeWithText("[SERVER_AUTH · HTTP 401]").assertIsDisplayed()
        compose.onNodeWithText(korean.stringResource(MR.strings.translation_failure_server_auth)).assertIsDisplayed()
    }

    /**
     * Separate Compose Popup window test for long-press retry menu on [ChapterDownloadIndicator].
     * Executed on API 36 physical hardware; headless API 37 swiftshader AVD omits Popup sub-window visibility.
     */
    @Test(timeout = 60_000)
    fun chapterDownloadErrorIndicatorLongPressMenuRetriesDownload() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val config = Configuration(target.resources.configuration).apply { setLocale(Locale.KOREAN) }
        val korean = target.createConfigurationContext(config)
        var indicatorAction by mutableStateOf<ChapterDownloadAction?>(null)

        compose.setContent {
            CompositionLocalProvider(LocalConfiguration provides config, LocalContext provides korean) {
                MaterialTheme {
                    Surface(modifier = Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
                        ChapterDownloadIndicator(
                            enabled = true,
                            downloadStateProvider = { Download.State.ERROR },
                            downloadProgressProvider = { 0 },
                            onClick = { indicatorAction = it },
                        )
                    }
                }
            }
        }

        compose.onNodeWithContentDescription(korean.stringResource(MR.strings.chapter_error))
            .performTouchInput { longClick() }
        compose.onNodeWithText(korean.stringResource(MR.strings.action_start_downloading_now)).assertIsDisplayed()
        compose.onNodeWithText(korean.stringResource(MR.strings.action_cancel)).assertIsDisplayed()
        compose.onNodeWithText(korean.stringResource(MR.strings.action_retry)).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(ChapterDownloadAction.START, indicatorAction) }
    }

    private suspend fun withIsolatedFixture(block: suspend (RetryFixture) -> Unit) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        check(target.packageName.startsWith("app.yomitori.yakuyomi.audit")) {
            "Isolated audit package required, got ${target.packageName}"
        }
        val fixture = RetryFixture(target)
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
                    val recorded = failure
                    if (recorded == null) failure = cleanup else recorded.addSuppressed(cleanup)
                }
            }
        }
        failure?.let { throw it }
    }
}

private class RetryFixture(private val target: Context) {
    private val uuid = UUID.randomUUID()
    val baseId: Long = ((uuid.leastSignificantBits and 0x0FFFFFFFL) + 80_000_000L)
    private val prefix = "err-retry-$uuid"
    private val root = File(target.cacheDir.canonicalFile, prefix).apply { check(mkdir()) }
    private val filesDir = File(root, "files").apply { check(mkdir()) }
    private val cacheDir = File(root, "cache").apply { check(mkdir()) }
    private val prefNames = ConcurrentHashMap.newKeySet<String>()

    val context: Context = object : ContextWrapper(target) {
        override fun getFilesDir(): File = this@RetryFixture.filesDir
        override fun getCacheDir(): File = this@RetryFixture.cacheDir
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val owned = "$prefix-$name"
            prefNames += owned
            return target.getSharedPreferences(owned, mode)
        }
    }

    val pngBytes: ByteArray = ByteArrayOutputStream().use { out ->
        val bmp = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        try {
            bmp.eraseColor(Color.WHITE)
            check(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
        } finally {
            bmp.recycle()
        }
        out.toByteArray()
    }

    private val sourceMap = ConcurrentHashMap<Long, HttpSource>()
    private val mangaMap = ConcurrentHashMap<Long, Manga>()
    private val chapterMap = ConcurrentHashMap<Long, Chapter>()
    private var nextChapterId = baseId + 1_000L
    private var nextMangaId = baseId + 100L

    private val ready = MutableStateFlow(true)
    private val sourcesFlow = MutableStateFlow<List<Source>>(emptyList())
    val sources: SourceManager = object : SourceManager {
        override val isInitialized: StateFlow<Boolean> = ready.asStateFlow()
        override val sources: Flow<List<Source>> = sourcesFlow
        override fun get(sourceKey: Long): Source? = sourceMap[sourceKey]
        override fun getOrStub(sourceKey: Long): Source = get(sourceKey) ?: StubSource(sourceKey, "ja", "Stub")
        override fun getAll(): List<Source> = sourcesFlow.value
        override fun getOnlineSources(): List<HttpSource> = sourceMap.values.toList()
        override fun getStubSources(): List<StubSource> = emptyList()
    }

    private val mangaRepo = retryProxyRepo<MangaRepository> { method, args ->
        when (method) {
            "getMangaById" -> checkNotNull(mangaMap[args?.get(0) as Long]) { "Missing retry fixture manga" }
            "getMangaByIdAsFlow" -> flowOf(checkNotNull(mangaMap[args?.get(0) as Long]))
            "getFavorites" -> mangaMap.values.filter { it.favorite }
            else -> error("Unexpected MangaRepository.$method")
        }
    }
    private val chapterRepo = retryProxyRepo<ChapterRepository> { method, args ->
        when (method) {
            "getChapterById" -> chapterMap[args?.get(0) as Long]
            "getChapterByMangaId" -> chapterMap.values.filter { it.mangaId == args?.get(0) as Long }
            "getChapterByMangaIdAsFlow" -> flowOf(chapterMap.values.filter { it.mangaId == args?.get(0) as Long })
            else -> error("Unexpected ChapterRepository.$method")
        }
    }
    val getManga = GetManga(mangaRepo)
    val getChapter = GetChapter(chapterRepo)
    private val getCategories = GetCategories(
        retryProxyRepo<CategoryRepository> { method, _ ->
            when (method) {
                "getCategoriesByMangaId", "getAll" -> emptyList<Any>()
                else -> error("Unexpected CategoryRepository.$method")
            }
        },
    )
    private val getTracks = GetTracks(
        retryProxyRepo<TrackRepository> { method, _ ->
            when (method) {
                "getTracksByMangaId" -> emptyList<Any>()
                "getTracksByMangaIdAsFlow" -> flowOf(emptyList<Any>())
                else -> error("Unexpected TrackRepository.$method")
            }
        },
    )

    val downloadPreferences = DownloadPreferences(
        AndroidPreferenceStore(context, context.getSharedPreferences("dl_prefs", Context.MODE_PRIVATE)),
    ).apply {
        saveChaptersAsCBZ.set(false)
        splitTallImages.set(false)
        parallelPageLimit.set(1)
        parallelSourceLimit.set(2)
    }

    val translationPreferences = TranslationPreferences(
        AndroidPreferenceStore(context, context.getSharedPreferences("tx_prefs", Context.MODE_PRIVATE)),
    ).apply {
        translationMasterEnabled.set(false)
        translationEnabled.set(false)
        liveTranslate.set(false)
        nightReadEnabled.set(false)
    }

    private lateinit var storage: StorageManager
    private lateinit var provider: DownloadProvider
    private lateinit var downloadCache: DownloadCache
    private lateinit var chapterCache: ChapterCache
    private lateinit var engine: TranslationEngineService
    private lateinit var translationCache: TranslationCache
    lateinit var downloader: Downloader
    private lateinit var downloadManager: DownloadManager
    private var defaultTranslations: TranslationManager? = null
    private val leases = mutableListOf<RetryLease>()
    private val scopeOwners = mutableListOf<Any>()

    suspend fun prepare() {
        val folder = object : FolderProvider {
            override fun directory(): File = filesDir
            override fun path(): String = Uri.fromFile(filesDir).toString()
        }
        storage = StorageManager(context, StoragePreferences(folder, InMemoryPreferenceStore()))
            .also(scopeOwners::add)
        provider = DownloadProvider(context, storage, LibraryPreferences(InMemoryPreferenceStore()))
        downloadCache = DownloadCache(context, provider, sources, Injekt.get(), storage)
            .also(scopeOwners::add)
        chapterCache = ChapterCache(context, Injekt.get())

        lease(fullType<SourceManager>().type, sources)
        lease(fullType<DownloadPreferences>().type, downloadPreferences)
        lease(fullType<DownloadProvider>().type, provider)
        lease(fullType<DownloadCache>().type, downloadCache)
        lease(fullType<ChapterCache>().type, chapterCache)
        lease(fullType<GetManga>().type, getManga)
        lease(fullType<GetFavorites>().type, GetFavorites(mangaRepo))
        lease(fullType<GetChapter>().type, getChapter)
        lease(fullType<GetChaptersByMangaId>().type, GetChaptersByMangaId(chapterRepo))
        lease(fullType<GetCategories>().type, getCategories)
        lease(fullType<GetTracks>().type, getTracks)
        lease(fullType<TranslationPreferences>().type, translationPreferences)
        lease(fullType<TranslationStatsStore>().type, TranslationStatsStore(context))

        engine = TranslationEngineService(context).also {
            scopeOwners += it
            lease(fullType<TranslationEngineService>().type, it)
        }
        translationCache = TranslationCache(context, provider, sources, translationPreferences)
            .also(scopeOwners::add)
        lease(fullType<TranslationCache>().type, translationCache)
        defaultTranslations = TranslationManager(context).also {
            scopeOwners += it
            lease(fullType<TranslationManager>().type, it)
            it.ensureRestored()
        }
        downloadManager = DownloadManager(
            context = context,
            provider = provider,
            cache = downloadCache,
            getCategories = getCategories,
            sourceManager = sources,
            downloadPreferences = downloadPreferences,
            getChapter = getChapter,
        )
        downloader = (retryField(downloadManager, "downloader") as Downloader).also(scopeOwners::add)
        lease(fullType<DownloadManager>().type, downloadManager)
        lease(fullType<ModelDownloadManager>().type, ModelDownloadManager(context))
        withTimeout(10_000) { downloader.awaitInitialization() }
    }

    fun registerSources(vararg newSources: HttpSource) {
        newSources.forEach { sourceMap[it.id] = it }
        sourcesFlow.value = sourceMap.values.toList()
    }

    fun registerManga(sourceId: Long, title: String, url: String): Manga {
        val m = Manga.create().copy(
            id = nextMangaId++,
            source = sourceId,
            title = title,
            url = url,
            favorite = true,
            initialized = true,
        )
        mangaMap[m.id] = m
        return m
    }

    fun registerChapter(owner: Manga, index: Int, name: String): Chapter {
        val ch = Chapter.create().copy(
            id = nextChapterId++,
            mangaId = owner.id,
            name = name,
            url = "${owner.url}/$index",
            chapterNumber = index.toDouble(),
            sourceOrder = index.toLong(),
        )
        chapterMap[ch.id] = ch
        return ch
    }

    fun createOwnedTranslationManager(): TranslationManager =
        TranslationManager(context).also(scopeOwners::add)

    suspend fun awaitDownload(predicate: (Download) -> Boolean): Download = withTimeout(15_000) {
        while (true) {
            downloader.queueState.value.firstOrNull(predicate)?.let { return@withTimeout it }
            delay(20)
        }
        error("Unreachable")
    }

    suspend fun close() {
        var failure: Throwable? = null
        suspend fun clean(block: suspend () -> Unit) {
            try {
                block()
            } catch (error: Throwable) {
                val recorded = failure
                if (recorded == null) failure = error else recorded.addSuppressed(error)
            }
        }
        clean {
            translationPreferences.translationMasterEnabled.set(false)
            translationPreferences.nightReadEnabled.set(false)
            defaultTranslations?.clearQueue()
        }
        if (::downloadManager.isInitialized) {
            clean { downloadManager.clearQueue() }
        }
        clean {
            TranslationJob.stop(target)
            TranslationHeartbeatJob.stop(target)
            DownloadJob.stop(target)
            val workManager = WorkManager.getInstance(target)
            val tags = listOf("Translator", "TranslatorHeartbeat", "Downloader")
            withTimeout(10_000) {
                while (tags.any { tag ->
                        workManager.getWorkInfosByTag(tag).get().any { !it.state.isFinished }
                    }
                ) {
                    delay(20)
                }
            }
        }
        clean {
            val notifications = NotificationManagerCompat.from(target)
            notifications.cancel(Notifications.ID_TRANSLATION_PROGRESS)
            notifications.cancel(Notifications.ID_DOWNLOAD_CHAPTER_PROGRESS)
            notifications.cancel(Notifications.ID_DOWNLOAD_CHAPTER_ERROR)
            notifications.cancel(Notifications.ID_MODEL_DOWNLOAD)
        }
        for (owner in scopeOwners.asReversed()) {
            clean {
                val scope = retryField(owner, "scope") as CoroutineScope
                withTimeout(10_000) { requireNotNull(scope.coroutineContext[Job]).cancelAndJoin() }
            }
        }
        if (::engine.isInitialized) {
            clean { engine.shutdown() }
        }
        if (::chapterCache.isInitialized) {
            clean { (retryField(chapterCache, "diskCache") as Closeable).close() }
        }
        for (lease in leases.asReversed()) {
            clean { lease.close() }
        }
        for (name in prefNames) {
            clean {
                target.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
                target.deleteSharedPreferences(name)
            }
        }
        clean { root.deleteRecursively() }
        failure?.let { throw it }
    }

    private fun lease(type: Type, value: Any) {
        leases += RetryLease(type, value)
    }
}

private inline fun <reified T> retryProxyRepo(
    crossinline handler: suspend (String, Array<out Any?>?) -> Any?,
): T = Proxy.newProxyInstance(
    T::class.java.classLoader,
    arrayOf(T::class.java),
) { proxy, method, args ->
    when (method.name) {
        "equals" -> proxy === args?.firstOrNull()
        "hashCode" -> System.identityHashCode(proxy)
        "toString" -> "RetryProxy(${T::class.java.simpleName})"
        else -> if (args != null && args.isNotEmpty() && args.last() is kotlin.coroutines.Continuation<*>) {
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
    }
} as T

private class RetryLease(private val type: Type, instance: Any) : Closeable {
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

private fun retryField(owner: Any, name: String): Any =
    checkNotNull(owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner))
