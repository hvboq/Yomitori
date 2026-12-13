package eu.kanade.tachiyomi.ui.reader

import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tachiyomi.domain.chapter.model.Chapter
import java.io.FileNotFoundException

class ReaderPageImageActionTest {
    @Test
    fun `a split page follows its source availability for file actions`() {
        val source = ReaderPage(0).apply { chapter = ReaderChapter(Chapter.create()) }
        val half = InsertPage(source)
        val state = ReaderViewModel.State()

        half.status shouldBe Page.State.Ready
        state.canReadPageForAction(half) shouldBe false
        source.status = Page.State.Ready
        state.canReadPageForAction(half) shouldBe true
        state.copy(manuallyTranslatingPages = setOf(source)).canReadPageForAction(half) shouldBe false
        state.copy(reRenderingPages = setOf(source)).canReadPageForAction(half) shouldBe false
    }

    @Test
    fun `active selected-page translation blocks file actions on that page and its split half only`() {
        val currentChapter = ReaderChapter(Chapter.create())
        val otherChapter = ReaderChapter(Chapter.create())
        val page0 = ReaderPage(0).apply {
            chapter = currentChapter
            status = Page.State.Ready
        }
        val page0Half = InsertPage(page0)
        val page1 = ReaderPage(1).apply {
            chapter = currentChapter
            status = Page.State.Ready
        }
        val otherPage0 = ReaderPage(0).apply {
            chapter = otherChapter
            status = Page.State.Ready
        }
        val state = ReaderViewModel.State(
            viewerChapters = eu.kanade.tachiyomi.ui.reader.model.ViewerChapters(currentChapter, null, null),
            onlinePageProgress = ReaderViewModel.LiveTranslateProgress(done = 0, total = 1, queued = false),
            onlinePageIndex = 0,
        )

        state.canReadPageForAction(page0) shouldBe false
        state.canReadPageForAction(page0Half) shouldBe false
        state.canReadPageForAction(page1) shouldBe true
        state.canReadPageForAction(otherPage0) shouldBe true
    }

    @Test
    fun `a missing comparison falls back for both halves but file actions keep their selected bytes`() {
        val page = ReaderPage(0, stream = { byteArrayOf(1).inputStream() }).apply {
            chapter = ReaderChapter(Chapter.create())
        }
        val half = InsertPage(page)
        half.showOriginalPreview { throw FileNotFoundException() }
        val export = checkNotNull(half.displayStream)
        assertThrows<FileNotFoundException> { export() }
        page.isOriginalPreview shouldBe true
        half.viewerStream!!().use { it.read() } shouldBe 1
        page.isOriginalPreview shouldBe false
        half.isOriginalPreview shouldBe false
        assertThrows<FileNotFoundException> { export() }
    }

    @Test
    fun `a late comparison failure preserves the newer selection and propagates a missing page`() {
        val page = ReaderPage(0, stream = { throw FileNotFoundException("page") })
        page.showOriginalPreview { throw FileNotFoundException("old original") }
        val pending = checkNotNull(page.viewerStream)
        page.showOriginalPreview { byteArrayOf(2).inputStream() }
        pending().use { it.read() } shouldBe 2
        page.isOriginalPreview shouldBe true

        page.showOriginalPreview { throw FileNotFoundException("original") }
        assertThrows<FileNotFoundException> { page.viewerStream!!() }.message shouldBe "page"
        page.isOriginalPreview shouldBe false
    }
}
