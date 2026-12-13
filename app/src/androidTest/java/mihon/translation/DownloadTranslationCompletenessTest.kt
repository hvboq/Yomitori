package mihon.translation

import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.hippo.unifile.UniFile
import eu.kanade.domain.chapter.interactor.GetAvailableScanlators
import eu.kanade.presentation.manga.components.ChapterDownloadAction
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadJob
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.Downloader
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.data.translation.CompletionManifestCodec
import eu.kanade.tachiyomi.data.translation.ModelDownloadManager
import eu.kanade.tachiyomi.data.translation.TranslationCache
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig.ModelGroup
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationHeartbeatJob
import eu.kanade.tachiyomi.data.translation.TranslationJob
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.data.translation.TranslationStatsStore
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.manga.MangaViewModel
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.TranslatingPageLoader
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.updates.UpdatesViewModel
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.ModelProgress
import li.joye.yakuyomi.engine.RemoteModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
import tachiyomi.domain.manga.interactor.GetMangaWithChapters
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.asMangaCover
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.domain.track.interactor.GetTracks
import tachiyomi.domain.track.repository.TrackRepository
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.domain.updates.interactor.GetUpdates
import tachiyomi.domain.updates.model.UpdatesWithRelations
import tachiyomi.domain.updates.repository.UpdatesRepository
import tachiyomi.domain.updates.service.UpdatesPreferences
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * Isolated real-ART completeness regression tests covering Wave 5 fixes:
 * filtered chapter selection preservation, non-mutating download cancellation UI state,
 * DownloadPageLoader InsertPage retry & TranslatingPageLoader secondary alias resolution,
 * ModelDownloadManager cancellation/delete generation isolation, TranslationJob preference-off
 * termination, and Korean localization coverage.
 */
@RunWith(AndroidJUnit4::class)
class DownloadTranslationCompletenessTest {

    @Test(timeout = 60_000)
    fun filteredChapterSelectionPreservesHiddenChaptersAndExcludesThemFromSelectAll(): Unit = runBlocking {
        withCompletenessFixture { f ->
            val unreadManga = f.manga.copy(
                chapterFlags = Manga.CHAPTER_SHOW_UNREAD or Manga.CHAPTER_SORTING_NUMBER or Manga.CHAPTER_SORT_ASC,
            )
            val chHiddenRead = f.chapter(1, "Ch 1 Read").copy(read = true)
            val chVisible1 = f.chapter(2, "Ch 2 Unread").copy(read = false)
            val chVisible2 = f.chapter(3, "Ch 3 Unread").copy(read = false)
            val chVisible3 = f.chapter(4, "Ch 4 Unread").copy(read = false)
            f.registerManga(unreadManga)
            f.registerChapters(chHiddenRead, chVisible1, chVisible2, chVisible3)

            val viewModel = f.createMangaViewModel(unreadManga.id)
            val initial = withTimeout(10_000) {
                viewModel.state.first {
                    it is MangaViewModel.State.Success && it.chapters.size == 4
                } as MangaViewModel.State.Success
            }
            assertEquals(
                "UNREAD_FILTER_HIDES_READ_CHAPTER",
                listOf(chVisible1.id, chVisible2.id, chVisible3.id),
                initial.processedChapters.map { it.id },
            )

            // Long-press range selection over filtered list must preserve hidden chapters in state.chapters.
            viewModel.toggleSelection(initial.processedChapters[0], selected = true, fromLongPress = true)
            val afterFirst = viewModel.state.value as MangaViewModel.State.Success
            viewModel.toggleSelection(afterFirst.processedChapters[2], selected = true, fromLongPress = true)
            val afterRange = viewModel.state.value as MangaViewModel.State.Success
            assertEquals("LONG_PRESS_PRESERVES_ALL_CHAPTERS", 4, afterRange.chapters.size)
            assertFalse(
                "HIDDEN_CHAPTER_REMAINS_UNSELECTED_ON_LONG_PRESS",
                afterRange.chapters.first { it.id == chHiddenRead.id }.selected,
            )
            assertEquals(
                "VISIBLE_RANGE_SELECTED",
                setOf(chVisible1.id, chVisible2.id, chVisible3.id),
                afterRange.chapters.filter { it.selected }.map { it.id }.toSet(),
            )

            // toggleAllSelection(true) must select only visible chapters and keep hidden chapters intact.
            viewModel.toggleAllSelection(false)
            viewModel.toggleAllSelection(true)
            val afterSelectAll = viewModel.state.value as MangaViewModel.State.Success
            assertEquals("SELECT_ALL_PRESERVES_ALL_CHAPTERS", 4, afterSelectAll.chapters.size)
            assertFalse(
                "SELECT_ALL_DOES_NOT_SELECT_HIDDEN_CHAPTER",
                afterSelectAll.chapters.first { it.id == chHiddenRead.id }.selected,
            )
            assertEquals(
                "SELECT_ALL_SELECTS_ONLY_VISIBLE_CHAPTERS",
                setOf(chVisible1.id, chVisible2.id, chVisible3.id),
                afterSelectAll.chapters.filter { it.selected }.map { it.id }.toSet(),
            )

            // Deselect first visible chapter, then invertSelection: only chVisible1 selected, hidden stays unselected.
            viewModel.toggleSelection(afterSelectAll.processedChapters[0], selected = false)
            viewModel.invertSelection()
            val afterInvert = viewModel.state.value as MangaViewModel.State.Success
            assertEquals("INVERT_PRESERVES_ALL_CHAPTERS", 4, afterInvert.chapters.size)
            assertFalse(
                "INVERT_DOES_NOT_SELECT_HIDDEN_CHAPTER",
                afterInvert.chapters.first { it.id == chHiddenRead.id }.selected,
            )
            assertEquals(
                "INVERT_TOGGLES_ONLY_VISIBLE_CHAPTERS",
                listOf(chVisible1.id),
                afterInvert.chapters.filter { it.selected }.map { it.id },
            )

            // Also verify downloaded filter hides non-downloaded chapters without dropping or selecting them.
            val downloadedManga = f.manga.copy(
                id = f.manga.id + 1,
                title = "Completeness Downloaded Filter ${f.uuid}",
                url = "/completeness/dl-filter/${f.uuid}",
                chapterFlags = Manga.CHAPTER_SHOW_DOWNLOADED or Manga.CHAPTER_SORTING_NUMBER or Manga.CHAPTER_SORT_ASC,
            )
            val chNotDownloaded = f.chapterFor(downloadedManga, 1, "Ch 1 Not Downloaded")
            val chDownloaded = f.chapterFor(downloadedManga, 2, "Ch 2 Downloaded")
            f.registerManga(downloadedManga)
            f.registerChapters(chNotDownloaded, chDownloaded)
            val dlDir = f.createReadableDir(downloadedManga, chDownloaded)
            f.downloadCache.addChapter(
                dlDir.name,
                requireNotNull(UniFile.fromFile(requireNotNull(dlDir.parentFile))),
                downloadedManga,
                requireNotNull(UniFile.fromFile(dlDir)),
            )

            val dlViewModel = f.createMangaViewModel(downloadedManga.id)
            val dlInitial = withTimeout(10_000) {
                dlViewModel.state.first {
                    it is MangaViewModel.State.Success &&
                        it.chapters.size == 2 &&
                        it.processedChapters.size == 1
                } as MangaViewModel.State.Success
            }
            assertEquals(listOf(chDownloaded.id), dlInitial.processedChapters.map { it.id })

            dlViewModel.toggleAllSelection(true)
            val dlAfterAll = dlViewModel.state.value as MangaViewModel.State.Success
            assertEquals("DOWNLOADED_FILTER_PRESERVES_HIDDEN_CHAPTER", 2, dlAfterAll.chapters.size)
            assertEquals(listOf(chDownloaded.id), dlAfterAll.chapters.filter { it.selected }.map { it.id })
            assertFalse(dlAfterAll.chapters.first { it.id == chNotDownloaded.id }.selected)
        }
    }

    @Test(timeout = 60_000)
    fun downloadCancellationUpdatesUiStateWithoutMutatingLiveDownload(): Unit = runBlocking {
        withCompletenessFixture { f ->
            val chMangaCancel = f.chapter(1, "Ch Manga Cancel")
            val chUpdatesCancel = f.chapter(2, "Ch Updates Cancel")
            f.registerChapters(chMangaCancel, chUpdatesCancel)

            // Queue both chapters without starting DownloadJob, then put both in ERROR so Downloader's
            // removeFromQueue does NOT rewrite status (exposing any out-of-band ViewModel mutation).
            f.downloadManager.downloadChapters(f.manga, listOf(chMangaCancel, chUpdatesCancel), autoStart = false)
            val liveMangaDownload = requireNotNull(f.downloadManager.getQueuedDownloadOrNull(chMangaCancel.id))
            val liveUpdatesDownload = requireNotNull(f.downloadManager.getQueuedDownloadOrNull(chUpdatesCancel.id))
            liveMangaDownload.status = Download.State.ERROR
            liveUpdatesDownload.status = Download.State.ERROR

            val mangaViewModel = f.createMangaViewModel(f.manga.id)
            val mangaReady = withTimeout(10_000) {
                mangaViewModel.state.first {
                    it is MangaViewModel.State.Success &&
                        it.chapters.any { item ->
                            item.id == chMangaCancel.id && item.downloadState == Download.State.ERROR
                        }
                } as MangaViewModel.State.Success
            }
            val mangaItem = mangaReady.chapters.first { it.id == chMangaCancel.id }
            mangaViewModel.runChapterDownloadActions(listOf(mangaItem), ChapterDownloadAction.CANCEL)

            val mangaAfterCancel = withTimeout(10_000) {
                mangaViewModel.state.first { state ->
                    val success = state as? MangaViewModel.State.Success ?: return@first false
                    success.chapters.first { item -> item.id == chMangaCancel.id }
                        .downloadState == Download.State.NOT_DOWNLOADED
                } as MangaViewModel.State.Success
            }
            assertEquals(
                "MANGA_UI_STATE_CLEARED_TO_NOT_DOWNLOADED",
                Download.State.NOT_DOWNLOADED,
                mangaAfterCancel.chapters.first { it.id == chMangaCancel.id }.downloadState,
            )
            assertEquals(0, mangaAfterCancel.chapters.first { it.id == chMangaCancel.id }.downloadProgress)
            assertNull(
                "MANGA_CANCEL_REMOVED_FROM_QUEUE",
                f.downloadManager.getQueuedDownloadOrNull(chMangaCancel.id),
            )
            assertEquals(
                "MANGA_CANCEL_MUST_NOT_MUTATE_DOWNLOAD_OUT_OF_BAND",
                Download.State.ERROR,
                liveMangaDownload.status,
            )

            // Verify the same non-mutating cancellation contract on UpdatesViewModel.
            val updateRow = UpdatesWithRelations(
                mangaId = f.manga.id,
                mangaTitle = f.manga.title,
                chapterId = chUpdatesCancel.id,
                chapterName = chUpdatesCancel.name,
                scanlator = chUpdatesCancel.scanlator,
                chapterUrl = chUpdatesCancel.url,
                read = false,
                bookmark = false,
                lastPageRead = 0L,
                sourceId = f.source.id,
                dateFetch = System.currentTimeMillis(),
                coverData = f.manga.asMangaCover(),
            )
            val updatesViewModel = f.createUpdatesViewModel(listOf(updateRow))
            val updatesReady = withTimeout(10_000) {
                updatesViewModel.state.first {
                    !it.isLoading &&
                        it.items.any { item ->
                            item.update.chapterId == chUpdatesCancel.id &&
                                item.downloadStateProvider() == Download.State.ERROR
                        }
                }
            }
            val updatesItem = updatesReady.items.first { it.update.chapterId == chUpdatesCancel.id }
            updatesViewModel.downloadChapters(listOf(updatesItem), ChapterDownloadAction.CANCEL)

            val updatesAfterCancel = withTimeout(10_000) {
                updatesViewModel.state.first {
                    it.items.first { item -> item.update.chapterId == chUpdatesCancel.id }
                        .downloadStateProvider() == Download.State.NOT_DOWNLOADED
                }
            }
            assertEquals(
                "UPDATES_UI_STATE_CLEARED_TO_NOT_DOWNLOADED",
                Download.State.NOT_DOWNLOADED,
                updatesAfterCancel.items.first { it.update.chapterId == chUpdatesCancel.id }.downloadStateProvider(),
            )
            assertEquals(
                0,
                updatesAfterCancel.items.first { it.update.chapterId == chUpdatesCancel.id }.downloadProgressProvider(),
            )
            assertNull(
                "UPDATES_CANCEL_REMOVED_FROM_QUEUE",
                f.downloadManager.getQueuedDownloadOrNull(chUpdatesCancel.id),
            )
            assertEquals(
                "UPDATES_CANCEL_MUST_NOT_MUTATE_DOWNLOAD_OUT_OF_BAND",
                Download.State.ERROR,
                liveUpdatesDownload.status,
            )
        }
    }

    @Test(timeout = 60_000)
    fun downloadPageLoaderRetriesInsertPageAndTranslatingLoaderResolvesSecondaryAlias(): Unit = runBlocking {
        withCompletenessFixture { f ->
            val ch = f.chapter(1, "Ch Secondary Alias")
            f.registerChapters(ch)

            val mangaDir = f.mangaDir(f.manga)
            val canonicalName = f.provider.getChapterDirName(ch.name, ch.scanlator, ch.url)
            // Primary canonical directory is metadata-only (no readable page image).
            val metadataOnlyPrimary = File(mangaDir, canonicalName).apply { check(mkdirs()) }
            File(metadataOnlyPrimary, ".yakuyomi").apply { check(mkdirs()) }
            File(metadataOnlyPrimary, ".yakuyomi/stale.txt").writeText("metadata-only")

            // Secondary readable alias (`_dl`) holds the actual downloaded page + completion manifest.
            val secondaryAliasDir = File(mangaDir, "${canonicalName}_dl").apply { check(mkdirs()) }
            File(secondaryAliasDir, "001.png").writeBytes(f.pngBytes)
            File(secondaryAliasDir, CompletionManifestCodec.PRIMARY)
                .writeBytes(CompletionManifestCodec.encode(setOf("001.png")))

            val readerChapter = ReaderChapter(ch)
            val downloadLoader = DownloadPageLoader(
                chapter = readerChapter,
                manga = f.manga,
                source = f.source,
                downloadManager = f.downloadManager,
                downloadProvider = f.provider,
            )
            val translatingLoader = TranslatingPageLoader(
                delegate = downloadLoader,
                chapter = readerChapter,
                manga = f.manga,
                source = f.source,
                downloadProvider = f.provider,
                translationManager = f.translations,
            )
            try {
                readerChapter.pageLoader = downloadLoader
                val pages = downloadLoader.getPages()
                assertEquals("LOOSE_PAGE_LOADED_FROM_SECONDARY_ALIAS", 1, pages.size)
                val parent = pages.single()
                parent.chapter = readerChapter
                assertEquals(Page.State.Ready, parent.status)

                val insertPage = InsertPage(parent).apply { status = Page.State.Ready }
                val parentReloadBefore = parent.reloadFlow.value
                val insertReloadBefore = insertPage.reloadFlow.value

                // retryPage(insertPage) must advance reload on BOTH parent and insertPage even when Ready.
                downloadLoader.retryPage(insertPage)
                assertEquals(Page.State.Ready, parent.status)
                assertEquals(Page.State.Ready, insertPage.status)
                assertTrue(
                    "RETRY_INSERT_PAGE_ADVANCES_PARENT_RELOAD",
                    parent.reloadFlow.value > parentReloadBefore,
                )
                assertTrue(
                    "RETRY_INSERT_PAGE_ADVANCES_INSERT_RELOAD",
                    insertPage.reloadFlow.value > insertReloadBefore,
                )

                // TranslatingPageLoader must resolve the secondary readable alias via findReadableDownloadedChapterDir.
                readerChapter.pageLoader = translatingLoader
                val wrappedPages = translatingLoader.getPages()
                val wrappedPage = wrappedPages.single()
                val reloadBeforeRefresh = wrappedPage.reloadFlow.value
                translatingLoader.refreshSelected(wrappedPage)

                var resolvedDir: UniFile? = null
                withTimeout(5_000) {
                    while (true) {
                        resolvedDir = completenessFieldOrNull(translatingLoader, "chapterDir") as UniFile?
                        if (resolvedDir != null && wrappedPage.reloadFlow.value > reloadBeforeRefresh) break
                        delay(10)
                    }
                }
                assertNotNull("TRANSLATING_LOADER_RESOLVED_SECONDARY_ALIAS", resolvedDir)
                assertEquals(
                    "RESOLVED_SECONDARY_ALIAS_NAME",
                    secondaryAliasDir.name,
                    resolvedDir?.name,
                )
                assertTrue(
                    "TRANSLATING_LOADER_REFRESHED_FROM_SECONDARY_ALIAS",
                    wrappedPage.reloadFlow.value > reloadBeforeRefresh,
                )
            } finally {
                translatingLoader.recycle()
            }
        }
    }

    @Test(timeout = 60_000)
    fun modelDownloadCancellationResetsIdleAndDeleteIsolatesStaleTransitions(): Unit = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        requireAuditPackage(target)
        val root = File(target.cacheDir.canonicalFile, "model-dl-complete-${UUID.randomUUID()}").apply {
            check(mkdir())
        }
        val modelsDir = File(root, "models").apply { check(mkdir()) }
        val isolatedContext = object : ContextWrapper(target) {
            override fun getFilesDir(): File = root
        }
        val models = listOf(
            RemoteModel("ocr", "ocr_fixture.ncnn.param", "https://fixture.invalid/0", 4L, "a".repeat(64)),
            RemoteModel("ocr", "ocr_fixture.ncnn.bin", "https://fixture.invalid/1", 4L, "b".repeat(64)),
        )
        val entered = CompletableDeferred<Unit>()
        val blockNextEnsure = MutableStateFlow(true)
        var capturedProgress: ((ModelProgress) -> Unit)? = null
        val releases = AtomicInteger(0)

        val manager = ModelDownloadManager(
            context = isolatedContext,
            fetchManifest = { models },
            ensureModels = { _, dir, onPublished, onProgress ->
                capturedProgress = onProgress
                if (blockNextEnsure.value) {
                    entered.complete(Unit)
                    awaitCancellation()
                } else {
                    for (model in models) {
                        File(dir, model.name).writeBytes(byteArrayOf(1, 2, 3, 4))
                        onPublished(model)
                        onProgress(ModelProgress.Done(model.role, model.name))
                    }
                }
            },
            releaseEngine = { releases.incrementAndGet() },
        )

        try {
            // 1. Cancellation during ensureModels must reset state to Idle (NOT Error).
            manager.download(ModelGroup.TRANSLATION)
            withTimeout(10_000) { entered.await() }
            assertTrue(
                "DOWNLOAD_STARTED_IN_RUNNING_STATE",
                manager.state.value is ModelDownloadManager.State.Running,
            )

            val managerScope = completenessField(manager, "scope") as CoroutineScope
            val activeChildren = requireNotNull(managerScope.coroutineContext[Job]).children.toList()
            assertEquals(1, activeChildren.size)
            activeChildren.single().cancelAndJoin()

            val afterCancel = withTimeout(10_000) {
                manager.state.first { it !is ModelDownloadManager.State.Running }
            }
            assertEquals("CANCELLATION_RESETS_TO_IDLE_NOT_ERROR", ModelDownloadManager.State.Idle, afterCancel)

            // 2. Run a completed download, then delete(): bumps filesRevision, removes files, resets Idle,
            //    and rejects stale progress updates from the previous generation.
            blockNextEnsure.value = false
            manager.download(ModelGroup.TRANSLATION)
            val afterDone = withTimeout(10_000) {
                manager.state.first { it is ModelDownloadManager.State.Done }
            }
            assertEquals(ModelDownloadManager.State.Done(ModelGroup.TRANSLATION), afterDone)
            val paramFile = File(modelsDir, "ocr_fixture.ncnn.param")
            val binFile = File(modelsDir, "ocr_fixture.ncnn.bin")
            assertTrue(paramFile.isFile && binFile.isFile)

            val revBeforeDelete = manager.filesRevision.value
            val staleProgress = requireNotNull(capturedProgress)
            val removed = manager.delete(ModelGroup.TRANSLATION)
            assertEquals("DELETE_REMOVED_BOTH_MODEL_FILES", 2, removed)
            assertEquals("DELETE_BUMPED_FILES_REVISION", revBeforeDelete + 1, manager.filesRevision.value)
            assertEquals("DELETE_RESET_STATE_TO_IDLE", ModelDownloadManager.State.Idle, manager.state.value)
            assertFalse("PARAM_FILE_REMOVED", paramFile.exists())
            assertFalse("BIN_FILE_REMOVED", binFile.exists())

            // A stale progress callback from the pre-delete generation must NOT overwrite Idle.
            staleProgress(ModelProgress.Downloading("ocr", "ocr_fixture.ncnn.bin", 2L, 4L))
            assertEquals("STALE_PROGRESS_IGNORED_AFTER_DELETE", ModelDownloadManager.State.Idle, manager.state.value)
        } finally {
            withContext(NonCancellable) {
                val managerScope = completenessField(manager, "scope") as CoroutineScope
                withTimeout(10_000) { requireNotNull(managerScope.coroutineContext[Job]).cancelAndJoin() }
                NotificationManagerCompat.from(target).cancel(Notifications.ID_MODEL_DOWNLOAD)
                root.deleteRecursively()
            }
        }
    }

    @Test(timeout = 60_000)
    fun translationJobTerminatesWhenMasterOrNightPreferenceDisabled(): Unit = runBlocking {
        withCompletenessFixture { f ->
            val chTranslate = f.chapter(1, "Ch Master Off")
            val chNight = f.chapter(2, "Ch Night Off")
            f.registerChapters(chTranslate, chNight)
            f.createReadableDir(f.manga, chNight)

            val workManager = WorkManager.getInstance(f.target)
            val drainMutex = completenessField(f.translations, "drainMutex") as Mutex
            val nightDrainMutex = completenessField(f.translations, "nightDrainMutex") as Mutex

            // Hold both drain mutexes so queued chapters remain observable without running native inference.
            drainMutex.withLock {
                nightDrainMutex.withLock {
                    // 1. Translation master switch OFF terminates running TranslationJob cleanly.
                    f.translationPreferences.translationMasterEnabled.set(true)
                    f.translationPreferences.nightReadEnabled.set(false)
                    f.translations.translate(f.manga, listOf(chTranslate))
                    assertTrue("MASTER_ON_HAS_PENDING_WORK", f.translations.hasPendingWork())

                    val translateWorkId = withTimeout(15_000) {
                        while (true) {
                            val running = workManager.getWorkInfosForUniqueWork("Translator").get()
                                .firstOrNull { it.state == WorkInfo.State.RUNNING }
                            if (running != null) return@withTimeout running.id
                            delay(25)
                        }
                        @Suppress("UNREACHABLE_CODE")
                        error("unreachable")
                    }
                    // Give TranslationJob time to pass initial setForegroundSafely() and enter combine().
                    delay(650)

                    // Flip preference directly (without TranslationJob.stop): combine(toggles) must terminate it.
                    f.translationPreferences.translationMasterEnabled.set(false)
                    assertFalse("MASTER_OFF_HAS_NO_PENDING_WORK", f.translations.hasPendingWork())
                    withTimeout(15_000) {
                        while (workManager.getWorkInfoById(translateWorkId).get()?.state != WorkInfo.State.SUCCEEDED) {
                            delay(25)
                        }
                    }
                    f.translations.clearQueue()

                    // 2. Night-read master switch OFF terminates running TranslationJob cleanly.
                    f.translationPreferences.translationMasterEnabled.set(false)
                    f.translationPreferences.nightReadEnabled.set(true)
                    assertTrue(f.translations.nightRender(f.manga, listOf(chNight)))
                    assertTrue("NIGHT_ON_HAS_PENDING_WORK", f.translations.hasPendingWork())

                    val nightWorkId = withTimeout(15_000) {
                        while (true) {
                            val running = workManager.getWorkInfosForUniqueWork("Translator").get()
                                .firstOrNull { it.state == WorkInfo.State.RUNNING && it.id != translateWorkId }
                            if (running != null) return@withTimeout running.id
                            delay(25)
                        }
                        @Suppress("UNREACHABLE_CODE")
                        error("unreachable")
                    }
                    delay(650)

                    f.translationPreferences.nightReadEnabled.set(false)
                    assertFalse("NIGHT_OFF_HAS_NO_PENDING_WORK", f.translations.hasPendingWork())
                    withTimeout(15_000) {
                        while (workManager.getWorkInfoById(nightWorkId).get()?.state != WorkInfo.State.SUCCEEDED) {
                            delay(25)
                        }
                    }
                    f.translations.clearQueue()
                }
            }
        }
    }

    @Test(timeout = 60_000)
    fun koreanLocalizationCoversNewDownloadTranslationAndNightReadStrings() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        requireAuditPackage(target)

        val koConfig = Configuration(target.resources.configuration).apply { setLocale(Locale.KOREAN) }
        val koContext = target.createConfigurationContext(koConfig)
        val hangulRegex = Regex("[\uAC00-\uD7A3]")

        val plainStrings = listOf(
            "reader_engine_loading" to MR.strings.reader_engine_loading,
            "model_dl_preparing" to MR.strings.model_dl_preparing,
            "pref_translation_on_download" to MR.strings.pref_translation_on_download,
            "quickstart_what_title" to MR.strings.quickstart_what_title,
            "nightread_chapter_status_done" to MR.strings.nightread_chapter_status_done,
        )
        for ((name, res) in plainStrings) {
            val resolved = koContext.stringResource(res)
            assertTrue(
                "Expected Korean Hangul for $name, got: $resolved",
                hangulRegex.containsMatchIn(resolved),
            )
        }

        val progress = koContext.stringResource(MR.strings.reader_translating_progress, 3, 12)
        assertTrue(
            "Expected Korean Hangul in reader_translating_progress, got: $progress",
            hangulRegex.containsMatchIn(progress),
        )
        assertTrue(
            "Expected formatted numbers in reader_translating_progress, got: $progress",
            progress.contains("3") && progress.contains("12"),
        )

        val downloading = koContext.stringResource(MR.strings.model_dl_downloading, "ocr.bin")
        assertTrue(
            "Expected Korean Hangul in model_dl_downloading, got: $downloading",
            hangulRegex.containsMatchIn(downloading) && downloading.contains("ocr.bin"),
        )

        val progressSubtitle = koContext.stringResource(MR.strings.model_dl_progress_subtitle, "준비 중", 50)
        assertTrue(
            "Expected formatted model_dl_progress_subtitle, got: $progressSubtitle",
            hangulRegex.containsMatchIn(progressSubtitle) && progressSubtitle.contains("50"),
        )
    }

    @Test(timeout = 60_000)
    fun cancelActiveMangaForDeletionClearsAndPersistsDownloadingPendingMarks(): Unit = runBlocking {
        withCompletenessFixture { f ->
            val ch = f.chapter(1, "Ch Pending Downloading")
            f.registerChapters(ch)
            f.translations.markForTranslate(ch.id)
            f.translations.markForNight(ch.id)
            assertTrue(f.translations.isPendingTranslate(ch.id))
            assertTrue(f.translations.isPendingNight(ch.id))

            f.translations.cancelActiveMangaForDeletion(f.manga.id)
            assertFalse("PENDING_TRANSLATE_CLEARED_FOR_MANGA", f.translations.isPendingTranslate(ch.id))
            assertFalse("PENDING_NIGHT_CLEARED_FOR_MANGA", f.translations.isPendingNight(ch.id))

            // Verify persistence across cold restore so cleared marks do not resurrect.
            val fresh = TranslationManager(f.context)
            try {
                fresh.ensureRestored()
                assertFalse("PENDING_TRANSLATE_STAYED_CLEARED_AFTER_RESTORE", fresh.isPendingTranslate(ch.id))
                assertFalse("PENDING_NIGHT_STAYED_CLEARED_AFTER_RESTORE", fresh.isPendingNight(ch.id))
            } finally {
                withContext(NonCancellable) {
                    val freshScope = completenessField(fresh, "scope") as CoroutineScope
                    withTimeout(10_000) { requireNotNull(freshScope.coroutineContext[Job]).cancelAndJoin() }
                }
            }
        }
    }

    @Test(timeout = 60_000)
    fun renameChapterMovesArchiveBackupsCancelsPendingAndUpdatesCaches(): Unit = runBlocking {
        withCompletenessFixture { f ->
            val chOld = f.chapter(1, "Ch Original Archive")
            val chNew = chOld.copy(name = "Ch Renamed Archive")
            f.registerChapters(chOld, chNew)

            val mangaDir = f.mangaDir(f.manga)
            val oldBase = f.provider.getChapterDirName(chOld.name, chOld.scanlator, chOld.url)
            val oldCbz = File(mangaDir, "$oldBase.cbz")
            java.util.zip.ZipOutputStream(oldCbz.outputStream()).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("001.png"))
                zip.write(f.pngBytes)
                zip.closeEntry()
            }
            val oldBak = File(mangaDir, "${oldCbz.name}.yomitori-original-${f.uuid}.bak")
            oldBak.writeBytes(oldCbz.readBytes())

            val mangaUni = checkNotNull(UniFile.fromFile(mangaDir))
            f.downloadCache.addChapter(oldCbz.name, mangaUni, f.manga)
            f.translations.markForTranslate(chOld.id)

            f.downloadManager.renameChapter(f.source, f.manga, chOld, chNew)

            val newBase = f.provider.getChapterDirName(chNew.name, chNew.scanlator, chNew.url)
            val newCbz = File(mangaDir, "$newBase.cbz")
            val newBak = File(mangaDir, "${newCbz.name}.yomitori-original-${f.uuid}.bak")
            assertFalse("OLD_CBZ_RENAMED", oldCbz.exists())
            assertFalse("OLD_BAK_RENAMED", oldBak.exists())
            assertTrue("NEW_CBZ_EXISTS", newCbz.isFile)
            assertTrue("NEW_BAK_EXISTS", newBak.isFile)
            assertFalse("OLD_PENDING_TRANSLATE_CLEARED", f.translations.isPendingTranslate(chOld.id))
            assertTrue(
                "NEW_CHAPTER_IN_DOWNLOAD_CACHE",
                f.downloadCache.isChapterDownloaded(
                    chNew.name,
                    chNew.scanlator,
                    chNew.url,
                    f.manga.title,
                    f.source.id,
                    skipCache = false,
                ),
            )
            assertFalse(
                "OLD_CHAPTER_REMOVED_FROM_DOWNLOAD_CACHE",
                f.downloadCache.isChapterDownloaded(
                    chOld.name,
                    chOld.scanlator,
                    chOld.url,
                    f.manga.title,
                    f.source.id,
                    skipCache = false,
                ),
            )
        }
    }

    @Test(timeout = 60_000)
    fun downloadCachePersistsAddedChapterVersionAcrossColdRestore(): Unit = runBlocking {
        withCompletenessFixture { f ->
            val ch1 = f.chapter(1, "Ch Unscanned")
            val ch2 = f.chapter(2, "Ch PostScan Added")
            f.registerChapters(ch1, ch2)
            val ch1Dir = f.createReadableDir(f.manga, ch1)
            val mangaUni = checkNotNull(UniFile.fromFile(f.mangaDir(f.manga)))

            // Adding before any full scan keeps bodyValidationVersion=0 and must NOT persist an incomplete cache.
            f.downloadCache.addChapter(ch1Dir.name, mangaUni, f.manga)
            val unscannedRoot = completenessField(f.downloadCache, "rootDownloadsDir")
            assertEquals("UNSCANNED_BODY_VERSION_IS_0", 0, completenessField(unscannedRoot, "bodyValidationVersion"))
            val diskCacheFile = File(f.context.cacheDir, "dl_index_cache_v4")
            (completenessFieldOrNull(f.downloadCache, "updateDiskCacheJob") as Job?)?.join()
            assertFalse("UNSCANNED_ADD_MUST_NOT_WRITE_DISK_CACHE", diskCacheFile.exists())

            // Trigger full scan so bodyValidationVersion becomes 1, then add ch2 via addChapter.
            f.downloadCache.isChapterDownloaded(
                ch1.name,
                ch1.scanlator,
                ch1.url,
                f.manga.title,
                f.source.id,
                skipCache = false,
            )
            withTimeout(10_000) {
                (completenessFieldOrNull(f.downloadCache, "renewalJob") as Job?)?.join()
                while ((completenessField(f.downloadCache, "lastRenew") as Long) == 0L) {
                    delay(10)
                }
            }
            val ch2Dir = f.createReadableDir(f.manga, ch2)
            f.downloadCache.addChapter(ch2Dir.name, mangaUni, f.manga)

            val scannedRoot = completenessField(f.downloadCache, "rootDownloadsDir")
            assertEquals(
                "ROOT_DIR_HAS_BODY_VALIDATION_VERSION_1",
                1,
                completenessField(scannedRoot, "bodyValidationVersion"),
            )

            withTimeout(10_000) {
                while (!diskCacheFile.isFile || diskCacheFile.length() == 0L) {
                    delay(50)
                }
                val diskJob = completenessFieldOrNull(f.downloadCache, "updateDiskCacheJob") as Job?
                diskJob?.join()
            }

            val restoredCache = DownloadCache(
                context = f.context,
                provider = f.provider,
                sourceManager = Injekt.get(),
                extensionManager = Injekt.get(),
                storageManager = f.storage,
            )
            try {
                // Wait for DownloadCache init's async disk-cache restore to set lastRenew before querying.
                withTimeout(10_000) {
                    while ((completenessField(restoredCache, "lastRenew") as Long) == 0L) {
                        delay(10)
                    }
                }
                assertTrue(
                    "RESTORED_PRE_SCAN_CHAPTER_PRESENT",
                    restoredCache.isChapterDownloaded(
                        ch1.name,
                        ch1.scanlator,
                        ch1.url,
                        f.manga.title,
                        f.source.id,
                        skipCache = false,
                    ),
                )
                assertTrue(
                    "RESTORED_ADDED_CHAPTER_PRESENT",
                    restoredCache.isChapterDownloaded(
                        ch2.name,
                        ch2.scanlator,
                        ch2.url,
                        f.manga.title,
                        f.source.id,
                        skipCache = false,
                    ),
                )
                assertNull(
                    "RESTORED_FROM_DISK_CACHE_WITHOUT_FULL_RENEW",
                    completenessFieldOrNull(restoredCache, "renewalJob"),
                )
            } finally {
                withContext(NonCancellable) {
                    val cacheScope = completenessField(restoredCache, "scope") as CoroutineScope
                    withTimeout(10_000) { requireNotNull(cacheScope.coroutineContext[Job]).cancelAndJoin() }
                }
            }
        }
    }

    private suspend fun withCompletenessFixture(block: suspend (CompletenessFixture) -> Unit) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        requireAuditPackage(target)
        val fixture = CompletenessFixture(target)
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

    private fun requireAuditPackage(context: Context) {
        assertTrue(
            "Expected isolated audit package, got ${context.packageName}",
            context.packageName.startsWith("app.yomitori.yakuyomi.audit"),
        )
    }
}

private class CompletenessFixture(val target: Context) {
    val uuid: UUID = UUID.randomUUID()
    private val prefix = "dl-tx-complete-$uuid"
    private val root = File(target.cacheDir.canonicalFile, prefix).apply { check(mkdir()) }
    private val filesDir = File(root, "files").apply { check(mkdir()) }
    private val cacheDir = File(root, "cache").apply { check(mkdir()) }
    private val prefNames = ConcurrentHashMap.newKeySet<String>()

    val context: Context = object : ContextWrapper(target) {
        override fun getFilesDir(): File = this@CompletenessFixture.filesDir
        override fun getCacheDir(): File = this@CompletenessFixture.cacheDir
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

    val source: HttpSource = object : HttpSource() {
        override val id = (uuid.leastSignificantBits and Long.MAX_VALUE).coerceAtLeast(50_000_000L)
        override val name = "Completeness Source $uuid"
        override val lang = "ja"
        override val baseUrl = "http://127.0.0.1"
        override val supportsLatest = false
        override suspend fun getPageList(chapter: SChapter): List<Page> =
            listOf(Page(0, "$baseUrl/p0", "$baseUrl/p0.png"))
    }

    val manga: Manga = Manga.create().copy(
        id = (uuid.mostSignificantBits and Long.MAX_VALUE).coerceAtLeast(50_000_000L),
        source = source.id,
        title = "Completeness Manga $uuid",
        url = "/completeness/$uuid",
        favorite = true,
        initialized = true,
    )

    private val mangas = ConcurrentHashMap<Long, Manga>().apply { put(manga.id, manga) }
    private val chapters = ConcurrentHashMap<Long, Chapter>()

    val libraryPreferences = LibraryPreferences(
        AndroidPreferenceStore(context, context.getSharedPreferences("lib_prefs", Context.MODE_PRIVATE)),
    ).apply {
        autoRefreshMangaOnOpen.set(false)
    }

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
        keepMaterials.set(true)
        inpaintMethod.set("boxfill")
        liveInpaintMethod.set("boxfill")
    }

    private val updatesPreferences = UpdatesPreferences(
        AndroidPreferenceStore(context, context.getSharedPreferences("updates_prefs", Context.MODE_PRIVATE)),
    )

    private val sources = object : SourceManager {
        private val ready = MutableStateFlow(true)
        private val list = MutableStateFlow<List<Source>>(listOf(source))
        override val isInitialized: StateFlow<Boolean> = ready.asStateFlow()
        override val sources: Flow<List<Source>> = list
        override fun get(sourceKey: Long): Source? = source.takeIf { it.id == sourceKey }
        override fun getOrStub(sourceKey: Long): Source = get(sourceKey) ?: StubSource(sourceKey, "ja", "Stub")
        override fun getAll(): List<Source> = list.value
        override fun getOnlineSources(): List<HttpSource> = listOf(source)
        override fun getStubSources(): List<StubSource> = emptyList()
    }

    private val mangaRepo = completenessProxyRepo<MangaRepository> { method, args ->
        when (method) {
            "getMangaById" -> checkNotNull(mangas[args?.get(0) as Long]) { "Missing fixture manga" }
            "getMangaByIdAsFlow" -> flowOf(checkNotNull(mangas[args?.get(0) as Long]))
            "getFavorites" -> mangas.values.filter { it.favorite }
            else -> error("Unexpected MangaRepository.$method")
        }
    }

    private val chapterRepo = completenessProxyRepo<ChapterRepository> { method, args ->
        when (method) {
            "getChapterById" -> chapters[args?.get(0) as Long]
            "getChapterByMangaId" -> chapters.values.filter { it.mangaId == args?.get(0) as Long }
            "getChapterByMangaIdAsFlow" -> flowOf(chapters.values.filter { it.mangaId == args?.get(0) as Long })
            "getScanlatorsByMangaId" -> emptyList<String>()
            "getScanlatorsByMangaIdAsFlow" -> flowOf(emptyList<String>())
            else -> error("Unexpected ChapterRepository.$method")
        }
    }

    private val getManga = GetManga(mangaRepo)
    private val getChapter = GetChapter(chapterRepo)
    private val getCategories = GetCategories(
        completenessProxyRepo<CategoryRepository> { method, _ ->
            when (method) {
                "getCategoriesByMangaId", "getAll" -> emptyList<Any>()
                else -> error("Unexpected CategoryRepository.$method")
            }
        },
    )
    private val getTracks = GetTracks(
        completenessProxyRepo<TrackRepository> { method, _ ->
            when (method) {
                "getTracksByMangaId" -> emptyList<Any>()
                "getTracksByMangaIdAsFlow" -> flowOf(emptyList<Any>())
                else -> error("Unexpected TrackRepository.$method")
            }
        },
    )

    lateinit var storage: StorageManager
    lateinit var provider: DownloadProvider
    lateinit var downloadCache: DownloadCache
    lateinit var downloadManager: DownloadManager
    lateinit var downloader: Downloader
    lateinit var translationCache: TranslationCache
    lateinit var translations: TranslationManager

    private lateinit var engine: TranslationEngineService
    private lateinit var chapterCache: ChapterCache
    private val leases = mutableListOf<CompletenessLease>()
    private val scopeOwners = mutableListOf<Any>()
    private val viewModelScopes = mutableListOf<CoroutineScope>()
    private val preExistingNotifications: Set<Int> = target.getSystemService(NotificationManager::class.java)
        ?.activeNotifications?.map { it.id }?.toSet().orEmpty()

    fun chapter(index: Int, name: String): Chapter = chapterFor(manga, index, name)

    fun chapterFor(owner: Manga, index: Int, name: String): Chapter = Chapter.create().copy(
        id = owner.id xor (0x3000000000000000L + index),
        mangaId = owner.id,
        name = name,
        url = "/completeness/${owner.id}/ch/$index",
        chapterNumber = index.toDouble(),
        sourceOrder = index.toLong(),
    )

    fun registerManga(m: Manga) {
        mangas[m.id] = m
    }

    fun registerChapters(vararg items: Chapter) {
        items.forEach { chapters[it.id] = it }
    }

    fun mangaDir(owner: Manga): File = File(
        filesDir,
        "downloads/${provider.getSourceDirName(source)}/${provider.getMangaDirName(owner.title)}",
    ).apply { check(mkdirs() || isDirectory) }

    fun createReadableDir(owner: Manga, ch: Chapter): File {
        val dir = File(mangaDir(owner), provider.getChapterDirName(ch.name, ch.scanlator, ch.url))
            .apply { check(mkdirs() || isDirectory) }
        File(dir, "001.png").writeBytes(pngBytes)
        return dir
    }

    suspend fun prepare() {
        val folder = object : FolderProvider {
            override fun directory(): File = filesDir
            override fun path(): String = Uri.fromFile(filesDir).toString()
        }
        storage = StorageManager(context, StoragePreferences(folder, InMemoryPreferenceStore()))
            .also(scopeOwners::add)
        provider = DownloadProvider(context, storage, libraryPreferences)
        downloadCache = DownloadCache(context, provider, sources, Injekt.get(), storage).also(scopeOwners::add)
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
        translations = TranslationManager(context).also {
            scopeOwners += it
            lease(fullType<TranslationManager>().type, it)
        }
        translations.ensureRestored()

        downloadManager = DownloadManager(
            context = context,
            provider = provider,
            cache = downloadCache,
            getCategories = getCategories,
            sourceManager = sources,
            downloadPreferences = downloadPreferences,
            getChapter = getChapter,
        )
        downloader = completenessField(downloadManager, "downloader") as Downloader
        scopeOwners += downloader
        lease(fullType<DownloadManager>().type, downloadManager)
        withTimeout(10_000) { downloader.awaitInitialization() }
    }

    fun createMangaViewModel(mangaId: Long): MangaViewModel {
        val vm = MangaViewModel(
            context = context,
            mangaId = mangaId,
            isFromSource = false,
            libraryPreferences = libraryPreferences,
            downloadManager = downloadManager,
            downloadCache = downloadCache,
            translationManager = translations,
            translationCache = translationCache,
            storageManager = storage,
            translationPreferences = translationPreferences,
            getMangaAndChapters = GetMangaWithChapters(mangaRepo, chapterRepo),
            getAvailableScanlators = GetAvailableScanlators(chapterRepo),
            getCategories = getCategories,
            getTracks = getTracks,
            mangaRepository = mangaRepo,
        )
        viewModelScopes += vm.viewModelScope
        return vm
    }

    fun createUpdatesViewModel(updates: List<UpdatesWithRelations>): UpdatesViewModel {
        val updatesRepo = completenessProxyRepo<UpdatesRepository> { method, _ ->
            when (method) {
                "subscribeAll", "subscribeWithRead" -> flowOf(updates)
                "awaitWithRead" -> updates
                else -> error("Unexpected UpdatesRepository.$method")
            }
        }
        val vm = UpdatesViewModel(
            sourceManager = sources,
            downloadManager = downloadManager,
            downloadCache = downloadCache,
            getUpdates = GetUpdates(updatesRepo),
            getManga = getManga,
            getChapter = getChapter,
            libraryPreferences = libraryPreferences,
            updatesPreferences = updatesPreferences,
        )
        viewModelScopes += vm.viewModelScope
        return vm
    }

    suspend fun close() {
        var failure: Throwable? = null
        suspend fun clean(block: suspend () -> Unit) {
            try {
                block()
            } catch (error: Throwable) {
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            }
        }
        for (vmScope in viewModelScopes.asReversed()) {
            clean { withTimeout(10_000) { requireNotNull(vmScope.coroutineContext[Job]).cancelAndJoin() } }
        }
        if (::translations.isInitialized) {
            clean {
                translationPreferences.translationMasterEnabled.set(false)
                translationPreferences.nightReadEnabled.set(false)
                translations.clearQueue()
            }
        }
        if (::downloadManager.isInitialized) {
            clean { downloadManager.clearQueue() }
        }
        clean {
            TranslationJob.stop(target)
            TranslationHeartbeatJob.stop(target)
            DownloadJob.stop(target)
            val workManager = WorkManager.getInstance(target)
            val trackedTags = listOf("Translator", "TranslatorHeartbeat", "Downloader")
            withTimeout(10_000) {
                while (trackedTags.any { tag ->
                        workManager.getWorkInfosByTag(tag).get().any { !it.state.isFinished }
                    }
                ) {
                    delay(20)
                }
            }
        }
        clean {
            val notifications = NotificationManagerCompat.from(target)
            listOf(
                Notifications.ID_TRANSLATION_PROGRESS,
                Notifications.ID_DOWNLOAD_CHAPTER_PROGRESS,
                Notifications.ID_DOWNLOAD_CHAPTER_ERROR,
                Notifications.ID_MODEL_DOWNLOAD,
            ).filter { it !in preExistingNotifications }.forEach(notifications::cancel)
        }
        for (owner in scopeOwners.asReversed()) {
            clean {
                val scope = completenessField(owner, "scope") as CoroutineScope
                withTimeout(10_000) { requireNotNull(scope.coroutineContext[Job]).cancelAndJoin() }
            }
        }
        if (::engine.isInitialized) {
            clean { engine.shutdown() }
        }
        if (::chapterCache.isInitialized) {
            clean { (completenessField(chapterCache, "diskCache") as Closeable).close() }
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
        leases += CompletenessLease(type, value)
    }
}

private inline fun <reified T> completenessProxyRepo(
    crossinline handler: suspend (String, Array<out Any?>?) -> Any?,
): T = Proxy.newProxyInstance(
    T::class.java.classLoader,
    arrayOf(T::class.java),
) { proxy, method, args ->
    when (method.name) {
        "equals" -> proxy === args?.firstOrNull()
        "hashCode" -> System.identityHashCode(proxy)
        "toString" -> "CompletenessProxy(${T::class.java.simpleName})"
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

private class CompletenessLease(private val type: Type, instance: Any) : Closeable {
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

private fun completenessField(owner: Any, name: String): Any =
    checkNotNull(completenessFieldOrNull(owner, name))

private fun completenessFieldOrNull(owner: Any, name: String): Any? =
    owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)
