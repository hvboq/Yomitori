package mihon.translation

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderButton
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerPageHolder
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerViewer
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Actual ViewGroup -> ReaderButton cancellation and the real Pager's next gesture detector.
 * Dispatch is controlled inside the Activity; this is not a physical-touch or PageActions test.
 * The existing protected scope reads its seven-model guard but never starts an OCR/LLM pipeline.
 */
@RunWith(AndroidJUnit4::class)
class ReaderButtonCancellationTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test(timeout = 180_000)
    fun parentInterceptCancellationDoesNotDisableTheNextPagerLongPress() = runBlocking<Unit> {
        val arguments = InstrumentationRegistry.getArguments()
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(arguments.getString("readerButtonCancellation") == "true") { "EXPLICIT_CANCELLATION_OPT_IN_REQUIRED" }
        val runId = checkNotNull(arguments.getString("readerButtonCancellationRunId"))
        check(Regex("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}").matches(runId)) { "CANONICAL_RUN_ID_REQUIRED" }
        check(UUID.fromString(runId).toString() == runId) { "CANONICAL_RUN_ID_REQUIRED" }
        val scope = OnlineReaderFlowScope(context)
        val started = SystemClock.elapsedRealtime()
        val stages = JSONObject()
        val report = JSONObject().put("schemaVersion", 1).put("runId", runId)
            .put("sessionUuid", scope.uuid.toString()).put("success", false).put("stages", stages)
            .put("dispatch", "actual Activity-owned View dispatch; not physical input")
            .put("customTranslationServerStarted", false)
        var failure: Throwable? = null
        var surface: ButtonSurface? = null
        try {
            scope.prepare()
            configure(scope)
            assertPipelineAbsent(scope)
            val source = scope.openServer(listOf(neutralPng()))
            val mangaRepository = Injekt.get<MangaRepository>()
            val manga = mangaRepository.insertNetworkManga(
                listOf(
                    Manga.create().copy(
                        source = source.source.id,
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
            mangaRepository.update(
                MangaUpdate(
                    manga.id,
                    viewerFlags = (
                        ReadingMode.LEFT_TO_RIGHT.flagValue or ReaderOrientation.LOCKED_PORTRAIT.flagValue
                        ).toLong(),
                ),
            )
            scope.downloads.downloadChapters(manga, listOf(chapter), autoStart = false)
            assertTrue("PRIVATE_DOWNLOADER_START_REQUIRED", scope.downloads.downloaderStart())
            waitFor(30_000, "PRIVATE_SINGLE_PAGE_DOWNLOAD_REQUIRED") {
                source.failure?.let { throw AssertionError("OWNED_IMAGE_SOURCE_FAILED", it) }
                scope.downloads.queueState.value.isEmpty() && !scope.downloads.isRunning &&
                    scope.downloads.isChapterDownloaded(
                        chapter.name,
                        chapter.scanlator,
                        chapter.url,
                        manga.title,
                        manga.source,
                        skipCache = true,
                    )
            }
            scope.launchReader(ReaderActivity.newIntent(context, manga.id, chapter.id)).use { scenario ->
                lateinit var activity: ReaderActivity
                scenario.onActivity { activity = it }
                waitFor(30_000, "ACTUAL_NEUTRAL_PAGER_REQUIRED") {
                    main { ready(activity) }
                }
                val mounted = main { ButtonSurface(activity) }
                surface = mounted
                try {
                    // This positive control proves the actual Pager/detector/callback before cancellation.
                    mounted.longPress("PAGER_LONG_PRESS_BEFORE_BUTTON_REQUIRED")
                    assertEquals(1, mounted.longPresses.get())
                    stages.put("initialPagerLongPress", true)

                    main { mounted.normalButtonClick() }
                    waitFor(2_000, "ACTUAL_READER_BUTTON_CLICK_REQUIRED") { mounted.clicks.get() == 1 }
                    assertEquals("BUTTON_CLICK_MUST_NOT_REACH_PAGER", 1, mounted.longPresses.get())
                    assertEquals("BUTTON_CLICK_MUST_NOT_TRIGGER_PAGE_TAP", 0, mounted.taps.get())
                    stages.put("normalButtonClick", true)
                    mounted.longPress("PAGER_LONG_PRESS_AFTER_BUTTON_UP_REQUIRED")
                    assertEquals(2, mounted.longPresses.get())
                    stages.put("normalButtonUpRestoresPager", true)

                    main { mounted.cancelButtonThroughParentIntercept() }
                    assertEquals("PARENT_MUST_DELIVER_REAL_CHILD_CANCEL", 1, mounted.childCancels.get())
                    assertEquals("CANCELLED_CHILD_MUST_NOT_RECEIVE_UP", 1, mounted.childUps.get())
                    assertEquals("CANCELLED_BUTTON_MUST_NOT_CLICK", 1, mounted.clicks.get())
                    assertEquals("PARENT_INTERCEPTION_MUST_BE_OBSERVED", 1, mounted.parent.interceptions)
                    stages.put("parentInterceptDeliveredChildCancelWithoutUp", true)
                    mounted.longPress("FRESH_PAGE_LONG_PRESS_AFTER_PARENT_CANCEL_REQUIRED")
                    assertEquals(3, mounted.longPresses.get())
                    assertEquals(0, mounted.taps.get())
                    stages.put("freshPagerLongPressAfterCancel", true)
                    assertPipelineAbsent(scope)
                } finally {
                    report.put("viewObservations", mounted.observations())
                    main { mounted.close() }
                    surface = null
                }
            }
            check(scope.downloads.queueState.value.isEmpty() && scope.translations.queueState.value.isEmpty())
            assertPipelineAbsent(scope)
            report.put("pipelineAbsentAtCheckedBoundaries", true)
        } catch (caught: Throwable) {
            failure = caught
        } finally {
            withContext(NonCancellable) {
                try {
                    surface?.let { main { it.close() } }
                    surface = null
                    val cleanup = scope.closeVerified(failure)
                    report.put("cleanup", cleanup)
                } catch (cleanupFailure: Throwable) {
                    failure?.addSuppressed(cleanupFailure) ?: run { failure = cleanupFailure }
                    report.put("cleanup", JSONObject().put("passed", false))
                }
            }
        }
        report.put("success", failure == null).put("elapsedMs", SystemClock.elapsedRealtime() - started)
        instrumentation.sendStatus(
            2,
            Bundle().apply { putString("readerButtonCancellationEvidence", report.toString()) },
        )
        failure?.let { throw it }
    }

    private fun configure(scope: OnlineReaderFlowScope) {
        val reader = scope.readerPreferences
        scope.set(reader.readWithLongTap, true)
        scope.set(reader.showNavigationOverlayNewUser, false)
        scope.set(reader.showNavigationOverlayOnStart, false)
        val download = scope.downloadPreferences
        scope.set(download.downloadOnlyOverWifi, false)
        scope.set(download.autoDownloadWhileReading, 0)
        scope.set(download.saveChaptersAsCBZ, false)
        scope.set(download.splitTallImages, false)
        scope.set(download.removeAfterReadSlots, -1)
        scope.set(download.removeAfterMarkedAsRead, false)
        check(!scope.preferences.translationMasterEnabled.get() && !scope.preferences.liveTranslate.get())
    }

    private fun ready(activity: ReaderActivity): Boolean {
        val state = activity.viewModel.state.value
        val viewer = state.viewer as? PagerViewer ?: return false
        val page = state.viewerChapters?.currChapter?.pages?.singleOrNull() ?: return false
        val holder = tree(viewer.pager).filterIsInstance<PagerPageHolder>().singleOrNull { it.page === page }
            ?: return false
        val image = tree(holder).filterIsInstance<SubsamplingScaleImageView>().singleOrNull() ?: return false
        return page.status == Page.State.Ready && image.isReady && image.isImageLoaded &&
            viewer.pager.isAttachedToWindow && viewer.pager.width > 700 && viewer.pager.height > 1000
    }

    private fun assertPipelineAbsent(scope: OnlineReaderFlowScope) {
        assertEquals(0, TranslationBusy.active.value)
        val engine = scope.engine.javaClass.getDeclaredField("engine").apply { isAccessible = true }.get(scope.engine)
        check(engine == null && !scope.engine.warm.value && !scope.engine.loading.value) { "NO_OCR_PIPELINE_EXPECTED" }
    }

    @SuppressLint("ClickableViewAccessibility")
    private inner class ButtonSurface(activity: ReaderActivity) {
        private val root = activity.binding.root
        private val viewer = checkNotNull(activity.viewModel.state.value.viewer as? PagerViewer)
        private val pager = viewer.pager
        private val originalTap = pager.tapListener
        private val originalLongTap = pager.longTapListener
        val taps = AtomicInteger()
        val longPresses = AtomicInteger()
        val clicks = AtomicInteger()
        val childCancels = AtomicInteger()
        val childUps = AtomicInteger()
        val parent = InterceptingParent(activity)
        private val button = ReaderButton(activity)
        private var closed = false

        init {
            pager.tapListener = { taps.incrementAndGet() }
            pager.longTapListener = {
                longPresses.incrementAndGet()
                true
            }
            button.viewer = viewer
            button.text = "Neutral button"
            button.setOnClickListener { clicks.incrementAndGet() }
            button.setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_CANCEL -> childCancels.incrementAndGet()
                    MotionEvent.ACTION_UP -> childUps.incrementAndGet()
                }
                false // Observe, then let the actual ReaderButton and MaterialButton handle it.
            }
            parent.addView(
                button,
                FrameLayout.LayoutParams(240, 140).apply {
                    leftMargin = 24
                    topMargin = 24
                },
            )
            root.addView(parent, FrameLayout.LayoutParams(700, 500))
            val width = View.MeasureSpec.makeMeasureSpec(700, View.MeasureSpec.EXACTLY)
            val height = View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY)
            parent.measure(width, height)
            parent.layout(0, 0, 700, 500)
            check(button.isAttachedToWindow && button.isEnabled && button.isClickable)
        }

        fun normalButtonClick() {
            parent.interceptMoves = false
            val down = SystemClock.uptimeMillis()
            dispatch(parent, MotionEvent.ACTION_DOWN, 72f, 72f, down)
            dispatch(parent, MotionEvent.ACTION_UP, 72f, 72f, down)
        }

        fun cancelButtonThroughParentIntercept() {
            parent.interceptMoves = true
            val down = SystemClock.uptimeMillis()
            dispatch(parent, MotionEvent.ACTION_DOWN, 72f, 72f, down)
            dispatch(parent, MotionEvent.ACTION_MOVE, 600f, 300f, down)
            dispatch(parent, MotionEvent.ACTION_UP, 600f, 300f, down)
        }

        fun longPress(failureCode: String) {
            // Avoid the detector's intentional double-tap exclusion, rather than changing its state.
            SystemClock.sleep(ViewConfiguration.getDoubleTapTimeout().toLong() + 50)
            val before = longPresses.get()
            val down = SystemClock.uptimeMillis()
            try {
                main { dispatch(pager, MotionEvent.ACTION_DOWN, 600f, 900f, down) }
                waitFor(ViewConfiguration.getLongPressTimeout().toLong() + 2_000, failureCode) {
                    longPresses.get() == before + 1
                }
            } finally {
                main { dispatch(pager, MotionEvent.ACTION_UP, 600f, 900f, down) }
            }
        }

        fun observations(): JSONObject = JSONObject().put("buttonClicks", clicks.get())
            .put("buttonChildCancels", childCancels.get()).put("buttonChildUps", childUps.get())
            .put("parentInterceptions", parent.interceptions).put("pagerLongPressCallbacks", longPresses.get())
            .put("pagerTapCallbacks", taps.get())

        fun close() {
            if (closed) return
            try {
                val now = SystemClock.uptimeMillis()
                dispatch(pager, MotionEvent.ACTION_CANCEL, 600f, 900f, now, requireHandled = false)
            } finally {
                pager.tapListener = originalTap
                pager.longTapListener = originalLongTap
                button.viewer = null
                button.setOnClickListener(null)
                button.setOnTouchListener(null)
                parent.removeAllViews()
                root.removeView(parent)
            }
            check(parent.parent == null && button.parent == null)
            closed = true
        }
    }

    private class InterceptingParent(context: Context) : FrameLayout(context) {
        var interceptMoves = false
        var interceptions = 0

        override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
            if (interceptMoves && event.actionMasked == MotionEvent.ACTION_MOVE) {
                interceptions++
                return true
            }
            return false
        }

        override fun onTouchEvent(event: MotionEvent): Boolean = true
    }

    private fun dispatch(view: View, action: Int, x: Float, y: Float, down: Long, requireHandled: Boolean = true) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        try {
            val handled = view.dispatchTouchEvent(event)
            if (requireHandled) assertTrue("ACTUAL_VIEW_DISPATCH_REQUIRED", handled)
        } finally {
            event.recycle()
        }
    }

    private fun tree(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(tree(view.getChildAt(index)))
    }

    private fun neutralPng(): ByteArray {
        val bitmap = Bitmap.createBitmap(800, 1200, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            return ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun <T> main(block: () -> T): T {
        var result: T? = null
        var failure: Throwable? = null
        instrumentation.runOnMainSync {
            try {
                result = block()
            } catch (caught: Throwable) {
                failure = caught
            }
        }
        failure?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun waitFor(timeoutMs: Long, failureCode: String, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!predicate()) {
            check(SystemClock.elapsedRealtime() < deadline) { failureCode }
            SystemClock.sleep(25)
        }
    }
}
