package eu.kanade.tachiyomi.ui.manga

import eu.kanade.tachiyomi.data.download.model.Download
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter

class MangaChapterSelectionFilterTest {

    private fun item(
        id: Long,
        read: Boolean = false,
        selected: Boolean = false,
    ) = ChapterList.Item(
        chapter = Chapter.create().copy(
            id = id,
            mangaId = 1L,
            read = read,
            chapterNumber = id.toDouble(),
        ),
        downloadState = Download.State.NOT_DOWNLOADED,
        downloadProgress = 0,
        selected = selected,
    )

    private fun unreadOnly(items: List<ChapterList.Item>): List<ChapterList.Item> =
        items.filter { !it.chapter.read }

    @Test
    fun `toggleSelection preserves hidden chapters and selects only visible item`() {
        val all = listOf(
            item(1L, read = false),
            item(2L, read = true),
            item(3L, read = false),
            item(4L, read = true),
            item(5L, read = false),
        )
        val visible = unreadOnly(all)

        val result = toggleChapterSelection(
            allChapters = all,
            visibleChapters = visible,
            selectedChapterIds = emptySet(),
            firstSelectedPosition = -1,
            lastSelectedPosition = -1,
            item = visible[1],
            selected = true,
            fromLongPress = true,
        )

        result.chapters.map { it.id } shouldBe listOf(1L, 2L, 3L, 4L, 5L)
        result.chapters.filter { it.selected }.map { it.id } shouldBe listOf(3L)
        result.selectedChapterIds shouldBe setOf(3L)
        result.firstSelectedPosition shouldBe 1
        result.lastSelectedPosition shouldBe 1
    }

    @Test
    fun `toggleSelection range with long press selects visible span without dropping or selecting hidden chapters`() {
        val initial = listOf(
            item(1L, read = false),
            item(2L, read = true),
            item(3L, read = false),
            item(4L, read = true),
            item(5L, read = false),
            item(6L, read = true),
            item(7L, read = false),
        )

        // First long-press selects visible index 0 (chapter 1)
        val visible0 = unreadOnly(initial)
        val step1 = toggleChapterSelection(
            allChapters = initial,
            visibleChapters = visible0,
            selectedChapterIds = emptySet(),
            firstSelectedPosition = -1,
            lastSelectedPosition = -1,
            item = visible0[0],
            selected = true,
            fromLongPress = true,
        )
        step1.selectedChapterIds shouldBe setOf(1L)
        step1.firstSelectedPosition shouldBe 0
        step1.lastSelectedPosition shouldBe 0

        // Second long-press on visible index 2 (chapter 5) selects visible 0..2 (chapters 1, 3, 5)
        val visible1 = unreadOnly(step1.chapters)
        val step2 = toggleChapterSelection(
            allChapters = step1.chapters,
            visibleChapters = visible1,
            selectedChapterIds = step1.selectedChapterIds,
            firstSelectedPosition = step1.firstSelectedPosition,
            lastSelectedPosition = step1.lastSelectedPosition,
            item = visible1[2],
            selected = true,
            fromLongPress = true,
        )

        step2.chapters.map { it.id } shouldBe listOf(1L, 2L, 3L, 4L, 5L, 6L, 7L)
        step2.chapters.filter { it.selected }.map { it.id } shouldBe listOf(1L, 3L, 5L)
        step2.selectedChapterIds shouldBe setOf(1L, 3L, 5L)
        step2.firstSelectedPosition shouldBe 0
        step2.lastSelectedPosition shouldBe 2

        // Deselect visible index 0 (chapter 1) via tap; hidden chapters still remain intact
        val visible2 = unreadOnly(step2.chapters)
        val step3 = toggleChapterSelection(
            allChapters = step2.chapters,
            visibleChapters = visible2,
            selectedChapterIds = step2.selectedChapterIds,
            firstSelectedPosition = step2.firstSelectedPosition,
            lastSelectedPosition = step2.lastSelectedPosition,
            item = visible2[0],
            selected = false,
            fromLongPress = false,
        )

        step3.chapters.map { it.id } shouldBe listOf(1L, 2L, 3L, 4L, 5L, 6L, 7L)
        step3.chapters.filter { it.selected }.map { it.id } shouldBe listOf(3L, 5L)
        step3.selectedChapterIds shouldBe setOf(3L, 5L)
        step3.firstSelectedPosition shouldBe 1
        step3.lastSelectedPosition shouldBe 2

        // Backward long-press on visible index 0 (chapter 1) expands range downward
        val visible3 = unreadOnly(step3.chapters)
        val step4 = toggleChapterSelection(
            allChapters = step3.chapters,
            visibleChapters = visible3,
            selectedChapterIds = step3.selectedChapterIds,
            firstSelectedPosition = step3.firstSelectedPosition,
            lastSelectedPosition = step3.lastSelectedPosition,
            item = visible3[0],
            selected = true,
            fromLongPress = true,
        )

        step4.chapters.map { it.id } shouldBe listOf(1L, 2L, 3L, 4L, 5L, 6L, 7L)
        step4.chapters.filter { it.selected }.map { it.id } shouldBe listOf(1L, 3L, 5L)
        step4.firstSelectedPosition shouldBe 0
        step4.lastSelectedPosition shouldBe 2
    }

    @Test
    fun `toggleSelection deselecting only selected item resets both positions`() {
        val all = listOf(
            item(1L, read = true),
            item(2L, read = false, selected = true),
            item(3L, read = false),
        )
        val visible = unreadOnly(all)

        val result = toggleChapterSelection(
            allChapters = all,
            visibleChapters = visible,
            selectedChapterIds = setOf(2L),
            firstSelectedPosition = 0,
            lastSelectedPosition = 0,
            item = visible[0],
            selected = false,
            fromLongPress = false,
        )

        result.chapters.map { it.id } shouldBe listOf(1L, 2L, 3L)
        result.selectedChapterIds shouldBe emptySet()
        result.firstSelectedPosition shouldBe -1
        result.lastSelectedPosition shouldBe -1
    }

    @Test
    fun `toggleSelection long press after reset positions does not select unrelated range`() {
        val all = listOf(
            item(1L, read = false, selected = true),
            item(2L, read = true),
            item(3L, read = false),
            item(4L, read = false),
        )
        val visible = unreadOnly(all)

        val result = toggleChapterSelection(
            allChapters = all,
            visibleChapters = visible,
            selectedChapterIds = setOf(1L),
            firstSelectedPosition = -1,
            lastSelectedPosition = -1,
            item = visible[2],
            selected = true,
            fromLongPress = true,
        )

        result.chapters.map { it.id } shouldBe listOf(1L, 2L, 3L, 4L)
        result.selectedChapterIds shouldBe setOf(1L, 4L)
        result.firstSelectedPosition shouldBe 2
        result.lastSelectedPosition shouldBe 2
    }

    @Test
    fun `toggleAllSelection selects only visible chapters and false clears all while preserving hidden chapters`() {
        val all = listOf(
            item(1L, read = false),
            item(2L, read = true),
            item(3L, read = false),
            item(4L, read = true),
        )
        val visible = unreadOnly(all)

        val selectedAll = toggleAllChapterSelection(
            allChapters = all,
            visibleChapters = visible,
            selectedChapterIds = emptySet(),
            selected = true,
        )

        selectedAll.chapters.map { it.id } shouldBe listOf(1L, 2L, 3L, 4L)
        selectedAll.chapters.filter { it.selected }.map { it.id } shouldBe listOf(1L, 3L)
        selectedAll.selectedChapterIds shouldBe setOf(1L, 3L)
        selectedAll.firstSelectedPosition shouldBe -1
        selectedAll.lastSelectedPosition shouldBe -1

        // Even if a hidden chapter ID were present, toggleAllSelection(false) clears everything
        val cleared = toggleAllChapterSelection(
            allChapters = selectedAll.chapters.map { if (it.id == 2L) it.copy(selected = true) else it },
            visibleChapters = unreadOnly(selectedAll.chapters),
            selectedChapterIds = selectedAll.selectedChapterIds + 2L,
            selected = false,
        )

        cleared.chapters.map { it.id } shouldBe listOf(1L, 2L, 3L, 4L)
        cleared.chapters.none { it.selected } shouldBe true
        cleared.selectedChapterIds shouldBe emptySet()
        cleared.firstSelectedPosition shouldBe -1
        cleared.lastSelectedPosition shouldBe -1
    }

    @Test
    fun `invertSelection inverts only visible chapters and leaves hidden chapters intact`() {
        val all = listOf(
            item(1L, read = false, selected = true),
            item(2L, read = true, selected = false),
            item(3L, read = false, selected = false),
            item(4L, read = true, selected = true),
            item(5L, read = false, selected = true),
        )
        val visible = unreadOnly(all)

        val inverted = invertChapterSelection(
            allChapters = all,
            visibleChapters = visible,
            selectedChapterIds = setOf(1L, 4L, 5L),
        )

        inverted.chapters.map { it.id } shouldBe listOf(1L, 2L, 3L, 4L, 5L)
        // Visible: 1 (was selected -> unselected), 3 (was unselected -> selected), 5 (was selected -> unselected)
        // Hidden: 2 (stays unselected), 4 (stays selected)
        inverted.selectedChapterIds shouldBe setOf(3L, 4L)
        inverted.chapters.filter { it.selected }.map { it.id } shouldBe listOf(3L, 4L)
        inverted.firstSelectedPosition shouldBe -1
        inverted.lastSelectedPosition shouldBe -1
    }
}
