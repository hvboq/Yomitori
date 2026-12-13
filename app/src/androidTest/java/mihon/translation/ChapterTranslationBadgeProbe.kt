package mihon.translation

import android.app.UiAutomation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Base64
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import eu.kanade.tachiyomi.ui.main.MainActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import tachiyomi.core.common.Constants
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream

internal suspend fun withChapterBadgeActivity(f: TranslationFailureFixture, block: suspend () -> Unit) {
    val base = Injekt.get<BasePreferences>()
    val library = Injekt.get<LibraryPreferences>()
    f.settings.set(base.shownOnboardingFlow, true)
    f.settings.set(base.incognitoMode, base.incognitoMode.get())
    f.settings.set(library.autoClearChapterCache, false)
    f.settings.set(library.autoRefreshMangaOnOpen, false)
    f.settings.set(f.preferences.quickstartShown, true)
    f.settings.set(f.preferences.privacyAcknowledged, true)
    val intent = Intent(f.target, MainActivity::class.java).setAction(Constants.SHORTCUT_MANGA)
        .putExtra(Constants.MANGA_EXTRA, f.manga.id)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
    ActivityScenario.launch<MainActivity>(intent).use { block() }
}

internal suspend fun exerciseChapterBadge(f: TranslationFailureFixture, report: JSONObject) {
    val label = f.target.stringResource(MR.strings.action_translate)
    val translated = f.target.stringResource(MR.strings.action_filter_translated)
    withChapterBadgeActivity(f) {
        val drain = failureField(f.manager, "drainMutex").get(f.manager) as Mutex
        // Keep the queued row visible until the accessibility service has observed it.
        val (before, queued) = drain.withLock {
            val initial = inspectBadge(f, label, click = true)
            failureAwait {
                f.manager.queueState.value.singleOrNull()?.let {
                    it.chapter.id == f.chapter.id && it.status == TranslationItem.Status.QUEUE
                } == true
            }
            val queuedState = f.target.stringResource(MR.strings.translation_status_queued)
            initial to inspectBadge(f, label, click = false, expected = queuedState.takeIf { initial.state != null })
        }
        failureAwait { f.chapter.id in f.manager.translatedIds.value }
        f.joinDrain()
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        val after = inspectBadge(f, label, click = false, expected = translated.takeIf { before.state != null })
        emitOnlineReaderFlow(
            "chapterBadgeGlyphs",
            JSONObject().put("before", before.glyph).put("queued", queued.glyph).put("after", after.glyph),
        )
        // Read the new resource only on builds that actually expose a state on the node.
        report.put("locale", f.target.resources.configuration.locales[0].toLanguageTag())
            .put("beforeState", before.state ?: JSONObject.NULL)
            .put("queuedState", queued.state ?: JSONObject.NULL)
            .put("afterState", after.state ?: JSONObject.NULL)
            .put("queuedStateExposed", queued.state == f.target.stringResource(MR.strings.translation_status_queued))
            .put(
                "unfinishedStateExposed",
                before.state != null &&
                    before.state == f.target.stringResource(MR.strings.translation_status_not_translated),
            )
            .put("finishedStateExposed", after.state == translated)
            .put("actualChapterButtonRecoveredArchive", true)
        emitOnlineReaderFlow("chapterTranslationBadge", report)
    }
}

private data class Badge(val state: String?, val glyph: String)

@Suppress("DEPRECATION")
private suspend fun inspectBadge(
    f: TranslationFailureFixture,
    label: String,
    click: Boolean,
    expected: String? = null,
): Badge {
    val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
    return withTimeout(15_000) {
        var result: Badge? = null
        while (result == null) {
            val roots = accessibilityRoots(automation)
            try {
                for (root in roots.filter { it.packageName == f.target.packageName }) {
                    val identity = findVisibleNode(root) {
                        it.text?.contains(f.manga.title) == true || it.text == f.chapter.name
                    } ?: continue
                    identity.recycle()
                    var node = findVisibleNode(root) { it.contentDescription?.toString() == label }
                    if (node == null) {
                        val list = findVisibleNode(root) { it.isScrollable && it.isEnabled }
                        list?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                        list?.recycle()
                        continue
                    }
                    try {
                        while (node != null && !node.isClickable) {
                            val parent = node.parent
                            node.recycle()
                            node = parent
                        }
                        val button = checkNotNull(node)
                        check(button.isEnabled && button.isVisibleToUser)
                        val state = button.stateDescription?.toString()
                        if (expected != null && expected != state) continue
                        val bounds = Rect().also(button::getBoundsInScreen)
                        val density = f.target.resources.displayMetrics.density
                        check(bounds.width() / density in 24f..64f && bounds.height() / density in 24f..64f)
                        result = Badge(state, badgeGlyph(automation, bounds))
                        if (click) check(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                        break
                    } finally {
                        node?.recycle()
                    }
                }
            } finally {
                roots.forEach(AccessibilityNodeInfo::recycle)
            }
            if (result == null) delay(160)
        }
        result
    }
}

private fun badgeGlyph(automation: UiAutomation, bounds: Rect): String {
    val screen = requireNotNull(automation.takeScreenshot())
    val crop = try {
        Bitmap.createBitmap(screen, bounds.left, bounds.top, bounds.width(), bounds.height())
    } finally {
        screen.recycle()
    }
    return try {
        ByteArrayOutputStream().use {
            check(crop.compress(Bitmap.CompressFormat.PNG, 100, it))
            Base64.encodeToString(it.toByteArray(), Base64.NO_WRAP)
        }
    } finally {
        crop.recycle()
    }
}
