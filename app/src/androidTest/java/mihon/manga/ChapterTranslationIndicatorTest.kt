package mihon.manga

import android.content.res.Configuration
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.presentation.manga.components.ChapterTranslationIndicator
import eu.kanade.presentation.manga.components.ChapterTranslationState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class ChapterTranslationIndicatorTest {
    private val compose = createComposeRule()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(MangaReadingActionAccessibilityTest.OwnPrewarmGate()).around(compose)
    private var state by mutableStateOf(ChapterTranslationState.HIDDEN)
    private var progress by mutableIntStateOf(0)
    private var enabled by mutableStateOf(true)
    private var clicks = 0
    private val progressNode = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)

    private fun render(initial: ChapterTranslationState) {
        state = initial
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val config = Configuration(context.resources.configuration).apply { setLocale(Locale.KOREAN) }
        val korean = context.createConfigurationContext(config)
        compose.setContent {
            CompositionLocalProvider(LocalConfiguration provides config, LocalContext provides korean) {
                MaterialTheme {
                    ChapterTranslationIndicator(enabled, { state }, { progress }, { clicks++ })
                }
            }
        }
    }

    @Test
    fun hiddenExposesNoActionOrIndicator() {
        render(ChapterTranslationState.HIDDEN)
        compose.onAllNodes(hasClickAction()).assertCountEquals(0)
        compose.onAllNodes(progressNode).assertCountEquals(0)
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription)).assertCountEquals(0)
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.StateDescription)).assertCountEquals(0)
    }

    @Test
    fun clickableStatesExposeUniqueLocalizedStateDescriptionsAndRespectEnabled() {
        render(ChapterTranslationState.NONE)
        val states = listOf(
            ChapterTranslationState.NONE to "번역 안 됨",
            ChapterTranslationState.TRANSLATED to "번역됨",
            ChapterTranslationState.QUEUED to "대기 중",
            ChapterTranslationState.ERROR to "실패",
        )
        for ((index, item) in states.withIndex()) {
            val (target, description) = item
            compose.runOnIdle { state = target }
            val button = compose.onNodeWithContentDescription("번역").assertIsDisplayed().assertHasClickAction()
            val semantics = button.fetchSemanticsNode().config
            assertEquals(Role.Button, semantics[SemanticsProperties.Role])
            assertEquals(description, semantics[SemanticsProperties.StateDescription])
            compose.onAllNodes(progressNode).assertCountEquals(0)
            button.assertIsEnabled().performClick()
            compose.runOnIdle { enabled = false }
            button.assertIsNotEnabled().performClick()
            assertEquals(description, button.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
            compose.runOnIdle {
                assertEquals(index + 1, clicks)
                enabled = true
            }
        }
    }

    @Test
    fun translatingExposesNativeProgressAndNoClick() {
        render(ChapterTranslationState.TRANSLATING)
        compose.onAllNodes(hasClickAction()).assertCountEquals(0)
        val spinner = compose.onNode(progressNode, useUnmergedTree = true).assertIsDisplayed().assertHasNoClickAction()
        fun range(): ProgressBarRangeInfo {
            val config = spinner.fetchSemanticsNode().config
            assertEquals(listOf("번역 중"), config[SemanticsProperties.ContentDescription])
            return config[SemanticsProperties.ProgressBarRangeInfo]
        }
        assertEquals(ProgressBarRangeInfo.Indeterminate, range())
        compose.runOnIdle { progress = 40 }
        compose.mainClock.advanceTimeBy(1_000)
        val determinate = range()
        assertEquals(0f..1f, determinate.range)
        assertEquals(0.4f, determinate.current, 0.01f)
        spinner.assertHasNoClickAction()
    }
}
