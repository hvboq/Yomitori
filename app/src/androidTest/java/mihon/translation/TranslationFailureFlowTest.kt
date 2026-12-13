package mihon.translation

import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.db.SqlDriver
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.data.translation.TranslationStatsStore
import eu.kanade.tachiyomi.data.translation.TranslationStore
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.loader.OnlineTranslatedPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.loader.StoredPageTranslationController
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.LlmTranslator
import li.joye.yakuyomi.engine.OcrLineProgress
import li.joye.yakuyomi.engine.PageAnalysis
import li.joye.yakuyomi.engine.PageProgress
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.PageStats
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.RegionProgress
import li.joye.yakuyomi.engine.RegionState
import li.joye.yakuyomi.engine.TranslationContext
import li.joye.yakuyomi.engine.TranslationEngine
import li.joye.yakuyomi.engine.TranslatorConfig
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.domain.translation.service.TranslationPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Typed preflight and bounded loopback HTTP with scripted inference, real storage and queue. */
@RunWith(AndroidJUnit4::class)
class TranslationFailureFlowTest {
    @Test(timeout = 120_000)
    fun lengthCompletionKeepsTypedCodeThroughDetailedResultStoreAndExplicitRetry(): Unit = runBlocking {
        var completed = false
        var fixtureCleanupCompleted = false
        var firstFailureCode: String? = null
        var firstPostVerified = false
        var failedSourcePreserved = false
        try {
            withTranslationFailureFixture(onClosed = { fixtureCleanupCompleted = true }) { f ->
                val original = f.page.readBytes()
                var failedMaterials: Map<String, String>
                FailureLoopbackServer(200, validResponse = true, finishReason = "length").use { server ->
                    f.settings.set(f.preferences.provider, "custom")
                    f.settings.set(f.preferences.apiBase, server.url)
                    f.settings.set(f.preferences.model, "neutral-failure-fixture")
                    val engine = FailureHttpEngine(server, FAILURE_QUERIES)
                    f.installAndRun(engine) {
                        f.manager.translate(f.manga, listOf(f.chapter), method = FAILURE_METHOD)
                    }
                    failureAwait {
                        f.manager.queueState.value.singleOrNull()?.let {
                            it.chapter.id == f.chapter.id && it.status == TranslationItem.Status.ERROR
                        } == true
                    }
                    f.joinDrain()
                    server.assertRequests(FAILURE_QUERIES)
                    assertEquals("LENGTH_ONE_LOGICAL_ENGINE_ATTEMPT", 1, engine.calls)
                    firstPostVerified = true
                    assertArrayEquals(
                        "LENGTH_INCOMPLETE_RESPONSE_DOES_NOT_REPLACE_SOURCE",
                        original,
                        f.page.readBytes(),
                    )
                    f.assertOriginalAndPartialPreserved()
                    failedSourcePreserved = true
                    firstFailureCode = f.manager.queueState.value.single().failureCode?.wireValue
                    assertEquals(
                        "LENGTH_COMPLETION_FAILURE_CODE",
                        TranslationFailureCode.SERVER_OUTPUT_LIMIT,
                        f.manager.queueState.value.single().failureCode,
                    )
                    f.awaitError(TranslationFailureCode.SERVER_OUTPUT_LIMIT)
                    val diagnostic = File(f.page.parentFile, ".yakuyomi_errors.txt").readText()
                    assertTrue(diagnostic.endsWith("[failure=server_output_limit]"))
                    assertFalse(diagnostic.contains(FAILURE_QUERIES.first()))
                    assertFalse(diagnostic.contains(FAILURE_CANARY))
                    val saved = requireNotNull(f.queuePreferences.getString("0", null))
                    assertEquals("server_output_limit", JSONObject(saved).getString("failureCode"))
                    assertEquals(TranslationFailureCode.SERVER_OUTPUT_LIMIT, f.store.restore().single().failureCode)
                    failedMaterials = f.protectedHashes()

                    // Rehydrate the same typed error through the actual Store/Manager restore path.
                    // An errored entry is replayed without another engine/HTTP attempt.
                    f.manager.cancelPendingTranslation(f.chapter.id)
                    failureAwait { f.manager.queueState.value.isEmpty() }
                    f.joinDrain()
                    check(f.queuePreferences.edit().putString("0", saved).commit())
                    failureField(f.manager, "restored").setBoolean(f.manager, false)
                    f.manager.ensureRestored()
                    f.awaitError(TranslationFailureCode.SERVER_OUTPUT_LIMIT)
                    f.joinDrain()
                    assertEquals("LENGTH_RESTORE_DOES_NOT_AUTOMATICALLY_RESEND", 1, engine.calls)
                    server.assertRequests(FAILURE_QUERIES)
                    assertEquals("LENGTH_RESTORE_PRESERVES_PAGE_MATERIALS", failedMaterials, f.protectedHashes())
                    f.assertOriginalAndPartialPreserved()
                }
                f.service.shutdown()

                FailureLoopbackServer(200, validResponse = true).use { server ->
                    f.settings.set(f.preferences.apiBase, server.url)
                    val retryEntered = CompletableDeferred<Unit>()
                    val releaseRetry = CompletableDeferred<Unit>()
                    val engine = FailureHttpEngine(
                        server,
                        FAILURE_QUERIES,
                        successfulResult = { translations ->
                            assertEquals(listOf("합성 첫 문장입니다.", "합성 둘째 문장입니다."), translations)
                            // Rendering is deliberately scripted; the real LLM response must first validate.
                            PageResult.Translated(
                                Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) },
                                PageStats(2, 2, 0, 0, 0, 0, 0, 0),
                            )
                        },
                        beforeAttempt = {
                            retryEntered.complete(Unit)
                            releaseRetry.await()
                        },
                    )
                    try {
                        f.installAndRun(engine) {
                            f.manager.retry(listOf(f.chapter.id))
                            assertEquals(TranslationItem.Status.QUEUE, f.manager.queueState.value.single().status)
                            assertEquals(
                                "LENGTH_EXPLICIT_RETRY_CLEARS_CAUSE_AT_ENQUEUE",
                                null,
                                f.manager.queueState.value.single().failureCode,
                            )
                        }
                        withTimeout(5_000) { retryEntered.await() }
                        assertEquals(TranslationItem.Status.TRANSLATING, f.manager.queueState.value.single().status)
                        assertEquals(
                            "LENGTH_RETRY_ACTIVE_CAUSE_IS_CLEAR",
                            null,
                            f.manager.queueState.value.single().failureCode,
                        )
                        withTimeout(5_000) {
                            var saved = f.store.restore()
                            while (saved.size != 1 || saved.single().failureCode != null) {
                                delay(20)
                                saved = f.store.restore()
                            }
                        }
                        assertEquals(
                            "LENGTH_RETRY_BEFORE_RELEASE_PRESERVES_MATERIALS",
                            failedMaterials,
                            f.protectedHashes(),
                        )
                        f.assertOriginalAndPartialPreserved()
                        releaseRetry.complete(Unit)
                        failureAwait { f.manager.queueState.value.isEmpty() }
                        f.joinDrain()
                        failureAwait { f.queuePreferences.getString("0", null) == null }
                        server.assertRequests(FAILURE_QUERIES)
                        assertEquals("LENGTH_EXPLICIT_RETRY_HAS_ONE_STOP_REQUEST", 1, engine.calls)
                        assertTrue("LENGTH_STOP_RESPONSE_CAN_COMPLETE", f.translator.isChapterTranslated(f.chapterFile))
                        assertTrue("LENGTH_COMPLETED_QUEUE_HAS_NO_OLD_CAUSE", f.store.restore().isEmpty())
                        assertFalse(
                            "LENGTH_STOP_RESULT_REPLACES_ONLY_THE_DISPLAY",
                            original.contentEquals(f.page.readBytes()),
                        )
                        assertArrayEquals(
                            "LENGTH_SAVED_ORIGINAL_RETAINED_AFTER_RECOVERY",
                            original,
                            File(f.page.parentFile, ".yakuyomi/001.orig.png").readBytes(),
                        )
                    } finally {
                        releaseRetry.complete(Unit)
                    }
                }
            }
            check(fixtureCleanupCompleted) { "LENGTH_FIXTURE_CLEANUP_REQUIRED" }
            completed = true
            val evidence = JSONObject().put("schemaVersion", 1).put("passed", true)
                .put("terminal", true).put("actualLlmTranslator", true).put("loopbackHttp", true)
                .put("lengthPostCount", 1).put("replayAdditionalPosts", 0).put("explicitRetryStopPostCount", 1)
                .put("typedCauseRestored", true).put("explicitRetryClearedCause", true)
                .put("stopResponseCompleted", true).put("originalBackupPreserved", true)
                .put("nativeInference", false).put("fixtureCleanupCompleted", true)
            InstrumentationRegistry.getInstrumentation().sendStatus(
                2,
                Bundle().apply {
                    putString("translationFailureLengthEvidence", evidence.toString())
                },
            )
        } finally {
            if (!completed) {
                val evidence = JSONObject().put("schemaVersion", 1).put("passed", false).put("terminal", true)
                    .put("firstFailureCode", firstFailureCode ?: JSONObject.NULL)
                    .put("lengthPostCount", if (firstPostVerified) 1 else JSONObject.NULL)
                    .put("originalPreservedAtFailure", failedSourcePreserved)
                    .put("nativeInference", false).put("fixtureCleanupCompleted", fixtureCleanupCompleted)
                InstrumentationRegistry.getInstrumentation().sendStatus(
                    2,
                    Bundle().apply {
                        putString("translationFailureLengthEvidence", evidence.toString())
                    },
                )
            }
        }
    }

    @Test(timeout = 120_000)
    fun missingModelsPreflightKeepsTypedCodeThroughStoredReplayAndExplicitRetry(): Unit = runBlocking {
        withTranslationFailureFixture { f ->
            f.settings.set(f.preferences.provider, "custom")
            f.settings.set(f.preferences.apiBase, "https://translation.example/v1")
            f.settings.set(f.preferences.model, "neutral-model")
            val engineCalls = AtomicInteger()
            val contextCalls = AtomicInteger()
            val warmUpCalls = AtomicInteger()
            val closeCalls = AtomicInteger()
            // A reachable scripted engine prevents a regressed preflight from loading native
            // models or opening HTTP. Its positive control runs only after the model is restored.
            val engine = object : TranslationEngine {
                override val translationContext: TranslationContext
                    get() {
                        contextCalls.incrementAndGet()
                        return failureContext
                    }
                override suspend fun translatePage(page: Bitmap): PageResult {
                    engineCalls.incrementAndGet()
                    return PageResult.Skipped("Neutral no-text fixture", PageStats(0, 0, 0, 0, 0, 0, 0, 0))
                }
                override fun warmUp() {
                    warmUpCalls.incrementAndGet()
                    error("Native warmup is forbidden in the missing-model fixture")
                }
                override fun close() {
                    closeCalls.incrementAndGet()
                }
            }
            f.install(engine)
            val missingModel = File(f.context.filesDir, "models/aot.bin")
            val modelBytes = missingModel.readBytes()
            check(missingModel.delete())
            assertFalse(TranslationEngineConfig.modelsResolvable(f.context))
            val directory = File(requireNotNull(f.chapterFile.filePath))
            fun pageSnapshot() = directory.walkTopDown().associate {
                it.relativeTo(directory).invariantSeparatorsPath to
                    if (it.isDirectory) "directory" else failureSha(it.readBytes())
            }
            val before = pageSnapshot()
            fun assertNoEngineWork() {
                assertEquals("MODEL_PREFLIGHT_NO_ENGINE_REQUEST", 0, engineCalls.get())
                assertEquals("MODEL_PREFLIGHT_NO_ENGINE_CONTEXT_REQUEST", 0, contextCalls.get())
                assertEquals("MODEL_PREFLIGHT_NO_WARMUP", 0, warmUpCalls.get())
                assertEquals("MODEL_PREFLIGHT_NO_ENGINE_REPLACEMENT", 0, closeCalls.get())
                assertTrue(failureField(f.service, "engine").get(f.service) === engine)
                assertFalse(f.service.loading.value)
                assertEquals(0, TranslationBusy.active.value)
                assertEquals("MODEL_PREFLIGHT_NO_PAGE_OR_METADATA_WRITE", before, pageSnapshot())
                f.assertOriginalAndPartialPreserved()
            }

            // Invalid provider configuration must still win before the model-presence check.
            f.settings.set(f.preferences.apiBase, "")
            val providerFailure = f.translator.translateSinglePageDetailed(f.chapterFile, f.page.name, FAILURE_METHOD)
            assertEquals(PageTranslator.SinglePageResult.NOT_TRANSLATED, providerFailure.result)
            assertFalse(providerFailure.displayChanged)
            assertEquals(TranslationFailureCode.PROVIDER_CONFIGURATION, providerFailure.failureCode)
            assertNoEngineWork()
            f.settings.set(f.preferences.apiBase, "https://translation.example/v1")
            val failure = f.translator.translateSinglePageDetailed(f.chapterFile, f.page.name, FAILURE_METHOD)
            assertEquals(PageTranslator.SinglePageResult.NOT_TRANSLATED, failure.result)
            assertFalse(failure.displayChanged)
            assertEquals(TranslationFailureCode.MODEL_UNAVAILABLE, failure.failureCode)
            assertNoEngineWork()

            val loader = object : PageLoader() {
                override var isLocal = false
                override suspend fun getPages(): List<ReaderPage> = emptyList()
            }
            val chapter = ReaderChapter(f.chapter).apply { pageLoader = loader }
            val selected = ReaderPage(0).apply {
                this.chapter = chapter
                status = Page.State.Ready
            }
            val neighbor = ReaderPage(1).apply { this.chapter = chapter }
            val stored = OnlineTranslatedPageLoader.StoredPage(
                f.chapterFile,
                requireNotNull(UniFile.fromFile(f.page)),
            )
            val requests = AtomicInteger()
            val retryEntered = CompletableDeferred<Unit>()
            val releaseRetry = CompletableDeferred<Unit>()
            val controllerJob = SupervisorJob()
            val controller = StoredPageTranslationController(
                owner = loader,
                owns = { it.chapter === chapter && (it === selected || it === neighbor) },
                identity = { if (it === selected) f.page.toURI().toString() else "neutral-neighbor" },
                resolve = { if (it === selected) stored else null },
                completed = { f.translator.isPageTranslated(it.chapterDir, requireNotNull(it.pageFile.name)) },
                translate = { page, manual ->
                    if (requests.incrementAndGet() == 2) {
                        check(manual)
                        retryEntered.complete(Unit)
                        releaseRetry.await()
                    }
                    f.translator.translateSinglePageDetailed(
                        page.chapterDir,
                        requireNotNull(page.pageFile.name),
                        FAILURE_METHOD,
                    )
                },
                refresh = { _, _ -> },
                scope = CoroutineScope(controllerJob + Dispatchers.IO),
            )
            suspend fun terminal(version: Long, stage: OnlineTranslatedPageLoader.Stage) = withTimeout(5_000) {
                requireNotNull(
                    controller.progress.first {
                        it != null && it.page === selected && it.retryVersion == version && it.stage == stage
                    },
                )
            }
            try {
                controller.select(selected, translate = true, retryVersion = 1)
                val first = terminal(1, OnlineTranslatedPageLoader.Stage.FAILED)
                assertEquals(PageTranslator.SinglePageResult.NOT_TRANSLATED, first.result)
                assertEquals(TranslationFailureCode.MODEL_UNAVAILABLE, first.failureCode)
                assertNoEngineWork()

                controller.select(neighbor, translate = false)
                failureAwait { controller.progress.value == null }
                controller.select(selected, translate = true, retryVersion = 2)
                val replay = terminal(2, OnlineTranslatedPageLoader.Stage.FAILED)
                assertEquals(TranslationFailureCode.MODEL_UNAVAILABLE, replay.failureCode)
                assertTrue(replay.matchesSelection(selected, 2, loader, chapter, chapter))
                assertFalse(first.matchesSelection(selected, 2, loader, chapter, chapter))
                assertEquals("MODEL_PREFLIGHT_CACHED_FAILURE_DOES_NOT_REPROCESS", 1, requests.get())
                assertNoEngineWork()

                missingModel.writeBytes(modelBytes)
                assertTrue(TranslationEngineConfig.modelsResolvable(f.context))
                controller.select(selected, translate = true, explicitRetry = true, retryVersion = 3)
                withTimeout(5_000) { retryEntered.await() }
                val active = requireNotNull(controller.progress.value)
                assertEquals(OnlineTranslatedPageLoader.Stage.TRANSLATING, active.stage)
                assertEquals(3L, active.retryVersion)
                assertEquals("MODEL_PREFLIGHT_RETRY_CLEARS_OLD_CAUSE", null, active.failureCode)
                assertNoEngineWork()
                releaseRetry.complete(Unit)
                val retried = terminal(3, OnlineTranslatedPageLoader.Stage.FINISHED)
                assertEquals(PageTranslator.SinglePageResult.SKIPPED, retried.result)
                assertEquals(null, retried.failureCode)
                assertEquals("MODEL_PREFLIGHT_RESTORED_MODEL_REACHES_ENGINE_ONCE", 1, engineCalls.get())
                assertTrue(contextCalls.get() > 0)
                assertEquals(0, warmUpCalls.get())
                assertEquals(0, closeCalls.get())
                assertTrue(failureField(f.service, "engine").get(f.service) === engine)
                f.assertOriginalAndPartialPreserved()

                controller.select(neighbor, translate = false)
                failureAwait { controller.progress.value == null }
                controller.select(selected, translate = true, retryVersion = 4)
                val clearedReplay = terminal(4, OnlineTranslatedPageLoader.Stage.FINISHED)
                assertEquals(PageTranslator.SinglePageResult.SKIPPED, clearedReplay.result)
                assertEquals("MODEL_PREFLIGHT_OLD_FAILURE_NOT_RESURRECTED", null, clearedReplay.failureCode)
                assertEquals(2, requests.get())
                assertEquals(1, engineCalls.get())
                f.assertOriginalAndPartialPreserved()
            } finally {
                withContext(NonCancellable) {
                    releaseRetry.complete(Unit)
                    controller.recycle()
                    withTimeout(10_000) { controllerJob.cancelAndJoin() }
                    loader.recycle()
                }
            }
        }
    }

    @Test(timeout = 120_000)
    fun sameExceptionClassKeepsDistinctTypedCodesInChapterDiagnostics(): Unit = runBlocking {
        withTranslationFailureFixture { f ->
            for (postProcess in listOf(false, true)) {
                val expected = if (postProcess) {
                    TranslationFailureCode.UNKNOWN
                } else {
                    TranslationFailureCode.SERVER_RESPONSE
                }
                FailureLoopbackServer(200, validResponse = true, duplicateResponseIds = !postProcess).use { server ->
                    val engine = FailureHttpEngine(
                        server,
                        FAILURE_QUERIES,
                        postProcessFailure = postProcess,
                        postProcessError = IllegalArgumentException(FAILURE_POSTPROCESS_CANARY),
                    )
                    f.install(engine)
                    val result = f.translator.translateChapterDetailed(f.chapterFile, FAILURE_METHOD)
                    server.assertRequests(FAILURE_QUERIES)
                    assertEquals(expected, result.failureCode)
                    assertEquals(1, engine.calls)
                    assertEquals(
                        listOf("${f.page.name}\tIllegalArgumentException\t[failure=${expected.wireValue}]"),
                        File(f.page.parentFile, ".yakuyomi_errors.txt").readLines(),
                    )
                    f.assertOriginalAndPartialPreserved()
                    f.service.shutdown()
                }
            }
        }
    }

    @Test(timeout = 120_000)
    fun singlePageDiagnosticRetainsTypedCodeAndLegacyLineBytes(): Unit = runBlocking {
        withTranslationFailureFixture { f ->
            FailureLoopbackServer(200, validResponse = true, duplicateResponseIds = true).use { server ->
                val engine = FailureHttpEngine(server, FAILURE_QUERIES)
                f.install(engine)
                val result = f.translator.translateSinglePageDetailed(
                    f.chapterFile,
                    f.page.name,
                    FAILURE_METHOD,
                )
                server.assertRequests(FAILURE_QUERIES)
                assertEquals(TranslationFailureCode.SERVER_RESPONSE, result.failureCode)
                val diagnostic = File(f.page.parentFile, ".yakuyomi_errors.txt").readText()
                assertEquals("${f.page.name}\tIllegalArgumentException\t[failure=server_response]", diagnostic)
                assertFalse(diagnostic.contains(FAILURE_CANARY))
                assertFalse(diagnostic.contains(FAILURE_POSTPROCESS_CANARY))
                assertFalse(diagnostic.contains(FAILURE_QUERIES.first()))
                f.assertOriginalAndPartialPreserved()
                f.service.shutdown()
            }
            f.install(object : TranslationEngine {
                override val translationContext = failureContext
                override suspend fun translatePage(page: Bitmap): PageResult =
                    PageResult.Failed("legacy neutral reason")
                override fun warmUp() = Unit
                override fun close() = Unit
            })
            val legacy = f.translator.translateSinglePageDetailed(f.chapterFile, f.page.name, FAILURE_METHOD)
            assertEquals(TranslationFailureCode.UNKNOWN, legacy.failureCode)
            assertArrayEquals(
                "${f.page.name}\tlegacy neutral reason".toByteArray(),
                File(f.page.parentFile, ".yakuyomi_errors.txt").readBytes(),
            )
            f.assertOriginalAndPartialPreserved()
        }
    }

    @Test(timeout = 120_000)
    fun actualHttpFailuresReachDetailedChapterResultWithoutCompletingOrReplacingThePage(): Unit = runBlocking {
        withTranslationFailureFixture { f ->
            for ((status, expected, postProcessFailure) in listOf(
                Triple(401, TranslationFailureCode.SERVER_AUTH, false),
                Triple(403, TranslationFailureCode.SERVER_AUTH, false),
                Triple(429, TranslationFailureCode.SERVER_RATE_LIMIT, false),
                Triple(503, TranslationFailureCode.SERVER_HTTP, false),
                Triple(200, TranslationFailureCode.SERVER_RESPONSE, false),
                Triple(200, TranslationFailureCode.UNKNOWN, true),
            )) {
                FailureLoopbackServer(status, validResponse = postProcessFailure).use { server ->
                    val engine = FailureHttpEngine(server, FAILURE_QUERIES, postProcessFailure = postProcessFailure)
                    f.install(engine)
                    val original = f.page.readBytes()
                    val result = f.translator.translateChapterDetailed(f.chapterFile, FAILURE_METHOD)
                    server.assertRequests(FAILURE_QUERIES)
                    assertEquals("FAILURE_HTTP_LOGICAL_PAGE_ATTEMPT", 1, engine.calls)
                    assertEquals("FAILURE_HTTP_CODE_$status", expected, result.failureCode)
                    assertEquals("FAILURE_HTTP_NO_COMPLETED_PAGE_$status", 0, result.translatedPages)
                    assertArrayEquals("FAILURE_HTTP_SOURCE_PRESERVED_$status", original, f.page.readBytes())
                    assertFalse(f.translator.isChapterTranslated(f.chapterFile))
                    f.service.shutdown()
                }
            }
        }
    }

    @Test(timeout = 60_000)
    fun concurrentDeletionsWaitForPreviouslyCancelledWorker(): Unit = runBlocking {
        withTranslationFailureFixture { f ->
            val release = f.retryAndHold { f.manager.translate(f.manga, listOf(f.chapter), method = FAILURE_METHOD) }
            try {
                val ids = listOf(f.chapter.id)
                f.manager.cancel(ids)
                assertTrue(f.manager.queueState.value.none { it.chapter.id in ids })
                f.manager.cancelActiveForDeletion(listOf(-1L))
                val deletions = List(2) { caller ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        f.manager.cancelActiveForDeletion(ids)
                        if (caller == 0) assertTrue(f.page.delete())
                    }
                }
                try {
                    assertTrue(deletions.none { it.isCompleted })
                    assertTrue(f.page.isFile)
                } finally {
                    release.complete(Unit)
                }
                withTimeout(10_000) { deletions.forEach { it.await() } }
                assertFalse(f.page.exists())
            } finally {
                release.complete(Unit)
            }
        }
    }

    @Test(timeout = 120_000)
    fun actualHttpCausePersistsThroughQueueAndStoreAndPublicRetryClearsIt(): Unit = runBlocking {
        withTranslationFailureFixture { f ->
            FailureLoopbackServer(401).use { server ->
                f.installAndRun(FailureHttpEngine(server, FAILURE_QUERIES)) {
                    f.manager.translate(f.manga, listOf(f.chapter), method = FAILURE_METHOD)
                }
                f.awaitError(TranslationFailureCode.SERVER_AUTH)
                server.assertRequests(FAILURE_QUERIES)
                f.joinDrain()
                assertEquals(
                    "FAILURE_QUEUE_STORE_CODE",
                    TranslationFailureCode.SERVER_AUTH,
                    f.store.restore().single().failureCode,
                )
                val raw = requireNotNull(f.queuePreferences.getString("0", null))
                assertFalse("FAILURE_STORE_NEVER_PERSISTS_PROVIDER_BODY", raw.contains(FAILURE_CANARY))
                assertFalse("FAILURE_STORE_NEVER_PERSISTS_OCR_TEXT", raw.contains(FAILURE_QUERIES.first()))
                assertEquals("server_auth", JSONObject(raw).getString("failureCode"))
                val unknown = JSONObject(raw).put("failureCode", "future_neutral_failure").toString()
                check(f.queuePreferences.edit().putString("0", unknown).commit())
                assertEquals(
                    "FAILURE_STORE_UNKNOWN_WIRE",
                    TranslationFailureCode.UNKNOWN,
                    f.store.restore().single().failureCode,
                )
                val legacy = JSONObject(raw).apply { remove("failureCode") }.toString()
                check(f.queuePreferences.edit().putString("0", legacy).commit())
                assertEquals("FAILURE_STORE_LEGACY_WIRE", null, f.store.restore().single().failureCode)
                check(f.queuePreferences.edit().putString("0", raw).commit())
                f.assertOriginalAndPartialPreserved()
                f.retryAndHold { f.manager.retry(listOf(f.chapter.id)) }
                assertEquals("FAILURE_PUBLIC_RETRY_CLEARS_CAUSE", null, f.manager.queueState.value.single().failureCode)
                assertEquals("FAILURE_PUBLIC_RETRY_PERSISTS_CLEAR", null, f.store.restore().single().failureCode)
                f.assertOriginalAndPartialPreserved()
            }
        }
    }

    @Test(timeout = 120_000)
    fun failedHttpResumePreservesPartialOutputOriginalAndPreviouslySuccessfulRegion(): Unit = runBlocking {
        withTranslationFailureFixture { f ->
            f.install(PartialSeedEngine())
            val seeded = f.translator.translateChapterDetailed(f.chapterFile, FAILURE_METHOD)
            assertEquals("FAILURE_PARTIAL_SEED", TranslationFailureCode.OCR_PENDING, seeded.failureCode)
            assertTrue(f.translator.hasPartialProgress(f.chapterFile))
            assertFalse(f.translator.isChapterTranslated(f.chapterFile))
            val before = f.protectedHashes()
            f.service.shutdown()
            FailureLoopbackServer(401).use { server ->
                val engine = FailureHttpEngine(server, listOf(FAILURE_QUERIES.last()), expectedResume = true)
                f.install(engine)
                val failed = f.translator.translateChapterDetailed(f.chapterFile, FAILURE_METHOD)
                server.assertRequests(listOf(FAILURE_QUERIES.last()))
                assertEquals("FAILURE_PARTIAL_HTTP_CAUSE", TranslationFailureCode.SERVER_AUTH, failed.failureCode)
                assertEquals("FAILURE_PARTIAL_RESUME_PATH", 1, engine.resumes)
                assertEquals("FAILURE_PARTIAL_EXACT_MATERIALS", before, f.protectedHashes())
                assertFalse(f.translator.isChapterTranslated(f.chapterFile))
            }
        }
    }
}

internal const val FAILURE_METHOD = "boxfill"
internal const val FAILURE_CANARY = "neutral-provider-body-must-never-be-persisted"
private const val FAILURE_POSTPROCESS_CANARY = "neutral-postprocess-marker-must-not-be-displayed"
internal val FAILURE_QUERIES = listOf("合成の第一文です。", "合成の第二文です。")
internal val failureContext: TranslationContext = TranslationContext.fromTranslator(
    TranslatorConfig(fromLangName = "Japanese", toLangName = "Korean", sampleSource = "", sampleTarget = ""),
)

internal suspend fun withTranslationFailureFixture(
    onClosed: (() -> Unit)? = null,
    chapterList: Boolean = false,
    block: suspend (TranslationFailureFixture) -> Unit,
) {
    val target = InstrumentationRegistry.getInstrumentation().targetContext
    check(target.packageName == "app.yomitori.yakuyomi.audit") { "Isolated audit package required" }
    check(InstrumentationRegistry.getArguments().getString("translationFailureAudit") == "true") {
        "Explicit -e translationFailureAudit true is required before queue, settings, DB or file mutation"
    }
    val fixture = TranslationFailureFixture(target)
    var failure: Throwable? = null
    try {
        fixture.prepare(chapterList)
        block(fixture)
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        withContext(NonCancellable) {
            try {
                fixture.close()
                onClosed?.invoke()
            } catch (cleanup: Throwable) {
                if (failure == null) throw cleanup else failure.addSuppressed(cleanup)
            }
        }
    }
}

internal class TranslationFailureFixture(val target: Context) {
    val manager: TranslationManager = Injekt.get()
    val service: TranslationEngineService = Injekt.get()
    val preferences: TranslationPreferences = Injekt.get()
    val settings = OnlineReaderSettings(target)
    private val uuid = UUID.randomUUID().toString()
    private val prefix = "translation-failure-$uuid"
    private val root = File(target.cacheDir, prefix)
    private val privatePreferences = mutableSetOf<String>()
    private val files = File(root, "files")
    private val cache = File(root, "cache")
    val context = object : ContextWrapper(target) {
        override fun getFilesDir(): File = files
        override fun getCacheDir(): File = cache
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val isolated = "$prefix-$name"
            privatePreferences += isolated
            return target.getSharedPreferences(isolated, mode)
        }
    }
    lateinit var translator: PageTranslator
    lateinit var store: TranslationStore
    lateinit var manga: Manga
    lateinit var chapter: Chapter
    lateinit var page: File
    lateinit var chapterFile: UniFile
    val queuePreferences get() = context.getSharedPreferences("active_translations", Context.MODE_PRIVATE)
    private var badgeServer: OnlineReaderFixtureServer? = null
    private val source: Source get() = badgeServer?.source ?: stubSource
    private val stubSource = StubSource(
        (uuid.hashCode().toLong() and 0x7fffffff) + 10_000_000,
        "all",
        "Neutral failure $uuid",
    )
    private var registration: OnlineReaderSourceRegistration? = null
    private var ownedStorage: StorageManager? = null
    private lateinit var provider: DownloadProvider
    private val replaced = mutableListOf<Triple<Any, String, Any?>>()
    private var restoreStorage: (() -> Unit)? = null
    private val releases = mutableListOf<CompletableDeferred<Unit>>()
    private var mangaId: Long? = null
    private var chapterId: Long? = null
    private var oldPools: Pair<Boolean, Boolean>? = null
    private var beforeWork: Map<String, Set<UUID>> = emptyMap()
    private var initialOriginal: ByteArray? = null

    suspend fun prepare(chapterList: Boolean) {
        failureAwait { failureField(manager, "restored").getBoolean(manager) }
        check(manager.queueState.value.isEmpty() && Injekt.get<DownloadManager>().queueState.value.isEmpty())
        check(TranslationBusy.active.value == 0 && !service.warm.value && !service.loading.value)
        check(failureField(service, "engine").get(service) == null)
        val existing = TranslationStore(target)
        check(existing.restore().isEmpty())
        val marks = existing.restorePendingMarks(Long.MIN_VALUE)
        check(marks.translate.isEmpty() && marks.night.isEmpty())
        val work = WorkManager.getInstance(target)
        beforeWork = FAILURE_TAGS.associateWith { tag ->
            work.getWorkInfosByTag(tag).get(5, TimeUnit.SECONDS).also {
                check(it.all { info -> info.state.isFinished })
            }.map { it.id }.toSet()
        }
        check(root.parentFile.canonicalFile == target.cacheDir.canonicalFile && root.mkdir())
        check(files.mkdir() && cache.mkdir())
        settings.set(preferences.liveTranslate, false)
        settings.set(preferences.translationEnabled, false)
        settings.set(preferences.nightReadEnabled, false)
        settings.set(preferences.keepMaterials, true)
        settings.set(preferences.inpaintMethod, FAILURE_METHOD)
        settings.set(preferences.translationMasterEnabled, true)
        settings.set(preferences.provider, "custom")
        settings.set(preferences.apiBase, "https://translation.example/v1")
        settings.set(preferences.model, "neutral-failure-fixture")
        oldPools = manager.isTranslatePaused.value to manager.isNightPaused.value
        val models = File(files, "models").apply { check(mkdir()) }
        for (name in listOf("dbnet_detect.ncnn", "ocr_48px_ctc.ncnn", "aot")) {
            File(models, "$name.param").writeBytes(byteArrayOf(0))
            File(models, "$name.bin").writeBytes(byteArrayOf(0))
        }
        val modelStorage = StoragePreferences(folder(root, ""), InMemoryPreferenceStore())
        val previousStorage = TranslationEngineConfig.storagePreferencesOverride
        restoreStorage = { TranslationEngineConfig.storagePreferencesOverride = previousStorage }
        TranslationEngineConfig.storagePreferencesOverride = modelStorage
        check(TranslationEngineConfig.modelsResolvable(context))
        val storageRoot = File(root, "storage").apply { check(mkdir()) }
        val storage = StorageManager(context, StoragePreferences(folder(storageRoot), InMemoryPreferenceStore()))
        ownedStorage = storage
        provider = DownloadProvider(context, storage, LibraryPreferences(InMemoryPreferenceStore()))
        store = TranslationStore(context)
        translator = PageTranslator(context).also {
            failureField(it, "statsStore").set(it, TranslationStatsStore(context))
        }
        replace(manager, "downloadProvider", provider)
        replace(manager, "translationStore", store)
        replace(manager, "pageTranslator", translator)
        withTimeout(10_000) { Injekt.get<SourceManager>().isInitialized.first { it } }
        if (chapterList) {
            badgeServer = OnlineReaderFixtureServer(listOf(failureEncoded(Color.WHITE)))
        }
        registration = OnlineReaderSourceRegistration(Injekt.get(), source)
        manga = Injekt.get<MangaRepository>().insertNetworkManga(
            listOf(
                Manga.create().copy(
                    source = source.id,
                    url = "/neutral/$uuid",
                    title = "Neutral failure $uuid",
                    initialized = chapterList,
                ),
            ),
        ).single().also { mangaId = it.id }
        chapter = Injekt.get<ChapterRepository>().addAll(
            listOf(
                Chapter.create().copy(
                    mangaId = manga.id,
                    name = "Synthetic failure chapter",
                    url = "/neutral/chapter",
                ),
            ),
        ).single().also { chapterId = it.id }
        val directory = File(
            storageRoot,
            "downloads/${provider.getSourceDirName(source)}/${provider.getMangaDirName(manga.title)}/" +
                provider.getChapterDirName(chapter.name, chapter.scanlator, chapter.url),
        ).apply { check(mkdirs()) }
        chapterFile = requireNotNull(UniFile.fromFile(directory))
        initialOriginal = failureEncoded(Color.WHITE)
        page = File(directory, "001.png").apply { writeBytes(requireNotNull(initialOriginal)) }
    }

    suspend fun withDownloadedChapter(file: File, block: suspend () -> Unit) {
        val downloads = Injekt.get<DownloadManager>()
        val field = failureField(downloads, "cache")
        val previous = field.get(downloads)
        val cache = DownloadCache(context, provider, storageManager = requireNotNull(ownedStorage))
        try {
            field.set(downloads, cache)
            cache.addChapter(
                if (file.isDirectory) file.name else file.nameWithoutExtension,
                requireNotNull(UniFile.fromFile(file.parentFile)),
                manga,
                requireNotNull(UniFile.fromFile(file)),
            )
            failureAwait {
                downloads.isChapterDownloaded(chapter.name, chapter.scanlator, chapter.url, manga.title, manga.source)
            }
            block()
            check(requireNotNull(badgeServer).requests.isEmpty()) { "Downloaded chapter opened the source" }
        } finally {
            field.set(downloads, previous)
            val scope = failureField(cache, "scope").get(cache) as CoroutineScope
            withTimeout(10_000) { requireNotNull(scope.coroutineContext[Job]).cancelAndJoin() }
        }
    }

    fun install(engine: TranslationEngine) {
        check(failureField(service, "engine").get(service) == null) { "Previous owned engine must have settled" }
        val signature = service.javaClass.getDeclaredMethod(
            "configSignature",
            String::class.java,
            TranslationPreferences::class.java,
        ).apply { isAccessible = true }.invoke(service, FAILURE_METHOD, preferences.snapshot())
        failureField(service, "engine").set(service, engine)
        failureField(service, "builtSignature").set(service, signature)
        failureField(service, "warmedUp").setBoolean(service, true)
        @Suppress("UNCHECKED_CAST")
        (failureField(service, "_warm").get(service) as MutableStateFlow<Boolean>).value = true
    }

    suspend fun installAndRun(engine: TranslationEngine, action: () -> Unit) {
        val mutex = failureField(manager, "drainMutex").get(manager) as Mutex
        withTimeout(15_000) {
            mutex.withLock {
                install(engine)
                action()
            }
        }
    }

    suspend fun awaitError(code: TranslationFailureCode) {
        failureAwait {
            manager.queueState.value.singleOrNull()?.let {
                it.chapter.id == chapter.id && it.status == TranslationItem.Status.ERROR && it.failureCode == code
            } == true
        }
        failureAwait { queuePreferences.getString("0", null)?.contains(code.wireValue) == true }
    }

    suspend fun joinDrain() {
        withTimeout(15_000) { (failureField(manager, "drainMutex").get(manager) as Mutex).withLock { Unit } }
    }

    suspend fun retryAndHold(action: () -> Unit): CompletableDeferred<Unit> {
        joinDrain()
        service.shutdown()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>().also(releases::add)
        val engine = object : TranslationEngine {
            override val translationContext = failureContext
            override suspend fun translatePage(page: Bitmap): PageResult {
                entered.complete(Unit)
                release.await()
                return PageResult.Failed("Neutral held retry finished without a completion")
            }
            override suspend fun resumePage(original: Bitmap, analysis: PageAnalysis): PageResult =
                translatePage(original)
            override fun warmUp() = error("Native warmup is forbidden in scripted failure fixtures")
            override fun close() = Unit
        }
        val mutex = failureField(manager, "drainMutex").get(manager) as Mutex
        withTimeout(15_000) {
            mutex.withLock {
                install(engine)
                action()
                assertEquals(
                    "FAILURE_RETRY_QUEUED",
                    TranslationItem.Status.QUEUE,
                    manager.queueState.value.single().status,
                )
                assertEquals(
                    "FAILURE_RETRY_CAUSE_CLEAR_AT_ENQUEUE",
                    null,
                    manager.queueState.value.single().failureCode,
                )
            }
            entered.await()
        }
        assertEquals(
            "FAILURE_RETRY_ACTIVE",
            TranslationItem.Status.TRANSLATING,
            manager.queueState.value.single().status,
        )
        return release
    }

    suspend fun restoreLegacyError() {
        joinDrain()
        val legacy = JSONObject(requireNotNull(queuePreferences.getString("0", null))).apply {
            remove("failureCode")
        }.toString()
        manager.cancelPendingTranslation(chapter.id)
        failureAwait { manager.queueState.value.isEmpty() }
        joinDrain()
        check(queuePreferences.edit().putString("0", legacy).commit())
        failureField(manager, "restored").setBoolean(manager, false)
        manager.ensureRestored()
        failureAwait {
            manager.queueState.value.singleOrNull()?.let {
                it.status == TranslationItem.Status.ERROR && it.failureCode == null && it.chapter.id == chapter.id
            } == true
        }
    }

    fun protectedHashes(): Map<String, String> {
        val directory = File(requireNotNull(chapterFile.filePath))
        return directory.walkTopDown().filter {
            it.isFile && (it == page || it.relativeTo(directory).invariantSeparatorsPath.startsWith(".yakuyomi/"))
        }.associate { it.relativeTo(directory).invariantSeparatorsPath to failureSha(it.readBytes()) }
    }

    fun assertOriginalAndPartialPreserved() {
        assertArrayEquals("FAILURE_VISIBLE_ORIGINAL_RETAINED", initialOriginal, page.readBytes())
        val original = File(requireNotNull(chapterFile.filePath), ".yakuyomi/001.orig.png")
        if (original.exists()) assertArrayEquals("FAILURE_BACKUP_RETAINED", initialOriginal, original.readBytes())
        assertFalse("FAILURE_NEVER_COMPLETED", translator.isChapterTranslated(chapterFile))
    }

    suspend fun close() {
        try {
            closeFixture()
        } finally {
            restoreStorage?.invoke()
        }
    }

    private suspend fun closeFixture() {
        if (!root.exists()) return
        settings.set(preferences.translationMasterEnabled, false)
        chapterId?.let(manager::cancelPendingTranslation)
        releases.forEach { it.complete(Unit) }
        failureAwait {
            TranslationBusy.active.value == 0 && manager.queueState.value.none { it.chapter.id == chapterId }
        }
        joinDrain()
        service.shutdown()
        val work = WorkManager.getInstance(target)
        for (tag in FAILURE_TAGS) {
            work.getWorkInfosByTag(tag).get(5, TimeUnit.SECONDS)
                .filter { it.id !in beforeWork.getValue(tag) && !it.state.isFinished }
                .forEach { work.cancelWorkById(it.id).result.get(5, TimeUnit.SECONDS) }
        }
        failureAwait {
            FAILURE_TAGS.all { tag -> work.getWorkInfosByTag(tag).get(5, TimeUnit.SECONDS).all { it.state.isFinished } }
        }
        chapterId?.let { manager.forgetChapterOutputs(listOf(it)) }
        chapterId?.let { Injekt.get<ChapterRepository>().removeChaptersWithIds(listOf(it)) }
        mangaId?.let { id ->
            val own = Injekt.get<MangaRepository>().getMangaById(id)
            check(own.source == source.id && own.url == "/neutral/$uuid")
            val driver = Injekt.get<SqlDriver>()
            check(
                driver.execute(null, "DELETE FROM mangas WHERE _id = ? AND source = ? AND url = ?", 3) {
                    bindLong(0, id)
                    bindLong(1, source.id)
                    bindString(2, "/neutral/$uuid")
                }.await() == 1L,
            )
            driver.notifyListeners("mangas", "chapters", "history")
        }
        oldPools?.let { (translation, night) ->
            if (translation) manager.pause(false) else manager.resume(false)
            if (night) manager.pause(true) else manager.resume(true)
        }
        joinDrain()
        replaced.asReversed().forEach { (owner, name, previous) -> failureField(owner, name).set(owner, previous) }
        registration?.close()
        badgeServer?.close()
        ownedStorage?.let {
            val scope = failureField(it, "scope").get(it) as CoroutineScope
            withTimeout(10_000) { requireNotNull(scope.coroutineContext[Job]).cancelAndJoin() }
        }
        settings.close()
        for (name in privatePreferences) {
            check(target.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit())
            check(target.deleteSharedPreferences(name))
        }
        check(root.canonicalFile.parentFile == target.cacheDir.canonicalFile && root.name == prefix)
        check(root.deleteRecursively())
        assertFalse(
            target.getSystemService(NotificationManager::class.java).activeNotifications.any {
                it.id == Notifications.ID_TRANSLATION_PROGRESS
            },
        )
    }

    private fun replace(owner: Any, name: String, value: Any) {
        val field = failureField(owner, name)
        replaced += Triple(owner, name, field.get(owner))
        field.set(owner, value)
    }

    private fun folder(directory: File, path: String = Uri.fromFile(directory).toString()) = object : FolderProvider {
        override fun directory(): File = directory
        override fun path(): String = path
    }
}

internal class FailureHttpEngine(
    private val server: FailureLoopbackServer,
    private val queries: List<String>,
    private val expectedResume: Boolean = false,
    private val postProcessFailure: Boolean = false,
    private val postProcessError: Exception? = null,
    private val successfulResult: ((List<String>) -> PageResult)? = null,
    private val beforeAttempt: (suspend () -> Unit)? = null,
) : TranslationEngine {
    override val translationContext = failureContext
    var calls = 0
    var resumes = 0
    private suspend fun attempt(): PageResult {
        calls++
        beforeAttempt?.invoke()
        val result = LlmTranslator(
            "",
            TranslatorConfig(
                provider = "custom",
                apiBase = server.url,
                model = "neutral-failure-fixture",
                fromLangName = "Japanese",
                toLangName = "Korean",
                sampleSource = "",
                sampleTarget = "",
            ),
            postProcess = if (postProcessFailure) {
                { _: String -> throw (postProcessError ?: UnknownHostException(FAILURE_POSTPROCESS_CANARY)) }
            } else {
                null
            },
        ).use { translator -> translator.translateDetailed(queries) }
        if (result.error == null) {
            check(result.failure == null)
            return checkNotNull(successfulResult) {
                "Unexpected successful failure-fixture response"
            }(result.translations)
        }
        check(result.error != null && result.failure != null)
        check(result.raw == null && !requireNotNull(result.error).contains(FAILURE_CANARY))
        check(!requireNotNull(result.error).contains(FAILURE_POSTPROCESS_CANARY))
        return PageResult.Failed(requireNotNull(result.error), result.failure)
    }
    override suspend fun translatePage(page: Bitmap): PageResult {
        check(!expectedResume)
        return attempt()
    }
    override suspend fun resumePage(original: Bitmap, analysis: PageAnalysis): PageResult {
        check(expectedResume)
        resumes++
        check(analysis.progress?.regions?.first()?.translatedText == "이미 성공한 합성 번역")
        return attempt()
    }
    override fun warmUp() = error("Native warmup is forbidden in scripted failure fixtures")
    override fun close() = Unit
}

private class PartialSeedEngine : TranslationEngine {
    override val translationContext = failureContext
    override suspend fun translatePage(page: Bitmap): PageResult {
        val progress = PageProgress(
            32,
            32,
            (0..1).map { id ->
                RegionProgress(
                    id,
                    if (id == 0) RegionState.TRANSLATED else RegionState.OCR_PENDING,
                    listOf(
                        OcrLineProgress(
                            listOf(Pt(0f, 0f), Pt(16f, 0f), Pt(16f, 16f), Pt(0f, 16f)),
                            1f,
                            "h",
                            if (id == 0) FAILURE_QUERIES.first() else "",
                        ),
                    ),
                    "h",
                    translatedText = if (id == 0) "이미 성공한 합성 번역" else "",
                )
            },
        )
        val mask = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val output = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        return PageResult.Partial(
            output,
            PageStats(2, 2, 1, 0, 0, 0, 0, 0),
            PageAnalysis(mask, progress.toTextRegions(), progress),
        )
    }
    override suspend fun resumePage(original: Bitmap, analysis: PageAnalysis): PageResult = error("Seed only")
    override fun warmUp() = error("Native warmup is forbidden")
    override fun close() = Unit
}

/** Finite loopback script. Retries are physical requests for one logical engine/page attempt. */
internal class FailureLoopbackServer(
    private val status: Int,
    private val validResponse: Boolean = false,
    private val duplicateResponseIds: Boolean = false,
    private val finishReason: String = "stop",
) : AutoCloseable {
    private val expected = if (status == 503) 2 else 1
    private val listener = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
    private val failure = AtomicReference<Throwable?>()
    private val activeSocket = AtomicReference<Socket?>()
    private val finished = CountDownLatch(1)
    private val requests = mutableListOf<ByteArray>()
    private val requestMethods = mutableListOf<String>()
    val url = "http://127.0.0.1:${listener.localPort}/v1/chat/completions"
    private val worker = thread(name = "translation-failure-loopback", isDaemon = true) {
        try {
            repeat(expected) {
                listener.soTimeout = 15_000
                listener.accept().use { socket ->
                    activeSocket.set(socket)
                    socket.soTimeout = 15_000
                    val input = socket.getInputStream()
                    val header = ByteArrayOutputStream()
                    while (!header.toString("US-ASCII").endsWith("\r\n\r\n")) {
                        check(header.size() < 16_384)
                        val next = input.read()
                        check(next >= 0)
                        header.write(next)
                    }
                    val length = Regex("(?im)^Content-Length: ([0-9]+)\\r?$")
                        .find(header.toString("US-ASCII"))?.groupValues?.get(1)?.toInt() ?: error("No bounded body")
                    check(length in 1..131_072)
                    val body = ByteArray(length)
                    var offset = 0
                    while (offset < body.size) {
                        val read = input.read(body, offset, body.size - offset)
                        check(read > 0)
                        offset += read
                    }
                    synchronized(requests) {
                        requests += body
                        requestMethods += header.toString("US-ASCII").lineSequence().first().substringBefore(' ')
                    }
                    val reply = when {
                        validResponse -> JSONObject().put(
                            "choices",
                            JSONArray().put(
                                JSONObject().put("finish_reason", finishReason).put(
                                    "message",
                                    JSONObject().put(
                                        "content",
                                        if (duplicateResponseIds) {
                                            "<|1|>합성 첫 문장입니다.\n<|1|>합성 둘째 문장입니다."
                                        } else {
                                            "<|1|>합성 첫 문장입니다.\n<|2|>합성 둘째 문장입니다."
                                        },
                                    ),
                                ),
                            ),
                        ).toString()
                        status == 200 -> "{\"choices\":[]}"
                        else -> JSONObject().put("error", JSONObject().put("message", FAILURE_CANARY)).toString()
                    }
                    val bytes = reply.toByteArray()
                    socket.getOutputStream().apply {
                        write(
                            (
                                "HTTP/1.1 $status Synthetic\r\nContent-Type: application/json\r\n" +
                                    "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
                                ).toByteArray(),
                        )
                        write(bytes)
                        flush()
                    }
                }
                activeSocket.set(null)
            }
        } catch (error: Throwable) {
            failure.set(error)
        } finally {
            finished.countDown()
        }
    }

    fun assertRequests(queries: List<String>) {
        check(finished.await(5, TimeUnit.SECONDS)) { "Loopback script did not finish" }
        failure.get()?.let { throw AssertionError("Loopback fixture failed", it) }
        val actual = synchronized(requests) { requests.toList() }
        assertEquals("FAILURE_PHYSICAL_REQUESTS", expected, actual.size)
        assertEquals(
            "FAILURE_ONLY_POST_REQUESTS",
            List(expected) {
                "POST"
            },
            synchronized(requests) { requestMethods.toList() },
        )
        actual.forEach { body ->
            val request = JSONObject(body.toString(Charsets.UTF_8))
            val messages = request.getJSONArray("messages")
            assertEquals("FAILURE_NO_MULTIMODAL_MESSAGES", 2, messages.length())
            for (index in 0 until messages.length()) assertTrue(messages.getJSONObject(index).get("content") is String)
            val regions = JSONArray(messages.getJSONObject(messages.length() - 1).getString("content"))
            assertEquals("FAILURE_WHOLE_PAGE_REGION_COUNT", queries.size, regions.length())
            for (index in queries.indices) {
                val region = regions.getJSONObject(index)
                assertEquals(setOf("id", "text"), region.keys().asSequence().toSet())
                assertEquals(index + 1, region.getInt("id"))
                assertEquals(queries[index], region.getString("text"))
            }
        }
        if (expected == 2) assertArrayEquals("FAILURE_IDENTICAL_PHYSICAL_RETRY", actual[0], actual[1])
    }

    override fun close() {
        listener.close()
        activeSocket.getAndSet(null)?.close()
        worker.join(3000)
        check(!worker.isAlive) { "Own loopback thread did not stop" }
    }
}

internal val FAILURE_TAGS = listOf("Translator", "TranslatorHeartbeat")
internal fun failureField(owner: Any, name: String) = owner.javaClass.getDeclaredField(name).apply {
    isAccessible = true
}
internal suspend fun failureAwait(condition: () -> Boolean) = withTimeout(20_000) {
    while (!condition()) delay(20)
}
internal fun failureSha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it) }
internal fun failureEncoded(color: Int, format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG): ByteArray {
    val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
    return try {
        ByteArrayOutputStream().use {
            check(bitmap.compress(format, 100, it))
            it.toByteArray()
        }
    } finally {
        bitmap.recycle()
    }
}
