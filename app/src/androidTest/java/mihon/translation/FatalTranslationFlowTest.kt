package mihon.translation

import android.graphics.Bitmap
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.PageAnalysis
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.TranslationEngine
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Scripted fatal errors through real stored-page and queue APIs; no native inference or HTTP. */
@RunWith(AndroidJUnit4::class)
class FatalTranslationFlowTest {
    @Test(timeout = 120_000)
    fun singlePagePropagatesFatalIdentityAfterReleasingItsOwnedBitmap(): Unit = runBlocking {
        fatalFlowCase("singlePagePropagatesFatalIdentityAfterReleasingItsOwnedBitmap") { f, report ->
            val original = OutOfMemoryError("Synthetic stored-page failure without a large allocation")
            val engine = FlowFatalEngine(original)
            f.install(engine)
            val thrown = try {
                f.translator.translateSinglePageDetailed(f.chapterFile, "001.png", FAILURE_METHOD)
                null
            } catch (error: Throwable) {
                error
            }
            observeStoredResult(f, engine, thrown, original, report)
            assertSame("FATAL_FLOW_SINGLE_ERROR_IDENTITY", original, thrown)
        }
    }

    @Test(timeout = 120_000)
    fun chapterPropagatesFatalIdentityAfterItsStructuredPageWorkersFinish(): Unit = runBlocking {
        fatalFlowCase("chapterPropagatesFatalIdentityAfterItsStructuredPageWorkersFinish") { f, report ->
            val original = LinkageError("Synthetic stored-chapter failure")
            val engine = FlowFatalEngine(original)
            f.install(engine)
            val thrown = try {
                f.translator.translateChapterDetailed(f.chapterFile, method = FAILURE_METHOD, nightMaterials = false)
                null
            } catch (error: Throwable) {
                error
            }
            observeStoredResult(f, engine, thrown, original, report)
            assertSame("FATAL_FLOW_CHAPTER_ERROR_IDENTITY", original, thrown)
        }
    }

    @Test(timeout = 120_000)
    fun fatalQueueErrorPausesItsPoolBeforeAlreadyWaitingConsumersCanTakeAnotherChapter(): Unit = runBlocking {
        fatalFlowCase("fatalQueueErrorPausesItsPoolBeforeAlreadyWaitingConsumersCanTakeAnotherChapter") { f, report ->
            val original = OutOfMemoryError("Synthetic queue failure without a large allocation")
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val engine = FlowFatalEngine(original, entered, release)
            val extra = FlowExtraChapter(f)
            var lease: FlowManagerScopeLease? = null
            try {
                extra.prepare()
                f.joinDrain()
                val scopeLease = FlowManagerScopeLease(f.manager).also { lease = it }
                val nightPausedBefore = f.manager.isNightPaused.value
                f.installAndRun(engine) {
                    f.manager.translate(f.manga, listOf(f.chapter, extra.chapter), method = FAILURE_METHOD)
                    // These public requests create distinct consumers waiting behind the first.
                    f.manager.resume(night = false)
                    f.manager.resume(night = false)
                }
                withTimeout(15_000) { entered.await() }
                val waitingConsumers = withTimeout(15_000) {
                    while (scopeLease.job.children.count { it.isActive } < 3) delay(10)
                    scopeLease.job.children.filter { it.isActive }.toList()
                }
                report.put("activeConsumerJobsObservedBeforeFailure", waitingConsumers.size)
                    .put("atLeastTwoConsumersAlreadyWaiting", waitingConsumers.size >= 3)
                release.complete(Unit)
                withTimeout(15_000) { waitingConsumers.joinAll() }
                scopeLease.awaitChildrenFinished()
                f.joinDrain()

                val queue = f.manager.queueState.value
                val failed = queue.single { it.chapter.id == f.chapter.id }
                val following = queue.single { it.chapter.id == extra.chapter.id }
                val restored = f.store.restore()
                val persistedFailed = restored.single { it.chapter.id == f.chapter.id }
                val persistedFollowing = restored.single { it.chapter.id == extra.chapter.id }
                f.assertOriginalAndPartialPreserved()
                extra.assertUnchanged()
                val inFlight = flowInFlight(f.service)
                val captured = scopeLease.failures.toList()
                report.put("engineCalls", engine.calls.get())
                    .put("capturedFatalCount", captured.size)
                    .put("sameFatalCaptured", captured.singleOrNull() === original)
                    .put("failedStatus", failed.status.name)
                    .put("failedCode", failed.failureCode?.wireValue)
                    .put("followingStatus", following.status.name)
                    .put("translationPoolPaused", f.manager.isTranslatePaused.value)
                    .put("nightPoolUnchanged", nightPausedBefore == f.manager.isNightPaused.value)
                    .put("persistedFailedError", persistedFailed.errored)
                    .put("persistedFollowingError", persistedFollowing.errored)
                    .put("persistedTranslationPoolPaused", f.store.restorePaused())
                    .put("persistedNightPoolUnchanged", f.store.restoreNightPaused() == nightPausedBefore)
                    .put("ownedConsumerJobsFinished", scopeLease.job.children.none { it.isActive })
                    .put("inFlightAfter", inFlight).put("busyAfter", TranslationBusy.active.value)
                    .put("originalsPreserved", true).put("completionAbsent", true)

                assertEquals("FATAL_FLOW_QUEUE_HAS_EXACT_TWO_OWN_ROWS", 2, queue.size)
                assertEquals("FATAL_FLOW_CURRENT_ENTRY_RETAINED_AS_ERROR", TranslationItem.Status.ERROR, failed.status)
                assertEquals("FATAL_FLOW_CURRENT_ENTRY_SAFE_CODE", TranslationFailureCode.UNKNOWN, failed.failureCode)
                assertTrue("FATAL_FLOW_CURRENT_ENTRY_ERROR_PERSISTED", persistedFailed.errored)
                assertEquals(
                    "FATAL_FLOW_CURRENT_ENTRY_CODE_PERSISTED",
                    TranslationFailureCode.UNKNOWN,
                    persistedFailed.failureCode,
                )
                assertEquals("FATAL_FLOW_NO_INFERENCE_LEFT", 0, inFlight)
                assertEquals("FATAL_FLOW_NO_BUSY_WORK_LEFT", 0, TranslationBusy.active.value)
                assertTrue("FATAL_FLOW_ALL_BORROWED_BITMAPS_RELEASED", engine.borrowedPages.all { it.isRecycled })
                assertEquals("FATAL_FLOW_OTHER_POOL_NOT_CHANGED", nightPausedBefore, f.manager.isNightPaused.value)
                assertEquals(
                    "FATAL_FLOW_OTHER_POOL_PERSISTED_UNCHANGED",
                    nightPausedBefore,
                    f.store.restoreNightPaused(),
                )
                // Keep the distinguishing assertions last so the baseline reaches all observations.
                assertTrue("FATAL_FLOW_FAILED_POOL_MUST_PAUSE", f.manager.isTranslatePaused.value)
                assertTrue("FATAL_FLOW_FAILED_POOL_PAUSE_MUST_PERSIST", f.store.restorePaused())
                assertEquals("FATAL_FLOW_WAITING_CONSUMERS_MUST_NOT_START_NEXT_CHAPTER", 1, engine.calls.get())
                assertEquals("FATAL_FLOW_NEXT_CHAPTER_MUST_STAY_QUEUED", TranslationItem.Status.QUEUE, following.status)
                assertFalse("FATAL_FLOW_NEXT_CHAPTER_NOT_PERSISTED_AS_ERROR", persistedFollowing.errored)
                assertEquals("FATAL_FLOW_ONE_FATAL_REACHES_SCOPE_HANDLER", 1, captured.size)
                assertSame("FATAL_FLOW_SCOPE_HANDLER_ERROR_IDENTITY", original, captured.single())
            } finally {
                withContext(NonCancellable) {
                    release.complete(Unit)
                    try {
                        extra.close()
                        lease?.awaitChildrenFinished()
                    } finally {
                        lease?.close()
                    }
                }
            }
        }
    }

    private fun observeStoredResult(
        f: TranslationFailureFixture,
        engine: FlowFatalEngine,
        thrown: Throwable?,
        original: Error,
        report: JSONObject,
    ) {
        f.assertOriginalAndPartialPreserved()
        val inFlight = flowInFlight(f.service)
        report.put("engineCalls", engine.calls.get()).put("sameFatalPropagated", thrown === original)
            .put("inFlightAfter", inFlight).put("busyAfter", TranslationBusy.active.value)
            .put("borrowedBitmapsReleased", engine.borrowedPages.all { it.isRecycled })
            .put("originalsPreserved", true).put("completionAbsent", true)
        assertEquals("FATAL_FLOW_EXACT_ONE_PAGE_INFERENCE", 1, engine.calls.get())
        assertEquals("FATAL_FLOW_NO_INFERENCE_LEFT", 0, inFlight)
        assertEquals("FATAL_FLOW_NO_BUSY_WORK_LEFT", 0, TranslationBusy.active.value)
        assertTrue("FATAL_FLOW_DECODED_BITMAP_RECORDED", engine.borrowedPages.isNotEmpty())
        assertTrue("FATAL_FLOW_OWNED_DECODED_BITMAP_RELEASED", engine.borrowedPages.all { it.isRecycled })
    }
}

private suspend fun fatalFlowCase(
    method: String,
    block: suspend (TranslationFailureFixture, JSONObject) -> Unit,
) {
    val report = JSONObject().put("schemaVersion", 1).put("method", method)
        .put("actualStoredPagePublicApi", true).put("readerActivity", false)
        .put("nativeForward", false).put("http", false).put("realOutOfMemoryAllocation", false)
        .put("fixtureCleanupPassed", false).put("terminal", false).put("passed", false)
    var failure: Throwable? = null
    try {
        withTranslationFailureFixture(onClosed = { report.put("fixtureCleanupPassed", true) }) { f ->
            f.settings.set(f.preferences.provider, "custom")
            f.settings.set(f.preferences.apiBase, "http://127.0.0.1:1/v1/")
            f.settings.set(f.preferences.model, "neutral-fatal-fixture")
            block(f, report)
        }
    } catch (error: Throwable) {
        failure = error
    } finally {
        report.put("terminal", true).put("passed", failure == null)
        failure?.let { report.put("failureClass", it.javaClass.simpleName) }
        InstrumentationRegistry.getInstrumentation().sendStatus(
            2,
            Bundle().apply { putString("fatalTranslationFlowEvidence", report.toString()) },
        )
    }
    failure?.let { throw it }
}

private fun flowInFlight(service: TranslationEngineService): Int =
    (failureField(service, "inFlight").get(service) as AtomicInteger).get()

private class FlowFatalEngine(
    private val fatal: Error,
    private val entered: CompletableDeferred<Unit>? = null,
    private val release: CompletableDeferred<Unit>? = null,
) : TranslationEngine {
    override val translationContext = failureContext
    val calls = AtomicInteger()
    val borrowedPages = CopyOnWriteArrayList<Bitmap>()

    override suspend fun translatePage(page: Bitmap): PageResult {
        borrowedPages += page
        if (calls.incrementAndGet() == 1) {
            entered?.complete(Unit)
            release?.await()
            throw fatal
        }
        // The baseline may wrongly consume the next chapter; record it without raising another Error.
        return PageResult.Failed("Unexpected following chapter was consumed")
    }

    override suspend fun resumePage(original: Bitmap, analysis: PageAnalysis): PageResult = translatePage(original)
    override fun warmUp() = error("Native warm-up is forbidden in the stored fatal fixture")
    override fun close() = Unit
}

private class FlowManagerScopeLease(private val manager: TranslationManager) {
    private val field = failureField(manager, "scope")
    private val original = field.get(manager) as CoroutineScope
    val job = SupervisorJob()
    val failures = CopyOnWriteArrayList<Throwable>()
    private val replacement = CoroutineScope(
        job + Dispatchers.IO + CoroutineExceptionHandler { _, failure -> failures += failure },
    )

    init {
        check(requireNotNull(original.coroutineContext[Job]).isActive)
        field.set(manager, replacement)
        check(field.get(manager) === replacement)
    }

    suspend fun awaitChildrenFinished() {
        withTimeout(15_000) {
            while (true) {
                val children = job.children.toList()
                if (children.isEmpty()) break
                children.joinAll()
            }
        }
    }

    suspend fun close() {
        try {
            withTimeout(15_000) { job.cancelAndJoin() }
        } finally {
            check(field.get(manager) === replacement) { "FATAL_FLOW_SCOPE_LEASE_OWNERSHIP_LOST" }
            field.set(manager, original)
            check(field.get(manager) === original)
        }
    }
}

private class FlowExtraChapter(private val f: TranslationFailureFixture) {
    private val url = "/neutral/fatal-following-${UUID.randomUUID()}"
    private var owned: Chapter? = null
    private var page: File? = null
    private var originalBytes: ByteArray? = null
    val chapter: Chapter get() = requireNotNull(owned)

    suspend fun prepare() {
        check(owned == null)
        owned = Injekt.get<ChapterRepository>().addAll(
            listOf(Chapter.create().copy(mangaId = f.manga.id, name = "Synthetic following fatal chapter", url = url)),
        ).single()
        val provider = failureField(f.manager, "downloadProvider").get(f.manager) as DownloadProvider
        val parent = File(requireNotNull(f.chapterFile.filePath)).canonicalFile.parentFile
        val directory = File(parent, provider.getChapterDirName(chapter.name, chapter.scanlator, chapter.url))
        check(directory.canonicalFile.parentFile == parent && directory != File(requireNotNull(f.chapterFile.filePath)))
        check(!directory.exists() && directory.mkdir())
        originalBytes = f.page.readBytes()
        page = File(directory, "001.png").apply { writeBytes(requireNotNull(originalBytes)) }
    }

    fun assertUnchanged() {
        assertTrue("FATAL_FLOW_SECOND_SOURCE_PRESENT", requireNotNull(page).isFile)
        assertTrue(
            "FATAL_FLOW_SECOND_SOURCE_UNCHANGED",
            requireNotNull(originalBytes).contentEquals(requireNotNull(page).readBytes()),
        )
    }

    suspend fun close() {
        val chapter = owned ?: return
        check(chapter.mangaId == f.manga.id && chapter.url == url)
        f.manager.cancelPendingTranslation(chapter.id)
        failureAwait { f.manager.queueState.value.none { it.chapter.id == chapter.id } }
        f.joinDrain()
        f.manager.forgetChapterOutputs(listOf(chapter.id))
        Injekt.get<ChapterRepository>().removeChaptersWithIds(listOf(chapter.id))
        originalBytes?.fill(0)
        originalBytes = null
        owned = null
        // The existing fixture owns and removes the complete UUID root, including this chapter folder.
    }
}
