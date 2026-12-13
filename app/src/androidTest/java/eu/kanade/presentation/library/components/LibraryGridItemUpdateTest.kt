package eu.kanade.presentation.library.components

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import eu.kanade.tachiyomi.ui.library.LibraryItem
import mihon.manga.MangaReadingActionAccessibilityTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.RunWith
import tachiyomi.domain.library.model.LibraryManga
import tachiyomi.domain.manga.model.Manga

@RunWith(AndroidJUnit4::class)
class LibraryGridItemUpdateTest {
    private val compose = createComposeRule()

    @get:Rule
    val rules: TestRule = RuleChain.outerRule(MangaReadingActionAccessibilityTest.OwnPrewarmGate()).around(compose)

    @Test
    fun compactGridUpdatesTitlesAndBadgesForTheSameId() = checkUpdates(compact = true)

    @Test
    fun comfortableGridUpdatesTitlesAndBadgesForTheSameId() = checkUpdates(compact = false)

    private fun checkUpdates(compact: Boolean) {
        val manga = Manga.create().copy(id = 23L, title = "Before")
        val library = LibraryManga(manga, emptyList(), 0, 0, 0, 0, 0, 0)
        var item by mutableStateOf(
            LibraryItem(library, 0, 0, false, "", "", LibraryItem.Badges(0, 0, false, "", 0)),
        )
        var manual by mutableStateOf(false)
        compose.setContent {
            if (compact) {
                LibraryCompactGrid(
                    listOf(item), true, 120, PaddingValues(0.dp), emptySet(), {}, {}, null, null, {},
                    reorderEnabled = manual,
                )
            } else {
                LibraryComfortableGrid(
                    listOf(item), 120, PaddingValues(0.dp), emptySet(), {}, {}, null, null, {},
                    reorderEnabled = manual,
                )
            }
        }
        for ((index, mode) in listOf(false, true).withIndex()) {
            compose.runOnIdle { manual = mode }
            compose.waitForIdle()
            val title = "Updated ${index + 1}"
            val count = 17 + index
            compose.runOnIdle {
                item = item.copy(
                    libraryManga = library.copy(manga = manga.copy(title = title)),
                    downloadCount = count,
                    badges = item.badges.copy(downloadCount = count),
                )
            }
            compose.onNodeWithText(title, useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithText(count.toString(), useUnmergedTree = true).assertIsDisplayed()
        }
    }
}
