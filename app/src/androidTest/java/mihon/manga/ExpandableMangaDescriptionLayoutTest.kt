package mihon.manga

import android.content.Context
import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.presentation.manga.components.ExpandableMangaDescription
import mihon.translation.OnlineReaderSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.Locale

/**
 * Isolated Compose layout/semantics verification of [ExpandableMangaDescription] on the audit package.
 * Verifies collapsed and expanded metadata/description bounds stay strictly separated from the
 * expand/collapse chevron at both default (1.0f) and large (1.3f) font scales without shrinking
 * short descriptions on expansion.
 */
@RunWith(AndroidJUnit4::class)
class ExpandableMangaDescriptionLayoutTest {
    private val compose = createComposeRule()

    @get:Rule
    val rules: TestRule = RuleChain
        .outerRule(MangaReadingActionAccessibilityTest.OwnPrewarmGate())
        .around(compose)

    @Test
    fun collapsedHitomiMetadataNeverOverlapsExpandChevronAtFontScale10() {
        verifyHitomiMetadata(fontScale = 1.0f, widthDp = 406, locale = Locale.KOREAN)
    }

    @Test
    fun collapsedHitomiMetadataNeverOverlapsExpandChevronAtFontScale13() {
        verifyHitomiMetadata(fontScale = 1.3f, widthDp = 406, locale = Locale.KOREAN)
    }

    @Test
    fun collapsedHitomiMetadataNeverOverlapsExpandChevronAtNarrowPhoneFontScale13() {
        verifyHitomiMetadata(fontScale = 1.3f, widthDp = 360, locale = Locale.ENGLISH)
    }

    @Test
    fun shortDescriptionDoesNotShrinkOnExpandAndKeepsChevronSeparated() {
        verifyShortDescription(fontScale = 1.3f, widthDp = 406, locale = Locale.KOREAN)
    }

    @Test
    fun shortDescriptionDoesNotShrinkOnExpandAtFontScale10() {
        verifyShortDescription(fontScale = 1.0f, widthDp = 406, locale = Locale.KOREAN)
    }

    @Test
    fun descriptionWithNotesKeepsChevronSeparatedCollapsedAndExpandedAtFontScale13() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("Use the isolated audit package", AUDIT_PACKAGE, target.packageName)
        val uiPreferences = Injekt.get<UiPreferences>()
        OnlineReaderSettings(target).use { settings ->
            settings.set(uiPreferences.expandMangaSummary, false)
            settings.set(uiPreferences.imagesInDescription, false)

            val configuration = localizedConfig(target, widthDp = 406, locale = Locale.KOREAN)
            val localized = target.createConfigurationContext(configuration)
            val expandLabel = localized.stringResource(MR.strings.manga_info_expand)
            val collapseLabel = localized.stringResource(MR.strings.manga_info_collapse)
            val editNotesLabel = localized.stringResource(MR.strings.action_edit_notes)

            val notesText = "Neutral reader note line for layout verification"
            val descriptionText =
                "Neutral Gallery Title Line That Wraps Slightly\n" +
                    "Type: doujinshi\n" +
                    "Language: japanese\n" +
                    "Pages: 24\n" +
                    "Series: neutral anthology\n" +
                    "Group: neutral circle\n" +
                    "Uploaded: 2026-01-01"

            compose.setContent {
                val baseDensity = LocalDensity.current.density
                CompositionLocalProvider(
                    LocalContext provides localized,
                    LocalConfiguration provides configuration,
                    LocalDensity provides Density(density = baseDensity, fontScale = 1.3f),
                ) {
                    MaterialTheme {
                        Box(Modifier.requiredSize(width = 406.dp, height = 640.dp)) {
                            ExpandableMangaDescription(
                                description = descriptionText,
                                tagsProvider = { SAMPLE_TAGS },
                                notes = notesText,
                                onTagSearch = {},
                                onCopyTagToClipboard = {},
                                onEditNotes = {},
                            )
                        }
                    }
                }
            }
            compose.waitForIdle()

            val minSpacingPx = with(compose.density) { 3.5.dp.toPx() }
            val collapsedChevron = compose
                .onNodeWithContentDescription(expandLabel, useUnmergedTree = true)
                .assertIsDisplayed()
            val collapsedChevronBounds = collapsedChevron.fetchSemanticsNode().boundsInRoot
            val collapsedNotesBounds = compose
                .onNodeWithText(notesText, substring = true, useUnmergedTree = true)
                .fetchSemanticsNode()
                .boundsInRoot
            val collapsedDescBounds = compose
                .onNodeWithText("Type: doujinshi", substring = true, useUnmergedTree = true)
                .fetchSemanticsNode()
                .boundsInRoot

            assertTrue(
                "Collapsed notes must stay strictly above chevron: notes=$collapsedNotesBounds " +
                    "chevron=$collapsedChevronBounds",
                collapsedChevronBounds.top >= collapsedNotesBounds.bottom + minSpacingPx,
            )
            assertTrue(
                "Collapsed description must stay strictly above chevron: desc=$collapsedDescBounds " +
                    "chevron=$collapsedChevronBounds",
                collapsedChevronBounds.top >= collapsedDescBounds.bottom + minSpacingPx,
            )

            collapsedChevron.performClick()
            compose.waitForIdle()

            compose.onNodeWithText(editNotesLabel, useUnmergedTree = true).assertIsDisplayed()
            val expandedChevronBounds = compose
                .onNodeWithContentDescription(collapseLabel, useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
            val expandedDescBounds = compose
                .onNodeWithText("Uploaded: 2026-01-01", substring = true, useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot

            assertTrue(
                "Expanded description must stay strictly above chevron: desc=$expandedDescBounds " +
                    "chevron=$expandedChevronBounds",
                expandedChevronBounds.top >= expandedDescBounds.bottom + minSpacingPx,
            )
            assertTrue(
                "Expanded chevron must move below collapsed position: collapsed=$collapsedChevronBounds " +
                    "expanded=$expandedChevronBounds",
                expandedChevronBounds.top > collapsedChevronBounds.top,
            )
        }
    }

    private fun verifyHitomiMetadata(fontScale: Float, widthDp: Int, locale: Locale) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("Use the isolated audit package", AUDIT_PACKAGE, target.packageName)
        val uiPreferences = Injekt.get<UiPreferences>()
        OnlineReaderSettings(target).use { settings ->
            settings.set(uiPreferences.expandMangaSummary, false)
            settings.set(uiPreferences.imagesInDescription, false)

            val configuration = localizedConfig(target, widthDp = widthDp, locale = locale)
            val localized = target.createConfigurationContext(configuration)
            val expandLabel = localized.stringResource(MR.strings.manga_info_expand)
            val collapseLabel = localized.stringResource(MR.strings.manga_info_collapse)

            compose.setContent {
                val baseDensity = LocalDensity.current.density
                CompositionLocalProvider(
                    LocalContext provides localized,
                    LocalConfiguration provides configuration,
                    LocalDensity provides Density(density = baseDensity, fontScale = fontScale),
                ) {
                    MaterialTheme {
                        Box(Modifier.requiredSize(width = widthDp.dp, height = 640.dp)) {
                            ExpandableMangaDescription(
                                description = HITOMI_METADATA,
                                tagsProvider = { SAMPLE_TAGS },
                                notes = "",
                                onTagSearch = {},
                                onCopyTagToClipboard = {},
                                onEditNotes = {},
                            )
                        }
                    }
                }
            }
            compose.waitForIdle()

            val minSpacingPx = with(compose.density) { 3.5.dp.toPx() }
            val minChevronHeightPx = with(compose.density) { 23.dp.toPx() }

            val collapsedChevron = compose
                .onNodeWithContentDescription(expandLabel, useUnmergedTree = true)
                .assertIsDisplayed()
            val collapsedChevronBounds = collapsedChevron.fetchSemanticsNode().boundsInRoot
            val collapsedDescBounds = compose
                .onNodeWithText("Type: doujinshi", substring = true, useUnmergedTree = true)
                .fetchSemanticsNode()
                .boundsInRoot

            assertTrue(
                "Chevron height must remain intact: bounds=$collapsedChevronBounds min=$minChevronHeightPx",
                collapsedChevronBounds.height >= minChevronHeightPx,
            )
            assertTrue(
                "Collapsed metadata must not overlap expand chevron (fontScale=$fontScale, width=$widthDp): " +
                    "desc=$collapsedDescBounds chevron=$collapsedChevronBounds minSpacingPx=$minSpacingPx",
                collapsedChevronBounds.top >= collapsedDescBounds.bottom + minSpacingPx,
            )

            // Expand
            collapsedChevron.performClick()
            compose.waitForIdle()

            val expandedChevron = compose
                .onNodeWithContentDescription(collapseLabel, useUnmergedTree = true)
                .assertIsDisplayed()
            val expandedChevronBounds = expandedChevron.fetchSemanticsNode().boundsInRoot
            val expandedDescBounds = compose
                .onNodeWithText("Pages: 24", substring = true, useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot

            assertTrue(
                "Expanded metadata must stay strictly above chevron: desc=$expandedDescBounds " +
                    "chevron=$expandedChevronBounds",
                expandedChevronBounds.top >= expandedDescBounds.bottom + minSpacingPx,
            )
            assertTrue(
                "Expanding overflowing metadata must move chevron downward: collapsed=$collapsedChevronBounds " +
                    "expanded=$expandedChevronBounds",
                expandedChevronBounds.top > collapsedChevronBounds.top,
            )

            // Collapse back cleanly
            expandedChevron.performClick()
            compose.waitForIdle()
            compose.onNodeWithContentDescription(expandLabel, useUnmergedTree = true).assertIsDisplayed()
        }
    }

    private fun verifyShortDescription(fontScale: Float, widthDp: Int, locale: Locale) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("Use the isolated audit package", AUDIT_PACKAGE, target.packageName)
        val uiPreferences = Injekt.get<UiPreferences>()
        OnlineReaderSettings(target).use { settings ->
            settings.set(uiPreferences.expandMangaSummary, false)
            settings.set(uiPreferences.imagesInDescription, false)

            val configuration = localizedConfig(target, widthDp = widthDp, locale = locale)
            val localized = target.createConfigurationContext(configuration)
            val expandLabel = localized.stringResource(MR.strings.manga_info_expand)
            val collapseLabel = localized.stringResource(MR.strings.manga_info_collapse)
            val placeholderLabel = localized.stringResource(MR.strings.description_placeholder)

            compose.setContent {
                val baseDensity = LocalDensity.current.density
                CompositionLocalProvider(
                    LocalContext provides localized,
                    LocalConfiguration provides configuration,
                    LocalDensity provides Density(density = baseDensity, fontScale = fontScale),
                ) {
                    MaterialTheme {
                        Box(Modifier.requiredSize(width = widthDp.dp, height = 640.dp)) {
                            ExpandableMangaDescription(
                                description = null,
                                tagsProvider = { SAMPLE_TAGS },
                                notes = "",
                                onTagSearch = {},
                                onCopyTagToClipboard = {},
                                onEditNotes = {},
                            )
                        }
                    }
                }
            }
            compose.waitForIdle()

            val minSpacingPx = with(compose.density) { 3.5.dp.toPx() }
            val collapsedChevron = compose
                .onNodeWithContentDescription(expandLabel, useUnmergedTree = true)
                .assertIsDisplayed()
            val collapsedChevronBounds = collapsedChevron.fetchSemanticsNode().boundsInRoot
            val collapsedPlaceholderBounds = compose
                .onNodeWithText(placeholderLabel, useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot

            assertTrue(
                "Collapsed short placeholder must stay strictly above chevron: " +
                    "desc=$collapsedPlaceholderBounds chevron=$collapsedChevronBounds",
                collapsedChevronBounds.top >= collapsedPlaceholderBounds.bottom + minSpacingPx,
            )

            collapsedChevron.performClick()
            compose.waitForIdle()

            val expandedChevronBounds = compose
                .onNodeWithContentDescription(collapseLabel, useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot
            val expandedPlaceholderBounds = compose
                .onNodeWithText(placeholderLabel, useUnmergedTree = true)
                .assertIsDisplayed()
                .fetchSemanticsNode()
                .boundsInRoot

            assertTrue(
                "Expanded short placeholder must stay strictly above chevron: " +
                    "desc=$expandedPlaceholderBounds chevron=$expandedChevronBounds",
                expandedChevronBounds.top >= expandedPlaceholderBounds.bottom + minSpacingPx,
            )
            assertTrue(
                "Short description must not shrink on expand: collapsed=$collapsedChevronBounds " +
                    "expanded=$expandedChevronBounds",
                expandedChevronBounds.top >= collapsedChevronBounds.top - 1f,
            )
        }
    }

    private fun localizedConfig(
        context: Context,
        widthDp: Int,
        locale: Locale,
    ): Configuration = Configuration(context.resources.configuration).apply {
        setLocale(locale)
        screenWidthDp = widthDp
        screenHeightDp = 640
        smallestScreenWidthDp = widthDp
        orientation = Configuration.ORIENTATION_PORTRAIT
    }

    private companion object {
        const val AUDIT_PACKAGE = "app.yomitori.yakuyomi.audit"
        const val HITOMI_METADATA =
            "Neutral Gallery Title Line That Wraps Slightly\nType: doujinshi\nLanguage: japanese\nPages: 24"
        val SAMPLE_TAGS = listOf("tag-alpha", "tag-beta", "tag-gamma", "tag-delta")
    }
}
