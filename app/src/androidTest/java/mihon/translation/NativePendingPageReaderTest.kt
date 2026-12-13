package mihon.translation

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import android.view.Display
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.translation.OcrProgressCodec
import eu.kanade.tachiyomi.data.translation.OriginalMaterial
import eu.kanade.tachiyomi.data.translation.PageDiagnosticGeometryStatus
import eu.kanade.tachiyomi.data.translation.PageDiagnosticRegionState
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.PartialPageStore
import eu.kanade.tachiyomi.data.translation.StoredTranslationContext
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.OnlineTranslatedPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.ui.reader.viewer.GestureDetectorWithLongTap
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderButton
import eu.kanade.tachiyomi.ui.reader.viewer.pager.Pager
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerPageHolder
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerViewer
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerViewerAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import li.joye.yakuyomi.engine.AnalysisRgb
import li.joye.yakuyomi.engine.Detector
import li.joye.yakuyomi.engine.Grouping
import li.joye.yakuyomi.engine.Inpainter
import li.joye.yakuyomi.engine.InternalEngineApi
import li.joye.yakuyomi.engine.LlmTranslator
import li.joye.yakuyomi.engine.Ocr
import li.joye.yakuyomi.engine.OcrRecognizer
import li.joye.yakuyomi.engine.OcrSelectionDiagnostics
import li.joye.yakuyomi.engine.PageProgress
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.Pipeline
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.RegionProgress
import li.joye.yakuyomi.engine.RegionState
import li.joye.yakuyomi.engine.TextLine
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Explicit saved-partial Reader integration, with neutral downloaded input and a real translation server.
 * Reuses the isolated test-only scope and resource-preserving client observation; no product override.
 * Native seed deliberately blanks one recognized line; actual Reader uses a new default factory.
 * Explicit real-server opt-in. No scripted Reader engine or translation response is installed.
 * HTTP events and distinct payloads are evidence, not direct logical translateDetailed entry counts.
 * The first seed read is intentionally incomplete; Reader inference itself is the default native factory.
 */
@OptIn(InternalEngineApi::class)
@RunWith(AndroidJUnit4::class)
class NativePendingPageReaderTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test
    fun nativePendingJournalResumesOnlyUnreadLineThroughRealReaderMenuAndLiveServer(): Unit = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        check(arguments.getString("nativePendingPageReaderLive") == "true") {
            "EXPLICIT_PENDING_READER_OPT_IN_REQUIRED"
        }
        check(arguments.getString("configureTranslation") in listOf(null, "false")) {
            "PERSISTENT_CONFIGURATION_NOT_ALLOWED"
        }
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS) { "ARM64_PROCESS_REQUIRED" }
        val runId = arguments.getString("nativePendingPageReaderLiveRunId").orEmpty()
        check(runId.matches(Regex(UUID_PATTERN)) && UUID.fromString(runId).toString() == runId) {
            "CANONICAL_RUN_UUID_REQUIRED"
        }
        val base = arguments.getString("liveTranslationBase").orEmpty()
        val model = arguments.getString("liveTranslationModel").orEmpty()
        val endpoint = runCatching { URI(base).parseServerAuthority() }.getOrNull()
        check(
            base.isNotBlank() && base.length <= 2048 &&
                base.none { it.isISOControl() || it.isWhitespace() } &&
                endpoint != null && endpoint.scheme in setOf("http", "https") &&
                !endpoint.host.isNullOrBlank(),
        ) { "EXPLICIT_LIVE_BASE_REQUIRED" }
        check(
            endpoint.rawUserInfo == null && endpoint.rawQuery == null && endpoint.rawFragment == null &&
                (endpoint.port == -1 || endpoint.port in 1..65535) &&
                endpoint.path.none(Char::isISOControl),
        ) { "CREDENTIAL_FREE_LIVE_BASE_REQUIRED" }
        check(model.isNotBlank() && model.length <= 256 && model.none(Char::isISOControl)) {
            "EXPLICIT_LIVE_MODEL_REQUIRED"
        }

        val reportOwner = NativePendingReportOwner.create(context, runId)
        val scope = OnlineReaderFlowScope(context)
        val collector = OcrSelectionDiagnostics(16, 4096, captureInputGeometry = true)
        val storedInputs = CopyOnWriteArrayList<StoredInput>()
        val capture = TranslationEngineService.DiagnosticCapture(collector) { bitmap, resume ->
            // Bounded hashes only: do not retain borrowed Bitmap references.
            val before = bitmapFact(bitmap)
            storedInputs += StoredInput(resume, before)
            check(bitmapFact(bitmap) == before) { "BORROWED_INPUT_CHANGED_DURING_OBSERVATION" }
        }
        val seedObserver = PayloadObserver()
        val readerObserver = PayloadObserver()
        var seedTransport: ObservedOwnedLlmClient? = null
        var readerTransport: ObservedOwnedLlmClient? = null
        var expectedOriginalFact: BitmapFact? = null
        var seed: Seed? = null
        var failure: Throwable? = null
        var scopeClosed = false
        val report = JSONObject().put("schemaVersion", 1).put("runId", runId)
            .put("sessionUuid", scope.uuid.toString()).put("passed", false).put("finalized", false)
            .put("nativeOcr", true).put("externalTranslationServer", true).put("actualReaderActivity", true)
            .put("forcedSeedBlank", true).put("readerPrewarmed", true).put("coldLatencyMeasured", false)
            .put("logicalTranslationEntryCallsMeasured", false).put("httpRetryCountMeasured", false)
            .put("userSettingWrites", 0).put("apiCredentialOverrides", 0).put("apiKeyUsed", false)
            .put("baseSha256", nativePendingSha(base.toByteArray()))
            .put("modelSha256", nativePendingSha(model.toByteArray()))
        fun status(phase: String) = instrumentation.sendStatus(
            2,
            Bundle().apply {
                putString(
                    "nativePendingPageReaderLiveProgress",
                    JSONObject().put("runId", runId)
                        .put("sessionUuid", scope.uuid.toString()).put("phase", phase).toString(),
                )
            },
        )
        try {
            reportOwner.checkpoint(report)
            status("PREPARE")
            scope.prepare(diagnosticCapture = capture)
            configurePrivateProfile(scope, base, model)
            check(scope.engine.isReady()) { "PRIVATE_ENGINE_NOT_READY" }
            val fixtureBytes = neutralFixturePng()
            val fixture = scope.openServer(listOf(fixtureBytes))
            val source = fixture.source
            val repository = Injekt.get<MangaRepository>()
            val manga = repository.insertNetworkManga(
                listOf(
                    Manga.create().copy(
                        source = source.id,
                        url = "/fixture/" + scope.uuid,
                        title = "Online reader synthetic " + scope.uuid,
                        initialized = true,
                    ),
                ),
            ).single()
            scope.recordManga(manga)
            val chapter = Injekt.get<ChapterRepository>().addAll(
                listOf(
                    Chapter.create().copy(
                        mangaId = manga.id,
                        url = "/chapter",
                        name = "Fixture",
                        chapterNumber = 1.0,
                    ),
                ),
            ).single()
            scope.recordOwned(manga, chapter)
            repository.update(
                MangaUpdate(
                    manga.id,
                    viewerFlags = (
                        ReadingMode.LEFT_TO_RIGHT.flagValue or ReaderOrientation.LOCKED_PORTRAIT.flagValue
                        ).toLong(),
                ),
            )
            fun requireIdleQueues() {
                check(fixture.failure == null) { "NEUTRAL_DOWNLOAD_FIXTURE_FAILED" }
                check(
                    scope.translations.queueState.value.isEmpty() &&
                        !scope.translations.isPendingTranslate(chapter.id),
                ) {
                    "UNEXPECTED_WHOLE_CHAPTER_TRANSLATION"
                }
            }
            status("DOWNLOAD")
            scope.downloads.downloadChapters(manga, listOf(chapter), autoStart = false)
            check(scope.downloads.downloaderStart()) { "REAL_DOWNLOADER_START_REQUIRED" }
            waitFor(90_000) {
                requireIdleQueues()
                scope.downloads.queueState.value.isEmpty() && !scope.downloads.isRunning &&
                    scope.downloads.isChapterDownloaded(
                        chapter.name,
                        chapter.scanlator,
                        chapter.url,
                        manga.title,
                        manga.source,
                        skipCache = true,
                    )
            }
            check(fixture.requests.contains("/image/1.png")) {
                "ACTUAL_NEUTRAL_IMAGE_HTTP_REQUIRED"
            }
            val directory =
                checkNotNull(
                    scope.provider.findChapterDir(chapter.name, chapter.scanlator, chapter.url, manga.title, source),
                )
            val pageFile = checkNotNull(directory.listFiles()).single {
                it.isFile &&
                    it.name.orEmpty().endsWith(".png")
            }
            val name = checkNotNull(pageFile.name)
            val originalBytes = pageFile.openInputStream().use { it.readBytes() }
            assertArrayEquals("DOWNLOADED_FIXTURE_BYTES_CHANGED", fixtureBytes, originalBytes)
            val originalSha = nativePendingSha(originalBytes)
            val original = checkNotNull(BitmapFactory.decodeByteArray(originalBytes, 0, originalBytes.size))
            try {
                expectedOriginalFact = bitmapFact(original)
            } finally {
                original.recycle()
            }
            val geometry = ReaderInputGeometry(1200, 1600, neutralTextCrop = true)
            val materials = directory.findFile(".yakuyomi")
                ?: checkNotNull(directory.createDirectory(".yakuyomi"))
            val store = PartialPageStore.forUniFile(context, directory, materials)
            check(store.load(name) == null) { "FRESH_UUID_CHAPTER_MUST_HAVE_NO_JOURNAL" }
            status("NATIVE_SEED")
            seed = seedPartial(scope, directory, materials, name, originalBytes, store, seedObserver) {
                seedTransport = it
            }
            val pending = checkNotNull(seed)
            seedObserver.assertPayloads(listOf(pending.initialSources))
            check(seedObserver.responseCodes().lastOrNull()?.let { it in 200..299 } == true) {
                "SEED_HTTP_NOT_SUCCESSFUL"
            }
            seedObserver.assertQuiescent()
            // seedPartial returns only after all direct native/LLM owners have closed.
            checkClosed(checkNotNull(seedTransport))
            report.put("seedOwnersClosedBeforeReaderFactory", true)
            assertArrayEquals(
                originalBytes,
                checkNotNull(materials.findFile(pending.state.original.name))
                    .openInputStream().use { it.readBytes() },
            )
            assertArrayEquals(pending.outputBytes, pageFile.openInputStream().use { it.readBytes() })
            assertEquals(pending.state, store.load(name, recover = false))
            assertEquals(0, storedInputs.size)
            assertEquals(0L, collector.snapshot().callCount)
            check(readerNullableField(scope.engine, "engine") == null) {
                "READER_FACTORY_MUST_STILL_BE_COLD"
            }

            status("PREWARM_READER_FACTORY")
            scope.engine.warmUp("boxfill") // same default native factory; no page operation is invoked here.
            val pipeline = checkNotNull(readerNullableField(scope.engine, "engine") as? Pipeline)
            val nativeOcr = checkNotNull(readerField(pipeline, "ocr") as? Ocr)
            check(readerField(nativeOcr, "diagnostics") === collector) {
                "ACTUAL_FACTORY_OCR_COLLECTOR_REQUIRED"
            }
            assertEquals(
                pending.contextPayload,
                StoredTranslationContext.encode(checkNotNull(pipeline.translationContext)),
            )
            listOf("detector", "ocr", "inpainter").forEach {
                check(readerField(readerField(pipeline, it), "ncnnHandle") as Long != 0L) {
                    "ACTUAL_NATIVE_OWNER_REQUIRED"
                }
            }
            val llm = checkNotNull(readerField(pipeline, "translator") as? LlmTranslator)
            check(readerField(pipeline, "ownedLlmTranslator") === llm) {
                "DIRECT_FACTORY_OWNED_LLM_REQUIRED"
            }
            readerTransport = ObservedOwnedLlmClient.attach(llm, readerObserver)
            assertEquals(0L, collector.snapshot().callCount)
            val translator = PageTranslator(context)
            check(
                !translator.isPageTranslated(directory, name) &&
                    translator.hasDisplayableTranslation(directory, name),
            )
            val intent = ReaderActivity.newIntent(context, manga.id, chapter.id)
            var finalBytes = ByteArray(0)
            var finalScreen: ScreenCrop? = null
            val inputCountBeforeReader = fixture.requests.size
            scope.launchReader(intent).use { scenario ->
                prepareReaderWindow(scenario)
                val activity = activity(scenario)
                val page = readyDownloadPage(scenario, geometry)
                check((page.chapter.pageLoader as DownloadPageLoader).selectedTranslationController != null)
                assertArrayEquals(pending.outputBytes, stream(page))
                assertEquals(0, readerObserver.callCount())
                assertEquals(0, storedInputs.size)
                val partialScreen = stableScreenCrop(scenario, page, geometry)
                val reloadBefore = page.reloadFlow.value
                status("READER_PAGE_MENU")
                openActualPageActions(
                    scenario,
                    page,
                    runId,
                    scope.uuid.toString(),
                    "nativePendingPageReaderLive",
                    geometry,
                )
                checkOnlineReaderAction(
                    context.packageName,
                    context.stringResource(MR.strings.reader_translate_this_page),
                    context.stringResource(MR.strings.reader_stop_page_translate),
                    click = true,
                    beforeClick = {},
                )
                status("READER_RESUME")
                waitFor(420_000) {
                    requireIdleQueues()
                    val progress = (page.chapter.pageLoader as DownloadPageLoader)
                        .selectedTranslationController!!.progress.value
                    check(progress?.stage != OnlineTranslatedPageLoader.Stage.FAILED) {
                        "ACTUAL_READER_RESUME_FAILED"
                    }
                    if (progress?.stage == OnlineTranslatedPageLoader.Stage.FINISHED) {
                        check(progress.result == PageTranslator.SinglePageResult.TRANSLATED) {
                            "ACTUAL_READER_REMAINED_PENDING"
                        }
                    }
                    translator.isPageTranslated(directory, name) && TranslationBusy.active.value == 0 &&
                        page.status == Page.State.Ready && page.reloadFlow.value > reloadBefore
                }
                scenario.onActivity { assertSame("READER_ACTIVITY_RECREATED", activity, it) }
                awaitDisplayed(scenario, page, geometry)
                finalBytes = pageFile.openInputStream().use { it.readBytes() }
                assertArrayEquals("VISIBLE_READER_STREAM_STALE", finalBytes, stream(page))
                check(!finalBytes.contentEquals(pending.outputBytes)) {
                    "RESUME_OUTPUT_MUST_CHANGE"
                }
                finalScreen = stableScreenCrop(
                    scenario,
                    page,
                    geometry,
                    expectedGeometry = partialScreen.geometry,
                    mustDifferFrom = partialScreen.pixels,
                )
            }
            status("VERIFY_DURABLE_RESUME")
            val completed = checkNotNull(store.load(name, recover = false))
            val after = OcrProgressCodec.decode(completed.progressPayload, 1200, 1600)
            assertEquals(pending.state.generation + 1L, completed.generation)
            check(completed.complete && !after.hasPending)
            val diagnostic = checkNotNull(translator.getPageDiagnosticSnapshot(directory, name))
            assertEquals(PageDiagnosticGeometryStatus.STORED_PROGRESS_VALIDATED, diagnostic.geometryStatus)
            val diagnosticJournal = checkNotNull(diagnostic.journal)
            check(diagnosticJournal.complete)
            assertEquals(
                0,
                diagnosticJournal.regions.count { it.state == PageDiagnosticRegionState.OCR_PENDING },
            )
            assertEquals(pending.state.revision, completed.baseRevision)
            assertEquals(pending.state.original, completed.original)
            assertEquals(pending.state.initialBaseline, completed.initialBaseline)
            assertEquals(pending.state.safeContextPayload, completed.safeContextPayload)
            assertArrayEquals(pending.rawMaskBytes, store.readRawMask(completed))
            assertArrayEquals(
                originalBytes,
                checkNotNull(materials.findFile(completed.original.name))
                    .openInputStream().use { it.readBytes() },
            )
            assertEquals(originalSha, completed.original.sha256)
            assertEquals(pending.progress.regions.map { it.id }, after.regions.map { it.id })
            pending.progress.regions.filter { it.state == RegionState.TRANSLATED }.forEach {
                assertEquals(
                    "SUCCESSFUL_TARGET_OR_GEOMETRY_CHANGED",
                    it,
                    after.regions.single { region -> region.id == it.id },
                )
            }
            val previousPending = pending.progress.regions.single { it.state == RegionState.OCR_PENDING }
            val resolvedPending = after.regions.single { it.id == previousPending.id }
            assertEquals(RegionState.TRANSLATED, resolvedPending.state)
            assertEquals(
                "PENDING_REGION_GEOMETRY_CHANGED",
                previousPending.copy(
                    state = resolvedPending.state,
                    lines = resolvedPending.lines,
                    translatedText = resolvedPending.translatedText,
                ),
                resolvedPending,
            )
            check(Regex("[가-힣]").containsMatchIn(resolvedPending.translatedText)) {
                "PENDING_TARGET_MUST_HAVE_KOREAN"
            }
            assertEquals(pending.expectedPendingSource, source(resolvedPending))
            assertEquals(previousPending.lines.size, resolvedPending.lines.size)
            previousPending.lines.zip(resolvedPending.lines).forEach { (before, resolved) ->
                assertEquals(before.quad, resolved.quad)
                assertEquals(before.direction, resolved.direction)
                assertEquals(before.score.toRawBits(), resolved.score.toRawBits())
                assertEquals(before.intentionallyKept, resolved.intentionallyKept)
                if (before.text.isNotBlank()) assertEquals(before.text, resolved.text)
            }
            assertEquals(listOf(StoredInput(true, checkNotNull(expectedOriginalFact))), storedInputs.toList())
            assertEquals(null, capture.inputObservationFailureClass)
            assertNativePendingLine(collector.snapshot(), pending)
            readerObserver.assertPayloads(listOf(listOf(pending.expectedPendingSource)))
            check(readerObserver.responseCodes().lastOrNull()?.let { it in 200..299 } == true) {
                "READER_HTTP_NOT_SUCCESSFUL"
            }
            readerObserver.assertQuiescent()
            report.put("seedRegionCount", pending.progress.regions.size)
                .put("seedTranslatedRegionCount", pending.initialSources.size)
                .put("seedPendingRegionCount", pending.progress.pendingRegionIds.size)
                .put("completedRegionCount", after.regions.size)
                .put(
                    "completedTranslatedRegionCount",
                    after.regions.count { it.state == RegionState.TRANSLATED },
                )
                .put("completedPendingRegionCount", after.pendingRegionIds.size)
                .put("resumeOperationInputs", storedInputs.size).put("resumeBlankNativeLineCount", 1)
                .put("priorSuccessfulTargetsExact", true).put("geometryExact", true).put("contextExact", true)
                .put("originalRawBytesExact", true).put("rawMaskBytesExact", true)
                .put("actualMenuClick", true).put("physicalLongPress", true)
                .put("reloadFlowAdvanced", true).put("boundStreamEqualsSavedOutput", true)
                .put("screenPixelsChanged", true).put("pendingOnlyPayloadExact", true)
                .put("seedTransport", seedObserver.safeSummary())
                .put("readerTransport", readerObserver.safeSummary())
            val readerCallsAtCompletion = readerObserver.callCount()
            val seedCallsAtCompletion = seedObserver.callCount()
            status("REOPEN")
            scope.launchReader(intent).use { scenario ->
                prepareReaderWindow(scenario)
                val page = readyDownloadPage(scenario, geometry)
                assertArrayEquals(finalBytes, stream(page))
                val screen = checkNotNull(finalScreen)
                stableScreenCrop(
                    scenario,
                    page,
                    geometry,
                    expectedGeometry = screen.geometry,
                    mustEqualTo = screen.pixels,
                )
                val until = SystemClock.elapsedRealtime() + 1_500
                while (SystemClock.elapsedRealtime() < until) {
                    requireIdleQueues()
                    assertEquals(readerCallsAtCompletion, readerObserver.callCount())
                    assertEquals(seedCallsAtCompletion, seedObserver.callCount())
                    assertEquals(inputCountBeforeReader, fixture.requests.size)
                    assertEquals(1, storedInputs.size)
                    assertEquals(1L, collector.snapshot().callCount)
                    assertEquals(0, TranslationBusy.active.value)
                    SystemClock.sleep(25)
                }
                assertEquals(completed, store.load(name, recover = false))
            }
            report.put("reopenObservationMs", 1_500).put("reopenAdditionalApiCalls", 0)
                .put("reopenAdditionalSourceCalls", 0).put("reopenAdditionalOcrRecognizeCalls", 0)
                .put("reopenSavedOutputDisplayed", true)
        } catch (caught: Throwable) {
            failure = caught
        } finally {
            withContext(NonCancellable) {
                try {
                    status("CLEANUP")
                    val cleanup = scope.closeVerified(failure)
                    scopeClosed = true
                    seedTransport?.let {
                        checkClosed(it)
                        report.put("ownedSeedClientAfterClose", it.closedState())
                    }
                    readerTransport?.let {
                        checkClosed(it)
                        report.put("ownedReaderClientAfterClose", it.closedState())
                    }
                    report.put("cleanup", cleanup)
                } catch (cleanup: Throwable) {
                    failure?.addSuppressed(cleanup) ?: run { failure = cleanup }
                }
                report.put("passed", failure == null && scopeClosed).put("finalized", true)
                    .put("failureClass", failure?.javaClass?.name ?: JSONObject.NULL)
                    .put("requiresIndependentHostRawPreferenceCheck", true)
                try {
                    val receipt = reportOwner.checkpoint(report)
                    instrumentation.sendStatus(
                        2,
                        Bundle().apply {
                            putString(
                                "nativePendingPageReaderLiveResult",
                                JSONObject().put("schema", 1)
                                    .put("runId", runId).put("sessionUuid", scope.uuid.toString())
                                    .put("passed", failure == null && scopeClosed).put("finalized", true)
                                    .put("reportBytes", receipt.bytes).put("reportSha256", receipt.sha256)
                                    .put("ownerOnly", true).toString(),
                            )
                        },
                    )
                } catch (outputFailure: Throwable) {
                    failure?.addSuppressed(outputFailure) ?: run { failure = outputFailure }
                }
            }
        }
        failure?.let { throw it }
    }

    private data class StoredInput(val resume: Boolean, val bitmap: BitmapFact)
    private data class BitmapFact(
        val width: Int,
        val height: Int,
        val density: Int,
        val config: String?,
        val alpha: Boolean,
        val premultiplied: Boolean,
        val colorSpace: String?,
        val argb32BigEndianSha256: String,
        val analysisRgb8Sha256: String,
    )
    private data class Seed(
        val state: PartialPageStore.State,
        val progress: PageProgress,
        val contextPayload: String,
        val rawMaskBytes: ByteArray,
        val outputBytes: ByteArray,
        val initialSources: List<String>,
        val expectedPendingSource: String,
        val missingQuad: List<Pt>,
    )

    /** The seed uses real model output and real server responses; only availability is controlled. */
    private suspend fun seedPartial(
        scope: OnlineReaderFlowScope,
        directory: UniFile,
        materials: UniFile,
        name: String,
        originalBytes: ByteArray,
        store: PartialPageStore,
        observer: PayloadObserver,
        onTransport: (ObservedOwnedLlmClient) -> Unit,
    ): Seed {
        val config = TranslationEngineConfig.buildEngineConfig(scope.preferences.snapshot(), "boxfill")
        val bundle = checkNotNull(TranslationEngineConfig.resolveModelSet(context)) {
            "VERIFIED_LOCAL_MODELS_REQUIRED"
        }
        val nativeOwners = ArrayList<Any>(3)
        var seeded: Seed? = null
        Detector(checkNotNull(bundle.models.detectorNcnn), config.detector).use { detector ->
            nativeOwners += detector
            Ocr(bundle.models.ocr, bundle.alphabet, config.ocr).use { nativeOcr ->
                nativeOwners += nativeOcr
                Inpainter(checkNotNull(bundle.models.aotInpainterNcnn), config.inpainter).use { inpainter ->
                    nativeOwners += inpainter
                    // A public component Pipeline borrows this LLM. This enclosing use is its owner.
                    LlmTranslator("", config.translator).use { llm ->
                        onTransport(ObservedOwnedLlmClient.attach(llm, observer))
                        val forced = OneBlankNativeOcr(nativeOcr)
                        val pipeline = Pipeline(detector, forced, llm, inpainter, config)
                        val original = checkNotNull(
                            BitmapFactory.decodeByteArray(originalBytes, 0, originalBytes.size),
                        )
                        val originalPixelSha = pixelSha(original)
                        var output: PageResult? = null
                        try {
                            pipeline.warmUp()
                            output = pipeline.translatePage(original)
                            val partial = checkNotNull(output as? PageResult.Partial) {
                                "NATIVE_SEED_MUST_BE_PARTIAL"
                            }
                            val progress = checkNotNull(partial.analysis.progress)
                            check(progress.hasPending && progress.pendingRegionIds.size == 1)
                            val completed = progress.regions.filter { it.state == RegionState.TRANSLATED }
                            check(
                                completed.isNotEmpty() &&
                                    completed.all { Regex("[가-힣]").containsMatchIn(it.translatedText) },
                            ) {
                                "REAL_SEED_TARGETS_MUST_HAVE_KOREAN"
                            }
                            val pending = progress.regions.single { it.state == RegionState.OCR_PENDING }
                            check(
                                pending.lines.count { it.text.isBlank() } == 1 &&
                                    pending.lines.any { it.text.isNotBlank() },
                            )
                            val missing = pending.lines.single { it.text.isBlank() }
                            check(missing.quad == forced.missingQuad) { "SEED_FORCED_QUAD_CHANGED" }
                            check(pending.lines.map { it.quad } == forced.pendingGroupQuads) {
                                "SEED_GROUPING_CHANGED"
                            }
                            assertEquals(1, forced.calls)
                            assertEquals(originalPixelSha, pixelSha(original))
                            val originalName = OriginalMaterial.exactName(name)
                            check(materials.findFile(originalName) == null) {
                                "UUID_SEED_ORIGINAL_COLLISION"
                            }
                            val originalFile = checkNotNull(materials.createFile(originalName))
                            originalFile.openOutputStream().use { it.write(originalBytes) }
                            assertArrayEquals(
                                originalBytes,
                                originalFile.openInputStream().use { it.readBytes() },
                            )
                            val rawMask = png(partial.analysis.mask)
                            val outputBytes = png(partial.page)
                            val safeContext = StoredTranslationContext.encode(
                                checkNotNull(pipeline.translationContext),
                            )
                            val seedJobContext = currentCoroutineContext()
                            val state = store.commit(
                                name,
                                PartialPageStore.Original(
                                    originalName,
                                    nativePendingSha(originalBytes),
                                    originalBytes.size.toLong(),
                                ),
                                original.width,
                                original.height,
                                OcrProgressCodec.encode(progress),
                                outputBytes,
                                rawMask,
                                baseRevision = null,
                                complete = false,
                                safeContextPayload = safeContext,
                                checkCancellation = { seedJobContext.ensureActive() },
                            )
                            check(!state.complete)
                            assertEquals(state, store.load(name, recover = false))
                            assertArrayEquals(rawMask, store.readRawMask(state))
                            assertArrayEquals(outputBytes, store.readOutput(state))
                            assertEquals(
                                progress,
                                OcrProgressCodec.decode(
                                    state.progressPayload,
                                    original.width,
                                    original.height,
                                ),
                            )
                            seeded = Seed(
                                state,
                                progress,
                                safeContext,
                                rawMask,
                                outputBytes,
                                completed.map(::source),
                                checkNotNull(forced.expectedPendingSource),
                                checkNotNull(forced.missingQuad),
                            )
                        } finally {
                            release(output)
                            original.recycle()
                        }
                    }
                }
            }
        }
        nativeOwners.forEach {
            check(readerField(it, "ncnnHandle") as Long == 0L) { "SEED_NATIVE_OWNER_REMAINED_OPEN" }
        }
        return checkNotNull(seeded)
    }

    private class OneBlankNativeOcr(private val native: Ocr) : OcrRecognizer {
        override val intentionalFilterContext get() = native.intentionalFilterContext
        var calls = 0
            private set
        var missingQuad: List<Pt>? = null
            private set
        var pendingGroupQuads: List<List<Pt>>? = null
            private set
        var expectedPendingSource: String? = null
            private set
        override suspend fun recognize(page: Bitmap, lines: List<TextLine>): Set<TextLine> {
            check(++calls == 1) { "SEED_RECOGNITION_MUST_RUN_ONCE" }
            val ignored = native.recognize(page, lines)
            check(ignored.isEmpty() && lines.all { it.text.isNotBlank() }) {
                "NEUTRAL_FIXTURE_NATIVE_READ_REQUIRED"
            }
            val groups = Grouping.group(lines)
            check(groups.size >= 2) { "NEUTRAL_FIXTURE_NEEDS_MULTIPLE_GROUPS" }
            val group = checkNotNull(groups.firstOrNull { it.lines.size >= 2 })
            pendingGroupQuads = group.lines.map { it.quad.toList() }
            expectedPendingSource = group.lines.joinToString("") { it.text }
            val missing = group.lines.last()
            missingQuad = missing.quad.toList()
            missing.text = ""
            return ignored
        }
        override fun warmUp() = native.warmUp()
        override fun close() = Unit // enclosing native model use owns it.
    }

    /** Only transport primitives and neutral sources remain in RAM; no Request/Call/response is retained. */
    private class PayloadObserver : EventListener.Factory {
        private data class Payload(val ids: List<Int>, val sources: List<String>, val bodySha256: String)
        private val lock = Any()
        private val payloads = ArrayList<Payload>()
        private var created = 0
        private var terminal = 0
        private var failures = 0
        private var failedTransportCalls = 0
        private val codes = ArrayList<Int>()
        override fun create(call: Call): EventListener {
            val ordinal = synchronized(lock) {
                created++
                if (created > 6) failures++
                created
            }
            return object : EventListener() {
                override fun callStart(call: Call) {
                    // Truncation fails observation without changing transport.
                    if (ordinal > 6) return
                    try {
                        val request = call.request()
                        val body = checkNotNull(request.body)
                        check(request.method == "POST" && request.header("Authorization") == null)
                        check(body.contentLength() in 1..131_072)
                        val bytes = body.translationBytesForObservation()
                        val payload = JSONObject(String(bytes, Charsets.UTF_8))
                        val messages = payload.getJSONArray("messages")
                        check(
                            (0 until messages.length()).all {
                                messages.getJSONObject(it).get("content") is String
                            },
                        )
                        val user = messages.getJSONObject(messages.length() - 1)
                        check(user.getString("role") == "user")
                        val regions = JSONArray(user.getString("content"))
                        val row = Payload(
                            (0 until regions.length()).map { regions.getJSONObject(it).getInt("id") },
                            (0 until regions.length()).map {
                                regions.getJSONObject(it).getString("text")
                            },
                            nativePendingSha(bytes),
                        )
                        check(
                            row.sources.isNotEmpty() && row.sources.size <= 16 &&
                                row.sources.all { it.isNotBlank() },
                        )
                        synchronized(lock) { payloads += row }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        synchronized(lock) { failures++ }
                    }
                }
                override fun responseHeadersEnd(call: Call, response: Response) {
                    synchronized(lock) { codes += response.code }
                }
                override fun callEnd(call: Call) {
                    synchronized(lock) { terminal++ }
                }
                override fun callFailed(call: Call, ioe: IOException) {
                    synchronized(lock) {
                        terminal++
                        failedTransportCalls++
                    }
                }
            }
        }
        fun callCount(): Int = synchronized(lock) { created }
        fun responseCodes(): List<Int> = synchronized(lock) { codes.toList() }
        fun assertQuiescent() = synchronized(lock) {
            check(created in 1..6 && created == terminal && created == payloads.size && failures == 0)
        }
        fun assertPayloads(expectedDistinctSources: List<List<String>>) = synchronized(lock) {
            check(payloads.isNotEmpty() && failures == 0)
            check(payloads.map { it.sources }.distinct() == expectedDistinctSources) {
                "NEUTRAL_REQUEST_SOURCES_NOT_EXACT"
            }
            check(payloads.all { it.ids == (1..it.sources.size).toList() }) {
                "PAGE_LOCAL_REQUEST_IDS_NOT_EXACT"
            }
            // Multiple physical calls may be retries; do not call this a logical entry count.
        }
        fun safeSummary(): JSONObject = synchronized(lock) {
            JSONObject().put("httpCalls", created).put("terminalCalls", terminal)
                .put("observerFailures", failures)
                .put("physicalFailedCalls", failedTransportCalls)
                .put("responseCodes", JSONArray(codes)).put("payloadsInspected", payloads.size)
                .put("distinctObservedSourcePayloads", payloads.map { it.sources }.distinct().size)
                .put("regionsPerPhysicalCall", JSONArray(payloads.map { it.sources.size }))
                .put("requestBodySha256", JSONArray(payloads.map { it.bodySha256 }))
                .put("noImageContent", failures == 0 && payloads.size == created)
                .put("logicalTranslationEntryCallsMeasured", false)
        }
    }

    private fun assertNativePendingLine(snapshot: OcrSelectionDiagnostics.Snapshot, seed: Seed) {
        check(snapshot.callCount == 1L && snapshot.lineCount == 1L && snapshot.recordedLines == 1L)
        check(
            snapshot.droppedLines == 0L && snapshot.droppedEvents == 0L &&
                snapshot.recordingFailureCount == 0L && !snapshot.truncated,
        )
        val starts = snapshot.events.filter { it.type == OcrSelectionDiagnostics.EventType.CALL_START }
        val ends = snapshot.events.filter { it.type == OcrSelectionDiagnostics.EventType.CALL_END }
        check(starts.size == 1 && ends.size == 1 && ends.single().reason == "completed")
        val line = snapshot.events.single { it.type == OcrSelectionDiagnostics.EventType.LINE_END }
        val blank = seed.progress.regions.single { it.state == RegionState.OCR_PENDING }
            .lines.single { it.text.isBlank() }
        val geometry = checkNotNull(line.inputGeometry)
        check(
            geometry.orderedQuadFloatBits == seed.missingQuad.flatMap {
                listOf(it.x.toRawBits(), it.y.toRawBits())
            },
        )
        check(geometry.detectorScoreBits == blank.score.toRawBits() && line.direction == blank.direction)
        check(
            line.errorClass == null && line.accepted == true && line.intentionallyKept == false &&
                !line.text.isNullOrBlank(),
        )
        check(
            line.nativeCallsStarted == line.nativeCallsCompleted &&
                checkNotNull(line.nativeCallsCompleted) > 0,
        )
        validateNativeReaderOcrLineCoverage(
            snapshot.events.filter { it.lineIndex == line.lineIndex },
            line,
        )
        val inference = snapshot.events.filter { it.type == OcrSelectionDiagnostics.EventType.INFER }
        check(
            inference.size.toLong() == line.nativeCallsCompleted && inference.all {
                it.errorClass == null && it.reason == "completed" &&
                    it.chwSha256?.matches(Regex("[0-9a-f]{64}")) == true
            },
        )
    }

    private fun configurePrivateProfile(scope: OnlineReaderFlowScope, base: String, model: String) {
        // All preferences here are the UUID-private binding, not the original settings store.
        val prefs = scope.preferences
        // Strict zero credential override; even an existing RAM credential causes refusal.
        check(prefs.activeApiKey().isBlank()) { "KEYLESS_PRIVATE_PROFILE_REQUIRED" }
        scope.set(prefs.provider, "custom")
        check(prefs.activeApiKey().isBlank() && prefs.snapshot().activeApiKey().isBlank()) {
            "KEYLESS_CUSTOM_SNAPSHOT_REQUIRED"
        }
        scope.set(prefs.apiBase, base)
        scope.set(prefs.model, model)
        scope.set(prefs.translationEnabled, false)
        scope.set(prefs.liveTranslate, false)
        scope.set(prefs.keepMaterials, true)
        scope.set(prefs.privacyAcknowledged, true)
        scope.set(prefs.nightReadEnabled, false)
        scope.set(prefs.nightReadGenerate, false)
        scope.set(prefs.translationSourcesExclude, emptySet())
        scope.set(prefs.liveTranslateCategories, emptySet())
        scope.set(prefs.liveTranslateCategoriesExclude, emptySet())
        scope.set(prefs.sourceLangName, "Japanese")
        scope.set(prefs.targetLangName, "Korean")
        scope.set(prefs.orientation, "horizontal")
        scope.set(prefs.inpaintMethod, "boxfill")
        scope.set(prefs.liveInpaintMethod, "boxfill")
        scope.set(prefs.ignoreSfx, false)
        scope.set(prefs.ocrConcurrency, "1")
        scope.set(prefs.thinking, false)
        scope.set(prefs.segThreshold, "0.12")
        scope.set(prefs.minProb, "0.5")
        scope.set(prefs.dbnetSize, 1024)
        scope.set(prefs.stripPad, 4)
        scope.set(prefs.useBicubic, "bicubic")
        scope.set(prefs.ocrUnsharp, true)
        val download = scope.downloadPreferences
        scope.set(download.downloadOnlyOverWifi, false)
        scope.set(download.autoDownloadWhileReading, 0)
        scope.set(download.saveChaptersAsCBZ, false)
        scope.set(download.splitTallImages, false)
        scope.set(download.removeAfterReadSlots, -1)
        scope.set(download.removeAfterMarkedAsRead, false)
        val reader = scope.readerPreferences
        scope.set(reader.readWithLongTap, true)
        scope.set(reader.fullscreen, false)
        scope.set(reader.landscapeZoom, false)
        scope.set(reader.showNavigationOverlayNewUser, false)
        scope.set(reader.showNavigationOverlayOnStart, false)
        scope.set(prefs.translationMasterEnabled, true)
    }

    private fun neutralFixturePng(): ByteArray {
        val bitmap = Bitmap.createBitmap(1200, 1600, Bitmap.Config.ARGB_8888)
        try {
            Canvas(bitmap).apply {
                drawColor(Color.WHITE)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 48f
                }
                drawText("こんにちは。", 150f, 260f, paint)
                drawText("少し待ってください。", 150f, 320f, paint)
                drawText("明日はいい天気ですね。", 150f, 1050f, paint)
                drawText("よろしくお願いします。", 150f, 1110f, paint)
            }
            return png(bitmap)
        } finally {
            bitmap.recycle()
        }
    }
    private fun png(bitmap: Bitmap): ByteArray = ByteArrayOutputStream().use {
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        it.toByteArray()
    }
    private fun source(region: RegionProgress): String = region.lines.joinToString("") { it.text }
    private fun release(result: PageResult?) {
        val pair = when (result) {
            is PageResult.Translated -> result.page to result.analysis?.mask
            is PageResult.Partial -> result.page to result.analysis.mask
            is PageResult.Skipped -> null to result.analysis?.mask
            else -> null
        }
        pair?.let { (page, mask) ->
            page?.recycle()
            if (mask !== page) mask?.recycle()
        }
    }

    private fun bitmapFact(bitmap: Bitmap): BitmapFact {
        check(!bitmap.isRecycled && bitmap.width == 1200 && bitmap.height == 1600)
        val whiteRgbSha = AnalysisRgb.acquire(bitmap).use { white ->
            val digest = MessageDigest.getInstance("SHA-256")
            val row = IntArray(white.bitmap.width)
            val bytes = ByteArray(row.size * 3)
            for (y in 0 until white.bitmap.height) {
                white.bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
                row.forEachIndexed { x, pixel ->
                    bytes[x * 3] = (pixel ushr 16).toByte()
                    bytes[x * 3 + 1] = (pixel ushr 8).toByte()
                    bytes[x * 3 + 2] = pixel.toByte()
                }
                digest.update(bytes)
            }
            digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        return BitmapFact(
            bitmap.width, bitmap.height, bitmap.density, bitmap.config?.name,
            bitmap.hasAlpha(), bitmap.isPremultiplied, bitmap.colorSpace?.name,
            pixelSha(bitmap), whiteRgbSha,
        )
    }

    private fun pixelSha(bitmap: Bitmap): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val row = IntArray(bitmap.width)
        val bytes = java.nio.ByteBuffer.allocate(bitmap.width * 4)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            bytes.clear()
            row.forEach { bytes.putInt(it) }
            digest.update(bytes.array())
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun checkClosed(transport: ObservedOwnedLlmClient) {
        waitFor(10_000) {
            val state = transport.closedState()
            state.getBoolean("sameOwnedTransport") && state.getBoolean("quiescent") &&
                state.getBoolean("poolEmpty") &&
                state.getBoolean("executorShutdown") && state.getBoolean("executorTerminated") &&
                state.getBoolean("idleCallbackReleased")
        }
    }
    private fun activity(scenario: ActivityScenario<ReaderActivity>): ReaderActivity {
        lateinit var result: ReaderActivity
        scenario.onActivity { result = it }
        return result
    }
    private fun readyDownloadPage(
        scenario: ActivityScenario<ReaderActivity>,
        geometry: ReaderInputGeometry,
    ): ReaderPage {
        val current = activity(scenario)
        waitFor(60_000) {
            current.viewModel.state.value.viewerChapters?.currChapter?.let {
                it.pageLoader is DownloadPageLoader && it.pages?.size == 1 &&
                    it.pages!!.single().status == Page.State.Ready
            } == true
        }
        return current.viewModel.state.value.viewerChapters!!.currChapter.pages!!.single().also {
            awaitDisplayed(scenario, it, geometry)
        }
    }
    private fun stream(page: ReaderPage): ByteArray =
        checkNotNull(page.displayStream).invoke().use { it.readBytes() }
    private data class ReaderInputGeometry(val width: Int, val height: Int, val neutralTextCrop: Boolean)

    // Proven UUID-bound physical page-menu and exact viewport helpers, local to this test.
    private fun readerWindowReady(activity: ReaderActivity): Boolean {
        val decor = activity.window.decorView
        val insets = ViewCompat.getRootWindowInsets(decor) ?: return false
        return activity.lifecycle.currentState == Lifecycle.State.RESUMED && decor.isAttachedToWindow &&
            decor.hasWindowFocus() && !insets.isVisible(WindowInsetsCompat.Type.ime())
    }

    private fun prepareReaderWindow(scenario: ActivityScenario<ReaderActivity>) {
        scenario.onActivity {
            WindowInsetsControllerCompat(it.window, it.window.decorView).hide(WindowInsetsCompat.Type.ime())
        }
        waitFor(10_000) {
            var ready = false
            scenario.onActivity { ready = readerWindowReady(it) }
            ready
        }
    }

    private fun openActualPageActions(
        scenario: ActivityScenario<ReaderActivity>,
        page: ReaderPage,
        runId: String,
        sessionUuid: String,
        packetPrefix: String,
        geometry: ReaderInputGeometry,
    ) {
        scenario.onActivity { it.showMenu() }
        waitFor(10_000) {
            var shown = false
            scenario.onActivity { shown = readerWindowReady(it) && it.viewModel.state.value.menuVisible }
            shown
        }
        instrumentation.waitForIdleSync()
        awaitDisplayed(scenario, page, geometry)
        waitFor(10_000) {
            val root = instrumentation.uiAutomation.rootInActiveWindow
            try {
                root?.packageName?.toString() == context.packageName
            } finally {
                root?.recycle()
            }
        }
        val bounds = Rect()
        var x = 0f
        var y = 0f
        var inputPacket: JSONObject? = null
        scenario.onActivity { activity ->
            check(readerWindowReady(activity)) { "FOCUSED_READER_WITHOUT_IME_REQUIRED" }
            check(activity.viewModel.state.value.menuVisible) { "ACTUAL_READER_CONTROLS_REQUIRED" }
            val viewer = checkNotNull(activity.viewModel.state.value.viewer as? PagerViewer)
            check(
                (viewer.pager.adapter as PagerViewerAdapter).items
                    .getOrNull(viewer.pager.currentItem) === page,
            ) {
                "ACTUAL_ACTIVE_PAGER_PAGE_REQUIRED"
            }
            check(viewer.config.longTapEnabled && viewer.pager.longTapListener != null) {
                "LONG_PRESS_VIEWER_CONFIGURATION_REQUIRED"
            }
            check(
                Pager::class.java.getDeclaredField("isGestureDetectorEnabled").apply { isAccessible = true }
                    .getBoolean(viewer.pager),
            ) { "PAGER_GESTURE_DETECTOR_REQUIRED" }
            val holder = viewTree(activity.window.decorView).filterIsInstance<PagerPageHolder>().single {
                it.page === page && it.getGlobalVisibleRect(bounds) && bounds.width() >= it.width * 0.95f
            }
            check(holder.isShown)
            val image = viewTree(holder).filterIsInstance<SubsamplingScaleImageView>().single()
            check(checkNotNull(image.display).displayId == Display.DEFAULT_DISPLAY) {
                "DEFAULT_READER_DISPLAY_REQUIRED"
            }
            check(activity.applicationInfo.uid == Process.myUid()) { "OWN_READER_UID_REQUIRED" }
            val visible = Rect()
            check(image.getLocalVisibleRect(visible))
            val origin = IntArray(2)
            image.getLocationOnScreen(origin)
            val decor = activity.window.decorView
            val decorOrigin = IntArray(2)
            decor.getLocationOnScreen(decorOrigin)
            check(decor.getLocalVisibleRect(bounds))
            bounds.offset(decorOrigin[0], decorOrigin[1])
            val point = if (geometry.neutralTextCrop) {
                checkNotNull(image.sourceToViewCoord(600f, 800f))
            } else {
                val top = checkNotNull(image.sourceToViewCoord(0f, 0f))
                val bottom = checkNotNull(
                    image.sourceToViewCoord(geometry.width.toFloat(), geometry.height.toFloat()),
                )
                val content = Rect(
                    (origin[0] + top.x).roundToInt(),
                    (origin[1] + top.y).roundToInt(),
                    (origin[0] + bottom.x).roundToInt(),
                    (origin[1] + bottom.y).roundToInt(),
                )
                val visibleScreen = Rect(visible).apply { offset(origin[0], origin[1]) }
                val density = activity.resources.displayMetrics.density
                val safe = Rect(bounds).apply {
                    this.top += (96 * density).roundToInt() + 2
                    this.bottom -= (160 * density).roundToInt() + 2
                }
                check(
                    content.intersect(visibleScreen) && content.intersect(safe) &&
                        content.width() >= 100 && content.height() >= 100,
                ) { "VISIBLE_REAL_IMAGE_CONTENT_REQUIRED" }
                android.graphics.PointF(
                    content.exactCenterX() - origin[0],
                    content.exactCenterY() - origin[1],
                )
            }
            check(visible.contains(point.x.roundToInt(), point.y.roundToInt()))
            x = origin[0] + point.x
            y = origin[1] + point.y
            check(bounds.contains(x.roundToInt(), y.roundToInt())) {
                "INPUT_INSIDE_FOCUSED_DECOR_REQUIRED"
            }
            inputPacket = JSONObject().put("runId", runId).put("sessionUuid", sessionUuid)
                .put("hostInputRequired", true).put("packageName", context.packageName)
                .put("x", x.toDouble()).put("y", y.toDouble())
                .put("decorLeft", bounds.left).put("decorTop", bounds.top)
                .put("decorRight", bounds.right).put("decorBottom", bounds.bottom)
                .put("displayId", checkNotNull(image.display).displayId)
                .put("activityUid", activity.applicationInfo.uid).put("processUid", Process.myUid())
                .put("focusedWithoutIme", readerWindowReady(activity)).put("menuVisible", true)
                .put("hostReleaseAction", HOST_RELEASE_ACTION)
        }
        scenario.onActivity {
            check(readerWindowReady(it)) { "FOCUSED_READER_WITHOUT_IME_REQUIRED" }
            check(it.viewModel.state.value.menuVisible) { "ACTUAL_READER_CONTROLS_REQUIRED" }
        }
        val activeRoot = instrumentation.uiAutomation.rootInActiveWindow
        try {
            check(activeRoot?.packageName?.toString() == context.packageName) {
                "OWN_ACTIVE_WINDOW_REQUIRED"
            }
        } finally {
            activeRoot?.recycle()
        }
        lateinit var probe: PageInputProbe
        scenario.onActivity { probe = PageInputProbe(it, page, x.roundToInt(), y.roundToInt()) }
        val released = AtomicBoolean(false)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == HOST_RELEASE_ACTION && intent.getStringExtra("runId") == runId &&
                    intent.getStringExtra("sessionUuid") == sessionUuid
                ) {
                    released.set(true)
                }
            }
        }
        var registered = false
        var inputFailure: Throwable? = null
        try {
            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(HOST_RELEASE_ACTION),
                Manifest.permission.DUMP,
                null,
                ContextCompat.RECEIVER_EXPORTED,
            )
            registered = true
            // SDK owns the only UiAutomation; host sends one UUID-bound physical gesture.
            instrumentation.sendStatus(
                2,
                Bundle().apply { putString("${packetPrefix}Input", checkNotNull(inputPacket).toString()) },
            )
            waitFor(60_000) {
                var open = false
                scenario.onActivity {
                    val dialog = it.viewModel.state.value.dialog as? ReaderViewModel.Dialog.PageActions
                    open = dialog?.page === page
                }
                open && released.get()
            }
        } catch (caught: Throwable) {
            inputFailure = caught
            throw caught
        } finally {
            var cleanupFailure: Throwable? = null
            fun cleanup(action: () -> Unit) {
                try {
                    action()
                } catch (caught: Throwable) {
                    cleanupFailure?.addSuppressed(caught) ?: run { cleanupFailure = caught }
                }
            }
            cleanup { if (registered) context.unregisterReceiver(receiver) }
            var observation: JSONObject? = null
            cleanup { scenario.onActivity { observation = probe.close() } }
            cleanup {
                instrumentation.sendStatus(
                    2,
                    Bundle().apply {
                        putString(
                            "${packetPrefix}Touch",
                            checkNotNull(observation).put("runId", runId).put("sessionUuid", sessionUuid)
                                .put("hostReleaseAcknowledged", released.get()).toString(),
                        )
                    },
                )
            }
            cleanup {
                val data = checkNotNull(observation)
                check(data.getBoolean("callbacksRestored") && data.getInt("observerErrors") == 0) {
                    "TOUCH_OBSERVER_RESTORATION_REQUIRED"
                }
                if (inputFailure == null) {
                    val longTap = data.getInt("longTapCallbacks") > 0 && data.getInt("longTapHandled") > 0
                    val exactMenu = data.getBoolean("exactMenuObservedInLongTap")
                    check(longTap && exactMenu && data.getBoolean("longTapMatchesWindowDown")) {
                        "ACTUAL_OWN_LONG_PRESS_REQUIRED"
                    }
                }
            }
            cleanupFailure?.let { inputFailure?.addSuppressed(it) ?: throw it }
        }
    }

    /** Main-thread, read-only observation of our own callback/gesture state; no event is retained. */
    private inner class PageInputProbe(
        private val activity: ReaderActivity,
        private val page: ReaderPage,
        x: Int,
        y: Int,
    ) {
        private val viewer = checkNotNull(activity.viewModel.state.value.viewer as? PagerViewer)
        private val pager = viewer.pager
        private val originalWindow = checkNotNull(activity.window.callback)
        private val originalLongTap = checkNotNull(pager.longTapListener)
        private val detector = Pager::class.java.getDeclaredField("gestureDetector")
            .apply { isAccessible = true }.get(pager) as GestureDetectorWithLongTap
        private val detectorDown = GestureDetectorWithLongTap::class.java.getDeclaredField("lastDownEvent")
            .apply { isAccessible = true }
        private val enabled = Pager::class.java.getDeclaredField("isGestureDetectorEnabled")
            .apply { isAccessible = true }
        private val beforeDown = lastDownTime()
        private val beforeUp = detector.lastTapUp
        private val counts = IntArray(5)
        private var lastWindowDown = 0L
        private var lastWindowUp = 0L
        private var lastLongTapDown = 0L
        private var longTaps = 0
        private var handledLongTaps = 0
        private var exactMenuInCallback = false
        private var disabledBeforeDispatch = 0
        private var disabledAfterDispatch = 0
        private var observerErrors = 0
        private var observerFailure: Throwable? = null
        private val buttonsAtPoint = viewTree(activity.window.decorView)
            .filterIsInstance<ReaderButton>().count {
                val rect = Rect()
                val origin = IntArray(2)
                it.getLocationOnScreen(origin)
                it.isShown && it.isEnabled && it.getLocalVisibleRect(rect) &&
                    rect.apply { offset(origin[0], origin[1]) }.contains(x, y)
            }
        private val observedWindow = object : Window.Callback by originalWindow {
            override fun dispatchTouchEvent(event: MotionEvent): Boolean {
                observe {
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            counts[0]++
                            lastWindowDown = event.downTime
                        }
                        MotionEvent.ACTION_MOVE -> counts[1]++
                        MotionEvent.ACTION_UP -> {
                            counts[2]++
                            lastWindowUp = event.eventTime
                        }
                        MotionEvent.ACTION_CANCEL -> counts[3]++
                        else -> counts[4]++
                    }
                    if (!enabled.getBoolean(pager)) disabledBeforeDispatch++
                }
                return try {
                    originalWindow.dispatchTouchEvent(event)
                } finally {
                    observe { if (!enabled.getBoolean(pager)) disabledAfterDispatch++ }
                }
            }
        }
        private val observedLongTap: (MotionEvent) -> Boolean = { event ->
            observe {
                longTaps++
                lastLongTapDown = event.downTime
            }
            originalLongTap(event).also { handled ->
                observe {
                    if (handled) handledLongTaps++
                    exactMenuInCallback = exactMenuInCallback ||
                        (activity.viewModel.state.value.dialog as? ReaderViewModel.Dialog.PageActions)
                            ?.page === page
                }
            }
        }

        init {
            activity.window.callback = observedWindow
            pager.longTapListener = observedLongTap
        }

        private fun lastDownTime(): Long? = (detectorDown.get(detector) as? MotionEvent)?.downTime

        private fun observe(action: () -> Unit) {
            try {
                action()
            } catch (caught: Throwable) {
                observerErrors++
                if (observerFailure == null) observerFailure = caught
            }
        }

        fun close(): JSONObject {
            var afterDown: Long? = null
            var afterUp: Long? = null
            var enabledAfter = false
            var activeAfter = false
            try {
                observe {
                    afterDown = lastDownTime()
                    afterUp = detector.lastTapUp
                    enabledAfter = enabled.getBoolean(pager)
                    activeAfter = (pager.adapter as PagerViewerAdapter).items
                        .getOrNull(pager.currentItem) === page
                }
            } finally {
                observe {
                    check(pager.longTapListener === observedLongTap) {
                        "OWN_LONG_TAP_CALLBACK_REQUIRED"
                    }
                    pager.longTapListener = originalLongTap
                }
                observe {
                    check(activity.window.callback === observedWindow) {
                        "OWN_WINDOW_CALLBACK_REQUIRED"
                    }
                    activity.window.callback = originalWindow
                }
            }
            val observation = JSONObject().put("windowDown", counts[0]).put("windowMove", counts[1])
                .put("windowUp", counts[2]).put("windowCancel", counts[3]).put("windowOther", counts[4])
                .put("detectorNewDownMatchesWindow", afterDown != beforeDown && afterDown == lastWindowDown)
                .put("detectorNewUpMatchesWindow", afterUp != null && afterUp != beforeUp && afterUp == lastWindowUp)
                .put("detectorUpScope", "Tap-eligible releases only")
                .put("longTapCallbacks", longTaps).put("longTapHandled", handledLongTaps)
                .put("longTapMatchesWindowDown", longTaps > 0 && lastLongTapDown == lastWindowDown)
                .put("exactMenuObservedInLongTap", exactMenuInCallback)
                .put("visibleReaderButtonsAtInput", buttonsAtPoint)
                .put("disabledBeforeWindowDispatch", disabledBeforeDispatch)
                .put("disabledAfterWindowDispatch", disabledAfterDispatch)
                .put("gestureDetectorEnabledAfter", enabledAfter)
                .put("longTapConfigAfter", viewer.config.longTapEnabled)
                .put("activeAdapterPageAfter", activeAfter).put("observerErrors", observerErrors)
                .put("observerFailureClass", observerFailure?.javaClass?.name ?: JSONObject.NULL)
            return observation.put(
                "callbacksRestored",
                pager.longTapListener === originalLongTap && activity.window.callback === originalWindow,
            )
        }
    }

    private fun awaitDisplayed(
        scenario: ActivityScenario<ReaderActivity>,
        page: ReaderPage,
        geometry: ReaderInputGeometry,
    ) {
        waitFor(30_000) {
            var ready = false
            scenario.onActivity { activity ->
                val bounds = Rect()
                val holder = viewTree(activity.window.decorView)
                    .filterIsInstance<PagerPageHolder>().firstOrNull {
                        it.page === page && it.isShown && it.getGlobalVisibleRect(bounds) &&
                            bounds.width() >= it.width * 0.95f
                    }
                val image = holder?.let {
                    viewTree(it).filterIsInstance<SubsamplingScaleImageView>().firstOrNull()
                }
                ready = readerWindowReady(activity) &&
                    (activity.viewModel.state.value.viewer as? PagerViewer)?.config?.longTapEnabled == true &&
                    activity.viewModel.state.value.currentPage == 1 && page.status == Page.State.Ready &&
                    image?.isReady == true && image.isImageLoaded && image.sWidth == geometry.width &&
                    image.sHeight == geometry.height
            }
            ready
        }
    }

    private data class ScreenGeometry(
        val holder: Rect,
        val crop: Rect,
        val imageOrigin: List<Int>,
        val imageSize: List<Int>,
        val sourceMapping: List<Float>,
        val brightnessOverlay: Int,
    )

    private data class ScreenCrop(val geometry: ScreenGeometry, val pixels: IntArray)

    /**
     * Generated neutral text uses a fixed source crop. Other input uses visible image content
     * clipped away from system bars, controls and toasts. Both require exact stable pixels;
     * no whole-screen/error-tolerant comparison, screenshot storage or pixel reporting occurs.
     */
    private fun stableScreenCrop(
        scenario: ActivityScenario<ReaderActivity>,
        page: ReaderPage,
        input: ReaderInputGeometry,
        expectedGeometry: ScreenGeometry? = null,
        mustDifferFrom: IntArray? = null,
        mustEqualTo: IntArray? = null,
    ): ScreenCrop {
        scenario.onActivity { it.hideMenu() }
        var last: ScreenCrop? = null
        var stableFrames = 0
        var result: ScreenCrop? = null
        waitFor(30_000) {
            val before = screenGeometry(scenario, page, input)
            if (before == null || expectedGeometry?.let { it != before } == true) {
                last = null
                stableFrames = 0
                false
            } else {
                val screenshot = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                val pixels = try {
                    val rect = before.crop
                    check(Rect(0, 0, screenshot.width, screenshot.height).contains(rect)) {
                        "SCREEN_CROP_OUTSIDE_SCREEN"
                    }
                    IntArray(rect.width() * rect.height()).also {
                        screenshot.getPixels(
                            it,
                            0,
                            rect.width(),
                            rect.left,
                            rect.top,
                            rect.width(),
                            rect.height(),
                        )
                    }
                } finally {
                    screenshot.recycle()
                }
                val after = screenGeometry(scenario, page, input)
                val eligible = before == after &&
                    (mustDifferFrom == null || !pixels.contentEquals(mustDifferFrom)) &&
                    (mustEqualTo == null || pixels.contentEquals(mustEqualTo))
                if (!eligible) {
                    last = null
                    stableFrames = 0
                    false
                } else {
                    val previous = last
                    stableFrames =
                        if (previous != null && previous.geometry == before &&
                            previous.pixels.contentEquals(pixels)
                        ) {
                            stableFrames + 1
                        } else {
                            1
                        }
                    last = ScreenCrop(before, pixels)
                    if (stableFrames >= 3) result = last
                    if (stableFrames < 3) SystemClock.sleep(150)
                    stableFrames >= 3
                }
            }
        }
        return checkNotNull(result)
    }

    private fun screenGeometry(
        scenario: ActivityScenario<ReaderActivity>,
        page: ReaderPage,
        input: ReaderInputGeometry,
    ): ScreenGeometry? {
        var result: ScreenGeometry? = null
        scenario.onActivity { activity ->
            if (!readerWindowReady(activity)) return@onActivity
            val state = activity.viewModel.state.value
            if (state.currentPage != 1 || state.currentChapter !== page.chapter || state.dialog != null ||
                state.menuVisible || state.liveTranslateProgress != null ||
                state.onlinePageProgress != null ||
                state.translationDownloadPending || page.status != Page.State.Ready || page.isOriginalPreview
            ) {
                return@onActivity
            }
            val holderBounds = Rect()
            val holder = viewTree(activity.window.decorView)
                .filterIsInstance<PagerPageHolder>().singleOrNull {
                    it.page === page && it.isShown && it.getGlobalVisibleRect(holderBounds) &&
                        holderBounds.width() >= it.width * 0.95f
                } ?: return@onActivity
            val rootOrigin = IntArray(2)
            holder.rootView.getLocationOnScreen(rootOrigin)
            holderBounds.offset(rootOrigin[0], rootOrigin[1])
            val image = viewTree(holder).filterIsInstance<SubsamplingScaleImageView>().firstOrNull()
                ?: return@onActivity
            if (!image.isReady || !image.isImageLoaded || image.sWidth != input.width ||
                image.sHeight != input.height
            ) {
                return@onActivity
            }
            val origin = IntArray(2)
            image.getLocationOnScreen(origin)
            val top = if (input.neutralTextCrop) {
                image.sourceToViewCoord(180f, 250f)
            } else {
                image.sourceToViewCoord(0f, 0f)
            }
            val bottom = if (input.neutralTextCrop) {
                image.sourceToViewCoord(1050f, 1100f)
            } else {
                image.sourceToViewCoord(input.width.toFloat(), input.height.toFloat())
            }
            if (top == null || bottom == null) return@onActivity
            val crop = Rect(
                (origin[0] + top.x).roundToInt(),
                (origin[1] + top.y).roundToInt(),
                (origin[0] + bottom.x).roundToInt(),
                (origin[1] + bottom.y).roundToInt(),
            )
            val visible = Rect()
            if (!image.getLocalVisibleRect(visible)) return@onActivity
            visible.offset(origin[0], origin[1])
            val decor = Rect()
            if (!activity.window.decorView.getGlobalVisibleRect(decor)) return@onActivity
            decor.offset(rootOrigin[0], rootOrigin[1])
            val density = activity.resources.displayMetrics.density
            if (!input.neutralTextCrop) {
                val contentViewport = Rect(
                    maxOf(visible.left, holderBounds.left, decor.left),
                    maxOf(visible.top, holderBounds.top, (decor.top + 96 * density).roundToInt() + 2),
                    minOf(visible.right, holderBounds.right, decor.right),
                    minOf(
                        visible.bottom,
                        holderBounds.bottom,
                        (decor.bottom - 160 * density).roundToInt() - 2,
                    ),
                )
                if (!crop.intersect(contentViewport)) return@onActivity
                crop.inset(2, 2)
            }
            if (!visible.contains(crop) || !holderBounds.contains(crop) ||
                crop.width() < 100 || crop.height() < 100 ||
                crop.top <= decor.top + 96 * density || crop.bottom >= decor.bottom - 160 * density
            ) {
                return@onActivity
            }
            result = ScreenGeometry(
                Rect(holderBounds),
                crop,
                origin.toList(),
                listOf(image.width, image.height),
                listOf(image.scale, top.x, top.y, bottom.x, bottom.y),
                state.brightnessOverlayValue,
            )
        }
        return result
    }

    private fun viewTree(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) yieldAll(viewTree(view.getChildAt(index)))
        }
    }

    private fun waitFor(timeoutMs: Long, predicate: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + timeoutMs
        while (!predicate()) {
            check(SystemClock.elapsedRealtime() < until) { "NATIVE_PENDING_READER_STAGE_TIMED_OUT" }
            SystemClock.sleep(25)
        }
    }

    private fun readerNullableField(owner: Any, name: String): Any? =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)

    private fun readerField(owner: Any, name: String): Any = checkNotNull(readerNullableField(owner, name))

    private companion object {
        const val HOST_RELEASE_ACTION = "app.yomitori.yakuyomi.audit.NATIVE_PENDING_INPUT_RELEASE"
        const val UUID_PATTERN = "[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"
    }
}

private data class NativePendingReportReceipt(val bytes: Int, val sha256: String)

private class NativePendingReportOwner private constructor(
    private val cache: File,
    private val cacheIdentity: StructStat,
    private val directory: File,
    private val directoryIdentity: StructStat,
    private val file: File,
    private val fileIdentity: StructStat,
) {
    fun checkpoint(report: JSONObject): NativePendingReportReceipt {
        boundary()
        report.put(
            "privateOwnership",
            JSONObject().put("directory", identity(directoryIdentity))
                .put("result", identity(fileIdentity)),
        )
        val bytes = report.toString().toByteArray(Charsets.UTF_8)
        check(bytes.size in 1..65_536) { "BOUNDED_PRIVATE_REPORT_REQUIRED" }
        val fd = Os.open(file.path, OsConstants.O_WRONLY or OsConstants.O_NOFOLLOW, 0)
        var failure: Throwable? = null
        try {
            regular(Os.fstat(fd))
            boundary()
            Os.ftruncate(fd, 0L)
            var offset = 0
            while (offset < bytes.size) {
                val count = Os.write(fd, bytes, offset, minOf(16_384, bytes.size - offset))
                check(count > 0 && count <= bytes.size - offset)
                offset += count
            }
            Os.fsync(fd)
            regular(Os.fstat(fd))
            check(Os.fstat(fd).st_size == bytes.size.toLong())
        } catch (caught: Throwable) {
            failure = caught
            throw caught
        } finally {
            closeNativePendingDescriptor(fd, failure)
        }
        boundary()
        check(Os.lstat(file.path).st_size == bytes.size.toLong())
        return NativePendingReportReceipt(
            bytes.size,
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 255) },
        )
    }

    private fun boundary() {
        check(
            cache.canonicalFile == cache && directory.parentFile == cache &&
                directory.canonicalFile == directory,
        )
        val currentCache = Os.lstat(cache.path)
        check(
            OsConstants.S_ISDIR(currentCache.st_mode) && currentCache.st_uid == Process.myUid() &&
                currentCache.st_dev == cacheIdentity.st_dev && currentCache.st_ino == cacheIdentity.st_ino,
        )
        val currentDirectory = Os.lstat(directory.path)
        check(
            OsConstants.S_ISDIR(currentDirectory.st_mode) && currentDirectory.st_uid == Process.myUid() &&
                currentDirectory.st_dev == directoryIdentity.st_dev &&
                currentDirectory.st_ino == directoryIdentity.st_ino &&
                currentDirectory.st_mode and 0x1FF == 0x1C0,
        )
        check(file.parentFile == directory && file.canonicalFile == file)
        check(checkNotNull(directory.list()).toList() == listOf("result.json"))
        regular(Os.lstat(file.path))
    }

    private fun regular(stat: StructStat) {
        check(
            OsConstants.S_ISREG(stat.st_mode) && stat.st_uid == Process.myUid() && stat.st_nlink == 1L &&
                stat.st_mode and 0x1FF == 0x180 && stat.st_dev == fileIdentity.st_dev &&
                stat.st_ino == fileIdentity.st_ino,
        )
    }

    private fun identity(stat: StructStat): JSONObject = JSONObject().put("device", stat.st_dev)
        .put("inode", stat.st_ino)
        .put("uid", stat.st_uid).put("gid", stat.st_gid).put("permissionsLow0777", stat.st_mode and 0x1FF)
        .put("links", stat.st_nlink).put("regular", OsConstants.S_ISREG(stat.st_mode))

    companion object {
        fun create(context: Context, runId: String): NativePendingReportOwner {
            val cache = context.cacheDir.canonicalFile
            val cacheIdentity = Os.lstat(cache.path)
            check(OsConstants.S_ISDIR(cacheIdentity.st_mode) && cacheIdentity.st_uid == Process.myUid())
            val directory = File(cache, "native-pending-page-reader-$runId")
            check(
                directory.parentFile == cache && directory.canonicalFile == directory &&
                    !Files.exists(directory.toPath(), NOFOLLOW_LINKS),
            )
            Os.mkdir(directory.path, 0x1C0) // 0700; keep any inherited setgid bit.
            val directoryIdentity = Os.lstat(directory.path)
            check(
                OsConstants.S_ISDIR(directoryIdentity.st_mode) &&
                    directoryIdentity.st_uid == Process.myUid() &&
                    directoryIdentity.st_dev == cacheIdentity.st_dev &&
                    directoryIdentity.st_mode and 0x1FF == 0x1C0,
            )
            val file = File(directory, "result.json")
            val fd = Os.open(
                file.path,
                OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW,
                0x180,
            )
            var failure: Throwable? = null
            val fileIdentity = try {
                Os.fstat(fd).also { stat ->
                    check(
                        OsConstants.S_ISREG(stat.st_mode) && stat.st_uid == Process.myUid() &&
                            stat.st_nlink == 1L &&
                            stat.st_mode and 0x1FF == 0x180 && stat.st_dev == directoryIdentity.st_dev,
                    )
                }
            } catch (caught: Throwable) {
                failure = caught
                throw caught
            } finally {
                closeNativePendingDescriptor(fd, failure)
            }
            val owner = NativePendingReportOwner(
                cache,
                cacheIdentity,
                directory,
                directoryIdentity,
                file,
                fileIdentity,
            )
            owner.boundary()
            return owner
        }
    }
}

private fun closeNativePendingDescriptor(fd: FileDescriptor, failure: Throwable?) {
    try {
        Os.close(fd)
    } catch (close: Throwable) {
        if (failure == null) throw close
        if (close !== failure) failure.addSuppressed(close)
    }
}

private fun nativePendingSha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
    .joinToString("") { "%02x".format(it.toInt() and 255) }
