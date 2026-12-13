package mihon.translation

import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.data.translation.model.QueuePoolKey
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import eu.kanade.tachiyomi.ui.main.MainActivity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.Constants
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Verifies phone Translation tab error badge, top-bar Retry All visibility,
 * and per-chapter retry clearing group pause + HTTP metadata on the real MainActivity.
 */
@RunWith(AndroidJUnit4::class)
class TranslationQueueRetryAuditUiTest {

    @Test(timeout = 120_000)
    fun phoneQueueShowsHttpBadgeTopBarRetryAllAndPerChapterRetryClearsMangaPauseAndHttpCode(): Unit = runBlocking {
        withTranslationFailureFixture { f ->
            FailureLoopbackServer(401).use { server ->
                f.installAndRun(FailureHttpEngine(server, FAILURE_QUERIES)) {
                    f.manager.translate(f.manga, listOf(f.chapter), method = FAILURE_METHOD)
                }
                f.awaitError(TranslationFailureCode.SERVER_AUTH)
                server.assertRequests(FAILURE_QUERIES)
                f.joinDrain()
            }

            assertEquals(401, f.manager.queueState.value.single().failureHttpCode)
            f.manager.pauseManga(f.manga.id, night = false)
            val poolKey = QueuePoolKey(f.manga.id, night = false)
            assertTrue(poolKey in f.manager.pausedMangas.value)

            val base = Injekt.get<BasePreferences>()
            f.settings.set(base.shownOnboardingFlow, true)
            f.settings.set(base.incognitoMode, base.incognitoMode.get())
            f.settings.set(Injekt.get<LibraryPreferences>().autoClearChapterCache, false)
            f.settings.set(f.preferences.quickstartShown, true)
            f.settings.set(f.preferences.privacyAcknowledged, true)

            val intent = Intent(f.target, MainActivity::class.java)
                .setAction(Constants.SHORTCUT_SOURCES)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)

            ActivityScenario.launch<MainActivity>(intent).use {
                clickLabel(f.target.stringResource(MR.strings.label_translation))
                awaitLabel(f.manga.title)

                val badge = "[SERVER_AUTH · HTTP 401]"
                val cause = f.target.stringResource(MR.strings.translation_failure_server_auth)
                val retryAllLabel = f.target.stringResource(MR.strings.action_retry_all_failed)
                val chapterRetryLabel = f.target.stringResource(MR.strings.translation_retry_chapter)

                awaitLabel(badge)
                awaitLabel(cause)
                awaitLabel(retryAllLabel)
                assertFalse("FAILURE_UI_PROVIDER_BODY_HIDDEN", allVisibleText().contains(FAILURE_CANARY))

                // Expand group card on phone layout to reveal per-chapter retry button.
                clickLabel(f.manga.title)
                awaitLabel(chapterRetryLabel)

                f.retryAndHold { clickLabel(chapterRetryLabel) }

                val retried = f.manager.queueState.value.single()
                assertNull("PER_CHAPTER_RETRY_CLEARS_CODE", retried.failureCode)
                assertNull("PER_CHAPTER_RETRY_CLEARS_HTTP_CODE", retried.failureHttpCode)
                assertFalse("PER_CHAPTER_RETRY_CLEARS_MANGA_PAUSE", poolKey in f.manager.pausedMangas.value)
                awaitLabelAbsent(badge)
                awaitLabelAbsent(cause)
                f.assertOriginalAndPartialPreserved()
            }
        }
    }

    private fun awaitLabel(label: String) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (hasLabel(label)) return
            SystemClock.sleep(50)
        }
        error("Expected label '$label' was not exposed; visible=${allVisibleText().take(500)}")
    }

    private fun awaitLabelAbsent(label: String) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (!hasLabel(label)) return
            SystemClock.sleep(50)
        }
        error("Stale label '$label' remained after chapter retry")
    }

    private fun clickLabel(label: String) {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < deadline) {
            val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow
            if (root != null) {
                try {
                    if (root.packageName?.toString() == "app.yomitori.yakuyomi.audit") {
                        val found = findNode(root) {
                            it.text?.toString() == label || it.contentDescription?.toString() == label
                        }
                        if (found != null) {
                            try {
                                var current: AccessibilityNodeInfo? = AccessibilityNodeInfo.obtain(found)
                                while (current != null) {
                                    val node = current
                                    if (node.isVisibleToUser && node.isEnabled && node.isClickable) {
                                        val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                        node.recycle()
                                        assertTrue("ACTION_CLICK rejected for '$label'", clicked)
                                        return
                                    }
                                    current = node.parent
                                    node.recycle()
                                }
                            } finally {
                                found.recycle()
                            }
                        }
                    }
                } finally {
                    root.recycle()
                }
            }
            SystemClock.sleep(50)
        }
        error("Action '$label' was not exposed; visible=${allVisibleText().take(500)}")
    }

    private fun hasLabel(label: String): Boolean {
        val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow ?: return false
        return try {
            if (root.packageName?.toString() != "app.yomitori.yakuyomi.audit") return false
            val found = findNode(root) { it.text?.toString() == label || it.contentDescription?.toString() == label }
            (found != null).also { found?.recycle() }
        } finally {
            root.recycle()
        }
    }

    private fun allVisibleText(): String {
        val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow ?: return ""
        return try {
            buildString { appendVisibleText(root, this) }
        } finally {
            root.recycle()
        }
    }

    private fun appendVisibleText(node: AccessibilityNodeInfo, out: StringBuilder) {
        node.text?.let { out.append(it).append('\n') }
        node.contentDescription?.let { out.append(it).append('\n') }
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { child ->
                try {
                    appendVisibleText(child, out)
                } finally {
                    child.recycle()
                }
            }
        }
    }

    private fun findNode(
        node: AccessibilityNodeInfo,
        predicate: (AccessibilityNodeInfo) -> Boolean,
    ): AccessibilityNodeInfo? {
        if (predicate(node)) return AccessibilityNodeInfo.obtain(node)
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { child ->
                val hit = try {
                    findNode(child, predicate)
                } finally {
                    child.recycle()
                }
                if (hit != null) return hit
            }
        }
        return null
    }
}
