package mihon.translation

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.coil.TachiyomiImageDecoder
import eu.kanade.tachiyomi.data.translation.PageProcessingReason
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import eu.kanade.tachiyomi.data.translation.toGlossaryKey
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.OnlineSelectedPageFixture
import eu.kanade.tachiyomi.ui.reader.loader.OnlineTranslatedPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.SelectedPageTranslationController
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerPageHolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.FailureKind
import li.joye.yakuyomi.engine.ModelFileAccess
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
import li.joye.yakuyomi.engine.TranslationContext
import li.joye.yakuyomi.engine.TranslationEngine
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.roundToInt

/**
 * Real ReaderActivity + real localhost source/cache/storage, scripted inference only.
 * Opt in with onlineSelectedPageReader=true in the isolated audit app. No native OCR, remote LLM,
 * Hitomi, or whole-chapter download is performed here. Existing OnlineReaderFlowTest retains the
 * explicit whole-download/real-server contract; LocalReaderTranslationTest covers local/archive.
 */
@RunWith(AndroidJUnit4::class)
class OnlineSelectedPageReaderTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val renderChecks = JSONArray()
    private val resultNoticeChecks = JSONArray()
    private var lastResultRetryVersion = 0L

    private enum class SourceFailure { HTTP, INVALID_BODY, SELECT_DURING_DECODE }

    @Test(timeout = 300_000)
    fun currentPageMenusTranslateStopAndRefreshWithoutDownloadingTheChapter() =
        verifyOnlineReader()

    @Test(timeout = 120_000)
    fun retryBannerReloadsFailedSourceImageAndTranslatesTheSamePage() = verifyOnlineReader(SourceFailure.HTTP)

    @Test(timeout = 120_000)
    fun retryBannerReplacesInvalidOriginalBytesAndTranslatesTheSamePage() = verifyOnlineReader(
        SourceFailure.INVALID_BODY,
    )

    @Test(timeout = 120_000)
    fun pageSelectedDuringDecodeShowsImageRetryAndRecovers() = verifyOnlineReader(SourceFailure.SELECT_DURING_DECODE)

    private fun verifyOnlineReader(failure: SourceFailure? = null) = runBlocking<Unit> {
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(InstrumentationRegistry.getArguments().getString("onlineSelectedPageReader") == "true") {
            "ONLINE_SELECTED_PAGE_EXPLICIT_OPT_IN_REQUIRED"
        }
        val scope = OnlineReaderFlowScope(context)
        val fake = SelectedPageEngine()
        val cacheGuard = CacheGuard(File(context.cacheDir.canonicalFile, "online-reader-pages-v1"))
        val pageCount = when (failure) {
            null -> PAGE_COUNT
            SourceFailure.SELECT_DURING_DECODE -> 2
            else -> 1
        }
        val report = JSONObject().put("success", false).put("pageCount", pageCount)
            .put("source", "neutral localhost HTTP fixture")
            .put("inference", "scripted engine; no native OCR or remote translation server")
            .put("navigation", "real reader controller; long-press and action clicks use actual UI")
            .put("renderChecks", renderChecks)
            .put("manualResultNotices", resultNoticeChecks)
        var primaryFailure: Throwable? = null
        var prepared = false
        val unrelatedPendingId = Long.MIN_VALUE + 1964
        try {
            scope.prepare()
            prepared = true
            configure(scope)
            // Both persisted methods use the same backend, so the scripted engine can remain
            // installed while the real reader chooses and saves two distinguishable values.
            val manualMethod = "auto_whole"
            val liveMethod = "auto_tile"
            scope.set(scope.preferences.inpaintMethod, manualMethod)
            scope.set(scope.preferences.liveInpaintMethod, liveMethod)
            installFake(scope.engine, scope.preferences, fake, manualMethod)
            val samples = List(5, ::sample)
            val patterns = (0..4).flatMap { index -> listOf(markerPattern(index, false), markerPattern(index, true)) }
            assertEquals("Every source and translated fixture has a distinct marker pattern", 10, patterns.toSet().size)
            assertTrue("Every pattern contains both black and white", patterns.all { it in 1..14 })
            report.put(
                "fixtureSamples",
                JSONArray(
                    samples.mapIndexed { index, bytes ->
                        JSONObject().put("index", index).put("sourceSha256", sha(bytes)).put("sourceBytes", bytes.size)
                            .put("sourceArgb", originalColor(index)).put("translatedArgb", translatedColor(index))
                            .put("sourceMarkerPattern", markerPattern(index, false))
                            .put("translatedMarkerPattern", markerPattern(index, true))
                    },
                ),
            )
            val originals = List(pageCount) { samples[it.coerceAtMost(4)] }
            val server = scope.openServer(originals)
            when (failure) {
                SourceFailure.HTTP -> server.unavailablePaths += "/image/1.png"
                SourceFailure.INVALID_BODY -> server.imageBodyOverrides[0] =
                    "<html>Image unavailable</html>".toByteArray()
                SourceFailure.SELECT_DURING_DECODE -> {
                    server.holdImages = true
                    server.imageBodyOverrides[1] = "Image temporarily unavailable".toByteArray()
                }
                null -> Unit
            }
            val mangaRepository = Injekt.get<MangaRepository>()
            val manga = mangaRepository.insertNetworkManga(
                listOf(
                    Manga.create().copy(
                        source = server.source.id,
                        url = "/fixture/${scope.uuid}",
                        title = "Online reader synthetic ${scope.uuid}",
                        initialized = true,
                    ),
                ),
            ).single()
            scope.recordManga(manga)
            val chapter = Injekt.get<ChapterRepository>().addAll(
                listOf(
                    Chapter.create().copy(
                        mangaId = manga.id,
                        url = "/chapter",
                        name = "Fixture",
                        chapterNumber = 1.0,
                    ),
                ),
            ).single()
            scope.recordOwned(manga, chapter)
            mangaRepository.update(
                MangaUpdate(
                    manga.id,
                    viewerFlags = (
                        ReadingMode.LEFT_TO_RIGHT.flagValue or
                            ReaderOrientation.LOCKED_PORTRAIT.flagValue
                        ).toLong(),
                ),
            )
            val translator = PageTranslator(context)
            scope.translations.markForTranslate(unrelatedPendingId)
            fun assertNoWholeChapterWork(activity: ReaderActivity) {
                fake.failure.get()?.let { throw AssertionError("SCRIPTED_INFERENCE_FAILED", it) }
                server.failure?.let { throw AssertionError("FIXTURE_HTTP_FAILED", it) }
                assertTrue(scope.downloads.queueState.value.isEmpty())
                assertFalse(scope.downloads.isRunning)
                assertTrue(scope.translations.queueState.value.isEmpty())
                assertFalse(scope.translations.isPendingTranslate(chapter.id))
                assertTrue(
                    "Current-page Stop must preserve unrelated work",
                    scope.translations.isPendingTranslate(
                        unrelatedPendingId,
                    ),
                )
                assertFalse(activity.viewModel.state.value.translationDownloadPending)
                assertEquals(null, activity.viewModel.state.value.liveTranslateProgress)
                assertEquals(
                    null,
                    scope.provider.findChapterDir(
                        chapter.name,
                        chapter.scanlator,
                        chapter.url,
                        manga.title,
                        server.source,
                    ),
                )
                assertEquals(0, scope.cache.getTranslatedCount(manga))
            }

            scope.launchReader(ReaderActivity.newIntent(context, manga.id, chapter.id)).use { scenario ->
                lateinit var activity: ReaderActivity
                scenario.onActivity { activity = it }
                waitFor("complete remote page list") {
                    activity.viewModel.state.value.viewerChapters?.currChapter?.let {
                        it.pageLoader is OnlineTranslatedPageLoader && it.pages?.size == pageCount &&
                            it.pages!!.first().status.let { status ->
                                when (failure) {
                                    SourceFailure.SELECT_DURING_DECODE -> true
                                    SourceFailure.HTTP -> status is Page.State.Error
                                    else -> status == Page.State.Ready
                                }
                            }
                    } == true
                }
                val readerChapter = activity.viewModel.state.value.viewerChapters!!.currChapter
                val pages = readerChapter.pages!!
                val loader = readerChapter.pageLoader as OnlineTranslatedPageLoader
                cacheGuard.own(manga, chapter, pages)
                if (failure == SourceFailure.SELECT_DURING_DECODE) {
                    verifySelectedDecodeFailure(scenario, activity, pages, server, originals[1], fake, report)
                    assertNoWholeChapterWork(activity)
                    return@use
                }
                if (failure != null) {
                    scope.set(scope.preferences.liveTranslate, true)
                    verifyFailedSourceRetry(
                        scenario,
                        activity,
                        loader,
                        pages.single(),
                        server,
                        originals.single(),
                        fake,
                        report,
                    )
                    assertNoWholeChapterWork(activity)
                    return@use
                }
                awaitStored(loader, pages[0])
                assertEquals("Live translation is off", 0, fake.calls.get())
                assertArrayEquals(originals[0], stream(pages[0]))
                assertNoWholeChapterWork(activity)

                // The full-chapter action stays explicit and accurately names its download cost.
                openActions(scenario, pages[0])
                checkAction(
                    MR.strings.reader_download_translate_chapter,
                    MR.strings.reader_stop_chapter_translate,
                    false,
                )
                dismissDialog(activity)

                val firstReload = pages[0].reloadFlow.value
                // Consume this earlier manual result before later actions can observe its queued toast.
                expectResultToast(MR.strings.reader_translate_page_done, fake, pages[0]) {
                    pageAction(
                        scenario,
                        pages[0],
                        MR.strings.reader_translate_this_page,
                        MR.strings.reader_stop_page_translate,
                    )
                }
                awaitTranslated(loader, pages[0], translator, firstReload)
                awaitRendered(scenario, pages[0], translated = true)
                assertEquals(listOf(0), fake.inputPages.toList())
                assertNoWholeChapterWork(activity)
                val firstStored = checkNotNull(loader.resolvePage(pages[0]))
                assertEquals(
                    "Manual online translation must use the manual text-removal method",
                    manualMethod,
                    translator.storedInpaintMethod(firstStored.chapterDir),
                )
                val translatedBytes = firstStored.pageFile.openInputStream().use { it.readBytes() }
                assertFalse(originals[0].contentEquals(translatedBytes))
                assertArrayEquals(translatedBytes, stream(pages[0]))
                pageAction(scenario, pages[0], MR.strings.reader_show_original, MR.strings.reader_show_translation)
                waitFor("original comparison") { pages[0].isOriginalPreview }
                assertArrayEquals(originals[0], stream(pages[0]))
                awaitRendered(scenario, pages[0], translated = false)
                pageAction(scenario, pages[0], MR.strings.reader_show_translation, MR.strings.reader_show_original)
                waitFor("translated comparison") { !pages[0].isOriginalPreview }
                assertArrayEquals(translatedBytes, stream(pages[0]))
                awaitRendered(scenario, pages[0], translated = true)
                pageAction(
                    scenario,
                    pages[0],
                    MR.strings.reader_processing_record,
                    MR.strings.reader_stop_page_translate,
                )
                waitFor("exact private page processing record") {
                    (activity.viewModel.state.value.dialog as? ReaderViewModel.Dialog.ProcessingSummary)
                        ?.let { !it.isLoading && it.details != null } == true
                }
                val summary = activity.viewModel.state.value.dialog as ReaderViewModel.Dialog.ProcessingSummary
                val details = checkNotNull(summary.details)
                assertEquals(PageProcessingReason.TRANSLATED, details.outcome.reason)
                assertEquals(1, details.outcome.counts!!.translatedRegions)
                dismissProcessingRecordDialog(activity)

                scope.set(scope.preferences.translationMasterEnabled, false)
                waitFor("master off clears completed-page progress") { loader.progress.value == null }
                scope.set(scope.preferences.liveTranslate, true)
                assertEquals(null, loader.resolvePage(pages[1]))
                // Model publication can hold this lock. The reader must still capture a newly
                // selected page while the master is off and the saved live preference is on.
                ModelFileAccess.withStableNames {
                    activity.runOnUiThread { activity.viewModel.state.value.viewer!!.moveToPage(pages[1]) }
                    waitFor("passive page capture while model files are busy") {
                        loader.resolvePage(pages[1]) != null
                    }
                }
                awaitRendered(scenario, pages[1], translated = false)
                assertEquals(listOf(0), fake.inputPages.toList())
                select(scenario, pages[0])
                scope.set(scope.preferences.translationMasterEnabled, true)
                awaitPageTerminal(loader, pages[0], PageTranslator.SinglePageResult.TRANSLATED)
                awaitRendered(scenario, pages[0], translated = true)
                assertArrayEquals(translatedBytes, stream(pages[0]))
                assertEquals(listOf(0), fake.inputPages.toList())

                // With both switches on, only the newly selected page starts inference.
                select(scenario, pages[1])
                waitFor("selected page automatic inference") { fake.entered[1].count == 0L }
                val stoppedStored = awaitStored(loader, pages[1])
                assertEquals(1, activity.viewModel.state.value.onlinePageIndex)
                assertEquals(1, activity.viewModel.state.value.onlinePageProgress!!.total)
                assertEquals(listOf(0, 1), fake.inputPages.toList())
                assertNoWholeChapterWork(activity)
                pageAction(
                    scenario,
                    pages[1],
                    MR.strings.reader_stop_page_translate,
                    MR.strings.reader_translate_this_page,
                )
                waitFor("current-page Stop registered before native return") {
                    loader.javaClass.getDeclaredField("requested").apply { isAccessible = true }.get(loader) == null
                }
                fake.release[1].countDown()
                waitFor("stopped inference drains") {
                    fake.active.get() == 0 && TranslationBusy.active.value == 0 &&
                        activity.viewModel.state.value.onlinePageProgress == null
                }
                assertEquals(2, fake.calls.get())
                assertFalse(translator.isPageTranslated(stoppedStored.chapterDir, stoppedStored.pageFile.name!!))
                assertArrayEquals(originals[1], stoppedStored.pageFile.openInputStream().use { it.readBytes() })
                assertArrayEquals(originals[1], stream(pages[1]))
                awaitRendered(scenario, pages[1], translated = false)
                assertNoWholeChapterWork(activity)

                // A user retry overrides Stop, still using the same reader, page and loader.
                val secondReload = pages[1].reloadFlow.value
                // Consume this earlier manual result before later actions can observe its queued toast.
                expectResultToast(MR.strings.reader_translate_page_done, fake, pages[1]) {
                    pageAction(
                        scenario,
                        pages[1],
                        MR.strings.reader_translate_this_page,
                        MR.strings.reader_stop_page_translate,
                    )
                }
                awaitTranslated(loader, pages[1], translator, secondReload)
                awaitRendered(scenario, pages[1], translated = true)
                assertEquals(
                    "Manual online translation after Stop must use the manual text-removal method",
                    manualMethod,
                    translator.storedInpaintMethod(stoppedStored.chapterDir),
                )
                assertEquals(listOf(0, 1, 1), fake.inputPages.toList())

                // Non-cooperative native-like work from the old selection must finish before the
                // next selected page enters the service. Its late result must not replace either.
                select(scenario, pages[2])
                waitFor("old selection enters inference") { fake.entered[3].count == 0L }
                val cancelledStored = awaitStored(loader, pages[2])
                waitFor("old selection has active reader progress") {
                    activity.viewModel.state.value.onlinePageIndex == 2 &&
                        activity.viewModel.state.value.onlinePageProgress != null
                }
                val activeProgress = checkNotNull(activity.viewModel.state.value.onlinePageProgress)
                // This is a model callback positive control, not an additional physical gesture:
                // a repeated callback for the same page must not erase its active indicator.
                scenario.onActivity {
                    it.viewModel.onPageSelected(pages[2])
                    assertEquals(activeProgress, it.viewModel.state.value.onlinePageProgress)
                    assertEquals(2, it.viewModel.state.value.onlinePageIndex)
                }
                select(scenario, pages[3])
                // Observe ownership invalidation before releasing the non-cooperative old call.
                // currentPage changes before the asynchronous selection flow necessarily drains.
                waitFor("new selection invalidates old inference") {
                    loader.javaClass.getDeclaredField("selectedPage")
                        .apply { isAccessible = true }.get(loader) === pages[3]
                }
                assertEquals(4, fake.calls.get())
                assertEquals(1, fake.active.get())
                // The new selected page has no processing yet: the old native-like call is
                // still held. Its previously accepted progress must already be cleared.
                assertEquals(null, activity.viewModel.state.value.onlinePageProgress)
                assertEquals(null, activity.viewModel.state.value.onlinePageIndex)
                fake.release[3].countDown()
                awaitTranslated(loader, pages[3], translator, 0)
                awaitRendered(scenario, pages[3], translated = true)
                assertEquals(
                    "Automatic online translation must use the live text-removal method",
                    liveMethod,
                    translator.storedInpaintMethod(awaitStored(loader, pages[3]).chapterDir),
                )
                assertEquals(listOf(0, 1, 1, 2, 3), fake.inputPages.toList())
                assertEquals("Inference must drain before the next selected page", 1, fake.peak.get())
                assertFalse(translator.isPageTranslated(cancelledStored.chapterDir, cancelledStored.pageFile.name!!))
                assertArrayEquals(originals[2], cancelledStored.pageFile.openInputStream().use { it.readBytes() })

                scope.set(scope.preferences.liveTranslate, false)
                select(scenario, pages.last())
                awaitStored(loader, pages.last())
                awaitRendered(scenario, pages.last(), translated = false)
                assertEquals(PAGE_COUNT, activity.viewModel.state.value.currentPage)
                assertEquals(PAGE_COUNT, readerChapter.pages!!.size)
                assertEquals(5, fake.calls.get())
                scenario.onActivity { assertSame("Reader Activity must remain alive", activity, it) }
                assertSame(loader, readerChapter.pageLoader)
                assertNoWholeChapterWork(activity)

                // A genuine engine Skipped result is a normal manual outcome, even though this
                // fresh forced attempt deliberately creates no translated-completion manifest.
                select(scenario, pages[4])
                awaitStored(loader, pages[4])
                expectResultToast(MR.strings.reader_processing_record_no_text, fake, pages[4]) {
                    pageAction(
                        scenario,
                        pages[4],
                        MR.strings.reader_translate_this_page,
                        MR.strings.reader_stop_page_translate,
                    )
                }
                awaitPageTerminal(loader, pages[4], PageTranslator.SinglePageResult.SKIPPED)
                assertEquals(PageProcessingReason.NO_TEXT, loader.progress.value?.skipReason)
                assertNull(loader.progress.value?.failureCode)
                assertUnchangedPage(loader, pages[4], translator, originals[4])
                awaitRendered(scenario, pages[4], translated = false)
                assertProcessingReason(scenario, pages[4], PageProcessingReason.NO_TEXT)
                assertEquals(6, fake.calls.get())

                // Real reader selections with live mode enabled must reuse the terminal skipped
                // attempt. A normal no-text outcome must not become an automatic retry loop.
                scope.set(scope.preferences.liveTranslate, true)
                select(scenario, pages[3])
                awaitPageTerminal(loader, pages[3], PageTranslator.SinglePageResult.TRANSLATED)
                awaitRendered(scenario, pages[3], translated = true)
                select(scenario, pages[4])
                awaitPageTerminal(loader, pages[4], PageTranslator.SinglePageResult.SKIPPED)
                OnlineSelectedPageFixture.settled(loader)
                assertEquals("Automatic revisit must not repeat a finished skipped attempt", 6, fake.calls.get())
                assertEquals(PageProcessingReason.NO_TEXT, loader.progress.value?.skipReason)

                // Explicit retry remains available and a policy-kept result is also neutral.
                expectResultToast(MR.strings.reader_processing_record_ocr_kept, fake, pages[4]) {
                    pageAction(
                        scenario,
                        pages[4],
                        MR.strings.reader_translate_this_page,
                        MR.strings.reader_stop_page_translate,
                    )
                }
                awaitPageTerminal(loader, pages[4], PageTranslator.SinglePageResult.SKIPPED)
                assertEquals(PageProcessingReason.OCR_POLICY_KEPT, loader.progress.value?.skipReason)
                assertNull(loader.progress.value?.failureCode)
                assertUnchangedPage(loader, pages[4], translator, originals[4])
                assertProcessingReason(scenario, pages[4], PageProcessingReason.OCR_POLICY_KEPT)

                // A later real failure on that same source must not borrow the saved kept summary
                // or its earlier neutral toast. The first result notice must be the failure notice.
                scope.set(scope.preferences.liveTranslate, false)
                expectResultToast(MR.strings.reader_translate_page_failed, fake, pages[4]) {
                    pageAction(
                        scenario,
                        pages[4],
                        MR.strings.reader_translate_this_page,
                        MR.strings.reader_stop_page_translate,
                    )
                }
                awaitPageTerminal(loader, pages[4], PageTranslator.SinglePageResult.NOT_TRANSLATED)
                assertEquals(TranslationFailureCode.UNKNOWN, loader.progress.value?.failureCode)
                assertUnchangedPage(loader, pages[4], translator, originals[4])
                awaitRendered(scenario, pages[4], translated = false)
                OnlineSelectedPageFixture.settled(loader)
                assertEquals(listOf(0, 1, 1, 2, 3, 4, 4, 4), fake.inputPages.toList())

                scope.set(scope.preferences.translationMasterEnabled, false)
                waitFor("master off clears the failed selected-page request") { loader.progress.value == null }
                scope.set(scope.preferences.translationMasterEnabled, true)
                openActions(scenario, pages[4])
                checkAction(MR.strings.reader_translate_this_page, MR.strings.reader_stop_page_translate, false)
                dismissDialog(activity)
                OnlineSelectedPageFixture.settled(loader)
                assertEquals("Master on must wait for the next manual request", 8, fake.calls.get())

                // A typed request-boundary timeout keeps the same failure/storage semantics,
                // but the actual public action must announce the predefined specific reason.
                expectResultToast(MR.strings.translation_failure_server_timeout, fake, pages[4]) {
                    pageAction(
                        scenario,
                        pages[4],
                        MR.strings.reader_translate_this_page,
                        MR.strings.reader_stop_page_translate,
                    )
                }
                awaitPageTerminal(loader, pages[4], PageTranslator.SinglePageResult.NOT_TRANSLATED)
                assertEquals(TranslationFailureCode.SERVER_TIMEOUT, loader.progress.value?.failureCode)
                assertUnchangedPage(loader, pages[4], translator, originals[4])
                awaitRendered(scenario, pages[4], translated = false)
                OnlineSelectedPageFixture.settled(loader)
                assertEquals(listOf(0, 1, 1, 2, 3, 4, 4, 4, 4), fake.inputPages.toList())
                val failedPage = awaitStored(loader, pages[4])
                select(scenario, pages[3])
                scope.set(scope.preferences.liveTranslate, true)
                awaitPageTerminal(loader, pages[3], PageTranslator.SinglePageResult.TRANSLATED)
                val saved = translator.translateSinglePageDetailed(
                    failedPage.chapterDir,
                    manga.toGlossaryKey(),
                    checkNotNull(failedPage.pageFile.name),
                    manualMethod,
                )
                assertEquals(PageTranslator.SinglePageResult.TRANSLATED, saved.result)
                assertTrue(translator.isPageTranslated(failedPage.chapterDir, failedPage.pageFile.name!!))
                val callsAfterSave = fake.calls.get()
                select(scenario, pages[4])
                waitFor("revisited page reports its terminal result") {
                    loader.progress.value?.let {
                        it.page === pages[4] && it.stage == OnlineTranslatedPageLoader.Stage.FINISHED
                    } == true
                }
                val revisited = checkNotNull(loader.progress.value)
                report.put("externalSaveResult", saved.result.name)
                    .put("revisitedResult", revisited.result?.name)
                    .put("revisitedFailure", revisited.failureCode?.name ?: JSONObject.NULL)
                assertEquals("A saved translation supersedes the earlier timeout", saved.result, revisited.result)
                assertNull(revisited.failureCode)
                assertNull(revisited.failureHttpCode)
                assertNull(revisited.skipReason)
                awaitRendered(scenario, pages[4], translated = true)
                assertNull(activity.viewModel.state.value.failureBanner)
                assertFalse(activity.viewModel.state.value.onlinePagePartial)
                assertArrayEquals(
                    originals[4],
                    File(checkNotNull(failedPage.chapterDir.uri.path), "source.bin").readBytes(),
                )
                OnlineSelectedPageFixture.settled(loader)
                assertEquals(10, callsAfterSave)
                assertEquals(callsAfterSave, fake.calls.get())
                report.put("externallyCompletedRevisit", revisited.result?.name)
                    .put("extraProcessingOnCompletedRevisit", fake.calls.get() - callsAfterSave)
                assertNoWholeChapterWork(activity)
                val imageRequests = server.requests.filter { it.startsWith("/image/") }
                assertTrue("The last page remains navigable", "/image/$PAGE_COUNT.png" in imageRequests)
                assertTrue("Selected-page translation must not fetch an entire chapter", imageRequests.size < 64)
                report.put("inputPageIndices", JSONArray(fake.inputPages)).put("maxInFlight", fake.peak.get())
                    .put("imageRequests", imageRequests.size).put("wholeDownloadQueueEntries", 0)
                    .put("sameReaderRenderedManualAndAutomaticResults", true)
                    .put("originalAndProcessingRecordMenuVerified", true)
                    .put("cancelledSelectionResultDiscarded", true)
                    .put("samePageSelectionCallbackPreservedActiveProgress", true)
                    .put("oldSelectionProgressClearedBeforePriorInferenceDrained", true)
                    .put("manualNoTextAndPolicyKeptNeutralNotFailure", true)
                    .put("actualFailureNotInferredFromPriorSummary", true)
                    .put("automaticSkippedRevisitWithoutAnotherInference", true)
                    .put("typedTimeoutManualNoticeVerified", true)
            }
            report.put("functionalStagesPassed", true)
        } catch (failure: Throwable) {
            primaryFailure = failure
            report.put("failureType", failure.javaClass.name).put("failureStructure", onlineReaderFlowFailure(failure))
        } finally {
            fake.release.forEach { it.countDown() }
            runCatching { scope.saveReport(report) }
            withContext(NonCancellable) {
                if (prepared) scope.translations.cancelPendingTranslation(unrelatedPendingId)
                try {
                    report.put("cleanup", scope.close())
                    cacheGuard.close()
                    if (fake.calls.get() > 0) {
                        assertTrue(fake.closed.get())
                        assertEquals(0, fake.active.get())
                        assertTrue(
                            "All scripted outputs and masks must be recycled",
                            fake.outputs.all { it.isRecycled },
                        )
                    }
                } catch (cleanup: Throwable) {
                    primaryFailure?.addSuppressed(cleanup) ?: run { primaryFailure = cleanup }
                    report.put("cleanupFailureType", cleanup.javaClass.name)
                }
            }
        }
        report.put("success", primaryFailure == null)
            .put("scriptedResultDiagnostics", JSONArray(fake.resultDiagnostics))
        emitOnlineReaderFlow("onlineSelectedPageReaderEvidence", report)
        primaryFailure?.let { throw it }
    }

    @Test(timeout = 300_000)
    fun downloadedHttpReaderUsesSelectedPageMenusAndKeepsWholeChapterExplicit() =
        verifyDownloadedReader(cycleMasterAfterPartial = false)

    @Test(timeout = 300_000)
    fun manualPartialDownloadedPageWaitsForExplicitRetryAfterMasterCycle() =
        verifyDownloadedReader(cycleMasterAfterPartial = true)

    private fun verifyDownloadedReader(cycleMasterAfterPartial: Boolean) = runBlocking<Unit> {
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(InstrumentationRegistry.getArguments().getString("downloadedSelectedPageReader") == "true") {
            "DOWNLOADED_SELECTED_PAGE_EXPLICIT_OPT_IN_REQUIRED"
        }
        val scope = OnlineReaderFlowScope(context)
        val fake = StoredSelectedEngine()
        val report = JSONObject().put("success", false).put("pageCount", 4)
            .put("inference", "scripted engine; no native OCR or remote LLM")
            .put("entry", "actual downloaded HTTP ReaderActivity and page action UI")
        var failure: Throwable? = null
        try {
            scope.prepare()
            configure(scope)
            installFake(scope.engine, scope.preferences, fake)
            val originals = List(4, ::sample)
            val server = scope.openServer(originals)
            val repository = Injekt.get<MangaRepository>()
            val manga = repository.insertNetworkManga(
                listOf(
                    Manga.create().copy(
                        source = server.source.id,
                        url = "/fixture/${scope.uuid}",
                        title = "Online reader synthetic ${scope.uuid}",
                        initialized = true,
                    ),
                ),
            ).single()
            scope.recordManga(manga)
            val chapter = Injekt.get<ChapterRepository>().addAll(
                listOf(
                    Chapter.create().copy(mangaId = manga.id, url = "/chapter", name = "Fixture", chapterNumber = 1.0),
                ),
            ).single()
            scope.recordOwned(manga, chapter)
            repository.update(MangaUpdate(manga.id, viewerFlags = ReadingMode.LEFT_TO_RIGHT.flagValue.toLong()))
            val mangaDirectory = scope.provider.getMangaDir(manga.title, server.source).getOrThrow()
            val name = scope.provider.getChapterDirName(chapter.name, null, chapter.url)
            val hiddenArchive = checkNotNull(mangaDirectory.createFile("$name.cbz"))
            ZipOutputStream(hiddenArchive.openOutputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("PNG"))
                zip.write("metadata".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("__MACOSX/preview.png"))
                zip.write(originals.last())
                zip.closeEntry()
            }
            val archiveHash = hiddenArchive.openInputStream().use { sha(it.readBytes()) }
            val directory = checkNotNull(mangaDirectory.createDirectory("${name}_dl"))
            val files = originals.mapIndexed { index, bytes ->
                directory.createFile("${(index + 1).toString().padStart(3, '0')}.png")!!.also { file ->
                    file.openOutputStream().use { it.write(bytes) }
                }
            }
            assertTrue(
                scope.downloads.isChapterDownloaded(
                    chapter.name,
                    null,
                    chapter.url,
                    manga.title,
                    manga.source,
                    skipCache = true,
                ),
            )
            val translator = PageTranslator(context)
            fun noAutomaticWholeWork(activity: ReaderActivity) {
                fake.failure.get()?.let { throw AssertionError("SCRIPTED_STORED_INFERENCE_FAILED", it) }
                assertTrue(scope.downloads.queueState.value.isEmpty())
                assertTrue(scope.translations.queueState.value.isEmpty())
                assertFalse(scope.translations.isPendingTranslate(chapter.id))
                assertFalse(activity.viewModel.state.value.translationDownloadPending)
                assertTrue("Stored reader must not make HTTP source requests", server.requests.isEmpty())
            }
            scope.launchReader(ReaderActivity.newIntent(context, manga.id, chapter.id)).use { scenario ->
                lateinit var activity: ReaderActivity
                scenario.onActivity { activity = it }
                waitFor("downloaded HTTP reader with four ready pages") {
                    activity.viewModel.state.value.viewerChapters?.currChapter?.let {
                        it.pageLoader is DownloadPageLoader && it.pages?.size == 4 &&
                            it.pages!![0].status == Page.State.Ready
                    } == true
                }
                val readerChapter = activity.viewModel.state.value.viewerChapters!!.currChapter
                val pages = readerChapter.pages!!
                val loader = readerChapter.pageLoader as DownloadPageLoader
                assertEquals(directory.uri, loader.looseChapterDir?.uri)
                pages.forEachIndexed { index, page ->
                    assertArrayEquals(originals[index], stream(page))
                }
                assertTrue(loader.selectedTranslationController != null)
                assertEquals(0, fake.calls.get())
                pages.forEach { loader.loadPage(it) }
                assertEquals("Image loading/prefetch must not infer", 0, fake.calls.get())
                noAutomaticWholeWork(activity)
                pageAction(
                    scenario,
                    pages[0],
                    MR.strings.reader_translate_this_page,
                    MR.strings.reader_stop_page_translate,
                )
                waitFor("stored manual first page completion") { translator.isPageTranslated(directory, "001.png") }
                awaitRendered(scenario, pages[0], true)
                assertEquals(listOf(0), fake.inputPages.toList())
                assertArrayEquals(originals[1], files[1].openInputStream().use { it.readBytes() })
                assertArrayEquals(originals[2], files[2].openInputStream().use { it.readBytes() })
                assertArrayEquals(originals[3], files[3].openInputStream().use { it.readBytes() })
                scope.set(scope.preferences.liveTranslate, true)
                select(scenario, pages[1])
                assertTrue(fake.blockedEntered.await(30, TimeUnit.SECONDS))
                waitFor("stored selected-page progress") {
                    activity.viewModel.state.value.onlinePageIndex == 1 &&
                        activity.viewModel.state.value.onlinePageProgress != null
                }
                pageAction(
                    scenario,
                    pages[1],
                    MR.strings.reader_stop_page_translate,
                    MR.strings.reader_translate_this_page,
                )
                fake.releaseBlocked.countDown()
                waitFor("stored cancelled native call drains") {
                    fake.active.get() == 0 &&
                        TranslationBusy.active.value == 0
                }
                assertArrayEquals(
                    "Cancellation preserves the stored source",
                    originals[1],
                    files[1].openInputStream().use {
                        it.readBytes()
                    },
                )
                noAutomaticWholeWork(activity)
                if (cycleMasterAfterPartial) scope.set(scope.preferences.liveTranslate, false)
                pageAction(
                    scenario,
                    pages[1],
                    MR.strings.reader_translate_this_page,
                    MR.strings.reader_stop_page_translate,
                )
                withTimeout(25_000) {
                    while (translator.getPageProcessingDetails(directory, "002.png")?.outcome?.reason !=
                        PageProcessingReason.PARTIAL
                    ) {
                        fake.failure.get()?.let { throw AssertionError("SCRIPTED_STORED_INFERENCE_FAILED", it) }
                        delay(50)
                    }
                }
                awaitRendered(scenario, pages[1], true)
                assertFalse(translator.isPageTranslated(directory, "002.png"))
                if (cycleMasterAfterPartial) {
                    val controller = checkNotNull(loader.selectedTranslationController)
                    val partial = files[1].openInputStream().use { it.readBytes() }
                    check(!scope.preferences.liveTranslate.get())
                    waitFor("manual partial reached its selected-page terminal") {
                        controller.progress.value?.let {
                            it.page === pages[1] && it.retryVersion > 0L &&
                                it.result == PageTranslator.SinglePageResult.PARTIAL
                        } == true
                    }
                    scope.set(scope.preferences.translationMasterEnabled, false)
                    waitFor("master off clears the manual partial") {
                        controller.progress.value == null && !activity.viewModel.state.value.onlinePagePartial
                    }
                    scope.set(scope.preferences.translationMasterEnabled, true)
                    waitFor("master on reads the partial without a new request") {
                        controller.progress.value?.let {
                            it.page === pages[1] && it.retryVersion == 0L &&
                                it.stage == OnlineTranslatedPageLoader.Stage.STORED_PARTIAL
                        } == true && activity.viewModel.state.value.onlinePagePartial
                    }
                    awaitStoredControllerSettled(controller)
                    assertEquals(listOf(0, 1, 1), fake.inputPages.toList())
                    assertEquals(0, fake.resumes.get())
                    assertArrayEquals(partial, files[1].openInputStream().use { it.readBytes() })
                    pageAction(
                        scenario,
                        pages[1],
                        MR.strings.reader_translate_this_page,
                        MR.strings.reader_stop_page_translate,
                    )
                    waitFor("explicit retry completes the partial after master cycle") {
                        translator.isPageTranslated(directory, "002.png") && fake.active.get() == 0
                    }
                    awaitRendered(scenario, pages[1], true)
                    assertEquals(1, fake.resumes.get())
                    assertTrue(fake.translatedRegionPreserved.get())
                    noAutomaticWholeWork(activity)
                    report.put("masterCyclePreservedManualPartial", true)
                        .put("resumesAfterExplicitMenu", fake.resumes.get())
                    return@use
                }
                select(scenario, pages[2])
                waitFor("only the newly selected stored page completes") {
                    translator.isPageTranslated(directory, "003.png")
                }
                awaitRendered(scenario, pages[2], true)
                noAutomaticWholeWork(activity)
                assertFalse(
                    "Unselected fourth page remains unprocessed",
                    translator.isPageTranslated(directory, "004.png"),
                )
                assertArrayEquals(originals[3], files[3].openInputStream().use { it.readBytes() })
                select(scenario, pages[1])
                awaitRendered(scenario, pages[1], true)
                assertEquals(
                    "Partial revisit does not automatically repeat inference",
                    listOf(0, 1, 1, 2),
                    fake.inputPages.toList(),
                )
                pageAction(
                    scenario,
                    pages[1],
                    MR.strings.reader_translate_this_page,
                    MR.strings.reader_stop_page_translate,
                )
                waitFor("stored partial explicit resume") { translator.isPageTranslated(directory, "002.png") }
                awaitRendered(scenario, pages[1], true)
                assertEquals(1, fake.resumes.get())
                noAutomaticWholeWork(activity)
                // This public action alone may process an unselected page and finish the chapter.
                pageAction(
                    scenario,
                    pages[1],
                    MR.strings.reader_translate_this_chapter,
                    MR.strings.reader_stop_chapter_translate,
                )
                waitFor("explicit whole chapter finishes the remaining stored page") {
                    translator.isChapterTranslated(directory) && scope.translations.queueState.value.isEmpty() &&
                        TranslationBusy.active.value == 0
                }
                assertEquals(listOf(0, 1, 1, 2, 3), fake.inputPages.toList())
                assertEquals(1, fake.peak.get())
                waitFor("completed stored chapter is counted by the asynchronous badge scan") {
                    scope.cache.getTranslatedCount(manga) == 1
                }
                assertEquals(1, scope.cache.getTranslatedCount(manga))
                originals.forEachIndexed { index, bytes ->
                    val original = directory.findFile(".yakuyomi")!!
                        .findFile("${(index + 1).toString().padStart(3, '0')}.orig.png")!!
                    assertArrayEquals(bytes, original.openInputStream().use { it.readBytes() })
                }
                assertTrue(server.requests.isEmpty())
                scenario.onActivity { assertTrue("All actions stay in the same ReaderActivity", it === activity) }
                assertEquals(archiveHash, hiddenArchive.openInputStream().use { sha(it.readBytes()) })
                report.put("hiddenArchivePreserved", true).put("openedReadableAlias", true)
                report.put("selectedSourcePages", JSONArray(fake.inputPages)).put("partialResumes", fake.resumes.get())
                    .put("selectedPageStopMenuUsed", true).put("partialRevisitDidNotInfer", true)
                    .put("wholeChapterOnlyAfterExplicitMenu", true).put("sourceHttpRequests", 0)
                    .put("originalsPreserved", 4).put("sameReader", true)
            }
        } catch (error: Throwable) {
            failure = error
            report.put("failureType", error.javaClass.name).put("failureStructure", onlineReaderFlowFailure(error))
        } finally {
            fake.releaseBlocked.countDown()
            runCatching { scope.saveReport(report) }
            withContext(NonCancellable) {
                try {
                    report.put("cleanup", scope.close())
                    if (fake.calls.get() > 0) {
                        assertTrue(fake.closed.get())
                        assertEquals(0, fake.active.get())
                        assertTrue(fake.outputs.all { it.isRecycled })
                    }
                } catch (cleanup: Throwable) {
                    failure?.addSuppressed(cleanup) ?: run { failure = cleanup }
                    report.put("cleanupFailureType", cleanup.javaClass.name)
                }
            }
        }
        report.put("success", failure == null)
        emitOnlineReaderFlow("downloadedSelectedPageReaderEvidence", report)
        failure?.let { throw it }
    }

    @Test(timeout = 300_000)
    fun automaticPartialStatusRemainsVisibleUntilSelectionChangesOrExplicitRetryCompletes() = runBlocking<Unit> {
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(InstrumentationRegistry.getArguments().getString("automaticPartialReaderStatus") == "true") {
            "AUTOMATIC_PARTIAL_READER_STATUS_EXPLICIT_OPT_IN_REQUIRED"
        }
        val scope = OnlineReaderFlowScope(context)
        val fake = StoredSelectedEngine(holdLatePartial = true, holdResume = true)
        val statusChecks = JSONArray()
        val report = JSONObject().put("schemaVersion", 1).put("sessionUuid", scope.uuid.toString())
            .put("success", false).put("pageCount", 3)
            .put("inference", "scripted engine; no native OCR or remote LLM")
            .put("entry", "automatic selected downloaded page and actual reader menu")
            .put("statusChecks", statusChecks)
        var failure: Throwable? = null
        try {
            scope.prepare()
            configure(scope)
            installFake(scope.engine, scope.preferences, fake)
            val originals = List(3, ::sample)
            val server = scope.openServer(originals)
            val repository = Injekt.get<MangaRepository>()
            val manga = repository.insertNetworkManga(
                listOf(
                    Manga.create().copy(
                        source = server.source.id,
                        url = "/fixture/${scope.uuid}",
                        title = "Online reader synthetic ${scope.uuid}",
                        initialized = true,
                    ),
                ),
            ).single()
            scope.recordManga(manga)
            val chapter = Injekt.get<ChapterRepository>().addAll(
                listOf(
                    Chapter.create().copy(mangaId = manga.id, url = "/chapter", name = "Fixture", chapterNumber = 1.0),
                ),
            ).single()
            scope.recordOwned(manga, chapter)
            repository.update(
                MangaUpdate(
                    manga.id,
                    viewerFlags = (
                        ReadingMode.LEFT_TO_RIGHT.flagValue or
                            ReaderOrientation.LOCKED_PORTRAIT.flagValue
                        ).toLong(),
                ),
            )
            val directory = scope.provider.getMangaDir(manga.title, server.source).getOrThrow()
                .createDirectory(scope.provider.getChapterDirName(chapter.name, null, chapter.url))!!
            val files = originals.mapIndexed { index, bytes ->
                directory.createFile("${(index + 1).toString().padStart(3, '0')}.png")!!.also { file ->
                    file.openOutputStream().use { it.write(bytes) }
                }
            }
            val translator = PageTranslator(context)
            fun noWholeWork(activity: ReaderActivity) {
                fake.failure.get()?.let { throw AssertionError("SCRIPTED_PARTIAL_STATUS_INFERENCE_FAILED", it) }
                assertTrue(scope.downloads.queueState.value.isEmpty())
                assertTrue(scope.translations.queueState.value.isEmpty())
                assertFalse(scope.translations.isPendingTranslate(chapter.id))
                assertFalse(activity.viewModel.state.value.translationDownloadPending)
                assertNull(activity.viewModel.state.value.liveTranslateProgress)
                assertTrue("Downloaded fixture must not request HTTP images", server.requests.isEmpty())
            }
            scope.launchReader(ReaderActivity.newIntent(context, manga.id, chapter.id)).use { scenario ->
                lateinit var activity: ReaderActivity
                scenario.onActivity { activity = it }
                waitFor("automatic partial downloaded fixture ready") {
                    activity.viewModel.state.value.viewerChapters?.currChapter?.let {
                        it.pageLoader is DownloadPageLoader && it.pages?.size == 3 &&
                            it.pages!![0].status == Page.State.Ready
                    } == true
                }
                val readerChapter = activity.viewModel.state.value.viewerChapters!!.currChapter
                val pages = readerChapter.pages!!
                val loader = readerChapter.pageLoader as DownloadPageLoader
                val controller = checkNotNull(loader.selectedTranslationController)
                assertEquals(0, fake.calls.get())
                noWholeWork(activity)

                select(scenario, pages[1])
                waitFor("partial target selected before enabling automatic translation") {
                    controller.javaClass.getDeclaredField("selected").apply { isAccessible = true }
                        .get(controller) === pages[1]
                }
                scope.set(scope.preferences.liveTranslate, true)
                assertTrue(fake.blockedEntered.await(30, TimeUnit.SECONDS))
                waitFor("first automatic page is translating") {
                    controller.progress.value?.let {
                        it.page === pages[1] && it.retryVersion == 0L &&
                            it.stage == OnlineTranslatedPageLoader.Stage.TRANSLATING
                    } == true && activity.viewModel.state.value.onlinePageProgress != null
                }
                assertPartialStatus(scenario, pages[1], false, "automaticActive", statusChecks)
                fake.releaseBlocked.countDown()
                waitFor("automatic first page finishes PARTIAL") {
                    controller.progress.value?.let {
                        it.page === pages[1] && it.retryVersion == 0L &&
                            it.stage == OnlineTranslatedPageLoader.Stage.FINISHED &&
                            it.result == PageTranslator.SinglePageResult.PARTIAL
                    } == true && TranslationBusy.active.value == 0
                }
                assertFalse(translator.isPageTranslated(directory, "002.png"))
                assertPartialStatus(scenario, pages[1], true, "automaticPartial", statusChecks)
                assertNull(activity.viewModel.state.value.onlinePageProgress)
                assertNull(activity.viewModel.state.value.onlinePageIndex)
                awaitRendered(scenario, pages[1], true)
                val partialBytes = files[1].openInputStream().use { it.readBytes() }
                assertFalse(originals[1].contentEquals(partialBytes))
                awaitStoredControllerSettled(controller)
                noWholeWork(activity)

                // A different selected page returns a native-like late PARTIAL after cancellation.
                // Its owned output must drain without giving the new selection a partial badge.
                select(scenario, pages[2])
                assertTrue(fake.latePartialEntered.await(30, TimeUnit.SECONDS))
                assertPartialStatus(scenario, pages[2], false, "otherPageActive", statusChecks)
                select(scenario, pages[0])
                waitFor("new page owns the stored controller before old native-like return") {
                    controller.javaClass.getDeclaredField("selected").apply { isAccessible = true }
                        .get(controller) === pages[0]
                }
                assertEquals(1, fake.active.get())
                assertPartialStatus(scenario, pages[0], false, "oldPartialStillHeld", statusChecks)
                fake.releaseLatePartial.countDown()
                waitFor("old partial drains and new selected page completes") {
                    fake.latePartialResults.get() == 1 && fake.active.get() == 0 &&
                        translator.isPageTranslated(directory, "001.png") && TranslationBusy.active.value == 0
                }
                assertPartialStatus(scenario, pages[0], false, "latePartialDiscarded", statusChecks)
                assertArrayEquals(originals[2], files[2].openInputStream().use { it.readBytes() })
                assertFalse(translator.isPageTranslated(directory, "003.png"))
                assertEquals(listOf(1, 2, 0), fake.inputPages.toList())
                noWholeWork(activity)

                select(scenario, pages[1])
                assertPartialStatus(scenario, pages[1], true, "cachedPartialRevisit", statusChecks)
                awaitStoredControllerSettled(controller)
                assertArrayEquals(partialBytes, files[1].openInputStream().use { it.readBytes() })
                assertEquals("Cached partial revisit must not run inference", listOf(1, 2, 0), fake.inputPages.toList())
                assertEquals(0, fake.resumes.get())
                pageAction(
                    scenario,
                    pages[1],
                    MR.strings.reader_translate_this_page,
                    MR.strings.reader_stop_page_translate,
                )
                assertTrue(fake.resumeEntered.await(30, TimeUnit.SECONDS))
                waitFor("explicit partial retry owns active progress") {
                    controller.progress.value?.let {
                        it.page === pages[1] && it.retryVersion > 0L &&
                            it.stage == OnlineTranslatedPageLoader.Stage.TRANSLATING
                    } == true && activity.viewModel.state.value.onlinePageProgress != null
                }
                assertPartialStatus(scenario, pages[1], false, "manualResumeActive", statusChecks)
                assertEquals(1, activity.viewModel.state.value.onlinePageIndex)
                assertTrue(fake.translatedRegionPreserved.get())
                fake.releaseResume.countDown()
                waitFor("explicit resume completes the same selected page") {
                    translator.isPageTranslated(directory, "002.png") && fake.active.get() == 0 &&
                        TranslationBusy.active.value == 0 && activity.viewModel.state.value.onlinePageProgress == null
                }
                assertPartialStatus(scenario, pages[1], false, "manualResumeCompleted", statusChecks)
                awaitRendered(scenario, pages[1], true)
                assertEquals(1, fake.resumes.get())
                assertEquals(listOf(1, 2, 0), fake.inputPages.toList())
                assertEquals(1, fake.peak.get())
                assertArrayEquals(
                    originals[1],
                    directory.findFile(".yakuyomi")!!.findFile("002.orig.png")!!.openInputStream().use {
                        it.readBytes()
                    },
                )
                noWholeWork(activity)
                scenario.onActivity { assertSame("Status transitions keep the same ReaderActivity", activity, it) }
                report.put("automaticRetryVersion", 0).put("automaticPartialStatusVisible", true)
                    .put("cachedRevisitDidNotInfer", true).put("lateCancelledPartialDidNotChangeCurrentStatus", true)
                    .put("manualRetryUsedActualMenu", true).put("existingTranslatedRegionPreservedAtResume", true)
                    .put("resumeCalls", fake.resumes.get()).put("selectedInferencePages", JSONArray(fake.inputPages))
                    .put("maxInFlight", fake.peak.get()).put("sourceHttpRequests", server.requests.size)
                    .put("originalPreserved", true).put("sameReader", true)
            }
        } catch (error: Throwable) {
            failure = error
            report.put("failureType", error.javaClass.name).put("failureStructure", onlineReaderFlowFailure(error))
        } finally {
            fake.releaseBlocked.countDown()
            fake.releaseLatePartial.countDown()
            fake.releaseResume.countDown()
            runCatching { scope.saveReport(report) }
            withContext(NonCancellable) {
                try {
                    report.put("cleanup", scope.close())
                    if (fake.calls.get() > 0) {
                        assertTrue(fake.closed.get())
                        assertEquals(0, fake.active.get())
                        assertTrue(fake.outputs.all { it.isRecycled })
                    }
                } catch (cleanup: Throwable) {
                    failure?.addSuppressed(cleanup) ?: run { failure = cleanup }
                    report.put("cleanupFailureType", cleanup.javaClass.name)
                }
            }
        }
        report.put("success", failure == null)
        emitOnlineReaderFlow("automaticPartialReaderStatusEvidence", report)
        failure?.let { throw it }
    }

    private fun verifySelectedDecodeFailure(
        scenario: ActivityScenario<ReaderActivity>,
        activity: ReaderActivity,
        pages: List<ReaderPage>,
        server: OnlineReaderFixtureServer,
        original: ByteArray,
        fake: SelectedPageEngine,
        report: JSONObject,
    ) {
        val page = pages[1]
        val decodeStarted = CountDownLatch(1)
        val releaseDecode = CountDownLatch(1)
        val errors = AtomicInteger()
        val image = AtomicReference<SubsamplingScaleImageView>()
        try {
            waitFor("second page holder before the source responds") {
                var installed = false
                scenario.onActivity {
                    val holder = viewTree(it.window.decorView).filterIsInstance<PagerPageHolder>()
                        .singleOrNull { item -> item.page === page } ?: return@onActivity
                    holder.onImageLoadError = { errors.incrementAndGet() }
                    holder.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
                        override fun onChildViewAdded(parent: View, child: View) {
                            if (child !is SubsamplingScaleImageView) return
                            holder.setOnHierarchyChangeListener(null)
                            image.set(child)
                            child.setExecutor { decode ->
                                @Suppress("DEPRECATION")
                                android.os.AsyncTask.THREAD_POOL_EXECUTOR.execute {
                                    decodeStarted.countDown()
                                    releaseDecode.await()
                                    decode.run()
                                }
                            }
                        }

                        override fun onChildViewRemoved(parent: View, child: View) = Unit
                    })
                    installed = true
                }
                installed
            }
            server.releaseDownload()
            assertTrue("Adjacent page started decoding", decodeStarted.await(10, TimeUnit.SECONDS))
            awaitRendered(scenario, pages[0], translated = false)
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_PAGE_DOWN)
            waitFor("Page Down selects the second page") { activity.viewModel.state.value.currentPage == 2 }
            scenario.onActivity { assertFalse(image.get().isReady) }
            assertEquals(0, errors.get())
            releaseDecode.countDown()
            val retry = context.stringResource(MR.strings.action_retry)
            checkOnlineReaderAction(context.packageName, retry, null, click = false)
            assertEquals(1, errors.get())
            val before = server.requests.count { it == "/image/2.png" }
            assertEquals(1, before)
            server.imageBodyOverrides.remove(1)
            checkOnlineReaderAction(context.packageName, retry, null, click = true)
            awaitRendered(scenario, page, translated = false)
            assertArrayEquals(original, stream(page))
            waitFor("image retry is dismissed") { visibleReaderLabel(retry) == false }
            assertEquals(1, errors.get())
            val after = server.requests.count { it == "/image/2.png" }
            assertEquals(before + 1, after)
            assertEquals(0, fake.calls.get())
            report.put(
                "selectedDecodeFailure",
                JSONObject().put("input", "Page Down during native decode, then image Retry")
                    .put("errorCallbacks", errors.get()).put("imageRequestsBeforeRetry", before)
                    .put("imageRequestsAfterRetry", after).put("inferences", fake.calls.get()),
            )
        } finally {
            server.releaseDownload()
            releaseDecode.countDown()
        }
    }

    private fun verifyFailedSourceRetry(
        scenario: ActivityScenario<ReaderActivity>,
        activity: ReaderActivity,
        loader: OnlineTranslatedPageLoader,
        page: ReaderPage,
        server: OnlineReaderFixtureServer,
        original: ByteArray,
        fake: SelectedPageEngine,
        report: JSONObject,
    ) {
        waitFor("reader reports unavailable selected image") { activity.viewModel.state.value.failureBanner != null }
        assertEquals(0, fake.calls.get())
        fun requests() = server.requests.count { it == "/image/1.png" }
        fun retry() = checkOnlineReaderAction(
            context.packageName,
            context.stringResource(MR.strings.reader_retry_failed_action),
            forbiddenLabel = null,
            click = true,
        )
        val invalidBytes = server.imageBodyOverrides[0]
        val httpCache = Injekt.get<ChapterCache>()
        if (invalidBytes != null) {
            assertArrayEquals(invalidBytes, httpCache.getImageFile(checkNotNull(page.imageUrl)).readBytes())
        }
        assertNull(loader.resolvePage(page))
        val initial = requests()
        val firstCode = activity.viewModel.state.value.failureBanner!!.failureCode
        if (firstCode == TranslationFailureCode.SOURCE_IMAGE_UNAVAILABLE) {
            checkOnlineReaderAction(
                context.packageName,
                context.stringResource(MR.strings.translation_failure_source_image_unavailable),
                forbiddenLabel = null,
                click = false,
            )
        }
        retry()
        waitFor("explicit retry finishes while source remains unavailable") {
            loader.progress.value?.let {
                it.retryVersion > 0 && it.stage == OnlineTranslatedPageLoader.Stage.FAILED
            } == true &&
                activity.viewModel.state.value.failureBanner != null
        }
        val failedVersion = loader.progress.value!!.retryVersion
        val failedCode = activity.viewModel.state.value.failureBanner!!.failureCode
        val afterFailure = requests()
        assertEquals(0, fake.calls.get())
        assertNull(loader.resolvePage(page))
        if (invalidBytes != null) {
            assertArrayEquals(invalidBytes, httpCache.getImageFile(checkNotNull(page.imageUrl)).readBytes())
        }
        server.unavailablePaths -= "/image/1.png"
        server.imageBodyOverrides.remove(0)
        val reload = page.reloadFlow.value
        retry()
        waitFor("retry after source recovery reaches a terminal result") {
            loader.progress.value?.let {
                it.retryVersion > failedVersion && it.result != null
            } == true
        }
        report.put(
            "sourceRetry",
            JSONObject().put("invalidBody", invalidBytes != null).put("initialRequests", initial)
                .put("requestsWhileUnavailable", afterFailure - initial)
                .put("requestsAfterRecovery", requests() - afterFailure)
                .put("firstCode", firstCode?.name).put("retryCode", failedCode?.name)
                .put("inferences", fake.calls.get()),
        )
        assertEquals(
            "Each banner Retry must fetch the failed source image once",
            listOf(1, 1),
            listOf(afterFailure - initial, requests() - afterFailure),
        )
        assertEquals(TranslationFailureCode.SOURCE_IMAGE_UNAVAILABLE, firstCode)
        assertEquals(TranslationFailureCode.SOURCE_IMAGE_UNAVAILABLE, failedCode)
        awaitTranslated(loader, page, PageTranslator(context), reload)
        awaitRendered(scenario, page, translated = true)
        val stored = awaitStored(loader, page)
        assertArrayEquals(original, httpCache.getImageFile(checkNotNull(page.imageUrl)).readBytes())
        assertArrayEquals(original, File(checkNotNull(stored.chapterDir.uri.path), "source.bin").readBytes())
        assertNull(activity.viewModel.state.value.failureBanner)
        assertEquals(listOf(0), fake.inputPages.toList())
        assertEquals(afterFailure + 1, requests())
    }

    private fun configure(scope: OnlineReaderFlowScope) {
        val prefs = scope.preferences
        scope.set(prefs.provider, "custom")
        // A signature-only placeholder. The scripted engine never constructs a network client.
        scope.set(prefs.apiBase, "http://127.0.0.1:1/v1/")
        scope.set(prefs.model, "neutral-scripted-selected-page")
        scope.set(prefs.inpaintMethod, "boxfill")
        scope.set(prefs.liveInpaintMethod, "boxfill")
        scope.set(prefs.translationEnabled, false)
        scope.set(prefs.liveTranslate, false)
        scope.set(prefs.keepMaterials, true)
        scope.set(prefs.privacyAcknowledged, true)
        scope.set(prefs.nightReadEnabled, false)
        scope.set(prefs.sourceLangName, "Japanese")
        scope.set(prefs.targetLangName, "Korean")
        scope.set(prefs.orientation, "horizontal")
        scope.set(prefs.liveTranslateCategories, emptySet())
        scope.set(prefs.liveTranslateCategoriesExclude, emptySet())
        val download = scope.downloadPreferences
        scope.set(download.downloadOnlyOverWifi, false)
        scope.set(download.autoDownloadWhileReading, 0)
        scope.set(download.saveChaptersAsCBZ, false)
        scope.set(download.splitTallImages, false)
        scope.set(download.removeAfterReadSlots, -1)
        scope.set(download.removeAfterMarkedAsRead, false)
        val reader = scope.readerPreferences
        scope.set(reader.fullscreen, false)
        scope.set(reader.landscapeZoom, false)
        scope.set(reader.showNavigationOverlayNewUser, false)
        scope.set(reader.showNavigationOverlayOnStart, false)
        scope.set(prefs.translationMasterEnabled, true)
    }

    private fun installFake(
        service: TranslationEngineService,
        prefs: TranslationPreferences,
        fake: TranslationEngine,
        method: String = "boxfill",
    ) {
        fun field(name: String) = TranslationEngineService::class.java.getDeclaredField(name)
            .apply { isAccessible = true }
        assertEquals(null, field("engine").get(service))
        val signature = TranslationEngineService::class.java.getDeclaredMethod(
            "configSignature",
            String::class.java,
            TranslationPreferences::class.java,
        ).apply { isAccessible = true }.invoke(service, method, prefs.snapshot())
        field("engine").set(service, fake)
        field("builtSignature").set(service, signature)
        field("warmedUp").setBoolean(service, true)
        @Suppress("UNCHECKED_CAST")
        (field("_warm").get(service) as MutableStateFlow<Boolean>).value = true
    }

    private fun awaitStored(
        loader: OnlineTranslatedPageLoader,
        page: ReaderPage,
    ): OnlineTranslatedPageLoader.StoredPage {
        waitFor("selected page captured") { loader.resolvePage(page) != null }
        return checkNotNull(loader.resolvePage(page))
    }

    private fun awaitTranslated(
        loader: OnlineTranslatedPageLoader,
        page: ReaderPage,
        translator: PageTranslator,
        reload: Int,
    ) {
        waitFor("selected page translated and refreshed") {
            loader.resolvePage(page)?.let {
                translator.isPageTranslated(it.chapterDir, it.pageFile.name!!) &&
                    page.reloadFlow.value > reload && page.status == Page.State.Ready &&
                    TranslationBusy.active.value == 0
            } == true
        }
    }

    private fun awaitPageTerminal(
        loader: OnlineTranslatedPageLoader,
        page: ReaderPage,
        result: PageTranslator.SinglePageResult,
    ) {
        val stage = if (result == PageTranslator.SinglePageResult.NOT_TRANSLATED) {
            OnlineTranslatedPageLoader.Stage.FAILED
        } else {
            OnlineTranslatedPageLoader.Stage.FINISHED
        }
        waitFor("selected page terminal outcome $result") {
            loader.progress.value?.let {
                it.pageIndex == page.index && it.stage == stage && it.result == result &&
                    TranslationBusy.active.value == 0 && page.status == Page.State.Ready
            } == true
        }
    }

    private fun assertUnchangedPage(
        loader: OnlineTranslatedPageLoader,
        page: ReaderPage,
        translator: PageTranslator,
        original: ByteArray,
    ) {
        val stored = checkNotNull(loader.resolvePage(page))
        val directory = File(checkNotNull(stored.chapterDir.uri.path))
        assertArrayEquals(original, File(directory, "source.bin").readBytes())
        assertArrayEquals(original, stored.pageFile.openInputStream().use { it.readBytes() })
        assertArrayEquals(original, stream(page))
        assertFalse(translator.isPageTranslated(stored.chapterDir, stored.pageFile.name!!))
        assertFalse(translator.isChapterTranslated(stored.chapterDir))
    }

    private fun assertProcessingReason(
        scenario: ActivityScenario<ReaderActivity>,
        page: ReaderPage,
        reason: PageProcessingReason,
    ) {
        pageAction(scenario, page, MR.strings.reader_processing_record, MR.strings.reader_stop_page_translate)
        lateinit var activity: ReaderActivity
        scenario.onActivity { activity = it }
        waitFor("saved skipped processing details") {
            (activity.viewModel.state.value.dialog as? ReaderViewModel.Dialog.ProcessingSummary)
                ?.let { !it.isLoading && it.details != null } == true
        }
        val details = checkNotNull(
            (activity.viewModel.state.value.dialog as ReaderViewModel.Dialog.ProcessingSummary).details,
        )
        assertEquals(reason, details.outcome.reason)
        val counts = checkNotNull(details.outcome.counts)
        assertEquals(0, counts.translatedRegions)
        assertEquals(0, counts.pendingRegions)
        val label = when (reason) {
            PageProcessingReason.NO_TEXT -> MR.strings.reader_processing_record_no_text
            PageProcessingReason.OCR_POLICY_KEPT -> MR.strings.reader_processing_record_ocr_kept
            else -> error("Unexpected scripted skipped reason")
        }
        checkAction(label, MR.strings.reader_translate_this_page, false)
        dismissProcessingRecordDialog(activity)
    }

    private fun expectResultToast(
        label: StringResource,
        engine: SelectedPageEngine,
        page: ReaderPage,
        action: () -> Unit,
    ) {
        val expected = context.stringResource(label)
        val results = setOf(
            context.stringResource(MR.strings.reader_translate_page_skipped),
            context.stringResource(MR.strings.reader_processing_record_no_text),
            context.stringResource(MR.strings.reader_processing_record_ocr_kept),
            context.stringResource(MR.strings.reader_processing_record_response_kept),
            context.stringResource(MR.strings.reader_processing_record_mixed_kept),
            context.stringResource(MR.strings.reader_translate_page_failed),
            context.stringResource(MR.strings.reader_translate_page_done),
            context.stringResource(MR.strings.reader_translate_page_partial),
            context.stringResource(MR.strings.translation_failure_server_timeout),
        )
        val startedLabel = context.stringResource(MR.strings.reader_translating_page)
        val observedNotices = JSONArray()
        val check = JSONObject().put("expectedLabel", expected).put("pageIndex", page.index)
            .put("actionStartedUptimeMs", SystemClock.uptimeMillis()).put("matched", false)
            .put("observedNotices", observedNotices)
        resultNoticeChecks.put(check)
        fun recordState(key: String) {
            val progress = (page.chapter.pageLoader as? OnlineTranslatedPageLoader)?.progress?.value
            check.put(
                key,
                JSONObject().put("calls", engine.calls.get()).put("active", engine.active.get())
                    .put("busy", TranslationBusy.active.value)
                    .put("pageStatus", page.status.javaClass.simpleName)
                    .put("loaderPageIndex", progress?.pageIndex ?: JSONObject.NULL)
                    .put("loaderRetryVersion", progress?.retryVersion ?: JSONObject.NULL)
                    .put("loaderPageIsRequestedPage", progress?.page === page)
                    .put("loaderStage", progress?.stage?.name ?: JSONObject.NULL)
                    .put("loaderResult", progress?.result?.name ?: JSONObject.NULL)
                    .put("loaderFailureCode", progress?.failureCode?.wireValue ?: JSONObject.NULL),
            )
        }
        recordState("beforeAction")
        val event = try {
            instrumentation.uiAutomation.executeAndWaitForEvent(
                { action() },
                { observed ->
                    if (observed.eventType != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
                        false
                    } else {
                        // Only known public fixture notices are recorded. Other accessibility text
                        // must not enter the report, and an unexpected result must still fail.
                        val allowed = observed.text.map { it.toString() }
                            .filter { it in results || it == startedLabel }.toSet()
                        if (allowed.isNotEmpty() && observedNotices.length() < 16) {
                            val packageName = observed.packageName?.toString().orEmpty()
                            observedNotices.put(
                                JSONObject().put("eventTimeUptimeMs", observed.eventTime)
                                    .put("receivedUptimeMs", SystemClock.uptimeMillis())
                                    .put(
                                        "package",
                                        packageName.takeIf { it == context.packageName || it == "android" } ?: "OTHER",
                                    )
                                    .put("packageSha256", sha(packageName.toByteArray()))
                                    .put("allowedLabels", JSONArray(allowed.toList()))
                                    .put("calls", engine.calls.get()).put("active", engine.active.get()),
                            )
                        }
                        allowed.any { it in results }
                    }
                },
                12_000,
            )
        } catch (failure: Exception) {
            check.put("waitFailureClass", failure.javaClass.name)
            recordState("atWaitFailure")
            engine.failure.get()?.let { throw AssertionError("SCRIPTED_INFERENCE_FAILED", it) }
            throw AssertionError("Reader did not announce its manual operation result", failure)
        }
        try {
            val actual = event.text.map { it.toString() }.filter { it in results }.toSet()
            check.put("allowedResultLabelsObserved", JSONArray(actual.toList()))
                .put("matched", actual == setOf(expected))
            recordState("atResultNotice")
            assertEquals(
                "The actual manual action must announce exactly its semantic outcome",
                setOf(expected),
                actual,
            )
            val progress = checkNotNull((page.chapter.pageLoader as? OnlineTranslatedPageLoader)?.progress?.value)
            assertTrue("A manual result must still belong to its exact reader page", progress.page === page)
            assertTrue(
                "Each new public manual action must expose a newer request token",
                progress.retryVersion > lastResultRetryVersion,
            )
            lastResultRetryVersion = progress.retryVersion
        } finally {
            @Suppress("DEPRECATION")
            event.recycle()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun awaitStoredControllerSettled(
        controller: SelectedPageTranslationController,
    ) = withTimeout(5_000) {
        fun field(name: String) = controller.javaClass.getDeclaredField(name).apply { isAccessible = true }
        val scope = field("scope").get(controller) as CoroutineScope
        val commandJob = field("controller").get(controller) as Job
        val commands = field("commands").get(controller) as Channel<*>
        var stable = 0
        while (stable < 3) {
            withContext(Dispatchers.Main.immediate) { Unit }
            val children = checkNotNull(scope.coroutineContext[Job]).children.filter { it !== commandJob }.toList()
            stable = if (commands.isEmpty && children.none { it.isActive }) stable + 1 else 0
            delay(20)
        }
    }

    private fun assertPartialStatus(
        scenario: ActivityScenario<ReaderActivity>,
        page: ReaderPage,
        expected: Boolean,
        stage: String,
        checks: JSONArray,
    ) {
        ensureReaderMenuHidden(scenario, page)
        val label = context.stringResource(MR.strings.translation_status_ocr_pending)
        waitFor("partial status $stage") {
            var matchingState = false
            scenario.onActivity {
                val state = it.viewModel.state.value
                matchingState = state.currentPage == page.index + 1 && !state.menuVisible &&
                    state.dialog == null && state.onlinePagePartial == expected
            }
            matchingState && visibleReaderLabel(label) == expected
        }
        checks.put(
            JSONObject().put("stage", stage).put("pageIndex", page.index)
                .put("expectedPartial", expected).put("stateAndVisibleLabelMatched", true),
        )
    }

    private fun ensureReaderMenuHidden(scenario: ActivityScenario<ReaderActivity>, page: ReaderPage) {
        var visible = false
        scenario.onActivity { visible = it.viewModel.state.value.menuVisible }
        if (!visible) return
        awaitRendered(scenario, page, null)
        val bounds = Rect()
        scenario.onActivity {
            viewTree(it.window.decorView).filterIsInstance<PagerPageHolder>().single { holder ->
                holder.page === page && holder.getGlobalVisibleRect(bounds) && bounds.width() >= holder.width * 0.95f
            }
        }
        val downTime = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(
                downTime,
                SystemClock.uptimeMillis(),
                action,
                bounds.exactCenterX(),
                bounds.exactCenterY(),
                0,
            )
            try {
                instrumentation.sendPointerSync(event)
            } finally {
                event.recycle()
            }
        }
        waitFor("reader menu hidden by actual page tap") {
            var hidden = false
            scenario.onActivity { hidden = !it.viewModel.state.value.menuVisible }
            hidden
        }
    }

    private fun select(scenario: ActivityScenario<ReaderActivity>, page: ReaderPage) {
        scenario.onActivity { it.viewModel.state.value.viewer!!.moveToPage(page) }
        waitFor("reader selected page ${page.index}") {
            var selected = false
            scenario.onActivity { selected = it.viewModel.state.value.currentPage == page.index + 1 }
            selected
        }
    }

    private fun pageAction(
        scenario: ActivityScenario<ReaderActivity>,
        page: ReaderPage,
        label: StringResource,
        forbidden: StringResource,
    ) {
        openActions(scenario, page)
        checkAction(label, forbidden, true)
    }

    private fun checkAction(label: StringResource, forbidden: StringResource, click: Boolean) = checkOnlineReaderAction(
        context.packageName,
        context.stringResource(label),
        context.stringResource(forbidden),
        click,
    )

    private fun openActions(scenario: ActivityScenario<ReaderActivity>, page: ReaderPage) {
        awaitRendered(scenario, page, null)
        val bounds = Rect()
        scenario.onActivity {
            val holder = viewTree(it.window.decorView).filterIsInstance<PagerPageHolder>().single { item ->
                item.page === page && item.getGlobalVisibleRect(bounds) && bounds.width() >= item.width * 0.95f
            }
            check(holder.isShown)
        }
        val downTime = SystemClock.uptimeMillis()
        fun pointer(action: Int) {
            MotionEvent.obtain(
                downTime,
                SystemClock.uptimeMillis(),
                action,
                bounds.exactCenterX(),
                bounds.exactCenterY(),
                0,
            ).let { event ->
                try {
                    instrumentation.sendPointerSync(event)
                } finally {
                    event.recycle()
                }
            }
        }
        pointer(MotionEvent.ACTION_DOWN)
        try {
            SystemClock.sleep(ViewConfiguration.getLongPressTimeout().toLong() + 150)
        } finally {
            pointer(MotionEvent.ACTION_UP)
        }
        waitFor("real long-press page actions") {
            var open = false
            scenario.onActivity {
                open = (it.viewModel.state.value.dialog as? ReaderViewModel.Dialog.PageActions)?.page === page
            }
            open
        }
    }

    private fun dismissDialog(activity: ReaderActivity) {
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        waitFor("dialog dismissed") { activity.viewModel.state.value.dialog == null }
    }

    private fun dismissProcessingRecordDialog(activity: ReaderActivity) {
        // Details can finish before AlertDialog is composed/focused. Click its visible public
        // confirm action, as ProcessingSummaryReaderUiTest does, rather than sending an early Back.
        checkAction(MR.strings.action_ok, MR.strings.reader_translate_this_page, true)
        waitFor("processing record dialog dismissed") { activity.viewModel.state.value.dialog == null }
    }

    private data class MarkerProbe(val index: Int, val x: Int, val y: Int, val expectedArgb: Int)

    /** Read the actual hardware-composited fixture markers; no color tolerance or software fallback. */
    private fun awaitRendered(scenario: ActivityScenario<ReaderActivity>, page: ReaderPage, translated: Boolean?) {
        val fixtureIndex = page.index.coerceAtMost(4)
        val color = translated?.let { if (it) translatedColor(fixtureIndex) else originalColor(fixtureIndex) }
        val pattern = translated?.let { markerPattern(fixtureIndex, it) }
        val observations = JSONArray()
        val diagnostic = JSONObject().put("pageIndex", page.index).put("expectedArgb", color ?: JSONObject.NULL)
            .put("expectedMarkerPattern", pattern ?: JSONObject.NULL).put("oracle", "actual-compositor-four-markers")
            .put("initialReload", page.reloadFlow.value).put("matched", false)
            .put("exactArgbEqualityRequired", true).put("waitDeadlineMs", 25_000)
            .put("observations", observations).put("filesBefore", pageFileDiagnostics(page))
        renderChecks.put(diagnostic)
        var attempts = 0
        var lastFrame = JSONObject()
        try {
            waitFor("selected page pixels rendered") {
                attempts++
                var ready = false
                var probes = emptyList<MarkerProbe>()
                scenario.onActivity {
                    val state = it.viewModel.state.value
                    val targets = viewTree(it.window.decorView).filterIsInstance<PagerPageHolder>()
                        .filter { item -> item.page === page }.toList()
                    val holder = targets.firstOrNull { item ->
                        val visible = Rect()
                        item.getGlobalVisibleRect(visible) && visible.width() >= item.width * 0.95f
                    }
                    val image = holder?.let { item ->
                        viewTree(item).filterIsInstance<SubsamplingScaleImageView>().firstOrNull()
                    }
                    lastFrame = JSONObject().put("currentPage", state.currentPage).put("pageIndex", page.index)
                        .put("pageStatus", page.status.javaClass.simpleName).put("reload", page.reloadFlow.value)
                        .put("originalPreview", page.isOriginalPreview).put("holderCount", targets.size)
                        .put("dialogAbsent", state.dialog == null)
                        .put("holderEligible", holder != null).put("subsamplingPresent", image != null)
                        .put("brightnessOverlay", state.brightnessOverlayValue)
                        .put("onlinePageIndex", state.onlinePageIndex ?: JSONObject.NULL)
                    targets.firstOrNull()?.let { item -> lastFrame.put("firstTargetHolder", viewGeometry(item)) }
                    holder?.let { item -> lastFrame.put("eligibleHolder", viewGeometry(item)) }
                    image?.let { item ->
                        lastFrame.put(
                            "subsampling",
                            viewGeometry(item).put("ready", item.isReady).put("imageLoaded", item.isImageLoaded)
                                .put("sourceWidth", item.sWidth).put("sourceHeight", item.sHeight)
                                .put(
                                    "scale",
                                    item.scale.toDouble().takeIf { value -> value.isFinite() } ?: JSONObject.NULL,
                                )
                                .put("decoderBitmap", decoderBitmapDiagnostics(item)),
                        )
                    }
                    if (holder != null && holder.width > 0 && holder.height > 0 &&
                        image?.isReady == true && image.isImageLoaded && state.currentPage == page.index + 1 &&
                        state.currentChapter === page.chapter && state.dialog == null &&
                        page.status == Page.State.Ready && image.sWidth == WIDTH && image.sHeight == HEIGHT
                    ) {
                        if (pattern == null) {
                            ready = true
                        } else {
                            val origin = IntArray(2)
                            image.getLocationOnScreen(origin)
                            val visible = Rect()
                            if (image.getLocalVisibleRect(visible)) {
                                visible.offset(origin[0], origin[1])
                                lastFrame.put("imageVisibleBoundsOnScreen", rectJson(visible))
                                val candidates = (0..3).mapNotNull { marker ->
                                    image.sourceToViewCoord(markerX(marker).toFloat(), markerY(marker).toFloat())
                                        ?.let { point ->
                                            MarkerProbe(
                                                marker,
                                                (origin[0] + point.x).roundToInt(),
                                                (origin[1] + point.y).roundToInt(),
                                                markerColor(pattern, marker),
                                            )
                                        }
                                }
                                val inside = candidates.size == 4 && candidates.all { point ->
                                    visible.contains(point.x, point.y)
                                }
                                lastFrame.put("allMarkersInsideVisibleImage", inside)
                                if (inside) probes = candidates
                            }
                        }
                    }
                }
                if (probes.size == 4) {
                    val screenshot = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                    try {
                        val pixels = JSONArray()
                        ready = probes.all { point ->
                            point.x in 0 until screenshot.width &&
                                point.y in 0 until screenshot.height
                        }
                        probes.forEach { point ->
                            val inside = point.x in 0 until screenshot.width && point.y in 0 until screenshot.height
                            val actual = if (inside) screenshot.getPixel(point.x, point.y) else null
                            pixels.put(
                                JSONObject().put("index", point.index).put("sourceX", markerX(point.index))
                                    .put("sourceY", markerY(point.index)).put("screenX", point.x)
                                    .put("screenY", point.y)
                                    .put("insideScreenshot", inside).put("expectedArgb", point.expectedArgb)
                                    .put("actualArgb", actual ?: JSONObject.NULL),
                            )
                            ready = ready && actual == point.expectedArgb
                        }
                        lastFrame.put("screenshotWidth", screenshot.width).put("screenshotHeight", screenshot.height)
                            .put("screenshotColorSpace", screenshot.colorSpace?.name ?: "absent")
                            .put("markerPixels", pixels).put("allFourMarkerPixelsExact", ready)
                    } finally {
                        screenshot.recycle()
                    }
                }
                if (observations.length() < 3) observations.put(lastFrame)
                ready
            }
            diagnostic.put("matched", true)
        } finally {
            diagnostic.put("attempts", attempts).put("lastFrame", lastFrame)
                .put("filesAfter", pageFileDiagnostics(page)).put("readerSettings", readerSettingsDiagnostics())
            if (pattern != null) {
                diagnostic.put("screenProbe", screenProbe(scenario, page))
                    .put("softwareHolderDrawProbe", softwareHolderDrawProbe(scenario, page))
            }
            try {
                emitOnlineReaderFlow("onlineSelectedPageRenderDiagnostic", diagnostic)
            } catch (error: Exception) {
                // Reporting must not replace the original pixel assertion/timeout failure.
                diagnostic.put("emissionFailureClass", error.javaClass.name)
            }
        }
    }

    /** Read only this synthetic page's exact cache authority. No paths, URLs or source text escape. */
    private fun pageFileDiagnostics(page: ReaderPage): JSONObject = diagnosticRead {
        val result = JSONObject().put("pageIndex", page.index).put("uriScheme", page.uri?.scheme ?: "absent")
        val online = page.chapter.pageLoader as? OnlineTranslatedPageLoader
        val stored = online?.resolvePage(page)
        result.put("exactPrivateAuthorityResolved", stored != null)
        if (stored != null) {
            result.put("storedOutput", imageBytesDiagnostics(stored.pageFile.openInputStream().use(::readBounded)))
            stored.chapterDir.findFile("source.bin")?.let {
                result.put("cachedSource", imageBytesDiagnostics(it.openInputStream().use(::readBounded)))
            }
        }
        page.displayStream?.let { result.put("displayStream", imageBytesDiagnostics(it().use(::readBounded))) }
        result
    }

    private fun imageBytesDiagnostics(bytes: ByteArray): JSONObject {
        val result = JSONObject().put("bytes", bytes.size).put("sha256", sha(bytes))
        val types = JSONArray()
        if (bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(PNG_SIGNATURE)) {
            var offset = 8
            while (offset + 12 <= bytes.size && types.length() < 32) {
                val length = ByteBuffer.wrap(bytes, offset, 4).int
                if (length < 0 || length > bytes.size - offset - 12) break
                types.put(bytes.copyOfRange(offset + 4, offset + 8).toString(Charsets.US_ASCII))
                offset += length + 12
            }
        }
        result.put("pngChunkTypes", types)
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        try {
            result.put("defaultDecode", decoded?.let(::bitmapDiagnostics) ?: JSONObject.NULL)
        } finally {
            decoded?.recycle()
        }
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        }
        val srgb = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        try {
            result.put("explicitSrgbDecode", srgb?.let(::bitmapDiagnostics) ?: JSONObject.NULL)
        } finally {
            srgb?.recycle()
        }
        return result
    }

    private fun bitmapDiagnostics(bitmap: Bitmap): JSONObject {
        val result = JSONObject().put("width", bitmap.width).put("height", bitmap.height)
            .put("config", bitmap.config?.name ?: "absent").put("density", bitmap.density)
            .put("colorSpace", bitmap.colorSpace?.name ?: "absent").put("hasAlpha", bitmap.hasAlpha())
            .put("recycled", bitmap.isRecycled)
        if (!bitmap.isRecycled && bitmap.config != Bitmap.Config.HARDWARE) {
            result.put("centerArgb", bitmap.getPixel(bitmap.width / 2, bitmap.height / 2))
                .put("cornerArgb", bitmap.getPixel(0, 0))
            if (bitmap.width == WIDTH && bitmap.height == HEIGHT) {
                result.put("markerArgb", JSONArray((0..3).map { bitmap.getPixel(markerX(it), markerY(it)) }))
            }
        }
        return result
    }

    private fun decoderBitmapDiagnostics(image: SubsamplingScaleImageView): JSONObject = diagnosticRead {
        val field = SubsamplingScaleImageView::class.java.getDeclaredField("bitmap").apply { isAccessible = true }
        val bitmap = field.get(image) as? Bitmap
        bitmap?.let(::bitmapDiagnostics) ?: JSONObject().put("present", false)
    }

    private fun readerSettingsDiagnostics(): JSONObject = diagnosticRead {
        val prefs = Injekt.get<ReaderPreferences>()
        val profile = TachiyomiImageDecoder.displayProfile
        JSONObject().put("imageScaleType", prefs.imageScaleType.get()).put("cropBorders", prefs.cropBorders.get())
            .put("colorFilter", prefs.colorFilter.get()).put("grayscale", prefs.grayscale.get())
            .put("invertedColors", prefs.invertedColors.get()).put("customBrightness", prefs.customBrightness.get())
            .put("nightReadMode", prefs.nightReadMode.get())
            .put("displayProfileConfigured", Injekt.get<BasePreferences>().displayProfile.get().isNotBlank())
            .put("decoderDisplayProfileBytes", profile?.size ?: 0)
            .put("decoderDisplayProfileSha256", profile?.let(::sha) ?: JSONObject.NULL)
    }

    private fun screenProbe(scenario: ActivityScenario<ReaderActivity>, page: ReaderPage): JSONObject = diagnosticRead {
        val bounds = Rect()
        var found = false
        scenario.onActivity {
            val holder = viewTree(it.window.decorView).filterIsInstance<PagerPageHolder>()
                .firstOrNull { item -> item.page === page && item.getGlobalVisibleRect(bounds) }
            if (holder != null) {
                val rootOrigin = IntArray(2)
                holder.rootView.getLocationOnScreen(rootOrigin)
                bounds.offset(rootOrigin[0], rootOrigin[1])
                found = true
            }
        }
        val result = JSONObject().put("targetBoundsFound", found)
        if (!found) return@diagnosticRead result
        val screenshot = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
        try {
            result.put("width", screenshot.width).put("height", screenshot.height)
                .put("colorSpace", screenshot.colorSpace?.name ?: "absent").put("centerX", bounds.centerX())
                .put("centerY", bounds.centerY())
            if (bounds.centerX() in 0 until screenshot.width && bounds.centerY() in 0 until screenshot.height) {
                result.put("centerArgb", screenshot.getPixel(bounds.centerX(), bounds.centerY()))
            }
        } finally {
            screenshot.recycle()
        }
        result
    }

    /** Retain the old software draw measurement as a diagnostic, never as the display oracle. */
    private fun softwareHolderDrawProbe(
        scenario: ActivityScenario<ReaderActivity>,
        page: ReaderPage,
    ): JSONObject = diagnosticRead {
        var result = JSONObject().put("targetHolderPresent", false)
        scenario.onActivity {
            val holder = viewTree(it.window.decorView).filterIsInstance<PagerPageHolder>()
                .firstOrNull { item -> item.page === page && item.isShown && item.width > 0 && item.height > 0 }
            if (holder != null) {
                val bitmap = Bitmap.createBitmap(holder.width, holder.height, Bitmap.Config.ARGB_8888)
                try {
                    val canvas = Canvas(bitmap)
                    holder.draw(canvas)
                    result = JSONObject().put("targetHolderPresent", true)
                        .put("canvasHardwareAccelerated", canvas.isHardwareAccelerated)
                        .put("centerArgb", bitmap.getPixel(bitmap.width / 2, bitmap.height / 2))
                        .put("colorSpace", bitmap.colorSpace?.name ?: "absent")
                } finally {
                    bitmap.recycle()
                }
            }
        }
        result
    }

    private fun viewGeometry(view: View): JSONObject {
        val visible = Rect()
        return JSONObject().put("width", view.width).put("height", view.height).put("shown", view.isShown)
            .put("attached", view.isAttachedToWindow).put("alpha", view.alpha.toDouble())
            .put("layerType", view.layerType).put("hardwareAccelerated", view.isHardwareAccelerated)
            .put("visible", view.getGlobalVisibleRect(visible))
            .put("visibleBounds", rectJson(visible))
    }

    private fun rectJson(rect: Rect) = JSONArray(listOf(rect.left, rect.top, rect.right, rect.bottom))

    private inline fun diagnosticRead(block: () -> JSONObject): JSONObject = try {
        block()
    } catch (error: Exception) {
        JSONObject().put("diagnosticFailureClass", error.javaClass.name)
    }

    private fun readBounded(input: InputStream): ByteArray {
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return bytes.toByteArray()
            check(bytes.size() + count <= 2 * 1024 * 1024) { "Neutral render diagnostic exceeded byte bound" }
            bytes.write(buffer, 0, count)
        }
    }

    private fun viewTree(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(viewTree(view.getChildAt(index)))
    }

    private fun stream(page: ReaderPage) = checkNotNull(page.displayStream).invoke().use { it.readBytes() }

    private fun waitFor(label: String, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 25_000
        while (!predicate()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Selected-page reader timed out: $label" }
            SystemClock.sleep(50)
        }
    }

    /** Blocks like JNI: cancellation alone cannot release the owned input/output lifetime. */
    private class StoredSelectedEngine(
        private val holdLatePartial: Boolean = false,
        private val holdResume: Boolean = false,
    ) : TranslationEngine {
        override val translationContext = TranslationContext("b".repeat(64))
        val calls = AtomicInteger()
        val resumes = AtomicInteger()
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val closed = AtomicBoolean()
        val failure = AtomicReference<Throwable?>()
        val blockedEntered = CountDownLatch(1)
        val releaseBlocked = CountDownLatch(1)
        val latePartialEntered = CountDownLatch(1)
        val releaseLatePartial = CountDownLatch(1)
        val latePartialResults = AtomicInteger()
        val resumeEntered = CountDownLatch(1)
        val releaseResume = CountDownLatch(1)
        val translatedRegionPreserved = AtomicBoolean()
        val inputPages = CopyOnWriteArrayList<Int>()
        val outputs = CopyOnWriteArrayList<Bitmap>()
        private val pageOneCalls = AtomicInteger()

        override suspend fun translatePage(page: Bitmap): PageResult = checked {
            calls.incrementAndGet()
            val index = (0..3).single { page.getPixel(0, 0) == originalColor(it) }
            inputPages += index
            if (index == 1 && pageOneCalls.incrementAndGet() == 1) {
                blockedEntered.countDown()
                withContext(NonCancellable) {
                    check(releaseBlocked.await(45, TimeUnit.SECONDS)) { "Stored scripted gate timed out" }
                }
            }
            if (holdLatePartial && index == 2) {
                latePartialEntered.countDown()
                withContext(NonCancellable) {
                    check(releaseLatePartial.await(45, TimeUnit.SECONDS)) { "Late partial scripted gate timed out" }
                }
                latePartialResults.incrementAndGet()
            }
            val partial = index == 1 || (holdLatePartial && index == 2)
            result(index, complete = !partial)
        }

        override suspend fun resumePage(original: Bitmap, analysis: PageAnalysis): PageResult = checked {
            assertEquals(1, resumes.incrementAndGet())
            assertEquals(originalColor(1), original.getPixel(0, 0))
            val previous = checkNotNull(analysis.progress)
            assertEquals(RegionState.TRANSLATED, previous.regions[0].state)
            assertEquals("중립", previous.regions[0].translatedText)
            assertEquals(RegionState.OCR_PENDING, previous.regions[1].state)
            translatedRegionPreserved.set(true)
            if (holdResume) {
                resumeEntered.countDown()
                withContext(NonCancellable) {
                    check(releaseResume.await(45, TimeUnit.SECONDS)) { "Resume status scripted gate timed out" }
                }
            }
            result(1, complete = true)
        }

        private suspend fun checked(block: suspend () -> PageResult): PageResult {
            val running = active.incrementAndGet()
            peak.updateAndGet { maxOf(it, running) }
            return try {
                check(!closed.get())
                block()
            } catch (error: Throwable) {
                if (error !is CancellationException) failure.compareAndSet(null, error)
                throw error
            } finally {
                active.decrementAndGet()
            }
        }

        private fun result(index: Int, complete: Boolean): PageResult {
            val progress = PageProgress(
                WIDTH,
                HEIGHT,
                (0..1).map { id ->
                    val pending = id == 1 && !complete
                    val top = if (id == 0) 20f else 140f
                    RegionProgress(
                        id, if (pending) RegionState.OCR_PENDING else RegionState.TRANSLATED,
                        listOf(
                            OcrLineProgress(
                                listOf(Pt(20f, top), Pt(180f, top), Pt(180f, top + 40f), Pt(20f, top + 40f)),
                                1f,
                                "h",
                                if (pending) "" else "neutral source $id",
                            ),
                        ),
                        "h", cx = 100f, cy = top + 20f, boxW = 160f, boxH = 40f,
                        translatedText = if (pending) {
                            ""
                        } else if (id == 0) {
                            "중립"
                        } else {
                            "다음"
                        },
                    )
                },
            )
            val output = fixtureBitmap(translatedColor(index), markerPattern(index, true)).also { outputs += it }
            val mask = fixtureBitmap(Color.BLACK).also { outputs += it }
            val analysis = PageAnalysis(mask, progress.toTextRegions(), progress)
            val stats = PageStats(2, 2, if (complete) 2 else 1, 0, 0, 0, 0, 0)
            return if (complete) {
                PageResult.Translated(
                    output,
                    stats,
                    analysis,
                )
            } else {
                PageResult.Partial(output, stats, analysis)
            }
        }

        override fun warmUp() = error("Scripted warm engine must not initialize native models")
        override fun close() {
            closed.set(true)
        }
    }

    private class SelectedPageEngine : TranslationEngine {
        override val translationContext = TranslationContext("a".repeat(64))
        val calls = AtomicInteger()
        val active = AtomicInteger()
        val peak = AtomicInteger()
        val closed = AtomicBoolean()
        val failure = AtomicReference<Throwable?>()
        val entered = List(10) { CountDownLatch(1) }
        val release = List(10) { CountDownLatch(if (it == 1 || it == 3) 1 else 0) }
        val inputPages = CopyOnWriteArrayList<Int>()
        val outputs = CopyOnWriteArrayList<Bitmap>()
        val resultDiagnostics = CopyOnWriteArrayList<JSONObject>()

        override suspend fun translatePage(page: Bitmap): PageResult {
            val index = calls.getAndIncrement()
            val running = active.incrementAndGet()
            peak.updateAndGet { maxOf(it, running) }
            try {
                check(!closed.get() && index < entered.size)
                val expected = listOf(0, 1, 1, 2, 3, 4, 4, 4, 4, 4)[index]
                assertEquals(originalColor(expected), page.getPixel(0, 0))
                (0..3).forEach { marker ->
                    assertEquals(
                        "Original marker $marker must identify selected source page $expected",
                        markerColor(markerPattern(expected, false), marker),
                        page.getPixel(markerX(marker), markerY(marker)),
                    )
                }
                inputPages += expected
                entered[index].countDown()
                check(release[index].await(45, TimeUnit.SECONDS)) { "Scripted inference gate timed out" }
                if (index in 5..8) {
                    if (index == 7 || index == 8) {
                        val failure = if (index == 8) {
                            ProcessingFailure(ProcessingStage.TRANSLATE, FailureKind.TIMEOUT)
                        } else {
                            null
                        }
                        resultDiagnostics += JSONObject().put("callIndex", index).put("pageIndex", expected)
                            .put("result", "FAILED").put("typedStage", failure?.stage?.name ?: JSONObject.NULL)
                            .put("typedKind", failure?.kind?.name ?: JSONObject.NULL)
                        return PageResult.Failed("Neutral scripted manual failure", failure)
                    }
                    val progress = if (index == 5) {
                        PageProgress(WIDTH, HEIGHT, emptyList(), noTextDetected = true)
                    } else {
                        PageProgress(
                            WIDTH,
                            HEIGHT,
                            listOf(
                                RegionProgress(
                                    0,
                                    RegionState.INTENTIONALLY_KEPT,
                                    listOf(
                                        OcrLineProgress(
                                            listOf(Pt(20f, 20f), Pt(180f, 20f), Pt(180f, 60f), Pt(20f, 60f)),
                                            1f,
                                            "h",
                                            "neutral kept source",
                                            intentionallyKept = true,
                                        ),
                                    ),
                                    "h",
                                ),
                            ),
                        )
                    }
                    resultDiagnostics += JSONObject().put("callIndex", index).put("pageIndex", expected)
                        .put("result", "SKIPPED").put("noTextDetected", progress.noTextDetected)
                    // Identical reason text to the no-text case intentionally cannot determine
                    // whether the engine kept a policy region or found no text.
                    return PageResult.Skipped(
                        "No text detected",
                        PageStats(progress.regions.size, progress.regions.size, 0, 0, 0, 0, 0, 0),
                        PageAnalysis(owned(Color.BLACK), progress.toTextRegions(), progress),
                    )
                }
                val progress = PageProgress(
                    WIDTH,
                    HEIGHT,
                    listOf(
                        RegionProgress(
                            0, RegionState.TRANSLATED,
                            listOf(
                                OcrLineProgress(
                                    listOf(Pt(20f, 20f), Pt(180f, 20f), Pt(180f, 60f), Pt(20f, 60f)),
                                    1f,
                                    "h",
                                    "neutral source",
                                ),
                            ),
                            "h", cx = 100f, cy = 40f, boxW = 160f, boxH = 40f, translatedText = "중립",
                        ),
                    ),
                )
                val output = owned(translatedColor(expected), markerPattern(expected, true))
                resultDiagnostics += JSONObject().put("callIndex", index).put("pageIndex", expected)
                    .put("sourceWidth", page.width).put("sourceHeight", page.height)
                    .put("sourceCenterArgb", page.getPixel(page.width / 2, page.height / 2))
                    .put("resultWidth", output.width).put("resultHeight", output.height)
                    .put("resultCenterArgb", output.getPixel(output.width / 2, output.height / 2))
                    .put("resultDensity", output.density).put("resultColorSpace", output.colorSpace?.name ?: "absent")
                    .put("sourceMarkerPattern", markerPattern(expected, false))
                    .put("resultMarkerPattern", markerPattern(expected, true))
                    .put("sourceMarkerArgb", JSONArray((0..3).map { page.getPixel(markerX(it), markerY(it)) }))
                    .put("resultMarkerArgb", JSONArray((0..3).map { output.getPixel(markerX(it), markerY(it)) }))
                return PageResult.Translated(
                    output,
                    PageStats(1, 1, 1, 0, 0, 0, 0, 0),
                    PageAnalysis(owned(Color.BLACK), progress.toTextRegions(), progress),
                )
            } catch (error: Throwable) {
                failure.compareAndSet(null, error)
                throw error
            } finally {
                active.decrementAndGet()
            }
        }

        private fun owned(color: Int, pattern: Int? = null) = fixtureBitmap(color, pattern).also { outputs += it }
        override fun warmUp() = error("Scripted warm engine must not initialize native models")
        override fun close() {
            check(active.get() == 0)
            closed.set(true)
        }
    }

    /** Preserve other audit cache entries byte-for-byte; remove only this source's exact identities. */
    private class CacheGuard(private val root: File) {
        private val before = hashes(root)
        private val beforeNames = root.listFiles().orEmpty().map { it.name }.toSet()
        private val identities = mutableSetOf<String>()

        init {
            // Leave enough headroom that the production cache never has to evict another fixture.
            val existingBytes = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            check(beforeNames.size <= 16 && existingBytes < 16L * 1024 * 1024) {
                "AUDIT_ONLINE_CACHE_REQUIRES_HEADROOM"
            }
        }

        fun own(manga: Manga, chapter: Chapter, pages: List<ReaderPage>) {
            pages.forEach { page ->
                identities += sha(
                    listOf(
                        "online-reader-v1",
                        manga.source.toString(),
                        manga.url,
                        chapter.url,
                        page.index.toString(),
                        page.url,
                    ).joinToString("") { "${it.length}:$it" }.toByteArray(),
                )
            }
        }

        fun close() {
            if (root.exists()) {
                check(root.canonicalFile == root && root.parentFile?.name == "cache")
                root.listFiles().orEmpty().filter { it.name !in beforeNames }.forEach { directory ->
                    check(directory.isDirectory && directory.canonicalFile.parentFile == root)
                    val metadata = File(directory, "origin.json")
                    val identity = JSONObject(metadata.readText()).getString("identity")
                    check(identity in identities) { "Refusing to remove an unowned online cache entry" }
                    val sourceSha = JSONObject(metadata.readText()).getString("sourceSha256")
                    check(directory.name == sha("online-page-v1\n$identity\n$sourceSha".toByteArray()))
                    directory.walkBottomUp().forEach { file ->
                        check(file.canonicalFile.toPath().startsWith(directory.toPath()))
                        check(file.delete())
                    }
                }
            }
            assertEquals("Existing online cache bytes must be preserved", before, hashes(root))
        }

        private fun hashes(directory: File): Map<String, String> = directory.walkTopDown().filter { it.isFile }
            .associate { it.relativeTo(directory).invariantSeparatorsPath to sha(it.readBytes()) }
    }

    private companion object {
        const val PAGE_COUNT = 1964
        const val WIDTH = 240
        const val HEIGHT = 320
        val PNG_SIGNATURE = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
        fun originalColor(page: Int) = Color.rgb(220 - page * 8, 230 - page * 5, 240 - page * 3)
        fun translatedColor(page: Int) = Color.rgb(80 + page * 20, 20, 160)
        fun markerPattern(page: Int, translated: Boolean) = (page + 1) or if (translated) 8 else 0
        fun markerColor(pattern: Int, marker: Int) = if (pattern and (1 shl marker) != 0) Color.WHITE else Color.BLACK
        fun markerX(marker: Int) = WIDTH * (if (marker and 1 == 0) 1 else 3) / 4
        fun markerY(marker: Int) = HEIGHT * (if (marker and 2 == 0) 1 else 3) / 4
        fun fixtureBitmap(color: Int, pattern: Int? = null): Bitmap {
            val bitmap = Bitmap.createBitmap(
                WIDTH,
                HEIGHT,
                Bitmap.Config.ARGB_8888,
                false,
                ColorSpace.get(ColorSpace.Named.SRGB),
            )
            bitmap.eraseColor(color)
            if (pattern != null) {
                val paint = Paint().apply { isAntiAlias = false }
                val canvas = Canvas(bitmap)
                (0..3).forEach { marker ->
                    paint.color = markerColor(pattern, marker)
                    val x = markerX(marker).toFloat()
                    val y = markerY(marker).toFloat()
                    canvas.drawRect(x - 12f, y - 12f, x + 12f, y + 12f, paint)
                }
            }
            return bitmap
        }
        fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        fun sample(page: Int): ByteArray {
            val bitmap = fixtureBitmap(originalColor(page), markerPattern(page, false))
            try {
                return ByteArrayOutputStream().use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                    it.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
        }
    }
}
