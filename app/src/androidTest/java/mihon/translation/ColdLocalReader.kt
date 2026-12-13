package mihon.translation

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.view.ViewGroup
import androidx.core.view.descendants
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.loader.DirectoryPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerPageHolder
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerViewer
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerViewerAdapter
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import kotlin.math.roundToInt

/** Open the completed first page from the process-death ledger before resuming the paused second page. */
internal suspend fun verifyColdLocalReader(mangaId: Long, chapterId: Long, directory: File): JSONObject {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context = instrumentation.targetContext
    val prefs = Injekt.get<TranslationPreferences>()
    val reader = Injekt.get<ReaderPreferences>()
    val translated = File(directory, "001.png")
    val original = File(directory, ".yakuyomi/001.orig.png")
    val server = FixtureTranslationServer()
    server.use {
        OnlineReaderSettings(context).use { settings ->
            check(prefs.apiKeyFor("sakura").get().isEmpty())
            settings.set(prefs.apiBase, server.base)
            settings.set(prefs.provider, "sakura")
            settings.set(prefs.model, "fixture-model")
            settings.set(reader.defaultReadingMode, ReadingMode.LEFT_TO_RIGHT.flagValue)
            settings.set(reader.showNavigationOverlayNewUser, false)
            settings.set(reader.showNavigationOverlayOnStart, false)
            ActivityScenario.launch<ReaderActivity>(ReaderActivity.newIntent(context, mangaId, chapterId)).use { view ->
                lateinit var model: ReaderViewModel
                view.onActivity { model = it.viewModel }
                val page = withTimeoutOrNull(15_000) {
                    val state = model.state.first { it.viewerChapters?.currChapter?.pages?.size == 2 }
                    val chapter = checkNotNull(state.viewerChapters).currChapter
                    check(chapter.pageLoader is DirectoryPageLoader)
                    checkNotNull(chapter.pages).first().also {
                        it.statusFlow.first { status -> status == Page.State.Ready }
                        check(it.uri == Uri.fromFile(translated))
                    }
                } ?: error(
                    "Cold reader pages=${model.state.value.viewerChapters?.currChapter?.pages?.size}, " +
                        "error=${model.state.value.initError?.javaClass?.simpleName}",
                )
                // Both colors traverse the same display conversion as the page in each screenshot.
                val colors = Bitmap.createBitmap(intArrayOf(Color.GREEN, Color.WHITE), 2, 1, Bitmap.Config.ARGB_8888)
                val reference = BitmapDrawable(context.resources, colors).apply { isFilterBitmap = false }
                try {
                    view.onActivity {
                        val decor = it.window.decorView
                        val x = decor.width / 8
                        val y = decor.height / 2
                        reference.setBounds(x, y, x + 32, y + 16)
                        decor.overlay.add(reference)
                    }
                    verifyDisplay(view, page, false, translated, reference)
                    checkOnlineReaderAction(
                        context.packageName,
                        context.stringResource(MR.strings.reader_translation_paused),
                        context.stringResource(MR.strings.reader_translating_queued),
                        click = false,
                        beforeClick = {},
                    )
                    for (preview in listOf(true, false)) {
                        val show = context.stringResource(MR.strings.reader_show_original)
                        val hide = context.stringResource(MR.strings.reader_show_translation)
                        view.onActivity { it.viewModel.openPageDialog(page) }
                        checkOnlineReaderAction(
                            context.packageName,
                            if (preview) show else hide,
                            if (preview) hide else show,
                            click = true,
                            beforeClick = {},
                        )
                        view.onActivity {
                            val pager = (model.state.value.viewer as PagerViewer).pager
                            val items = (pager.adapter as PagerViewerAdapter).items
                            check(items.getOrNull(pager.currentItem) === page) {
                                "Compare menu moved off the first page to pager position ${pager.currentItem}"
                            }
                        }
                        verifyDisplay(view, page, preview, if (preview) original else translated, reference)
                    }
                } finally {
                    view.onActivity { it.window.decorView.overlay.remove(reference) }
                    colors.recycle()
                }
            }
            awaitEngineTestProcessState(false)
        }
    }
    check(server.failure == null && server.requests.isEmpty())
    return JSONObject().put("savedOriginalSavedPixelsAndStreamsExact", true).put("compareMenuClicks", 2)
        .put("firstPageSelectedAfterBothClicks", true)
        .put("translationHttpPosts", server.requests.size).put("pausedLabelObserved", true)
}

private suspend fun verifyDisplay(
    view: ActivityScenario<ReaderActivity>,
    page: ReaderPage,
    preview: Boolean,
    file: File,
    reference: BitmapDrawable,
) {
    val bytes = file.readBytes()
    val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    var imageState = "no holder"
    var sampled: Int? = null
    var green = 0
    var white = 0
    val visible = withTimeoutOrNull(15_000) {
        var matched = false
        while (!matched) {
            var point: Pair<Int, Int>? = null
            val origin = IntArray(2)
            view.onActivity { activity ->
                val decor = activity.window.decorView as ViewGroup
                decor.getLocationOnScreen(origin)
                val holder = decor.descendants.filterIsInstance<PagerPageHolder>()
                    .firstOrNull { it.page === page && it.isShown }
                val image = holder?.descendants?.filterIsInstance<SubsamplingScaleImageView>()?.firstOrNull()
                imageState = "holder=${holder != null}, image=${image?.sWidth}x${image?.sHeight}, " +
                    "loaded=${image?.isImageLoaded}"
                if (page.isOriginalPreview == preview && image != null && image.isReady && image.isImageLoaded) {
                    check(image.sWidth == 32 && image.sHeight == 32)
                    val location = IntArray(2)
                    image.getLocationOnScreen(location)
                    image.sourceToViewCoord(16f, 16f)?.let {
                        point = location[0] + it.x.roundToInt() to location[1] + it.y.roundToInt()
                    }
                }
            }
            point?.let { (x, y) ->
                val screen = checkNotNull(automation.takeScreenshot())
                try {
                    val left = origin[0] + reference.bounds.left
                    val row = origin[1] + reference.bounds.centerY()
                    check(x !in left until left + reference.bounds.width())
                    green = screen.getPixel(left + 8, row)
                    white = screen.getPixel(left + 24, row)
                    sampled = screen.takeIf { x in 0 until it.width && y in 0 until it.height }?.getPixel(x, y)
                    matched = green != white && sampled == if (preview) white else green
                } finally {
                    screen.recycle()
                }
            }
            if (!matched) delay(80)
        }
        true
    }
    check(visible == true) { "Cold reader preview=$preview, $imageState, references=$green/$white, sampled=$sampled" }
    check(checkNotNull(page.displayStream)().use { it.readBytes() }.contentEquals(bytes))
}
