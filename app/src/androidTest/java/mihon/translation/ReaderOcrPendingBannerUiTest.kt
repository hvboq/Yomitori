package mihon.translation

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import com.hippo.unifile.UniFile
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.data.translation.TranslationStatsStore
import eu.kanade.tachiyomi.data.translation.TranslationStore
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.loader.ArchivePageLoader
import eu.kanade.tachiyomi.ui.reader.loader.DirectoryPageLoader
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.ui.translation.translationFailureBadgeText
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.FailureKind
import li.joye.yakuyomi.engine.OcrLineProgress
import li.joye.yakuyomi.engine.PageAnalysis
import li.joye.yakuyomi.engine.PageProgress
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.PageStats
import li.joye.yakuyomi.engine.ProcessingFailure
import li.joye.yakuyomi.engine.ProcessingStage
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.RegionProgress
import li.joye.yakuyomi.engine.RegionState
import li.joye.yakuyomi.engine.TranslationEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.i18n.MR
import tachiyomi.source.local.LocalSource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * End-to-end ReaderActivity tests verifying page-scoped [TranslationFailureCode.OCR_PENDING]
 * banner suppression on confirmed completed pages and surfacing + retry on pending pages
 * across local directory and local CBZ chapters using scripted inference.
 */
@RunWith(AndroidJUnit4::class)
class ReaderOcrPendingBannerUiTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test(timeout = 120_000)
    fun localDirectoryOcrPendingBannerHiddenOnCompletedPageAndShownOnPendingPageWithRetry(): Unit = runBlocking {
        withOcrPendingBannerFixture(archive = false) { f ->
            val retrySucceeds = AtomicBoolean(false)
            val resumeCalls = AtomicInteger(0)
            val engine = scriptedPageEngine(
                onTranslatePage = { page ->
                    val pixel = page.getPixel(0, 0)
                    if (pixel == Color.RED) {
                        PageResult.Translated(
                            solidBitmap(Color.GREEN),
                            PageStats(1, 1, 0, 0, 0, 0, 0, 0),
                        )
                    } else {
                        partialOcrPendingResult(Color.CYAN)
                    }
                },
                onResumePage = {
                    check(retrySucceeds.get()) { "Unexpected resume before banner retry tap" }
                    resumeCalls.incrementAndGet()
                    completedOcrResult(Color.BLUE)
                },
            )

            f.installEngine(engine)
            f.manager.translate(f.manga, listOf(f.chapter), method = BANNER_METHOD)
            f.awaitChapterError(TranslationFailureCode.OCR_PENDING)
            f.joinDrain()

            assertTrue("PAGE_1_COMPLETED", f.translator.isPageTranslated(f.chapterUniFile, "001.png"))
            assertFalse("PAGE_2_PENDING", f.translator.isPageTranslated(f.chapterUniFile, "002.png"))

            val ocrPendingBadge = translationFailureBadgeText(TranslationFailureCode.OCR_PENDING, null)
            val retryLabel = context.stringResource(MR.strings.reader_retry_failed_action)

            ActivityScenario.launch<ReaderActivity>(f.readerIntent()).use { scenario ->
                val activity = f.awaitReaderReady(scenario, expectedPages = 2)
                val chapter = checkNotNull(activity.viewModel.state.value.viewerChapters).currChapter
                assertTrue("EXPECTED_DIRECTORY_LOADER", chapter.pageLoader is DirectoryPageLoader)
                val pages = checkNotNull(chapter.pages)

                waitForVisibleReaderPage(scenario, pages[0])
                awaitCondition("OCR_PENDING_HIDDEN_ON_COMPLETED_PAGE_1") {
                    activity.viewModel.state.value.failureBanner == null && !hasVisibleText(ocrPendingBadge)
                }
                assertNull(activity.viewModel.state.value.failureBanner)
                assertFalse("BANNER_ABSENT_ON_PAGE_1", hasVisibleText(ocrPendingBadge))

                // Navigate to pending page 2 -> banner must appear immediately.
                showReaderPage(scenario, pages[1])
                awaitCondition("OCR_PENDING_SHOWN_ON_PENDING_PAGE_2") {
                    activity.viewModel.state.value.failureBanner?.failureCode == TranslationFailureCode.OCR_PENDING &&
                        hasVisibleText(ocrPendingBadge)
                }

                // Navigate back to completed page 1 -> banner disappears again.
                showReaderPage(scenario, pages[0])
                awaitCondition("OCR_PENDING_HIDDEN_AGAIN_ON_PAGE_1") {
                    activity.viewModel.state.value.failureBanner == null && !hasVisibleText(ocrPendingBadge)
                }

                // Return to page 2, allow retry to succeed, and tap the real Retry button.
                showReaderPage(scenario, pages[1])
                awaitCondition("OCR_PENDING_RESURFACED_ON_PAGE_2") {
                    activity.viewModel.state.value.failureBanner?.failureCode == TranslationFailureCode.OCR_PENDING &&
                        hasVisibleText(ocrPendingBadge) &&
                        hasVisibleText(retryLabel)
                }

                val beforeReload = pages[1].reloadFlow.value
                f.installEngine(engine)
                retrySucceeds.set(true)
                clickVisibleText(retryLabel)

                awaitCondition("RETRY_COMPLETES_AND_REFRESHES_PAGE_2") {
                    activity.viewModel.state.value.failureBanner == null &&
                        !hasVisibleText(ocrPendingBadge) &&
                        f.manager.queueState.value.isEmpty() &&
                        f.translator.isPageTranslated(f.chapterUniFile, "002.png") &&
                        pages[1].reloadFlow.value > beforeReload
                }
                f.joinDrain()
                assertEquals("SCRIPTED_RESUME_CALLED_ONCE", 1, resumeCalls.get())

                val refreshedBytes = checkNotNull(pages[1].displayStream).invoke().use { it.readBytes() }
                val decoded = BitmapFactory.decodeByteArray(refreshedBytes, 0, refreshedBytes.size)
                assertNotNull("REFRESHED_PAGE_2_DECODED", decoded)
                try {
                    assertEquals("PAGE_2_PIXELS_UPDATED_TO_BLUE", Color.BLUE, checkNotNull(decoded).getPixel(0, 0))
                } finally {
                    decoded?.recycle()
                }
            }
        }
    }

    @Test(timeout = 120_000)
    fun localArchiveCbzOcrPendingBannerScopedPerPage(): Unit = runBlocking {
        withOcrPendingBannerFixture(archive = true) { f ->
            val resumeCalls = AtomicInteger(0)
            val engine = scriptedPageEngine(
                onTranslatePage = { page ->
                    if (page.getPixel(0, 0) == Color.RED) {
                        PageResult.Translated(
                            solidBitmap(Color.GREEN),
                            PageStats(1, 1, 0, 0, 0, 0, 0, 0),
                        )
                    } else {
                        partialOcrPendingResult(Color.CYAN)
                    }
                },
                onResumePage = {
                    resumeCalls.incrementAndGet()
                    completedOcrResult(Color.BLUE)
                },
            )

            f.installEngine(engine)
            f.manager.translate(f.manga, listOf(f.chapter), method = BANNER_METHOD)
            f.awaitChapterError(TranslationFailureCode.OCR_PENDING)
            f.joinDrain()

            val ocrPendingBadge = translationFailureBadgeText(TranslationFailureCode.OCR_PENDING, null)

            ActivityScenario.launch<ReaderActivity>(f.readerIntent()).use { scenario ->
                val activity = f.awaitReaderReady(scenario, expectedPages = 2)
                val chapter = checkNotNull(activity.viewModel.state.value.viewerChapters).currChapter
                assertTrue("EXPECTED_ARCHIVE_LOADER", chapter.pageLoader is ArchivePageLoader)
                val pages = checkNotNull(chapter.pages)

                waitForVisibleReaderPage(scenario, pages[0])
                awaitCondition("CBZ_OCR_PENDING_HIDDEN_ON_COMPLETED_PAGE_1") {
                    activity.viewModel.state.value.failureBanner == null && !hasVisibleText(ocrPendingBadge)
                }
                assertNull(activity.viewModel.state.value.failureBanner)
                assertFalse("CBZ_BANNER_ABSENT_ON_PAGE_1", hasVisibleText(ocrPendingBadge))

                showReaderPage(scenario, pages[1])
                awaitCondition("CBZ_OCR_PENDING_SHOWN_ON_PENDING_PAGE_2") {
                    activity.viewModel.state.value.failureBanner?.failureCode == TranslationFailureCode.OCR_PENDING &&
                        hasVisibleText(ocrPendingBadge)
                }

                showReaderPage(scenario, pages[0])
                awaitCondition("CBZ_OCR_PENDING_HIDDEN_AGAIN_ON_PAGE_1") {
                    activity.viewModel.state.value.failureBanner == null && !hasVisibleText(ocrPendingBadge)
                }

                showReaderPage(scenario, pages[1])
                val retry = context.stringResource(MR.strings.reader_retry_failed_action)
                awaitCondition("CBZ_RETRY_VISIBLE_ON_PENDING_PAGE") { hasVisibleText(retry) }
                assertEquals(0, resumeCalls.get())
                f.installEngine(engine)
                clickVisibleText(retry)
                awaitCondition("CBZ_RETRY_COMPLETES") {
                    f.manager.queueState.value.isEmpty() && f.translator.isArchiveTranslated(f.chapterUniFile) &&
                        !hasVisibleText(ocrPendingBadge)
                }
                f.joinDrain()
                assertEquals(1, resumeCalls.get())
                ZipFile(f.chapterFile).use { zip ->
                    HIDDEN_FILES.forEach { (name, bytes) ->
                        val entry = checkNotNull(zip.getEntry(name))
                        assertArrayEquals(name, bytes, zip.getInputStream(entry).use { it.readBytes() })
                    }
                }
            }
        }
    }

    @Test(timeout = 120_000)
    fun nonOcrPendingQueueErrorStillDisplaysOnCompletedPage(): Unit = runBlocking {
        withOcrPendingBannerFixture(archive = false) { f ->
            val engine = scriptedPageEngine(
                onTranslatePage = { page ->
                    if (page.getPixel(0, 0) == Color.RED) {
                        PageResult.Translated(
                            solidBitmap(Color.GREEN),
                            PageStats(1, 1, 0, 0, 0, 0, 0, 0),
                        )
                    } else {
                        PageResult.Failed(
                            "HTTP 401",
                            ProcessingFailure(ProcessingStage.TRANSLATE, FailureKind.AUTH),
                        )
                    }
                },
                onResumePage = { error("Resume should not run for SERVER_AUTH failure") },
            )

            f.installEngine(engine)
            f.manager.translate(f.manga, listOf(f.chapter), method = BANNER_METHOD)
            f.awaitChapterError(TranslationFailureCode.SERVER_AUTH)
            f.joinDrain()

            assertTrue("PAGE_1_COMPLETED_FOR_AUTH_CASE", f.translator.isPageTranslated(f.chapterUniFile, "001.png"))
            val authBadge = translationFailureBadgeText(TranslationFailureCode.SERVER_AUTH, 401)

            ActivityScenario.launch<ReaderActivity>(f.readerIntent()).use { scenario ->
                val activity = f.awaitReaderReady(scenario, expectedPages = 2)
                val pages = checkNotNull(checkNotNull(activity.viewModel.state.value.viewerChapters).currChapter.pages)
                waitForVisibleReaderPage(scenario, pages[0])

                awaitCondition("SERVER_AUTH_BANNER_STILL_VISIBLE_ON_COMPLETED_PAGE_1") {
                    activity.viewModel.state.value.failureBanner?.failureCode == TranslationFailureCode.SERVER_AUTH &&
                        hasVisibleText(authBadge)
                }
            }
        }
    }

    private suspend fun withOcrPendingBannerFixture(
        archive: Boolean,
        block: suspend (OcrPendingBannerFixture) -> Unit,
    ) {
        val manager = Injekt.get<TranslationManager>()
        val service = Injekt.get<TranslationEngineService>()
        val queueField = failureField(manager, "translationStore")
        val priorQueue = queueField.get(manager) as TranslationStore
        check(
            priorQueue.restore().isEmpty() &&
                priorQueue.restorePendingMarks(Long.MIN_VALUE) == TranslationStore.PendingMarks(),
        )
        withTimeout(10_000) { manager.ensureRestored() }
        val downloads = Injekt.get<DownloadManager>()
        assertTrue(
            "Requires idle queues before banner UI test",
            manager.queueState.value.isEmpty() && downloads.queueState.value.isEmpty(),
        )
        assertEquals(0, TranslationBusy.active.value)
        val sources = Injekt.get<SourceManager>()
        withTimeout(20_000) { sources.isInitialized.first { it } }
        assertTrue(sources.get(LocalSource.ID) is LocalSource)

        val work = WorkManager.getInstance(context)
        val beforeWork = FAILURE_TAGS.associateWith { tag ->
            work.getWorkInfosByTag(tag).get(5, TimeUnit.SECONDS).map { it.id }.toSet()
        }

        val root = Files.createTempDirectory(context.filesDir.canonicalFile.toPath(), "ocr-banner-ui-").toFile()
        val privateNames = mutableSetOf<String>()
        val privateContext = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val isolated = "${root.name}-$name"
                privateNames += isolated
                return context.getSharedPreferences(isolated, mode)
            }
        }
        val stats = TranslationStatsStore(privateContext)
        val queueStore = TranslationStore(privateContext)
        val persistLock = checkNotNull(failureField(manager, "persistLock").get(manager))
        val chapterTranslator = failureField(manager, "pageTranslator").get(manager) as PageTranslator
        val statsField = failureField(chapterTranslator, "statsStore")
        val priorStats = statsField.get(chapterTranslator)

        val title = "OCR banner fixture ${root.name}"
        val mangas = Injekt.get<MangaRepository>()
        val chapters = Injekt.get<ChapterRepository>()
        var mangaId: Long? = null
        var chapterId: Long? = null

        synchronized(persistLock) { queueField.set(manager, queueStore) }
        statsField.set(chapterTranslator, stats)
        try {
            OnlineReaderSettings(context).use { settings ->
                val basePrefs = Injekt.get<BasePreferences>()
                val prefs = Injekt.get<TranslationPreferences>()
                val readerPrefs = Injekt.get<ReaderPreferences>()
                val storagePrefs = Injekt.get<StoragePreferences>()
                val libraryPrefs = Injekt.get<LibraryPreferences>()

                val modelsDir = File(root, "models").apply { check(mkdirs()) }
                for (name in listOf("dbnet_detect.ncnn", "ocr_48px_ctc.ncnn", "aot")) {
                    File(modelsDir, "$name.param").writeBytes(byteArrayOf(0))
                    File(modelsDir, "$name.bin").writeBytes(byteArrayOf(0))
                }

                settings.set(basePrefs.shownOnboardingFlow, true)
                settings.set(libraryPrefs.autoClearChapterCache, false)
                settings.set(storagePrefs.baseStorageDirectory, Uri.fromFile(root).toString())
                settings.set(prefs.provider, "custom")
                settings.set(prefs.apiKeyFor("custom"), "")
                settings.set(prefs.apiBase, "https://ocr-banner-fixture.invalid/v1/")
                settings.set(prefs.model, "ocr-banner-fixture")
                settings.set(prefs.targetLangName, "Korean")
                settings.set(prefs.orientation, "horizontal")
                settings.set(prefs.translationMasterEnabled, true)
                settings.set(prefs.translationEnabled, false)
                settings.set(prefs.liveTranslate, false)
                settings.set(prefs.translationSourcesExclude, emptySet())
                settings.set(prefs.liveTranslateCategories, emptySet())
                settings.set(prefs.liveTranslateCategoriesExclude, emptySet())
                settings.set(prefs.liveInpaintMethod, BANNER_METHOD)
                settings.set(prefs.inpaintMethod, BANNER_METHOD)
                settings.set(prefs.keepMaterials, true)
                settings.set(prefs.quickstartShown, true)
                settings.set(prefs.privacyAcknowledged, true)
                settings.set(prefs.nightReadEnabled, false)
                settings.set(readerPrefs.landscapeZoom, false)
                settings.set(readerPrefs.dualPageSplitPaged, false)
                settings.set(readerPrefs.dualPageRotateToFit, false)
                settings.set(readerPrefs.showNavigationOverlayNewUser, false)
                settings.set(readerPrefs.showNavigationOverlayOnStart, false)

                val storage = Injekt.get<StorageManager>()
                val localDir = File(root, "local")
                val localUri = Uri.fromFile(localDir)
                awaitCondition("LOCAL_STORAGE_READY") { storage.getLocalSourceDirectory()?.uri == localUri }
                check(TranslationEngineConfig.modelsResolvable(context))

                val mangaDir = File(localDir, title).apply { check(mkdirs()) }
                val chapterName = if (archive) "Chapter.cbz" else "Chapter"
                val chapterFile = File(mangaDir, chapterName)
                val page1Bytes = encodeSolidPng(Color.RED)
                val page2Bytes = encodeSolidPng(Color.YELLOW)
                if (archive) {
                    ZipOutputStream(chapterFile.outputStream()).use { zip ->
                        zip.putNextEntry(ZipEntry("001.png"))
                        zip.write(page1Bytes)
                        zip.closeEntry()
                        zip.putNextEntry(ZipEntry("002.png"))
                        zip.write(page2Bytes)
                        zip.closeEntry()
                        HIDDEN_FILES.forEach { (name, bytes) ->
                            zip.putNextEntry(ZipEntry(name))
                            zip.write(bytes)
                            zip.closeEntry()
                        }
                    }
                } else {
                    check(chapterFile.mkdir())
                    File(chapterFile, "001.png").writeBytes(page1Bytes)
                    File(chapterFile, "002.png").writeBytes(page2Bytes)
                }

                val manga = mangas.insertNetworkManga(
                    listOf(
                        Manga.create().copy(
                            source = LocalSource.ID,
                            url = title,
                            title = title,
                            initialized = true,
                        ),
                    ),
                ).single().also { mangaId = it.id }
                mangas.update(MangaUpdate(manga.id, viewerFlags = ReadingMode.LEFT_TO_RIGHT.flagValue.toLong()))
                val chapter = chapters.addAll(
                    listOf(
                        Chapter.create().copy(
                            mangaId = manga.id,
                            url = "$title/$chapterName",
                            name = chapterName,
                        ),
                    ),
                ).single().also { chapterId = it.id }

                val fixture = OcrPendingBannerFixture(
                    context = context,
                    manager = manager,
                    service = service,
                    preferences = prefs,
                    manga = manga,
                    chapter = chapter,
                    chapterFile = chapterFile,
                )
                try {
                    block(fixture)
                } finally {
                    withContext(NonCancellable) {
                        manager.cancelPendingTranslation(chapter.id)
                        awaitCondition("QUEUE_DRAINED_ON_CLOSE") {
                            TranslationBusy.active.value == 0 && manager.queueState.value.isEmpty()
                        }
                        fixture.joinDrain()
                        service.shutdown()
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                for (tag in FAILURE_TAGS) {
                    work.getWorkInfosByTag(tag).get(5, TimeUnit.SECONDS)
                        .filter { it.id !in beforeWork.getValue(tag) && !it.state.isFinished }
                        .forEach { work.cancelWorkById(it.id).result.get(5, TimeUnit.SECONDS) }
                }
                val drain = failureField(manager, "drainMutex").get(manager) as Mutex
                withTimeout(30_000) {
                    drain.withLock {
                        statsField.set(chapterTranslator, priorStats)
                        synchronized(persistLock) {
                            queueField.set(manager, priorQueue)
                        }
                    }
                }
                service.shutdown()
                for (name in privateNames) {
                    context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
                    context.deleteSharedPreferences(name)
                }
                removeLocalReaderFixtureRows(title, mangaId, chapterId)
                check(root.canonicalFile.parentFile == context.filesDir.canonicalFile && root.deleteRecursively())
            }
        }
    }

    private class OcrPendingBannerFixture(
        val context: Context,
        val manager: TranslationManager,
        val service: TranslationEngineService,
        val preferences: TranslationPreferences,
        val manga: Manga,
        val chapter: Chapter,
        val chapterFile: File,
    ) {
        val translator = PageTranslator(context)
        val chapterUniFile: UniFile = requireNotNull(UniFile.fromFile(chapterFile))

        fun readerIntent() = ReaderActivity.newIntent(context, manga.id, chapter.id)

        suspend fun installEngine(engine: TranslationEngine) {
            service.shutdown()
            val mutex = failureField(manager, "drainMutex").get(manager) as Mutex
            withTimeout(15_000) {
                mutex.withLock {
                    val signature = service.javaClass.getDeclaredMethod(
                        "configSignature",
                        String::class.java,
                        TranslationPreferences::class.java,
                    ).apply { isAccessible = true }.invoke(service, BANNER_METHOD, preferences.snapshot())
                    failureField(service, "engine").set(service, engine)
                    failureField(service, "builtSignature").set(service, signature)
                    failureField(service, "builtSafTree").set(service, null)
                    failureField(service, "engineInvalidated").setBoolean(service, false)
                    failureField(service, "warmedUp").setBoolean(service, true)
                    @Suppress("UNCHECKED_CAST")
                    (failureField(service, "_warm").get(service) as MutableStateFlow<Boolean>).value = true
                }
            }
        }

        suspend fun awaitChapterError(code: TranslationFailureCode) {
            withTimeout(20_000) {
                while (true) {
                    val item = manager.queueState.value.firstOrNull { it.chapter.id == chapter.id }
                    if (item?.status == TranslationItem.Status.ERROR) {
                        assertEquals(code, item.failureCode)
                        break
                    }
                    delay(20)
                }
            }
        }

        suspend fun joinDrain() {
            withTimeout(15_000) {
                (failureField(manager, "drainMutex").get(manager) as Mutex).withLock { Unit }
            }
        }

        fun awaitReaderReady(scenario: ActivityScenario<ReaderActivity>, expectedPages: Int): ReaderActivity {
            lateinit var activity: ReaderActivity
            scenario.onActivity { activity = it }
            val deadline = SystemClock.elapsedRealtime() + 15_000
            while (SystemClock.elapsedRealtime() < deadline) {
                if (activity.viewModel.state.value.viewerChapters?.currChapter?.pages?.size == expectedPages) {
                    return activity
                }
                SystemClock.sleep(50)
            }
            error("ReaderActivity did not load $expectedPages pages in time")
        }
    }

    private fun scriptedPageEngine(
        onTranslatePage: suspend (Bitmap) -> PageResult,
        onResumePage: suspend () -> PageResult,
    ): TranslationEngine = object : TranslationEngine {
        override val translationContext = failureContext
        override suspend fun translatePage(page: Bitmap): PageResult = onTranslatePage(page)
        override suspend fun resumePage(original: Bitmap, analysis: PageAnalysis): PageResult = onResumePage()
        override fun warmUp() = error("Native warmup is forbidden in scripted banner tests")
        override fun close() = Unit
    }

    private fun partialOcrPendingResult(color: Int): PageResult.Partial {
        val progress = PageProgress(
            32,
            32,
            listOf(
                RegionProgress(
                    0,
                    RegionState.TRANSLATED,
                    listOf(
                        OcrLineProgress(
                            listOf(Pt(0f, 0f), Pt(16f, 0f), Pt(16f, 16f), Pt(0f, 16f)),
                            1f,
                            "h",
                            "合成テキスト",
                        ),
                    ),
                    "h",
                    translatedText = "합성 번역",
                ),
                RegionProgress(
                    1,
                    RegionState.OCR_PENDING,
                    listOf(
                        OcrLineProgress(
                            listOf(Pt(16f, 0f), Pt(32f, 0f), Pt(32f, 16f), Pt(16f, 16f)),
                            1f,
                            "h",
                            "",
                        ),
                    ),
                    "h",
                    translatedText = "",
                ),
            ),
        )
        val mask = solidBitmap(Color.WHITE)
        val output = solidBitmap(color)
        return PageResult.Partial(
            output,
            PageStats(2, 2, 1, 0, 0, 0, 0, 0),
            PageAnalysis(mask, progress.toTextRegions(), progress),
        )
    }

    private fun completedOcrResult(color: Int): PageResult.Translated {
        val progress = PageProgress(
            32,
            32,
            listOf(
                RegionProgress(
                    0,
                    RegionState.TRANSLATED,
                    listOf(
                        OcrLineProgress(
                            listOf(Pt(0f, 0f), Pt(16f, 0f), Pt(16f, 16f), Pt(0f, 16f)),
                            1f,
                            "h",
                            "合成テキスト",
                        ),
                    ),
                    "h",
                    translatedText = "합성 번역",
                ),
                RegionProgress(
                    1,
                    RegionState.TRANSLATED,
                    listOf(
                        OcrLineProgress(
                            listOf(Pt(16f, 0f), Pt(32f, 0f), Pt(32f, 16f), Pt(16f, 16f)),
                            1f,
                            "h",
                            "追加テキスト",
                        ),
                    ),
                    "h",
                    translatedText = "추가 번역",
                ),
            ),
        )
        val mask = solidBitmap(Color.WHITE)
        val output = solidBitmap(color)
        return PageResult.Translated(
            output,
            PageStats(2, 2, 2, 0, 0, 0, 0, 0),
            PageAnalysis(mask, progress.toTextRegions(), progress),
        )
    }

    private fun solidBitmap(color: Int): Bitmap =
        Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun encodeSolidPng(color: Int): ByteArray {
        val bmp = solidBitmap(color)
        return try {
            ByteArrayOutputStream().use { out ->
                check(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally {
            bmp.recycle()
        }
    }

    private fun awaitCondition(description: String, timeoutMs: Long = 15_000, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (predicate()) return
            SystemClock.sleep(50)
        }
        error("Timed out waiting for: $description")
    }

    private fun hasVisibleText(text: String): Boolean {
        val targetPackage = context.packageName
        for (root in targetRoots(targetPackage)) {
            try {
                val found = findVisibleNode(root) {
                    it.text?.toString() == text || it.contentDescription?.toString() == text
                }
                if (found != null) {
                    found.recycle()
                    return true
                }
            } finally {
                root.recycle()
            }
        }
        return false
    }

    private fun clickVisibleText(text: String) {
        val targetPackage = context.packageName
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < deadline) {
            for (root in targetRoots(targetPackage)) {
                try {
                    val found = findVisibleNode(root) {
                        it.text?.toString() == text || it.contentDescription?.toString() == text
                    }
                    if (found != null) {
                        try {
                            @Suppress("DEPRECATION")
                            var current: AccessibilityNodeInfo? = AccessibilityNodeInfo.obtain(found)
                            while (current != null) {
                                val node = current
                                if (node.isVisibleToUser && node.isEnabled && node.isClickable) {
                                    val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                    node.recycle()
                                    assertTrue("Banner action rejected ACTION_CLICK: $text", clicked)
                                    return
                                }
                                current = node.parent
                                node.recycle()
                            }
                        } finally {
                            found.recycle()
                        }
                    }
                } finally {
                    root.recycle()
                }
            }
            SystemClock.sleep(50)
        }
        error("Visible banner action was not exposed: $text")
    }

    private fun targetRoots(targetPackage: String): List<AccessibilityNodeInfo> {
        val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            uiAutomation.clearCache()
        }
        val roots = mutableListOf<AccessibilityNodeInfo>()
        for (window in uiAutomation.windows) {
            val root = window.root ?: continue
            if (root.packageName?.toString() == targetPackage) {
                roots += root
            } else {
                root.recycle()
            }
        }
        if (roots.isEmpty()) {
            uiAutomation.rootInActiveWindow?.let { root ->
                if (root.packageName?.toString() == targetPackage) {
                    roots += root
                } else {
                    root.recycle()
                }
            }
        }
        return roots
    }

    companion object {
        private const val BANNER_METHOD = "boxfill"
        private val HIDDEN_FILES = mapOf("._001.png" to byteArrayOf(1, 2), "._001.jpg" to byteArrayOf(3, 4))
    }
}
