package mihon.translation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.view.children
import androidx.preference.PreferenceManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.cash.sqldelight.db.SqlDriver
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.hippo.unifile.UniFile
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.loader.DirectoryPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ChapterTransition
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.ui.reader.viewer.pager.L2RDoublePagerViewer
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagePair
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerDoublePageHolder
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerTransitionHolder
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerViewer
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerViewerAdapter
import eu.kanade.tachiyomi.ui.reader.viewer.pager.R2LDoublePagerViewer
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.Preference
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.source.local.LocalSource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/**
 * Focused double-page pager re-pair regressions using neutral synthetic local directories:
 * no native OCR, no HTTP, isolated audit package only.
 */
@RunWith(AndroidJUnit4::class)
class DoublePageWideRepairTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test
    fun rtlResumeFirstHalfWhenSecondIsWideStaysOnFirstPage(): Unit = runBlocking {
        requireDoublePageWideRepair()
        val specs = listOf(
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(210, 225, 240)),
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(210, 240, 220)),
            PageSpec(WIDE_W, WIDE_H, Color.rgb(245, 210, 210)),
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(240, 235, 200)),
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(225, 215, 240)),
        )
        fixture(
            name = "rtl-resume-first-second-wide",
            readingMode = ReadingMode.DOUBLE_PAGE_RTL,
            chapters = listOf(ChapterSpec("Chapter 1", 1.0, sourceOrder = 1L, pages = specs, lastPageRead = 1L)),
        ) { fixture, report ->
            val chapter = fixture.chapters.single()
            val repository = Injekt.get<ChapterRepository>()
            ActivityScenario.launch<ReaderActivity>(fixture.intent(chapter.id)).use { scenario ->
                waitForDoublePagePair(
                    scenario = scenario,
                    chapterId = chapter.id,
                    expectedFirstIndex = 1,
                    expectedSecondIndex = null,
                    expectedWidth = PORTRAIT_W,
                    expectedHeight = PORTRAIT_H,
                )
                scenario.onActivity { activity ->
                    val state = activity.viewModel.state.value
                    val viewer = state.viewer as R2LDoublePagerViewer
                    val adapter = viewer.pager.adapter as PagerViewerAdapter
                    val pages = checkNotNull(state.currentChapter?.pages)
                    val selected = adapter.items[viewer.pager.currentItem] as PagePair
                    val nextInRtl = adapter.items.getOrNull(viewer.pager.currentItem - 1) as? PagePair
                    assertSame("Resume on first half must keep page index 1", pages[1], selected.first)
                    assertEquals(null, selected.second)
                    assertEquals(2, state.currentPage)
                    assertEquals(1, state.currentChapter?.requestedPage)
                    assertEquals(PagePair(pages[2], null), nextInRtl)
                }
                withTimeout(10_000) {
                    while (repository.getChapterById(chapter.id)?.lastPageRead != 1L) delay(50)
                }
                scenario.onActivity { (it.viewModel.state.value.viewer as R2LDoublePagerViewer).moveToNext() }
                waitForDoublePagePair(
                    scenario = scenario,
                    chapterId = chapter.id,
                    expectedFirstIndex = 2,
                    expectedSecondIndex = null,
                    expectedWidth = WIDE_W,
                    expectedHeight = WIDE_H,
                )
                report.put("resumedFirstHalfPreserved", true).put("wideSecondSoloVerified", true)
            }
        }
    }

    @Test
    fun rtlResumeFirstHalfWhenFirstIsWideStaysOnWideFirstPage(): Unit = runBlocking {
        requireDoublePageWideRepair()
        val specs = listOf(
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(210, 225, 240)),
            PageSpec(WIDE_W, WIDE_H, Color.rgb(245, 210, 210)),
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(210, 240, 220)),
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(240, 235, 200)),
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(225, 215, 240)),
        )
        fixture(
            name = "rtl-resume-first-wide",
            readingMode = ReadingMode.DOUBLE_PAGE_RTL,
            chapters = listOf(ChapterSpec("Chapter 1", 1.0, sourceOrder = 1L, pages = specs, lastPageRead = 1L)),
        ) { fixture, report ->
            val chapter = fixture.chapters.single()
            val repository = Injekt.get<ChapterRepository>()
            ActivityScenario.launch<ReaderActivity>(fixture.intent(chapter.id)).use { scenario ->
                waitForDoublePagePair(
                    scenario = scenario,
                    chapterId = chapter.id,
                    expectedFirstIndex = 1,
                    expectedSecondIndex = null,
                    expectedWidth = WIDE_W,
                    expectedHeight = WIDE_H,
                )
                scenario.onActivity { activity ->
                    val state = activity.viewModel.state.value
                    val viewer = state.viewer as R2LDoublePagerViewer
                    val adapter = viewer.pager.adapter as PagerViewerAdapter
                    val pages = checkNotNull(state.currentChapter?.pages)
                    val selected = adapter.items[viewer.pager.currentItem] as PagePair
                    val nextInRtl = adapter.items.getOrNull(viewer.pager.currentItem - 1) as? PagePair
                    assertSame("Resume on wide first half must stay on wide page index 1", pages[1], selected.first)
                    assertEquals(null, selected.second)
                    assertEquals(2, state.currentPage)
                    assertEquals(1, state.currentChapter?.requestedPage)
                    assertEquals(PagePair(pages[2], pages[3]), nextInRtl)
                }
                withTimeout(10_000) {
                    while (repository.getChapterById(chapter.id)?.lastPageRead != 1L) delay(50)
                }
                report.put("resumedWideFirstPreserved", true)
            }
        }
    }

    @Test
    fun rtlResumeSecondHalfWhenFirstIsWideStaysOnSecondPage(): Unit = runBlocking {
        requireDoublePageWideRepair()
        val specs = listOf(
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(210, 225, 240)),
            PageSpec(WIDE_W, WIDE_H, Color.rgb(245, 210, 210)),
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(210, 240, 220)),
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(240, 235, 200)),
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(225, 215, 240)),
        )
        fixture(
            name = "rtl-resume-second-first-wide",
            readingMode = ReadingMode.DOUBLE_PAGE_RTL,
            chapters = listOf(ChapterSpec("Chapter 1", 1.0, sourceOrder = 1L, pages = specs, lastPageRead = 2L)),
        ) { fixture, report ->
            val chapter = fixture.chapters.single()
            ActivityScenario.launch<ReaderActivity>(fixture.intent(chapter.id)).use { scenario ->
                waitForDoublePagePair(
                    scenario = scenario,
                    chapterId = chapter.id,
                    expectedFirstIndex = 2,
                    expectedSecondIndex = 3,
                    expectedWidth = PORTRAIT_W * 2,
                    expectedHeight = PORTRAIT_H,
                )
                scenario.onActivity { activity ->
                    val state = activity.viewModel.state.value
                    val viewer = state.viewer as R2LDoublePagerViewer
                    val adapter = viewer.pager.adapter as PagerViewerAdapter
                    val pages = checkNotNull(state.currentChapter?.pages)
                    val selected = adapter.items[viewer.pager.currentItem] as PagePair
                    val prevInRtl = adapter.items.getOrNull(viewer.pager.currentItem + 1) as? PagePair
                    assertEquals(
                        "Resume on requested second half (index 2) must stay with index 2 instead of wide index 1",
                        PagePair(pages[2], pages[3]),
                        selected,
                    )
                    assertEquals(PagePair(pages[1], null), prevInRtl)
                }
                report.put("resumedSecondHalfPreserved", true)
            }
        }
    }

    @Test
    fun ltrResumeFirstHalfWhenSecondIsWideStaysOnFirstPage(): Unit = runBlocking {
        requireDoublePageWideRepair()
        val specs = listOf(
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(210, 225, 240)),
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(210, 240, 220)),
            PageSpec(WIDE_W, WIDE_H, Color.rgb(245, 210, 210)),
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(240, 235, 200)),
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(225, 215, 240)),
        )
        fixture(
            name = "ltr-resume-first-second-wide",
            readingMode = ReadingMode.DOUBLE_PAGE_LTR,
            chapters = listOf(ChapterSpec("Chapter 1", 1.0, sourceOrder = 1L, pages = specs, lastPageRead = 1L)),
        ) { fixture, report ->
            val chapter = fixture.chapters.single()
            val repository = Injekt.get<ChapterRepository>()
            ActivityScenario.launch<ReaderActivity>(fixture.intent(chapter.id)).use { scenario ->
                waitForDoublePagePair(
                    scenario = scenario,
                    chapterId = chapter.id,
                    expectedFirstIndex = 1,
                    expectedSecondIndex = null,
                    expectedWidth = PORTRAIT_W,
                    expectedHeight = PORTRAIT_H,
                )
                scenario.onActivity { activity ->
                    val state = activity.viewModel.state.value
                    val viewer = state.viewer as L2RDoublePagerViewer
                    val adapter = viewer.pager.adapter as PagerViewerAdapter
                    val pages = checkNotNull(state.currentChapter?.pages)
                    val selected = adapter.items[viewer.pager.currentItem] as PagePair
                    val nextInLtr = adapter.items.getOrNull(viewer.pager.currentItem + 1) as? PagePair
                    assertSame(pages[1], selected.first)
                    assertEquals(null, selected.second)
                    assertEquals(2, state.currentPage)
                    assertEquals(PagePair(pages[2], null), nextInLtr)
                }
                withTimeout(10_000) {
                    while (repository.getChapterById(chapter.id)?.lastPageRead != 1L) delay(50)
                }
                report.put("ltrResumedFirstHalfPreserved", true)
            }
        }
    }

    @Test
    fun rtlPreloadedPrevChapterWidePagePreservesPrevTransition(): Unit = runBlocking {
        requireDoublePageWideRepair()
        val prevSpecs = listOf(
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(210, 225, 240)),
            PageSpec(WIDE_W, WIDE_H, Color.rgb(245, 210, 210)),
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(210, 240, 220)),
        )
        val currSpecs = List(4) { PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(220, 230 - it * 10, 240)) }
        fixture(
            name = "rtl-preloaded-prev-transition",
            readingMode = ReadingMode.DOUBLE_PAGE_RTL,
            alwaysShowChapterTransition = false,
            chapters = listOf(
                ChapterSpec("Chapter 1", 1.0, sourceOrder = 2L, pages = prevSpecs),
                ChapterSpec("Chapter 2", 2.0, sourceOrder = 1L, pages = currSpecs),
            ),
        ) { fixture, report ->
            val prevChapterRecord = fixture.chapters[0]
            val currChapterRecord = fixture.chapters[1]
            ActivityScenario.launch<ReaderActivity>(fixture.intent(currChapterRecord.id)).use { scenario ->
                waitForDoublePagePair(
                    scenario = scenario,
                    chapterId = currChapterRecord.id,
                    expectedFirstIndex = 0,
                    expectedSecondIndex = null,
                    expectedWidth = PORTRAIT_W,
                    expectedHeight = PORTRAIT_H,
                )
                scenario.onActivity { (it.viewModel.state.value.viewer as R2LDoublePagerViewer).moveToPrevious() }
                waitFor("preloaded previous chapter wide page re-paired while staying on ChapterTransition.Prev") {
                    var settled = false
                    scenario.onActivity { activity ->
                        val state = activity.viewModel.state.value
                        val viewer = state.viewer as? R2LDoublePagerViewer ?: return@onActivity
                        val adapter = viewer.pager.adapter as? PagerViewerAdapter ?: return@onActivity
                        val viewerChapters = state.viewerChapters ?: return@onActivity
                        val prev = viewerChapters.prevChapter ?: return@onActivity
                        val prevPages = prev.pages ?: return@onActivity
                        if (prev.chapter.id != prevChapterRecord.id || prevPages.size != 3) return@onActivity
                        val repairedPrev = PagePair(prevPages[1], null) in adapter.items &&
                            PagePair(prevPages[2], null) in adapter.items
                        val selected = adapter.items.getOrNull(viewer.pager.currentItem)
                        val transition = selected as? ChapterTransition.Prev
                        settled = repairedPrev &&
                            state.currentChapter?.chapter?.id == currChapterRecord.id &&
                            transition != null &&
                            transition.from === viewerChapters.currChapter &&
                            transition.to === prev &&
                            isTransitionVisibleInViewport(viewer, transition)
                    }
                    settled
                }
                scenario.onActivity { (it.viewModel.state.value.viewer as R2LDoublePagerViewer).moveToPrevious() }
                waitForDoublePagePair(
                    scenario = scenario,
                    chapterId = prevChapterRecord.id,
                    expectedFirstIndex = 2,
                    expectedSecondIndex = null,
                    expectedWidth = PORTRAIT_W,
                    expectedHeight = PORTRAIT_H,
                )
                scenario.onActivity { (it.viewModel.state.value.viewer as R2LDoublePagerViewer).moveToPrevious() }
                waitForDoublePagePair(
                    scenario = scenario,
                    chapterId = prevChapterRecord.id,
                    expectedFirstIndex = 1,
                    expectedSecondIndex = null,
                    expectedWidth = WIDE_W,
                    expectedHeight = WIDE_H,
                )
                report.put("prevTransitionPreservedAcrossPreloadedWideRepair", true)
                    .put("prevChapterSoloPagesSteppedInOrder", true)
            }
        }
    }

    @Test
    fun rtlSingleChapterPrevTransitionIdentitySurvivesWideRepair(): Unit = runBlocking {
        requireDoublePageWideRepair()
        val specs = listOf(
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(210, 225, 240)),
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(210, 240, 220)),
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(240, 235, 200)),
            PageSpec(WIDE_W, WIDE_H, Color.rgb(245, 210, 210)),
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(225, 215, 240)),
        )
        fixture(
            name = "rtl-single-chapter-prev-identity",
            readingMode = ReadingMode.DOUBLE_PAGE_RTL,
            chapters = listOf(ChapterSpec("Chapter 1", 1.0, sourceOrder = 1L, pages = specs)),
        ) { fixture, report ->
            val chapter = fixture.chapters.single()
            ActivityScenario.launch<ReaderActivity>(fixture.intent(chapter.id)).use { scenario ->
                waitForDoublePagePair(
                    scenario = scenario,
                    chapterId = chapter.id,
                    expectedFirstIndex = 0,
                    expectedSecondIndex = null,
                    expectedWidth = PORTRAIT_W,
                    expectedHeight = PORTRAIT_H,
                )
                scenario.onActivity { (it.viewModel.state.value.viewer as R2LDoublePagerViewer).moveToPrevious() }
                waitFor("single-chapter ChapterTransition.Prev visible at last RTL index") {
                    var onPrev = false
                    scenario.onActivity { activity ->
                        val viewer = activity.viewModel.state.value.viewer as? R2LDoublePagerViewer ?: return@onActivity
                        val adapter = viewer.pager.adapter as? PagerViewerAdapter ?: return@onActivity
                        val selected = adapter.items.getOrNull(viewer.pager.currentItem) as? ChapterTransition.Prev
                        onPrev = selected != null &&
                            selected.to == null &&
                            viewer.pager.currentItem == adapter.items.lastIndex &&
                            adapter.items.firstOrNull() is ChapterTransition.Next &&
                            isTransitionVisibleInViewport(viewer, selected)
                    }
                    onPrev
                }
                var triggered = false
                scenario.onActivity { activity ->
                    val state = activity.viewModel.state.value
                    val viewer = state.viewer as R2LDoublePagerViewer
                    val widePage = checkNotNull(state.currentChapter?.pages)[3]
                    triggered = viewer.onFullPagesDetected(listOf(widePage))
                }
                assertTrue("Late wide-page detection must schedule a re-pair", triggered)
                waitFor("wide page re-paired while ChapterTransition.Prev identity remains selected") {
                    var preserved = false
                    scenario.onActivity { activity ->
                        val state = activity.viewModel.state.value
                        val viewer = state.viewer as? R2LDoublePagerViewer ?: return@onActivity
                        val adapter = viewer.pager.adapter as? PagerViewerAdapter ?: return@onActivity
                        val pages = state.currentChapter?.pages ?: return@onActivity
                        val selected = adapter.items.getOrNull(viewer.pager.currentItem)
                        preserved = PagePair(pages[3], null) in adapter.items &&
                            viewer.pager.currentItem == adapter.items.lastIndex &&
                            selected is ChapterTransition.Prev &&
                            selected.to == null &&
                            isTransitionVisibleInViewport(viewer, selected)
                    }
                    preserved
                }
                scenario.onActivity { activity ->
                    val state = activity.viewModel.state.value
                    val viewer = state.viewer as R2LDoublePagerViewer
                    viewer.setChapters(checkNotNull(state.viewerChapters))
                    val adapter = viewer.pager.adapter as PagerViewerAdapter
                    val selected = adapter.items.getOrNull(viewer.pager.currentItem)
                    assertEquals(
                        "Same-chapter rebind must keep Prev transition at last RTL index instead of Next at 0",
                        adapter.items.lastIndex,
                        viewer.pager.currentItem,
                    )
                    assertTrue(
                        "Selected transition after rebind must remain Prev, got $selected",
                        selected is ChapterTransition.Prev && selected.to == null,
                    )
                }
                report.put("singleChapterPrevTransitionIdentityPreserved", true)
            }
        }
    }

    @Test
    fun doublePageHolderFallbackAndAbandonedBitmapLifecycle(): Unit = runBlocking {
        requireDoublePageWideRepair()
        val specs = listOf(
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(210, 225, 240)),
            PageSpec(WIDE_W, WIDE_H, Color.rgb(245, 210, 210)),
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(210, 240, 220)),
            PageSpec(PORTRAIT_W, PORTRAIT_H, Color.rgb(240, 235, 200)),
        )
        fixture(
            name = "fallback-and-abandoned-bitmap",
            readingMode = ReadingMode.DOUBLE_PAGE_RTL,
            chapters = listOf(ChapterSpec("Chapter 1", 1.0, sourceOrder = 1L, pages = specs)),
        ) { fixture, report ->
            val chapter = fixture.chapters.single()
            ActivityScenario.launch<ReaderActivity>(fixture.intent(chapter.id)).use { scenario ->
                waitFor("offscreen wide page detected and re-paired from cover") {
                    var ready = false
                    scenario.onActivity { activity ->
                        val state = activity.viewModel.state.value
                        val viewer = state.viewer as? R2LDoublePagerViewer ?: return@onActivity
                        val adapter = viewer.pager.adapter as? PagerViewerAdapter ?: return@onActivity
                        val pages = state.currentChapter?.pages ?: return@onActivity
                        if (pages.size != 4 || pages.any { it.status != Page.State.Ready }) return@onActivity
                        val selected = adapter.items.getOrNull(viewer.pager.currentItem) as? PagePair
                        ready = selected == PagePair(pages[0], null) &&
                            PagePair(pages[1], null) in adapter.items &&
                            PagePair(pages[2], pages[3]) in adapter.items &&
                            visibleDoublePageImage(viewer, selected)?.let {
                                it.isReady && it.isImageLoaded && it.sWidth == PORTRAIT_W && it.sHeight == PORTRAIT_H
                            } == true
                    }
                    ready
                }

                // Part 1: When onFullPagesDetected returns false (pages[1] already marked full),
                // fallback display still works and recycling frees the merged bitmap.
                lateinit var fallbackContainer: FrameLayout
                lateinit var fallbackHolder: PagerDoublePageHolder
                var fallbackBitmap: Bitmap? = null
                scenario.onActivity { activity ->
                    val state = activity.viewModel.state.value
                    val viewer = state.viewer as R2LDoublePagerViewer
                    val pages = checkNotNull(state.currentChapter?.pages)
                    fallbackContainer = FrameLayout(activity)
                    fallbackHolder = PagerDoublePageHolder(activity, viewer, PagePair(pages[1], pages[2]))
                    fallbackContainer.addView(
                        fallbackHolder,
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )
                    (activity.window.decorView as ViewGroup).addView(
                        fallbackContainer,
                        ViewGroup.LayoutParams(400, 400),
                    )
                }
                try {
                    waitFor("fallback double-page holder displays merged bitmap when already marked full") {
                        var loaded = false
                        scenario.onActivity {
                            val image = fallbackHolder.children.filterIsInstance<SubsamplingScaleImageView>()
                                .singleOrNull()
                            val bitmap = image?.let(::ssivBitmap)
                            if (image?.isReady == true && image.isImageLoaded && bitmap != null && !bitmap.isRecycled) {
                                fallbackBitmap = bitmap
                                loaded = true
                            }
                        }
                        loaded
                    }
                    val displayedFallback = checkNotNull(fallbackBitmap)
                    assertFalse(displayedFallback.isRecycled)
                    scenario.onActivity { activity ->
                        fallbackHolder.recycle()
                        (activity.window.decorView as ViewGroup).removeView(fallbackContainer)
                    }
                    assertTrue("Recycling fallback holder must recycle merged bitmap", displayedFallback.isRecycled)
                } finally {
                    scenario.onActivity { activity ->
                        fallbackHolder.recycle()
                        (activity.window.decorView as ViewGroup).removeView(fallbackContainer)
                    }
                }

                // The adapter can retire a holder before the view ever attaches.
                lateinit var abandonedHolder: PagerDoublePageHolder
                lateinit var abandonedJob: Job
                val loadJobField = PagerDoublePageHolder::class.java.getDeclaredField("loadJob").apply {
                    isAccessible = true
                }
                scenario.onActivity { activity ->
                    val state = activity.viewModel.state.value
                    val viewer = state.viewer as R2LDoublePagerViewer
                    val pages = checkNotNull(state.currentChapter?.pages)
                    abandonedHolder = PagerDoublePageHolder(activity, viewer, PagePair(pages[1], pages[2]))
                    abandonedJob = checkNotNull(loadJobField.get(abandonedHolder) as? Job)
                    assertFalse(abandonedHolder.isAttachedToWindow)
                    checkNotNull(viewer.pager.adapter).destroyItem(FrameLayout(activity), 0, abandonedHolder)
                }
                waitFor("abandoned double-page loadJob finishes cancellation") {
                    abandonedJob.isCompleted
                }
                assertTrue(abandonedJob.isCancelled)
                scenario.onActivity {
                    val attachedBitmaps = abandonedHolder.children.filterIsInstance<SubsamplingScaleImageView>()
                        .mapNotNull(::ssivBitmap)
                    assertTrue("Retired holder retains a live image", attachedBitmaps.none { !it.isRecycled })
                }
                report.put("fallbackDisplayedAndRecycled", true).put("abandonedHolderHasNoAttachedLiveBitmap", true)
            }
        }
    }

    private suspend fun waitForDoublePagePair(
        scenario: ActivityScenario<ReaderActivity>,
        chapterId: Long,
        expectedFirstIndex: Int,
        expectedSecondIndex: Int?,
        expectedWidth: Int,
        expectedHeight: Int,
    ) {
        waitFor(
            "double-page pair ($expectedFirstIndex,$expectedSecondIndex) decoded ${expectedWidth}x$expectedHeight",
        ) {
            var matched = false
            scenario.onActivity { activity ->
                val state = activity.viewModel.state.value
                val viewer = state.viewer as? PagerViewer ?: return@onActivity
                val adapter = viewer.pager.adapter as? PagerViewerAdapter ?: return@onActivity
                val chapter = state.viewerChapters?.currChapter ?: return@onActivity
                if (chapter.chapter.id != chapterId || chapter.pageLoader !is DirectoryPageLoader) return@onActivity
                val pages = chapter.pages ?: return@onActivity
                if (pages.any { it.status != Page.State.Ready }) return@onActivity
                val expectedPair = PagePair(
                    pages.getOrNull(expectedFirstIndex) ?: return@onActivity,
                    expectedSecondIndex?.let { pages.getOrNull(it) ?: return@onActivity },
                )
                val selected = adapter.items.getOrNull(viewer.pager.currentItem) as? PagePair ?: return@onActivity
                if (selected != expectedPair) return@onActivity
                val image = visibleDoublePageImage(viewer, selected) ?: return@onActivity
                val viewport = Rect()
                val bounds = Rect()
                matched = image.isReady &&
                    image.isImageLoaded &&
                    image.sWidth == expectedWidth &&
                    image.sHeight == expectedHeight &&
                    viewer.pager.getGlobalVisibleRect(viewport) &&
                    image.getGlobalVisibleRect(bounds) &&
                    bounds == viewport
            }
            matched
        }
    }

    private fun visibleDoublePageImage(viewer: PagerViewer, pair: PagePair): SubsamplingScaleImageView? =
        viewer.pager.children.filterIsInstance<PagerDoublePageHolder>()
            .firstOrNull { it.pair == pair }
            ?.children?.filterIsInstance<SubsamplingScaleImageView>()?.singleOrNull()

    private fun isTransitionVisibleInViewport(viewer: PagerViewer, transition: ChapterTransition): Boolean {
        val viewport = Rect()
        if (!viewer.pager.getGlobalVisibleRect(viewport)) return false
        return viewer.pager.children.filterIsInstance<PagerTransitionHolder>().any { holder ->
            val bounds = Rect()
            holder.transition.javaClass == transition.javaClass &&
                holder.transition.from == transition.from &&
                holder.transition.to == transition.to &&
                holder.getGlobalVisibleRect(bounds) &&
                bounds == viewport
        }
    }

    private fun ssivBitmap(image: SubsamplingScaleImageView): Bitmap? =
        SubsamplingScaleImageView::class.java.getDeclaredField("bitmap").apply { isAccessible = true }.get(image)
            as? Bitmap

    private fun requireDoublePageWideRepair() {
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(InstrumentationRegistry.getArguments().getString("doublePageWideRepair") == "true") {
            "DOUBLE_PAGE_WIDE_REPAIR_EXPLICIT_OPT_IN_REQUIRED"
        }
    }

    private suspend fun fixture(
        name: String,
        readingMode: ReadingMode,
        alwaysShowChapterTransition: Boolean = true,
        chapters: List<ChapterSpec>,
        action: suspend (Fixture, JSONObject) -> Unit,
    ) {
        val report = JSONObject()
            .put("case", name)
            .put("readingMode", readingMode.name)
            .put("passed", false)
            .put("actualReaderActivity", true)
            .put("nativeOcr", false)
            .put("http", false)
        val id = UUID.randomUUID().toString()
        val root = File(context.filesDir, "double-page-wide-$id")
        val title = "DoublePage fixture $id"
        val settings = LimitedSettings(context)
        val mangas = Injekt.get<MangaRepository>()
        val chapterRepo = Injekt.get<ChapterRepository>()
        val manager = Injekt.get<TranslationManager>()
        val storage = Injekt.get<StorageManager>()
        val storageBase = StorageManager::class.java.getDeclaredField("baseDir").apply { isAccessible = true }
        val originalBase = storageBase.get(storage)
        var ownedBase: UniFile? = null
        var mangaId: Long? = null
        val createdChapterIds = mutableListOf<Long>()
        var failure: Throwable? = null
        val cleanupFailures = mutableListOf<Throwable>()
        try {
            withTimeout(120_000) {
                assertIdle()
                val sources = Injekt.get<SourceManager>()
                withTimeout(20_000) { sources.isInitialized.first { it } }
                assertTrue(sources.get(LocalSource.ID) is LocalSource)
                check(root.mkdirs())
                configure(settings, alwaysShowChapterTransition)
                val privateBase = checkNotNull(UniFile.fromFile(root))
                instrumentation.runOnMainSync { storageBase.set(storage, privateBase) }
                ownedBase = privateBase
                assertSame(privateBase, storageBase.get(storage))

                val mangaRoot = File(root, "local/$title")
                chapters.forEach { spec ->
                    val dir = File(mangaRoot, spec.name)
                    check(dir.mkdirs())
                    spec.pages.forEachIndexed { index, pageSpec ->
                        val file = File(dir, "%03d.png".format(index + 1))
                        file.writeBytes(syntheticPng(spec.name, index + 1, pageSpec))
                    }
                }
                val baseline = fileSnapshot(mangaRoot)
                report.put("baselineFileCount", baseline.size)
                    .put("baselineTreeSha256", snapshotDigest(baseline))

                val manga = withContext(NonCancellable) {
                    mangas.insertNetworkManga(
                        listOf(
                            Manga.create().copy(
                                source = LocalSource.ID,
                                url = title,
                                title = title,
                                initialized = true,
                            ),
                        ),
                    ).single().also { mangaId = it.id }
                }
                val viewerFlags = readingMode.flagValue or ReaderOrientation.LOCKED_PORTRAIT.flagValue
                assertTrue(mangas.update(MangaUpdate(manga.id, viewerFlags = viewerFlags.toLong())))

                val inserted = withContext(NonCancellable) {
                    chapterRepo.addAll(
                        chapters.map { spec ->
                            Chapter.create().copy(
                                mangaId = manga.id,
                                url = "$title/${spec.name}",
                                name = spec.name,
                                chapterNumber = spec.chapterNumber,
                                sourceOrder = spec.sourceOrder,
                                lastPageRead = spec.lastPageRead,
                            )
                        },
                    ).also { rows -> createdChapterIds += rows.map { it.id } }
                }
                val byName = inserted.associateBy { it.name }
                val ordered = chapters.map { checkNotNull(byName[it.name]) }
                val fixture = Fixture(manga.id, ordered, mangaRoot, baseline)
                action(fixture, report)
                assertFilesUnchanged(fixture)
                assertIdle()
                report.put("fixtureFilesUnchanged", true)
            }
        } catch (caught: Throwable) {
            failure = caught
        } finally {
            withContext(NonCancellable) {
                suspend fun cleanup(label: String, block: suspend () -> Unit) {
                    try {
                        withTimeout(15_000) { block() }
                        report.put(label, true)
                    } catch (caught: Throwable) {
                        cleanupFailures += AssertionError(label, caught)
                        report.put(label, false)
                    }
                }
                cleanup("fixtureWorkStopped") {
                    createdChapterIds.forEach { id ->
                        if (manager.isPendingTranslate(id)) manager.cancelPendingTranslation(id)
                    }
                    waitFor("idle after fixture", 10_000) { TranslationBusy.active.value == 0 }
                    assertIdle()
                }
                cleanup("fixtureChaptersRemoved") {
                    if (createdChapterIds.isNotEmpty()) {
                        createdChapterIds.forEach { id ->
                            assertEquals(mangaId, chapterRepo.getChapterById(id)?.mangaId)
                        }
                        chapterRepo.removeChaptersWithIds(createdChapterIds)
                        createdChapterIds.forEach { id -> assertEquals(null, chapterRepo.getChapterById(id)) }
                    }
                }
                cleanup("fixtureMangaRemoved") {
                    mangaId?.let { id ->
                        val created = mangas.getMangaById(id)
                        assertEquals(LocalSource.ID, created.source)
                        assertEquals(title, created.url)
                        val driver = Injekt.get<SqlDriver>()
                        val removed = driver.execute(
                            null,
                            "DELETE FROM mangas WHERE _id = ? AND source = ? AND url = ?",
                            3,
                        ) {
                            bindLong(0, id)
                            bindLong(1, LocalSource.ID)
                            bindString(2, title)
                        }.await()
                        assertEquals(1L, removed)
                        driver.notifyListeners("mangas", "chapters", "history")
                    }
                }
                cleanup("settingsRestoredIncludingPresence") { settings.restoreAndVerify() }
                cleanup("effectiveStorageRestored") {
                    ownedBase?.let { temporaryBase ->
                        var observedBase: Any? = null
                        instrumentation.runOnMainSync {
                            observedBase = storageBase.get(storage)
                            if (observedBase === temporaryBase) storageBase.set(storage, originalBase)
                        }
                        assertSame(temporaryBase, observedBase)
                    }
                    assertSame(originalBase, storageBase.get(storage))
                }
                cleanup("fixtureFilesRemoved") {
                    assertEquals(context.filesDir.canonicalFile, root.canonicalFile.parentFile)
                    assertTrue(!root.exists() || root.deleteRecursively())
                    assertFalse(root.exists())
                }
                report.put("cleanupFailureCount", cleanupFailures.size)
                    .put("passed", failure == null && cleanupFailures.isEmpty())
                failure?.let { report.put("failureType", it.javaClass.simpleName) }
                emitOnlineReaderFlow("doublePageWideRepairEvidence", report)
            }
        }
        failure?.let { caught ->
            cleanupFailures.forEach(caught::addSuppressed)
            throw caught
        }
        if (cleanupFailures.isNotEmpty()) {
            throw AssertionError("Double-page fixture cleanup failed").apply {
                cleanupFailures.forEach(::addSuppressed)
            }
        }
    }

    private fun configure(settings: LimitedSettings, alwaysShowChapterTransition: Boolean) {
        val reader = Injekt.get<ReaderPreferences>()
        val translation = Injekt.get<TranslationPreferences>()
        val base = Injekt.get<BasePreferences>()
        settings.set(base.shownOnboardingFlow, true)
        settings.set(base.incognitoMode, false)
        settings.set(base.downloadedOnly, false)
        settings.set(translation.translationMasterEnabled, false)
        settings.set(translation.translationEnabled, false)
        settings.set(translation.liveTranslate, false)
        settings.set(translation.nightReadEnabled, false)
        settings.set(reader.nightReadMode, false)
        settings.set(reader.defaultOrientationType, ReaderOrientation.LOCKED_PORTRAIT.flagValue)
        settings.set(reader.pageTransitions, false)
        settings.set(reader.alwaysShowChapterTransition, alwaysShowChapterTransition)
        settings.set(reader.navigateToPan, false)
        settings.set(reader.landscapeZoom, false)
        settings.set(reader.dualPageSplitPaged, false)
        settings.set(reader.dualPageRotateToFit, false)
        settings.set(reader.cropBorders, false)
        settings.set(reader.imageScaleType, 1)
        settings.set(reader.doublePageFillMode, 0)
        settings.set(reader.doublePageAlign, 0)
        settings.set(reader.showNavigationOverlayNewUser, false)
        settings.set(reader.showNavigationOverlayOnStart, false)
    }

    private fun assertIdle() {
        assertTrue("Translation queue must be empty", Injekt.get<TranslationManager>().queueState.value.isEmpty())
        assertTrue("Download queue must be empty", Injekt.get<DownloadManager>().queueState.value.isEmpty())
        assertEquals("Translation work must be idle", 0, TranslationBusy.active.value)
    }

    private fun assertFilesUnchanged(fixture: Fixture) {
        val after = fileSnapshot(fixture.mangaRoot)
        assertEquals("Fixture files changed", fixture.baseline.keys, after.keys)
        fixture.baseline.forEach { (name, bytes) -> assertArrayEquals("Fixture changed $name", bytes, after[name]) }
    }

    private fun fileSnapshot(directory: File) = directory.walkTopDown().filter { it.isFile }.associate {
        it.relativeTo(directory).invariantSeparatorsPath to it.readBytes()
    }

    private fun snapshotDigest(snapshot: Map<String, ByteArray>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        snapshot.toSortedMap().forEach { (name, bytes) ->
            digest.update(name.toByteArray())
            digest.update(0.toByte())
            digest.update(MessageDigest.getInstance("SHA-256").digest(bytes))
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun syntheticPng(label: String, pageNumber: Int, spec: PageSpec): ByteArray {
        val bitmap = Bitmap.createBitmap(spec.width, spec.height, Bitmap.Config.ARGB_8888)
        try {
            Canvas(bitmap).apply {
                drawColor(spec.color)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 72f
                }
                drawText("$label #$pageNumber", 60f, 220f, paint)
                drawRect(60f, 320f, (spec.width - 60).toFloat(), 480f, paint)
            }
            return ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private suspend fun waitFor(label: String, timeout: Long = 20_000, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (!predicate()) {
            currentCoroutineContext().ensureActive()
            check(SystemClock.elapsedRealtime() < deadline) { "DoublePageWideRepairTest timed out: $label" }
            delay(50)
        }
    }

    private data class PageSpec(val width: Int, val height: Int, val color: Int)

    private data class ChapterSpec(
        val name: String,
        val chapterNumber: Double,
        val sourceOrder: Long,
        val pages: List<PageSpec>,
        val lastPageRead: Long = 0L,
    )

    private data class Fixture(
        val mangaId: Long,
        val chapters: List<Chapter>,
        val mangaRoot: File,
        val baseline: Map<String, ByteArray>,
    ) {
        fun intent(chapterId: Long) = ReaderActivity.newIntent(
            InstrumentationRegistry.getInstrumentation().targetContext,
            mangaId,
            chapterId,
        )
    }

    private class LimitedSettings(private val context: Context) {
        private val restores = linkedMapOf<String, () -> Unit>()
        private val verifies = mutableListOf<() -> Unit>()

        fun <T> set(preference: Preference<T>, value: T) {
            if (preference.key() !in restores) {
                val existed = preference.isSet()
                val previous = preference.get()
                restores[preference.key()] = { if (existed) preference.set(previous) else preference.delete() }
                verifies += { check(preference.isSet() == existed && preference.get() == previous) }
            }
            preference.set(value)
        }

        fun restoreAndVerify() {
            val failures = mutableListOf<Throwable>()
            restores.values.toList().asReversed().forEach { restore ->
                try {
                    restore()
                } catch (_: Throwable) {
                    failures += AssertionError("A touched reader preference could not be restored")
                }
            }
            check(PreferenceManager.getDefaultSharedPreferences(context).edit().commit())
            verifies.forEach { verify ->
                try {
                    verify()
                } catch (_: Throwable) {
                    failures += AssertionError("A touched reader preference value or presence differs")
                }
            }
            if (failures.isNotEmpty()) {
                throw AssertionError("Double-page preference cleanup failed").apply {
                    failures.forEach(::addSuppressed)
                }
            }
        }
    }

    private companion object {
        const val PORTRAIT_W = 600
        const val PORTRAIT_H = 900
        const val WIDE_W = 1200
        const val WIDE_H = 800
    }
}
