package mihon.translation

import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.presentation.reader.components.ChapterNavigator
import eu.kanade.presentation.reader.components.ChapterNavigatorType
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import tachiyomi.domain.translation.service.TranslationPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * The production navigator in a controlled Compose Activity, inspected through Android's actual
 * accessibility bridge using direct SDK node traversal, not Compose's unmerged semantics alone.
 * Distinct current/total values detect the transparent width placeholder hiding the real current-page
 * text. This does not open ReaderActivity, process manga pages, or instrument every native/network call.
 * The outer gate temporarily suppresses prewarm using only the audit live preference and restores
 * value/presence. It enables interactive-window retrieval for its platform window assertions and
 * restores the complete original service flags even when the component assertion fails.
 */
@RunWith(AndroidJUnit4::class)
class ChapterNavigatorSemanticsTest {
    private val compose = createComposeRule()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(OwnPrewarmGate()).around(compose)

    @Test
    fun leftToRightBridgeExposesCurrentPageInsteadOfTransparentTotal() =
        verifyNavigator(ChapterNavigatorType.HORIZONTAL_LTR)

    @Test
    fun rightToLeftBridgeExposesCurrentPageInsteadOfTransparentTotal() =
        verifyNavigator(ChapterNavigatorType.HORIZONTAL_RTL)

    private fun verifyNavigator(type: ChapterNavigatorType) {
        val direction = if (type == ChapterNavigatorType.HORIZONTAL_RTL) "RTL" else "LTR"
        val marker = "$MARKER-$direction"
        val current = mutableIntStateOf(CURRENT)
        var callbacks = 0
        compose.setContent {
            val density = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(density, fontScale = 1.3f)) {
                MaterialTheme {
                    Column(Modifier.fillMaxSize()) {
                        Text(marker)
                        Spacer(Modifier.height(64.dp))
                        ChapterNavigator(
                            type = type,
                            onNextChapter = { callbacks++ },
                            enabledNext = true,
                            onPreviousChapter = { callbacks++ },
                            enabledPrevious = true,
                            currentPage = current.intValue,
                            totalPages = TOTAL,
                            onPageIndexChange = { callbacks++ },
                            onPageIndexChangeFinished = { callbacks++ },
                        )
                    }
                }
            }
        }

        val first = awaitOwnBridge(marker)
        assertCountsAndLayout(first, direction, CURRENT)
        assertEquals(
            "The active Android bridge must expose current page exactly once",
            1,
            deviceCount(CURRENT, first.windowId),
        )
        assertEquals(
            "The active Android bridge must expose the total only once",
            1,
            deviceCount(TOTAL, first.windowId),
        )
        compose.runOnIdle { assertEquals("Observation must not invoke a navigator callback", 0, callbacks) }

        // The transparent placeholder exists to reserve the total's width. Keep that actual layout
        // contract when current gains digits: clearing accessibility must not remove measurement.
        compose.runOnIdle { current.intValue = TOTAL }
        val atEnd = awaitOwnBridge(marker, atEnd = true)
        assertCountsAndLayout(atEnd, direction, TOTAL)
        assertEquals("The same owned Activity window must remain active", first.windowId, atEnd.windowId)
        assertEquals(
            "The actual slider must not move when current gains digits",
            first.sliderBounds,
            atEnd.sliderBounds,
        )
        assertEquals("Both visible end-page labels must remain accessible", 2, deviceCount(TOTAL, atEnd.windowId))
        compose.runOnIdle { assertEquals("Changing the supplied page must not invoke callbacks", 0, callbacks) }
    }

    @Suppress("DEPRECATION")
    private fun deviceCount(number: Int, expectedWindowId: Int): Int {
        // Obtain a fresh platform root and walk it independently of the fixture snapshot collector.
        // No Compose SemanticsNode or extra UI automation library supplies this text count.
        val root = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow) {
            "The Android accessibility bridge must retain its active window"
        }
        try {
            assertEquals(
                "The fresh Android root must remain in the audit package",
                AUDIT_PACKAGE,
                root.packageName?.toString(),
            )
            assertEquals("The fresh Android root must retain the owned Activity", expectedWindowId, root.windowId)
            fun count(node: AccessibilityNodeInfo): Int {
                var matches = if (node.packageName?.toString() == AUDIT_PACKAGE &&
                    node.isVisibleToUser && node.isEnabled && node.text?.toString() == number.toString()
                ) {
                    1
                } else {
                    0
                }
                for (index in 0 until node.childCount) {
                    val child = node.getChild(index) ?: continue
                    try {
                        matches += count(child)
                    } finally {
                        child.recycle()
                    }
                }
                return matches
            }
            return count(root)
        } finally {
            root.recycle()
        }
    }

    private fun assertCountsAndLayout(snapshot: BridgeSnapshot, direction: String, page: Int) {
        val currentNodes = snapshot.numbers.filter { it.text == page.toString() }
        val totalNodes = snapshot.numbers.filter { it.text == TOTAL.toString() }
        report(
            "direction=$direction page=$page total=$TOTAL " +
                "currentLabelCount=${currentNodes.size} totalLabelCount=${totalNodes.size} " +
                "sliderCount=1 markerCount=1 androidAccessibilityBridge=true " +
                "composeUnmergedOnly=false screenImagesSaved=false",
        )
        if (page == TOTAL) {
            assertEquals("Only the two visible end-page labels may be exposed", 2, totalNodes.size)
        } else {
            assertEquals("The real current-page label must survive Android's bridge", 1, currentNodes.size)
            assertEquals("The width placeholder must not duplicate the accessible total", 1, totalNodes.size)
            val currentBounds = currentNodes.single().bounds
            val totalBounds = totalNodes.single().bounds
            if (direction == "RTL") {
                assertTrue(
                    "RTL current must be on the right of the actual slider",
                    currentBounds.centerX() > snapshot.sliderBounds.centerX(),
                )
                assertTrue(
                    "RTL total must be on the left of the actual slider",
                    totalBounds.centerX() < snapshot.sliderBounds.centerX(),
                )
            } else {
                assertTrue(
                    "LTR current must be on the left of the actual slider",
                    currentBounds.centerX() < snapshot.sliderBounds.centerX(),
                )
                assertTrue(
                    "LTR total must be on the right of the actual slider",
                    totalBounds.centerX() > snapshot.sliderBounds.centerX(),
                )
            }
        }
        snapshot.numbers.forEach { number ->
            assertTrue(
                "Numeric text must have nonempty visible bounds",
                number.bounds.width() > 0 && number.bounds.height() > 0,
            )
            assertTrue("Numeric text must fit the owned active window", snapshot.windowBounds.contains(number.bounds))
        }
        assertTrue(
            "The slider must have nonempty visible bounds",
            snapshot.sliderBounds.width() > 0 && snapshot.sliderBounds.height() > 0,
        )
        assertTrue("The slider must fit the owned active window", snapshot.windowBounds.contains(snapshot.sliderBounds))
    }

    private fun awaitOwnBridge(marker: String, atEnd: Boolean = false): BridgeSnapshot {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.waitForIdleSync()
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            readOwnBridge(marker)?.let { snapshot ->
                // The initial sample deliberately does not wait for the missing current label:
                // a regression must report its observed counts, not become a host-ready timeout.
                // After changing local state, wait for Android's asynchronous bridge/cache update.
                if (!atEnd ||
                    (
                        snapshot.numbers.none { it.text == CURRENT.toString() } &&
                            snapshot.numbers.count { it.text == TOTAL.toString() } == 2
                        )
                ) {
                    return snapshot
                }
            }
            SystemClock.sleep(50)
        }
        throw AssertionError("The owned Compose host and its single real slider did not reach Android accessibility")
    }

    @Suppress("DEPRECATION")
    private fun readOwnBridge(marker: String): BridgeSnapshot? {
        val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow ?: return null
        try {
            if (root.packageName?.toString() != AUDIT_PACKAGE || !root.isVisibleToUser) return null
            val markers = mutableListOf<Rect>()
            val sliders = mutableListOf<Rect>()
            val numbers = mutableListOf<NumericNode>()
            fun visit(node: AccessibilityNodeInfo) {
                if (node.packageName?.toString() == AUDIT_PACKAGE && node.isVisibleToUser && node.isEnabled) {
                    val text = node.text?.toString()
                    val bounds = Rect().also(node::getBoundsInScreen)
                    if (text == marker) markers += bounds
                    if (node.className?.toString() == "android.widget.SeekBar") sliders += bounds
                    if (node.className?.toString() == "android.widget.TextView" &&
                        (text == CURRENT.toString() || text == TOTAL.toString())
                    ) {
                        numbers += NumericNode(checkNotNull(text), bounds)
                    }
                }
                for (index in 0 until node.childCount) {
                    val child = node.getChild(index) ?: continue
                    try {
                        visit(child)
                    } finally {
                        child.recycle()
                    }
                }
            }
            visit(root)
            if (markers.size != 1 || sliders.size != 1) return null
            val window = root.window
            try {
                assertNotNull("The owned Compose root must belong to an actual Android window", window)
                assertTrue(
                    "The owned host window must be active and focused",
                    checkNotNull(window).let { it.isActive && it.isFocused },
                )
                val bounds = Rect().also(checkNotNull(window)::getBoundsInScreen)
                assertTrue("The owned fixture marker must fit its active window", bounds.contains(markers.single()))
                return BridgeSnapshot(root.windowId, bounds, sliders.single(), numbers)
            } finally {
                window?.recycle()
            }
        } finally {
            root.recycle()
        }
    }

    private data class NumericNode(val text: String, val bounds: Rect)

    private data class BridgeSnapshot(
        val windowId: Int,
        val windowBounds: Rect,
        val sliderBounds: Rect,
        val numbers: List<NumericNode>,
    )

    /** Compose creates/closes its own ComponentActivity inside this presence-aware prewarm gate. */
    private class OwnPrewarmGate : TestRule {
        override fun apply(base: Statement, description: Description): Statement = object : Statement() {
            override fun evaluate() {
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                assertEquals("Use the isolated audit package", AUDIT_PACKAGE, instrumentation.targetContext.packageName)
                assertEquals(
                    "Select this no-manga component test explicitly",
                    "true",
                    InstrumentationRegistry.getArguments().getString("chapterNavigatorSemantics"),
                )
                val manager = Injekt.get<TranslationManager>()
                val downloads = Injekt.get<DownloadManager>()
                val service = Injekt.get<TranslationEngineService>()
                runBlocking { withTimeout(10_000) { manager.ensureRestored() } }
                fun assertIdle() {
                    assertTrue("Translation queue must be empty", manager.queueState.value.isEmpty())
                    assertTrue("Download queue must be empty", downloads.queueState.value.isEmpty())
                    assertFalse("Downloads must not be running", downloads.isRunning)
                    assertEquals("Translation work must be idle", 0, TranslationBusy.active.value)
                    assertFalse("Engine must be cold at the observed boundary", service.warm.value)
                    assertFalse("Engine must not be loading at the observed boundary", service.loading.value)
                }
                assertIdle()
                awaitBackground()
                report("phase=beforeHost boundaryIdle=true lifetimeNativeOrNetworkInstrumentation=false")
                val settings = OnlineReaderSettings(instrumentation.targetContext)
                val automation = instrumentation.uiAutomation
                val originalFlags = checkNotNull(automation.serviceInfo) {
                    "The existing accessibility service info must be present"
                }.flags
                val windowFlags = originalFlags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                var flagsWriteAttempted = false
                var failure: Throwable? = null
                try {
                    val configured = checkNotNull(automation.serviceInfo)
                    configured.flags = windowFlags
                    flagsWriteAttempted = true
                    automation.serviceInfo = configured
                    assertEquals(
                        "Enable only interactive-window retrieval on the existing service flags",
                        windowFlags,
                        checkNotNull(automation.serviceInfo).flags,
                    )
                    settings.set(Injekt.get<TranslationPreferences>().liveTranslate, false)
                    base.evaluate()
                } catch (caught: Throwable) {
                    failure = caught
                } finally {
                    fun cleanup(block: () -> Unit) {
                        try {
                            block()
                        } catch (caught: Throwable) {
                            if (failure == null) failure = caught else failure!!.addSuppressed(caught)
                        }
                    }
                    cleanup {
                        awaitBackground()
                        assertIdle()
                        report("phase=afterHost boundaryIdle=true activityClosed=true")
                    }
                    cleanup {
                        if (flagsWriteAttempted) {
                            val restored = checkNotNull(automation.serviceInfo)
                            restored.flags = originalFlags
                            automation.serviceInfo = restored
                            assertEquals(
                                "Restore the complete original accessibility service flags",
                                originalFlags,
                                checkNotNull(automation.serviceInfo).flags,
                            )
                            report("interactiveWindowFlagTemporarilySet=true originalServiceFlagsRestored=true")
                        }
                    }
                    cleanup {
                        settings.close()
                        report(
                            "auditLivePreferenceTemporarilyWritten=true " +
                                "restoredIncludingPresence=true diskBarrier=true",
                        )
                    }
                }
                failure?.let { throw it }
            }
        }

        private fun awaitBackground() = runBlocking {
            withTimeout(10_000) {
                withContext(Dispatchers.Main.immediate) {
                    ProcessLifecycleOwner.get().lifecycle.currentStateFlow.first {
                        !it.isAtLeast(Lifecycle.State.STARTED)
                    }
                }
            }
        }
    }

    private companion object {
        const val AUDIT_PACKAGE = "app.yomitori.yakuyomi.audit"
        const val MARKER = "CHAPTER_NAVIGATOR_A11Y_FIXTURE"
        const val CURRENT = 4
        const val TOTAL = 1964

        fun report(message: String) {
            InstrumentationRegistry.getInstrumentation().sendStatus(
                2,
                Bundle().apply { putString("stream", "CHAPTER_NAVIGATOR_A11Y $message\n") },
            )
        }
    }
}
