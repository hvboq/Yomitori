package eu.kanade.tachiyomi.ui.reader

import android.net.Uri
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import eu.kanade.tachiyomi.ui.reader.loader.OnlineTranslatedPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

class ReaderFailureBannerPolicyTest {

    private val manga = Manga.create().copy(id = 1L)

    private class FakePageLoader : PageLoader() {
        override var isLocal: Boolean = true
        override suspend fun getPages(): List<ReaderPage> = emptyList()
    }

    private fun chapterWithPages(chapterId: Long): Triple<ReaderChapter, FakePageLoader, List<ReaderPage>> {
        val domainChapter = Chapter.create().copy(id = chapterId, mangaId = manga.id)
        val readerChapter = ReaderChapter(domainChapter)
        val loader = FakePageLoader()
        readerChapter.pageLoader = loader
        val page0 = ReaderPage(0).apply { chapter = readerChapter }
        val page1 = ReaderPage(1).apply { chapter = readerChapter }
        return Triple(readerChapter, loader, listOf(page0, page1))
    }

    private fun queueItem(
        chapterId: Long,
        kind: TranslationItem.Kind,
        status: TranslationItem.Status,
        failureCode: TranslationFailureCode? = null,
        failureHttpCode: Int? = null,
    ) = TranslationItem(
        manga = manga,
        chapter = Chapter.create().copy(id = chapterId, mangaId = manga.id),
        status = status,
        kind = kind,
        failureCode = failureCode,
        failureHttpCode = failureHttpCode,
    )

    @Test
    fun `pageFailureBanner does not leak across page navigation or recycled loader`() {
        val (readerChapter, loader1, pages) = chapterWithPages(10L)
        val (page0, _) = pages
        val page0Half = InsertPage(page0)
        val banner = ReaderViewModel.ReaderFailureBanner(
            failureCode = TranslationFailureCode.SERVER_TIMEOUT,
            retryTarget = ReaderViewModel.RetryTarget.SinglePageTranslate(page0, loader1),
        )
        val splitBanner = ReaderViewModel.ReaderFailureBanner(
            failureCode = TranslationFailureCode.SERVER_TIMEOUT,
            retryTarget = ReaderViewModel.RetryTarget.SinglePageTranslate(page0Half, loader1),
        )

        // Visible on page 1 (index 0) while loader1 is active.
        ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 1,
            queue = emptyList(),
            pageBanner = banner,
            dismissed = emptySet(),
            masterEnabled = true,
            nightEnabled = true,
        ) shouldBe banner
        ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 1,
            queue = emptyList(),
            pageBanner = splitBanner,
            dismissed = emptySet(),
            masterEnabled = true,
            nightEnabled = true,
        ) shouldBe splitBanner

        // Navigating to page 2 hides page 1's banner.
        ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 2,
            queue = emptyList(),
            pageBanner = banner,
            dismissed = emptySet(),
            masterEnabled = true,
            nightEnabled = true,
        ) shouldBe null

        // Simulating reloadCurrentChapterPreservingPage: resetLoader recycles loader1 and swaps in loader2.
        readerChapter.resetLoader()
        loader1.isRecycled shouldBe true
        ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 1,
            queue = emptyList(),
            pageBanner = banner,
            dismissed = emptySet(),
            masterEnabled = true,
            nightEnabled = true,
        ) shouldBe null

        val loader2 = FakePageLoader()
        readerChapter.pageLoader = loader2
        ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 1,
            queue = emptyList(),
            pageBanner = banner,
            dismissed = emptySet(),
            masterEnabled = true,
            nightEnabled = true,
        ) shouldBe null
    }

    @Test
    fun `online Stage FINISHED clears pageFailureBanner even when retryVersion is zero`() {
        ReaderFailureBannerPolicy.shouldClearPageBannerOnOnlineProgress(
            OnlineTranslatedPageLoader.Stage.FINISHED,
            PageTranslator.SinglePageResult.TRANSLATED,
        ) shouldBe true
        ReaderFailureBannerPolicy.shouldClearPageBannerOnOnlineProgress(
            OnlineTranslatedPageLoader.Stage.FINISHED,
            PageTranslator.SinglePageResult.PARTIAL,
        ) shouldBe true
        ReaderFailureBannerPolicy.shouldClearPageBannerOnOnlineProgress(
            OnlineTranslatedPageLoader.Stage.FINISHED,
            PageTranslator.SinglePageResult.SKIPPED,
        ) shouldBe true

        ReaderFailureBannerPolicy.shouldClearPageBannerOnOnlineProgress(
            OnlineTranslatedPageLoader.Stage.FAILED,
            PageTranslator.SinglePageResult.NOT_TRANSLATED,
        ) shouldBe false
        ReaderFailureBannerPolicy.shouldClearPageBannerOnOnlineProgress(
            OnlineTranslatedPageLoader.Stage.TRANSLATING,
            null,
        ) shouldBe false
        ReaderFailureBannerPolicy.shouldClearPageBannerOnOnlineProgress(
            OnlineTranslatedPageLoader.Stage.FINISHED,
            PageTranslator.SinglePageResult.NO_ORIGINAL,
        ) shouldBe false
    }

    @Test
    fun `slow background reRender failure on Page 1 after navigating to Page 2 does not corrupt Page 2`() {
        val (readerChapter, loader1, pages) = chapterWithPages(10L)
        val (page0, page1) = pages
        val fakeUri = mockk<Uri>(relaxed = true)

        val page2Banner = ReaderViewModel.ReaderFailureBanner(
            failureCode = TranslationFailureCode.SERVER_HTTP,
            failureHttpCode = 502,
            retryTarget = ReaderViewModel.RetryTarget.SinglePageReRender(
                method = "auto_whole",
                page = page1,
                loader = loader1,
                uri = fakeUri,
            ),
        )

        // User is now on Page 2 (currentPage = 2) with Page 2's banner active.
        var activePageBanner: ReaderViewModel.ReaderFailureBanner? = page2Banner
        val slowPage1Banner = ReaderViewModel.ReaderFailureBanner(
            failureCode = TranslationFailureCode.STORAGE,
            retryTarget = ReaderViewModel.RetryTarget.SinglePageReRender(
                method = "boxfill",
                page = page0,
                loader = loader1,
                uri = fakeUri,
            ),
        )

        // Guard rejects slow Page 1 failure when currentPage is 2.
        if (
            ReaderFailureBannerPolicy.shouldPublishPageBanner(
                page = page0,
                loader = loader1,
                currentChapterId = 10L,
                currentPage = 2,
                masterEnabled = true,
            )
        ) {
            activePageBanner = slowPage1Banner
        }
        activePageBanner shouldBe page2Banner

        // Guard also rejects slow failure after reload recycles loader1 even if user stayed on Page 1.
        readerChapter.resetLoader()
        ReaderFailureBannerPolicy.shouldPublishPageBanner(
            page = page0,
            loader = loader1,
            currentChapterId = 10L,
            currentPage = 1,
            masterEnabled = true,
        ) shouldBe false
    }

    @Test
    fun `failureBanner hides disabled master and night pools`() {
        val (_, loader1, pages) = chapterWithPages(10L)
        val (page0, _) = pages
        val pageBanner = ReaderViewModel.ReaderFailureBanner(
            failureCode = TranslationFailureCode.SERVER_TIMEOUT,
            retryTarget = ReaderViewModel.RetryTarget.SinglePageTranslate(page0, loader1),
        )
        val translateErr = queueItem(
            chapterId = 10L,
            kind = TranslationItem.Kind.TRANSLATE,
            status = TranslationItem.Status.ERROR,
            failureCode = TranslationFailureCode.SERVER_CONNECTION,
        )
        val nightErr = queueItem(
            chapterId = 10L,
            kind = TranslationItem.Kind.NIGHT,
            status = TranslationItem.Status.ERROR,
            failureCode = TranslationFailureCode.STORAGE,
        )

        // Master OFF hides single-page banner and TRANSLATE error, falling through to NIGHT error when night is ON.
        val resolvedMasterOff = ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 1,
            queue = listOf(translateErr, nightErr),
            pageBanner = pageBanner,
            dismissed = emptySet(),
            masterEnabled = false,
            nightEnabled = true,
        )
        resolvedMasterOff shouldBe ReaderViewModel.ReaderFailureBanner(
            failureCode = TranslationFailureCode.STORAGE,
            retryTarget = ReaderViewModel.RetryTarget.ChapterQueue(10L, TranslationItem.Kind.NIGHT),
        )

        // Night OFF hides NIGHT error while keeping TRANSLATE error visible.
        val resolvedNightOff = ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 1,
            queue = listOf(nightErr, translateErr),
            pageBanner = null,
            dismissed = emptySet(),
            masterEnabled = true,
            nightEnabled = false,
        )
        resolvedNightOff shouldBe ReaderViewModel.ReaderFailureBanner(
            failureCode = TranslationFailureCode.SERVER_CONNECTION,
            retryTarget = ReaderViewModel.RetryTarget.ChapterQueue(10L, TranslationItem.Kind.TRANSLATE),
        )

        // Both OFF hides everything.
        ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 1,
            queue = listOf(translateErr, nightErr),
            pageBanner = pageBanner,
            dismissed = emptySet(),
            masterEnabled = false,
            nightEnabled = false,
        ) shouldBe null
    }

    @Test
    fun `dismissing TRANSLATE reveals coexisting NIGHT error and external retry re-surfaces banner on re-failure`() {
        val translateErr = queueItem(
            chapterId = 10L,
            kind = TranslationItem.Kind.TRANSLATE,
            status = TranslationItem.Status.ERROR,
            failureCode = TranslationFailureCode.SERVER_HTTP,
            failureHttpCode = 500,
        )
        val nightErr = queueItem(
            chapterId = 10L,
            kind = TranslationItem.Kind.NIGHT,
            status = TranslationItem.Status.ERROR,
            failureCode = null,
        )
        val queueBothErrored = listOf(translateErr, nightErr)

        // First banner is TRANSLATE.
        val first = ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 1,
            queue = queueBothErrored,
            pageBanner = null,
            dismissed = emptySet(),
            masterEnabled = true,
            nightEnabled = true,
        )
        first shouldBe ReaderViewModel.ReaderFailureBanner(
            failureCode = TranslationFailureCode.SERVER_HTTP,
            failureHttpCode = 500,
            retryTarget = ReaderViewModel.RetryTarget.ChapterQueue(10L, TranslationItem.Kind.TRANSLATE),
        )

        // Dismissing TRANSLATE immediately reveals coexisting NIGHT error.
        val dismissedTranslate = setOf(ReaderFailureBannerPolicy.queueErrorKey(translateErr))
        val second = ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 1,
            queue = queueBothErrored,
            pageBanner = null,
            dismissed = dismissedTranslate,
            masterEnabled = true,
            nightEnabled = true,
        )
        second shouldBe ReaderViewModel.ReaderFailureBanner(
            failureCode = TranslationFailureCode.UNKNOWN,
            retryTarget = ReaderViewModel.RetryTarget.ChapterQueue(10L, TranslationItem.Kind.NIGHT),
        )

        // Dismissing NIGHT (even with null raw failureCode normalized to UNKNOWN) hides both.
        val dismissedBoth = dismissedTranslate + ReaderFailureBannerPolicy.queueErrorKey(
            chapterId = 10L,
            kind = TranslationItem.Kind.NIGHT,
            failureCode = second?.failureCode,
        )
        ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 1,
            queue = queueBothErrored,
            pageBanner = null,
            dismissed = dismissedBoth,
            masterEnabled = true,
            nightEnabled = true,
        ) shouldBe null

        // External retry moves TRANSLATE ERROR -> QUEUE: pruning removes TRANSLATE from dismissed, keeping NIGHT.
        val queueRetryingTranslate = listOf(
            queueItem(10L, TranslationItem.Kind.TRANSLATE, TranslationItem.Status.QUEUE),
            nightErr,
        )
        val prunedAfterRetry = ReaderFailureBannerPolicy.pruneDismissedQueueErrors(
            dismissedBoth,
            queueRetryingTranslate,
        )
        prunedAfterRetry shouldBe setOf(ReaderFailureBannerPolicy.queueErrorKey(nightErr))

        // TRANSLATE fails again with the exact same code -> banner re-surfaces while NIGHT stays dismissed.
        val reSurfaced = ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 1,
            queue = queueBothErrored,
            pageBanner = null,
            dismissed = prunedAfterRetry,
            masterEnabled = true,
            nightEnabled = true,
        )
        reSurfaced shouldBe ReaderViewModel.ReaderFailureBanner(
            failureCode = TranslationFailureCode.SERVER_HTTP,
            failureHttpCode = 500,
            retryTarget = ReaderViewModel.RetryTarget.ChapterQueue(10L, TranslationItem.Kind.TRANSLATE),
        )
    }

    @Test
    fun `ocrPendingQueueErrorIsSuppressedOnConfirmedCompletedPageAndShownOnPendingPage`() {
        val ocrPending = queueItem(
            chapterId = 10L,
            kind = TranslationItem.Kind.TRANSLATE,
            status = TranslationItem.Status.ERROR,
            failureCode = TranslationFailureCode.OCR_PENDING,
        )
        val completedIndices = setOf(0, 1, 2, 3, 4)

        for (pageNumber in 1..5) {
            ReaderFailureBannerPolicy.resolveBanner(
                currentChapterId = 10L,
                currentPage = pageNumber,
                queue = listOf(ocrPending),
                pageBanner = null,
                dismissed = emptySet(),
                masterEnabled = true,
                nightEnabled = true,
                ocrPendingCompletedPageIndices = completedIndices,
            ) shouldBe null
        }

        ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 6,
            queue = listOf(ocrPending),
            pageBanner = null,
            dismissed = emptySet(),
            masterEnabled = true,
            nightEnabled = true,
            ocrPendingCompletedPageIndices = completedIndices,
        ) shouldBe ReaderViewModel.ReaderFailureBanner(
            failureCode = TranslationFailureCode.OCR_PENDING,
            retryTarget = ReaderViewModel.RetryTarget.ChapterQueue(10L, TranslationItem.Kind.TRANSLATE),
        )
    }

    @Test
    fun `ocrPendingQueueErrorIsFailSafeVisibleWhenLookupUnavailable`() {
        val ocrPending = queueItem(
            chapterId = 10L,
            kind = TranslationItem.Kind.TRANSLATE,
            status = TranslationItem.Status.ERROR,
            failureCode = TranslationFailureCode.OCR_PENDING,
        )

        ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 1,
            queue = listOf(ocrPending),
            pageBanner = null,
            dismissed = emptySet(),
            masterEnabled = true,
            nightEnabled = true,
            ocrPendingCompletedPageIndices = null,
        ) shouldBe ReaderViewModel.ReaderFailureBanner(
            failureCode = TranslationFailureCode.OCR_PENDING,
            retryTarget = ReaderViewModel.RetryTarget.ChapterQueue(10L, TranslationItem.Kind.TRANSLATE),
        )
    }

    @Test
    fun `ocrPendingQueueErrorRespectsDoublePageSpreadVisibleIndices`() {
        val ocrPending = queueItem(
            chapterId = 10L,
            kind = TranslationItem.Kind.TRANSLATE,
            status = TranslationItem.Status.ERROR,
            failureCode = TranslationFailureCode.OCR_PENDING,
        )
        val completedIndices = setOf(0, 1, 2, 3, 4)

        // Both visible pages confirmed complete -> suppressed.
        ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 3,
            queue = listOf(ocrPending),
            pageBanner = null,
            dismissed = emptySet(),
            masterEnabled = true,
            nightEnabled = true,
            ocrPendingCompletedPageIndices = completedIndices,
            visiblePageIndices = setOf(2, 3),
        ) shouldBe null

        // Spread containing completed page 5 (index 4) and pending page 6 (index 5) -> visible.
        ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 5,
            queue = listOf(ocrPending),
            pageBanner = null,
            dismissed = emptySet(),
            masterEnabled = true,
            nightEnabled = true,
            ocrPendingCompletedPageIndices = completedIndices,
            visiblePageIndices = setOf(4, 5),
        ) shouldBe ReaderViewModel.ReaderFailureBanner(
            failureCode = TranslationFailureCode.OCR_PENDING,
            retryTarget = ReaderViewModel.RetryTarget.ChapterQueue(10L, TranslationItem.Kind.TRANSLATE),
        )
    }

    @Test
    fun `suppressedOcrPendingRevealsCoexistingNightQueueError`() {
        val ocrPending = queueItem(
            chapterId = 10L,
            kind = TranslationItem.Kind.TRANSLATE,
            status = TranslationItem.Status.ERROR,
            failureCode = TranslationFailureCode.OCR_PENDING,
        )
        val nightErr = queueItem(
            chapterId = 10L,
            kind = TranslationItem.Kind.NIGHT,
            status = TranslationItem.Status.ERROR,
            failureCode = TranslationFailureCode.STORAGE,
        )
        val queue = listOf(ocrPending, nightErr)
        val completedIndices = setOf(0, 1, 2, 3, 4)

        // Completed page 1 suppresses OCR_PENDING and surfaces coexisting NIGHT error.
        ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 1,
            queue = queue,
            pageBanner = null,
            dismissed = emptySet(),
            masterEnabled = true,
            nightEnabled = true,
            ocrPendingCompletedPageIndices = completedIndices,
        ) shouldBe ReaderViewModel.ReaderFailureBanner(
            failureCode = TranslationFailureCode.STORAGE,
            retryTarget = ReaderViewModel.RetryTarget.ChapterQueue(10L, TranslationItem.Kind.NIGHT),
        )

        // Pending page 6 resolves to TRANSLATE OCR_PENDING first.
        ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 6,
            queue = queue,
            pageBanner = null,
            dismissed = emptySet(),
            masterEnabled = true,
            nightEnabled = true,
            ocrPendingCompletedPageIndices = completedIndices,
        ) shouldBe ReaderViewModel.ReaderFailureBanner(
            failureCode = TranslationFailureCode.OCR_PENDING,
            retryTarget = ReaderViewModel.RetryTarget.ChapterQueue(10L, TranslationItem.Kind.TRANSLATE),
        )
    }

    @Test
    fun `nonOcrPendingQueueErrorsAreNeverSuppressedOnCompletedPages`() {
        val completedIndices = setOf(0)
        val nonSuppressedCases = listOf(
            TranslationItem.Kind.TRANSLATE to TranslationFailureCode.SERVER_AUTH,
            TranslationItem.Kind.TRANSLATE to TranslationFailureCode.SERVER_TIMEOUT,
            TranslationItem.Kind.TRANSLATE to TranslationFailureCode.STORAGE,
            TranslationItem.Kind.TRANSLATE to TranslationFailureCode.MULTIPLE,
            TranslationItem.Kind.TRANSLATE to TranslationFailureCode.UNKNOWN,
            TranslationItem.Kind.RERENDER to TranslationFailureCode.OCR_PENDING,
            TranslationItem.Kind.NIGHT to TranslationFailureCode.OCR_PENDING,
        )
        for ((kind, code) in nonSuppressedCases) {
            val item = queueItem(
                chapterId = 10L,
                kind = kind,
                status = TranslationItem.Status.ERROR,
                failureCode = code,
            )
            ReaderFailureBannerPolicy.resolveBanner(
                currentChapterId = 10L,
                currentPage = 1,
                queue = listOf(item),
                pageBanner = null,
                dismissed = emptySet(),
                masterEnabled = true,
                nightEnabled = true,
                ocrPendingCompletedPageIndices = completedIndices,
            ) shouldBe ReaderViewModel.ReaderFailureBanner(
                failureCode = code,
                retryTarget = ReaderViewModel.RetryTarget.ChapterQueue(10L, kind),
            )
        }
    }

    @Test
    fun `pageFailureBannerStillTakesPriorityOnCompletedAndPendingPages`() {
        val (_, loader1, pages) = chapterWithPages(10L)
        val (page0, _) = pages
        val pageBanner = ReaderViewModel.ReaderFailureBanner(
            failureCode = TranslationFailureCode.SERVER_TIMEOUT,
            retryTarget = ReaderViewModel.RetryTarget.SinglePageTranslate(page0, loader1),
        )
        val ocrPending = queueItem(
            chapterId = 10L,
            kind = TranslationItem.Kind.TRANSLATE,
            status = TranslationItem.Status.ERROR,
            failureCode = TranslationFailureCode.OCR_PENDING,
        )
        val completedIndices = setOf(0)

        // Single-page failure takes priority even on completed page 1.
        ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 1,
            queue = listOf(ocrPending),
            pageBanner = pageBanner,
            dismissed = emptySet(),
            masterEnabled = true,
            nightEnabled = true,
            ocrPendingCompletedPageIndices = completedIndices,
        ) shouldBe pageBanner

        // Clearing pageBanner falls through to null on completed page 1.
        ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 1,
            queue = listOf(ocrPending),
            pageBanner = null,
            dismissed = emptySet(),
            masterEnabled = true,
            nightEnabled = true,
            ocrPendingCompletedPageIndices = completedIndices,
        ) shouldBe null

        // Navigating to pending page 2 shows OCR_PENDING queue error.
        ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 2,
            queue = listOf(ocrPending),
            pageBanner = pageBanner,
            dismissed = emptySet(),
            masterEnabled = true,
            nightEnabled = true,
            ocrPendingCompletedPageIndices = completedIndices,
        ) shouldBe ReaderViewModel.ReaderFailureBanner(
            failureCode = TranslationFailureCode.OCR_PENDING,
            retryTarget = ReaderViewModel.RetryTarget.ChapterQueue(10L, TranslationItem.Kind.TRANSLATE),
        )
    }

    @Test
    fun `double-page spread publishes and resolves failure banner for second visible page`() {
        val (_, loader, pages) = chapterWithPages(10L)
        val page1 = pages[1]
        val banner = ReaderViewModel.ReaderFailureBanner(
            failureCode = TranslationFailureCode.SERVER_TIMEOUT,
            retryTarget = ReaderViewModel.RetryTarget.SinglePageTranslate(page1, loader),
        )

        ReaderFailureBannerPolicy.shouldPublishPageBanner(
            page = page1,
            loader = loader,
            currentChapterId = 10L,
            currentPage = 1,
            masterEnabled = true,
            visiblePageIndices = setOf(0, 1),
        ) shouldBe true

        ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 1,
            queue = emptyList(),
            pageBanner = banner,
            dismissed = emptySet(),
            masterEnabled = true,
            nightEnabled = true,
            visiblePageIndices = setOf(0, 1),
        ) shouldBe banner

        ReaderFailureBannerPolicy.resolveBanner(
            currentChapterId = 10L,
            currentPage = 3,
            queue = emptyList(),
            pageBanner = banner,
            dismissed = emptySet(),
            masterEnabled = true,
            nightEnabled = true,
            visiblePageIndices = setOf(2, 3),
        ) shouldBe null
    }
}
