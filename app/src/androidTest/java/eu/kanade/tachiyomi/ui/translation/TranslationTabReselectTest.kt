package eu.kanade.tachiyomi.ui.translation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import cafe.adriel.voyager.navigator.Navigator
import cafe.adriel.voyager.navigator.tab.TabNavigator
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.ui.home.HomeScreen
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.NavigationBar
import tachiyomi.presentation.core.components.material.NavigationRail

/** Actual Home navigation handlers and TranslationTab.Content, not the complete Home Activity. */
@RunWith(AndroidJUnit4::class)
class TranslationTabReselectTest {
    private val compose = createComposeRule()
    private lateinit var fixture: TranslationTabReselectFixture

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(FixtureRule()).around(compose)

    @Test(timeout = 60_000)
    fun bottomBarColdReselectPreservesState() = verify(false, ReselectState.COLD)

    @Test(timeout = 60_000)
    fun bottomBarMasterOffReselectPreservesState() = verify(false, ReselectState.MASTER_OFF)

    @Test(timeout = 60_000)
    fun bottomBarWarmPendingReselectPreservesState() = verify(false, ReselectState.WARM_PENDING)

    @Test(timeout = 60_000)
    fun bottomBarPausedReselectPreservesState() = verify(false, ReselectState.PAUSED)

    @Test(timeout = 60_000)
    fun railColdReselectPreservesState() = verify(true, ReselectState.COLD)

    @Test(timeout = 60_000)
    fun railMasterOffReselectPreservesState() = verify(true, ReselectState.MASTER_OFF)

    @Test(timeout = 60_000)
    fun railWarmPendingReselectPreservesState() = verify(true, ReselectState.WARM_PENDING)

    @Test(timeout = 60_000)
    fun railPausedReselectPreservesState() = verify(true, ReselectState.PAUSED)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun verify(rail: Boolean, state: ReselectState) {
        fixture.prepareState(state)
        fixture.report.put("navigation", if (rail) "HOME_RAIL" else "HOME_BOTTOM_BAR")
            .put("scenario", state.name)
        fixture.uiContentStarted = true
        compose.setContent {
            LaunchedEffect(Unit) {
                fixture.observeCompositionOwner(checkNotNull(currentCoroutineContext()[Job]?.parent))
                awaitCancellation()
            }
            CompositionLocalProvider(
                LocalContext provides fixture.context,
                LocalConfiguration provides fixture.configuration,
            ) {
                MaterialTheme {
                    Navigator(ReselectHost) {
                        TabNavigator(tab = TranslationTab) {
                            if (rail) {
                                Row(Modifier.fillMaxSize()) {
                                    NavigationRail(Modifier.testTag(NAVIGATION)) {
                                        HomeScreen.NavigationRailItem(TranslationTab)
                                    }
                                    Box(Modifier.weight(1f)) { TranslationTab.Content() }
                                }
                            } else {
                                Column(Modifier.fillMaxSize()) {
                                    Box(Modifier.weight(1f)) { TranslationTab.Content() }
                                    NavigationBar(Modifier.testTag(NAVIGATION)) {
                                        with(HomeScreen) { NavigationBarItem(TranslationTab) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        // Real content is necessary: the old channel consumer lives in TranslationTab.Content.
        val queueTitle = hasText(fixture.context.stringResource(MR.strings.label_translation_queue)) and
            !hasAnyAncestor(hasTestTag(NAVIGATION))
        compose.onNode(queueTitle).assertIsDisplayed()
        compose.waitForIdle()
        val matcher = hasAnyAncestor(hasTestTag(NAVIGATION)) and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected)
        val tab = compose.onNode(matcher).assertIsDisplayed().assertIsSelected()
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val box = tab.fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Public navigation item must fit the host viewport",
            box.left >= root.left && box.top >= root.top && box.right <= root.right && box.bottom <= root.bottom,
        )
        val before = fixture.snapshot()
        fixture.assertPrepared(before, state)
        fixture.report.put("selectedBeforeTap", true).put("actualQueueContentObserved", true)
        tab.performTouchInput { click() }
        fixture.report.put("navigationTouchTaps", 1)
        compose.waitForIdle()
        InstrumentationRegistry.getInstrumentation().runOnMainSync { }
        compose.waitForIdle()
        tab.assertIsSelected()
        val after = fixture.snapshot()
        val preserved = before == after
        fixture.report.put("statePreserved", preserved)
            .put("masterUnchanged", before.master == after.master)
            .put("poolPauseUnchanged", before.translatePaused == after.translatePaused)
            .put("warmEngineUnchanged", before.engine === after.engine && before.warm == after.warm)
            .put("idleReleaseUnchanged", before.releaseGeneration == after.releaseGeneration)
            .put("serializedQueueUnchanged", before.serializedQueue == after.serializedQueue)
            .put("scriptedInferenceCalls", after.inferenceCalls)
            .put("scriptedCloseCallsBeforeCleanup", after.closeCalls)
        assertEquals("TRANSLATION_TAB_RESELECT_MUTATED_PROCESSING_STATE", before, after)
        fixture.assertPrepared(after, state)
        fixture.report.put("passed", true)
    }

    private inner class FixtureRule : TestRule {
        override fun apply(base: Statement, description: Description): Statement = object : Statement() {
            override fun evaluate() {
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                check(instrumentation.targetContext.packageName == "app.yomitori.yakuyomi.audit") {
                    "ISOLATED_AUDIT_TRANSLATION_RESELECT_REQUIRED"
                }
                check(InstrumentationRegistry.getArguments().getString("translationTabReselectAudit") == "true") {
                    "EXPLICIT_TRANSLATION_TAB_RESELECT_AUDIT_REQUIRED"
                }
                fixture = TranslationTabReselectFixture(instrumentation.targetContext, description.methodName)
                var failure: Throwable? = null
                try {
                    fixture.prepare()
                    base.evaluate() // Compose launches/closes its host entirely inside this boundary.
                } catch (error: Throwable) {
                    failure = error
                } finally {
                    try {
                        fixture.close()
                    } catch (cleanup: Throwable) {
                        if (failure == null) failure = cleanup else failure!!.addSuppressed(cleanup)
                    }
                    fixture.publish(failure)
                }
                failure?.let { throw it }
            }
        }
    }

    private companion object {
        const val NAVIGATION = "actual-home-translation-navigation"
    }
}

private object ReselectHost : Screen() {
    @Composable
    override fun Content() = Unit
}
