package mihon.translation

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.translation.CompletionManifestCodec
import eu.kanade.tachiyomi.data.translation.OriginalMaterial
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.PageStats
import li.joye.yakuyomi.engine.TranslationEngine
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Verifies that invalidating chapter outputs during an active queue item prevents that in-flight
 * run from repopulating [eu.kanade.tachiyomi.data.translation.TranslationManager.translatedIds]
 * with a stale optimistic completion marker, that a partial-chapter rerender without forget also
 * refuses to promote session completion, and that a subsequent retry completes the new page.
 */
@RunWith(AndroidJUnit4::class)
class CaptureQueueInvalidationTest {

    @Test(timeout = 120_000)
    fun forgetChapterOutputsDuringActiveRerenderSuppressesStaleSessionCompletionAndAllowsRetry() = runBlocking {
        withTranslationFailureFixture { f ->
            val seeded = seedFirstPageOriginal(f)

            assertTrue("INITIAL_CHAPTER_COMPLETE", f.translator.isChapterTranslated(f.chapterFile))
            assertTrue("INITIAL_PAGE_COMPLETE", f.translator.isPageTranslated(f.chapterFile, f.page.name))
            assertFalse("INITIAL_SESSION_TRANSLATED_ABSENT", f.chapter.id in f.manager.translatedIds.value)

            val pageUniFile = requireNotNull(f.chapterFile.findFile(f.page.name))
            val pageLock = PageTranslator.Companion.javaClass
                .getDeclaredMethod("pageLock", UniFile::class.java)
                .apply { isAccessible = true }
                .invoke(PageTranslator.Companion, pageUniFile) as Mutex
            val secondPage = File(seeded.dir, SECOND_PAGE)

            var lockHeld = false
            pageLock.lock()
            lockHeld = true
            try {
                f.manager.reRender(f.manga, listOf(f.chapter), PageTranslator.ORIGINAL_METHOD)
                failureAwait {
                    f.manager.queueState.value.singleOrNull()?.let {
                        it.chapter.id == f.chapter.id && it.status == TranslationItem.Status.TRANSLATING
                    } == true
                }
                secondPage.writeBytes(seeded.secondPageBytes)
                f.manager.forgetChapterOutputs(listOf(f.chapter.id))
            } finally {
                if (lockHeld) {
                    lockHeld = false
                    pageLock.unlock()
                }
            }

            failureAwait { f.manager.queueState.value.isEmpty() }
            f.joinDrain()

            val firstPageRestored = f.page.readBytes().contentEquals(seeded.originalBytes)
            val secondPagePreserved = secondPage.readBytes().contentEquals(seeded.secondPageBytes)
            val secondPageTranslated = f.translator.isPageTranslated(f.chapterFile, SECOND_PAGE)
            val chapterTranslatedOnDisk = f.translator.isChapterTranslated(f.chapterFile)
            val queueEmptyAfterRerender = f.manager.queueState.value.isEmpty()
            val sessionTranslatedAfterForget = f.chapter.id in f.manager.translatedIds.value

            emitOnlineReaderFlow(
                "captureQueueInvalidation",
                JSONObject()
                    .put("firstPageRestored", firstPageRestored)
                    .put("secondPagePreserved", secondPagePreserved)
                    .put("secondPageTranslated", secondPageTranslated)
                    .put("chapterTranslatedOnDisk", chapterTranslatedOnDisk)
                    .put("queueEmptyAfterRerender", queueEmptyAfterRerender)
                    .put("sessionTranslatedAfterForget", sessionTranslatedAfterForget)
                    .put("pageCount", 2),
            )

            assertTrue("FIRST_PAGE_RESTORED_TO_ORIGINAL", firstPageRestored)
            assertTrue("SECOND_PAGE_BYTES_PRESERVED", secondPagePreserved)
            assertFalse("SECOND_PAGE_UNTRANSLATED_ON_DISK", secondPageTranslated)
            assertFalse("CHAPTER_INCOMPLETE_ON_DISK", chapterTranslatedOnDisk)
            assertTrue("QUEUE_DRAINED_EMPTY_AFTER_RERENDER", queueEmptyAfterRerender)
            assertFalse("IN_FLIGHT_FORGET_SUPPRESSES_SESSION_TRANSLATED_ID", sessionTranslatedAfterForget)

            f.settings.set(f.preferences.provider, "custom")
            f.settings.set(f.preferences.apiBase, "https://translation.example/v1")
            f.settings.set(f.preferences.model, "neutral-model")
            val retryEngine = ScriptedPageTranslateEngine(Color.MAGENTA)
            f.installAndRun(retryEngine) {
                f.manager.translate(f.manga, listOf(f.chapter), method = FAILURE_METHOD)
            }

            failureAwait { f.manager.queueState.value.isEmpty() }
            f.joinDrain()

            val retryCalls = retryEngine.calls.get()
            val retrySecondPageTranslated = f.translator.isPageTranslated(f.chapterFile, SECOND_PAGE)
            val retryChapterComplete = f.translator.isChapterTranslated(f.chapterFile)
            val retrySessionTranslated = f.chapter.id in f.manager.translatedIds.value
            val retryQueueEmpty = f.manager.queueState.value.isEmpty()
            val secondPageOriginalSaved = File(seeded.materialDir, OriginalMaterial.exactName(SECOND_PAGE)).isFile

            emitOnlineReaderFlow(
                "captureQueueInvalidationRetry",
                JSONObject()
                    .put("retryCalls", retryCalls)
                    .put("secondPageTranslated", retrySecondPageTranslated)
                    .put("chapterCompleteOnDisk", retryChapterComplete)
                    .put("sessionTranslatedAfterRetry", retrySessionTranslated)
                    .put("queueEmptyAfterRetry", retryQueueEmpty)
                    .put("secondPageOriginalSaved", secondPageOriginalSaved),
            )

            assertEquals("RETRY_TRANSLATES_ONLY_NEW_SECOND_PAGE", 1, retryCalls)
            assertArrayEquals("RETRY_KEEPS_RESTORED_FIRST_PAGE", seeded.originalBytes, f.page.readBytes())
            assertFalse(
                "RETRY_UPDATES_SECOND_PAGE_DISPLAY",
                secondPage.readBytes().contentEquals(seeded.secondPageBytes),
            )
            assertTrue("RETRY_PRESERVES_SECOND_PAGE_ORIGINAL", secondPageOriginalSaved)
            assertTrue("RETRY_MARKS_SECOND_PAGE_TRANSLATED", retrySecondPageTranslated)
            assertTrue("RETRY_COMPLETES_CHAPTER_ON_DISK", retryChapterComplete)
            assertTrue("RETRY_MARKS_SESSION_TRANSLATED_ID", retrySessionTranslated)
            assertTrue("RETRY_DRAINS_QUEUE_EMPTY", retryQueueEmpty)
        }
    }

    @Test(timeout = 120_000)
    fun partialChapterRerenderWithoutForgetDoesNotPromoteSessionCompletion() = runBlocking {
        withTranslationFailureFixture { f ->
            val seeded = seedFirstPageOriginal(f)
            val secondPage = File(seeded.dir, SECOND_PAGE).apply { writeBytes(seeded.secondPageBytes) }

            assertTrue("PARTIAL_INITIAL_FIRST_PAGE_COMPLETE", f.translator.isPageTranslated(f.chapterFile, f.page.name))
            assertFalse(
                "PARTIAL_INITIAL_SECOND_PAGE_UNTRANSLATED",
                f.translator.isPageTranslated(f.chapterFile, SECOND_PAGE),
            )
            assertFalse("PARTIAL_INITIAL_CHAPTER_INCOMPLETE", f.translator.isChapterTranslated(f.chapterFile))
            assertFalse("PARTIAL_INITIAL_SESSION_TRANSLATED_ABSENT", f.chapter.id in f.manager.translatedIds.value)

            f.manager.reRender(f.manga, listOf(f.chapter), PageTranslator.ORIGINAL_METHOD)
            failureAwait { f.manager.queueState.value.isEmpty() }
            f.joinDrain()

            val firstPageRestored = f.page.readBytes().contentEquals(seeded.originalBytes)
            val secondPagePreserved = secondPage.readBytes().contentEquals(seeded.secondPageBytes)
            val secondPageTranslated = f.translator.isPageTranslated(f.chapterFile, SECOND_PAGE)
            val chapterTranslatedOnDisk = f.translator.isChapterTranslated(f.chapterFile)
            val queueEmpty = f.manager.queueState.value.isEmpty()
            val sessionTranslated = f.chapter.id in f.manager.translatedIds.value

            emitOnlineReaderFlow(
                "captureQueuePartialRerenderControl",
                JSONObject()
                    .put("firstPageRestored", firstPageRestored)
                    .put("secondPagePreserved", secondPagePreserved)
                    .put("secondPageTranslated", secondPageTranslated)
                    .put("chapterTranslatedOnDisk", chapterTranslatedOnDisk)
                    .put("queueEmpty", queueEmpty)
                    .put("sessionTranslated", sessionTranslated)
                    .put("pageCount", 2),
            )

            assertTrue("PARTIAL_FIRST_PAGE_RESTORED_TO_ORIGINAL", firstPageRestored)
            assertTrue("PARTIAL_SECOND_PAGE_BYTES_PRESERVED", secondPagePreserved)
            assertFalse("PARTIAL_SECOND_PAGE_UNTRANSLATED_ON_DISK", secondPageTranslated)
            assertFalse("PARTIAL_CHAPTER_INCOMPLETE_ON_DISK", chapterTranslatedOnDisk)
            assertTrue("PARTIAL_QUEUE_DRAINED_EMPTY", queueEmpty)
            assertFalse("PARTIAL_RERENDER_DOES_NOT_PROMOTE_SESSION_TRANSLATED_ID", sessionTranslated)
        }
    }

    private fun seedFirstPageOriginal(f: TranslationFailureFixture): SeededRerenderFixture {
        val dir = requireNotNull(f.page.parentFile)
        val materialDir = File(dir, MATERIALS_DIR).apply { check(mkdirs() || isDirectory) }
        val originalBytes = failureEncoded(Color.BLACK)
        val displayBytes = failureEncoded(Color.BLUE)
        val secondPageBytes = failureEncoded(Color.GREEN)
        check(!originalBytes.contentEquals(displayBytes))

        f.page.writeBytes(displayBytes)
        File(materialDir, OriginalMaterial.exactName(f.page.name)).writeBytes(originalBytes)
        File(dir, CompletionManifestCodec.PRIMARY).writeBytes(
            CompletionManifestCodec.encode(setOf(f.page.name)),
        )
        return SeededRerenderFixture(dir, materialDir, originalBytes, secondPageBytes)
    }

    private class SeededRerenderFixture(
        val dir: File,
        val materialDir: File,
        val originalBytes: ByteArray,
        val secondPageBytes: ByteArray,
    )

    private class ScriptedPageTranslateEngine(private val outputColor: Int) : TranslationEngine {
        override val translationContext = failureContext
        val calls = AtomicInteger(0)

        override suspend fun translatePage(page: Bitmap): PageResult {
            calls.incrementAndGet()
            val output = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply {
                eraseColor(outputColor)
            }
            return PageResult.Translated(output, PageStats(1, 1, 0, 0, 0, 0, 0, 0))
        }

        override fun warmUp() = error("Native warmup is forbidden in CaptureQueueInvalidationTest")

        override fun close() = Unit
    }

    private companion object {
        const val MATERIALS_DIR = ".yakuyomi"
        const val SECOND_PAGE = "002.png"
    }
}
