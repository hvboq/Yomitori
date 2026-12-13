package eu.kanade.tachiyomi.data.translation

import eu.kanade.tachiyomi.data.translation.model.QueuePoolKey
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

class TranslationItemPauseTest {
    private val queued = TranslationItem(Manga.create().copy(id = 7), Chapter.create(), TranslationItem.Status.QUEUE)

    @Test
    fun chapterBookAndPoolCanEachPauseAQueuedItem() {
        assertFalse(queued.isQueuePaused(false, emptySet()))
        assertTrue(queued.copy(paused = true).isQueuePaused(false, emptySet()))
        assertTrue(queued.isQueuePaused(false, setOf(queued.poolKey)))
        assertTrue(queued.isQueuePaused(true, emptySet()))
    }

    @Test
    fun bookPauseAppliesToTranslationAndRerenderButKeepsNightAndOtherBooksIndependent() {
        val holds = setOf(queued.poolKey)
        assertTrue(queued.copy(kind = TranslationItem.Kind.RERENDER).isQueuePaused(false, holds))
        assertFalse(queued.copy(kind = TranslationItem.Kind.NIGHT).isQueuePaused(false, holds))
        assertFalse(queued.isQueuePaused(false, setOf(QueuePoolKey(8, false))))
    }

    @Test
    fun runningAndFailedItemsKeepTheirStatusWhenAHoldExists() {
        for (status in listOf(TranslationItem.Status.TRANSLATING, TranslationItem.Status.ERROR)) {
            assertFalse(queued.copy(status = status, paused = true).isQueuePaused(true, setOf(queued.poolKey)))
        }
    }
}
