package mihon.translation

import android.view.accessibility.AccessibilityEvent
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cafe.adriel.voyager.navigator.Navigator
import eu.kanade.presentation.more.settings.screen.SettingsTranslationScreen
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR

/**
 * Actual production settings content, preference widgets and model AlertDialog in a Compose host.
 * UUID-backed settings and two bounded loopback responses replace user data/network only.
 * This is neither complete MainActivity navigation nor native OCR/server performance coverage.
 */
@RunWith(AndroidJUnit4::class)
class ModelDiscoverySettingsRaceTest {
    private val compose = createComposeRule()
    private lateinit var fixture: ModelDiscoverySettingsRaceFixture

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(FixtureRule()).around(compose)

    @Before
    fun establishPreferenceBoundaryAfterComposeHostCreation() {
        // FixtureRule prepares its idle/prewarm graph before Compose starts the real host.
        // JUnit runs this method inside the Compose rule, before any scenario mutations.
        compose.waitForIdle()
        var composeHostObserved = false
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            composeHostObserved = ActivityLifecycleMonitorRegistry.getInstance()
                .getActivitiesInStage(Stage.RESUMED).singleOrNull()?.javaClass == ComponentActivity::class.java
        }
        fixture.report.put("composeHostObservedBeforeScenario", composeHostObserved)
        check(composeHostObserved) { "MODEL_DISCOVERY_COMPOSE_HOST_REQUIRED_BEFORE_SCENARIO" }
        fixture.afterComposeHostCreated()
    }

    @Test(timeout = 90_000)
    fun emptyModelListAndMalformedModelListShowDifferentMessages() {
        val server = fixture.server(listOf("empty", "malformed")) { response ->
            if (response == "empty") JSONArray() else JSONArray().put(JSONObject().put("id", 42))
        }
        fixture.profile(server.base)
        startContent()
        fun notice(index: Int): List<String> {
            val event = InstrumentationRegistry.getInstrumentation().uiAutomation.executeAndWaitForEvent(
                {
                    fetch()
                    awaitRequest(server, index)
                    server.release(index)
                },
                {
                    it.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                        it.packageName == fixture.context.packageName && it.text.isNotEmpty()
                },
                10_000,
            )
            val message = event.text.map(CharSequence::toString)
            @Suppress("DEPRECATION")
            event.recycle()
            return message
        }
        val empty = fixture.context.stringResource(MR.strings.pref_translation_fetch_models_empty)
        assertTrue(empty in notice(0))
        val malformed = notice(1)
        fixture.report.put("sameHintForBothResponses", empty in malformed)
            .put("settingsLocale", fixture.configuration.locales[0].toLanguageTag())
        assertFalse("A malformed response displayed the empty-list hint", empty in malformed)
        assertTrue(fixture.context.stringResource(MR.strings.pref_translation_fetch_models_invalid) in malformed)
        assertEquals(ModelDiscoverySettingsRaceFixture.UNSELECTED, fixture.preferences.model.get())
        fixture.report.put("passed", true)
    }

    @Test(timeout = 90_000)
    fun unresolvedServerShowsDnsMessageThenCorrectedServerOffersModels() {
        val server = fixture.server(listOf("fixture-resolved-model")) { id ->
            JSONArray().put(JSONObject()).put(JSONObject().put("id", id))
        }
        fixture.profile("https://model-discovery-test.invalid/v1")
        fixture.report.put("networkScope", "RESERVED_INVALID_DNS_AND_LOOPBACK")
        startContent()
        val expected = fixture.context.stringResource(MR.strings.translation_failure_server_dns)
        val generic = fixture.context.stringResource(MR.strings.pref_translation_fetch_models_empty)
        val event = InstrumentationRegistry.getInstrumentation().uiAutomation.executeAndWaitForEvent(
            { fetch() },
            { event ->
                event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                    event.text.any { it.toString() == expected || it.toString() == generic }
            },
            45_000,
        )
        val message = event.text.map(CharSequence::toString)
        @Suppress("DEPRECATION")
        event.recycle()
        fixture.report.put("observedDnsHint", expected in message).put("observedGenericHint", generic in message)
        assertTrue("Expected the DNS-specific settings message", expected in message)
        assertEquals(ModelDiscoverySettingsRaceFixture.UNSELECTED, fixture.preferences.model.get())
        val modelsEndpoint = server.base + "/models"
        val address = fixture.context.stringResource(MR.strings.pref_translation_api_base)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(address))
        compose.onNodeWithText(address).performTouchInput { click() }
        compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextReplacement(modelsEndpoint)
        val ok = fixture.context.stringResource(MR.strings.action_ok)
        compose.onNode(hasText(ok) and hasAnyAncestor(isDialog())).performTouchInput { click() }
        compose.waitUntil(5_000) { fixture.preferences.apiBase.get() == modelsEndpoint }
        fixture.report.put("serverAddressSavedFromSettingsDialog", true)
        fetch()
        awaitRequest(server, 0)
        server.release(0)
        choose("fixture-resolved-model")
        assertEquals("fixture-resolved-model", fixture.preferences.model.get())
        fixture.report.put("freshPickerAfterDnsFailure", true).put("passed", true)
    }

    @Test(timeout = 90_000)
    fun endpointChangeRejectsOldResponseAndFreshEndpointSelectionSucceeds() {
        val old = fixture.server(listOf("fixture-old-endpoint"))
        val fresh = fixture.server(listOf("fixture-fresh-endpoint"))
        fixture.profile(base = old.base)
        startContent()
        fetch()
        awaitRequest(old, 0)
        compose.runOnIdle { fixture.preferences.apiBase.set(fresh.base + "#mobile") }
        fixture.report.put("endpointChangedAfterOldRequestObserved", true)
        old.release(0)
        old.awaitResponseAttempt(0)
        fixture.report.put("oldResponseAttemptObserved", true)
        awaitSettledOrPicker("fixture-old-endpoint")
        assertNoStalePicker("fixture-old-endpoint")
        picker("fixture-old-endpoint").assertDoesNotExist()
        assertEquals(ModelDiscoverySettingsRaceFixture.UNSELECTED, fixture.preferences.model.get())

        fetch()
        awaitRequest(fresh, 0)
        fresh.release(0)
        choose("fixture-fresh-endpoint")
        assertEquals("fixture-fresh-endpoint", fixture.preferences.model.get())
        fixture.report.put("oldEndpointPickerRejected", true).put("freshEndpointSelectionStored", true)
            .put("actualFetchTouchTaps", 2).put("actualPickerTouchTaps", 1).put("passed", true)
    }

    @Test(timeout = 90_000)
    fun keyChangeRejectsAnAlreadyCapturedPickerActionBeforeRecomposition() {
        val server = fixture.server(
            listOf("fixture-old-key", "fixture-fresh-key"),
            listOf(ModelDiscoverySettingsRaceFixture.KEY_A, ModelDiscoverySettingsRaceFixture.KEY_B),
        )
        fixture.profile(base = server.base, key = ModelDiscoverySettingsRaceFixture.KEY_A)
        startContent()
        fetch()
        awaitRequest(server, 0)
        server.release(0)
        awaitPicker("fixture-old-key")
        fixture.report.put("oldPickerObservedBeforeKeyChange", true)
        val oldClick = checkNotNull(
            picker("fixture-old-key").fetchSemanticsNode().config[SemanticsActions.OnClick].action,
        )
        // Deliver the already captured real widget action in the same Main turn as the change.
        // There is deliberately no Compose idle/recomposition barrier between these operations.
        compose.runOnIdle {
            fixture.preferences.apiKeyFor("custom").set(ModelDiscoverySettingsRaceFixture.KEY_B)
            assertTrue(oldClick())
            fixture.report.put("directWidgetSemanticActions", 1)
                .put("sameMainTurnPreferenceMutationAndOldAction", true)
        }
        compose.waitForIdle()
        val staleSelectionStored = fixture.preferences.model.get() != ModelDiscoverySettingsRaceFixture.UNSELECTED
        fixture.report.put("staleSelectionStored", staleSelectionStored)
            .put("staleSelectionEqualsOldModel", fixture.preferences.model.get() == "fixture-old-key")
            .put("expectedNegativeBoundary", "STALE_SELECTION")
        assertFalse("MODEL_DISCOVERY_STALE_SELECTION_ACCEPTED", staleSelectionStored)
        picker("fixture-old-key").assertDoesNotExist()

        fetch()
        awaitRequest(server, 1)
        server.release(1)
        choose("fixture-fresh-key")
        assertEquals("fixture-fresh-key", fixture.preferences.model.get())
        fixture.report.put("capturedWidgetActionRejectedBeforeRecomposition", true)
            .put("directWidgetSemanticActions", 1).put("sameMainTurnPreferenceMutationAndOldAction", true)
            .put("freshKeyQueryAndSelectionSucceeded", true).put("actualFetchTouchTaps", 2)
            .put("actualPickerTouchTaps", 1).put("passed", true)
    }

    @Test(timeout = 90_000)
    fun observedProviderRoundTripCannotReviveAnOldRequest() {
        val server = fixture.server(listOf("fixture-old-provider", "fixture-fresh-provider"))
        fixture.profile(base = server.base)
        startContent()
        fetch()
        awaitRequest(server, 0)
        compose.runOnIdle { fixture.preferences.provider.set("sakura") }
        awaitProvider("sakura")
        fixture.report.put("intermediateProviderObservedInActualUi", true)
        compose.runOnIdle { fixture.preferences.provider.set("custom") }
        awaitProvider("custom")
        fixture.report.put("originalProviderObservedAgainInActualUi", true)
        scrollToFetch()
        // B was observed in actual UI before returning to A. Raw external writes A->B->A within
        // one frame can be conflated by Preference.changes and are not claimed by this fixture.
        server.release(0)
        server.awaitResponseAttempt(0)
        fixture.report.put("oldResponseAttemptObserved", true)
        awaitSettledOrPicker("fixture-old-provider")
        assertNoStalePicker("fixture-old-provider")
        picker("fixture-old-provider").assertDoesNotExist()
        assertEquals(ModelDiscoverySettingsRaceFixture.UNSELECTED, fixture.preferences.model.get())

        fetch()
        awaitRequest(server, 1)
        server.release(1)
        choose("fixture-fresh-provider")
        assertEquals("fixture-fresh-provider", fixture.preferences.model.get())
        fixture.report.put("providerRoundTripObservedInRealUi", true)
            .put("oldRequestNotRevivedByEqualCurrentProvider", true).put("conflatedExternalAbaClaimed", false)
            .put("actualFetchTouchTaps", 2).put("actualPickerTouchTaps", 1).put("passed", true)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun startContent() {
        fixture.uiStarted = true
        compose.setContent {
            LaunchedEffect(Unit) {
                fixture.observeCompositionOwner(checkNotNull(currentCoroutineContext()[Job]?.parent))
                fixture.report.put("actualSettingsCompositionObserved", true)
                awaitCancellation()
            }
            CompositionLocalProvider(
                LocalContext provides fixture.context,
                LocalConfiguration provides fixture.configuration,
            ) {
                MaterialTheme {
                    Navigator(SettingsTranslationScreen) { SettingsTranslationScreen.Content() }
                }
            }
        }
    }

    private fun fetch() {
        val title = fixture.context.stringResource(MR.strings.pref_translation_fetch_models)
        scrollToFetch()
        compose.onNodeWithText(title).assertIsDisplayed().performTouchInput { click() }
        fixture.report.put("actualFetchTouchTaps", fixture.report.optInt("actualFetchTouchTaps", 0) + 1)
    }

    private fun scrollToFetch() {
        val title = fixture.context.stringResource(MR.strings.pref_translation_fetch_models)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(title))
    }

    private fun awaitRequest(server: ModelDiscoveryGateServer, index: Int) {
        server.awaitReceived(index)
        fixture.report.put(
            "actualLoopbackRequestsObserved",
            fixture.report.optInt("actualLoopbackRequestsObserved", 0) + 1,
        )
    }

    private fun choose(id: String) {
        awaitPicker(id)
        picker(id).assertIsDisplayed().performTouchInput { click() }
        fixture.report.put("actualPickerTouchTaps", fixture.report.optInt("actualPickerTouchTaps", 0) + 1)
        compose.waitUntil(5_000) { fixture.preferences.model.get() == id }
        picker(id).assertDoesNotExist()
    }

    private fun awaitPicker(id: String) {
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText(id) and hasAnyAncestor(isDialog())).fetchSemanticsNodes().isNotEmpty()
        }
        picker(id).assertIsDisplayed()
    }

    private fun awaitSettledOrPicker(id: String) {
        val idle = fixture.context.stringResource(MR.strings.pref_translation_fetch_models_summary)
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText(id) and hasAnyAncestor(isDialog())).fetchSemanticsNodes().isNotEmpty() ||
                compose.onAllNodesWithText(idle).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
    }

    private fun picker(id: String) = compose.onNode(hasText(id) and hasAnyAncestor(isDialog()))

    private fun assertNoStalePicker(id: String) {
        val stalePickerObserved = compose.onAllNodes(hasText(id) and hasAnyAncestor(isDialog()))
            .fetchSemanticsNodes().isNotEmpty()
        fixture.report.put("stalePickerObserved", stalePickerObserved)
            .put("expectedNegativeBoundary", "STALE_RESPONSE")
        assertFalse("MODEL_DISCOVERY_STALE_RESPONSE_ACCEPTED", stalePickerObserved)
    }

    private fun awaitProvider(id: String) {
        val title = fixture.context.stringResource(MR.strings.pref_translation_api_key)
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(title))
        val provider = fixture.context.stringResource(
            if (id ==
                "sakura"
            ) {
                MR.strings.pref_translation_provider_sakura
            } else {
                MR.strings.pref_translation_provider_custom
            },
        )
        val summary = fixture.context.stringResource(MR.strings.pref_translation_api_key_summary, provider)
        compose.waitUntil(10_000) { compose.onAllNodesWithText(summary).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(summary).assertIsDisplayed()
    }

    private inner class FixtureRule : TestRule {
        override fun apply(base: Statement, description: Description): Statement = object : Statement() {
            override fun evaluate() {
                val instrumentation = InstrumentationRegistry.getInstrumentation()
                check(instrumentation.targetContext.packageName == "app.yomitori.yakuyomi.audit") {
                    "ISOLATED_AUDIT_MODEL_DISCOVERY_UI_REQUIRED"
                }
                check(InstrumentationRegistry.getArguments().getString("modelDiscoverySettingsRaceAudit") == "true") {
                    "EXPLICIT_MODEL_DISCOVERY_SETTINGS_RACE_AUDIT_REQUIRED"
                }
                fixture = ModelDiscoverySettingsRaceFixture(instrumentation.targetContext, description.methodName)
                var failure: Throwable? = null
                try {
                    fixture.prepare()
                    base.evaluate()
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
}
