package eu.kanade.tachiyomi.data.translation

import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import eu.kanade.tachiyomi.ui.manga.ChapterList
import eu.kanade.tachiyomi.ui.manga.TranslationObservation
import eu.kanade.tachiyomi.ui.manga.withTranslationState
import eu.kanade.tachiyomi.ui.translation.translationFailureBadgeText
import io.kotest.matchers.shouldBe
import li.joye.yakuyomi.engine.FailureKind
import li.joye.yakuyomi.engine.ProcessingFailure
import li.joye.yakuyomi.engine.ProcessingStage
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

class TranslationRetryAndHttpCodeTest {

    private val manga = Manga.create().copy(id = 7L)

    private fun chapter(id: Long) = Chapter.create().copy(id = id, mangaId = 7L)

    @Test
    fun `extractSafeTranslateHttpCode accepts only numeric HTTP statuses on HTTP translate failures`() {
        val auth = ProcessingFailure(ProcessingStage.TRANSLATE, FailureKind.AUTH)
        val rate = ProcessingFailure(ProcessingStage.TRANSLATE, FailureKind.RATE_LIMIT)
        val server = ProcessingFailure(ProcessingStage.TRANSLATE, FailureKind.HTTP_SERVER)
        val request = ProcessingFailure(ProcessingStage.TRANSLATE, FailureKind.HTTP_REQUEST)
        val ocr = ProcessingFailure(ProcessingStage.OCR, FailureKind.HTTP_SERVER)
        val bodyError = ProcessingFailure(ProcessingStage.TRANSLATE, FailureKind.INVALID_RESPONSE)

        PageTranslator.extractSafeTranslateHttpCode(auth, "HTTP 401") shouldBe 401
        PageTranslator.extractSafeTranslateHttpCode(rate, "translate: HTTP 429") shouldBe 429
        PageTranslator.extractSafeTranslateHttpCode(server, "HTTP 503") shouldBe 503
        PageTranslator.extractSafeTranslateHttpCode(request, "HTTP 400") shouldBe 400

        PageTranslator.extractSafeTranslateHttpCode(auth, "http 401") shouldBe null
        PageTranslator.extractSafeTranslateHttpCode(server, "503") shouldBe null
        PageTranslator.extractSafeTranslateHttpCode(auth, "HTTP 401 secret token=xyz") shouldBe null
        PageTranslator.extractSafeTranslateHttpCode(auth, "HTTP 999") shouldBe null
        PageTranslator.extractSafeTranslateHttpCode(ocr, "HTTP 500") shouldBe null
        PageTranslator.extractSafeTranslateHttpCode(bodyError, "HTTP 500") shouldBe null
    }

    @Test
    fun `translationFailureBadgeText validates httpCode and falls back cleanly`() {
        translationFailureBadgeText(TranslationFailureCode.SERVER_AUTH, 403) shouldBe
            "[SERVER_AUTH · HTTP 403]"
        translationFailureBadgeText(TranslationFailureCode.SERVER_HTTP, 999) shouldBe
            "[SERVER_HTTP]"
        translationFailureBadgeText(null, 500) shouldBe
            "[UNKNOWN · HTTP 500]"
        translationFailureBadgeText(TranslationFailureCode.MODEL_UNAVAILABLE, null) shouldBe
            "[MODEL_UNAVAILABLE]"
    }

    @Test
    fun `withTranslationState propagates and clears translation and night error metadata`() {
        val baseItem = ChapterList.Item(
            chapter = chapter(101L),
            downloadState = Download.State.DOWNLOADED,
            downloadProgress = 100,
        )
        val queue = listOf(
            TranslationItem(
                manga = manga,
                chapter = chapter(101L),
                status = TranslationItem.Status.ERROR,
                kind = TranslationItem.Kind.TRANSLATE,
                failureCode = TranslationFailureCode.SERVER_RATE_LIMIT,
                failureHttpCode = 429,
            ),
            TranslationItem(
                manga = manga,
                chapter = chapter(101L),
                status = TranslationItem.Status.ERROR,
                kind = TranslationItem.Kind.NIGHT,
                failureCode = TranslationFailureCode.STORAGE,
            ),
        )

        val errored = listOf(baseItem).withTranslationState(
            TranslationObservation(
                queue = queue,
                translatedIds = emptySet(),
                nightDoneIds = emptySet(),
                nightEnabled = true,
            ),
        ).single()

        errored.translationStatus shouldBe TranslationItem.Status.ERROR
        errored.translationFailureCode shouldBe TranslationFailureCode.SERVER_RATE_LIMIT
        errored.translationFailureHttpCode shouldBe 429
        errored.nightFailureCode shouldBe TranslationFailureCode.STORAGE

        val retried = listOf(errored).withTranslationState(
            TranslationObservation(
                queue = listOf(
                    TranslationItem(
                        manga = manga,
                        chapter = chapter(101L),
                        status = TranslationItem.Status.QUEUE,
                        kind = TranslationItem.Kind.TRANSLATE,
                        failureCode = TranslationFailureCode.SERVER_RATE_LIMIT,
                        failureHttpCode = 429,
                    ),
                ),
                translatedIds = emptySet(),
                nightDoneIds = setOf(101L),
                nightEnabled = true,
            ),
        ).single()

        retried.translationStatus shouldBe TranslationItem.Status.QUEUE
        retried.translationFailureCode shouldBe null
        retried.translationFailureHttpCode shouldBe null
        retried.nightFailureCode shouldBe null
        retried.hasNightPages shouldBe true
    }

    @Test
    fun `shouldRequeueAfterYield requires remaining pages and no recorded failure`() {
        // Case 1: 3+ pages, yielded cleanly with remaining pages and no failure -> re-queue.
        TranslationManager.shouldRequeueAfterYield(
            yieldAfterActivePages = true,
            ok = false,
            yieldedWithRemainingPages = true,
            failureCode = null,
        ) shouldBe true

        // Case 2: 1-2 pages, in-flight auth failure with no remaining pages -> preserve ERROR.
        TranslationManager.shouldRequeueAfterYield(
            yieldAfterActivePages = true,
            ok = false,
            yieldedWithRemainingPages = false,
            failureCode = TranslationFailureCode.SERVER_AUTH,
        ) shouldBe false

        // Case 3: 3+ pages, in-flight auth failure while page 3 remains unstarted -> preserve ERROR (no auto-retry).
        TranslationManager.shouldRequeueAfterYield(
            yieldAfterActivePages = true,
            ok = false,
            yieldedWithRemainingPages = true,
            failureCode = TranslationFailureCode.SERVER_AUTH,
        ) shouldBe false

        // Case 4: All pages attempted, ok == false, failureCode == null -> do not loop endlessly.
        TranslationManager.shouldRequeueAfterYield(
            yieldAfterActivePages = true,
            ok = false,
            yieldedWithRemainingPages = false,
            failureCode = null,
        ) shouldBe false

        // Sanity: completed chapter or non-yielded run never re-queues.
        TranslationManager.shouldRequeueAfterYield(
            yieldAfterActivePages = true,
            ok = true,
            yieldedWithRemainingPages = true,
            failureCode = null,
        ) shouldBe false
        TranslationManager.shouldRequeueAfterYield(
            yieldAfterActivePages = false,
            ok = false,
            yieldedWithRemainingPages = true,
            failureCode = null,
        ) shouldBe false

        // Case 5: Partial OCR or unsupported-format skip on an earlier page still re-queues remaining pages on yield.
        TranslationManager.shouldRequeueAfterYield(
            yieldAfterActivePages = true,
            ok = false,
            yieldedWithRemainingPages = true,
            failureCode = TranslationFailureCode.OCR_PENDING,
        ) shouldBe true
        TranslationManager.shouldRequeueAfterYield(
            yieldAfterActivePages = true,
            ok = false,
            yieldedWithRemainingPages = true,
            failureCode = TranslationFailureCode.UNSUPPORTED_PAGE_FORMAT,
        ) shouldBe true
    }
}
