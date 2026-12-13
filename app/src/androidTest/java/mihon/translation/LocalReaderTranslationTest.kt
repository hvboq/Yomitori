package mihon.translation

import android.app.UiAutomation
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.KeyEvent
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.v2.runEmptyComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.view.descendants
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.hippo.unifile.UniFile
import dev.icerock.moko.resources.StringResource
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.domain.ui.model.TabletUiMode
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.nightread.NightLevel
import eu.kanade.tachiyomi.data.nightread.NightPages
import eu.kanade.tachiyomi.data.translation.CompletionManifestCodec
import eu.kanade.tachiyomi.data.translation.OriginalMaterial
import eu.kanade.tachiyomi.data.translation.PageProcessingReason
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.PartialPageStore
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.data.translation.TranslationStatsStore
import eu.kanade.tachiyomi.data.translation.TranslationStore
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.main.MainActivity
import eu.kanade.tachiyomi.ui.manga.MangaViewModel
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.loader.ArchivePageLoader
import eu.kanade.tachiyomi.ui.reader.loader.DirectoryPageLoader
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerPageHolder
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerViewer
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerViewerAdapter
import eu.kanade.tachiyomi.ui.translation.translationFailureBadgeText
import eu.kanade.tachiyomi.ui.translation.translationFailureMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.LlmProviders
import mihon.core.archive.archiveReader
import mihon.testprovider.SafAliasDocumentsProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.Constants
import tachiyomi.core.common.i18n.pluralStringResource
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetFavorites
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.i18n.MR
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.image.LocalCoverManager
import tachiyomi.source.local.io.LocalSourceFileSystem
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Real LocalSource/ReaderActivity and native OCR; only the translation HTTP response is synthetic. */
@RunWith(AndroidJUnit4::class)
class LocalReaderTranslationTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun koreanManualPageTranslationNoticesUseKorean() {
        val config = Configuration(context.resources.configuration).apply { setLocale(Locale.KOREAN) }
        val korean = context.createConfigurationContext(config)
        listOf(
            MR.strings.reader_translating_page,
            MR.strings.reader_translate_page_done,
            MR.strings.reader_translate_page_no_original,
            MR.strings.reader_translate_page_too_large,
        ).forEach { key ->
            val notice = korean.stringResource(key)
            assertTrue("Expected a Korean notice, got $notice", notice.any { it in '가'..'힣' })
        }
    }

    @Test
    fun koreanRemovalDialogUsesSettingsTermsAndNamesOriginalRestoration() {
        val config = Configuration(context.resources.configuration).apply { setLocale(Locale.KOREAN) }
        val korean = context.createConfigurationContext(config)
        val strings = MR.strings
        listOf(
            strings.pref_translation_inpaint_method to strings.reader_change_removal,
            strings.pref_translation_inpaint_boxfill to strings.rerender_boxfill,
            strings.pref_translation_inpaint_auto_whole to strings.rerender_auto_whole,
        ).forEach { (setting, reader) -> assertEquals(korean.stringResource(setting), korean.stringResource(reader)) }
        assertTrue(korean.stringResource(strings.rerender_original).contains("복원"))
        listOf(
            strings.rerender_method_title,
            strings.rerender_auto_tile,
            strings.reader_rerendering,
            strings.reader_rerender_done,
            strings.reader_rerender_failed,
            strings.reader_rerender_no_materials,
        ).forEach { key ->
            val label = korean.stringResource(key)
            assertTrue("Korean resource fell back to $label", label.any { it in '가'..'힣' })
        }
    }

    private fun pageMutex(file: UniFile): Mutex = PageTranslator.Companion::class.java
        .getDeclaredMethod("pageLock", UniFile::class.java).apply { isAccessible = true }
        .invoke(PageTranslator.Companion, file) as Mutex

    @Test
    fun readerChapterTranslationPausesBeforePageRecoveryAndResumes() = runBlocking<Unit> {
        withFixture(archive = false, pageCount = 1) { fixture, server ->
            val source = File(fixture.file, "001.png")
            val lock = pageMutex(checkNotNull(UniFile.fromFile(source)))
            val owner = Any()
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val activity = ready(scenario, 1)
                val page = checkNotNull(activity.viewModel.state.value.viewerChapters?.currChapter?.pages).single()
                val revision = page.reloadFlow.value
                lock.withLock(owner) {
                    pageAction(scenario, page, MR.strings.reader_translate_this_chapter)
                    waitFor(10_000, "Reader queued the chapter") {
                        fixture.manager.queueState.value.singleOrNull()?.status == TranslationItem.Status.TRANSLATING
                    }
                    fixture.manager.pauseChapter(fixture.chapter.id, TranslationItem.Kind.TRANSLATE)
                    waitFor(5_000, "Paused chapter releases the queue while the page owner is active") {
                        fixture.manager.queueState.value.singleOrNull()?.let {
                            it.paused && it.status == TranslationItem.Status.QUEUE
                        } == true
                    }
                    assertEquals(null, fixture.manager.queueState.value.single().failureCode)
                    assertTrue(lock.holdsLock(owner))
                    assertEquals(listOf(source.name), fixture.file.list()?.toList())
                    assertArrayEquals(fixture.original, source.readBytes())
                    assertTrue(server.requests.isEmpty())
                }
                fixture.manager.resumeChapter(fixture.chapter.id, TranslationItem.Kind.TRANSLATE)
                waitFor(180_000, "Reader displays the resumed chapter") {
                    server.failure?.let { throw AssertionError("Fixture HTTP failure", it) }
                    fixture.manager.queueState.value.isEmpty() && page.reloadFlow.value > revision &&
                        page.status == Page.State.Ready &&
                        fixture.translator.isPageTranslated(fixture.uniFile, source.name)
                }
                fixture.checkTranslatedPage(source.name, server.requests.single())
                assertArrayEquals(source.readBytes(), checkNotNull(page.displayStream)().use { it.readBytes() })
                assertArrayEquals(fixture.original, File(fixture.file, ".yakuyomi/001.orig.png").readBytes())
            }
        }
    }

    @Test
    fun admittedPageCanStopBeforeDecodingWhileAnotherOwnerHoldsItsLock() = runBlocking<Unit> {
        withFixture(archive = false, pageCount = 1) { fixture, server ->
            val source = File(fixture.file, "001.png")
            val lock = pageMutex(checkNotNull(UniFile.fromFile(source)))
            val owner = Any()
            val stop = AtomicBoolean(false)
            val work = async(start = CoroutineStart.UNDISPATCHED) {
                fixture.translator.translateQueuedChapter(
                    fixture.uniFile,
                    method = "boxfill",
                    onProgress = { done, total ->
                        assertEquals(0 to 1, done to total)
                        check(lock.tryLock(owner))
                    },
                    shouldStop = stop::get,
                    // Keep admission open here to exercise the already admitted worker's hard stop.
                    stopBeforeNextPage = { false },
                )
            }
            try {
                assertTrue(lock.holdsLock(owner))
                stop.set(true)
                val result = withTimeout(5_000) { work.await() }
                assertTrue(result.stoppedBeforeAllPages)
                assertEquals(null, result.failureCode)
                assertEquals(0, result.translatedPages)
                assertTrue(lock.holdsLock(owner))
                assertArrayEquals(fixture.original, source.readBytes())
                assertEquals(listOf(source.name), fixture.file.list()?.toList())
                assertTrue(server.requests.isEmpty())
            } finally {
                work.cancelAndJoin()
                if (lock.holdsLock(owner)) lock.unlock(owner)
            }
        }
    }

    @Test
    fun localDirectorySupportsPageTranslationComparisonReRenderAndChapterQueue() = checkDirectoryTranslation("001")

    @Test
    fun chapterQueueCompletesTheRemainingPngWithDataSuffix() = checkDirectoryTranslation("001.data")

    private fun checkDirectoryTranslation(firstName: String) = runBlocking<Unit> {
        withFixture(archive = false, firstPageName = firstName) { fixture, server ->
            val secondOriginal = sample(Color.BLUE)
            File(fixture.file, "002.png").writeBytes(secondOriginal)
            assertFalse(secondOriginal.contentEquals(fixture.original))
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val activity = ready(scenario)
                val chapter = checkNotNull(activity.viewModel.state.value.viewerChapters).currChapter
                assertTrue(chapter.pageLoader is DirectoryPageLoader)
                val pages = checkNotNull(chapter.pages)
                assertEquals(2, pages.size)
                assertEquals(Uri.fromFile(File(fixture.file, "002.png")), pages[1].uri)
                scenario.onActivity {
                    it.viewModel.state.value.viewer!!.moveToPage(pages[1])
                }
                pageAction(scenario, pages[1], MR.strings.reader_translate_this_page)
                waitFor(180000) {
                    server.failure?.let { throw AssertionError("Fixture HTTP failure", it) }
                    fixture.translator.isPageTranslated(fixture.uniFile, "002.png") &&
                        pages[1].status == Page.State.Ready
                }
                assertFalse(fixture.translator.isPageTranslated(fixture.uniFile, firstName))
                assertArrayEquals(secondOriginal, File(fixture.file, ".yakuyomi/002.orig.png").readBytes())
                assertTrue(File(fixture.file, ".yakuyomi/002.json").readText().contains("안녕하세요"))
                fixture.checkTranslatedPage("002.png", server.requests.single())
                compareOriginal(scenario, pages[1], secondOriginal)
                val calls = server.requests.size
                assertEquals("One logical page request", 1, calls)
                val revision = pages[1].reloadFlow.value
                pageAction(scenario, pages[1], MR.strings.reader_change_removal)
                waitFor(10000) { activity.viewModel.state.value.dialog is ReaderViewModel.Dialog.ReRenderMethod }
                val menu = activity.stringResource(MR.strings.reader_change_removal)
                val fast = activity.stringResource(MR.strings.rerender_boxfill)
                val options = listOf(
                    MR.strings.rerender_method_title,
                    MR.strings.rerender_auto_whole,
                    MR.strings.rerender_original,
                ).map { activity.stringResource(it) }
                options.forEach { checkOnlineReaderAction(context.packageName, it, menu, click = false) {} }
                val notice = InstrumentationRegistry.getInstrumentation().uiAutomation.executeAndWaitForEvent(
                    {
                        checkOnlineReaderAction(
                            context.packageName,
                            fast,
                            menu,
                            click = true,
                            beforeClick = {},
                        )
                    },
                    { event ->
                        event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                            event.text.any { it.toString() == activity.stringResource(MR.strings.reader_rerender_done) }
                    },
                    60_000,
                )
                InstrumentationRegistry.getInstrumentation().sendStatus(
                    2,
                    Bundle().apply {
                        putString("readerLocale", activity.resources.configuration.locales[0].toLanguageTag())
                        putString("removalMenu", menu)
                        putStringArrayList("methodLabels", ArrayList(options + fast))
                        putString("completionNotice", notice.text.joinToString())
                    },
                )
                @Suppress("DEPRECATION")
                notice.recycle()
                waitFor(180000) { pages[1].reloadFlow.value > revision && TranslationBusy.active.value == 0 }
                assertEquals("Re-render must reuse persisted OCR/translation", calls, server.requests.size)
                val secondRendered = File(fixture.file, "002.png").readBytes()
                assertFalse(secondRendered.contentEquals(secondOriginal))
                val firstRevision = pages[0].reloadFlow.value
                pageAction(scenario, pages[1], MR.strings.reader_translate_this_chapter)
                waitFor(180000) {
                    server.failure?.let { throw AssertionError("Fixture HTTP failure", it) }
                    fixture.translator.isChapterTranslated(fixture.uniFile) && pages[0].reloadFlow.value > firstRevision
                }
                waitFor(10000) { TranslationBusy.active.value == 0 && fixture.manager.queueState.value.isEmpty() }
                assertEquals(2, server.requests.size)
                fixture.checkTranslatedPage(firstName, server.requests.last())
                assertArrayEquals(secondRendered, File(fixture.file, "002.png").readBytes())
                assertEquals(2, activity.viewModel.state.value.currentPage)
                assertEquals(1, fixture.stats.allDays().sumOf { it.pages })
                fixture.assertNoDownload()
                val original = File(fixture.file, ".yakuyomi/${OriginalMaterial.exactName(firstName)}")
                assertArrayEquals(fixture.original, original.readBytes())
                compareOriginal(scenario, pages[0], fixture.original)
            }
            val saved = listOf(firstName, "002.png").map { File(fixture.file, it).readBytes() }
            assertFalse(saved[0].contentEquals(saved[1]))
            fixture.checkReopenedPages(saved)
            fixture.restoreAndReopen(listOf(fixture.original, secondOriginal), firstName)
            assertEquals(2, server.requests.size)
        }
    }

    @Test
    fun manualTranslationExplainsWhyTheOriginalWasKept() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val automation = instrumentation.uiAutomation
        val bitmap = Bitmap.createBitmap(600, 800, Bitmap.Config.ARGB_8888)
        val original = try {
            bitmap.eraseColor(Color.WHITE)
            ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
        withFixture(archive = false, secondImage = original) { fixture, server ->
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val activity = ready(scenario)
                val page = checkNotNull(activity.viewModel.state.value.viewerChapters?.currChapter?.pages)[1]
                val expected = activity.stringResource(MR.strings.reader_processing_record_no_text)
                val generic = activity.stringResource(MR.strings.reader_translate_page_skipped)
                val notice = automation.executeAndWaitForEvent(
                    { pageAction(scenario, page, MR.strings.reader_translate_this_page) },
                    { event ->
                        event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                            event.text.any { it.toString() in listOf(expected, generic) }
                    },
                    90_000,
                )
                val shown = notice.text.map { it.toString() }
                @Suppress("DEPRECATION")
                notice.recycle()
                val detail = checkNotNull(fixture.translator.getPageProcessingDetails(fixture.uniFile, "002.png"))
                assertEquals(PageProcessingReason.NO_TEXT, detail.outcome.reason)
                assertArrayEquals(original, fixture.readFile("002.png"))
                assertFalse(fixture.translator.isPageTranslated(fixture.uniFile, "002.png"))
                assertTrue(server.requests.isEmpty())
                assertTrue("Expected '$expected', reader showed $shown", expected in shown)
            }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun openPageMenuTracksImageAvailabilityDuringTranslation() = runEmptyComposeUiTest {
        val exports = listOf(
            MR.strings.set_as_cover,
            MR.strings.action_copy_to_clipboard,
            MR.strings.action_share,
            MR.strings.action_save,
        )
        fun button(label: StringResource) = onNodeWithText(context.stringResource(label))
        fun enabled(labels: List<StringResource>) = labels.filter { label ->
            SemanticsProperties.Disabled !in button(label).assertIsDisplayed().fetchSemanticsNode().config
        }
        val actions = exports + MR.strings.reader_show_original
        runBlocking {
            withFixture(archive = false, splitMode = ReadingMode.LEFT_TO_RIGHT) { fixture, server ->
                val requested = CountDownLatch(1)
                val respond = CountDownLatch(1)
                server.beforeResponse = {
                    requested.countDown()
                    check(respond.await(45, TimeUnit.SECONDS))
                }
                ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                    val page = checkNotNull(ready(scenario).viewModel.state.value.currentChapter?.pages)[1]
                    val revision = page.reloadFlow.value
                    try {
                        openPageActions(scenario, page)
                        button(MR.strings.reader_translate_this_page).performClick()
                        check(requested.await(90, TimeUnit.SECONDS))
                        waitForIdle()
                        openPageActions(scenario, page)
                        assertEquals(emptyList<StringResource>(), enabled(actions))
                        button(MR.strings.action_save).performTouchInput { click() }
                        button(MR.strings.reader_processing_record).assertIsDisplayed()
                        scenario.onActivity { it.viewModel.closeDialog() }
                        waitForIdle()
                        showReaderPage(scenario, page)
                        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_PAGE_DOWN)
                        openPageActions(scenario, visibleTrailingHalf(scenario, page))
                        assertEquals(emptyList<StringResource>(), enabled(actions))
                    } finally {
                        respond.countDown()
                    }
                    waitFor(90_000) { page.reloadFlow.value > revision }
                    waitUntil(timeoutMillis = 10_000) { enabled(actions) == actions }
                    button(MR.strings.set_as_cover).performClick()
                    val confirm = listOf(MR.strings.action_ok)
                    assertEquals(confirm, enabled(confirm))
                    scenario.onActivity { page.status = Page.State.LoadPage }
                    try {
                        assertEquals(emptyList<StringResource>(), enabled(confirm))
                    } finally {
                        scenario.onActivity { page.status = Page.State.Ready }
                    }
                    assertEquals(confirm, enabled(confirm))
                    button(MR.strings.action_cancel).performClick()
                    button(MR.strings.reader_show_original).performClick()
                    waitFor(10_000) { page.isOriginalPreview }
                    waitForIdle()
                    openPageActions(scenario, page)
                    // Model a loader retry while the same sheet and saved-original preview stay open.
                    scenario.onActivity { page.status = Page.State.LoadPage }
                    try {
                        assertEquals(emptyList<StringResource>(), enabled(exports))
                        button(MR.strings.reader_show_translation).performClick()
                        waitFor(10_000) { !page.isOriginalPreview }
                    } finally {
                        scenario.onActivity { page.status = Page.State.Ready }
                    }
                    assertEquals(1, server.requests.size)
                }
            }
        }
    }

    @Test
    fun rotatingTheReaderDuringPageTranslationKeepsTheSelectedPageAndRequest() = rotateDuringTranslation(null)

    @Test
    fun rotatingDuringSplitPageTranslationKeepsTheTrailingHalf() = rotateDuringTranslation(ReadingMode.LEFT_TO_RIGHT)

    @Test
    fun rotatingDuringRtlSplitPageTranslationKeepsTheTrailingHalf() = rotateDuringTranslation(ReadingMode.RIGHT_TO_LEFT)

    private fun rotateDuringTranslation(splitMode: ReadingMode?) = runBlocking<Unit> {
        // UiAutomation restores the display angle it saw on connection when system rotation is locked.
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        // Leave the full text panel on the trailing (left) side of the right-to-left fixture.
        val original = sample(Color.BLUE, width = if (splitMode == ReadingMode.RIGHT_TO_LEFT) 2400 else 1200)
        withFixture(archive = false, secondImage = original, splitMode = splitMode) { fixture, server ->
            val requested = CountDownLatch(1)
            val respond = CountDownLatch(1)
            server.beforeResponse = {
                requested.countDown()
                check(respond.await(45, TimeUnit.SECONDS))
            }
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val before = ready(scenario)
                val page = checkNotNull(before.viewModel.state.value.viewerChapters?.currChapter?.pages)[1]
                val selected = if (splitMode != null) {
                    showReaderPage(scenario, page)
                    InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_PAGE_DOWN)
                    visibleTrailingHalf(scenario, page)
                } else {
                    page
                }
                val revision = page.reloadFlow.value
                val progressLabel = before.stringResource(MR.strings.reader_translating_page)

                @Suppress("DEPRECATION")
                fun progressVisible(): Boolean {
                    val root = automation.rootInActiveWindow ?: return false
                    try {
                        if (root.packageName != context.packageName) return false
                        val label = findVisibleNode(root) { it.text?.toString() == progressLabel } ?: return false
                        label.recycle()
                        return true
                    } finally {
                        root.recycle()
                    }
                }
                val wasPortrait = before.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
                val rotation = if (wasPortrait) {
                    ReaderOrientation.LOCKED_LANDSCAPE
                } else {
                    ReaderOrientation.LOCKED_PORTRAIT
                }
                try {
                    pageAction(scenario, selected, MR.strings.reader_translate_this_page)
                    check(requested.await(90, TimeUnit.SECONDS)) { "Page request did not reach the server" }
                    assertFalse(before.viewModel.state.value.canReadPageForAction(page))
                    assertFalse(before.viewModel.state.value.canReadPageForAction(selected))
                    scenario.onActivity { it.viewModel.setMangaOrientationType(rotation) }
                    waitFor(15_000, "Rotated reader with second page selected") {
                        var rotated = false
                        scenario.onActivity {
                            val view = it.window.decorView
                            rotated = it !== before && it.requestedOrientation == rotation.flag &&
                                (if (wasPortrait) view.width > view.height else view.height > view.width) &&
                                it.viewModel.state.value.currentPage == 2
                        }
                        rotated
                    }
                    if (splitMode != null) visibleTrailingHalf(scenario, page)
                    assertArrayEquals(original, fixture.readFile("002.png"))
                    assertEquals(Page.State.Ready, page.status)
                    assertFalse(ready(scenario).viewModel.state.value.canReadPageForAction(page))
                    assertArrayEquals(original, checkNotNull(page.displayStream).invoke().use { it.readBytes() })
                    waitFor(5_000, "Visible translation progress on the rotated page", ::progressVisible)
                } finally {
                    respond.countDown()
                }
                val current = checkNotNull(ready(scenario).viewModel.state.value.viewerChapters?.currChapter?.pages)[1]
                waitFor(90_000, "Rotated reader reloaded the translation") {
                    server.failure?.let { throw AssertionError("Fixture server failed", it) }
                    current.reloadFlow.value > revision && current.status == Page.State.Ready
                }
                val saved = fixture.readFile("002.png")
                assertFalse(saved.contentEquals(original))
                assertArrayEquals(saved, checkNotNull(current.displayStream).invoke().use { it.readBytes() })
                val displayed = if (splitMode != null) visibleTrailingHalf(scenario, current) else current
                assertRotatedTranslationPixels(scenario, displayed, original, saved, automation, splitMode)
                waitFor(5_000, "Translation progress cleared") { !progressVisible() }
                assertTrue(ready(scenario).viewModel.state.value.canReadPageForAction(current))
                compareOriginal(scenario, displayed, original)
                fixture.checkTranslatedPage("002.png", server.requests.single())
                assertArrayEquals(original, fixture.readFile(".yakuyomi/002.orig.png"))
                assertArrayEquals(fixture.original, fixture.readFile("001.png"))
            }
            fixture.checkReopenedPages(listOf(fixture.original, fixture.readFile("002.png")))
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun reopeningAfterTheFirstHalfKeepsTheTranslatedLastPageUnread() = runBlocking<Unit> {
        val original = sample(Color.BLUE)
        withFixture(archive = false, secondImage = original, splitMode = ReadingMode.LEFT_TO_RIGHT) { fixture, server ->
            val chapters = Injekt.get<ChapterRepository>()
            suspend fun chapter() = checkNotNull(chapters.getChapterById(fixture.chapter.id))
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val last = checkNotNull(ready(scenario).viewModel.state.value.currentChapter?.pages).last()
                val revision = last.reloadFlow.value
                pageAction(scenario, last, MR.strings.reader_translate_this_page)
                waitFor(90_000) { last.reloadFlow.value > revision }
                fixture.checkTranslatedPage("002.png", server.requests.single())
                withTimeout(5_000) { while (chapter().lastPageRead != 1L) kotlinx.coroutines.delay(50) }
                assertFalse("Reading the first half of the final page completed the chapter", chapter().read)
            }
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val last = checkNotNull(ready(scenario).viewModel.state.value.currentChapter?.pages).last()
                waitForVisibleReaderPage(scenario, last)
                assertArrayEquals(
                    fixture.readFile("002.png"),
                    checkNotNull(last.displayStream)().use {
                        it.readBytes()
                    },
                )
                assertArrayEquals(original, fixture.readFile(".yakuyomi/002.orig.png"))
                assertFalse(chapter().read)
                InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_PAGE_DOWN)
                visibleTrailingHalf(scenario, last)
                withTimeout(5_000) { while (!chapter().read) kotlinx.coroutines.delay(50) }
                assertEquals(1L, chapter().lastPageRead)
                assertEquals(1, server.requests.size)
            }
        }
    }

    @Test
    fun portraitFinalPageCompletesChapterWithSplitEnabled() = runBlocking<Unit> {
        val portrait = sample(Color.BLUE, width = 600)
        withFixture(archive = false, secondImage = portrait, splitMode = ReadingMode.LEFT_TO_RIGHT) { fixture, _ ->
            val chapters = Injekt.get<ChapterRepository>()
            suspend fun chapter() = checkNotNull(chapters.getChapterById(fixture.chapter.id))
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val last = checkNotNull(ready(scenario).viewModel.state.value.currentChapter?.pages).last()
                showReaderPage(scenario, last)
                withTimeout(5_000) { while (!chapter().read) kotlinx.coroutines.delay(50) }
                assertEquals(1L, chapter().lastPageRead)
            }
        }
    }

    private fun visibleTrailingHalf(scenario: ActivityScenario<ReaderActivity>, parent: ReaderPage): InsertPage {
        var selected: InsertPage? = null
        waitFor(10_000, "Trailing half of the selected page") {
            scenario.onActivity {
                val viewer = it.viewModel.state.value.viewer as? PagerViewer ?: return@onActivity
                val items = (viewer.pager.adapter as PagerViewerAdapter).items
                selected = (items.getOrNull(viewer.pager.currentItem) as? InsertPage)?.takeIf { half ->
                    half.parent === parent
                }
            }
            selected != null
        }
        return checkNotNull(selected).also { waitForVisibleReaderPage(scenario, it) }
    }

    private fun assertRotatedTranslationPixels(
        scenario: ActivityScenario<ReaderActivity>,
        page: ReaderPage,
        original: ByteArray,
        translated: ByteArray,
        automation: UiAutomation,
        splitMode: ReadingMode?,
    ) {
        val source = BitmapFactory.decodeByteArray(original, 0, original.size)
        val target = BitmapFactory.decodeByteArray(translated, 0, translated.size)

        // Sample solid ink/paper interiors so scaling at glyph edges does not determine the result.
        fun solid(bitmap: Bitmap, x: Int, y: Int, color: Int) =
            (y - 1..y + 1).all { row -> (x - 1..x + 1).all { col -> bitmap.getPixel(col, row) == color } }
        val left = if (splitMode == ReadingMode.LEFT_TO_RIGHT) source.width / 2 else 0
        val right = if (splitMode == ReadingMode.RIGHT_TO_LEFT) source.width / 2 else source.width
        val changes = buildList {
            for (y in 4 until source.height - 4 step 4) {
                for (x in left + 4 until right - 4 step 4) {
                    val old = source.getPixel(x, y)
                    val new = target.getPixel(x, y)
                    val opposite = when (old) {
                        Color.BLACK -> Color.WHITE
                        Color.WHITE -> Color.BLACK
                        else -> continue
                    }
                    if (new == opposite && solid(source, x, y, old) && solid(target, x, y, new)) {
                        add(Triple(x - left, y, new))
                    }
                }
            }
        }
        source.recycle()
        target.recycle()
        check(changes.any { it.third == Color.WHITE } && changes.any { it.third == Color.BLACK }) {
            "The page needs solid samples of both removed and added ink"
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        waitFor(15_000, "On-screen ink and paper after rotation") {
            val samples = mutableListOf<Triple<Int, Int, Int>>()
            scenario.onActivity {
                val viewer = it.viewModel.state.value.viewer?.getView() as? ViewGroup ?: return@onActivity
                val holder = viewer.descendants.filterIsInstance<PagerPageHolder>()
                    .firstOrNull { item -> item.page === page } ?: return@onActivity
                val image = holder.descendants.filterIsInstance<SubsamplingScaleImageView>().firstOrNull()
                    ?: return@onActivity
                if (!image.isReady || !image.isImageLoaded) return@onActivity
                val origin = IntArray(2).also(image::getLocationOnScreen)
                val visible = Rect()
                if (!image.getLocalVisibleRect(visible)) return@onActivity
                for ((x, y, color) in changes) {
                    val point = image.sourceToViewCoord(x + 0.5f, y + 0.5f) ?: continue
                    if (visible.contains(point.x.toInt(), point.y.toInt())) {
                        samples += Triple(origin[0] + point.x.toInt(), origin[1] + point.y.toInt(), color)
                    }
                }
            }
            val added = samples.count { it.third == Color.BLACK }
            val removed = samples.size - added
            if (added == 0 || removed == 0) return@waitFor false
            val screen = checkNotNull(automation.takeScreenshot())
            val matched = try {
                samples.all { (x, y, color) ->
                    val channel = Color.red(screen.getPixel(x, y))
                    if (color == Color.BLACK) channel < 64 else channel > 191
                }
            } finally {
                screen.recycle()
            }
            if (matched) {
                instrumentation.sendStatus(
                    2,
                    Bundle().apply {
                        putInt("addedInkSamples", added)
                        putInt("removedInkSamples", removed)
                    },
                )
            }
            matched
        }
    }

    @Test
    fun localArchiveChapterTranslationReopensTwoPagesAndKeepsVerifiedOriginalBackup() = checkLocalArchiveTranslation(
        "001",
    )

    @Test
    fun archiveChapterTranslationIncludesPngWithDataSuffix() = checkLocalArchiveTranslation("001.data")

    private fun checkLocalArchiveTranslation(firstName: String) = runBlocking<Unit> {
        val secondOriginal = sample(Color.BLUE)
        withFixture(archive = true, firstPageName = firstName, secondImage = secondOriginal) { fixture, server ->
            val originalArchive = fixture.file.readBytes()
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val activity = ready(scenario)
                val originalLoader = activity.viewModel.state.value.viewerChapters!!.currChapter.pageLoader
                assertTrue(originalLoader is ArchivePageLoader)
                val page = activity.viewModel.state.value.viewerChapters!!.currChapter.pages!![1]
                scenario.onActivity {
                    it.viewModel.state.value.viewer!!.moveToPage(page)
                }
                pageAction(
                    scenario,
                    page,
                    MR.strings.reader_translate_this_chapter,
                    forbidden = MR.strings.reader_translate_this_page,
                )
                waitFor(240000) {
                    server.failure?.let { throw AssertionError("Fixture HTTP failure", it) }
                    val current = activity.viewModel.state.value.viewerChapters?.currChapter
                    fixture.translator.isArchiveTranslated(fixture.uniFile) &&
                        current?.pageLoader is ArchivePageLoader && current.pageLoader !== originalLoader &&
                        current.pages?.size == 2
                }
                waitFor(10000) { activity.viewModel.state.value.currentPage == 2 }
                val pages = activity.viewModel.state.value.viewerChapters!!.currChapter.pages!!
                assertEquals("Originals and masks must not become reader pages", 2, pages.size)
                assertTrue(pages.all { it.status == Page.State.Ready })
                fixture.assertNoDownload()
                ZipFile(fixture.file).use { archive ->
                    val originals = ".yakuyomi/${OriginalMaterial.exactName(firstName)}"
                    assertEquals("Every reader page reached translation", 2, server.requests.size)
                    assertArrayEquals(
                        fixture.original,
                        archive.getInputStream(archive.getEntry(originals)).use { it.readBytes() },
                    )
                    val translated = archive.getInputStream(archive.getEntry("002.png")).use { it.readBytes() }
                    assertArrayEquals(translated, pages[1].displayStream!!().use { it.readBytes() })
                }
                val backups = fixture.file.parentFile!!.listFiles()!!.filter { it.name.endsWith(".bak") }
                assertEquals(1, backups.size)
                assertArrayEquals(originalArchive, backups.single().readBytes())
                assertEquals(2, server.requests.size)
            }
            val completedArchive = fixture.file.readBytes()
            fixture.checkReopenedPages(listOf(fixture.readFile(firstName), fixture.readFile("002.png")))
            assertArrayEquals(completedArchive, fixture.file.readBytes())
            fixture.restoreAndReopen(listOf(fixture.original, secondOriginal), firstName)
            assertEquals(2, server.requests.size)
        }
    }

    private suspend fun Fixture.restoreAndReopen(originals: List<ByteArray>, firstName: String = "001") {
        val names = listOf(firstName, "002.png")
        assertFalse(originals[0].contentEquals(originals[1]))
        assertArrayEquals(originals[0].copyOf(8), readFile(names[0]).copyOf(8))
        for ((index, name) in names.withIndex()) {
            assertFalse(readFile(name).contentEquals(originals[index]))
        }
        withMangaSettings {
            withMangaScreen {
                selectReRenderMethod(MR.strings.rerender_original)
                waitFor(30_000, "Restoring both local pages") {
                    manager.queueState.value.isEmpty() && TranslationBusy.active.value == 0 &&
                        names.withIndex().all { (index, name) -> readFile(name).contentEquals(originals[index]) }
                }
            }
        }
        checkReopenedPages(originals)
        withMangaSettings {
            withMangaScreen {
                selectReRenderMethod(MR.strings.rerender_boxfill)
                waitFor(30_000, "Reapplying the saved translations") {
                    manager.queueState.value.isEmpty() && TranslationBusy.active.value == 0 &&
                        names.withIndex().all { (index, name) -> !readFile(name).contentEquals(originals[index]) }
                }
            }
        }
        for ((index, name) in names.withIndex()) {
            val base = name.substringBeforeLast('.')
            val saved = JSONObject(readFile(".yakuyomi/$base.json").decodeToString())
            assertEquals("boxfill", saved.getString("method"))
            assertArrayEquals(originals[index], readFile(".yakuyomi/${OriginalMaterial.exactName(name)}"))
        }
        checkReopenedPages(names.map(::readFile))
    }

    @Test
    fun savedPageAndChapterUseFastRemovalWithoutAnAiModel() = runBlocking {
        withFixture(archive = false, pageCount = 1) { fixture, server ->
            val chapter = fixture.uniFile
            val name = "001.png"
            fixture.manager.translate(fixture.manga, listOf(fixture.chapter), method = "boxfill")
            waitFor(120_000) {
                fixture.manager.queueState.value.isEmpty() && TranslationBusy.active.value == 0 &&
                    fixture.translator.isChapterTranslated(chapter)
            }
            assertTrue(fixture.translator.reRenderPage(chapter, name, "boxfill"))
            val translated = fixture.readFile(name)
            assertFalse(translated.contentEquals(fixture.original))
            val noModels = object : ContextWrapper(context) {
                override fun getFilesDir(): File = fixture.file
            }
            check(TranslationEngineConfig.resolveInpaintModel(noModels) == null)
            val offline = PageTranslator(noModels)
            assertTrue(offline.reRenderPage(chapter, name, PageTranslator.ORIGINAL_METHOD))
            val failures = mutableListOf<TranslationFailureCode>()
            assertFalse(offline.reRenderPage(chapter, "absent.png", "auto_whole") { failures += it })
            assertTrue(failures.isEmpty())
            assertFalse(offline.reRenderPage(chapter, name, "auto_whole") { failures += it })
            assertEquals(listOf(TranslationFailureCode.MODEL_UNAVAILABLE), failures)
            var stop = false
            assertEquals(
                0,
                offline.reRenderChapter(chapter, "auto_whole", { done, total ->
                    assertEquals(0 to 1, done to total)
                    stop = true
                }, { stop }) { error("Paused chapter still attempted model setup: $it") },
            )
            assertEquals(0, offline.reRenderChapter(chapter, "auto_whole", { _, _ -> }, { false }) { failures += it })
            assertEquals(List(2) { TranslationFailureCode.MODEL_UNAVAILABLE }, failures)
            assertArrayEquals(fixture.original, fixture.readFile(name))
            val pageApplied = offline.reRenderPage(chapter, name, "boxfill")
            val pageOutput = fixture.readFile(name)
            assertTrue(offline.reRenderPage(chapter, name, PageTranslator.ORIGINAL_METHOD))
            assertArrayEquals(fixture.original, fixture.readFile(name))
            val count = offline.reRenderChapter(chapter, "boxfill")
            assertEquals("Model-free page and chapter fast removal", true to 1, pageApplied to count)
            assertArrayEquals(translated, pageOutput)
            assertArrayEquals(translated, fixture.readFile(name))
            assertArrayEquals(fixture.original, fixture.readFile(".yakuyomi/001.orig.png"))
            assertEquals(1, server.requests.size)
        }
    }

    private fun Fixture.checkReopenedPages(expected: List<ByteArray>) {
        ActivityScenario.launch<ReaderActivity>(intent()).use { scenario ->
            val activity = ready(scenario, expectedPages = expected.size)
            val pages = checkNotNull(activity.viewModel.state.value.viewerChapters?.currChapter?.pages)
            for ((index, page) in pages.withIndex()) {
                showReaderPage(scenario, page)
                assertFalse(page.isOriginalPreview)
                assertArrayEquals(expected[index], checkNotNull(page.displayStream).invoke().use { it.readBytes() })
            }
        }
    }

    @Test
    fun translatedArchiveReRendersFromChapterAndWholeBookMenus() = runBlocking {
        withFixture(archive = true) { fixture, server ->
            val originalArchive = fixture.file.readBytes()
            val pages = listOf("001", "002")
            fun hasMethod(method: String) = ZipFile(fixture.file).use { archive ->
                pages.all { page ->
                    val entry = archive.getEntry(".yakuyomi/$page.json") ?: return@all false
                    archive.getInputStream(entry).bufferedReader().use {
                        JSONObject(it.readText()).getString("method") == method
                    }
                }
            }
            fun awaitArchive(method: String) {
                waitFor(120_000) {
                    server.failure?.let { throw AssertionError("Translation fixture failed", it) }
                    check(fixture.manager.queueState.value.none { it.status == TranslationItem.Status.ERROR })
                    fixture.manager.queueState.value.isEmpty() && TranslationBusy.active.value == 0 && hasMethod(method)
                }
                assertTrue(fixture.translator.isArchiveTranslated(fixture.uniFile))
                assertEquals(2, server.requests.size)
                ZipFile(fixture.file).use { archive ->
                    for (page in pages) {
                        val saved = archive.getEntry(".yakuyomi/$page.orig.png")
                        assertArrayEquals(fixture.original, archive.getInputStream(saved).use { it.readBytes() })
                    }
                }
                InstrumentationRegistry.getInstrumentation().sendStatus(
                    2,
                    Bundle().apply {
                        putString("archiveRemovalMethod", method)
                        putInt("archivePages", pages.size)
                        putInt("translationRequests", server.requests.size)
                    },
                )
            }
            fixture.manager.translate(fixture.manga, listOf(fixture.chapter), method = "boxfill")
            awaitArchive("boxfill")
            val translatedArchive = fixture.file.readBytes()
            withMangaSettings {
                fixture.withMangaScreen {
                    fixture.selectReRenderMethod(MR.strings.rerender_auto_whole)
                    awaitArchive("auto_whole")
                }
                val aiArchive = fixture.file.readBytes()
                fixture.withMangaScreen {
                    clickMangaAction(MR.strings.action_menu_overflow_description)
                    clickMangaAction(MR.strings.rerender_all_book)
                    awaitArchive("boxfill")
                }
                val backups = fixture.file.parentFile!!.listFiles().orEmpty().filter { it.name.endsWith(".bak") }
                assertEquals(3, backups.size)
                for (expected in listOf(originalArchive, translatedArchive, aiArchive)) {
                    assertEquals(1, backups.count { it.readBytes().contentEquals(expected) })
                }
                InstrumentationRegistry.getInstrumentation().sendStatus(
                    2,
                    Bundle().apply {
                        putString("wholeBookMenu", context.stringResource(MR.strings.rerender_all_book))
                        putInt("verifiedArchiveBackups", backups.size)
                    },
                )
            }
        }
    }

    @Test
    fun directoryMenusReRenderFromCommittedPageWithoutOptionalMaterials() = runBlocking {
        checkJournalMenus(null)
    }

    @Test
    fun documentTreeMenusReRenderAndReaderReopensTheCommittedPage() = runBlocking {
        val session = SafAliasDocumentsProvider.createSession(context)
        try {
            checkJournalMenus(session)
        } finally {
            session.close()
        }
    }

    private suspend fun checkJournalMenus(session: SafAliasDocumentsProvider.Session?) {
        withFixture(archive = false, pageCount = 1, treeSession = session) { fixture, server ->
            val page = "001.png"
            val materials = File(fixture.file, ".yakuyomi").apply { check(mkdir()) }
            val original = File(materials, "001.orig.png").apply { writeBytes(fixture.original) }
            val chapter = checkNotNull(
                Injekt.get<StorageManager>().getLocalSourceDirectory()?.findFile(fixture.manga.title)
                    ?.findFile(fixture.chapter.name),
            )
            assertEquals(if (session == null) "file" else "content", chapter.uri.scheme)
            val store = PartialPageStore.forUniFile(context, chapter, checkNotNull(chapter.findFile(".yakuyomi")))
            var previousWrites = 0
            fun awaitGeneration(expected: Long): PartialPageStore.State {
                waitFor(30_000) {
                    server.failure?.let { throw AssertionError("Translation fixture failed", it) }
                    check(fixture.manager.queueState.value.none { it.status == TranslationItem.Status.ERROR })
                    fixture.manager.queueState.value.isEmpty() && TranslationBusy.active.value == 0 &&
                        store.currentStateInfo(page)?.generation == expected
                }
                val state = checkNotNull(store.load(page, recover = false))
                assertTrue(state.complete)
                assertEquals(1, server.requests.size)
                assertEquals(state.outputSha256, PartialPageStore.sha256(File(fixture.file, page).readBytes()))
                assertArrayEquals(fixture.original, original.readBytes())
                if (session != null) {
                    val pageId = session.documentId(File(fixture.file, page))
                    val writes = session.writeModes.count { it.first == pageId }
                    assertTrue("Generation $expected must write the visible document", writes > previousWrites)
                    previousWrites = writes
                }
                InstrumentationRegistry.getInstrumentation().sendStatus(
                    2,
                    Bundle().apply {
                        putLong("committedGeneration", state.generation)
                        putInt("translationRequests", server.requests.size)
                        if (session != null) putInt("visibleDocumentWrites", previousWrites)
                    },
                )
                return state
            }
            fixture.manager.translate(fixture.manga, listOf(fixture.chapter), method = "boxfill")
            val initial = awaitGeneration(1)
            val json = File(materials, "001.json")
            val mask = File(materials, "001.mask.png")
            check(json.delete() && mask.delete())
            withMangaSettings {
                if (session != null) {
                    val pageId = session.documentId(File(fixture.file, page))
                    check(session.failNextWriteDocumentId.compareAndSet(null, pageId))
                    fixture.withMangaScreen {
                        fixture.selectReRenderMethod(MR.strings.rerender_boxfill)
                        waitFor(30_000) {
                            fixture.manager.queueState.value.singleOrNull()?.let {
                                it.chapter.id == fixture.chapter.id && it.kind == TranslationItem.Kind.RERENDER &&
                                    it.status == TranslationItem.Status.ERROR && it.method == "boxfill"
                            } == true && TranslationBusy.active.value == 0
                        }
                    }
                    check(session.failNextWriteDocumentId.get() == null)
                    assertEquals(initial, store.load(page, recover = false))
                    assertArrayEquals(store.readOutput(initial), File(fixture.file, page).readBytes())
                    assertArrayEquals(fixture.original, original.readBytes())
                    assertEquals(1, server.requests.size)
                    previousWrites = session.writeModes.count { it.first == pageId }
                    InstrumentationRegistry.getInstrumentation().sendStatus(
                        2,
                        Bundle().apply {
                            putLong("generationAfterRollback", initial.generation)
                            putInt("visibleWritesAfterRollback", previousWrites)
                        },
                    )
                    // The chapter's error button retries the failed operation with its original method.
                    check(session.failNextWriteDocumentId.compareAndSet(null, pageId))
                    val drain = failureField(fixture.manager, "drainMutex").get(fixture.manager) as Mutex
                    drain.withLock {
                        fixture.withMangaScreen {
                            checkOnlineReaderAction(context.packageName, fixture.chapter.name, null, click = false)
                            checkOnlineReaderAction(
                                context.packageName,
                                context.stringResource(MR.strings.action_translate),
                                context.stringResource(MR.strings.action_rerender),
                                click = true,
                            )
                            waitFor(10_000) {
                                fixture.manager.queueState.value.singleOrNull()?.status == TranslationItem.Status.QUEUE
                            }
                            val retry = fixture.manager.queueState.value.single()
                            assertEquals(fixture.chapter.id, retry.chapter.id)
                            assertEquals(TranslationItem.Kind.RERENDER, retry.kind)
                            assertEquals("boxfill", retry.method)
                        }
                    }
                    waitFor(30_000) {
                        session.failNextWriteDocumentId.get() == null &&
                            fixture.manager.queueState.value.singleOrNull()?.status == TranslationItem.Status.ERROR &&
                            TranslationBusy.active.value == 0
                    }
                    assertEquals(initial, store.load(page, recover = false))
                }
                fixture.withMangaScreen {
                    val retryWrite = session?.gateNextWrite(File(fixture.file, page))
                    try {
                        fixture.selectReRenderMethod(MR.strings.rerender_auto_whole)
                        if (retryWrite != null) {
                            check(retryWrite.awaitEntered(10_000)) {
                                "Menu retry did not reach the provider: ${fixture.manager.queueState.value.map {
                                    it.status to it.method
                                }}"
                            }
                            val retry = fixture.manager.queueState.value.single()
                            assertEquals(fixture.chapter.id, retry.chapter.id)
                            assertEquals(TranslationItem.Kind.RERENDER, retry.kind)
                            assertEquals(TranslationItem.Status.TRANSLATING, retry.status)
                            assertEquals("auto_whole", retry.method)
                            InstrumentationRegistry.getInstrumentation().sendStatus(
                                2,
                                Bundle().apply { putString("retriedRemovalMethod", retry.method) },
                            )
                        }
                    } finally {
                        retryWrite?.release()
                    }
                    val ai = awaitGeneration(2)
                    assertEquals(initial.revision, ai.baseRevision)
                    assertEquals(initial.progressPayload, ai.progressPayload)
                    assertEquals(initial.rawMaskSha256, ai.rawMaskSha256)
                }
                fixture.withMangaScreen {
                    clickMangaAction(MR.strings.action_menu_overflow_description)
                    clickMangaAction(MR.strings.rerender_all_book)
                    val fast = awaitGeneration(3)
                    assertEquals(initial.progressPayload, fast.progressPayload)
                    assertEquals(initial.rawMaskSha256, fast.rawMaskSha256)
                }
            }
            assertFalse(json.exists() || mask.exists())
            if (session != null) {
                ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                    val activity = ready(scenario, expectedPages = 1)
                    val opened = checkNotNull(activity.viewModel.state.value.viewerChapters).currChapter
                    assertTrue(opened.pageLoader is DirectoryPageLoader)
                    val displayed = checkNotNull(opened.pages).single()
                    assertEquals(checkNotNull(chapter.findFile(page)).uri, displayed.uri)
                    val bytes = File(fixture.file, page).readBytes()
                    assertFalse(bytes.contentEquals(fixture.original))
                    assertArrayEquals(bytes, checkNotNull(displayed.displayStream).invoke().use { it.readBytes() })
                    assertEquals(1, server.requests.size)
                    InstrumentationRegistry.getInstrumentation().sendStatus(
                        2,
                        Bundle().apply { putInt("readerVerifiedBytes", bytes.size) },
                    )
                }
            }
        }
    }

    private suspend fun withMangaSettings(block: suspend () -> Unit) {
        OnlineReaderSettings(context).use { settings ->
            val base = Injekt.get<BasePreferences>()
            settings.set(base.shownOnboardingFlow, true)
            settings.set(base.incognitoMode, base.incognitoMode.get())
            settings.set(Injekt.get<LibraryPreferences>().autoRefreshMangaOnOpen, false)
            settings.set(Injekt.get<TranslationPreferences>().quickstartShown, true)
            block()
        }
    }

    private fun Fixture.withMangaScreen(block: () -> Unit) {
        val intent = Intent(context, MainActivity::class.java).setAction(Constants.SHORTCUT_MANGA)
            .putExtra(Constants.MANGA_EXTRA, manga.id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        ActivityScenario.launch<MainActivity>(intent).use { block() }
    }

    private fun Fixture.selectReRenderMethod(method: StringResource) {
        checkOnlineReaderAction(context.packageName, chapter.name, null, true, longClick = true)
        clickMangaAction(MR.strings.action_rerender)
        clickMangaAction(method)
    }

    private fun clickMangaAction(label: StringResource) =
        checkOnlineReaderAction(context.packageName, context.stringResource(label), null, true)

    @Test
    fun queueMethodChangesTranslationsAndPreservesTheEarlierReRender() = runBlocking {
        withQueueFixture {
            val chapters = listOf(chapter)
            manager.reRender(manga, chapters, "boxfill")
            manager.translate(manga, chapters, method = "auto_whole")
            val (locked, editable) = manager.queueState.value
            assertEquals(TranslationItem.Kind.RERENDER, locked.kind)
            assertEquals(TranslationItem.Kind.TRANSLATE, editable.kind)
            withQueueScreen {
                clickMangaAction(MR.strings.rerender_auto_whole)
                clickMangaAction(MR.strings.rerender_boxfill)
                waitFor(5_000) { manager.queueState.value == listOf(locked, editable.copy(method = "boxfill")) }
            }
            withQueueScreen {
                clickMangaAction(MR.strings.rerender_boxfill)
                clickMangaAction(MR.strings.rerender_auto_whole)
                waitFor(5_000) { manager.queueState.value == listOf(locked, editable) }
                val saved = queueStore.restore()
                assertEquals(listOf("boxfill", null), saved.map { it.reRenderMethod })
                assertEquals("auto_whole", saved.last().method)
            }
            manager.cancel(listOf(chapter.id))
            manager.reRender(manga, chapters, PageTranslator.ORIGINAL_METHOD)
            withQueueScreen {
                clickMangaAction(MR.strings.rerender_original)
                val queued = context.stringResource(MR.strings.translation_status_queued)
                checkOnlineReaderAction(
                    context.packageName,
                    "${chapter.name} • $queued",
                    context.stringResource(MR.strings.rerender_auto_whole),
                    click = false,
                )
            }
        }
    }

    @Test
    fun selectingTheDisplayedQueueMethodUpdatesOtherChapters() = runBlocking {
        withQueueFixture {
            val repository = Injekt.get<ChapterRepository>()
            val extra = Chapter.create().copy(mangaId = manga.id, url = "${manga.url}/second", name = "Second")
            val second = repository.addAll(listOf(extra)).single()
            try {
                manager.translate(manga, listOf(chapter), method = "boxfill")
                manager.translate(manga, listOf(second), method = "auto_whole")
                assertEquals(listOf("boxfill", "auto_whole"), manager.queueState.value.map { it.method })
                withQueueScreen {
                    clickMangaAction(MR.strings.rerender_boxfill)
                    checkOnlineReaderAction(
                        context.packageName,
                        context.stringResource(MR.strings.rerender_auto_whole),
                        null,
                        click = false,
                    )
                    clickMangaAction(MR.strings.rerender_boxfill)
                    val expected = listOf("boxfill", "boxfill")
                    waitFor(5_000) { manager.queueState.value.map { it.method } == expected }
                    assertEquals(expected, queueStore.restore().map { it.method })
                }
            } finally {
                manager.cancel(listOf(second.id))
                check(repository.getChapterById(second.id)?.mangaId == manga.id)
                repository.removeChaptersWithIds(listOf(second.id))
            }
        }
    }

    private suspend fun withQueueFixture(block: suspend Fixture.() -> Unit) {
        withFixture(archive = false, pageCount = 1) { fixture, server ->
            withMangaSettings {
                val drain = failureField(fixture.manager, "drainMutex").get(fixture.manager) as Mutex
                drain.withLock {
                    try {
                        fixture.block()
                        assertTrue(server.requests.isEmpty())
                    } finally {
                        fixture.manager.cancel(listOf(fixture.chapter.id))
                    }
                }
            }
        }
    }

    private fun queueIntent() = Intent(context, MainActivity::class.java).setAction(Constants.SHORTCUT_LIBRARY)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)

    private suspend fun Fixture.withQueueScreen(block: suspend () -> Unit) {
        ActivityScenario.launch<MainActivity>(queueIntent()).use {
            clickMangaAction(MR.strings.label_translation)
            checkOnlineReaderAction(context.packageName, manga.title, null, click = false)
            block()
        }
    }

    @Test
    fun tabletQueueRecoversOneRowPerChapterAndKindFromStoredDuplicates() = runBlocking {
        withQueueFixture {
            OnlineReaderSettings(context).use { settings ->
                settings.set(Injekt.get<UiPreferences>().tabletUiMode, TabletUiMode.ALWAYS)
                val translation = TranslationStore.Saved(
                    manga.id,
                    chapter.id,
                    "boxfill",
                    null,
                    errored = true,
                    failureCode = TranslationFailureCode.SERVER_HTTP,
                    failureHttpCode = 503,
                )
                val stale = translation.copy(reRenderMethod = "auto_tile", failureCode = TranslationFailureCode.STORAGE)
                val requested = stale.copy(
                    reRenderMethod = PageTranslator.ORIGINAL_METHOD,
                    errored = false,
                    paused = true,
                )
                val night = translation.copy(
                    nightRender = true,
                    failureCode = TranslationFailureCode.IMAGE_READ,
                    failureHttpCode = null,
                )
                queueStore.save(
                    listOf(
                        stale,
                        translation,
                        requested,
                        requested.copy(reRenderMethod = "boxfill"),
                        night,
                        translation.copy(failureHttpCode = 502),
                    ),
                    paused = false,
                    nightPaused = false,
                )
                failureField(manager, "restored").setBoolean(manager, false)
                manager.ensureRestored()
                val rows = manager.queueState.value
                val kinds =
                    listOf(TranslationItem.Kind.TRANSLATE, TranslationItem.Kind.RERENDER, TranslationItem.Kind.NIGHT)
                emitOnlineReaderFlow("restoredDuplicateRows", JSONObject().put("rows", rows.size))
                assertEquals(kinds, rows.map { it.kind })
                assertEquals(503, rows.first().failureHttpCode)
                assertEquals(TranslationFailureCode.IMAGE_READ, rows.last().failureCode)
                assertTrue(rows[1].paused)
                assertEquals(PageTranslator.ORIGINAL_METHOD, rows[1].method)
                assertNull(rows[1].failureCode)
                val saved = queueStore.restore()
                assertEquals(3, saved.size)
                assertEquals(PageTranslator.ORIGINAL_METHOD, saved[1].reRenderMethod)
                assertTrue(saved[1].paused && !saved[1].errored)
                withQueueScreen {
                    assertQueueChapterStatus(MR.strings.translation_status_error)
                    assertQueueChapterStatus(MR.strings.queue_manga_paused)
                    clickMangaAction(MR.strings.action_resume)
                    assertQueueChapterStatus(MR.strings.translation_status_queued)
                }
                val resumed = manager.queueState.value
                assertEquals(listOf(rows.first(), rows[1].copy(paused = false), rows.last()), resumed)
                assertFalse(queueStore.restore()[1].paused)
            }
        }
    }

    @Test
    fun restoredNightDuplicatesKeepTheStrongestForceRequestAndLiveTranslation() = runBlocking {
        withQueueFixture {
            manager.translate(manga, listOf(chapter), method = "boxfill")
            val live = manager.queueState.value.single()
            val old = TranslationStore.Saved(manga.id, chapter.id, "auto_tile", null, errored = true)
            val night = old.copy(nightRender = true, errored = false)
            for (expected in listOf(200L, 0L)) {
                queueStore.save(
                    listOf(
                        old,
                        night.copy(nightForce = 100L, paused = true),
                        night.copy(nightForce = expected),
                        night.copy(nightForce = -1L),
                        old.copy(errored = false),
                    ),
                    paused = false,
                    nightPaused = false,
                )
                failureField(manager, "restored").setBoolean(manager, false)
                manager.ensureRestored()
                val rows = manager.queueState.value
                assertEquals(2, rows.size)
                assertEquals(live, rows.first())
                assertEquals(TranslationItem.Kind.NIGHT, rows.last().kind)
                assertFalse(rows.last().paused)
                assertEquals(expected, queueStore.restore().single { it.nightRender }.nightForce)
                manager.cancel(listOf(chapter.id), TranslationItem.Kind.NIGHT)
            }
        }
    }

    @Test
    fun repeatedChapterInNightRequestProducesOnePersistedTabletRow() = runBlocking {
        withQueueFixture {
            OnlineReaderSettings(context).use { settings ->
                settings.set(Injekt.get<UiPreferences>().tabletUiMode, TabletUiMode.ALWAYS)
                settings.set(Injekt.get<TranslationPreferences>().nightReadEnabled, true)
                val nightDrain = failureField(manager, "nightDrainMutex").get(manager) as Mutex
                nightDrain.withLock {
                    try {
                        assertTrue(manager.nightRender(manga, listOf(chapter, chapter), force = true))
                        val rows = manager.queueState.value
                        emitOnlineReaderFlow("repeatedNightRows", JSONObject().put("rows", rows.size))
                        assertEquals(1, rows.size)
                        assertEquals(TranslationItem.Kind.NIGHT, rows.single().kind)
                        assertEquals(0L, queueStore.restore().single().nightForce)
                        withQueueScreen {
                            assertQueueChapterStatus(MR.strings.translation_status_queued, night = true)
                            clickMangaAction(MR.strings.queue_pause_night)
                            assertQueueChapterStatus(MR.strings.queue_manga_paused, night = true)
                        }
                        assertTrue(queueStore.restoreNightPaused())
                    } finally {
                        manager.cancel(listOf(chapter.id), TranslationItem.Kind.NIGHT)
                        if (manager.isNightPaused.value) manager.resume(night = true)
                    }
                }
            }
        }
    }

    @Test
    fun selectingAnotherQueueBookShowsItsFirstChapter() = verifyQueueBookSelection(cancelSelected = false)

    @Test
    fun removingTheSelectedQueueBookShowsTheRemainingBooksFirstChapter() = verifyQueueBookSelection(
        cancelSelected = true,
    )

    @OptIn(ExperimentalTestApi::class)
    private fun verifyQueueBookSelection(cancelSelected: Boolean) = runEmptyComposeUiTest {
        runBlocking {
            withQueueFixture {
                OnlineReaderSettings(context).use { settings ->
                    settings.set(Injekt.get<UiPreferences>().tabletUiMode, TabletUiMode.ALWAYS)
                    val books = Injekt.get<MangaRepository>()
                    val chapters = Injekt.get<ChapterRepository>()
                    val title = "${manga.title} Second"
                    check(books.getMangaByUrlAndSourceId(title, LocalSource.ID) == null)
                    val newBook = Manga.create().copy(
                        source = LocalSource.ID,
                        title = title,
                        url = title,
                        initialized = true,
                    )
                    val other = books.insertNetworkManga(listOf(newBook)).single()
                    try {
                        val rows = chapters.addAll(
                            listOf(manga, other).flatMap { book ->
                                (1..16).map { i ->
                                    Chapter.create().copy(
                                        mangaId = book.id,
                                        name = "Book ${book.id} chapter $i",
                                        url = "${book.url}/scroll-$i",
                                    )
                                }
                            },
                        )
                        try {
                            val (first, second) = rows.partition { it.mangaId == manga.id }
                            assertEquals(16, first.size)
                            assertEquals(16, second.size)
                            manager.translate(manga, first)
                            manager.translate(other, second)
                            withMeasuredQueue {
                                val detail = hasScrollToIndexAction() and hasAnyDescendant(hasText(first.first().name))
                                onNode(detail, useUnmergedTree = true).performScrollToIndex(9)
                                val middle = first[8]
                                manager.pauseChapter(middle.id, TranslationItem.Kind.TRANSLATE)
                                val paused = context.stringResource(MR.strings.queue_manga_paused)
                                onNode(hasContentDescription("${middle.name} • $paused")).assertIsDisplayed()

                                if (cancelSelected) {
                                    manager.cancelManga(manga.id, night = false)
                                } else {
                                    val priority = context.stringResource(MR.strings.action_priority_translate)
                                    val cards = hasScrollToIndexAction() and
                                        hasAnyDescendant(hasContentDescription(priority))
                                    onNode(cards, useUnmergedTree = true).performScrollToNode(hasText(title))
                                    onNodeWithText(title, useUnmergedTree = true).performTouchInput { click() }
                                }
                                val labels = onAllNodesWithText(
                                    "Book ${other.id} chapter ",
                                    substring = true,
                                    useUnmergedTree = true,
                                )
                                waitUntil("Newly selected book is visible", timeoutMillis = 5_000) {
                                    labels.fetchSemanticsNodes().any { !it.boundsInRoot.isEmpty }
                                }
                                val top = labels.fetchSemanticsNodes().filterNot { it.boundsInRoot.isEmpty }
                                    .minBy { it.boundsInRoot.top }
                                assertEquals(
                                    "First visible chapter of newly selected book",
                                    second.first().name,
                                    top.config[SemanticsProperties.Text].single().text,
                                )
                            }
                        } finally {
                            val ids = rows.map { it.id }
                            manager.cancel(ids)
                            chapters.removeChaptersWithIds(ids)
                        }
                    } finally {
                        removeLocalReaderFixtureRows(title, other.id, null)
                    }
                }
            }
        }
    }

    @Test
    fun tabletQueueShowsFullStatusForLongChapterTitles() = verifyLongChapterStatus(TabletUiMode.ALWAYS)

    @Test
    fun phoneQueueShowsFullStatusForLongChapterTitles() = verifyLongChapterStatus(TabletUiMode.NEVER)

    @OptIn(ExperimentalTestApi::class)
    private fun verifyLongChapterStatus(mode: TabletUiMode) = runEmptyComposeUiTest {
        runBlocking {
            withQueueFixture {
                OnlineReaderSettings(context).use { settings ->
                    settings.set(Injekt.get<UiPreferences>().tabletUiMode, mode)
                    val named = chapter.copy(name = "긴 회차 제목 ".repeat(15) + "마지막")
                    manager.translate(manga, listOf(named))
                    withMeasuredQueue {
                        if (mode == TabletUiMode.NEVER) onNodeWithText(manga.title).performClick()
                        assertFullQueueStatus(
                            named.name,
                            context.stringResource(MR.strings.translation_status_queued),
                        )
                        onNode(hasContentDescription(context.stringResource(MR.strings.queue_pause_translate)))
                            .performClick()
                        try {
                            assertFullQueueStatus(named.name, context.stringResource(MR.strings.queue_manga_paused))
                            assertFullQueueStatus(manga.title, bookQueueSummary(paused = true))
                        } finally {
                            if (manager.isTranslatePaused.value) manager.resume(night = false)
                        }
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun tabletQueueKeepsProgressAndFailureVisibleDuringTranslation() = runEmptyComposeUiTest {
        runBlocking {
            withFixture(archive = false, pageCount = 1) { fixture, server ->
                withMangaSettings {
                    OnlineReaderSettings(context).use { settings ->
                        settings.set(Injekt.get<UiPreferences>().tabletUiMode, TabletUiMode.ALWAYS)
                        val named = fixture.chapter.copy(name = "Long chapter title ".repeat(10))
                        val requested = CountDownLatch(1)
                        val respond = CountDownLatch(1)
                        server.beforeResponse = {
                            requested.countDown()
                            check(respond.await(45, TimeUnit.SECONDS))
                        }
                        server.responseStatus = { _, _ -> 401 }
                        try {
                            fixture.manager.translate(fixture.manga, listOf(named))
                            check(requested.await(90, TimeUnit.SECONDS)) { "OCR request did not reach fixture" }
                            withMeasuredQueue {
                                val running = context.stringResource(MR.strings.translation_status_translating)
                                assertFullQueueStatus(named.name, "$running 0/1")
                                respond.countDown()
                                waitFor(30_000) {
                                    fixture.manager.queueState.value.singleOrNull()?.failureCode ==
                                        TranslationFailureCode.SERVER_AUTH
                                }
                                assertFullQueueStatus(
                                    named.name,
                                    context.stringResource(MR.strings.translation_status_error),
                                )
                            }
                            assertEquals(1, server.requests.size)
                            assertArrayEquals(fixture.original, fixture.readFile("001.png"))
                        } finally {
                            respond.countDown()
                            fixture.manager.cancel(listOf(named.id))
                        }
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.withMeasuredQueue(block: () -> Unit) {
        ActivityScenario.launch<MainActivity>(queueIntent()).use {
            val tab = context.stringResource(MR.strings.label_translation)
            onNode(hasText(tab) or hasContentDescription(tab)).performClick()
            block()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    private fun ComposeUiTest.assertFullQueueStatus(title: String, expected: String) {
        val labels = (hasText(expected) and hasAnySibling(hasText(title))) or hasText("$title • $expected")
        val node = onNode(labels, useUnmergedTree = true).assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.single()
        val last = layout.layoutInput.text.length - 1
        val line = layout.getLineForOffset(last)
        assertTrue(
            "Queue status '$expected' ends at $last, visible line ends at ${layout.getLineEnd(line, true)}",
            !layout.isLineEllipsized(line) && layout.getLineEnd(line, visibleEnd = true) > last,
        )
        val semantics = node.fetchSemanticsNode()
        val bounds = semantics.boundsInRoot
        val origin = semantics.positionInRoot
        val start = layout.layoutInput.text.text.lastIndexOf(expected)
        assertTrue(start >= 0)
        for (offset in start..last) {
            if (layout.layoutInput.text[offset].isWhitespace()) continue
            val glyph = layout.getBoundingBox(offset).translate(origin)
            assertTrue(
                "Glyph $offset of '$expected' at $glyph falls outside $bounds",
                glyph.width > 0 && glyph.height > 0 && glyph.left >= bounds.left - 1 &&
                    glyph.top >= bounds.top - 1 && glyph.right <= bounds.right + 1 && glyph.bottom <= bounds.bottom + 1,
            )
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(
            2,
            Bundle().apply {
                putString("visibleQueueStatus", expected)
                putString("layoutPixels", "${layout.size.width}x${layout.size.height}")
                putString("paragraphPixels", "${layout.multiParagraph.width}x${layout.multiParagraph.height}")
                putBoolean("reportedWidthOverflow", layout.didOverflowWidth)
                putBoolean("reportedHeightOverflow", layout.didOverflowHeight)
            },
        )
    }

    @Test
    fun tabletQueueBookActionsRespondToTouch() = touchBookActions(TabletUiMode.ALWAYS)

    @Test
    fun phoneQueueBookActionsRespondToTouch() = touchBookActions(TabletUiMode.NEVER)

    private fun touchBookActions(mode: TabletUiMode) = runBlocking {
        withQueueFixture {
            OnlineReaderSettings(context).use { settings ->
                settings.set(Injekt.get<UiPreferences>().tabletUiMode, mode)
                manager.translate(manga, listOf(chapter), method = "boxfill")
                manager.reRender(manga, listOf(chapter), "boxfill")
                manager.pauseManga(manga.id, night = false)
                withQueueScreen {
                    tapQueueControl(MR.strings.action_priority_translate)
                    waitFor(5_000) { manager.pausedMangas.value.isEmpty() }
                    tapQueueControl(MR.strings.action_pause)
                    waitFor(5_000) { manager.pausedMangas.value.contains(manager.queueState.value.first().poolKey) }
                    val saved = queueStore.restore()
                    assertEquals(2, saved.size)
                    assertTrue(saved.all { it.mangaPaused && !it.paused })
                    tapQueueControl(MR.strings.action_resume)
                    waitFor(5_000) { manager.pausedMangas.value.isEmpty() }
                    tapQueueControl(MR.strings.rerender_boxfill)
                    clickMangaAction(MR.strings.rerender_auto_whole)
                    waitFor(5_000) { manager.queueState.value.first().method == "auto_whole" }
                    tapQueueControl(MR.strings.action_cancel)
                    waitFor(5_000) { manager.queueState.value.isEmpty() }
                    assertTrue(queueStore.restore().isEmpty())
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun tapQueueControl(label: StringResource) {
        val text = context.stringResource(label)
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val bounds = Rect()
        waitFor(5_000, "Visible touch target: $text") {
            val roots = accessibilityRoots(automation)
            try {
                roots.filter { it.packageName == context.packageName }.any { root ->
                    val node = findVisibleNode(root) { it.text?.toString() == text || it.contentDescription == text }
                        ?: return@any false
                    try {
                        node.getBoundsInScreen(bounds)
                        !bounds.isEmpty
                    } finally {
                        node.recycle()
                    }
                }
            } finally {
                roots.forEach { it.recycle() }
            }
        }
        val command = "input tap ${bounds.centerX()} ${bounds.centerY()}"
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use {
            check(it.readBytes().isEmpty()) { "Touch input failed for $text" }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun releasingAReorderedBookRemovesAGroupCancelledDuringTheDrag() = runEmptyComposeUiTest {
        runBlocking {
            withQueueFixture {
                OnlineReaderSettings(context).use { settings ->
                    settings.set(Injekt.get<UiPreferences>().tabletUiMode, TabletUiMode.NEVER)
                    settings.set(Injekt.get<TranslationPreferences>().nightReadEnabled, true)
                    val nightDrain = failureField(manager, "nightDrainMutex").get(manager) as Mutex
                    val translate = TranslationItem.Kind.TRANSLATE
                    val night = TranslationItem.Kind.NIGHT
                    nightDrain.withLock {
                        manager.translate(manga, listOf(chapter))
                        try {
                            assertTrue(manager.nightRender(manga, listOf(chapter)))
                            withMeasuredQueue {
                                val titles = onAllNodesWithText(manga.title, useUnmergedTree = true)
                                titles.assertCountEquals(2)
                                assertEquals(listOf(translate, night), manager.queueState.value.map { it.kind })
                                val centers = titles.fetchSemanticsNodes().map { it.boundsInRoot.center }
                                val root = onRoot()
                                root.performTouchInput {
                                    down(centers.last())
                                    advanceEventTime(ViewConfiguration.getLongPressTimeout().toLong() + 100)
                                    for (step in 1..10) {
                                        moveTo(centers.last() + (centers.first() - centers.last()) * (step / 10f), 32)
                                    }
                                }
                                try {
                                    waitUntil("Night group moved ahead of translation", timeoutMillis = 5_000) {
                                        manager.queueState.value.map { it.kind } == listOf(night, translate)
                                    }
                                    manager.cancel(listOf(chapter.id), translate)
                                    assertEquals(night, manager.queueState.value.single().kind)
                                    waitForIdle()
                                } finally {
                                    root.performTouchInput { up() }
                                }
                                titles.assertCountEquals(1)
                                onNodeWithText(context.stringResource(MR.strings.queue_kind_nightread))
                                    .assertIsDisplayed()
                            }
                            assertTrue(queueStore.restore().single().nightRender)
                        } finally {
                            manager.cancel(listOf(chapter.id), night)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun reopenedQueueShowsBookAndChapterPausesIndependently() = runBlocking {
        withQueueFixture {
            OnlineReaderSettings(context).use { settings ->
                settings.set(Injekt.get<UiPreferences>().tabletUiMode, TabletUiMode.NEVER)
                manager.translate(manga, listOf(chapter))
                withQueueScreen {
                    clickMangaAction(MR.strings.action_pause)
                    waitFor(5_000) { manager.pausedMangas.value.contains(manager.queueState.value.single().poolKey) }
                    val saved = queueStore.restore().single()
                    assertTrue(saved.mangaPaused)
                    assertFalse(saved.paused)
                }
                withQueueScreen {
                    checkOnlineReaderAction(context.packageName, manga.title, null, click = true)
                    assertQueueChapterStatus(MR.strings.queue_manga_paused)
                    // Only the chapter still has a pause button, so this adds an independent hold.
                    clickMangaAction(MR.strings.action_pause)
                    waitFor(5_000) { manager.queueState.value.single().paused }
                }
                withQueueScreen {
                    clickMangaAction(MR.strings.action_resume)
                    waitFor(5_000) { manager.pausedMangas.value.isEmpty() }
                    val saved = queueStore.restore().single()
                    assertFalse(saved.mangaPaused)
                    assertTrue(saved.paused)
                    checkOnlineReaderAction(context.packageName, manga.title, null, click = true)
                    assertQueueChapterStatus(MR.strings.queue_manga_paused)
                    clickMangaAction(MR.strings.action_resume)
                    assertQueueChapterStatus(MR.strings.translation_status_queued)
                    assertFalse(queueStore.restore().single().paused)
                }
            }
        }
    }

    @Test
    fun tabletQueueShowsPoolPauseInTheSelectedChapter() = runBlocking {
        withQueueFixture {
            OnlineReaderSettings(context).use { settings ->
                settings.set(Injekt.get<UiPreferences>().tabletUiMode, TabletUiMode.ALWAYS)
                manager.translate(manga, listOf(chapter))
                try {
                    withQueueScreen {
                        // The tablet detail pane exposes the selected chapter without expanding its book.
                        assertQueueChapterStatus(MR.strings.translation_status_queued)
                        clickMangaAction(MR.strings.queue_pause_translate)
                        waitFor(5_000) { manager.isTranslatePaused.value }
                        val saved = queueStore.restore().single()
                        assertTrue(queueStore.restorePaused())
                        assertFalse(saved.paused || saved.mangaPaused)
                        assertBookQueueSummary(paused = true)
                        assertQueueChapterStatus(MR.strings.queue_manga_paused)
                        clickMangaAction(MR.strings.queue_resume_translate)
                        assertQueueChapterStatus(MR.strings.translation_status_queued)
                        assertFalse(queueStore.restorePaused())
                        assertBookQueueSummary(paused = false)
                    }
                } finally {
                    if (manager.isTranslatePaused.value) manager.resume(night = false)
                }
            }
        }
    }

    @Test
    fun pausingActiveTranslationKeepsTheCompletedPageAndRetriesOnlyTheInterruptedRequest() = runBlocking {
        val second = sample(secondLine = "明日は晴れるでしょう。")
        withFixture(archive = false, secondImage = second) { fixture, server ->
            fixture.apply {
                translator.translateSinglePage(uniFile, "001.png", "boxfill")
                assertTrue(translator.isPageTranslated(uniFile, "001.png"))
                val firstOutput = readFile("001.png")
                val pending = CountDownLatch(1)
                val observeDisconnect = CountDownLatch(1)
                server.expectClientDisconnect = setOf(2)
                server.beforeResponse = { number ->
                    if (number == 2) {
                        pending.countDown()
                        check(observeDisconnect.await(45, TimeUnit.SECONDS))
                    }
                }
                try {
                    manager.translate(manga, listOf(chapter), method = "boxfill")
                    check(pending.await(90, TimeUnit.SECONDS))
                    withMangaSettings {
                        withQueueScreen {
                            var clickTime = 0L
                            checkOnlineReaderAction(
                                context.packageName,
                                context.stringResource(MR.strings.queue_pause_translate),
                                null,
                                click = true,
                            ) { clickTime = SystemClock.elapsedRealtime() }
                            observeDisconnect.countDown()
                            waitFor(10_000) {
                                server.failure?.let { throw AssertionError(it) }
                                server.disconnectedRequests.contains(2) && TranslationBusy.active.value == 0 &&
                                    manager.queueState.value.singleOrNull()?.status == TranslationItem.Status.QUEUE
                            }
                            val drainObservedMs = SystemClock.elapsedRealtime() - clickTime
                            InstrumentationRegistry.getInstrumentation().sendStatus(
                                2,
                                Bundle().apply { putLong("pauseDrainObservedMs", drainObservedMs) },
                            )
                            assertTrue(queueStore.restorePaused())
                            val completed = CompletionManifestCodec.decode(readFile(CompletionManifestCodec.PRIMARY))
                            assertEquals(setOf("001.png"), completed?.toSet())
                            assertArrayEquals(second, readFile("002.png"))
                            assertBookQueueSummary(paused = true)
                            clickMangaAction(MR.strings.queue_resume_translate)
                        }
                    }
                    waitFor(90_000) {
                        server.failure?.let { throw AssertionError(it) }
                        manager.queueState.value.isEmpty() && TranslationBusy.active.value == 0
                    }
                    val requests = server.requests.toList()
                    assertEquals(3, requests.size)
                    assertFalse(requests[0] == requests[1])
                    assertEquals(requests[1], requests[2])
                    assertArrayEquals(firstOutput, readFile("001.png"))
                    assertArrayEquals(original, readFile(".yakuyomi/001.orig.png"))
                    assertArrayEquals(second, readFile(".yakuyomi/002.orig.png"))
                    assertTrue(manager.isTranslated(manga, chapter))
                } finally {
                    observeDisconnect.countDown()
                    manager.cancel(listOf(chapter.id))
                    if (manager.isTranslatePaused.value) manager.resume(night = false)
                }
            }
        }
    }

    private fun assertBookQueueSummary(paused: Boolean, night: Boolean = false) {
        checkOnlineReaderAction(context.packageName, bookQueueSummary(paused, night), null, click = false)
    }

    private fun bookQueueSummary(paused: Boolean, night: Boolean = false) = buildList {
        if (night) add(context.stringResource(MR.strings.queue_kind_nightread))
        add(context.pluralStringResource(MR.plurals.queue_remaining_chapters, 1, 1))
        if (paused) add(context.stringResource(MR.strings.queue_manga_paused))
    }.joinToString(" · ")

    @Test
    fun pausingNightPagesLeavesTheTranslationOfTheSameChapterQueued() = runBlocking {
        withQueueFixture {
            OnlineReaderSettings(context).use { settings ->
                settings.set(Injekt.get<UiPreferences>().tabletUiMode, TabletUiMode.NEVER)
                val nightDrain = failureField(manager, "nightDrainMutex").get(manager) as Mutex
                nightDrain.withLock {
                    settings.set(Injekt.get<TranslationPreferences>().nightReadEnabled, true)
                    manager.translate(manga, listOf(chapter))
                    try {
                        assertTrue(manager.nightRender(manga, listOf(chapter)))
                        withQueueScreen {
                            clickMangaAction(MR.strings.action_expand_all)
                            clickMangaAction(MR.strings.queue_pause_night)
                            assertQueueChapterStatus(MR.strings.queue_manga_paused, night = true)
                            assertQueueChapterStatus(MR.strings.translation_status_queued)
                            assertBookQueueSummary(paused = false)
                            assertBookQueueSummary(paused = true, night = true)
                            assertTrue(queueStore.restoreNightPaused())
                            assertFalse(queueStore.restorePaused())
                            clickMangaAction(MR.strings.queue_resume_night)
                            assertQueueChapterStatus(MR.strings.translation_status_queued, night = true)
                            assertFalse(queueStore.restoreNightPaused())
                        }
                    } finally {
                        manager.cancel(listOf(chapter.id), TranslationItem.Kind.NIGHT)
                        if (manager.isNightPaused.value) manager.resume(night = true)
                    }
                }
            }
        }
    }

    private fun Fixture.assertQueueChapterStatus(status: StringResource, night: Boolean = false) {
        val kind = if (night) "${context.stringResource(MR.strings.queue_kind_nightread)} • " else ""
        val label = "${chapter.name} • $kind${context.stringResource(status)}"
        checkOnlineReaderAction(context.packageName, label, null, click = false)
    }

    @Test
    fun changingTheRunningDirectoryMethodKeepsInFlightPageTranslations() = changeActiveMethod(archive = false)

    @Test
    fun changingTheRunningArchiveMethodKeepsInFlightPageTranslations() = changeActiveMethod(archive = true)

    @Test
    fun prioritizingAnotherBookFinishesAdmittedDirectoryPages() = prioritizeBook(archive = false)

    @Test
    fun prioritizingAnotherBookFinishesAdmittedArchivePages() = prioritizeBook(archive = true)

    private fun prioritizeBook(archive: Boolean) = runBlocking<Unit> {
        withFixture(archive = archive, pageCount = 3) { fixture, server ->
            val title = "${fixture.manga.title} Priority"
            val books = Injekt.get<MangaRepository>()
            check(books.getMangaByUrlAndSourceId(title, LocalSource.ID) == null)
            val book = books.insertNetworkManga(
                listOf(Manga.create().copy(source = LocalSource.ID, title = title, url = title, initialized = true)),
            ).single()
            var extraId: Long? = null
            val requested = CountDownLatch(1)
            val respond = CountDownLatch(1)
            val completedAtPriorityRequest = AtomicInteger(-1)
            try {
                val extra = Injekt.get<ChapterRepository>().addAll(
                    listOf(Chapter.create().copy(mangaId = book.id, url = "$title/Chapter", name = "Chapter")),
                ).single()
                extraId = extra.id
                val dir = File(fixture.file.parentFile!!.parentFile, extra.url)
                check(dir.mkdirs())
                val priorityImage = sample(secondLine = "明日は晴れるでしょう。")
                File(dir, "001.png").writeBytes(priorityImage)
                server.beforeResponse = { number ->
                    if (number == 1) {
                        requested.countDown()
                        check(respond.await(45, TimeUnit.SECONDS))
                    } else if (server.requests.last() != server.requests.first()) {
                        val manifest = fixture.readFile(CompletionManifestCodec.PRIMARY)
                        completedAtPriorityRequest.set(checkNotNull(CompletionManifestCodec.decode(manifest)).size)
                    }
                }
                val manager = fixture.manager
                manager.translate(fixture.manga, listOf(fixture.chapter), method = "auto_whole")
                check(requested.await(90, TimeUnit.SECONDS))
                // A paused priority book at the top makes its button identifiable among the two rows.
                manager.translate(book, listOf(extra), atFront = true, method = "boxfill")
                manager.pauseManga(book.id, night = false)
                withMangaSettings {
                    fixture.withQueueScreen {
                        check(manager.queueState.value.first().manga.id == book.id)
                        check(manager.pausedMangas.value.any { it.mangaId == book.id })
                        clickMangaAction(MR.strings.action_priority_translate)
                        waitFor(5_000) { manager.pausedMangas.value.none { it.mangaId == book.id } }
                    }
                }
                respond.countDown()
                waitFor(150_000) {
                    server.failure?.let { throw AssertionError("Priority translation fixture failed", it) }
                    check(manager.queueState.value.none { it.status == TranslationItem.Status.ERROR })
                    manager.queueState.value.isEmpty() && TranslationBusy.active.value == 0
                }
                val requests = server.requests.toList()
                assertEquals(4, requests.size)
                val priorityIndex = requests.indices.single { requests[it] != requests.first() }
                assertTrue("Priority book must run before the remaining pages", priorityIndex in 1..2)
                assertEquals(priorityIndex, completedAtPriorityRequest.get())
                assertTrue(manager.isTranslated(book, extra))
                assertTrue(manager.isTranslated(fixture.manga, fixture.chapter))
                assertArrayEquals(priorityImage, File(dir, ".yakuyomi/001.orig.png").readBytes())
                for (page in listOf("001", "002", "003")) {
                    assertArrayEquals(fixture.original, fixture.readFile(".yakuyomi/$page.orig.png"))
                }
                InstrumentationRegistry.getInstrumentation().sendStatus(
                    2,
                    Bundle().apply {
                        putInt("completedAtPriorityRequest", completedAtPriorityRequest.get())
                        putInt("translationHttpPosts", requests.size)
                    },
                )
            } finally {
                respond.countDown()
                fixture.manager.cancel(listOfNotNull(extraId, fixture.chapter.id))
                waitFor(30_000) { TranslationBusy.active.value == 0 && fixture.manager.queueState.value.isEmpty() }
                removeLocalReaderFixtureRows(title, book.id, extraId)
            }
        }
    }

    @Test
    fun queueRetryAfterDirectoryMethodChangeOnlyResubmitsTheFailedPage() = retryAfterMethodChange(archive = false)

    @Test
    fun queueRetryAfterArchiveMethodChangeOnlyResubmitsTheFailedPage() = retryAfterMethodChange(archive = true)

    @Test
    fun tabletQueueRetryResubmitsOnlyTheFailedPage() {
        OnlineReaderSettings(context).use { settings ->
            settings.set(Injekt.get<UiPreferences>().tabletUiMode, TabletUiMode.ALWAYS)
            retryAfterMethodChange(archive = false)
        }
    }

    private fun retryAfterMethodChange(archive: Boolean) = runBlocking<Unit> {
        val second = sample(secondLine = "明日は晴れるでしょう。")
        withFixture(archive = archive, secondImage = second) { fixture, server ->
            server.beforeResponse = { number ->
                if (number == 2) fixture.manager.setItemMethod(fixture.chapter.id, "boxfill")
            }
            server.responseStatus = { number, _ -> if (number == 2) 401 else 200 }
            fixture.manager.translate(fixture.manga, listOf(fixture.chapter), method = "auto_whole")
            waitFor(120_000) {
                server.failure?.let { throw AssertionError("Translation fixture failed", it) }
                fixture.manager.queueState.value.singleOrNull()?.status == TranslationItem.Status.ERROR &&
                    TranslationBusy.active.value == 0
            }
            val failed = fixture.manager.queueState.value.single()
            assertEquals(TranslationFailureCode.SERVER_AUTH, failed.failureCode)
            assertEquals("boxfill", failed.method)
            assertEquals(2, server.requests.distinct().size)
            assertEquals(2, server.requests.size)
            assertFalse(fixture.manager.isTranslated(fixture.manga, fixture.chapter))
            fun completed() = checkNotNull(
                CompletionManifestCodec.decode(fixture.readFile(CompletionManifestCodec.PRIMARY)),
            )
            val saved = completed().single()
            val originals = mapOf("001.png" to fixture.original, "002.png" to second)
            val pending = (originals.keys - saved).single()
            val originalOutput = fixture.readFile(saved)
            val materials = ".yakuyomi/${saved.substringBeforeLast('.')}.json"
            val originalMaterials = fixture.readFile(materials)
            assertEquals("auto_whole", JSONObject(originalMaterials.decodeToString()).getString("method"))
            assertArrayEquals(originals.getValue(pending), fixture.readFile(pending))
            withMangaSettings {
                fixture.withQueueScreen {
                    checkOnlineReaderAction(
                        context.packageName,
                        context.stringResource(MR.strings.translation_failure_server_auth),
                        null,
                        click = false,
                    )
                    tapQueueControl(MR.strings.action_retry)
                    waitFor(120_000) {
                        server.failure?.let { throw AssertionError("Translation fixture failed", it) }
                        fixture.manager.queueState.value.isEmpty() && TranslationBusy.active.value == 0
                    }
                }
            }
            assertEquals(3, server.requests.size)
            assertEquals(server.requests[1], server.requests[2])
            assertEquals(originals.keys, completed())
            assertTrue(fixture.manager.isTranslated(fixture.manga, fixture.chapter))
            assertArrayEquals(originalOutput, fixture.readFile(saved))
            assertArrayEquals(originalMaterials, fixture.readFile(materials))
            val newMaterials = fixture.readFile(".yakuyomi/${pending.substringBeforeLast('.')}.json")
            assertEquals("boxfill", JSONObject(newMaterials.decodeToString()).getString("method"))
            originals.forEach { (name, bytes) ->
                assertArrayEquals(bytes, fixture.readFile(".yakuyomi/${name.substringBeforeLast('.')}.orig.png"))
            }
        }
    }

    @Test
    fun changingTheRunningItemMethodPreservesAnInFlightServerError() = runBlocking<Unit> {
        withFixture(archive = false, pageCount = 1) { fixture, server ->
            // The request is already on the wire when the chapter method changes.
            server.beforeResponse = { number ->
                if (number == 1) fixture.manager.setItemMethod(fixture.chapter.id, "boxfill")
            }
            server.responseStatus = { _, _ -> 401 }
            fixture.manager.translate(fixture.manga, listOf(fixture.chapter), method = "auto_whole")
            waitFor(90_000) {
                server.failure?.let { throw AssertionError("Page translation fixture failed", it) }
                fixture.manager.queueState.value.singleOrNull()?.status == TranslationItem.Status.ERROR &&
                    TranslationBusy.active.value == 0
            }
            val failed = fixture.manager.queueState.value.single()
            assertEquals("boxfill", failed.method)
            assertEquals(TranslationFailureCode.SERVER_AUTH, failed.failureCode)
            assertEquals("A method edit must not retry an authorization failure", 1, server.requests.size)
            assertFalse(fixture.manager.isTranslated(fixture.manga, fixture.chapter))
            assertArrayEquals(fixture.original, File(fixture.file, "001.png").readBytes())
        }
    }

    private fun changeActiveMethod(archive: Boolean) = runBlocking<Unit> {
        // AI removal admits two pages. Holding the first HTTP response leaves at least one page unstarted.
        withFixture(archive = archive, pageCount = 3) { fixture, server ->
            val requested = CountDownLatch(1)
            val release = CountDownLatch(1)
            server.beforeResponse = { number ->
                if (number == 1) {
                    requested.countDown()
                    check(release.await(45, TimeUnit.SECONDS))
                }
            }
            try {
                fixture.manager.translate(fixture.manga, listOf(fixture.chapter), method = "auto_whole")
                check(requested.await(90, TimeUnit.SECONDS)) { "First page did not reach translation" }
                withMangaSettings {
                    fixture.withQueueScreen {
                        clickMangaAction(MR.strings.rerender_auto_whole)
                        clickMangaAction(MR.strings.rerender_boxfill)
                        waitFor(5_000) {
                            fixture.manager.queueState.value.singleOrNull()?.let {
                                it.status == TranslationItem.Status.TRANSLATING && it.method == "boxfill"
                            } == true
                        }
                    }
                }
            } finally {
                release.countDown()
            }
            waitFor(120_000) {
                server.failure?.let { throw AssertionError("Page translation fixture failed", it) }
                check(fixture.manager.queueState.value.none { it.status == TranslationItem.Status.ERROR })
                fixture.manager.queueState.value.isEmpty() && TranslationBusy.active.value == 0
            }
            assertTrue(fixture.manager.isTranslated(fixture.manga, fixture.chapter))
            val methods = listOf("001", "002", "003").map { page ->
                assertArrayEquals(fixture.original, fixture.readFile(".yakuyomi/$page.orig.png"))
                JSONObject(fixture.readFile(".yakuyomi/$page.json").decodeToString()).getString("method")
            }
            InstrumentationRegistry.getInstrumentation().sendStatus(
                2,
                Bundle().apply {
                    putString("completedPageMethods", methods.joinToString(","))
                    putInt("translationHttpPosts", server.requests.size)
                },
            )
            assertEquals("Each page should retain its submitted translation", 3, server.requests.size)
            assertTrue("Expected an in-flight page to finish with AI removal: $methods", "auto_whole" in methods)
            assertEquals("The last page was outside the original pipeline", "boxfill", methods.last())
        }
    }

    @Test
    fun chapterMenuRestorationCanPauseWhileAnotherOperationOwnsThePage() =
        restoreFromChapterMenu(archive = false, pauseBeforeRecovery = true)

    @Test
    fun pausedRestorationCannotWriteWhenAnotherOperationReleasesThePage() = runBlocking<Unit> {
        withFixture(archive = false, pageCount = 1) { fixture, server ->
            val page = checkNotNull(fixture.uniFile.findFile("001.png"))
            val lock = pageMutex(page)
            val owner = Any()
            val stop = AtomicBoolean(false)
            val saved = sample(Color.BLUE)
            check(File(fixture.file, ".yakuyomi").mkdir())
            File(fixture.file, ".yakuyomi/001.orig.png").writeBytes(saved)
            val restore = async(start = CoroutineStart.UNDISPATCHED) {
                fixture.translator.reRenderChapter(
                    fixture.uniFile,
                    PageTranslator.ORIGINAL_METHOD,
                    onProgress = { done, total -> if (done == 0) check(total == 1 && lock.tryLock(owner)) },
                    shouldStop = stop::get,
                )
            }
            try {
                check(!restore.isCompleted && lock.holdsLock(owner))
                stop.set(true)
                lock.unlock(owner)
                val restored = withTimeout(5_000) { restore.await() }
                assertArrayEquals(
                    "Paused restoration wrote the saved original",
                    fixture.original,
                    fixture.readFile("001.png"),
                )
                assertEquals(0, restored)
                assertArrayEquals(saved, fixture.readFile(".yakuyomi/001.orig.png"))
                assertEquals(1, fixture.translator.reRenderChapter(fixture.uniFile, PageTranslator.ORIGINAL_METHOD))
                assertArrayEquals(saved, fixture.readFile("001.png"))
                assertTrue(server.requests.isEmpty())
            } finally {
                restore.cancelAndJoin()
                if (lock.holdsLock(owner)) lock.unlock(owner)
            }
        }
    }

    private fun Fixture.putReRenderMaterials(updates: Map<String, ByteArray>) {
        if (!file.isDirectory) {
            val members = ZipFile(file).use { zip ->
                zip.entries().asSequence().filterNot { it.isDirectory }.associate { entry ->
                    entry.name to zip.getInputStream(entry).use { it.readBytes() }
                }
            }
            ZipOutputStream(file.outputStream()).use { zip ->
                (members + updates).forEach { (name, bytes) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
        } else {
            File(file, ".yakuyomi").mkdirs()
            updates.forEach { (name, bytes) -> File(file, name).writeBytes(bytes) }
        }
    }

    private fun retryChapterFromError(code: TranslationFailureCode?) {
        val message = context.stringResource(translationFailureMessage(code))
        val badge = translationFailureBadgeText(code)
        checkOnlineReaderAction(context.packageName, "$badge $message", null, click = true)
    }

    @Test
    fun directoryQueueKeepsReaderOnlyGifPendingUntilReplaced() = retryReaderOnlyPage(archive = false)

    @Test
    fun archiveQueueKeepsGifIdentifiedByHeaderPendingUntilReplaced() = retryReaderOnlyPage(archive = true)

    @Test
    fun archiveRetainsTextFreePageCompletionBesideUnsupportedGif() = runBlocking {
        val gif = animatedGifFixture()
        withFixture(archive = true, secondPageName = "002.gif", secondImage = gif) { f, server ->
            val bitmap = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
            val blank = try {
                bitmap.eraseColor(Color.WHITE)
                ByteArrayOutputStream().use { out ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                    out.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
            f.putReRenderMaterials(mapOf("001.png" to blank))
            f.manager.translate(f.manga, listOf(f.chapter), method = "boxfill")
            waitFor(120_000, "The archive contains the completed text-free page") {
                TranslationBusy.active.value == 0 && f.manager.queueState.value.singleOrNull()?.status ==
                    TranslationItem.Status.ERROR
            }
            val row = f.manager.queueState.value.single()
            assertEquals("unsupported_page_format", row.failureCode?.wireValue)
            assertEquals(1 to 2, row.done to row.total)
            assertEquals(setOf("001.png"), CompletionManifestCodec.decode(f.readFile(CompletionManifestCodec.PRIMARY)))
            assertArrayEquals(blank, f.readFile("001.png"))
            assertArrayEquals(gif, f.readFile("002.gif"))
            assertTrue(server.requests.isEmpty())
        }
    }

    private fun retryReaderOnlyPage(archive: Boolean) = runBlocking<Unit> {
        val gif = animatedGifFixture()
        val name = if (archive) "002.data" else "002.gif"
        withFixture(archive = archive, secondPageName = name, secondImage = gif) { f, server ->
            ActivityScenario.launch<ReaderActivity>(f.intent()).use { scenario ->
                val pages = ready(scenario).viewModel.state.value.viewerChapters!!.currChapter.pages!!
                assertArrayEquals(gif, pages[1].stream!!().use { it.readBytes() })
                pageAction(scenario, pages.first(), MR.strings.reader_translate_this_chapter)
                waitFor(120_000, "The writable page is committed and the queue reaches a terminal state") {
                    server.failure?.let { throw AssertionError("Fixture server failed", it) }
                    TranslationBusy.active.value == 0 && f.manager.queueState.value.none {
                        it.status != TranslationItem.Status.ERROR
                    } &&
                        runCatching {
                            f.readFile(".yakuyomi/001.orig.png").contentEquals(f.original)
                        }.getOrDefault(false)
                }
            }
            val completed = f.readFile("001.png")
            assertFalse(completed.contentEquals(f.original))
            assertArrayEquals(gif, f.readFile(name))
            assertEquals(1, server.requests.size)
            val row = f.manager.queueState.value.singleOrNull()
            val chapterDone = f.manager.isTranslated(f.manga, f.chapter)
            emitOnlineReaderFlow(
                "readerOnlyPage",
                JSONObject().put("archive", archive).put("complete", chapterDone)
                    .put("state", row?.status?.name ?: "REMOVED").put("requests", server.requests.size),
            )
            assertFalse("An untranslated GIF is still a reader page", chapterDone)
            assertEquals(TranslationItem.Status.ERROR, row?.status)
            val failed = requireNotNull(row)
            assertEquals(1 to 2, failed.done to failed.total)
            assertEquals("unsupported_page_format", failed.failureCode?.wireValue)
            val stored = f.queueStore.restore().single()
            assertTrue(stored.errored)
            assertEquals(failed.failureCode, stored.failureCode)
            f.checkReopenedPages(listOf(completed, gif))

            val repairedName = if (archive) name else "002.png"
            if (!archive) check(File(f.file, name).renameTo(File(f.file, repairedName)))
            val repaired = sample(Color.BLUE, secondLine = "明日は晴れるでしょう。")
            f.putReRenderMaterials(mapOf(repairedName to repaired))
            withMangaSettings {
                f.withMangaScreen {
                    retryChapterFromError(stored.failureCode)
                    waitFor(120_000, "The repaired page is translated") {
                        TranslationBusy.active.value == 0 && f.manager.queueState.value.isEmpty() &&
                            f.manager.isTranslated(f.manga, f.chapter)
                    }
                }
            }
            assertEquals(2, server.requests.size)
            assertArrayEquals(completed, f.readFile("001.png"))
            assertArrayEquals(repaired, f.readFile(".yakuyomi/${OriginalMaterial.exactName(repairedName)}"))
            f.checkReopenedPages(listOf(completed, f.readFile(repairedName)))
        }
    }

    @Test
    fun partialNightChapterStaysReadableAndRetriesOnlyTheRepairedPage() = runBlocking<Unit> {
        assumeTrue(InstrumentationRegistry.getArguments().getString("nightReadNative") == "true")
        withFixture(archive = false, pageCount = 3, secondImage = "damaged PNG".toByteArray()) { fixture, server ->
            val prefs = Injekt.get<TranslationPreferences>()
            val missing = File(fixture.file, "002.png")
            val pages = listOf("001.png", "002.png", "003.png")
            val outputs = pages.map {
                File(fixture.file, "${NightPages.DIR}/${NightPages.levelName(it, NightLevel.STANDARD)}")
            }
            OnlineReaderSettings(context).use { settings ->
                settings.set(prefs.nightReadEnabled, true)
                settings.set(prefs.nightReadSkipColor, false)
                settings.set(prefs.nightReadPageConcurrency, "1")
                settings.set(prefs.nightReadFillLevel, NightLevel.STANDARD.prefValue)
                settings.set(Injekt.get<ReaderPreferences>().nightReadMode, true)
                try {
                    ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                        val activity = ready(scenario, expectedPages = pages.size)
                        val first = activity.viewModel.state.value.viewerChapters!!.currChapter.pages!!.first()
                        showReaderPage(scenario, first)
                        assertArrayEquals(fixture.original, first.displayStream!!().use { it.readBytes() })
                        val version = fixture.manager.nightVersion.value
                        pageAction(scenario, first, MR.strings.action_nightread_chapter)
                        waitFor(180_000, "Night pass finishes") {
                            val active = fixture.manager.queueState.value.singleOrNull()?.status
                            fixture.manager.nightVersion.value > version && active != TranslationItem.Status.TRANSLATING
                        }
                        assertTrue(outputs.last().isFile)
                        assertFalse(outputs[1].exists())
                        val nightBytes = outputs.first().readBytes()
                        assertFalse(fixture.original.contentEquals(nightBytes))
                        waitFor(15_000, "Open reader displays the successful first Night page") {
                            first.displayStream?.invoke()?.use { it.readBytes().contentEquals(nightBytes) } == true
                        }
                        val row = fixture.manager.queueState.value.singleOrNull()
                        emitOnlineReaderFlow(
                            "partialNight",
                            JSONObject()
                                .put("state", row?.status?.name ?: "REMOVED")
                                .put("done", row?.done)
                                .put("total", row?.total)
                                .put("cause", row?.failureCode?.wireValue),
                        )
                        assertEquals(
                            "Partially rendered Night chapter must remain retryable",
                            TranslationItem.Status.ERROR,
                            row?.status,
                        )
                        val failed = requireNotNull(row)
                        assertEquals(TranslationItem.Kind.NIGHT, failed.kind)
                        assertEquals(2 to 3, failed.done to failed.total)
                        assertEquals(TranslationFailureCode.IMAGE_READ, failed.failureCode)
                        assertNull(failed.failureHttpCode)
                    }
                    val saved = fixture.queueStore.restore().single()
                    assertTrue(saved.errored && saved.nightRender)
                    assertEquals(TranslationFailureCode.IMAGE_READ, saved.failureCode)
                    val completed = listOf(outputs.first(), outputs.last()).associateWith { file ->
                        file.readBytes() to file.lastModified()
                    }
                    assertArrayEquals("damaged PNG".toByteArray(), missing.readBytes())
                    missing.writeBytes(fixture.original)
                    withMangaSettings {
                        fixture.withMangaScreen {
                            retryChapterFromError(saved.failureCode)
                            waitFor(180_000, "Repaired Night page published and chapter removed from queue") {
                                outputs[1].isFile && fixture.manager.queueState.value.isEmpty()
                            }
                        }
                    }
                    assertTrue(fixture.queueStore.restore().isEmpty())
                    for ((file, original) in completed) {
                        assertArrayEquals(original.first, file.readBytes())
                        assertEquals(original.second, file.lastModified())
                    }
                    for (name in pages) assertArrayEquals(fixture.original, fixture.readFile(name))
                    fixture.checkReopenedPages(outputs.map { it.readBytes() })
                    assertTrue(server.requests.isEmpty())
                } finally {
                    fixture.manager.cancel(listOf(fixture.chapter.id), TranslationItem.Kind.NIGHT)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun chapterRestoreKeepsPagesWithConflictingMaterialNamesIntact() = runBlocking<Unit> {
        withFixture(archive = false, pageCount = 1) { f, server ->
            val png = File(f.file, "001.png")
            val webp = File(f.file, "001.webp")
            val visible = failureEncoded(Color.RED, Bitmap.CompressFormat.WEBP)
            val saved = failureEncoded(Color.BLUE, Bitmap.CompressFormat.WEBP)
            webp.writeBytes(visible)
            f.putReRenderMaterials(mapOf(".yakuyomi/001.orig.webp" to saved))
            fun snapshot() = f.file.walkTopDown().filter(File::isFile).associate {
                it.relativeTo(f.file).path to failureSha(it.readBytes())
            }
            val before = snapshot()
            withMangaSettings {
                f.withMangaScreen {
                    f.selectReRenderMethod(MR.strings.rerender_original)
                    waitFor(30_000, "Restore finishes or reports conflicting material names") {
                        TranslationBusy.active.value == 0 && (
                            f.manager.queueState.value.singleOrNull()?.status == TranslationItem.Status.ERROR ||
                                !png.readBytes().contentEquals(f.original)
                            )
                    }
                    val row = f.manager.queueState.value.singleOrNull()
                    emitOnlineReaderFlow(
                        "conflictingOriginals",
                        JSONObject().put("state", row?.status?.name ?: "REMOVED")
                            .put("pngChanged", !png.readBytes().contentEquals(f.original))
                            .put("webpChanged", !webp.readBytes().contentEquals(visible)),
                    )
                    assertEquals("The WebP backup must never replace the PNG", before, snapshot())
                    assertEquals(TranslationItem.Status.ERROR, row?.status)
                    assertEquals("page_name_conflict", row?.failureCode?.wireValue)
                }
                val failed = f.queueStore.restore().single()
                assertTrue(failed.errored)
                assertEquals(PageTranslator.ORIGINAL_METHOD, failed.reRenderMethod)
                assertEquals("page_name_conflict", failed.failureCode?.wireValue)
                // The synthetic backup belongs to the WebP, so only its name keeps the original stem.
                val moved = File(f.file, "002.png")
                check(png.renameTo(moved))
                f.withMangaScreen {
                    retryChapterFromError(failed.failureCode)
                    waitFor(30_000, "Restore retries after the names are disambiguated") {
                        f.manager.queueState.value.isEmpty() && TranslationBusy.active.value == 0 &&
                            webp.readBytes().contentEquals(saved)
                    }
                }
                assertArrayEquals(f.original, moved.readBytes())
                assertArrayEquals(saved, f.readFile(".yakuyomi/001.orig.webp"))
                f.checkReopenedPages(listOf(saved, f.original))
                assertTrue(server.requests.isEmpty())
            }
        }
    }

    @Test
    fun chapterMenuRetainsFailedFastReRenderUntilMaskIsRepaired() = runBlocking {
        withFixture(archive = false) { fixture, server ->
            val materials = File(fixture.file, ".yakuyomi").apply { check(mkdir()) }
            val source = sample(Color.BLUE)
            val damaged = "invalid saved mask".toByteArray()
            val metadata = """{"method":"auto_whole","regions":[]}"""
            for (page in listOf("001", "002")) {
                File(materials, "$page.orig.png").writeBytes(source)
                File(materials, "$page.json").writeText(metadata)
                File(materials, "$page.mask.png").writeBytes(if (page == "001") source else damaged)
            }
            fun method(page: String) = JSONObject(File(materials, "$page.json").readText()).getString("method")
            withMangaSettings {
                fixture.withMangaScreen {
                    fixture.selectReRenderMethod(MR.strings.rerender_boxfill)
                    waitFor(30_000, "First page uses the selected removal method") {
                        TranslationBusy.active.value == 0 &&
                            runCatching { method("001") == "boxfill" }.getOrDefault(false)
                    }
                }
                val first = fixture.readFile("001.png")
                assertFalse(first.contentEquals(fixture.original))
                assertArrayEquals(fixture.original, fixture.readFile("002.png"))
                assertEquals("auto_whole", method("002"))
                val failed = fixture.manager.queueState.value.singleOrNull()
                emitOnlineReaderFlow(
                    "partialFastReRender",
                    JSONObject().put("state", failed?.status?.name ?: "REMOVED")
                        .put("done", failed?.done).put("eligible", failed?.total)
                        .put("cause", failed?.failureCode?.wireValue),
                )
                assertEquals(TranslationItem.Status.ERROR, failed?.status)
                val row = requireNotNull(failed)
                assertEquals(1 to 2, row.done to row.total)
                assertEquals("boxfill", row.method)
                assertEquals("rerender_page", row.failureCode?.wireValue)
                File(materials, "002.mask.png").writeBytes(source)
                fixture.withMangaScreen {
                    retryChapterFromError(row.failureCode)
                    waitFor(30_000, "Retried fast removal applies to both pages") {
                        TranslationBusy.active.value == 0 && fixture.manager.queueState.value.isEmpty() &&
                            runCatching { method("002") == "boxfill" }.getOrDefault(false)
                    }
                }
                assertArrayEquals(first, fixture.readFile("001.png"))
                assertArrayEquals(first, fixture.readFile("002.png"))
                for (page in listOf("001", "002")) {
                    assertArrayEquals(source, File(materials, "$page.orig.png").readBytes())
                }
                fixture.checkReopenedPages(listOf(first, first))
                assertTrue(server.requests.isEmpty())
            }
        }
    }

    @Test
    fun exactOriginalRestoreKeepsDisplayedBytesOnProviderFailureAndRetriesFromChapterMenu() = runBlocking {
        val session = SafAliasDocumentsProvider.createSession(context)
        val page = "001.jpg"
        try {
            withFixture(archive = false, pageCount = 1, firstPageName = page, treeSession = session) { f, server ->
                val visible = failureEncoded(Color.BLUE, Bitmap.CompressFormat.JPEG)
                val jpeg = failureEncoded(Color.GREEN, Bitmap.CompressFormat.JPEG)
                // A JPEG comment survives a byte-exact restore and is lost by pixel re-encoding.
                val saved = jpeg.copyOf(2) + byteArrayOf(-1, -2, 0, 5, 65, 66, 67) + jpeg.copyOfRange(2, jpeg.size)
                val display = File(f.file, page).apply { writeBytes(visible) }
                val material = File(f.file, ".yakuyomi").apply { check(mkdir()) }
                val original = File(material, "001.orig.jpg").apply { writeBytes(saved) }
                val metadata = File(material, "001.json").apply { writeText("""{"method":"boxfill","regions":[]}""") }
                val priorMetadata = metadata.readBytes()
                val manifest = File(f.file, CompletionManifestCodec.PRIMARY).apply {
                    writeBytes(CompletionManifestCodec.encode(setOf(page)))
                }
                val priorManifest = manifest.readBytes()
                val id = session.documentId(display)
                withMangaSettings {
                    f.withMangaScreen {
                        check(session.failNextWriteDocumentId.compareAndSet(null, id))
                        f.selectReRenderMethod(MR.strings.rerender_original)
                        waitFor(30_000, "The interrupted provider write settles") {
                            session.failNextWriteDocumentId.get() == null && TranslationBusy.active.value == 0 &&
                                f.manager.queueState.value.none { it.status != TranslationItem.Status.ERROR }
                        }
                    }
                    val row = f.manager.queueState.value.singleOrNull()
                    emitOnlineReaderFlow(
                        "exactOriginalRestoreFault",
                        JSONObject().put("queue", row?.status?.name ?: "REMOVED")
                            .put("priorDisplayPreserved", visible.contentEquals(display.readBytes()))
                            .put("savedBytesOnDisplay", saved.contentEquals(display.readBytes()))
                            .put("metadataMethod", JSONObject(metadata.readText()).getString("method")),
                    )
                    assertArrayEquals(
                        "The interrupted restore must keep the prior display",
                        visible,
                        display.readBytes(),
                    )
                    assertArrayEquals(priorMetadata, metadata.readBytes())
                    assertArrayEquals(saved, original.readBytes())
                    assertArrayEquals(priorManifest, manifest.readBytes())
                    assertEquals(TranslationItem.Status.ERROR, row?.status)
                    val failed = f.queueStore.restore().single()
                    assertTrue(failed.errored)
                    assertEquals(PageTranslator.ORIGINAL_METHOD, failed.reRenderMethod)
                    assertEquals("rerender_page", failed.failureCode?.wireValue)
                    ActivityScenario.launch<ReaderActivity>(f.intent()).use { scenario ->
                        val activity = ready(scenario, expectedPages = 1)
                        val selected = activity.viewModel.state.value.currentChapter!!.pages!!.single()
                        assertArrayEquals(visible, checkNotNull(selected.displayStream).invoke().use { it.readBytes() })
                        compareOriginal(scenario, selected, saved)
                    }
                    f.withMangaScreen {
                        retryChapterFromError(failed.failureCode)
                        waitFor(30_000, "Retry restores the JPEG including its original comment") {
                            f.manager.queueState.value.isEmpty() && TranslationBusy.active.value == 0 &&
                                display.readBytes().contentEquals(saved)
                        }
                    }
                    assertEquals(PageTranslator.ORIGINAL_METHOD, JSONObject(metadata.readText()).getString("method"))
                    assertArrayEquals(saved, original.readBytes())
                    assertArrayEquals(priorManifest, manifest.readBytes())
                    f.checkReopenedPages(listOf(saved))
                    assertTrue(server.requests.isEmpty())
                }
            }
        } finally {
            session.close()
        }
    }

    @Test
    fun chapterMenuKeepsPartialDirectoryRestorationRetryable() = retryPartialRestoration(archive = false)

    @Test
    fun chapterMenuKeepsPartialArchiveRestorationRetryable() = retryPartialRestoration(archive = true)

    @Test
    fun directoryRestoreRejectsPngMissingItsEndChunk() =
        retryPartialRestoration(archive = false, format = Bitmap.CompressFormat.PNG)

    @Test
    fun archiveRestoreRejectsPngWithDamagedPixelDataAndOptionalMaterials() =
        retryPartialRestoration(archive = true, format = Bitmap.CompressFormat.PNG)

    @Test
    fun directoryRestoreRejectsTruncatedJpeg() =
        retryPartialRestoration(archive = false, format = Bitmap.CompressFormat.JPEG)

    @Test
    fun archiveRestoreRejectsTruncatedWebp() =
        retryPartialRestoration(archive = true, format = Bitmap.CompressFormat.WEBP_LOSSY)

    private fun retryPartialRestoration(archive: Boolean, format: Bitmap.CompressFormat? = null) = runBlocking<Unit> {
        val extension = when (format) {
            Bitmap.CompressFormat.JPEG -> "jpg"
            Bitmap.CompressFormat.WEBP_LOSSY -> "webp"
            else -> "png"
        }
        val page = "002.$extension"
        val display = format?.let { failureEncoded(Color.RED, it) } ?: sample()
        withFixture(archive = archive, pageCount = 3, secondPageName = page, secondImage = display) { fixture, server ->
            val recovered = sample(Color.BLUE)
            val repaired = format?.let { failureEncoded(Color.GREEN, it) } ?: sample(Color.GREEN)
            val broken = when {
                format == null -> "invalid saved original".toByteArray()
                format == Bitmap.CompressFormat.JPEG -> repaired.copyOf(repaired.size - 2)
                format == Bitmap.CompressFormat.WEBP_LOSSY -> repaired.copyOf(repaired.size - 1)
                archive -> repaired.copyOf().apply {
                    // The pixel data immediately after IDAT changes, but its stored CRC does not.
                    val chunks = java.nio.ByteBuffer.wrap(this)
                    chunks.position(8)
                    while (true) {
                        val length = chunks.int
                        if (chunks.int == 0x49444154) break
                        chunks.position(chunks.position() + length + 4)
                    }
                    val offset = chunks.position()
                    this[offset] = (this[offset].toInt() xor 1).toByte()
                }
                else -> repaired.copyOf(repaired.size - 12) // Remove the IEND chunk.
            }
            if (format != null) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(broken, 0, broken.size, bounds)
                check(bounds.outWidth > 0 && bounds.outHeight > 0)
            }
            val middle = ".yakuyomi/002.orig.$extension"
            fun backups() = fixture.file.parentFile!!.listFiles().orEmpty().filter { it.name.endsWith(".bak") }
            val files = mutableMapOf(
                ".yakuyomi/001.orig.png" to recovered,
                middle to broken,
                ".yakuyomi/003.orig.png" to recovered,
            )
            if (format != null && archive) {
                files[".yakuyomi/002.json"] = """{"method":"boxfill","regions":[]}""".toByteArray()
            }
            fixture.putReRenderMaterials(files)
            val initialArchive = if (archive) fixture.file.readBytes() else null
            withMangaSettings {
                fixture.withMangaScreen {
                    fixture.selectReRenderMethod(MR.strings.rerender_original)
                    waitFor(30_000, "Valid pages on either side of the damaged original are restored") {
                        TranslationBusy.active.value == 0 && fixture.manager.queueState.value.none {
                            it.status == TranslationItem.Status.TRANSLATING || it.status == TranslationItem.Status.QUEUE
                        } && runCatching { fixture.readFile("003.png").contentEquals(recovered) }.getOrDefault(false)
                    }
                    if (format != null) {
                        emitOnlineReaderFlow(
                            "damagedOriginalRestore",
                            JSONObject().put("archive", archive).put("format", format.name)
                                .put(
                                    "translatedPagePreserved",
                                    fixture.readFile(page).contentEquals(display),
                                )
                                .put("damagedBytesPublished", fixture.readFile(page).contentEquals(broken))
                                .put(
                                    "state",
                                    fixture.manager.queueState.value.singleOrNull()?.status?.name ?: "REMOVED",
                                ),
                        )
                    }
                    assertArrayEquals(recovered, fixture.readFile("001.png"))
                    assertArrayEquals(display, fixture.readFile(page))
                    assertArrayEquals(broken, fixture.readFile(middle))
                    if (archive) assertArrayEquals(initialArchive, backups().single().readBytes())
                    val row = fixture.manager.queueState.value.singleOrNull()
                    emitOnlineReaderFlow(
                        "partialRestoration",
                        JSONObject()
                            .put("archive", archive)
                            .put("state", row?.status?.name ?: "REMOVED")
                            .put("done", row?.done)
                            .put("eligible", row?.total)
                            .put("cause", row?.failureCode?.wireValue),
                    )
                    assertEquals("Partial restoration must remain retryable", TranslationItem.Status.ERROR, row?.status)
                    val failed = requireNotNull(row)
                    assertEquals(2 to 3, failed.done to failed.total)
                    assertEquals(TranslationItem.Kind.RERENDER, failed.kind)
                    assertEquals(PageTranslator.ORIGINAL_METHOD, failed.method)
                    assertEquals("rerender_page", failed.failureCode?.wireValue)
                }
                val stored = fixture.queueStore.restore().single()
                assertTrue(stored.errored)
                assertEquals(PageTranslator.ORIGINAL_METHOD, stored.reRenderMethod)
                assertEquals("rerender_page", stored.failureCode?.wireValue)
                fixture.putReRenderMaterials(mapOf(middle to repaired))
                val beforeRetry = if (archive) fixture.file.readBytes() else null
                fixture.withMangaScreen {
                    retryChapterFromError(stored.failureCode)
                    waitFor(30_000, "Retried restoration publishes the repaired page") {
                        TranslationBusy.active.value == 0 && fixture.manager.queueState.value.isEmpty() &&
                            runCatching { fixture.readFile(page).contentEquals(repaired) }.getOrDefault(false)
                    }
                }
                assertTrue(fixture.queueStore.restore().isEmpty())
                assertArrayEquals(recovered, fixture.readFile("001.png"))
                assertArrayEquals(recovered, fixture.readFile("003.png"))
                assertArrayEquals(repaired, fixture.readFile(middle))
                if (archive) {
                    val copies = backups()
                    assertEquals(2, copies.size)
                    assertTrue(copies.any { it.readBytes().contentEquals(beforeRetry) })
                }
                fixture.checkReopenedPages(listOf(recovered, repaired, recovered))
                assertTrue(server.requests.isEmpty())
            }
        }
    }

    @Test
    fun readerComparesArchivedOriginalsByPageWithoutChangingTheCbz() = runBlocking<Unit> {
        withFixture(archive = true) { fixture, server ->
            val legacy = failureEncoded(Color.GREEN, Bitmap.CompressFormat.WEBP_LOSSLESS)
            val exact = failureEncoded(Color.BLUE)
            val display = failureEncoded(Color.RED)
            fixture.putReRenderMaterials(
                mapOf(
                    "001.png" to display,
                    "002.png" to display,
                    "003.webp" to legacy,
                    "004.png" to exact,
                    ".yakuyomi/001.orig.webp" to legacy,
                    ".yakuyomi/002.orig.png" to exact,
                    ".yakuyomi/002.orig.webp" to legacy,
                ),
            )
            val before = fixture.file.readBytes()
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val activity = ready(scenario, expectedPages = 4)
                val pages = requireNotNull(activity.viewModel.state.value.viewerChapters?.currChapter?.pages)
                // Render the very same encoded originals as ordinary pages to establish display-space colors.
                val references = pages.drop(2).mapIndexed { index, page ->
                    scenario.onActivity { it.viewModel.state.value.viewer!!.moveToPage(page) }
                    waitForVisibleReaderPage(scenario, page)
                    awaitViewerColor(scenario, "reference page ${page.index + 1}") { pixel ->
                        val strongest = if (index == 0) Color.green(pixel) else Color.blue(pixel)
                        val other = if (index == 0) Color.blue(pixel) else Color.green(pixel)
                        strongest > other && strongest > Color.red(pixel)
                    }
                }
                for ((page, saved) in pages.take(2).zip(listOf(legacy, exact))) {
                    scenario.onActivity { it.viewModel.state.value.viewer!!.moveToPage(page) }
                    waitForVisibleReaderPage(scenario, page)
                    if (page === pages.first()) {
                        openPageActions(scenario, page)
                        checkOnlineReaderAction(
                            context.packageName,
                            context.stringResource(MR.strings.reader_show_original),
                            context.stringResource(MR.strings.reader_translate_this_page),
                            click = false,
                        )
                        scenario.onActivity { it.viewModel.closeDialog() }
                    }
                    val beforeColor = awaitViewerColor(scenario, "display page ${page.index + 1}") { it == Color.RED }
                    pageAction(scenario, page, MR.strings.reader_show_original)
                    val sourceColor = awaitViewerColor(scenario, "original page ${page.index + 1}") {
                        it == references[page.index]
                    }
                    assertTrue(page.isOriginalPreview)
                    assertArrayEquals(saved, checkNotNull(page.displayStream).invoke().use { it.readBytes() })
                    pageAction(scenario, page, MR.strings.reader_show_translation)
                    val afterColor = awaitViewerColor(scenario, "display page ${page.index + 1}") { it == Color.RED }
                    assertFalse(page.isOriginalPreview)
                    assertArrayEquals(display, checkNotNull(page.displayStream).invoke().use { it.readBytes() })
                    val colors = JSONObject().apply {
                        put("page", page.index + 1)
                        put("referenceArgb", references[page.index])
                        put("beforeArgb", beforeColor)
                        put("originalArgb", sourceColor)
                        put("afterArgb", afterColor)
                    }
                    emitOnlineReaderFlow("cbzOriginalComparison", colors)
                }
            }
            assertArrayEquals(before, fixture.file.readBytes())
            assertTrue(fixture.manager.queueState.value.isEmpty())
            fixture.assertNoDownload()
            assertTrue(server.requests.isEmpty())
        }
    }

    private fun awaitViewerColor(
        scenario: ActivityScenario<ReaderActivity>,
        description: String,
        matches: (Int) -> Boolean,
    ): Int {
        val origin = IntArray(2)
        scenario.onActivity {
            val viewer = requireNotNull(it.viewModel.state.value.viewer).getView()
            viewer.getLocationOnScreen(origin)
            origin[0] += viewer.width / 2
            origin[1] += viewer.height / 2
        }
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        var pixel = 0
        waitFor(10000, description) {
            val screen = requireNotNull(automation.takeScreenshot())
            try {
                pixel = screen.getPixel(origin[0], origin[1])
                matches(pixel)
            } finally {
                screen.recycle()
            }
        }
        return pixel
    }

    @Test
    fun chapterMenuRestoresDirectoryWithOnlyPreservedOriginals() = restoreFromChapterMenu(archive = false)

    @Test
    fun chapterMenuRestoresArchiveWithOnlyPreservedOriginals() = restoreFromChapterMenu(archive = true)

    @Test
    fun selectedDirectoryRestoresOriginalThroughMangaViewModel() = restoreFromChapterMenu(
        archive = false,
        useMenu = false,
    )

    @Test
    fun selectedArchiveRestoresOriginalThroughMangaViewModel() = restoreFromChapterMenu(archive = true, useMenu = false)

    private fun restoreFromChapterMenu(
        archive: Boolean,
        useMenu: Boolean = true,
        pauseBeforeRecovery: Boolean = false,
    ) = runBlocking {
        withFixture(archive = archive) { fixture, server ->
            val source = sample(Color.BLUE)
            fixture.putReRenderMaterials(mapOf(".yakuyomi/001.orig.png" to source))
            val originalArchive = if (archive) fixture.file.readBytes() else null
            fun bytes(name: String) = if (archive) {
                ZipFile(fixture.file).use { zip ->
                    zip.getInputStream(checkNotNull(zip.getEntry(name))).use { it.readBytes() }
                }
            } else {
                File(fixture.file, name).readBytes()
            }
            withMangaSettings {
                fun checkRestored(viewModel: MangaViewModel? = null) {
                    waitFor(15_000) {
                        val skipped = viewModel?.snackbarHostState?.currentSnackbarData?.visuals?.message
                        check(skipped == null) { "Original restoration was skipped: $skipped" }
                        fixture.manager.queueState.value.isEmpty() && TranslationBusy.active.value == 0 &&
                            runCatching { bytes("001.png").contentEquals(source) }.getOrDefault(false)
                    }
                    assertArrayEquals(fixture.original, bytes("002.png"))
                    assertArrayEquals(source, bytes(".yakuyomi/001.orig.png"))
                    assertTrue(server.requests.isEmpty())
                }
                if (useMenu) {
                    fixture.withMangaScreen {
                        if (pauseBeforeRecovery) {
                            val lock = pageMutex(checkNotNull(fixture.uniFile.findFile("001.png")))
                            val owner = Any()
                            check(lock.tryLock(owner))
                            try {
                                fixture.selectReRenderMethod(MR.strings.rerender_original)
                                waitFor(10_000, "Chapter menu started restoration") {
                                    fixture.manager.queueState.value.singleOrNull()?.let {
                                        it.kind == TranslationItem.Kind.RERENDER &&
                                            it.status == TranslationItem.Status.TRANSLATING
                                    } == true
                                }
                                fixture.manager.pauseChapter(fixture.chapter.id, TranslationItem.Kind.RERENDER)
                                waitFor(5_000, "Paused restoration returns to the queue before page unlock") {
                                    fixture.manager.queueState.value.singleOrNull()?.let {
                                        it.paused && it.status == TranslationItem.Status.QUEUE
                                    } == true
                                }
                                assertTrue(lock.holdsLock(owner))
                                assertNull(fixture.manager.queueState.value.single().failureCode)
                                assertArrayEquals(fixture.original, bytes("001.png"))
                                assertArrayEquals(source, bytes(".yakuyomi/001.orig.png"))
                            } finally {
                                lock.unlock(owner)
                            }
                            fixture.manager.resumeChapter(fixture.chapter.id, TranslationItem.Kind.RERENDER)
                        } else {
                            fixture.selectReRenderMethod(MR.strings.rerender_original)
                        }
                        checkRestored()
                    }
                } else {
                    val viewModel =
                        withContext(Dispatchers.Main.immediate) { MangaViewModel(context, fixture.manga.id, false) }
                    try {
                        val state = withTimeout(15_000) {
                            viewModel.state.first { it is MangaViewModel.State.Success }
                        } as MangaViewModel.State.Success
                        val item = state.chapters.single { it.chapter.id == fixture.chapter.id }
                        check(item.isDownloaded)
                        viewModel.runChapterReRenderAction(listOf(item), PageTranslator.ORIGINAL_METHOD)
                        checkRestored(viewModel)
                    } finally {
                        viewModel.viewModelScope.coroutineContext.job.cancelAndJoin()
                    }
                }
            }
            if (archive) {
                val backup = fixture.file.parentFile!!.listFiles().orEmpty().single { it.name.endsWith(".bak") }
                assertArrayEquals(originalArchive, backup.readBytes())
            }
        }
    }

    @Test
    fun localDirectoryAutomaticTranslationUsesActualStopAndRestartActions() = localAutomaticTranslation(archive = false)

    @Test
    fun localArchiveAutomaticTranslationUsesActualStopAndRestartActions() = localAutomaticTranslation(archive = true)

    private fun localAutomaticTranslation(archive: Boolean) = runBlocking<Unit> {
        // One page isolates the held request from the chapter's multi-page pipeline. The other
        // tests cover two-page resume and archive replacement without concurrent fixture sockets.
        withFixture(archive = archive, live = true, pageCount = 1) { fixture, server ->
            val requested = CountDownLatch(1)
            val release = CountDownLatch(1)
            server.expectClientDisconnect = setOf(1)
            server.beforeResponse = { number ->
                if (number == 1) {
                    requested.countDown()
                    check(release.await(30, TimeUnit.SECONDS)) { "Local automatic translation gate timed out" }
                }
            }
            // Migrate the impossible local pending state left by the previously released bug.
            fixture.manager.markForTranslate(fixture.chapter.id)
            assertTrue(fixture.chapter.id in fixture.queueStore.restorePendingMarks(Long.MIN_VALUE).translate)
            assertFalse(fixture.chapter.id in TranslationStore(context).restorePendingMarks(Long.MIN_VALUE).translate)
            val originalArchive = if (archive) fixture.file.readBytes() else null
            try {
                ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                    val activity = ready(scenario, expectedPages = 1)
                    assertTrue(
                        "Local auto mode never reached native OCR/LLM " +
                            "modelsDir=${TranslationEngineConfig.modelsDir(context)?.uri} " +
                            "modelsResolvable=${TranslationEngineConfig.modelsResolvable(context)} " +
                            "engineReady=${Injekt.get<TranslationEngineService>().isReady()} " +
                            "pending=${fixture.manager.isPendingTranslate(
                                fixture.chapter.id,
                            )} " +
                            "queueSize=${fixture.manager.queueState.value.size} busy=${TranslationBusy.active.value} " +
                            "serverRequests=${server.requests.size} serverFailure=${server.failure} " +
                            "serverBase=${server.base} " +
                            "llmUrl=${LlmProviders.chatUrlOf(
                                LlmProviders.byId(Injekt.get<TranslationPreferences>().provider.get()),
                                Injekt.get<TranslationPreferences>().apiBase.get(),
                            )} " +
                            "queueItem=${fixture.manager.queueState.value.firstOrNull() ?.let {
                                "${it.status}/${it.failureCode}/${it.done}/${it.total}"
                            }}",
                        requested.await(180, TimeUnit.SECONDS),
                    )
                    fixture.assertNoDownload()
                    assertFalse(activity.viewModel.state.value.translationDownloadPending)
                    waitFor(10000) { activity.viewModel.state.value.liveTranslateProgress != null }
                    pageAction(
                        scenario,
                        activity.viewModel.state.value.viewerChapters!!.currChapter.pages!!.first(),
                        MR.strings.reader_stop_chapter_translate,
                        forbidden = MR.strings.reader_translate_this_chapter,
                    )
                    release.countDown()
                    waitFor(30000) {
                        server.failure?.let { throw AssertionError("Fixture cancellation failure", it) }
                        TranslationBusy.active.value == 0 && fixture.manager.queueState.value.isEmpty() &&
                            1 in server.disconnectedRequests
                    }
                    fixture.assertNoDownload()
                    if (archive) {
                        assertArrayEquals(originalArchive, fixture.file.readBytes())
                    } else {
                        assertArrayEquals(fixture.original, File(fixture.file, "001.png").readBytes())
                    }
                    // Queue removal/reload in this session must not auto-enqueue the stopped chapter.
                    SystemClock.sleep(500)
                    assertEquals(1, server.requests.size)
                    assertTrue(fixture.manager.queueState.value.isEmpty())
                    pageAction(
                        scenario,
                        activity.viewModel.state.value.viewerChapters!!.currChapter.pages!!.first(),
                        MR.strings.reader_translate_this_chapter,
                    )
                    waitFor(240000) {
                        server.failure?.let { throw AssertionError("Fixture HTTP failure", it) }
                        val done = if (archive) {
                            fixture.translator.isArchiveTranslated(fixture.uniFile)
                        } else {
                            fixture.translator.isChapterTranslated(fixture.uniFile)
                        }
                        done && TranslationBusy.active.value == 0 && fixture.manager.queueState.value.isEmpty()
                    }
                    fixture.assertNoDownload()
                    assertEquals(2, server.requests.size) // One cancelled request and one completed translation.
                    waitFor(10000) { activity.viewModel.state.value.liveTranslateProgress == null }
                    if (!archive) {
                        val page = activity.viewModel.state.value.viewerChapters!!.currChapter.pages!!.first()
                        compareOriginal(scenario, page, fixture.original)
                        pageAction(scenario, page, MR.strings.reader_change_removal)
                        waitFor(10000) {
                            activity.viewModel.state.value.dialog is ReaderViewModel.Dialog.ReRenderMethod
                        }
                        scenario.onActivity { it.viewModel.closeDialog() }
                    }
                }
                ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                    val activity = ready(scenario, expectedPages = 1)
                    assertEquals(1, activity.viewModel.state.value.viewerChapters!!.currChapter.pages!!.size)
                    fixture.assertNoDownload()
                    assertEquals("Reopening completed local content must not translate again", 2, server.requests.size)
                }
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun archiveReaderExcludesReservedMaterialsButKeepsNormalNestedImages() = runBlocking<Unit> {
        val file = File.createTempFile("local-reader-paths-", ".cbz", context.cacheDir)
        try {
            val image = sample()
            ZipOutputStream(file.outputStream()).use { zip ->
                listOf("001.png", "chapter/002.png", "yakuyomi-art/003.png", ".yakuyomi/001.orig.png", "._001.png")
                    .forEach { name ->
                        zip.putNextEntry(ZipEntry(name))
                        zip.write(image)
                        zip.closeEntry()
                    }
            }
            val loader = ArchivePageLoader(checkNotNull(UniFile.fromFile(file)).archiveReader(context))
            try {
                assertEquals(3, loader.getPages().size)
            } finally {
                loader.recycle()
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun localArchiveCoverMatchesFirstVisiblePageAndPreservesUserCover(): Unit = runBlocking {
        val parent = context.cacheDir.canonicalFile
        val root = Files.createTempDirectory(parent.toPath(), "cbz-cover-").toFile()
        val folder = object : FolderProvider {
            override fun directory(): File = root
            override fun path(): String = Uri.fromFile(root).toString()
        }
        val storage = StorageManager(context, StoragePreferences(folder, InMemoryPreferenceStore()))
        try {
            val fs = LocalSourceFileSystem(storage)
            val source = LocalSource(context, fs, LocalCoverManager(context, fs))
            val first = failureEncoded(Color.BLUE)
            val second = failureEncoded(Color.GREEN)
            val material = failureEncoded(Color.RED)
            val custom = failureEncoded(Color.CYAN)
            val cases = listOf(
                ".yakuyomi/page.mask.png" to "page",
                ".YAKUYOMI/page.orig.png" to "page",
                ".yakuyomi/page.mask.png" to "vol01/page",
                "vol01/.Yakuyomi/page.mask.png" to "vol01/page",
                "vol01\\.yakuyomi\\page.orig.png" to "vol01/page",
                ".yakuyomi/page.mask.png" to "",
                ".yakuyomi/page.mask.png" to "yakuyomi-art/page",
            )
            for ((index, paths) in cases.withIndex()) {
                val (hidden, prefix) = paths
                val book = File(root, "local/book-$index").apply { check(mkdirs()) }
                val archive = File(book, "chapter.cbz")
                ZipOutputStream(archive.outputStream()).use { zip ->
                    val entries = listOf(
                        hidden to material,
                        "avif" to "metadata".toByteArray(),
                        "${prefix}10.png" to second,
                        "${prefix}2" to first,
                    )
                    for ((name, bytes) in entries) {
                        zip.putNextEntry(ZipEntry(name))
                        zip.write(bytes)
                        zip.closeEntry()
                    }
                }
                val before = archive.readBytes()
                suspend fun refresh() {
                    val manga = source.getSearchManga(1, book.name, source.getFilterList()).mangas.single()
                    val update = source.getMangaUpdate(manga, emptyList(), fetchDetails = false, fetchChapters = true)
                    assertEquals(1, update.chapters.size)
                }
                refresh()
                val cover = File(book, "cover.jpg")
                assertArrayEquals("Automatic cover for $paths", first, cover.readBytes())
                val loader = ArchivePageLoader(checkNotNull(UniFile.fromFile(archive)).archiveReader(context))
                try {
                    val pages = loader.getPages()
                    assertEquals(2, pages.size)
                    assertArrayEquals(first, checkNotNull(pages[0].stream)().use { it.readBytes() })
                    assertArrayEquals(second, checkNotNull(pages[1].stream)().use { it.readBytes() })
                } finally {
                    loader.recycle()
                }
                cover.writeBytes(custom)
                refresh()
                assertArrayEquals("User cover for $paths", custom, cover.readBytes())
                assertArrayEquals("Original archive for $paths", before, archive.readBytes())
            }
        } finally {
            val scope = failureField(storage, "scope").get(storage) as CoroutineScope
            scope.coroutineContext.job.cancelAndJoin()
            check(root.parentFile == parent && root.canonicalFile == root && root.deleteRecursively())
        }
    }

    private suspend fun withFixture(
        archive: Boolean,
        live: Boolean = false,
        pageCount: Int = 2,
        treeSession: SafAliasDocumentsProvider.Session? = null,
        secondImage: ByteArray? = null,
        firstPageName: String = "001.png",
        secondPageName: String = "002.png",
        splitMode: ReadingMode? = null,
        block: suspend (Fixture, FixtureTranslationServer) -> Unit,
    ) {
        val manager = Injekt.get<TranslationManager>()
        val queueField = failureField(manager, "translationStore")
        val priorQueue = queueField.get(manager) as TranslationStore
        check(
            priorQueue.restore().isEmpty() &&
                priorQueue.restorePendingMarks(Long.MIN_VALUE) == TranslationStore.PendingMarks(),
        )
        withTimeout(10_000) { manager.ensureRestored() }
        val downloads = Injekt.get<DownloadManager>()
        assertTrue(
            "Requires idle user queues",
            manager.queueState.value.isEmpty() && downloads.queueState.value.isEmpty(),
        )
        assertEquals(0, TranslationBusy.active.value)
        val sources = Injekt.get<SourceManager>()
        withTimeout(20000) { sources.isInitialized.first { it } }
        assertTrue(sources.get(LocalSource.ID) is LocalSource)
        Injekt.get<GetFavorites>().await()
        val root = Files.createTempDirectory(context.filesDir.canonicalFile.toPath(), "local-reader-test-").toFile()
        val chapters = Injekt.get<ChapterRepository>()
        val repository = Injekt.get<MangaRepository>()
        val title = "Local reader fixture ${root.name}"
        check(repository.getMangaByUrlAndSourceId(title, LocalSource.ID) == null)
        val privateNames = mutableSetOf<String>()
        val privateContext = object : ContextWrapper(context) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                val privateName = "${root.name}-$name"
                privateNames.add(privateName)
                return context.getSharedPreferences(privateName, mode)
            }
        }
        val stats = TranslationStatsStore(privateContext)
        val queueStore = TranslationStore(privateContext)
        val persistLock = checkNotNull(failureField(manager, "persistLock").get(manager))
        check(stats.allDays().isEmpty())
        val chapterTranslator = failureField(manager, "pageTranslator").get(manager) as PageTranslator
        val statsField = failureField(chapterTranslator, "statsStore")
        val priorStats = statsField.get(chapterTranslator)
        var mangaId: Long? = null
        var chapterId: Long? = null
        synchronized(persistLock) { queueField.set(manager, queueStore) }
        statsField.set(chapterTranslator, stats)
        try {
            OnlineReaderSettings(context).use { settings ->
                FixtureTranslationServer().use { server ->
                    val prefs = Injekt.get<TranslationPreferences>()
                    val reader = Injekt.get<ReaderPreferences>()
                    val dataRoot = treeSession?.directory ?: root
                    val tree = treeSession?.let {
                        DocumentsContract.buildTreeDocumentUri("${context.packageName}.safalias", "${it.id}|root-a")
                    }
                    settings.set(
                        Injekt.get<StoragePreferences>().baseStorageDirectory,
                        (tree ?: Uri.fromFile(root)).toString(),
                    )
                    settings.set(prefs.apiKeyFor("custom"), "")
                    settings.set(prefs.apiBase, server.base)
                    settings.set(prefs.model, "fixture-model")
                    settings.set(prefs.provider, "custom")
                    settings.set(prefs.targetLangName, "Korean")
                    settings.set(prefs.orientation, "horizontal")
                    settings.set(prefs.translationMasterEnabled, true)
                    settings.set(prefs.translationEnabled, false)
                    settings.set(prefs.liveTranslate, live)
                    settings.set(prefs.translationSourcesExclude, emptySet())
                    settings.set(prefs.liveTranslateCategories, emptySet())
                    settings.set(prefs.liveTranslateCategoriesExclude, emptySet())
                    settings.set(prefs.liveInpaintMethod, "boxfill")
                    settings.set(prefs.inpaintMethod, "boxfill")
                    settings.set(prefs.keepMaterials, true)
                    settings.set(prefs.privacyAcknowledged, true)
                    settings.set(prefs.nightReadEnabled, false)
                    settings.set(reader.landscapeZoom, false)
                    settings.set(reader.readWithLongTap, true)
                    settings.set(reader.dualPageSplitPaged, splitMode != null)
                    if (splitMode != null) settings.set(reader.dualPageInvertPaged, false)
                    settings.set(reader.dualPageRotateToFit, false)
                    settings.set(reader.showNavigationOverlayNewUser, false)
                    settings.set(reader.showNavigationOverlayOnStart, false)
                    val storage = Injekt.get<StorageManager>()
                    val local = File(dataRoot, "local")
                    val localUri = if (tree != null) {
                        DocumentsContract.buildDocumentUriUsingTree(tree, treeSession.documentId(local))
                    } else {
                        Uri.fromFile(local)
                    }
                    waitFor(10000) { storage.getLocalSourceDirectory()?.uri == localUri }
                    val mangaDir = File(local, title).apply { check(mkdirs()) }
                    val image = sample()
                    val pages = (1..pageCount).associate { number ->
                        val bytes = if (number == 2) secondImage ?: image else image
                        val name = when (number) {
                            1 -> firstPageName
                            2 -> secondPageName
                            else -> "%03d.png".format(number)
                        }
                        name to bytes
                    }
                    val chapterName = if (archive) "Chapter.cbz" else "Chapter"
                    val file = File(mangaDir, chapterName)
                    if (archive) {
                        ZipOutputStream(file.outputStream()).use { zip ->
                            for ((name, bytes) in pages) {
                                zip.putNextEntry(ZipEntry(name))
                                zip.write(bytes)
                                zip.closeEntry()
                            }
                        }
                    } else {
                        check(file.mkdir())
                        pages.forEach { (name, bytes) -> File(file, name).writeBytes(bytes) }
                    }
                    val manga = repository.insertNetworkManga(
                        listOf(
                            Manga.create().copy(
                                source = LocalSource.ID,
                                url = title,
                                title = title,
                                initialized = true,
                            ),
                        ),
                    ).single().also { mangaId = it.id }
                    val readingMode = splitMode ?: ReadingMode.LEFT_TO_RIGHT
                    repository.update(MangaUpdate(manga.id, viewerFlags = readingMode.flagValue.toLong()))
                    val chapter = chapters.addAll(
                        listOf(
                            Chapter.create().copy(mangaId = manga.id, url = "$title/$chapterName", name = chapterName),
                        ),
                    ).single()
                    chapterId = chapter.id
                    try {
                        block(Fixture(manga, chapter, file, image, stats, queueStore), server)
                    } finally {
                        manager.cancelPendingTranslation(chapter.id)
                        waitFor(30000) { TranslationBusy.active.value == 0 && manager.queueState.value.isEmpty() }
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                val drain = failureField(manager, "drainMutex").get(manager) as Mutex
                withTimeout(30_000) {
                    drain.withLock {
                        check(TranslationBusy.active.value == 0 && manager.queueState.value.isEmpty())
                        check(statsField.get(chapterTranslator) === stats)
                        statsField.set(chapterTranslator, priorStats)
                        synchronized(persistLock) {
                            check(queueField.get(manager) === queueStore)
                            queueField.set(manager, priorQueue)
                        }
                    }
                }
                for (name in privateNames) {
                    check(context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().commit())
                    check(context.deleteSharedPreferences(name))
                }
                removeLocalReaderFixtureRows(title, mangaId, chapterId)
                check(root.parentFile == context.filesDir.canonicalFile && root.deleteRecursively())
            }
        }
    }

    private inner class Fixture(
        val manga: Manga,
        val chapter: Chapter,
        val file: File,
        val original: ByteArray,
        val stats: TranslationStatsStore,
        val queueStore: TranslationStore,
    ) {
        val manager = Injekt.get<TranslationManager>()
        val translator = PageTranslator(context)
        val uniFile = checkNotNull(UniFile.fromFile(file))
        fun readFile(path: String): ByteArray = if (file.isDirectory) {
            File(file, path).readBytes()
        } else {
            ZipFile(file).use { zip -> zip.getInputStream(zip.getEntry(path)).use { it.readBytes() } }
        }
        fun intent() = ReaderActivity.newIntent(context, manga.id, chapter.id)
        suspend fun checkTranslatedPage(name: String, request: String) {
            val outcome = checkNotNull(translator.getPageProcessingDetails(uniFile, name)).outcome
            val counts = checkNotNull(outcome.counts)
            val lines = checkNotNull(counts.detectedLines)
            val requested = JSONArray(request).length()
            assertEquals(PageProcessingReason.TRANSLATED, outcome.reason)
            assertEquals(requested, counts.translatedRegions)
            assertEquals(0, counts.pendingRegions)
            assertTrue(lines > 0)
            InstrumentationRegistry.getInstrumentation().sendStatus(
                2,
                Bundle().apply {
                    putString("localReaderPage", name)
                    putInt("detectedLines", lines)
                    putInt("translatedRegions", counts.translatedRegions)
                    putInt("requestedRegions", requested)
                },
            )
        }

        fun assertNoDownload() {
            assertFalse(manager.isPendingTranslate(chapter.id))
            assertTrue(Injekt.get<DownloadManager>().queueState.value.isEmpty())
        }
    }

    private fun ready(scenario: ActivityScenario<ReaderActivity>, expectedPages: Int = 2): ReaderActivity {
        lateinit var activity: ReaderActivity
        scenario.onActivity { activity = it }
        waitFor(15000) { activity.viewModel.state.value.viewerChapters?.currChapter?.pages?.size == expectedPages }
        return activity
    }

    private fun compareOriginal(scenario: ActivityScenario<ReaderActivity>, page: ReaderPage, original: ByteArray) {
        val translated = checkNotNull(page.displayStream).invoke().use { it.readBytes() }
        assertFalse(translated.contentEquals(original))
        pageAction(scenario, page, MR.strings.reader_show_original, forbidden = MR.strings.reader_show_translation)
        waitFor(10000) { page.isOriginalPreview }
        assertArrayEquals(original, page.displayStream!!().use { it.readBytes() })
        pageAction(scenario, page, MR.strings.reader_show_translation, forbidden = MR.strings.reader_show_original)
        waitFor(10000) { !page.isOriginalPreview }
        assertArrayEquals(translated, checkNotNull(page.displayStream).invoke().use { it.readBytes() })
    }

    /** Open the real page menu, then activate its accessibility button, never the operation's VM method. */
    private fun pageAction(
        scenario: ActivityScenario<ReaderActivity>,
        page: ReaderPage,
        action: StringResource,
        forbidden: StringResource = MR.strings.reader_stop_chapter_translate,
    ) {
        lateinit var expectedLabel: String
        lateinit var forbiddenLabel: String
        openPageActions(scenario, page)
        scenario.onActivity {
            expectedLabel = it.stringResource(action)
            forbiddenLabel = it.stringResource(forbidden)
        }
        checkOnlineReaderAction(
            packageName = context.packageName,
            expectedLabel = expectedLabel,
            forbiddenLabel = forbiddenLabel,
            click = true,
            beforeClick = {},
        )
    }

    private fun sample(
        markerColor: Int = Color.LTGRAY,
        secondLine: String = "今日もよろしくお願いします。",
        width: Int = 1200,
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(width, 900, Bitmap.Config.ARGB_8888)
        try {
            Canvas(bitmap).apply {
                drawColor(Color.LTGRAY)
                val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = markerColor }
                drawRect(0f, 0f, 24f, 24f, ink)
                ink.color = Color.WHITE
                drawRoundRect(50f, 100f, 1150f, 800f, 100f, 100f, ink)
                ink.color = Color.BLACK
                ink.textSize = 72f
                drawText("こんにちは。", 170f, 350f, ink)
                drawText(secondLine, 100f, 490f, ink)
            }
            return ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun waitFor(timeout: Long, description: String = "Local reader test", predicate: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + timeout
        while (!predicate()) {
            check(SystemClock.elapsedRealtime() < end) { "$description timed out after ${timeout}ms" }
            SystemClock.sleep(100)
        }
    }
}
