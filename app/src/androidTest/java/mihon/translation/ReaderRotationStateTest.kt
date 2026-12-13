package mihon.translation

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.Os
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.core.view.children
import androidx.lifecycle.viewModelScope
import androidx.preference.PreferenceManager
import androidx.recyclerview.widget.WebtoonLayoutManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.viewpager.widget.ViewPager
import app.cash.sqldelight.db.SqlDriver
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.hippo.unifile.UniFile
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.loader.ArchivePageLoader
import eu.kanade.tachiyomi.ui.reader.loader.DirectoryPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ChapterTransition
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderButton
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView
import eu.kanade.tachiyomi.ui.reader.viewer.pager.L2RPagerViewer
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerPageHolder
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerTransitionHolder
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerViewer
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerViewerAdapter
import eu.kanade.tachiyomi.ui.reader.viewer.webtoon.WebtoonAdapter
import eu.kanade.tachiyomi.ui.reader.viewer.webtoon.WebtoonViewer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.archive.ArchiveFixtureMapping
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.Preference
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.history.repository.HistoryRepository
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.i18n.MR
import tachiyomi.source.local.LocalSource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs

/** Actual Activity recreation and page-menu integration; synthetic completed pages, no native/HTTP. */
@RunWith(AndroidJUnit4::class)
class ReaderRotationStateTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test
    fun middlePageSurvivesLandscapeAndPortraitActivityRecreation() = runBlocking<Unit> {
        fixture("position") { fixture, report ->
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                portrait(scenario)
                moveToMiddle(scenario)
                val before = ready(scenario)
                val viewModel = before.viewModel
                assertMiddle(before, fixture.translated[1])
                observeTouchZoomAndPan(scenario, report)
                val landscape = rotate(scenario, ReaderOrientation.LOCKED_LANDSCAPE, report)
                assertSame("Configuration recreation must retain this reader session", viewModel, landscape.viewModel)
                assertMiddle(landscape, fixture.translated[1])
                assertFilesUnchanged(fixture)
                val portrait = rotate(scenario, ReaderOrientation.LOCKED_PORTRAIT, report)
                assertSame(viewModel, portrait.viewModel)
                assertMiddle(portrait, fixture.translated[1])
                report.put("zoomAfterPortrait", zoomJson(captureZoomState(scenario)))
                assertFilesUnchanged(fixture)
            }
            report.put("middlePagePreservedAcrossBothRecreations", true)
        }
    }

    @Test
    fun originalPreviewSurvivesBothRecreationsWithoutChangingCompletedFiles() = runBlocking<Unit> {
        fixture("original-preview") { fixture, report ->
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                portrait(scenario)
                moveToMiddle(scenario)
                val page = middle(ready(scenario))
                assertFalse(page.isOriginalPreview)
                compareThroughPageMenu(scenario, original = true)
                waitFor("original preview stream") { page.isOriginalPreview }
                assertMiddle(ready(scenario), fixture.originals[1])
                assertFilesUnchanged(fixture)

                val landscape = rotate(scenario, ReaderOrientation.LOCKED_LANDSCAPE, report)
                assertSame("The session's original-preview page must survive recreation", page, middle(landscape))
                assertTrue(middle(landscape).isOriginalPreview)
                assertMiddle(landscape, fixture.originals[1])
                assertFilesUnchanged(fixture)

                val portrait = rotate(scenario, ReaderOrientation.LOCKED_PORTRAIT, report)
                assertSame(page, middle(portrait))
                assertTrue(middle(portrait).isOriginalPreview)
                assertMiddle(portrait, fixture.originals[1])
                compareThroughPageMenu(scenario, original = false)
                waitFor("translated preview stream") { !page.isOriginalPreview }
                assertMiddle(ready(scenario), fixture.translated[1])
                assertFilesUnchanged(fixture)
            }
            report.put("actualLongPressAndVisibleComparisonActions", true)
                .put("originalPreviewPreservedWithinOneReaderSession", true)
                .put("returnToTranslationVerified", true)
        }
    }

    @Test
    fun missingComparedOriginalReturnsToTranslationInTheOpenMenuAndAfterRotation() = runBlocking<Unit> {
        fixture("missing-compared-original") { fixture, report ->
            val material = File(fixture.directory, ".yakuyomi/002.orig.png")
            val moved = File(material.parentFile, "held-original")
            val originalLabel = context.stringResource(MR.strings.reader_show_original)
            val translationLabel = context.stringResource(MR.strings.reader_show_translation)
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                portrait(scenario)
                moveToMiddle(scenario)
                val page = middle(ready(scenario))
                suspend fun backgroundPixel(): Int {
                    var sample = Rect()
                    val activity = ready(scenario, expectedPage = 2)
                    scenario.onActivity {
                        val viewer = it.viewModel.state.value.viewer as PagerViewer
                        val image = checkNotNull(splitImageView(viewer, page))
                        val point = checkNotNull(image.sourceToViewCoord(450f, 700f))
                        val origin = IntArray(2).also(image::getLocationInWindow)
                        val x = origin[0] + point.x.toInt()
                        val y = origin[1] + point.y.toInt()
                        sample = Rect(x, y, x + 1, y + 1)
                    }
                    return windowPixel(activity.window, sample)
                }
                val translatedPixel = backgroundPixel()
                assertRenderedColor("Translated fixture background", Color.rgb(180, 190, 240), translatedPixel)
                try {
                    compareThroughPageMenu(scenario, original = true)
                    waitFor("original selected") { page.isOriginalPreview }
                    assertMiddle(ready(scenario), fixture.originals[1])
                    withTimeout(10_000) {
                        while (backgroundPixel() != Color.WHITE) delay(50)
                    }
                    openPageActions(scenario, page)
                    checkOnlineReaderAction(context.packageName, translationLabel, originalLabel, click = false)
                    assertTrue(material.renameTo(moved))
                    page.reload()
                    waitFor("reader drops the unavailable original on redraw") { !page.isOriginalPreview }
                    assertMiddle(ready(scenario), fixture.translated[1])
                    checkOnlineReaderAction(context.packageName, originalLabel, translationLabel, click = false)

                    assertTrue(moved.renameTo(material))
                    checkOnlineReaderAction(context.packageName, originalLabel, translationLabel, click = true)
                    waitFor("restored original selected from the same menu") { page.isOriginalPreview }
                    assertMiddle(ready(scenario), fixture.originals[1])
                    assertTrue(material.renameTo(moved))
                    val landscape = rotate(scenario, ReaderOrientation.LOCKED_LANDSCAPE, report)
                    assertSame(page, middle(landscape))
                    assertFalse(page.isOriginalPreview)
                    assertMiddle(landscape, fixture.translated[1])
                    val recoveredPixel = backgroundPixel()
                    assertEquals("Same translated pixel after recovery", translatedPixel, recoveredPixel)
                    report.put("displayEvidence", "Reader stream bytes and window PixelCopy at source (450, 700)")
                        .put("translatedWindowArgb", recoveredPixel)
                } finally {
                    if (moved.exists()) check(moved.renameTo(material))
                }
            }
        }
    }

    @Test
    fun rapidArchiveChapterBoundaryKeepsLatestSelectedPage(): Unit = runBlocking {
        requireArchiveReaderActivity()
        fixture("archive-rapid-boundary", archive = true) { fixture, report ->
            val neighborFile = File(checkNotNull(fixture.directory.parentFile), "Neighbor.cbz")
            val neighborImages = seedPlainArchive(neighborFile, firstSample = PAGE_COUNT + 1)
            val firstMap = ArchiveFixtureMapping(fixture.directory)
            val neighborMap = ArchiveFixtureMapping(neighborFile)
            val repository = Injekt.get<ChapterRepository>()
            withArchiveNeighbor(fixture, neighborFile) { neighbor ->
                ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                    val first = ready(scenario, expectedPage = 1, archive = true, chapterId = fixture.chapterId)
                    assertArchivePage(first, fixture.originals.first(), 1, firstMap)
                    scenario.onActivity {
                        val state = it.viewModel.state.value
                        val pages = checkNotNull(state.currentChapter?.pages)
                        checkNotNull(state.viewer).moveToPage(pages.last())
                        it.hideMenu()
                    }
                    ready(scenario, expectedPage = PAGE_COUNT, archive = true)
                    withTimeout(10_000) {
                        while (repository.getChapterById(fixture.chapterId)?.lastPageRead != PAGE_COUNT - 1L) delay(50)
                    }
                    var preloaded: ReaderPage? = null
                    waitFor("neighbor archive ready in the pager") {
                        scenario.onActivity {
                            val state = it.viewModel.state.value
                            val viewer = state.viewer as L2RPagerViewer
                            val adapter = viewer.pager.adapter as PagerViewerAdapter
                            preloaded = state.viewerChapters?.nextChapter
                                ?.takeIf { chapter -> chapter.chapter.id == neighbor.id }
                                ?.pages?.firstOrNull()?.takeIf { page -> adapter.positionOf(page) >= 0 }
                        }
                        preloaded != null
                    }
                    val neighborPage = checkNotNull(preloaded)
                    neighborMap.requireMapped("The preloaded neighbor owns its archive")
                    val neighborBytes = checkNotNull(neighborPage.displayStream)().use { it.readBytes() }
                    assertArrayEquals(neighborImages.first(), neighborBytes)

                    lateinit var returnPage: ReaderPage
                    val selections = mutableListOf<ReaderPage>()
                    val admitted = mutableSetOf<Job>()
                    scenario.onActivity {
                        returnPage = middle(it)
                        val viewer = it.viewModel.state.value.viewer as L2RPagerViewer
                        val adapter = viewer.pager.adapter as PagerViewerAdapter
                        val scope = checkNotNull(it.viewModel.viewModelScope.coroutineContext[Job])
                        val existing = scope.children.toSet()
                        val listener = object : ViewPager.SimpleOnPageChangeListener() {
                            override fun onPageSelected(position: Int) {
                                (adapter.items.getOrNull(position) as? ReaderPage)?.let(selections::add)
                            }
                        }
                        viewer.pager.addOnPageChangeListener(listener)
                        try {
                            // The older load cannot commit on Main between the two pager selections.
                            viewer.moveToPage(neighborPage)
                            admitted += scope.children.filterNot(existing::contains)
                            viewer.moveToPage(returnPage)
                            admitted += scope.children.filterNot(existing::contains)
                        } finally {
                            viewer.pager.removeOnPageChangeListener(listener)
                        }
                    }
                    assertEquals(listOf(neighborPage, returnPage), selections)
                    report.put("pagerSelectedNeighborThenOriginal", true)
                    withTimeout(10_000) { admitted.joinAll() }
                    instrumentation.waitForIdleSync()
                    assertEquals(
                        "The older chapter load must not replace the latest selection",
                        fixture.chapterId,
                        first.viewModel.currentChapterId,
                    )

                    val returned = ready(scenario, expectedPage = 2, archive = true, chapterId = fixture.chapterId)
                    var visiblePage: Any? = null
                    scenario.onActivity {
                        val viewer = it.viewModel.state.value.viewer as L2RPagerViewer
                        val adapter = viewer.pager.adapter as PagerViewerAdapter
                        visiblePage = adapter.items.getOrNull(viewer.pager.currentItem)
                    }
                    assertSame(returnPage, visiblePage)
                    assertArchivePage(returned, fixture.originals[1], 2, firstMap)
                    withTimeout(10_000) {
                        while (repository.getChapterById(fixture.chapterId)?.lastPageRead != 1L) delay(50)
                    }
                    report.put("latestChapterPageAndSavedPositionVerified", true)
                }
                waitFor("both boundary archive mappings released") { firstMap.count() == 0 && neighborMap.count() == 0 }
                report.put("bothArchiveMappingsReleased", true)
            }
        }
    }

    @Test
    fun backwardPageKeyToSplitHalfUpdatesLogicalPageAndSavedPosition(): Unit = runBlocking {
        requireArchiveReaderActivity()
        fixture("archive-split-backward-key", archive = true, splitWidePages = true) { fixture, report ->
            report.put("splitNavigationEntryPoint", "Instrumentation keyboard Page Up and Page Down")
            val archive = File(checkNotNull(fixture.directory.parentFile), "Split neighbor.cbz")
            val images = seedSplitCoverArchive(archive, fixture)
            val originalMap = ArchiveFixtureMapping(fixture.directory)
            val splitMap = ArchiveFixtureMapping(archive)
            val chapters = Injekt.get<ChapterRepository>()
            val history = Injekt.get<HistoryRepository>()
            withArchiveNeighbor(fixture, archive, lastPageRead = 1) { neighbor ->
                suspend fun readDuration() = history.getHistoryByMangaId(fixture.mangaId)
                    .singleOrNull { it.chapterId == neighbor.id }?.readDuration ?: 0L
                val initialDuration = readDuration()
                ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                    ready(scenario, expectedPage = 1, archive = true, chapterId = fixture.chapterId)
                    chooseChapterFromReaderList(scenario, neighbor.name)
                    val reader = ready(scenario, expectedPage = 2, archive = true, chapterId = neighbor.id)
                    assertArchivePage(reader, images[1], 2, splitMap)
                    awaitPersistedMiddle(neighbor.id)
                    val chapter = checkNotNull(reader.viewModel.state.value.currentChapter)
                    val pages = checkNotNull(chapter.pages)
                    var half: InsertPage? = null
                    waitFor("split half is immediately before the decoded second page in the focused reader") {
                        scenario.onActivity {
                            val viewer = it.viewModel.state.value.viewer as L2RPagerViewer
                            val items = (viewer.pager.adapter as PagerViewerAdapter).items
                            val prior = items.getOrNull(viewer.pager.currentItem - 1) as? InsertPage
                            if (it === reader && it.hasWindowFocus() &&
                                items.getOrNull(viewer.pager.currentItem) === pages[1] &&
                                prior != null && prior.parent === pages[0] && decodedHalf(viewer, prior) != null
                            ) {
                                half = prior
                            }
                        }
                        half != null
                    }
                    val previousHalf = checkNotNull(half)
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_PAGE_UP)
                    waitForVisibleArchiveHalf(scenario, previousHalf)
                    val state = reader.viewModel.state.value
                    report.put("backwardKeySelectedDecodedHalf", true)
                        .put("pageAfterBackwardKey", state.currentPage)
                        .put("storedIndexAtBackwardDisplay", chapters.getChapterById(neighbor.id)?.lastPageRead)
                    assertSame(chapter, state.currentChapter)
                    assertEquals("The decoded split half belongs to logical page 1", 1, state.currentPage)
                    assertEquals(0, chapter.requestedPage)
                    assertArrayEquals(images.first(), checkNotNull(previousHalf.displayStream)().use { it.readBytes() })
                    withTimeout(10_000) { while (chapters.getChapterById(neighbor.id)?.lastPageRead != 0L) delay(50) }
                    report.put("splitParentSavedAtIndexZero", true)

                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_PAGE_DOWN)
                    val returned = ready(scenario, expectedPage = 2, archive = true, chapterId = neighbor.id)
                    assertArchivePage(returned, images[1], 2, splitMap)
                    awaitPersistedMiddle(neighbor.id)
                    report.put("forwardKeyRestoredPageTwo", true)
                }
                withTimeout(5_000) { while (readDuration() <= initialDuration) delay(50) }
                report.put("splitChapterReadingTimeRecorded", true)
                waitFor("both split keyboard archives released") { originalMap.count() == 0 && splitMap.count() == 0 }
                report.put("bothSplitKeyboardMappingsReleased", true)
            }
        }
    }

    private suspend fun waitForVisibleArchiveHalf(scenario: ActivityScenario<ReaderActivity>, half: InsertPage) {
        waitFor("selected split half decoded and fully visible") {
            var selected = false
            scenario.onActivity {
                val viewer = it.viewModel.state.value.viewer as L2RPagerViewer
                val items = (viewer.pager.adapter as PagerViewerAdapter).items
                val viewport = Rect()
                val bounds = Rect()
                selected = items.getOrNull(viewer.pager.currentItem) === half &&
                    viewer.pager.getGlobalVisibleRect(viewport) &&
                    decodedHalf(viewer, half)?.getGlobalVisibleRect(bounds) == true && bounds == viewport
            }
            selected
        }
    }

    @Test
    fun disablingSplitWhileViewingTrailingHalfKeepsFullParentAndNextPage(): Unit = runBlocking {
        requireArchiveReaderActivity()
        fixture("archive-disable-split", archive = true, splitWidePages = true) { fixture, report ->
            val file = File(checkNotNull(fixture.directory.parentFile), "Toggle split.cbz")
            val images = seedSplitCoverArchive(file, fixture)
            val originalMap = ArchiveFixtureMapping(fixture.directory)
            val splitMap = ArchiveFixtureMapping(file)
            withArchiveNeighbor(fixture, file) { neighbor ->
                ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                    ready(scenario, expectedPage = 1, archive = true, chapterId = fixture.chapterId)
                    chooseChapterFromReaderList(scenario, neighbor.name)
                    val reader = ready(scenario, expectedPage = 1, archive = true, chapterId = neighbor.id)
                    val chapter = checkNotNull(reader.viewModel.state.value.currentChapter)
                    val parent = checkNotNull(chapter.pages).first()
                    var trailing: InsertPage? = null
                    waitFor("the wide parent has a decoded trailing half") {
                        scenario.onActivity {
                            val viewer = it.viewModel.state.value.viewer as L2RPagerViewer
                            val items = (viewer.pager.adapter as PagerViewerAdapter).items
                            val index = viewer.pager.currentItem
                            val half = items.getOrNull(index + 1) as? InsertPage
                            if (items.getOrNull(index) === parent && half?.parent === parent &&
                                decodedHalf(viewer, parent) != null
                            ) {
                                trailing = half
                            }
                        }
                        trailing != null
                    }
                    scenario.onActivity { (it.viewModel.state.value.viewer as L2RPagerViewer).moveToNext() }
                    waitForVisibleArchiveHalf(scenario, checkNotNull(trailing))
                    report.put("trailingHalfVisibleBeforePreferenceWrite", true)
                    val splitPreference = Injekt.get<ReaderPreferences>().dualPageSplitPaged
                    scenario.onActivity {
                        check(splitPreference.get())
                        splitPreference.set(false)
                    }
                    report.put("splitPreferenceEntryPoint", "ReaderPreferences.dualPageSplitPaged.set(false)")

                    waitForFullUnsplitPage(scenario, parent, report)
                    repeat(2) {
                        scenario.onActivity {
                            val state = it.viewModel.state.value
                            (state.viewer as L2RPagerViewer).setChapters(checkNotNull(state.viewerChapters))
                        }
                        waitForFullUnsplitPage(scenario, parent, report)
                    }
                    assertArchivePage(reader, images.first(), 1, splitMap)
                    report.put("fullWideParentSurvivedTwoSameChapterRebinds", true)
                    scenario.onActivity { (it.viewModel.state.value.viewer as L2RPagerViewer).moveToNext() }
                    val next = ready(scenario, expectedPage = 2, archive = true, chapterId = neighbor.id)
                    assertArchivePage(next, images[1], 2, splitMap)
                    awaitPersistedMiddle(neighbor.id)
                    report.put("nextPageAfterDisablingSplitVerified", true)
                }
                waitFor("both preference test archive mappings released") {
                    originalMap.count() == 0 && splitMap.count() == 0
                }
                report.put("bothSplitPreferenceMappingsReleased", true)
            }
        }
    }

    private suspend fun waitForFullUnsplitPage(
        scenario: ActivityScenario<ReaderActivity>,
        parent: ReaderPage,
        report: JSONObject,
    ) {
        waitFor("unsplit source page decoded at its original position") {
            var matches = false
            scenario.onActivity {
                val state = it.viewModel.state.value
                val viewer = state.viewer as L2RPagerViewer
                val items = (viewer.pager.adapter as PagerViewerAdapter).items
                val image = splitImageView(viewer, parent)
                val viewport = Rect()
                val bounds = Rect()
                val selected = items.getOrNull(viewer.pager.currentItem) as? ReaderPage
                report.put("pageAfterSplitDisabled", selected?.number)
                    .put("selectedParentAfterSplitDisabled", selected === parent)
                    .put("remainingHalves", items.count { it is InsertPage })
                matches = !viewer.config.dualPageSplit && state.currentChapter === parent.chapter &&
                    items.getOrNull(viewer.pager.currentItem) === parent && items.none { it is InsertPage } &&
                    image?.isReady == true && image.isImageLoaded && image.sWidth == 1200 && image.sHeight == 800 &&
                    viewer.pager.getGlobalVisibleRect(viewport) && image.getGlobalVisibleRect(bounds) &&
                    bounds == viewport
            }
            matches
        }
    }

    @Test
    fun archivePageSurvivesReaderCloseAndReopen(): Unit = runBlocking {
        requireArchiveReaderActivity()
        fixture("archive-reopen", archive = true) { fixture, report ->
            val archiveMap = ArchiveFixtureMapping(fixture.directory)
            assertEquals(0, archiveMap.count())
            lateinit var firstLoader: ArchivePageLoader
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val first = ready(scenario, expectedPage = 1, archive = true)
                firstLoader = archiveLoader(first)
                assertArchivePage(first, fixture.originals[0], 1, archiveMap)
                scenario.onActivity {
                    checkNotNull(it.viewModel.state.value.viewer).moveToPage(middle(it))
                    it.hideMenu()
                }
                val second = ready(scenario, expectedPage = 2, archive = true)
                assertArchivePage(second, fixture.originals[1], 2, archiveMap)
                val repository = Injekt.get<ChapterRepository>()
                withTimeout(10_000) {
                    while (repository.getChapterById(fixture.chapterId)?.lastPageRead != 1L) delay(50)
                }
            }
            waitFor("first archive loader and mapping released") { firstLoader.isRecycled && archiveMap.count() == 0 }

            lateinit var reopenedLoader: ArchivePageLoader
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val restored = ready(scenario, expectedPage = 2, archive = true)
                reopenedLoader = archiveLoader(restored)
                assertNotSame(firstLoader, reopenedLoader)
                assertArchivePage(restored, fixture.originals[1], 2, archiveMap)
            }
            waitFor("reopened archive loader and mapping released") {
                reopenedLoader.isRecycled && archiveMap.count() == 0
            }
            report.put("readerReopeningTest", true).put("visibleDecodedObservations", 3)
                .put("restoredUnfinishedPage", 2).put("bothArchiveMappingsReleased", true)
        }
    }

    @Test
    fun noImageArchiveCanBeRepairedThroughVisibleRetry(): Unit = runBlocking {
        requireArchiveReaderActivity()
        fixture("archive-retry", archive = true) { fixture, report ->
            report.put("readerArchiveRetryTest", true)
            val healthyMap = ArchiveFixtureMapping(fixture.directory)
            val mangaDirectory = checkNotNull(fixture.directory.parentFile)
            val file = File(mangaDirectory, "Repair.cbz")
            writeFixtureZip(file, listOf("README.txt" to "No images in this fixture".toByteArray()))
            val failedMap = ArchiveFixtureMapping(file)
            val before = file.readBytes()
            val replacement = File(mangaDirectory, "repair-${UUID.randomUUID()}.tmp")
            val expected = seedPlainArchive(replacement, firstSample = PAGE_COUNT + 1)
            val replacementBytes = replacement.readBytes()
            withArchiveNeighbor(fixture, file, onRemoved = { report.put("repairChapterRemoved", true) }) { chapter ->
                lateinit var healthyLoader: ArchivePageLoader
                lateinit var repairedLoader: ArchivePageLoader
                lateinit var repairedMap: ArchiveFixtureMapping
                ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                    val activity = ready(scenario, expectedPage = 1, archive = true)
                    healthyLoader = archiveLoader(activity)
                    lateinit var neighbor: ReaderChapter
                    scenario.onActivity {
                        val state = it.viewModel.state.value
                        val viewerChapters = checkNotNull(state.viewerChapters)
                        neighbor = checkNotNull(viewerChapters.nextChapter)
                        assertEquals(chapter.id, neighbor.chapter.id)
                        checkNotNull(state.viewer).moveToPage(checkNotNull(viewerChapters.currChapter.pages).last())
                        it.hideMenu()
                    }
                    ready(scenario, expectedPage = PAGE_COUNT, archive = true)
                    scenario.onActivity { (it.viewModel.state.value.viewer as L2RPagerViewer).moveToNext() }
                    var priorError: ReaderChapter.State.Error? = null
                    waitFor("visible image-free archive error and Retry") {
                        var error: ReaderChapter.State.Error? = null
                        scenario.onActivity {
                            if (visibleRetry(it, neighbor) != null) {
                                error = neighbor.state as? ReaderChapter.State.Error
                            }
                        }
                        // Selecting the transition also preloads. Observe a settled error on that screen.
                        val settled = error != null && error === priorError
                        priorError = error
                        settled
                    }
                    report.put("visibleEmptyArchiveError", true)
                    assertArrayEquals(before, file.readBytes())
                    assertEquals("The rejected archive must be unmapped before repair", 0, failedMap.count())
                    assertEquals(null, neighbor.pageLoader)
                    report.put("failedArchiveReleasedBeforeRepair", true)
                    Os.rename(replacement.absolutePath, file.absolutePath)
                    assertFalse(replacement.exists())
                    repairedMap = ArchiveFixtureMapping(file)
                    var clicked = false
                    scenario.onActivity { clicked = visibleRetry(it, neighbor)?.performClick() == true }
                    assertTrue("The visible Retry button must handle the click", clicked)
                    waitFor("first repaired page in the pager after Retry") {
                        var available = false
                        scenario.onActivity {
                            val viewer = it.viewModel.state.value.viewer as L2RPagerViewer
                            val page = neighbor.pages?.firstOrNull()
                            if (page != null && page in (viewer.pager.adapter as PagerViewerAdapter).items) {
                                viewer.moveToPage(page)
                                available = true
                            }
                        }
                        available
                    }
                    val repaired = ready(scenario, expectedPage = 1, archive = true, chapterId = chapter.id)
                    assertSame(activity, repaired)
                    repairedLoader = archiveLoader(repaired)
                    assertArchivePage(repaired, expected.first(), 1, repairedMap)
                    assertArrayEquals(replacementBytes, file.readBytes())
                    report.put("visibleRetryDecodedReplacement", true).put("repairedArchiveBytesVerified", true)
                }
                waitFor("healthy and repaired archives released after reader close") {
                    healthyLoader.isRecycled && repairedLoader.isRecycled && healthyMap.count() == 0 &&
                        repairedMap.count() == 0
                }
                report.put("bothArchiveMappingsReleased", true)
            }
        }
    }

    @Test
    fun adjacentToolbarFailureKeepsPageAndRepairedChapterOpensAtFirstPage(): Unit = runBlocking {
        requireArchiveReaderActivity()
        fixture("archive-adjacent-toolbar", archive = true) { fixture, report ->
            report.put("adjacentNavigationEntryPoint", "Visible chapter toolbar accessibility click")
            val directory = checkNotNull(fixture.directory.parentFile)
            val broken = File(directory, "Neighbor.cbz")
            writeFixtureZip(broken, listOf("README.txt" to "No images in this fixture".toByteArray()))
            val replacement = File(directory, "repair-${UUID.randomUUID()}.tmp")
            val expected = seedPlainArchive(replacement, firstSample = PAGE_COUNT + 1)
            val originalMap = ArchiveFixtureMapping(fixture.directory)
            val failedMap = ArchiveFixtureMapping(broken)
            withArchiveNeighbor(fixture, broken, lastPageRead = 1) { chapter ->
                lateinit var repairedMap: ArchiveFixtureMapping
                ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                    val first = ready(scenario, expectedPage = 1, archive = true, chapterId = fixture.chapterId)
                    moveToMiddle(scenario, archive = true)
                    assertArchivePage(first, fixture.originals[1], 2, originalMap)
                    awaitPersistedMiddle(fixture.chapterId)
                    val reader = first.viewModel
                    val neighbor = checkNotNull(reader.state.value.viewerChapters?.nextChapter)
                    assertEquals(chapter.id, neighbor.chapter.id)
                    waitFor("the automatic preload has finished") { neighbor.state is ReaderChapter.State.Error }
                    val earlierError = neighbor.state
                    val noPages = first.stringResource(MR.strings.page_list_empty_error)
                    scenario.onActivity { it.showMenu() }
                    clickVisibleReaderControl(first.stringResource(MR.strings.action_next_chapter))
                    waitFor("the toolbar load returned its own empty archive error") {
                        val error = neighbor.state as? ReaderChapter.State.Error
                        error != null && error !== earlierError && error.error.message == noPages &&
                            !reader.state.value.isLoadingAdjacentChapter
                    }
                    instrumentation.waitForIdleSync()
                    val afterError = ready(scenario, archive = true, chapterId = fixture.chapterId)
                    report.put("toolbarMissingPagesError", true)
                        .put("pageAfterFailedNextToolbar", afterError.viewModel.state.value.currentPage)
                    assertSame(first, afterError)
                    assertArchivePage(afterError, fixture.originals[1], 2, originalMap)
                    awaitPersistedMiddle(fixture.chapterId)
                    assertEquals(0, failedMap.count())
                    report.put("failedNextToolbarKeepsDecodedAndPersistedMiddlePage", true)

                    Os.rename(replacement.path, broken.path)
                    repairedMap = ArchiveFixtureMapping(broken)
                    val history = Injekt.get<HistoryRepository>()
                    suspend fun readDuration(id: Long): Long = history.getHistoryByMangaId(fixture.mangaId)
                        .singleOrNull { it.chapterId == id }?.readDuration ?: 0L
                    val originalDuration = readDuration(fixture.chapterId)
                    scenario.onActivity { it.showMenu() }
                    clickVisibleReaderControl(first.stringResource(MR.strings.action_next_chapter))
                    val next = ready(scenario, expectedPage = 1, archive = true, chapterId = chapter.id)
                    assertSame(first, next)
                    assertArchivePage(next, expected.first(), 1, repairedMap)
                    withTimeout(5_000) { while (readDuration(fixture.chapterId) <= originalDuration) delay(50) }
                    report.put("nextToolbarOpensRepairedArchiveAtFirstPage", true)

                    val neighborDuration = readDuration(chapter.id)
                    scenario.onActivity { it.showMenu() }
                    clickVisibleReaderControl(next.stringResource(MR.strings.action_previous_chapter))
                    val previous = ready(scenario, expectedPage = 1, archive = true, chapterId = fixture.chapterId)
                    assertArchivePage(previous, fixture.originals.first(), 1, originalMap)
                    withTimeout(5_000) { while (readDuration(chapter.id) <= neighborDuration) delay(50) }
                    report.put("bothDepartedChaptersRecordedReadingTime", true)
                    report.put("previousToolbarReturnsToFirstPage", true)
                }
                waitFor("both toolbar archive mappings released") {
                    originalMap.count() == 0 && repairedMap.count() == 0
                }
            }
            report.put("neighborChapterRemoved", true).put("bothArchiveMappingsReleased", true)
        }
    }

    @Test
    fun absentNeighborHotkeysKeepDecodedAndPersistedMiddlePage(): Unit = runBlocking {
        requireArchiveReaderActivity()
        fixture("archive-adjacent-hotkeys", archive = true) { fixture, report ->
            val observedPages = JSONArray()
            report.put("adjacentBoundaryEntryPoint", "Instrumentation keyboard N and P")
                .put("pagesAfterBoundaryHotkeys", observedPages)
            val mapping = ArchiveFixtureMapping(fixture.directory)
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val first = ready(scenario, expectedPage = 1, archive = true, chapterId = fixture.chapterId)
                moveToMiddle(scenario, archive = true)
                awaitPersistedMiddle(fixture.chapterId)
                val neighbors = checkNotNull(first.viewModel.state.value.viewerChapters)
                assertEquals(null, neighbors.prevChapter)
                assertEquals(null, neighbors.nextChapter)
                waitFor("reader window keyboard focus") {
                    var focused = false
                    scenario.onActivity { focused = it === first && it.hasWindowFocus() }
                    focused
                }
                for (keyCode in listOf(KeyEvent.KEYCODE_N, KeyEvent.KEYCODE_P)) {
                    instrumentation.sendKeyDownUpSync(keyCode)
                    instrumentation.waitForIdleSync()
                    val current = ready(scenario, archive = true, chapterId = fixture.chapterId)
                    observedPages.put(current.viewModel.state.value.currentPage)
                    assertSame(first, current)
                    assertArchivePage(current, fixture.originals[1], 2, mapping)
                    awaitPersistedMiddle(fixture.chapterId)
                }
                report.put("missingPreviousAndNextHotkeysKeepDecodedAndPersistedMiddlePage", true)
            }
            waitFor("hotkey fixture archive mapping released") { mapping.count() == 0 }
            report.put("archiveMappingReleased", true)
        }
    }

    private suspend fun awaitPersistedMiddle(chapterId: Long) {
        val chapters = Injekt.get<ChapterRepository>()
        withTimeout(10_000) { while (chapters.getChapterById(chapterId)?.lastPageRead != 1L) delay(50) }
    }

    @Suppress("DEPRECATION")
    private suspend fun clickVisibleReaderControl(label: String, scrollArea: Rect? = null) {
        fun click(node: AccessibilityNodeInfo, parentControl: AccessibilityNodeInfo? = null): Boolean {
            val control = node.takeIf { it.isVisibleToUser && it.isEnabled && it.isClickable } ?: parentControl
            if (control != null && node.isVisibleToUser && node.isEnabled &&
                (node.text?.toString() == label || node.contentDescription?.toString() == label)
            ) {
                return control.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            return (0 until node.childCount).any { index ->
                val child = node.getChild(index) ?: return@any false
                try {
                    click(child, control)
                } finally {
                    child.recycle()
                }
            }
        }

        fun clickCurrentWindow(): Boolean {
            val roots = accessibilityRoots(instrumentation.uiAutomation)
            try {
                return roots.any { root ->
                    root.packageName?.toString() == context.packageName && click(root)
                }
            } finally {
                roots.forEach(AccessibilityNodeInfo::recycle)
            }
        }

        if (scrollArea != null) {
            repeat(12) {
                if (clickCurrentWindow()) return
                touch(
                    scrollArea.exactCenterX(),
                    scrollArea.top + scrollArea.height() * 0.75f,
                    duration = 300,
                    endY = scrollArea.top + scrollArea.height() * 0.30f,
                )
                delay(300)
            }
        }
        waitFor("visible reader control '$label'") { clickCurrentWindow() }
    }

    @Suppress("DEPRECATION")
    private fun settingsScrollBounds(node: AccessibilityNodeInfo): Rect? {
        val down = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
        val up = AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
        if (node.isScrollable && node.isVisibleToUser && node.actionList.any { it.id == down || it.id == up }) {
            val bounds = Rect().also(node::getBoundsInScreen)
            if (!bounds.isEmpty) return bounds
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try {
                settingsScrollBounds(child)?.let { return it }
            } finally {
                child.recycle()
            }
        }
        return null
    }

    private suspend fun withArchiveNeighbor(
        fixture: Fixture,
        file: File,
        lastPageRead: Long = 0,
        chapterNumber: Int = 2,
        onRemoved: () -> Unit = {},
        action: suspend (Chapter) -> Unit,
    ) {
        val directory = checkNotNull(fixture.directory.parentFile)
        check(file.parentFile == directory && file.isFile)
        val chapterUrl = "${directory.name}/${file.name}"
        val chapters = Injekt.get<ChapterRepository>()
        var neighborId: Long? = null
        try {
            val chapter = withContext(NonCancellable) {
                chapters.addAll(
                    listOf(
                        Chapter.create().copy(
                            mangaId = fixture.mangaId,
                            url = chapterUrl,
                            name = file.nameWithoutExtension,
                            chapterNumber = chapterNumber.toDouble(),
                            sourceOrder = 3L - chapterNumber,
                            lastPageRead = lastPageRead,
                        ),
                    ),
                ).single().also { neighborId = it.id }
            }
            action(chapter)
        } finally {
            withContext(NonCancellable) {
                neighborId?.let { id ->
                    val owned = checkNotNull(chapters.getChapterById(id))
                    assertEquals(fixture.mangaId, owned.mangaId)
                    assertEquals(chapterUrl, owned.url)
                    chapters.removeChaptersWithIds(listOf(id))
                    assertEquals(null, chapters.getChapterById(id))
                    onRemoved()
                }
            }
        }
    }

    private fun requireArchiveReaderActivity() {
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(InstrumentationRegistry.getArguments().getString("archiveReaderActivity") == "true") {
            "ARCHIVE_READER_ACTIVITY_EXPLICIT_OPT_IN_REQUIRED"
        }
    }

    private fun visibleRetry(activity: ReaderActivity, neighbor: ReaderChapter): ReaderButton? {
        val viewer = activity.viewModel.state.value.viewer as? L2RPagerViewer ?: return null
        val viewport = Rect()
        if (!viewer.pager.getGlobalVisibleRect(viewport)) return null
        val holder = viewer.pager.children.filterIsInstance<PagerTransitionHolder>().singleOrNull {
            val bounds = Rect()
            it.transition.to === neighbor && it.getGlobalVisibleRect(bounds) && bounds == viewport
        } ?: return null
        val children = holder.children.filterIsInstance<ViewGroup>().flatMap { it.children }.toList()
        val reason = activity.stringResource(MR.strings.page_list_empty_error)
        val message = activity.stringResource(MR.strings.transition_pages_error, reason)
        val errorVisible = children.filterIsInstance<TextView>().any {
            it.text.toString() == message && it.getGlobalVisibleRect(Rect())
        }
        if (!errorVisible) return null
        val retry = activity.stringResource(MR.strings.action_retry)
        return children.filterIsInstance<ReaderButton>().singleOrNull {
            it.text.toString() == retry && it.isEnabled && it.getGlobalVisibleRect(Rect())
        }
    }

    private fun archiveLoader(activity: ReaderActivity): ArchivePageLoader =
        checkNotNull(activity.viewModel.state.value.viewerChapters?.currChapter?.pageLoader as? ArchivePageLoader)

    private fun assertArchivePage(activity: ReaderActivity, bytes: ByteArray, number: Int, map: ArchiveFixtureMapping) {
        assertEquals(number, activity.viewModel.state.value.currentPage)
        val pages = checkNotNull(activity.viewModel.state.value.viewerChapters?.currChapter?.pages)
        val page = pages[number - 1]
        assertEquals(Page.State.Ready, page.status)
        assertTrue("The owned archive is mapped before opening its visible page", map.count() > 0)
        assertArrayEquals(bytes, checkNotNull(page.displayStream).invoke().use { it.readBytes() })
    }

    private suspend fun fixture(
        name: String,
        archive: Boolean = false,
        readingMode: ReadingMode = ReadingMode.LEFT_TO_RIGHT,
        splitWidePages: Boolean = false,
        rotateWidePages: Boolean = false,
        configureSettings: (LimitedSettings) -> Unit = {},
        action: suspend (Fixture, JSONObject) -> Unit,
    ) {
        val report = JSONObject().put("passed", false).put("actualReaderActivity", true)
            .put("nativeOcr", false).put("http", false).put("readerReopeningTest", false)
            .put(
                "displayEvidence",
                "ReaderPage displayStream bytes and visible SSIV ready/image-loaded state; no pixel capture",
            )
            .put(
                "orientationEntryPoint",
                "fixture manga setMangaOrientationType; Activity requestedOrientation observed",
            )
            .put("zoomRetentionContractAsserted", false).put("rotations", JSONArray())
        if (archive) {
            report.remove("orientationEntryPoint")
            report.put("pagerNavigationEntryPoint", "Reader viewer moveToPage")
        }
        val reportFile = if (archive) {
            null
        } else {
            File(context.getExternalFilesDir(null), "reader-rotation-state/$name.json")
        }
        reportFile?.let {
            check(it.parentFile!!.isDirectory || it.parentFile!!.mkdirs())
            it.writeText(report.toString(2))
        }
        val id = UUID.randomUUID().toString()
        val root = File(context.filesDir, "reader-rotation-$id")
        val title = "Rotation fixture $id"
        val settings = LimitedSettings(context)
        val mangas = Injekt.get<MangaRepository>()
        val chapters = Injekt.get<ChapterRepository>()
        val manager = Injekt.get<TranslationManager>()
        val storage = Injekt.get<StorageManager>()
        val storageBase = StorageManager::class.java.getDeclaredField("baseDir").apply { isAccessible = true }
        val originalBase = storageBase.get(storage)
        var ownedBase: UniFile? = null
        var mangaId: Long? = null
        var chapterId: Long? = null
        var failure: Throwable? = null
        val cleanupFailures = mutableListOf<Throwable>()
        try {
            withTimeout(120_000) {
                assertIdle()
                val sources = Injekt.get<SourceManager>()
                withTimeout(20_000) { sources.isInitialized.first { it } }
                assertTrue(sources.get(LocalSource.ID) is LocalSource)
                check(root.mkdirs())
                configure(settings, archive, splitWidePages, rotateWidePages, readingMode)
                configureSettings(settings)
                // Changing the storage preference would create directories when restoring it.
                val privateBase = checkNotNull(UniFile.fromFile(root))
                instrumentation.runOnMainSync { storageBase.set(storage, privateBase) }
                ownedBase = privateBase
                assertSame(privateBase, storageBase.get(storage))
                val chapterName = if (archive) "Chapter.cbz" else "Chapter"
                val directory = File(root, "local/$title/$chapterName")
                val originals = if (archive) seedPlainArchive(directory) else seedTranslatedDirectory(directory)
                // Record every inserted ID even if the outer deadline expires during the DB write.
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
                val orientation = if (archive) ReaderOrientation.LOCKED_PORTRAIT else ReaderOrientation.FREE
                val viewerFlags = readingMode.flagValue or orientation.flagValue
                assertTrue(
                    mangas.update(
                        MangaUpdate(
                            manga.id,
                            viewerFlags = viewerFlags.toLong(),
                        ),
                    ),
                )
                val chapter = withContext(NonCancellable) {
                    val ownedChapter = Chapter.create().copy(
                        mangaId = manga.id,
                        url = "$title/$chapterName",
                        name = "Chapter",
                        chapterNumber = if (archive) 1.0 else -1.0,
                        sourceOrder = if (archive) 2 else 0,
                    )
                    chapters.addAll(listOf(ownedChapter)).single().also { chapterId = it.id }
                }
                val baseline = fileSnapshot(directory)
                report.put("fixturePages", PAGE_COUNT).put("baselineFileCount", baseline.size)
                    .put("baselineTreeSha256", snapshotDigest(baseline))
                val fixture = Fixture(
                    manga.id,
                    chapter.id,
                    directory,
                    originals,
                    if (archive) originals else (0 until PAGE_COUNT).map { File(directory, pageName(it)).readBytes() },
                    baseline,
                )
                action(fixture, report)
                assertFilesUnchanged(fixture)
                assertIdle()
                val unchangedKey = if (archive) {
                    "archiveBytesUnchanged"
                } else {
                    "originalsTranslationsAndCompletionFilesUnchanged"
                }
                report.put(unchangedKey, true)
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
                    chapterId?.let { if (manager.isPendingTranslate(it)) manager.cancelPendingTranslation(it) }
                    waitFor("idle after fixture", 10_000) { TranslationBusy.active.value == 0 }
                    assertIdle()
                }
                cleanup("fixtureChapterRemoved") {
                    chapterId?.let { id ->
                        assertEquals(mangaId, chapters.getChapterById(id)?.mangaId)
                        chapters.removeChaptersWithIds(listOf(id))
                        assertEquals(null, chapters.getChapterById(id))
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
                if (reportFile == null) {
                    emitOnlineReaderFlow("archiveReaderActivityEvidence", report)
                } else {
                    reportFile.writeText(report.toString(2))
                    println("READER_ROTATION_REPORT=${reportFile.absolutePath}")
                    println(report.toString(2))
                }
            }
        }
        failure?.let { caught ->
            cleanupFailures.forEach(caught::addSuppressed)
            throw caught
        }
        if (cleanupFailures.isNotEmpty()) {
            throw AssertionError("Reader rotation fixture cleanup failed").apply {
                cleanupFailures.forEach(::addSuppressed)
            }
        }
    }

    private fun seedPlainArchive(file: File, firstSample: Int = 1): List<ByteArray> {
        val images = (firstSample until firstSample + PAGE_COUNT).map { number ->
            val bitmap = sample(number, translated = false)
            try {
                png(bitmap)
            } finally {
                bitmap.recycle()
            }
        }
        writeFixtureZip(file, images.mapIndexed { index, bytes -> pageName(index) to bytes })
        return images
    }

    private fun writeFixtureZip(file: File, entries: List<Pair<String, ByteArray>>) {
        val parent = checkNotNull(file.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        check(file.createNewFile())
        ZipOutputStream(file.outputStream().buffered()).use { zip ->
            entries.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    private suspend fun seedTranslatedDirectory(directory: File): List<ByteArray> {
        check(directory.mkdirs())
        val chapterDirectory = checkNotNull(UniFile.fromFile(directory))
        val translator = PageTranslator(context)
        val originals = (1..PAGE_COUNT).map { number ->
            val original = sample(number, translated = false)
            val translated = sample(number, translated = true)
            try {
                val file = File(directory, pageName(number - 1))
                file.writeBytes(png(original))
                val originalBytes = file.readBytes()
                assertTrue(
                    translator.persistLivePage(
                        chapterDirectory,
                        checkNotNull(UniFile.fromFile(file)),
                        original,
                        translated,
                        null,
                        "boxfill",
                    ),
                )
                assertArrayEquals(
                    originalBytes,
                    File(directory, ".yakuyomi/${number.toString().padStart(3, '0')}.orig.png").readBytes(),
                )
                originalBytes
            } finally {
                original.recycle()
                translated.recycle()
            }
        }
        assertTrue(translator.isChapterTranslated(chapterDirectory))
        return originals
    }

    private fun configure(
        settings: LimitedSettings,
        archive: Boolean,
        splitWidePages: Boolean,
        rotateWidePages: Boolean,
        readingMode: ReadingMode,
    ) {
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
        settings.set(reader.defaultOrientationType, ReaderOrientation.FREE.flagValue)
        settings.set(reader.pageTransitions, false)
        if (archive) settings.set(reader.navigateToPan, false)
        settings.set(reader.landscapeZoom, false)
        val webtoon = readingMode == ReadingMode.WEBTOON
        settings.set(reader.dualPageSplitPaged, splitWidePages && !webtoon)
        settings.set(reader.dualPageRotateToFit, rotateWidePages && !webtoon)
        if (splitWidePages || rotateWidePages) {
            settings.set(reader.alwaysShowChapterTransition, false)
            settings.set(reader.dualPageInvertPaged, false)
            settings.set(reader.dualPageRotateToFitInvert, false)
            if (webtoon) {
                settings.set(reader.dualPageSplitWebtoon, splitWidePages)
                settings.set(reader.dualPageInvertWebtoon, false)
                settings.set(reader.dualPageRotateToFitWebtoon, rotateWidePages)
                settings.set(reader.dualPageRotateToFitInvertWebtoon, false)
                settings.set(base.alwaysDecodeLongStripWithSSIV, true)
            }
        }
        settings.set(reader.cropBorders, false)
        settings.set(reader.imageScaleType, 1)
        settings.set(reader.doubleTapAnimSpeed, 100)
        settings.set(reader.readWithLongTap, true)
        settings.set(reader.showNavigationOverlayNewUser, false)
        settings.set(reader.showNavigationOverlayOnStart, false)
    }

    private suspend fun portrait(scenario: ActivityScenario<ReaderActivity>) {
        ready(scenario)
        scenario.onActivity { it.viewModel.setMangaOrientationType(ReaderOrientation.LOCKED_PORTRAIT) }
        waitFor("initial portrait") {
            var matches = false
            scenario.onActivity {
                matches = it.requestedOrientation == ActivityInfo.SCREEN_ORIENTATION_PORTRAIT &&
                    it.window.decorView.height > it.window.decorView.width
            }
            matches
        }
        ready(scenario)
    }

    private suspend fun moveToMiddle(scenario: ActivityScenario<ReaderActivity>, archive: Boolean = false) {
        scenario.onActivity {
            val page = middle(it)
            checkNotNull(it.viewModel.state.value.viewer).moveToPage(page)
            it.hideMenu()
        }
        waitFor("middle page selected") {
            var selected = false
            scenario.onActivity { selected = it.viewModel.state.value.currentPage == 2 }
            selected
        }
        ready(scenario, expectedPage = 2, archive = archive)
    }

    private suspend fun rotate(
        scenario: ActivityScenario<ReaderActivity>,
        orientation: ReaderOrientation,
        report: JSONObject,
    ): ReaderActivity {
        val before = ready(scenario, expectedPage = 2)
        scenario.onActivity { it.viewModel.setMangaOrientationType(orientation) }
        val landscape = orientation == ReaderOrientation.LOCKED_LANDSCAPE
        waitFor("${orientation.name} Activity recreation") {
            var matches = false
            scenario.onActivity {
                val view = it.window.decorView
                val geometryMatches = if (landscape) view.width > view.height else view.height > view.width
                matches = it !== before && it.requestedOrientation == orientation.flag && geometryMatches
            }
            matches
        }
        val after = ready(scenario, expectedPage = 2)
        assertNotSame("Orientation must replace the Activity", before, after)
        assertEquals(orientation.flag, after.requestedOrientation)
        val view = after.window.decorView
        assertTrue(
            "Orientation must change actual window geometry",
            if (landscape) view.width > view.height else view.height > view.width,
        )
        report.getJSONArray("rotations").put(
            JSONObject().put("orientation", orientation.name).put("activityRecreated", true)
                .put("width", view.width).put("height", view.height)
                .put("currentPage", after.viewModel.state.value.currentPage)
                .put("zoomObservation", zoomJson(captureZoomState(scenario))),
        )
        return after
    }

    private suspend fun ready(
        scenario: ActivityScenario<ReaderActivity>,
        expectedPage: Int? = null,
        archive: Boolean = false,
        chapterId: Long? = null,
    ): ReaderActivity {
        var activity: ReaderActivity? = null
        waitFor("reader and visible decoded image ready") {
            var loaded = false
            // A previous Activity reference is never reused to wait for recreation.
            scenario.onActivity {
                activity = it
                val chapter = it.viewModel.state.value.viewerChapters?.currChapter
                val page = it.viewModel.state.value.currentPage
                val loader = chapter?.pageLoader
                val expectedLoader = if (archive) loader is ArchivePageLoader else loader is DirectoryPageLoader
                val pages = chapter?.pages
                loaded = expectedLoader && pages?.size == PAGE_COUNT &&
                    pages.orEmpty().all { candidate -> candidate.status == Page.State.Ready } &&
                    (chapterId == null || chapter?.chapter?.id == chapterId) &&
                    (expectedPage == null || page == expectedPage) &&
                    displayedZoom(it) != null
            }
            loaded
        }
        return checkNotNull(activity)
    }

    private fun middle(activity: ReaderActivity): ReaderPage =
        checkNotNull(activity.viewModel.state.value.viewerChapters?.currChapter?.pages)[1]

    private fun assertMiddle(activity: ReaderActivity, expected: ByteArray) {
        assertEquals(2, activity.viewModel.state.value.currentPage)
        val page = middle(activity)
        assertEquals(1, page.index)
        assertArrayEquals(expected, checkNotNull(page.displayStream).invoke().use { it.readBytes() })
    }

    private suspend fun compareThroughPageMenu(scenario: ActivityScenario<ReaderActivity>, original: Boolean) {
        val activity = ready(scenario)
        var x = 0f
        var y = 0f
        scenario.onActivity {
            it.hideMenu()
            val view = checkNotNull(it.viewModel.state.value.viewer).getView()
            val location = IntArray(2).also(view::getLocationOnScreen)
            x = location[0] + view.width * 0.5f
            y = location[1] + view.height * 0.45f
        }
        touch(x, y, ViewConfiguration.getLongPressTimeout().toLong() + 150)
        waitFor("actual long-press page actions") {
            val dialog = activity.viewModel.state.value.dialog as? ReaderViewModel.Dialog.PageActions
            dialog?.page === middle(activity)
        }
        val expected = if (original) MR.strings.reader_show_original else MR.strings.reader_show_translation
        val forbidden = if (original) MR.strings.reader_show_translation else MR.strings.reader_show_original
        checkOnlineReaderAction(
            context.packageName,
            activity.stringResource(expected),
            activity.stringResource(forbidden),
            click = true,
            beforeClick = {},
        )
    }

    /** Actual zoom/pan outcomes; holder-local zoom is not promised to survive Activity recreation. */
    private suspend fun observeTouchZoomAndPan(scenario: ActivityScenario<ReaderActivity>, report: JSONObject) {
        ready(scenario, expectedPage = 2)
        val initial = checkNotNull(displayedZoom(scenario))
        val x = initial.bounds.centerX()
        val y = initial.bounds.top + (initial.bounds.height() * 0.45f).toInt()
        val endY = (y + (initial.bounds.height() * 0.08f).toInt()).coerceAtMost(initial.bounds.bottom - 1)
        assertTrue(initial.bounds.contains(x, y) && initial.bounds.contains(x, endY))
        val calls = JSONArray()
        val observation = JSONObject().put("inputEntryPoint", "device shell input tap/swipe")
            .put("deviceEventTimestampsMeasured", false).put("shellCalls", calls)
            .put("initial", zoomJson(initial.state)).put("initialDisplay", displayJson(initial))
        report.put("touchZoomAndPan", observation)

        // Each command uses only numeric coordinates inside this fixture's visible image.
        // The shell path avoids UiAutomation.injectInputEvent's window-animation transaction waits.
        shellInput("input tap $x $y", "tap", calls)
        delay(60) // Keep distinct taps even when the shell command returns almost immediately.
        shellInput("input tap $x $y", "tap", calls)
        observation.put("doubleTapInjected", true).put("requestedInterTapPauseMs", 60)
        var zoomed: DisplayedZoom? = null
        var lastScale = initial.state.scale
        var stableSince = SystemClock.elapsedRealtime()
        waitFor("shell double tap increased and settled actual image scale", 5_000) {
            zoomed = displayedZoom(scenario)
            val scale = zoomed?.state?.scale
            val now = SystemClock.elapsedRealtime()
            if (scale == null || abs(scale - lastScale) > 0.001f) stableSince = now
            if (scale != null) lastScale = scale
            scale != null && scale > initial.state.scale * 1.1f && now - stableSince >= 150
        }
        val enlarged = checkNotNull(zoomed)
        assertTrue("Shell double tap must visibly increase scale", enlarged.state.scale > initial.state.scale * 1.1f)
        observation.put("scaleIncreaseVerified", true).put("afterDoubleTap", zoomJson(enlarged.state))
            .put("afterDoubleTapDisplay", displayJson(enlarged))

        shellInput("input swipe $x $y $x $endY 250", "swipe", calls)
        observation.put("panInjected", true)
        var panned: DisplayedZoom? = null
        waitFor("shell swipe changed actual image center", 5_000) {
            panned = displayedZoom(scenario)
            panned?.state?.centerY?.let { abs(it - enlarged.state.centerY) > 1f } == true
        }
        val moved = checkNotNull(panned)
        assertTrue(
            "Shell swipe must pan by more than one source pixel",
            abs(moved.state.centerY - enlarged.state.centerY) > 1f,
        )
        observation.put("panCenterChangeVerified", true).put("afterPan", zoomJson(moved.state))
            .put("afterPanDisplay", displayJson(moved))
    }

    private fun shellInput(command: String, action: String, calls: JSONArray) {
        val started = SystemClock.uptimeMillis()
        val call = JSONObject().put("action", action).put("startedUptimeMs", started)
        calls.put(call)
        try {
            ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use {
                check(it.readBytes().isEmpty()) { "Fixture shell input reported unexpected output" }
            }
            call.put("eofReadAndDescriptorClosed", true)
        } finally {
            val finished = SystemClock.uptimeMillis()
            call.put("finishedUptimeMs", finished).put("elapsedMs", finished - started)
        }
    }

    private fun captureZoomState(scenario: ActivityScenario<ReaderActivity>): ReaderPageImageView.ZoomState? =
        displayedZoom(scenario)?.state

    private fun displayedZoom(scenario: ActivityScenario<ReaderActivity>): DisplayedZoom? {
        var displayed: DisplayedZoom? = null
        scenario.onActivity { displayed = displayedZoom(it) }
        return displayed
    }

    /** Reads the real image child, never captureState's pendingRestore fallback. Called on the UI thread. */
    private fun displayedZoom(activity: ReaderActivity): DisplayedZoom? {
        val state = activity.viewModel.state.value
        val viewer = state.viewer as? PagerViewer ?: return null
        val adapter = viewer.pager.adapter as? PagerViewerAdapter ?: return null
        val selected = adapter.items.getOrNull(viewer.pager.currentItem) as? ReaderPage ?: return null
        if (selected.chapter !== state.currentChapter || selected.number != state.currentPage) return null
        val holder = viewer.pager.children.filterIsInstance<PagerPageHolder>()
            .firstOrNull { it.page === selected } ?: return null
        val image = holder.children.filterIsInstance<SubsamplingScaleImageView>().singleOrNull() ?: return null
        val bounds = Rect()
        if (!image.isReady || !image.isImageLoaded || !image.getGlobalVisibleRect(bounds) || bounds.isEmpty) return null
        // currentPage changes before a smooth pager movement finishes. A partly visible next
        // page has moving local touch coordinates, so two screen taps are not yet a double tap.
        val viewport = Rect()
        if (!viewer.pager.getGlobalVisibleRect(viewport) || bounds != viewport) return null
        val center = image.center ?: return null
        return DisplayedZoom(
            ReaderPageImageView.ZoomState(image.scale, center.x, center.y, image.sWidth, image.sHeight),
            bounds,
            System.identityHashCode(image),
        )
    }

    private fun displayJson(displayed: DisplayedZoom) = JSONObject().put("ssivReady", true)
        .put("ssivImageLoaded", true).put("imageViewIdentity", displayed.imageViewIdentity)
        .put(
            "visibleRect",
            JSONArray(
                listOf(displayed.bounds.left, displayed.bounds.top, displayed.bounds.right, displayed.bounds.bottom),
            ),
        )

    private fun zoomJson(state: ReaderPageImageView.ZoomState?): Any = state?.let {
        JSONObject().put("scale", it.scale).put("centerX", it.centerX).put("centerY", it.centerY)
            .put("sourceWidth", it.sWidth).put("sourceHeight", it.sHeight)
    } ?: JSONObject.NULL

    private suspend fun touch(x: Float, y: Float, duration: Long, endY: Float = y): LongRange {
        val down = SystemClock.uptimeMillis()
        fun inject(action: Int, positionY: Float): Long {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, positionY, 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                check(instrumentation.uiAutomation.injectInputEvent(event, true)) { "Touch injection rejected" }
                return event.eventTime
            } finally {
                event.recycle()
            }
        }
        val start = inject(MotionEvent.ACTION_DOWN, y)
        var released = false
        try {
            repeat(5) { step ->
                delay(duration / 5)
                if (endY != y) inject(MotionEvent.ACTION_MOVE, y + (endY - y) * (step + 1) / 5)
            }
            val end = inject(MotionEvent.ACTION_UP, endY)
            released = true
            return start..end
        } finally {
            if (!released) inject(MotionEvent.ACTION_CANCEL, endY)
        }
    }

    private fun assertIdle() {
        assertTrue("Translation queue must be empty", Injekt.get<TranslationManager>().queueState.value.isEmpty())
        assertTrue("Download queue must be empty", Injekt.get<DownloadManager>().queueState.value.isEmpty())
        assertEquals("Translation work must be idle", 0, TranslationBusy.active.value)
    }

    private fun assertFilesUnchanged(fixture: Fixture) {
        if (fixture.directory.isDirectory) {
            assertTrue(PageTranslator(context).isChapterTranslated(checkNotNull(UniFile.fromFile(fixture.directory))))
        }
        val after = fileSnapshot(fixture.directory)
        assertEquals("Rotation changed the set of stored files", fixture.baseline.keys, after.keys)
        fixture.baseline.forEach { (name, bytes) -> assertArrayEquals("Rotation changed $name", bytes, after[name]) }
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

    private fun sample(number: Int, translated: Boolean): Bitmap =
        Bitmap.createBitmap(900, 1800, Bitmap.Config.ARGB_8888).also { bitmap ->
            Canvas(bitmap).apply {
                drawColor(if (translated) Color.rgb(180, 210 - number * 10, 240) else Color.WHITE)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 90f
                }
                drawText("${if (translated) "Result" else "Source"} $number", 100f, 400f, paint)
                drawRect(100f, 800f, 800f, 1000f + number * 70, paint)
            }
        }

    @Test
    fun preloadedArchiveSplitStaysWithItsChapterAfterListJump() =
        checkPreloadedSplitAfterChapterJump(ReadingMode.LEFT_TO_RIGHT)

    @Test
    fun rtlPreloadedArchiveSplitStaysWithItsChapterAfterListJump() =
        checkPreloadedSplitAfterChapterJump(ReadingMode.RIGHT_TO_LEFT)

    @Test
    fun liveWidePageSettingsTogglePager() = checkLiveWidePageSettingsToggle(ReadingMode.LEFT_TO_RIGHT)

    @Test
    fun liveWidePageSettingsToggleWebtoon() = checkLiveWidePageSettingsToggle(ReadingMode.WEBTOON)

    @Test
    fun webtoonScrollThenImmediateLongPressOpensPageActions(): Unit = runBlocking {
        requireArchiveReaderActivity()
        fixture("webtoon-scroll-long-press", archive = true, readingMode = ReadingMode.WEBTOON) { fixture, report ->
            report.remove("pagerNavigationEntryPoint")
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                waitForWebtoonPage(scenario, fixture.chapterId, 1, report)
                scenario.onActivity { activity ->
                    val viewer = activity.viewModel.state.value.viewer as WebtoonViewer
                    viewer.moveToPage(checkNotNull(activity.viewModel.state.value.currentChapter?.pages)[1])
                    activity.hideMenu()
                }
                val page = waitForWebtoonPage(scenario, fixture.chapterId, 2, report)
                waitFor("webtoon page movement settled") {
                    var idle = false
                    scenario.onActivity {
                        idle = (it.viewModel.state.value.viewer as WebtoonViewer).recycler.scrollState == 0
                    }
                    idle
                }
                var x = 0f
                var startY = 0f
                var endY = 0f
                var initialTop = 0
                scenario.onActivity { activity ->
                    val viewer = activity.viewModel.state.value.viewer as WebtoonViewer
                    val origin = IntArray(2).also(viewer.recycler::getLocationOnScreen)
                    x = origin[0] + viewer.recycler.width * 0.5f
                    startY = origin[1] + viewer.recycler.height * 0.65f
                    endY = origin[1] + viewer.recycler.height * 0.55f
                    initialTop = IntArray(2).also(checkNotNull(webtoonImage(viewer, page))::getLocationOnScreen)[1]
                }

                val drag = touch(x, startY, 250, endY)
                val hold = touch(x, endY, ViewConfiguration.getLongPressTimeout().toLong() + 150)
                val gap = hold.first - drag.last
                report.put("scrollToHoldGapMs", gap)
                assertTrue(
                    "Hold must follow scroll release immediately",
                    gap in 0..ViewConfiguration.getDoubleTapTimeout(),
                )
                scenario.onActivity { activity ->
                    val state = activity.viewModel.state.value
                    val image = checkNotNull(webtoonImage(state.viewer as WebtoonViewer, page))
                    val distance = initialTop - IntArray(2).also(image::getLocationOnScreen)[1]
                    report.put("scrollDistancePx", distance)
                    assertTrue("Touch must scroll the displayed page", distance > 0)
                    assertEquals("Scroll must keep page 2 selected", 2, state.currentPage)
                }
                waitFor("page actions after scrolling") {
                    var selected = false
                    scenario.onActivity {
                        selected =
                            (it.viewModel.state.value.dialog as? ReaderViewModel.Dialog.PageActions)?.page === page
                    }
                    selected
                }
                checkOnlineReaderAction(
                    context.packageName,
                    context.stringResource(MR.strings.action_save),
                    context.stringResource(MR.strings.reader_show_original),
                    click = false,
                    beforeClick = {},
                )
                report.put("scrollThenLongPressPageActionsVisible", true)
            }
        }
    }

    @Test
    fun detachedWebtoonTapDoesNotCrashMeasuringProgressIndicator(): Unit = runBlocking {
        requireArchiveReaderActivity()
        fixture("webtoon-detached-tap", archive = true, readingMode = ReadingMode.WEBTOON) { fixture, report ->
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                waitForWebtoonPage(scenario, fixture.chapterId, 1, report)
                // Disable RecyclerView's view cache and jump to the last page so the upper holder goes through
                // recycle() (which restores progressContainer.isVisible = true); scrolling up after detach then
                // forces LinearLayoutManager.layoutChunk to measure an unattached ReaderProgressIndicator.
                scenario.onActivity { activity ->
                    val state = activity.viewModel.state.value
                    val viewer = state.viewer as WebtoonViewer
                    viewer.recycler.setItemViewCacheSize(0)
                    viewer.moveToPage(checkNotNull(state.currentChapter?.pages).last())
                }
                waitForWebtoonPage(scenario, fixture.chapterId, PAGE_COUNT, report)
                var dispatched = false
                val tapCount = java.util.concurrent.atomic.AtomicInteger(0)
                val tapAttached = java.util.concurrent.atomic.AtomicBoolean(true)
                val scrollError = java.util.concurrent.atomic.AtomicReference<Throwable?>()
                scenario.onActivity { activity ->
                    val viewer = activity.viewModel.state.value.viewer as WebtoonViewer
                    val root = viewer.getView()
                    val recycler = viewer.recycler
                    val originalTap = recycler.tapListener
                    recycler.tapListener = { ev ->
                        tapCount.incrementAndGet()
                        tapAttached.set(recycler.isAttachedToWindow)
                        try {
                            originalTap?.invoke(ev)
                        } catch (t: Throwable) {
                            scrollError.set(t)
                            throw t
                        }
                    }
                    val origin = IntArray(2)
                    recycler.getLocationOnScreen(origin)
                    val tapX = origin[0] + recycler.width * 0.1f
                    val tapY = origin[1] + recycler.height * 0.5f
                    val downTime = SystemClock.uptimeMillis()
                    val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, tapX, tapY, 0)
                    val up = MotionEvent.obtain(downTime, downTime + 20L, MotionEvent.ACTION_UP, tapX, tapY, 0)
                    try {
                        root.dispatchTouchEvent(down)
                        root.dispatchTouchEvent(up)
                    } finally {
                        down.recycle()
                        up.recycle()
                    }
                    dispatched = true
                    // Detach and destroy before GestureDetector delivers the delayed onSingleTapConfirmed.
                    (root.parent as? ViewGroup)?.removeView(root)
                    viewer.destroy()
                }
                assertTrue(dispatched)
                delay(ViewConfiguration.getDoubleTapTimeout().toLong() + 300L)
                instrumentation.waitForIdleSync()
                report.put("detachedTapCount", tapCount.get())
                    .put("detachedTapAttached", tapAttached.get())
                    .put("detachedScrollError", scrollError.get()?.toString())
                assertEquals("Detached viewer must not invoke delayed tapListener", 0, tapCount.get())
                report.put("detachedTapSurvived", true)
            }
        }
    }

    private fun checkLiveWidePageSettingsToggle(mode: ReadingMode): Unit = runBlocking {
        requireArchiveReaderActivity()
        val web = mode == ReadingMode.WEBTOON
        fixture("wide-settings", archive = true, readingMode = mode, rotateWidePages = true) { fixture, report ->
            report.put("readingMode", mode.name)
            val file = File(checkNotNull(fixture.directory.parentFile), "Wide settings.cbz")
            seedSplitCoverArchive(file, fixture, width = 1201)
            val map = ArchiveFixtureMapping(file)
            withArchiveNeighbor(fixture, file) { neighbor ->
                val prefs = Injekt.get<ReaderPreferences>()
                val split = if (web) prefs.dualPageSplitWebtoon else prefs.dualPageSplitPaged
                val rotate = if (web) prefs.dualPageRotateToFitWebtoon else prefs.dualPageRotateToFit
                val splitInvert = if (web) prefs.dualPageInvertWebtoon else prefs.dualPageInvertPaged
                val rotateInvert = if (web) prefs.dualPageRotateToFitInvertWebtoon else prefs.dualPageRotateToFitInvert
                val siblingSplit = if (web) prefs.dualPageSplitPaged else prefs.dualPageSplitWebtoon
                val siblingRotate = if (web) prefs.dualPageRotateToFit else prefs.dualPageRotateToFitWebtoon
                val preserved = listOf(
                    splitInvert.get(),
                    rotateInvert.get(),
                    siblingSplit.get(),
                    siblingRotate.get(),
                )
                ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                    if (web) {
                        waitForWebtoonPage(scenario, fixture.chapterId, 1, report)
                    } else {
                        ready(scenario, expectedPage = 1, archive = true, chapterId = fixture.chapterId)
                    }
                    chooseChapterFromReaderList(scenario, neighbor.name)

                    fun observe(): Triple<Int, Int, Int>? {
                        var result: Triple<Int, Int, Int>? = null
                        scenario.onActivity { activity ->
                            val state = activity.viewModel.state.value
                            report.put("observedFixtureChapter", state.currentChapter?.chapter?.id == neighbor.id)
                                .put("observedCurrentPage", state.currentPage)
                            val page = state.currentChapter?.takeIf { it.chapter.id == neighbor.id }
                                ?.pages?.firstOrNull() ?: return@onActivity
                            val image = when (val viewer = state.viewer) {
                                is WebtoonViewer -> webtoonImage(viewer, page)
                                is PagerViewer -> splitImageView(viewer, page)
                                else -> null
                            }
                            report.put("observedImageSize", image?.let { "${it.sWidth}x${it.sHeight}" } ?: "unmounted")
                            (state.viewer as? WebtoonViewer)?.let { viewer ->
                                val layout = viewer.recycler.layoutManager as WebtoonLayoutManager
                                report.put("observedViewerRotate", viewer.config.dualPageRotateToFit)
                                    .put("observedViewerSplit", viewer.config.dualPageSplit)
                                    .put("observedFirstVisible", layout.findFirstVisibleItemPosition())
                                    .put("observedEndVisible", layout.findLastEndVisibleItemPosition())
                            }
                            if (image?.isReady != true || !image.isImageLoaded) return@onActivity
                            val inserts = (state.viewer as? PagerViewer)?.let { viewer ->
                                (viewer.pager.adapter as? PagerViewerAdapter)?.items
                                    ?.count { (it as? InsertPage)?.parent === page }
                            } ?: 0
                            result = Triple(image.sWidth, image.sHeight, inserts)
                        }
                        return result
                    }

                    fun assertPreserved() {
                        assertEquals(
                            preserved,
                            listOf(
                                splitInvert.get(),
                                rotateInvert.get(),
                                siblingSplit.get(),
                                siblingRotate.get(),
                            ),
                        )
                    }

                    waitFor("initial rotated 800x1201") { observe() == Triple(800, 1201, 0) }
                    assertFalse(split.get())
                    assertTrue(rotate.get())

                    // Rotate ON -> tap Split ON: clears rotate and splits live.
                    toggleReaderSettingInSheet(
                        scenario,
                        context.stringResource(MR.strings.pref_dual_page_split),
                    ) { split.get() }
                    assertFalse("Selecting split must clear rotate", rotate.get())
                    assertPreserved()
                    val splitExpected = if (web) Triple(601, 1600, 0) else Triple(600, 800, 1)
                    waitFor("live split geometry $splitExpected") { observe() == splitExpected }
                    report.put("afterSplitDisplay", observe().toString())
                    if (web) {
                        report.put("firstVisibleWhileSplit", report.getInt("observedFirstVisible"))
                            .put("endVisibleWhileSplit", report.getInt("observedEndVisible"))
                    }

                    // Split ON -> tap Rotate ON: clears split and restores rotated live.
                    toggleReaderSettingInSheet(
                        scenario,
                        context.stringResource(MR.strings.pref_page_rotate),
                    ) { rotate.get() }
                    assertFalse("Selecting rotate must clear split", split.get())
                    assertPreserved()
                    waitFor("live rotated geometry after reverse toggle") { observe() == Triple(800, 1201, 0) }
                    report.put("afterReverseRotateDisplay", observe().toString())
                }
                waitFor("wide-settings archive mapping released") { map.count() == 0 }
            }
        }
    }

    private suspend fun toggleReaderSettingInSheet(
        scenario: ActivityScenario<ReaderActivity>,
        label: String,
        tabLabel: String? = null,
        committed: () -> Boolean,
    ) {
        scenario.onActivity { it.showMenu() }
        clickVisibleReaderControl(context.stringResource(MR.strings.action_settings))
        suspend fun findScrollViewport(): Rect {
            var viewport: Rect? = null
            waitFor("scrollable reader settings dialog") {
                val roots = accessibilityRoots(instrumentation.uiAutomation)
                try {
                    roots.filter { it.packageName == context.packageName }
                        .forEach { root -> settingsScrollBounds(root)?.let { viewport = it } }
                } finally {
                    roots.forEach(AccessibilityNodeInfo::recycle)
                }
                viewport != null
            }
            return checkNotNull(viewport)
        }
        var viewport = findScrollViewport()
        if (tabLabel != null) {
            clickVisibleReaderControl(tabLabel)
            delay(350)
            viewport = findScrollViewport()
        }
        clickVisibleReaderControl(label, scrollArea = viewport)
        waitFor("reader setting '$label' committed") { committed() }
        instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        waitFor("reader settings dismissed") {
            var closed = false
            scenario.onActivity {
                closed = it.viewModel.state.value.dialog !is ReaderViewModel.Dialog.Settings
            }
            closed
        }
        scenario.onActivity { it.hideMenu() }
    }

    @Test
    fun oddWidthLtrSplitPreservesBothDisplayedHalves() =
        checkPreloadedSplitAfterChapterJump(ReadingMode.LEFT_TO_RIGHT, coverWidth = 1201)

    @Test
    fun oddWidthRtlSplitPreservesBothDisplayedHalves() =
        checkPreloadedSplitAfterChapterJump(ReadingMode.RIGHT_TO_LEFT, coverWidth = 1201)

    private fun checkPreloadedSplitAfterChapterJump(mode: ReadingMode, coverWidth: Int = 1200): Unit = runBlocking {
        requireArchiveReaderActivity()
        val step = if (mode == ReadingMode.RIGHT_TO_LEFT) -1 else 1
        val leftWidth = coverWidth / 2
        val rightWidth = coverWidth - leftWidth
        val halfWidths = leftWidth..rightWidth
        val expectedWidths = if (step > 0) listOf(leftWidth, rightWidth) else listOf(rightWidth, leftWidth)
        fixture("archive-split-list", archive = true, readingMode = mode, splitWidePages = true) { fixture, report ->
            report.put("readingMode", mode.name)
                .put("splitCoverWidth", coverWidth)
                .put("displayEvidence", "Visible SSIV decode, archive stream bytes and reader window pixels")
            val directory = checkNotNull(fixture.directory.parentFile)
            val split = File(directory, "Split.cbz")
            val away = File(directory, "Away.cbz")
            val spread = seedSplitCoverArchive(split, fixture, coverWidth).first()
            val awayImages = seedPlainArchive(away, firstSample = PAGE_COUNT + 1)
            val splitMap = ArchiveFixtureMapping(split)
            val awayMap = ArchiveFixtureMapping(away)
            val originalMap = ArchiveFixtureMapping(fixture.directory)
            withArchiveNeighbor(fixture, split) { splitChapter ->
                withArchiveNeighbor(fixture, away, chapterNumber = 3) { awayChapter ->
                    ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                        val reader = ready(scenario, expectedPage = 1, archive = true, chapterId = fixture.chapterId)
                        scenario.onActivity {
                            val state = it.viewModel.state.value
                            val pages = checkNotNull(state.currentChapter?.pages)
                            checkNotNull(state.viewer).moveToPage(pages.last())
                        }
                        ready(scenario, expectedPage = PAGE_COUNT, archive = true, chapterId = fixture.chapterId)
                        var usedTransition = false
                        waitFor("the neighboring wide cover to prepare its split image offscreen") {
                            var decoded = false
                            scenario.onActivity {
                                val state = it.viewModel.state.value
                                val viewer = state.viewer as PagerViewer
                                val chapters = state.viewerChapters
                                val next = chapters?.nextChapter
                                val cover = next?.pages?.firstOrNull()
                                val adapter = viewer.pager.adapter as PagerViewerAdapter
                                val index = viewer.pager.currentItem
                                val adjacent = adapter.items.getOrNull(index + step)
                                val image = cover?.let { page -> splitImageView(viewer, page) }
                                val current = adapter.items.getOrNull(index)
                                if (!usedTransition && cover != null && next?.chapter?.id == splitChapter.id &&
                                    adjacent is ChapterTransition.Next && adjacent.to === next
                                ) {
                                    usedTransition = true
                                    viewer.moveToNext()
                                }
                                report.put(
                                    "offscreenWideCoverObservation",
                                    JSONObject().put("enteredTransition", usedTransition)
                                        .put("nextChapterMatchesSplit", next?.chapter?.id == splitChapter.id)
                                        .put("adjacentItem", splitObservation(adjacent))
                                        .put("coverWidth", image?.sWidth)
                                        .put("coverHeight", image?.sHeight),
                                )
                                // The underlying split has run once the offscreen image's dimensions are known.
                                // The view can defer drawing its base layer until it becomes visible.
                                decoded = state.currentChapter?.chapter?.id == fixture.chapterId &&
                                    next?.chapter?.id == splitChapter.id && cover != null &&
                                    (!usedTransition || (current is ChapterTransition.Next && current.to === next)) &&
                                    adjacent === cover && image != null && image.sWidth in halfWidths &&
                                    image.sHeight == 800
                            }
                            decoded
                        }
                        report.put("neighborWideCoverDecodedOffscreen", true)

                        chooseChapterFromReaderList(scenario, awayChapter.name)
                        var upcomingAwayPage: Any? = null
                        var awaySecondPage: ReaderPage? = null
                        waitFor("the chapter list jump to select Away's own first pager item") {
                            var onAwayCover = false
                            scenario.onActivity {
                                val state = it.viewModel.state.value
                                val viewer = state.viewer as PagerViewer
                                val items = (viewer.pager.adapter as PagerViewerAdapter).items
                                val index = viewer.pager.currentItem
                                val current = items.getOrNull(index)
                                val following = items.getOrNull(index + step)
                                val chapter = state.currentChapter
                                val cover = chapter?.pages?.firstOrNull()
                                report.put(
                                    "awayPagerObservation",
                                    JSONObject().put("activeChapterNumber", chapter?.chapter?.chapter_number)
                                        .put("activePage", state.currentPage)
                                        .put("selectedItem", splitObservation(current))
                                        .put("followingItem", splitObservation(following)),
                                )
                                onAwayCover = chapter?.chapter?.id == awayChapter.id && cover != null &&
                                    current === cover
                                if (onAwayCover) {
                                    upcomingAwayPage = following
                                    awaySecondPage = chapter?.pages?.getOrNull(1)
                                }
                            }
                            onAwayCover
                        }
                        val expectedSecond = checkNotNull(awaySecondPage)
                        report.put(
                            "foreignSplitAfterAwayCover",
                            (upcomingAwayPage as? InsertPage)?.parent?.chapter?.chapter?.id == splitChapter.id,
                        )
                        assertSame(
                            "Away's next pager item must be its own second page",
                            expectedSecond,
                            upcomingAwayPage,
                        )
                        val selected = ready(scenario, expectedPage = 1, archive = true, chapterId = awayChapter.id)
                        assertSame(reader, selected)
                        assertArchivePage(selected, awayImages.first(), 1, awayMap)
                        var nextItem: Any? = null
                        scenario.onActivity {
                            val viewer = it.viewModel.state.value.viewer as PagerViewer
                            val adapter = viewer.pager.adapter as PagerViewerAdapter
                            viewer.moveToNext()
                            nextItem = adapter.items.getOrNull(viewer.pager.currentItem)
                        }
                        assertSame("The away chapter must advance to its own second page", expectedSecond, nextItem)
                        val second = ready(scenario, expectedPage = 2, archive = true, chapterId = awayChapter.id)
                        assertArchivePage(second, awayImages[1], 2, awayMap)

                        chooseChapterFromReaderList(scenario, splitChapter.name)
                        var firstWidth = 0
                        var firstRegion: Rect? = null
                        waitFor("the split chapter's own cover and one following half") {
                            scenario.onActivity {
                                val state = it.viewModel.state.value
                                val chapter = state.currentChapter
                                val cover = chapter?.pages?.firstOrNull()
                                val viewer = state.viewer as PagerViewer
                                val index = viewer.pager.currentItem
                                val items = (viewer.pager.adapter as PagerViewerAdapter).items
                                val half = items.getOrNull(index + step) as? InsertPage
                                if (chapter?.chapter?.id == splitChapter.id && cover != null &&
                                    items.getOrNull(index) === cover && half?.parent === cover &&
                                    items.count { (it as? InsertPage)?.parent === cover } == 1
                                ) {
                                    decodedHalf(viewer, cover, halfWidths)?.let { image ->
                                        firstRegion = visibleSplitRegion(viewer, image)
                                        firstWidth = image.sWidth
                                    }
                                }
                            }
                            firstRegion != null
                        }
                        val firstColor = if (coverWidth % 2 != 0) {
                            runCatching { windowPixel(reader.window, checkNotNull(firstRegion)) }
                        } else {
                            null
                        }
                        scenario.onActivity { (it.viewModel.state.value.viewer as PagerViewer).moveToNext() }
                        var shownHalf: InsertPage? = null
                        var sampleRegion: Rect? = null
                        var secondWidth = 0
                        waitFor("the split chapter's own second half decoded in the viewport") {
                            scenario.onActivity {
                                val state = it.viewModel.state.value
                                val viewer = state.viewer as PagerViewer
                                val items = (viewer.pager.adapter as PagerViewerAdapter).items
                                val half = items.getOrNull(viewer.pager.currentItem) as? InsertPage
                                val image = half?.let { page -> decodedHalf(viewer, page, halfWidths) }
                                val region = image?.let { visibleSplitRegion(viewer, it) }
                                if (state.currentChapter?.chapter?.id == splitChapter.id &&
                                    half != null && half.parent === state.currentChapter?.pages?.firstOrNull() &&
                                    image != null && region != null
                                ) {
                                    shownHalf = half
                                    secondWidth = image.sWidth
                                    report.put("displayedHalfWidth", image.sWidth)
                                        .put("displayedHalfHeight", image.sHeight)
                                    sampleRegion = region
                                }
                            }
                            shownHalf != null
                        }
                        splitMap.requireMapped("The visible half belongs to the active split archive")
                        val half = checkNotNull(shownHalf)
                        val underlying = checkNotNull(half.displayStream)().use { it.readBytes() }
                        assertArrayEquals(spread, underlying)
                        val actualWidths = listOf(firstWidth, secondWidth)
                        report.put("splitHalfWidths", JSONArray(actualWidths))
                        assertEquals(
                            "The two rendered halves must cover the source width",
                            expectedWidths,
                            actualWidths,
                        )
                        firstColor?.getOrThrow()?.let { color ->
                            report.put("firstHalfCenterArgb", color)
                            assertRenderedColor(
                                "First half must follow reading order",
                                if (step > 0) Color.CYAN else Color.YELLOW,
                                color,
                            )
                        }
                        val color = windowPixel(reader.window, checkNotNull(sampleRegion))
                        report.put("displayedHalfCenterArgb", color)
                        assertRenderedColor(
                            "Second half must follow reading order",
                            if (step > 0) Color.YELLOW else Color.CYAN,
                            color,
                        )
                        report.put("awayChapterSecondPageVerified", true).put("oneOwnedHalfDecoded", true)
                            .put("displayedHalfCenterColorVerified", true)
                    }
                }
            }
            waitFor("the three split navigation archives released") {
                originalMap.count() == 0 && splitMap.count() == 0 && awayMap.count() == 0
            }
            report.put("allSplitNavigationMappingsReleased", true)
        }
    }

    private suspend fun chooseChapterFromReaderList(scenario: ActivityScenario<ReaderActivity>, name: String) {
        scenario.onActivity { it.showMenu() }
        clickVisibleReaderControl(context.stringResource(MR.strings.reader_chapter_list))
        clickVisibleReaderControl(name)
    }

    private fun decodedHalf(
        viewer: PagerViewer,
        page: ReaderPage,
        widths: IntRange = 600..600,
    ): SubsamplingScaleImageView? = splitImageView(viewer, page)?.takeIf {
        it.isReady && it.isImageLoaded && it.sWidth in widths && it.sHeight == 800
    }

    private fun visibleSplitRegion(viewer: PagerViewer, image: SubsamplingScaleImageView): Rect? {
        val viewport = Rect()
        val bounds = Rect()
        if (!viewer.pager.getGlobalVisibleRect(viewport) || !image.getGlobalVisibleRect(bounds) || bounds != viewport) {
            return null
        }
        val position = IntArray(2).also(image::getLocationInWindow)
        val x = position[0] + image.width / 2
        val y = position[1] + image.height / 2
        return Rect(x, y, x + 1, y + 1)
    }

    private fun assertRenderedColor(message: String, expected: Int, actual: Int) {
        // The split path encodes JPEG, so allow rounding near the solid fixture color.
        assertTrue(
            message,
            Color.alpha(actual) == 255 && abs(Color.red(actual) - Color.red(expected)) <= 12 &&
                abs(Color.green(actual) - Color.green(expected)) <= 12 &&
                abs(Color.blue(actual) - Color.blue(expected)) <= 12,
        )
    }

    private fun splitImageView(viewer: PagerViewer, page: ReaderPage): SubsamplingScaleImageView? =
        viewer.pager.children.filterIsInstance<PagerPageHolder>().firstOrNull { it.page === page }
            ?.children?.filterIsInstance<SubsamplingScaleImageView>()?.singleOrNull()

    private fun splitObservation(item: Any?): JSONObject {
        val page = item as? ReaderPage
        val transition = item as? ChapterTransition
        return JSONObject().put("kind", item?.javaClass?.simpleName)
            .put("pageIndex", page?.index)
            .put("ownerChapterNumber", page?.chapter?.chapter?.chapter_number)
            .put("transitionTargetChapterNumber", transition?.to?.chapter?.chapter_number)
    }

    private fun seedSplitCoverArchive(file: File, fixture: Fixture, width: Int = 1200): List<ByteArray> {
        val wide = Bitmap.createBitmap(width, 800, Bitmap.Config.ARGB_8888)
        val cover = try {
            Canvas(wide).apply {
                drawColor(Color.CYAN)
                val paint = Paint().apply { color = Color.YELLOW }
                drawRect((width / 2).toFloat(), 0f, width.toFloat(), 800f, paint)
                if (width % 2 != 0) {
                    paint.color = Color.WHITE
                    drawRect((width / 2).toFloat(), 0f, (width / 2 + 48).toFloat(), 800f, paint)
                }
            }
            png(wide)
        } finally {
            wide.recycle()
        }
        val pages = listOf(cover) + fixture.originals.drop(1)
        writeFixtureZip(file, pages.mapIndexed { index, bytes -> pageName(index) to bytes })
        return pages
    }

    private suspend fun windowPixel(window: Window, region: Rect): Int {
        val sample = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        val pixel = CompletableDeferred<Result<Int>>()
        try {
            PixelCopy.request(window, region, sample, { status ->
                pixel.complete(
                    runCatching {
                        try {
                            check(status == PixelCopy.SUCCESS) { "Reader window pixel copy failed ($status)" }
                            sample.getPixel(0, 0)
                        } finally {
                            sample.recycle()
                        }
                    },
                )
            }, Handler(Looper.getMainLooper()))
        } catch (failure: Throwable) {
            sample.recycle()
            throw failure
        }
        return withTimeout(5_000) { pixel.await().getOrThrow() }
    }

    @Test
    fun oddWidthWebtoonSplitPreservesMergedOrderAndMarker(): Unit = runBlocking {
        requireArchiveReaderActivity()
        fixture(
            "odd-split-webtoon",
            archive = true,
            readingMode = ReadingMode.WEBTOON,
            splitWidePages = true,
        ) { fixture, report ->
            report.remove("pagerNavigationEntryPoint")
            report.put("displayEvidence", "Visible Webtoon SSIV geometry and three reader window pixels")
            val file = File(checkNotNull(fixture.directory.parentFile), "Odd split webtoon.cbz")
            val spread = seedSplitCoverArchive(file, fixture, width = 1201).first()
            val map = ArchiveFixtureMapping(file)
            withArchiveNeighbor(fixture, file) { neighbor ->
                ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                    waitForWebtoonPage(scenario, fixture.chapterId, 1, report)
                    chooseChapterFromReaderList(scenario, neighbor.name)
                    scenario.onActivity { it.hideMenu() }
                    waitFor("reader menu is hidden") {
                        var hidden = false
                        scenario.onActivity { hidden = !it.viewModel.state.value.menuVisible }
                        hidden
                    }
                    delay(500)
                    val page = waitForWebtoonPage(scenario, neighbor.id, 1, report)
                    lateinit var window: Window
                    var width = 0
                    var height = 0
                    scenario.onActivity {
                        window = it.window
                        val viewer = it.viewModel.state.value.viewer as WebtoonViewer
                        val image = webtoonImage(viewer, page)
                        width = image?.sWidth ?: 0
                        height = image?.sHeight ?: 0
                    }
                    report.put("mergedWidth", width).put("mergedHeight", height)
                    assertEquals("Webtoon must retain the wider half's column", 601, width)
                    assertEquals("Webtoon must stack two full-height halves", 1600, height)
                    map.requireMapped("The active Webtoon archive owns its source page")
                    assertArrayEquals(spread, checkNotNull(page.displayStream)().use { it.readBytes() })

                    val marker = webtoonSourcePixel(scenario, window, page, 24f, 400f)
                    val upper = webtoonSourcePixel(scenario, window, page, 300f, 400f)
                    val lower = webtoonSourcePixel(scenario, window, page, 300f, 1200f)
                    report.put("markerArgb", marker).put("upperHalfArgb", upper).put("lowerHalfArgb", lower)
                    assertRenderedColor("The fold marker remains on the upper right half", Color.WHITE, marker)
                    assertRenderedColor("The Webtoon upper half is the original right side", Color.YELLOW, upper)
                    assertRenderedColor("The Webtoon lower half is the original left side", Color.CYAN, lower)
                }
                waitFor("odd-split Webtoon archive mapping released") { map.count() == 0 }
            }
            report.put("oddWebtoonArchiveMappingReleased", true)
        }
    }

    private suspend fun webtoonSourcePixel(
        scenario: ActivityScenario<ReaderActivity>,
        window: Window,
        page: ReaderPage,
        sourceX: Float,
        sourceY: Float,
    ): Int {
        var region: Rect? = null
        waitFor("Webtoon source sample at $sourceX,$sourceY is visible") {
            scenario.onActivity {
                val viewer = it.viewModel.state.value.viewer as WebtoonViewer
                val image = webtoonImage(viewer, page) ?: return@onActivity
                val point = image.sourceToViewCoord(sourceX, sourceY) ?: return@onActivity
                val screen = IntArray(2).also(image::getLocationOnScreen)
                val bounds = Rect()
                val x = point.x.toInt()
                val y = point.y.toInt()
                if (image.getGlobalVisibleRect(bounds) && bounds.contains(screen[0] + x, screen[1] + y)) {
                    val position = IntArray(2).also(image::getLocationInWindow)
                    val left = position[0] + x
                    val top = position[1] + y
                    region = Rect(left, top, left + 1, top + 1)
                } else {
                    val viewport = Rect()
                    if (viewer.recycler.getGlobalVisibleRect(viewport)) {
                        viewer.recycler.scrollBy(0, screen[1] + y - viewport.centerY())
                    }
                }
            }
            region != null
        }
        return windowPixel(window, checkNotNull(region))
    }

    private fun webtoonImage(viewer: WebtoonViewer, page: ReaderPage): SubsamplingScaleImageView? {
        val position = (viewer.recycler.adapter as WebtoonAdapter).items.indexOf(page)
        if (position < 0) return null
        val frame = viewer.recycler.findViewHolderForAdapterPosition(position)?.itemView as? ReaderPageImageView
        return frame?.children?.filterIsInstance<SubsamplingScaleImageView>()?.singleOrNull()
    }

    @Test
    fun webtoonOffCenterPinchKeepsFocalXAndSupportsTwoFingerPanAndHandoff(): Unit = runBlocking {
        requireArchiveReaderActivity()
        fixture("webtoon-pinch-focal", archive = true, readingMode = ReadingMode.WEBTOON) { fixture, report ->
            report.remove("pagerNavigationEntryPoint")
            report.put("displayEvidence", "Visible Webtoon SSIV source X mapped via actual View matrices; X-axis only")
            val stages = JSONObject()
                .put("stationaryPinch", JSONObject().put("measured", false))
                .put("twoFingerHorizontalPan", JSONObject().put("measured", false))
                .put("oneFingerLiftHandoff", JSONObject().put("measured", false))
                .put("oneFingerHorizontalDrag", JSONObject().put("measured", false))
            val pinch = JSONObject().put("axesMeasured", "X_ONLY").put("verticalScrollOrFocalYMeasured", false)
                .put("pointerIds", JSONArray(listOf(PINCH_LEFT_POINTER_ID, PINCH_RIGHT_POINTER_ID)))
                .put("stages", stages)
            report.put("webtoonPinch", pinch)

            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val page = waitForWebtoonPage(scenario, fixture.chapterId, 1, report)
                scenario.onActivity { it.hideMenu() }
                waitFor("webtoon idle, focused, and unscaled") {
                    var readyToPinch = false
                    scenario.onActivity { a ->
                        val state = a.viewModel.state.value
                        val r = (state.viewer as? WebtoonViewer)?.recycler ?: return@onActivity
                        readyToPinch = !state.menuVisible && a.hasWindowFocus() &&
                            r.scrollState == 0 && abs(r.scaleX - 1f) <= 0.001f
                    }
                    readyToPinch
                }

                val density = context.resources.displayMetrics.density
                val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
                val maxDrift = maxOf(8f, 5f * density)
                lateinit var imageRect: Rect
                var sourceX = 0f
                var sourceY = 0f
                var focusX = 0f
                var focusY = 0f
                var safeLeft = 0f
                var safeRight = 0f
                var startHalf = 0f
                var endHalf = 0f

                scenario.onActivity { activity ->
                    val viewer = activity.viewModel.state.value.viewer as WebtoonViewer
                    val image = checkNotNull(webtoonImage(viewer, page))
                    val bounds = focusedScreenBounds(activity, image)
                    imageRect = bounds
                    val w = bounds.width().toFloat()
                    focusX = bounds.left + w * 0.66f
                    focusY = bounds.top + bounds.height() * 0.50f
                    val margin = maxOf(16f, w * 0.03f)
                    safeLeft = bounds.left + margin
                    safeRight = bounds.right - margin
                    startHalf = w * 0.07f
                    val minSpan = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        ViewConfiguration.get(context).scaledMinimumScalingSpan.toFloat()
                    } else {
                        0f
                    }
                    endHalf = minOf(maxOf(w * 0.22f, minSpan * 0.70f), safeRight - focusX, focusX - safeLeft)
                    check(endHalf > startHalf && (endHalf - startHalf) * 2f > slop * 4f)
                    val inv = Matrix().also { check(viewToScreenMatrix(image).invert(it)) }
                    val local = floatArrayOf(focusX, focusY).also(inv::mapPoints)
                    val src = checkNotNull(image.viewToSourceCoord(local[0], local[1]))
                    check(src.x in 1f..(image.sWidth - 101f) && src.y in 1f..(image.sHeight - 1f))
                    sourceX = src.x
                    sourceY = src.y
                }

                val initial = observeWebtoonAnchor(scenario, page, sourceX, sourceY)
                assertTrue("Initial source anchor round-trip must match focusX", abs(initial.screenX - focusX) <= 1f)
                pinch.put("density", density).put("touchSlopPx", slop).put("maxFocalXDriftPx", maxDrift)
                    .put("focusScreenX", focusX).put("anchorSourceX", sourceX)
                    .put("initialScreenX", initial.screenX).put("initialScaleX", initial.scaleX)

                val injector = MultiTouchInjector(instrumentation)
                try {
                    // Stage 1: stationary right-of-center spread; right finger (ID 1) joins second and moves right.
                    val leftStart = PointF(focusX - startHalf, focusY)
                    val rightStart = PointF(focusX + startHalf, focusY)
                    val leftEnd = PointF(focusX - endHalf, focusY)
                    val rightEnd = PointF(focusX + endHalf, focusY)
                    injector.send(MotionEvent.ACTION_DOWN, PINCH_LEFT_POINTER_ID to leftStart)
                    delay(16)
                    val ptr1Down = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                    injector.send(ptr1Down, PINCH_LEFT_POINTER_ID to leftStart, PINCH_RIGHT_POINTER_ID to rightStart)
                    injector.moveTwo(
                        20,
                        PINCH_LEFT_POINTER_ID,
                        leftStart,
                        leftEnd,
                        PINCH_RIGHT_POINTER_ID,
                        rightStart,
                        rightEnd,
                    )

                    val afterPinch = observeWebtoonAnchor(scenario, page, sourceX, sourceY)
                    val effectiveScale = afterPinch.spanPx / initial.spanPx
                    val driftX = afterPinch.screenX - initial.screenX
                    val scaleOk = afterPinch.scaleX in 1.15f..3.0f && effectiveScale >= 1.15f
                    val focalOk = abs(driftX) <= maxDrift
                    stages.put(
                        "stationaryPinch",
                        JSONObject().put("measured", true).put("passed", scaleOk && focalOk)
                            .put("scaleX", afterPinch.scaleX).put("effectiveScaleX", effectiveScale)
                            .put("contentScreenX", afterPinch.screenX).put("focalXDriftPx", driftX)
                            .put("recyclerX", afterPinch.recyclerX),
                    )
                    assertTrue("Pinch scale=${afterPinch.scaleX} effective=$effectiveScale", scaleOk)
                    assertTrue("Focal-X drift=${driftX}px exceeds ${maxDrift}px (scale=${afterPinch.scaleX})", focalOk)

                    // Stage 2: constant-span two-finger horizontal pan left into unclamped headroom.
                    val w = imageRect.width().toFloat()
                    val maxTx = (afterPinch.recyclerWidth / 2f) * (afterPinch.scaleX - 1f)
                    val panDx = minOf(
                        w * 0.11f,
                        (maxTx + afterPinch.recyclerX).coerceAtLeast(0f) * 0.70f,
                        (leftEnd.x - safeLeft) * 0.80f,
                    )
                    check(panDx > slop * 1.25f) { "Insufficient two-finger pan headroom: $panDx" }
                    val leftPanned = PointF(leftEnd.x - panDx, focusY)
                    val rightPanned = PointF(rightEnd.x - panDx, focusY)
                    injector.moveTwo(
                        12,
                        PINCH_LEFT_POINTER_ID,
                        leftEnd,
                        leftPanned,
                        PINCH_RIGHT_POINTER_ID,
                        rightEnd,
                        rightPanned,
                    )

                    val afterPan = observeWebtoonAnchor(scenario, page, sourceX, sourceY)
                    val panShift = afterPan.screenX - afterPinch.screenX
                    val panTol = maxOf(12f, 8f * density)
                    val panOk = abs(panShift - (-panDx)) <= panTol && abs(afterPan.scaleX - afterPinch.scaleX) <= 0.05f
                    stages.put(
                        "twoFingerHorizontalPan",
                        JSONObject().put("measured", true).put("passed", panOk)
                            .put("requestedDxPx", -panDx).put("actualShiftXPx", panShift)
                            .put("scaleX", afterPan.scaleX).put("recyclerX", afterPan.recyclerX),
                    )
                    assertTrue("Two-finger pan requested=-$panDx actual=$panShift tol=$panTol", panOk)

                    // Stage 3: lift pointer 0 (index 0) leaving pointer 1 (now index 0) with no jump.
                    injector.send(
                        MotionEvent.ACTION_POINTER_UP,
                        PINCH_LEFT_POINTER_ID to leftPanned,
                        PINCH_RIGHT_POINTER_ID to rightPanned,
                    )
                    delay(32)
                    instrumentation.waitForIdleSync()

                    val afterLift = observeWebtoonAnchor(scenario, page, sourceX, sourceY)
                    val jumpPx = abs(afterLift.screenX - afterPan.screenX)
                    val maxJump = maxOf(6f, 4f * density)
                    val liftOk = jumpPx <= maxJump && abs(afterLift.scaleX - afterPan.scaleX) <= 0.02f
                    stages.put(
                        "oneFingerLiftHandoff",
                        JSONObject().put("measured", true).put("passed", liftOk)
                            .put("liftedPointerId", PINCH_LEFT_POINTER_ID).put("liftedPointerIndex", 0)
                            .put("remainingPointerId", PINCH_RIGHT_POINTER_ID)
                            .put("jumpPx", jumpPx).put("scaleX", afterLift.scaleX),
                    )
                    assertTrue("Pointer lift jump=${jumpPx}px exceeds ${maxJump}px", liftOk)

                    // Stage 4: drag remaining pointer 1 right into unclamped headroom; settle before ACTION_UP.
                    val dragDx = minOf(
                        w * 0.15f,
                        (maxTx - afterLift.recyclerX).coerceAtLeast(0f) * 0.70f,
                        (safeRight - rightPanned.x) * 0.85f,
                    )
                    check(dragDx > slop * 2f) { "Insufficient one-finger drag headroom: $dragDx" }
                    for (step in 1..12) {
                        delay(16)
                        val x = rightPanned.x + dragDx * step / 12
                        injector.send(MotionEvent.ACTION_MOVE, PINCH_RIGHT_POINTER_ID to PointF(x, focusY))
                    }
                    val finalRight = PointF(rightPanned.x + dragDx, focusY)
                    repeat(2) {
                        delay(50)
                        injector.send(MotionEvent.ACTION_MOVE, PINCH_RIGHT_POINTER_ID to finalRight)
                    }
                    instrumentation.waitForIdleSync()

                    val afterDrag = observeWebtoonAnchor(scenario, page, sourceX, sourceY)
                    val dragShift = afterDrag.screenX - afterLift.screenX
                    val minDrag = maxOf(16f, 12f * density)
                    val dragOk = dragShift >= minDrag && dragShift <= dragDx + panTol &&
                        abs(afterDrag.scaleX - afterLift.scaleX) <= 0.02f
                    stages.put(
                        "oneFingerHorizontalDrag",
                        JSONObject().put("measured", true).put("passed", dragOk)
                            .put("activePointerId", PINCH_RIGHT_POINTER_ID)
                            .put("requestedDxPx", dragDx).put("actualShiftXPx", dragShift)
                            .put("scaleX", afterDrag.scaleX),
                    )
                    injector.send(MotionEvent.ACTION_UP, PINCH_RIGHT_POINTER_ID to finalRight)
                    assertTrue("One-finger drag requested=$dragDx actual=$dragShift min=$minDrag", dragOk)
                } finally {
                    try {
                        injector.close()
                    } finally {
                        pinch.put("injectedEventCount", injector.injectedEventCount)
                            .put("inputStreamCleanlyTerminated", injector.terminatedCleanly)
                    }
                }
            }
        }
    }

    private data class WebtoonAnchor(
        val screenX: Float,
        val spanPx: Float,
        val scaleX: Float,
        val recyclerX: Float,
        val recyclerWidth: Int,
    )

    private fun observeWebtoonAnchor(
        scenario: ActivityScenario<ReaderActivity>,
        page: ReaderPage,
        sourceX: Float,
        sourceY: Float,
    ): WebtoonAnchor {
        lateinit var result: WebtoonAnchor
        scenario.onActivity { activity ->
            val viewer = activity.viewModel.state.value.viewer as WebtoonViewer
            val recycler = viewer.recycler
            val image = checkNotNull(webtoonImage(viewer, page))
            val a = checkNotNull(image.sourceToViewCoord(sourceX, sourceY))
            val b = checkNotNull(image.sourceToViewCoord(sourceX + 100f, sourceY))
            val pts = floatArrayOf(a.x, a.y, b.x, b.y).also(viewToScreenMatrix(image)::mapPoints)
            result = WebtoonAnchor(pts[0], pts[2] - pts[0], recycler.scaleX, recycler.x, recycler.width)
        }
        return result
    }

    private fun focusedScreenBounds(activity: ReaderActivity, view: View): Rect {
        val decor = activity.window.decorView
        val bounds = Rect()
        val window = Rect()
        check(activity.hasWindowFocus() && view.getGlobalVisibleRect(bounds) && !bounds.isEmpty)
        check(decor.getGlobalVisibleRect(window) && bounds.intersect(window))
        val screenOrigin = IntArray(2).also(decor::getLocationOnScreen)
        val windowOrigin = IntArray(2).also(decor::getLocationInWindow)
        bounds.offset(screenOrigin[0] - windowOrigin[0], screenOrigin[1] - windowOrigin[1])
        return bounds
    }

    private fun viewToScreenMatrix(view: View): Matrix {
        val matrix = Matrix()
        var current: View = view
        while (true) {
            if (!current.matrix.isIdentity) matrix.postConcat(current.matrix)
            val parent = current.parent as? View ?: break
            matrix.postTranslate((current.left - parent.scrollX).toFloat(), (current.top - parent.scrollY).toFloat())
            current = parent
        }
        val rootScreen = IntArray(2).also(current::getLocationOnScreen)
        return matrix.apply { postTranslate(rootScreen[0].toFloat(), rootScreen[1].toFloat()) }
    }

    @Test
    fun webtoonDisableZoomOutRestoresHeightAndBoundsFromZoomedOutPage(): Unit = runBlocking {
        requireArchiveReaderActivity()
        val preferences = Injekt.get<ReaderPreferences>()
        val disableZoomOut = preferences.webtoonDisableZoomOut
        fixture(
            "webtoon-disable-zoom-out",
            archive = true,
            readingMode = ReadingMode.WEBTOON,
            configureSettings = {
                it.set(disableZoomOut, false)
                it.set(preferences.webtoonDoubleTapZoomEnabled, true)
            },
        ) { fixture, report ->
            report.remove("pagerNavigationEntryPoint")
            report.put("displayEvidence", "Reader view scale, measured and laid-out heights, bounds, and scroll")
            val evidence = JSONObject()
            report.put("webtoonDisableZoomOut", evidence)

            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val page = waitForWebtoonPage(scenario, fixture.chapterId, 1, report)
                scenario.onActivity { it.hideMenu() }
                waitFor("webtoon idle, focused, and unscaled") {
                    var ready = false
                    scenario.onActivity { a ->
                        val state = a.viewModel.state.value
                        val r = (state.viewer as? WebtoonViewer)?.recycler ?: return@onActivity
                        ready = !state.menuVisible && a.hasWindowFocus() &&
                            r.scrollState == 0 && abs(r.scaleX - 1f) <= 0.001f && !r.zoomOutDisabled
                    }
                    ready
                }

                val initial = observeWebtoonLayout(scenario)
                evidence.put("initial", layoutJson(initial))
                assertEquals(initial.frameHeight, initial.originalHeight)
                assertEquals(initial.originalHeight, initial.measuredHeight)
                assertEquals(initial.originalHeight, initial.height)
                assertTrue("Initial Webtoon bounds must match centered viewport", initial.centeredBoundsMatch)

                lateinit var frameRect: Rect
                scenario.onActivity { activity ->
                    val frame = (activity.viewModel.state.value.viewer as WebtoonViewer).getView()
                    frameRect = focusedScreenBounds(activity, frame)
                }
                val cx = frameRect.exactCenterX()
                val cy = frameRect.exactCenterY()
                pinchOutWebtoon(frameRect, evidence)

                waitFor("zoomed-out scale and enlarged recycler height") {
                    val s = observeWebtoonLayout(scenario)
                    s.scaleX < 0.90f && s.measuredHeight > initial.originalHeight &&
                        s.height > initial.originalHeight
                }
                val zoomedOut = observeWebtoonLayout(scenario)
                evidence.put("zoomedOut", layoutJson(zoomedOut))
                assertTrue("Pinch-in must reduce scale below 1 (scale=${zoomedOut.scaleX})", zoomedOut.scaleX < 0.90f)
                assertTrue(
                    "Zoomed-out recycler height must exceed original viewport",
                    zoomedOut.measuredHeight > initial.originalHeight &&
                        zoomedOut.height > initial.originalHeight &&
                        zoomedOut.height == (initial.frameHeight / zoomedOut.scaleY).toInt() &&
                        (
                            zoomedOut.layoutParamHeight == ViewGroup.LayoutParams.MATCH_PARENT ||
                                zoomedOut.layoutParamHeight == zoomedOut.height
                            ),
                )

                toggleReaderSettingInSheet(
                    scenario,
                    context.stringResource(MR.strings.pref_webtoon_disable_zoom_out),
                ) { disableZoomOut.get() }
                waitFor("disable zoom out reset animation settled") {
                    val s = observeWebtoonLayout(scenario)
                    s.zoomOutDisabled && abs(s.scaleX - 1f) <= 0.005f && abs(s.scaleY - 1f) <= 0.005f &&
                        abs(s.x) <= 1f && abs(s.y) <= 1f
                }
                delay(100)
                instrumentation.waitForIdleSync()

                val afterDisable = observeWebtoonLayout(scenario)
                evidence.put("prefAfterToggle", disableZoomOut.get())
                    .put("afterDisable", layoutJson(afterDisable))
                assertTrue(
                    "Preference and target WebtoonRecyclerView must reflect enabled",
                    afterDisable.zoomOutDisabled,
                )
                assertEquals(1f, afterDisable.scaleX, 0.005f)
                assertEquals(1f, afterDisable.scaleY, 0.005f)
                assertTrue(
                    "layoutParams.height must reset from enlarged ${zoomedOut.layoutParamHeight} " +
                        "to original ${initial.originalHeight} or MATCH_PARENT (was ${afterDisable.layoutParamHeight})",
                    afterDisable.layoutParamHeight == initial.originalHeight ||
                        afterDisable.layoutParamHeight == ViewGroup.LayoutParams.MATCH_PARENT,
                )
                assertEquals(
                    "measuredHeight must return to original viewport",
                    initial.originalHeight,
                    afterDisable.measuredHeight,
                )
                assertEquals(
                    "layout height must return to original viewport",
                    initial.originalHeight,
                    afterDisable.height,
                )
                assertTrue(
                    "Restored Webtoon bounds must match centered viewport",
                    afterDisable.centeredBoundsMatch,
                )

                var topBeforeScroll = 0
                scenario.onActivity { activity ->
                    val viewer = activity.viewModel.state.value.viewer as WebtoonViewer
                    topBeforeScroll = IntArray(2).also(checkNotNull(webtoonImage(viewer, page))::getLocationOnScreen)[1]
                }
                touch(cx, frameRect.top + frameRect.height() * 0.65f, 250, frameRect.top + frameRect.height() * 0.40f)
                waitFor("webtoon scroll settled after disabling zoom out") {
                    var idle = false
                    scenario.onActivity {
                        idle = (it.viewModel.state.value.viewer as WebtoonViewer).recycler.scrollState == 0
                    }
                    idle
                }
                var scrollDistancePx = 0
                scenario.onActivity { activity ->
                    val viewer = activity.viewModel.state.value.viewer as WebtoonViewer
                    val topAfter = IntArray(2).also(checkNotNull(webtoonImage(viewer, page))::getLocationOnScreen)[1]
                    scrollDistancePx = topBeforeScroll - topAfter
                }
                val afterScroll = observeWebtoonLayout(scenario)
                evidence.put("scrollDistancePx", scrollDistancePx).put("afterScroll", layoutJson(afterScroll))
                assertTrue("Restored Webtoon must scroll normally (delta=$scrollDistancePx)", scrollDistancePx > 0)
                assertEquals(initial.originalHeight, afterScroll.measuredHeight)
                assertEquals(initial.originalHeight, afterScroll.height)

                val taps = JSONArray()
                val zoomLevels = JSONArray()
                evidence.put("doubleTapShellInput", taps).put("doubleTapZoomLevels", zoomLevels)
                for (target in listOf(2f, 1f)) {
                    delay(ViewConfiguration.getDoubleTapTimeout().toLong() + 30)
                    val command = "input tap ${cx.toInt()} ${cy.toInt()}"
                    shellInput(command, "tap", taps)
                    delay(60)
                    shellInput(command, "tap", taps)
                    waitFor("webtoon double tap reaches scale $target") {
                        observeWebtoonLayout(scenario).scaleX == target
                    }
                    val layout = observeWebtoonLayout(scenario)
                    zoomLevels.put(layout.scaleX.toDouble())
                    assertEquals(initial.originalHeight, layout.height)
                    if (target == 1f) assertTrue(layout.centeredBoundsMatch)
                }
            }
        }
    }

    @Test
    fun webtoonFullscreenToggleResizesZoomedOutViewport(): Unit = runBlocking {
        requireArchiveReaderActivity()
        val preferences = Injekt.get<ReaderPreferences>()
        val fullscreen = preferences.fullscreen
        fixture(
            "webtoon-fullscreen-zoom-out",
            archive = true,
            readingMode = ReadingMode.WEBTOON,
            configureSettings = {
                it.set(fullscreen, true)
                it.set(preferences.drawUnderCutout, true)
                it.set(preferences.webtoonDisableZoomOut, false)
                it.set(preferences.webtoonDoubleTapZoomEnabled, true)
            },
        ) { fixture, report ->
            report.remove("pagerNavigationEntryPoint")
            report.put("displayEvidence", "Actual Webtoon frame/recycler viewport, scale, and transformed bounds")
            val evidence = JSONObject()
            report.put("webtoonFullscreenZoomOut", evidence)

            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val page = waitForWebtoonPage(scenario, fixture.chapterId, 1, report)
                scenario.onActivity { it.hideMenu() }
                waitFor("webtoon idle, focused, and unscaled in fullscreen") {
                    var ready = false
                    scenario.onActivity { a ->
                        val state = a.viewModel.state.value
                        val r = (state.viewer as? WebtoonViewer)?.recycler ?: return@onActivity
                        ready = !state.menuVisible && a.hasWindowFocus() &&
                            r.scrollState == 0 && abs(r.scaleX - 1f) <= 0.001f && !r.zoomOutDisabled
                    }
                    ready
                }

                lateinit var initialActivity: ReaderActivity
                lateinit var initialFrame: View
                lateinit var initialRecycler: View
                lateinit var frameRect: Rect
                scenario.onActivity { activity ->
                    val viewer = activity.viewModel.state.value.viewer as WebtoonViewer
                    initialActivity = activity
                    initialFrame = viewer.getView()
                    initialRecycler = viewer.recycler
                    frameRect = focusedScreenBounds(activity, initialFrame)
                }

                fun verifyIdentity(): Boolean {
                    var same = false
                    scenario.onActivity { activity ->
                        val state = activity.viewModel.state.value
                        val viewer = state.viewer as? WebtoonViewer
                        val currentPage = state.currentChapter?.pages?.getOrNull(state.currentPage - 1)
                        same = activity === initialActivity && viewer?.getView() === initialFrame &&
                            viewer?.recycler === initialRecycler && currentPage === page
                    }
                    return same
                }

                fun assertZoomedViewport(
                    stage: String,
                    snapshot: WebtoonLayoutSnapshot,
                    expectedScale: Float,
                    sameIdentity: Boolean,
                ) {
                    val expectedHeight = (snapshot.frameHeight / snapshot.scaleX).toInt()
                    evidence.put(
                        stage,
                        layoutJson(snapshot)
                            .put("sameIdentity", sameIdentity)
                            .put("expectedZoomedHeight", expectedHeight),
                    )
                    assertTrue(
                        "$stage must preserve ReaderActivity, WebtoonFrame, RecyclerView, and page",
                        sameIdentity,
                    )
                    assertEquals("$stage must preserve scaleX", expectedScale, snapshot.scaleX, 0.01f)
                    assertEquals("$stage must preserve scaleY", expectedScale, snapshot.scaleY, 0.01f)
                    assertEquals(
                        "$stage originalHeight must match current frameHeight",
                        snapshot.frameHeight,
                        snapshot.originalHeight,
                    )
                    assertTrue(
                        "$stage layoutParamHeight=${snapshot.layoutParamHeight} must be MATCH_PARENT or " +
                            "$expectedHeight",
                        snapshot.layoutParamHeight == ViewGroup.LayoutParams.MATCH_PARENT ||
                            abs(snapshot.layoutParamHeight - expectedHeight) <= 3,
                    )
                    assertTrue(
                        "$stage measuredHeight=${snapshot.measuredHeight} must match $expectedHeight",
                        abs(snapshot.measuredHeight - expectedHeight) <= 3,
                    )
                    assertTrue(
                        "$stage height=${snapshot.height} must match $expectedHeight",
                        abs(snapshot.height - expectedHeight) <= 3,
                    )
                    assertTrue(
                        "$stage transformed vertical edges must align with frame " +
                            "(top=${snapshot.transformedTopDeltaPx}, bottom=${snapshot.transformedBottomDeltaPx})",
                        abs(snapshot.transformedTopDeltaPx) <= 3f && abs(snapshot.transformedBottomDeltaPx) <= 3f,
                    )
                }

                val initial = observeWebtoonLayout(scenario)
                evidence.put("initial", layoutJson(initial))
                assertEquals(initial.frameHeight, initial.originalHeight)
                assertEquals(initial.originalHeight, initial.measuredHeight)
                assertEquals(initial.originalHeight, initial.height)
                assertTrue(initial.centeredBoundsMatch)

                pinchOutWebtoon(frameRect, evidence)
                waitFor("zoomed-out scale near 0.5 and enlarged recycler height") {
                    val s = observeWebtoonLayout(scenario)
                    s.scaleX < 0.90f && s.measuredHeight > initial.originalHeight && s.height > initial.originalHeight
                }
                val zoomedOut = observeWebtoonLayout(scenario)
                assertZoomedViewport("zoomedOut", zoomedOut, zoomedOut.scaleX, verifyIdentity())

                val generalTab = context.stringResource(MR.strings.pref_category_general)
                val fullscreenLabel = context.stringResource(MR.strings.pref_fullscreen)
                toggleReaderSettingInSheet(scenario, fullscreenLabel, generalTab) { !fullscreen.get() }
                waitFor("system bar insets shrink WebtoonFrame") {
                    observeWebtoonLayout(scenario).frameHeight < initial.frameHeight
                }
                delay(100)
                instrumentation.waitForIdleSync()
                val afterOff = observeWebtoonLayout(scenario)
                val sameAfterOff = verifyIdentity()
                evidence.put("fullscreenAfterOff", fullscreen.get())
                assertTrue(
                    "Turning fullscreen off must shrink frame (${afterOff.frameHeight} < ${initial.frameHeight})",
                    afterOff.frameHeight < initial.frameHeight,
                )
                assertZoomedViewport("afterFullscreenOff", afterOff, zoomedOut.scaleX, sameAfterOff)

                toggleReaderSettingInSheet(scenario, fullscreenLabel, generalTab) { fullscreen.get() }
                waitFor("restoring fullscreen grows WebtoonFrame") {
                    observeWebtoonLayout(scenario).frameHeight > afterOff.frameHeight
                }
                delay(100)
                instrumentation.waitForIdleSync()
                val afterRestored = observeWebtoonLayout(scenario)
                val sameAfterRestored = verifyIdentity()
                evidence.put("fullscreenAfterRestore", fullscreen.get())
                assertTrue(
                    "Restoring fullscreen must grow frame (${afterRestored.frameHeight} > ${afterOff.frameHeight})",
                    afterRestored.frameHeight > afterOff.frameHeight,
                )
                assertEquals(initial.frameHeight, afterRestored.frameHeight)
                assertZoomedViewport("afterFullscreenRestored", afterRestored, zoomedOut.scaleX, sameAfterRestored)

                lateinit var restoredRect: Rect
                scenario.onActivity { activity -> restoredRect = focusedScreenBounds(activity, initialFrame) }
                val taps = JSONArray()
                evidence.put("doubleTapResetShellInput", taps)
                delay(ViewConfiguration.getDoubleTapTimeout().toLong() + 30)
                val tapCmd = "input tap ${restoredRect.exactCenterX().toInt()} ${restoredRect.exactCenterY().toInt()}"
                shellInput(tapCmd, "tap", taps)
                delay(60)
                shellInput(tapCmd, "tap", taps)
                waitFor("double tap resets zoomed-out webtoon to scale 1") {
                    abs(observeWebtoonLayout(scenario).scaleX - 1f) <= 0.005f
                }
                delay(100)
                instrumentation.waitForIdleSync()
                val afterReset = observeWebtoonLayout(scenario)
                evidence.put("afterDoubleTapReset", layoutJson(afterReset))
                assertEquals(1f, afterReset.scaleX, 0.005f)
                assertEquals(afterRestored.frameHeight, afterReset.measuredHeight)
                assertEquals(afterRestored.frameHeight, afterReset.height)
                assertTrue("Double-tap reset must restore centered bounds", afterReset.centeredBoundsMatch)

                var topBeforeScroll = 0
                scenario.onActivity { activity ->
                    val viewer = activity.viewModel.state.value.viewer as WebtoonViewer
                    topBeforeScroll = IntArray(2).also(checkNotNull(webtoonImage(viewer, page))::getLocationOnScreen)[1]
                }
                touch(
                    restoredRect.exactCenterX(),
                    restoredRect.top + restoredRect.height() * 0.65f,
                    250,
                    restoredRect.top + restoredRect.height() * 0.40f,
                )
                waitFor("webtoon scroll settled after fullscreen restore") {
                    var idle = false
                    scenario.onActivity {
                        idle = (it.viewModel.state.value.viewer as WebtoonViewer).recycler.scrollState == 0
                    }
                    idle
                }
                var scrollDistancePx = 0
                scenario.onActivity { activity ->
                    val viewer = activity.viewModel.state.value.viewer as WebtoonViewer
                    val topAfter = IntArray(2).also(checkNotNull(webtoonImage(viewer, page))::getLocationOnScreen)[1]
                    scrollDistancePx = topBeforeScroll - topAfter
                }
                val afterScroll = observeWebtoonLayout(scenario)
                evidence.put("scrollDistancePx", scrollDistancePx).put("afterScroll", layoutJson(afterScroll))
                assertTrue("Restored Webtoon must scroll normally (delta=$scrollDistancePx)", scrollDistancePx > 0)
                assertEquals(afterRestored.frameHeight, afterScroll.height)
            }
        }
    }

    private suspend fun pinchOutWebtoon(frameRect: Rect, evidence: JSONObject) {
        val cx = frameRect.exactCenterX()
        val cy = frameRect.exactCenterY()
        val margin = maxOf(16f, frameRect.width() * 0.06f)
        val startHalf = minOf(frameRect.width() * 0.38f, cx - (frameRect.left + margin))
        val endHalf = frameRect.width() * 0.14f
        check(startHalf > endHalf)
        val injector = MultiTouchInjector(instrumentation)
        try {
            val leftStart = PointF(cx - startHalf, cy)
            val rightStart = PointF(cx + startHalf, cy)
            val leftEnd = PointF(cx - endHalf, cy)
            val rightEnd = PointF(cx + endHalf, cy)
            injector.send(MotionEvent.ACTION_DOWN, PINCH_LEFT_POINTER_ID to leftStart)
            delay(16)
            val ptr1Down = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            injector.send(ptr1Down, PINCH_LEFT_POINTER_ID to leftStart, PINCH_RIGHT_POINTER_ID to rightStart)
            injector.moveTwo(
                20,
                PINCH_LEFT_POINTER_ID,
                leftStart,
                leftEnd,
                PINCH_RIGHT_POINTER_ID,
                rightStart,
                rightEnd,
            )
            val ptr1Up = MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
            injector.send(ptr1Up, PINCH_LEFT_POINTER_ID to leftEnd, PINCH_RIGHT_POINTER_ID to rightEnd)
            delay(16)
            injector.send(MotionEvent.ACTION_UP, PINCH_LEFT_POINTER_ID to leftEnd)
        } finally {
            try {
                injector.close()
            } finally {
                evidence.put("pinchEventCount", injector.injectedEventCount)
                    .put("pinchInputTerminated", injector.terminatedCleanly)
            }
        }
    }

    private data class WebtoonLayoutSnapshot(
        val scaleX: Float,
        val scaleY: Float,
        val originalHeight: Int,
        val measuredHeight: Int,
        val height: Int,
        val layoutParamHeight: Int,
        val frameWidth: Int,
        val frameHeight: Int,
        val x: Float,
        val y: Float,
        val zoomOutDisabled: Boolean,
        val centeredBoundsMatch: Boolean,
        val transformedTopDeltaPx: Float,
        val transformedBottomDeltaPx: Float,
    )

    private fun observeWebtoonLayout(scenario: ActivityScenario<ReaderActivity>): WebtoonLayoutSnapshot {
        lateinit var snapshot: WebtoonLayoutSnapshot
        scenario.onActivity { activity ->
            val viewer = activity.viewModel.state.value.viewer as WebtoonViewer
            val frame = viewer.getView()
            val r = viewer.recycler
            val frameOrigin = IntArray(2).also(frame::getLocationOnScreen)
            val recyclerOrigin = IntArray(2).also(r::getLocationOnScreen)
            val centered = recyclerOrigin[0] == frameOrigin[0] && recyclerOrigin[1] == frameOrigin[1] &&
                r.width == frame.width && r.height == frame.height && abs(r.x) <= 1f && abs(r.y) <= 1f
            val edges = floatArrayOf(0f, 0f, 0f, r.height.toFloat()).also(viewToScreenMatrix(r)::mapPoints)
            snapshot = WebtoonLayoutSnapshot(
                scaleX = r.scaleX,
                scaleY = r.scaleY,
                originalHeight = r.originalHeight,
                measuredHeight = r.measuredHeight,
                height = r.height,
                layoutParamHeight = r.layoutParams.height,
                frameWidth = frame.width,
                frameHeight = frame.height,
                x = r.x,
                y = r.y,
                zoomOutDisabled = r.zoomOutDisabled,
                centeredBoundsMatch = centered,
                transformedTopDeltaPx = edges[1] - frameOrigin[1],
                transformedBottomDeltaPx = edges[3] - (frameOrigin[1] + frame.height),
            )
        }
        return snapshot
    }

    private fun layoutJson(s: WebtoonLayoutSnapshot) = JSONObject()
        .put("scaleX", s.scaleX).put("scaleY", s.scaleY)
        .put("originalHeight", s.originalHeight).put("measuredHeight", s.measuredHeight)
        .put("height", s.height).put("layoutParamHeight", s.layoutParamHeight)
        .put("frameWidth", s.frameWidth).put("frameHeight", s.frameHeight)
        .put("x", s.x).put("y", s.y)
        .put("zoomOutDisabled", s.zoomOutDisabled).put("centeredBoundsMatch", s.centeredBoundsMatch)
        .put("transformedTopDeltaPx", s.transformedTopDeltaPx)
        .put("transformedBottomDeltaPx", s.transformedBottomDeltaPx)

    @Test
    fun webtoonChapterListResumesSelectedChaptersOwnPage(): Unit = runBlocking {
        requireArchiveReaderActivity()
        fixture("webtoon-list", archive = true, readingMode = ReadingMode.WEBTOON) { fixture, report ->
            report.remove("pagerNavigationEntryPoint")
            report.put("webtoonNavigationEntryPoint", "Visible chapter list button and saved chapter row")
            val file = File(fixture.directory.parentFile, "Saved.cbz")
            val expected = seedPlainArchive(file, firstSample = 4)
            val map = ArchiveFixtureMapping(file)
            withArchiveNeighbor(fixture, file, lastPageRead = 1) { saved ->
                ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                    waitForWebtoonPage(scenario, fixture.chapterId, 1, report)
                    scenario.onActivity { it.showMenu() }
                    clickVisibleReaderControl(context.stringResource(MR.strings.reader_chapter_list))
                    clickVisibleReaderControl(saved.name)
                    report.put("clickedSavedChapterRow", true)
                    val page = waitForWebtoonPage(scenario, saved.id, 2, report)
                    assertArrayEquals(expected[1], checkNotNull(page.displayStream).invoke().use { it.readBytes() })
                    assertEquals(1L, Injekt.get<ChapterRepository>().getChapterById(saved.id)?.lastPageRead)
                    report.put("webtoonResumedPage", 2)
                }
                waitFor("selected webtoon archive released") { map.count() == 0 }
            }
        }
    }

    private suspend fun waitForWebtoonPage(
        scenario: ActivityScenario<ReaderActivity>,
        chapterId: Long,
        number: Int,
        report: JSONObject,
    ): ReaderPage {
        var shown: ReaderPage? = null
        waitFor("webtoon page $number decoded in the center of the reader") {
            scenario.onActivity {
                val state = it.viewModel.state.value
                val viewer = state.viewer as? WebtoonViewer ?: return@onActivity
                val chapter = state.currentChapter ?: return@onActivity
                val recycler = viewer.recycler
                val items = (recycler.adapter as WebtoonAdapter).items
                val center = recycler.findChildViewUnder(recycler.width * 0.5f, recycler.height * 0.5f)
                val centerPage = center?.let { child -> items.getOrNull(recycler.getChildAdapterPosition(child)) }
                    as? ReaderPage
                report.put("activeChapterMatchesTarget", chapter.chapter.id == chapterId)
                    .put("activePage", state.currentPage)
                    .put("centerChapterMatchesTarget", centerPage?.chapter?.chapter?.id == chapterId)
                    .put("centerPage", centerPage?.number ?: 0)
                if (chapter.chapter.id != chapterId || state.currentPage != number) return@onActivity
                val page = chapter.pages?.getOrNull(number - 1) ?: return@onActivity
                val image = webtoonImage(viewer, page)
                val viewport = Rect()
                val bounds = Rect()
                if (image?.isReady == true && image.isImageLoaded && recycler.getGlobalVisibleRect(viewport) &&
                    image.getGlobalVisibleRect(bounds) && bounds.contains(viewport.centerX(), viewport.centerY())
                ) {
                    shown = page
                }
            }
            shown != null
        }
        return checkNotNull(shown)
    }

    private fun png(bitmap: Bitmap): ByteArray = ByteArrayOutputStream().use {
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        it.toByteArray()
    }

    private suspend fun waitFor(label: String, timeout: Long = 20_000, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (!predicate()) {
            currentCoroutineContext().ensureActive()
            check(SystemClock.elapsedRealtime() < deadline) { "Reader rotation timed out: $label" }
            delay(50)
        }
    }

    private data class Fixture(
        val mangaId: Long,
        val chapterId: Long,
        val directory: File,
        val originals: List<ByteArray>,
        val translated: List<ByteArray>,
        val baseline: Map<String, ByteArray>,
    ) {
        fun intent() = ReaderActivity.newIntent(
            InstrumentationRegistry.getInstrumentation().targetContext,
            mangaId,
            chapterId,
        )
    }

    private data class DisplayedZoom(
        val state: ReaderPageImageView.ZoomState,
        val bounds: Rect,
        val imageViewIdentity: Int,
    )

    /** OnlineReaderSettings' value/isSet restore contract, restricted to the keys this test changes. */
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
                throw AssertionError("Reader rotation preference cleanup failed").apply {
                    failures.forEach(::addSuppressed)
                }
            }
        }
    }

    private companion object {
        const val PAGE_COUNT = 3
        const val PINCH_LEFT_POINTER_ID = 0
        const val PINCH_RIGHT_POINTER_ID = 1

        fun pageName(index: Int) = "%03d.png".format(index + 1)
    }
}
