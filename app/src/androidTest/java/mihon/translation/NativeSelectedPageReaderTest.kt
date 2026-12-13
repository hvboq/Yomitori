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
import android.view.Display
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.accessibility.AccessibilityEvent
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.preference.PreferenceManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import app.cash.sqldelight.async.coroutines.awaitAsList
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.crash.TraceLog
import eu.kanade.tachiyomi.data.translation.EngineConfigMapping
import eu.kanade.tachiyomi.data.translation.EngineDiagnosticAvailability
import eu.kanade.tachiyomi.data.translation.OriginalMaterial
import eu.kanade.tachiyomi.data.translation.PageDiagnosticGeometryStatus
import eu.kanade.tachiyomi.data.translation.PageDiagnosticRegionState
import eu.kanade.tachiyomi.data.translation.PageDiagnosticSnapshot
import eu.kanade.tachiyomi.data.translation.PageMaterials
import eu.kanade.tachiyomi.data.translation.PageProcessingOutcome
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import eu.kanade.tachiyomi.data.translation.toDiagnosticJson
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.loader.OnlineTranslatedPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderOrientation
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import eu.kanade.tachiyomi.ui.reader.viewer.GestureDetectorWithLongTap
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderButton
import eu.kanade.tachiyomi.ui.reader.viewer.pager.Pager
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerPageHolder
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerViewer
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerViewerAdapter
import eu.kanade.tachiyomi.ui.translation.translationFailureMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import li.joye.yakuyomi.engine.Detector
import li.joye.yakuyomi.engine.EngineTrace
import li.joye.yakuyomi.engine.Inpainter
import li.joye.yakuyomi.engine.InternalEngineApi
import li.joye.yakuyomi.engine.LlmTranslator
import li.joye.yakuyomi.engine.Ocr
import li.joye.yakuyomi.engine.OcrRuntimeVariant
import li.joye.yakuyomi.engine.OcrSelectionDiagnostics
import li.joye.yakuyomi.engine.Pipeline
import mihon.source.hitomi.HitomiSource
import mihon.testprovider.SafAliasDocumentsProvider.ReadFaultMode
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.data.Database
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.URI
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt

/**
 * One page: real downloader, Reader page-action UI and native OCR. The original method
 * always uses a synthetic loopback translation response; the independent live method requires
 * its own explicit opt-in, run UUID, endpoint and model. A third independently opted-in method
 * delegates one selected real Hitomi page. These methods make no performance or quality claims.
 * The AOT selector also overlaps a public depth-two chapter with the same scoped native service.
 * All mutable dependencies and page files belong to OnlineReaderFlowScope's UUID graph.
 */
@RunWith(AndroidJUnit4::class)
class NativeSelectedPageReaderTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test(timeout = 900_000)
    fun downloadedHttpPageUsesNativeOcrAndTheRealTranslatePageMenu(): Unit = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        requireReaderAdmission()
        check(arguments.getString("nativeSelectedPageReader") == "true") { "EXPLICIT_OPT_IN_REQUIRED" }
        val runId = readerRunId(arguments, "nativeSelectedPageReaderRunId")
        val readerModelFolders = arguments.getString("readerModelFolders") == "true"
        val readerModelOpenFailure = arguments.getString("readerModelOpenFailure") == "true"
        val modelFailure = when (arguments.getString("readerModelStreamFailure")) {
            null -> if (readerModelOpenFailure) ReadFaultMode.OPEN else null
            "short" -> ReadFaultMode.SHORT_STREAM
            "error" -> ReadFaultMode.STREAM_ERROR
            else -> error("Expected short or error for readerModelStreamFailure")
        }
        check(!readerModelOpenFailure || modelFailure == ReadFaultMode.OPEN)
        // Live arguments are ignored. Only the DNS failure probe uses an unresolvable hostname.
        runDownloadedHttpPageReader(
            runId,
            live = null,
            readerModelFolders = readerModelFolders,
            modelFailure = modelFailure,
            readOnlyCache = arguments.getString("readerModelCacheReadOnly") == "true",
            dnsRecovery = arguments.getString("readerDnsRecovery"),
            requestRejection = arguments.getString("readerCustomRequestRejection"),
            oversizedGatewayFirstRequest = arguments.getString("readerOversizedGateway") == "true",
            gatewayRetryAfterSeconds = when (arguments.getString("readerBoundedGatewayReplay")) {
                "true" -> 0
                "long" -> 120
                else -> null
            },
        )
    }

    @Test(timeout = 900_000)
    fun downloadedHttpPageOrdersSplitVerticalColumnTopToBottomViaTranslatePageMenu(): Unit = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        requireReaderAdmission()
        check(arguments.getString("nativeVerticalSplitOrder") == "true")
        check(arguments.getString("configureTranslation") != "true")
        val runId = readerRunId(arguments, "nativeSelectedPageReaderRunId")
        runDownloadedHttpPageReader(runId, live = null, verticalSplitFixture = true)
    }

    @Test(timeout = 900_000)
    fun downloadedHttpPageUsesNativeOcrAndLiveTranslationServerViaTheRealTranslatePageMenu(): Unit = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        requireReaderAdmission()
        check(arguments.getString("nativeSelectedPageReaderLive") == "true") { "EXPLICIT_LIVE_OPT_IN_REQUIRED" }
        val runId = readerRunId(arguments, "nativeSelectedPageReaderLiveRunId")
        check(runId != arguments.getString("nativeSelectedPageReaderRunId")) { "INDEPENDENT_LIVE_RUN_UUID_REQUIRED" }
        val httpTraceArg = arguments.getString("nativeSelectedPageReaderHttpTrace")
        check(httpTraceArg in listOf(null, "true", "false")) { "EXPLICIT_READER_HTTP_TRACE_BOOLEAN_REQUIRED" }
        runDownloadedHttpPageReader(
            runId,
            liveConfiguration(arguments),
            httpTrace = if (httpTraceArg == "true") NativeReaderHttpTrace() else null,
        )
    }

    @Test(timeout = 900_000)
    fun downloadedPageOverlapsProductionAotDepthTwoAndLiveServer(): Unit = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        requireReaderAdmission()
        check(arguments.getString("nativeAotDepthTwoReader") == "true") {
            "EXPLICIT_AOT_DEPTH_TWO_READER_OPT_IN_REQUIRED"
        }
        val runId = readerRunId(arguments, "nativeAotDepthTwoReaderRunId")
        check(
            listOf("nativeSelectedPageReaderRunId", "nativeSelectedPageReaderLiveRunId")
                .none { arguments.getString(it) == runId },
        ) { "INDEPENDENT_AOT_DEPTH_TWO_READER_RUN_UUID_REQUIRED" }
        runDownloadedHttpPageReader(runId, liveConfiguration(arguments), aotDepthTwo = true)
    }

    @Test(timeout = 900_000)
    fun downloadedHitomiPageOverlapsProductionChapterWithSavedProfile(): Unit = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        requireReaderAdmission()
        check(arguments.getString("nativeHitomiProfileOverlapReader") == "true") {
            "EXPLICIT_HITOMI_PROFILE_OVERLAP_OPT_IN_REQUIRED"
        }
        val runId = readerRunId(arguments, "nativeHitomiProfileOverlapReaderRunId")
        check(
            listOf(
                "nativeSelectedPageReaderRunId",
                "nativeSelectedPageReaderLiveRunId",
                "nativeHitomiPageReaderLiveRunId",
                "nativeAotDepthTwoReaderRunId",
            )
                .none { arguments.getString(it) == runId },
        ) { "INDEPENDENT_HITOMI_PROFILE_OVERLAP_RUN_UUID_REQUIRED" }
        val readerPath = arguments.getString("hitomiReader").orEmpty()
        check(readerPath.matches(Regex("/reader/[1-9][0-9]{0,17}\\.html"))) { "EXPLICIT_RELATIVE_READER_REQUIRED" }
        val page = arguments.getString("hitomiPage").orEmpty()
        check(page.matches(Regex("[1-3]"))) { "EXPLICIT_SINGLE_FRONT_PAGE_REQUIRED" }
        runDownloadedHttpPageReader(
            runId,
            liveConfiguration(arguments),
            HitomiSelection(readerPath, page.toInt()),
            aotDepthTwo = true,
        )
    }

    @Test(timeout = 900_000)
    fun downloadedSingleHitomiPageUsesNativeOcrAndLiveServerViaTheRealTranslatePageMenu(): Unit = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        requireReaderAdmission()
        check(arguments.getString("nativeHitomiPageReaderLive") == "true") { "EXPLICIT_HITOMI_LIVE_OPT_IN_REQUIRED" }
        val runId = readerRunId(arguments, "nativeHitomiPageReaderLiveRunId")
        check(
            runId != arguments.getString("nativeSelectedPageReaderRunId") &&
                runId != arguments.getString("nativeSelectedPageReaderLiveRunId"),
        ) { "INDEPENDENT_HITOMI_LIVE_RUN_UUID_REQUIRED" }
        val readerPath = arguments.getString("hitomiReader").orEmpty()
        check(readerPath.matches(Regex("/reader/[1-9][0-9]{0,17}\\.html"))) { "EXPLICIT_RELATIVE_READER_REQUIRED" }
        val page = arguments.getString("hitomiPage").orEmpty()
        check(page.matches(Regex("[1-3]"))) { "EXPLICIT_SINGLE_FRONT_PAGE_REQUIRED" }
        runDownloadedHttpPageReader(runId, liveConfiguration(arguments), HitomiSelection(readerPath, page.toInt()))
    }

    /** Functional failures remain failures; the additional trace contains transport metadata only. */
    @Test(timeout = 900_000)
    fun downloadedSingleHitomiPageRecordsHttpTransportViaTheRealTranslatePageMenu(): Unit = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        requireReaderAdmission()
        check(arguments.getString("nativeHitomiPageReaderHttpTrace") == "true") {
            "EXPLICIT_READER_HTTP_TRACE_OPT_IN_REQUIRED"
        }
        val runId = readerRunId(arguments, "nativeHitomiPageReaderHttpTraceRunId")
        check(
            listOf(
                "nativeSelectedPageReaderRunId",
                "nativeSelectedPageReaderLiveRunId",
                "nativeHitomiPageReaderLiveRunId",
                "nativeHitomiPageReaderOcrTraceRunId",
            ).none { arguments.getString(it) == runId },
        ) { "INDEPENDENT_READER_HTTP_TRACE_RUN_UUID_REQUIRED" }
        val readerPath = arguments.getString("hitomiReader").orEmpty()
        check(readerPath.matches(Regex("/reader/[1-9][0-9]{0,17}\\.html"))) { "EXPLICIT_RELATIVE_READER_REQUIRED" }
        val page = arguments.getString("hitomiPage").orEmpty()
        check(page.matches(Regex("[1-3]"))) { "EXPLICIT_SINGLE_FRONT_PAGE_REQUIRED" }
        runDownloadedHttpPageReader(
            runId,
            liveConfiguration(arguments),
            HitomiSelection(readerPath, page.toInt()),
            httpTrace = NativeReaderHttpTrace(),
        )
    }

    /** Diagnostic collection may finish with PARTIAL; it never declares that page fully translated. */
    @Test(timeout = 900_000)
    fun downloadedSingleHitomiPageRecordsActualOcrSelectionViaTheRealTranslatePageMenu(): Unit = runBlocking {
        val arguments = InstrumentationRegistry.getArguments()
        requireReaderAdmission()
        check(arguments.getString("nativeHitomiPageReaderOcrTrace") == "true") {
            "EXPLICIT_READER_OCR_TRACE_OPT_IN_REQUIRED"
        }
        val runId = readerRunId(arguments, "nativeHitomiPageReaderOcrTraceRunId")
        check(
            listOf(
                "nativeSelectedPageReaderRunId",
                "nativeSelectedPageReaderLiveRunId",
                "nativeHitomiPageReaderLiveRunId",
            )
                .none { arguments.getString(it) == runId },
        ) { "INDEPENDENT_READER_OCR_TRACE_RUN_UUID_REQUIRED" }
        val readerPath = arguments.getString("hitomiReader").orEmpty()
        check(readerPath.matches(Regex("/reader/[1-9][0-9]{0,17}\\.html"))) { "EXPLICIT_RELATIVE_READER_REQUIRED" }
        val page = arguments.getString("hitomiPage").orEmpty()
        check(page.matches(Regex("[1-3]"))) { "EXPLICIT_SINGLE_FRONT_PAGE_REQUIRED" }
        runDownloadedHttpPageReader(
            runId,
            liveConfiguration(arguments),
            HitomiSelection(readerPath, page.toInt()),
            NativeReaderOcrTrace(context, runId),
        )
    }

    private fun liveConfiguration(arguments: Bundle): LiveTranslationConfig {
        check(arguments.getString("configureTranslation") != "true") { "PERSISTENT_CONFIGURATION_NOT_ALLOWED" }
        val base = arguments.getString("liveTranslationBase").orEmpty()
        val model = arguments.getString("liveTranslationModel").orEmpty()
        val uri = runCatching { URI(base) }.getOrNull()
        check(
            base.isNotBlank() && base.length <= 2048 && base.none(Char::isISOControl) &&
                uri != null && uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank(),
        ) { "EXPLICIT_LIVE_BASE_REQUIRED" }
        check(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) {
            "LIVE_BASE_MUST_NOT_CONTAIN_CREDENTIALS_QUERY_OR_FRAGMENT"
        }
        check(uri.port == -1 || uri.port in 1..65535) { "VALID_LIVE_PORT_REQUIRED" }
        check(model.isNotBlank() && model.length <= 256 && model.none(Char::isISOControl)) {
            "EXPLICIT_LIVE_MODEL_REQUIRED"
        }
        return LiveTranslationConfig(base, model)
    }

    private fun requireReaderAdmission() {
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS) { "ARM64_PROCESS_REQUIRED" }
    }

    private fun readerRunId(arguments: Bundle, key: String): String = arguments.getString(key).orEmpty().also {
        check(it.matches(Regex(UUID_PATTERN)) && UUID.fromString(it).toString() == it) {
            "CANONICAL_RUN_UUID_REQUIRED"
        }
    }

    private data class LiveTranslationConfig(val base: String, val model: String)
    private data class HitomiSelection(val readerPath: String, val pageNumber: Int)
    private data class ReaderInputGeometry(val width: Int, val height: Int, val cc0Balloon: Boolean)

    @OptIn(InternalEngineApi::class)
    private fun completedNativeOcrLines(trace: OcrSelectionDiagnostics): Int {
        val snapshot = trace.snapshot()
        assertFalse("Incomplete OCR trace", snapshot.truncated)
        return snapshot.events.count {
            it.type == OcrSelectionDiagnostics.EventType.LINE_END && it.errorClass == null &&
                (it.nativeCallsCompleted ?: 0L) > 0 && it.nativeCallsStarted == it.nativeCallsCompleted
        }
    }

    @OptIn(InternalEngineApi::class)
    private suspend fun runDownloadedHttpPageReader(
        runId: String,
        live: LiveTranslationConfig?,
        hitomiSelection: HitomiSelection? = null,
        ocrTrace: NativeReaderOcrTrace? = null,
        httpTrace: NativeReaderHttpTrace? = null,
        aotDepthTwo: Boolean = false,
        verticalSplitFixture: Boolean = false,
        readerModelFolders: Boolean = false,
        modelFailure: ReadFaultMode? = null,
        readOnlyCache: Boolean = false,
        requestRejection: String? = null,
        dnsRecovery: String? = null,
        oversizedGatewayFirstRequest: Boolean = false,
        gatewayRetryAfterSeconds: Int? = null,
    ) {
        val backgroundRetry = requestRejection == "background"
        val retryOcr = if (backgroundRetry) OcrSelectionDiagnostics(maxLines = 32, maxEvents = 1024) else null
        var firstAttemptOcrLines = 0
        val rejectFirstPageRequest = requestRejection == "true" || backgroundRetry
        val baseFragment = dnsRecovery == "base-fragment"
        val unresolvedServer = dnsRecovery == "true" || baseFragment
        val boundedGatewayReplay = gatewayRetryAfterSeconds != null
        val expectedGatewayPosts = if (gatewayRetryAfterSeconds == 0) 2 else 1
        check(!readOnlyCache || (modelFailure == null && !readerModelFolders))
        val testModelFailure = modelFailure != null || readOnlyCache
        check(!rejectFirstPageRequest || (live == null && !readerModelFolders && !testModelFailure))
        check(
            !oversizedGatewayFirstRequest || (
                live == null && !readerModelFolders && !testModelFailure &&
                    !rejectFirstPageRequest && !aotDepthTwo && !verticalSplitFixture
                ),
        )
        check(
            !boundedGatewayReplay || (
                live == null && !readerModelFolders && !testModelFailure &&
                    !rejectFirstPageRequest && !oversizedGatewayFirstRequest &&
                    !aotDepthTwo && !verticalSplitFixture
                ),
        )
        check(
            !unresolvedServer || (
                live == null && !readerModelFolders && !testModelFailure && !rejectFirstPageRequest &&
                    !boundedGatewayReplay && !oversizedGatewayFirstRequest && !aotDepthTwo && !verticalSplitFixture
                ),
        )
        val expectedLogicalPageRequests = if (rejectFirstPageRequest || boundedGatewayReplay) 2 else 1
        val expectedFixturePosts = when {
            boundedGatewayReplay -> expectedGatewayPosts + 1
            rejectFirstPageRequest || oversizedGatewayFirstRequest -> 2
            else -> 1
        }
        check(!(readerModelFolders && modelFailure != null)) { "MUTUALLY_EXCLUSIVE_READER_MODEL_MODES" }
        check(!testModelFailure || (live == null && !aotDepthTwo && !verticalSplitFixture)) {
            "READER_MODEL_OPEN_FAILURE_REQUIRES_LOOPBACK_FIXTURE"
        }
        check(!aotDepthTwo || (live != null && ocrTrace == null && httpTrace == null))
        val savedProfileOverlap = aotDepthTwo && hitomiSelection != null
        val syntheticTrace = httpTrace?.takeIf { hitomiSelection == null }
        check(hitomiSelection == null || live != null) { "HITOMI_REQUIRES_EXPLICIT_LIVE_CONFIGURATION" }
        check(ocrTrace == null || hitomiSelection != null) { "EXPLICIT_HITOMI_TRACE_SELECTION_REQUIRED" }
        check(httpTrace == null || live != null) { "EXPLICIT_LIVE_HTTP_TRACE_CONFIGURATION_REQUIRED" }
        check(ocrTrace == null || httpTrace == null) { "ONE_EXPLICIT_READER_TRACE_MODE_REQUIRED" }
        val packetPrefix = when {
            savedProfileOverlap -> "nativeHitomiProfileOverlapReader"
            aotDepthTwo -> "nativeAotDepthTwoReader"
            httpTrace != null && hitomiSelection != null -> "nativeHitomiPageReaderHttpTrace"
            ocrTrace != null -> "nativeHitomiPageReaderOcrTrace"
            hitomiSelection != null -> "nativeHitomiPageReaderLive"
            live != null -> "nativeSelectedPageReaderLive"
            else -> "nativeSelectedPageReader"
        }
        val scope = OnlineReaderFlowScope(context, readerModelFolders = readerModelFolders || testModelFailure)
        val started = SystemClock.elapsedRealtime()
        val stages = JSONObject()
        val report = JSONObject().put(
            "schemaVersion",
            if (savedProfileOverlap) {
                8
            } else if (aotDepthTwo) {
                7
            } else if (httpTrace != null && hitomiSelection != null) {
                6
            } else if (ocrTrace != null) {
                1
            } else if (hitomiSelection != null) {
                5
            } else if (live == null) {
                1
            } else {
                2
            },
        )
            .put("runId", runId)
            .put("sessionUuid", scope.uuid.toString()).put("success", false)
            .put("stages", stages).put("logicalPageRequests", JSONObject.NULL)
            .put("physicalHttpPosts", JSONObject.NULL).put("requestedRegions", JSONObject.NULL)
            .put("reopenAdditionalHttpPosts", JSONObject.NULL)
            .put("translationMode", if (live == null) "loopbackFixture" else "liveServer")
            .put("actualHttpAttemptsMeasured", false).put("logicalPageRequestsMeasured", false)
            .put("requestPayloadObserved", false).put("apiKeyUsed", false)
            .put("savedTranslatableRegions", JSONObject.NULL)
            .put("directLlmTranslatorVerified", false).put("reopenDisplayedSavedOutput", false)
            .put("reopenObservationMs", JSONObject.NULL)
        val terminalDiagnostics = hitomiSelection?.let {
            emptyHitomiTerminalDiagnostics().also { report.put("terminalDiagnostics", it) }
        }
        if (hitomiSelection != null) {
            report.put("directLlmTranslatorCheckExecuted", false).put("nativeOwnerCheckExecuted", false)
                .put("nativeOwnerVerified", false)
        }
        if (ocrTrace != null) {
            report.put("diagnosticOnly", true).put("successMeaning", "DIAGNOSTIC_COLLECTION_ONLY")
                .put("fullPageTranslationComplete", false).put("diagnosticCollectionComplete", false)
                .put("ocrSelectionTrace", JSONObject.NULL)
        }
        if (httpTrace != null) {
            report.put("httpTransportTrace", JSONObject.NULL).put("httpTransportCollectionComplete", false)
                .put("httpCollectionIndependentOfFunctionalOutcome", true)
                .put("readerWorkflowSuccess", false).put("fullPageTranslationComplete", false)
                .put("successMeaning", "READER_WORKFLOW_AND_HTTP_COLLECTION_BOTH_REQUIRED")
        }
        live?.let {
            report.put("liveTranslationBaseSha256", sha(it.base.toByteArray(Charsets.UTF_8)))
                .put("liveTranslationModelSha256", sha(it.model.toByteArray(Charsets.UTF_8)))
        }
        var failure: Throwable? = null
        var modelsBefore: Map<String, Pair<Long, String>>? = null
        var translationServer: FixtureTranslationServer? = null
        var overlap: AotReaderOverlapHarness? = null
        var savedProfileFields: List<String>? = null
        var savedMethod: String? = null
        if (savedProfileOverlap) {
            report.put(
                "savedEngineProfile",
                JSONObject().put("preserved", false).put("origin", "copiedSavedAuditPreferences")
                    .put("signatureFieldsExported", false).put("signatureFieldsHashed", false)
                    .put("originalApplicationSingletonUsed", false).put("chapterQueueUiExercised", false)
                    .put("uniqueEncodedInputs", 1).put("repeatedChapterCopies", 4),
            )
        }
        var hitomiSource: NativeHitomiReaderSource? = null
        var reopenRequestBaseline: Int? = null
        var terminalDiagnosticFailure: Throwable? = null
        val diagnosticContext = if (hitomiSelection != null) currentCoroutineContext() else null

        fun requireSavedProfile() {
            if (savedProfileOverlap) {
                check(savedProfileFields != null && savedProfileFields == engineProfile(scope.preferences)) {
                    "SAVED_ENGINE_PROFILE_CHANGED"
                }
            }
        }

        suspend fun stage(name: String, action: suspend () -> Unit) {
            val stageStarted = SystemClock.elapsedRealtime()
            try {
                action()
                stages.put(name, JSONObject().put("passed", true))
            } finally {
                if (!stages.has(name)) stages.put(name, JSONObject().put("passed", false))
                stages.getJSONObject(name).put("elapsedMs", SystemClock.elapsedRealtime() - stageStarted)
            }
        }

        fun progress(phase: String) {
            instrumentation.sendStatus(
                2,
                Bundle().apply {
                    putString(
                        "${packetPrefix}Progress",
                        JSONObject().put("runId", runId).put("sessionUuid", scope.uuid.toString())
                            .put("phase", phase).put("elapsedMs", SystemClock.elapsedRealtime() - started).toString(),
                    )
                },
            )
        }

        try {
            progress("PREPARE_START")
            val prepareStarted = SystemClock.elapsedRealtime()
            try {
                scope.prepare(
                    retryOcr?.let { TranslationEngineService.DiagnosticCapture(it) } ?: ocrTrace?.capture,
                    onEngineCreated = httpTrace?.let { trace -> trace::engineCreated },
                ) // Existing idle, tracing, credential and seven model SHA guards.
                modelsBefore = modelSnapshot()
                stages.put("prepare", JSONObject().put("passed", true))
            } finally {
                if (!stages.has("prepare")) stages.put("prepare", JSONObject().put("passed", false))
                stages.getJSONObject("prepare").put("elapsedMs", SystemClock.elapsedRealtime() - prepareStarted)
            }
            progress("PREPARED")
            if (savedProfileOverlap) {
                savedProfileFields = engineProfile(scope.preferences)
                savedMethod = scope.preferences.inpaintMethod.get()
            }
            val llm = if (live == null) FixtureTranslationServer().also { translationServer = it } else null
            report.put("actualHttpAttemptsMeasured", llm != null && !unresolvedServer)
            if (llm != null) {
                llm.firstResponseIsOversized503 = oversizedGatewayFirstRequest
                configure(scope, llm)
                if (unresolvedServer) scope.set(scope.preferences.apiBase, "https://reader-translation-test.invalid/v1")
                if (InstrumentationRegistry.getArguments().getString("nativeNumericNaN") == "true") {
                    val prefs = scope.preferences
                    scope.set(prefs.segThreshold, "NaN")
                    scope.set(prefs.minProb, "NaN")
                    scope.set(prefs.artStrokeRatio, "NaN")
                    scope.set(prefs.fontScale, "NaN")
                    report.put("nativeNumericNaNInputs", 4)
                }
            } else {
                val configuration = checkNotNull(live)
                configure(
                    scope,
                    configuration.base,
                    configuration.model,
                    if (savedProfileOverlap) {
                        checkNotNull(savedMethod)
                    } else if (aotDepthTwo) {
                        "auto_whole"
                    } else {
                        "boxfill"
                    },
                    preserveEngineProfile = savedProfileOverlap,
                )
            }
            requireSavedProfile()
            assertTrue("PRIVATE_ENGINE_CONFIGURATION_REQUIRED", scope.engine.isReady())
            if (aotDepthTwo && !savedProfileOverlap) {
                scope.engine.warmUp("auto_whole")
                overlap = AotReaderOverlapHarness(context, scope.root, scope.engine, runId)
                report.put("aotReaderOverlap", checkNotNull(overlap).evidence())
            }
            val fixtureOriginal = if (aotDepthTwo && !savedProfileOverlap) {
                checkNotNull(overlap).readerPng
            } else if (verticalSplitFixture) {
                verticalSplitFixturePng()
            } else if (hitomiSelection == null) {
                instrumentation.context.assets.open("native-quality/vertical-punctuation.png").use { it.readBytes() }
                    .also { check(sha(it) == INPUT_SHA) { "EXACT_CC0_INPUT_REQUIRED" } }
            } else {
                null
            }
            val fixture = fixtureOriginal?.let { scope.openServer(listOf(it)) }
            val source = fixture?.source ?: run {
                val selection = checkNotNull(hitomiSelection)
                NativeHitomiReaderSource(
                    checkNotNull(scope.sources.get(HitomiSource.ID) as? HitomiSource) { "REAL_HITOMI_SOURCE_REQUIRED" },
                    scope.uuid,
                    selection.readerPath,
                    selection.pageNumber,
                ).also {
                    hitomiSource = it
                    scope.registerSource(it)
                }
            }
            val repository = Injekt.get<MangaRepository>()
            val manga = repository.insertNetworkManga(
                listOf(
                    Manga.create().copy(
                        source = source.id,
                        url = "/fixture/${scope.uuid}",
                        title = "Online reader synthetic ${scope.uuid}",
                        initialized = true,
                    ),
                ),
            ).single()
            scope.recordManga(manga)
            val chapter = Injekt.get<ChapterRepository>().addAll(
                listOf(
                    Chapter.create().copy(mangaId = manga.id, url = "/chapter", name = "Fixture", chapterNumber = 1.0),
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
            fun requireNoWholeTranslation() {
                check(fixture?.failure == null && llm?.failure == null) { "OWNED_HTTP_FIXTURE_FAILED" }
                check(scope.translations.queueState.value.isEmpty()) { "UNEXPECTED_WHOLE_CHAPTER_QUEUE" }
                check(!scope.translations.isPendingTranslate(chapter.id)) { "UNEXPECTED_PENDING_WHOLE_CHAPTER" }
            }
            stage("download") {
                // Exercise the real public queue/start without creating a background WorkManager
                // service before a Reader Activity exists. The UUID scope owns this downloader.
                scope.downloads.downloadChapters(manga, listOf(chapter), autoStart = false)
                assertTrue("REAL_DOWNLOADER_START_REQUIRED", scope.downloads.downloaderStart())
                waitFor(90_000) {
                    requireNoWholeTranslation()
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
                if (fixture != null) {
                    assertTrue("ACTUAL_IMAGE_HTTP_REQUIRED", fixture.requests.contains("/image/1.png"))
                } else {
                    val evidence = checkNotNull(hitomiSource).evidence()
                    check(
                        evidence.getInt("pageListCalls") == 1 && evidence.getInt("selectedPageCount") == 1 &&
                            evidence.getInt("imageUrlCalls") in 1..4 && evidence.getInt("imageRequestCalls") in 1..4 &&
                            evidence.getInt("applicationInterceptorEntries") > 0 &&
                            evidence.getInt("networkInterceptorEntries") > 0 && evidence.getLong("bodyBytesRead") > 0,
                    ) { "ACTUAL_SINGLE_HITOMI_IMAGE_REQUIRED" }
                }
                llm?.let { assertEquals("DOWNLOAD_MUST_NOT_TRANSLATE", 0, it.requests.size) }
            }
            val directory = checkNotNull(
                scope.provider.findChapterDir(chapter.name, chapter.scanlator, chapter.url, manga.title, source),
            )
            val pageFile = checkNotNull(directory.listFiles()).single {
                it.isFile && if (fixture != null) {
                    it.name.orEmpty().endsWith(".png")
                } else {
                    it.name.orEmpty().substringAfterLast('.').lowercase() in setOf("avif", "webp")
                }
            }
            val name = checkNotNull(pageFile.name)
            val stem = name.substringBeforeLast('.')
            val original = pageFile.openInputStream().use(::readBoundedImage)
            val inputSha = sha(original)
            if (fixture != null) {
                val expectedSha = when {
                    aotDepthTwo -> checkNotNull(overlap).readerSha
                    verticalSplitFixture -> sha(checkNotNull(fixtureOriginal))
                    else -> INPUT_SHA
                }
                check(inputSha == expectedSha) { "DOWNLOADED_ORIGINAL_CHANGED" }
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(original, 0, original.size, bounds)
            val geometry = ReaderInputGeometry(bounds.outWidth, bounds.outHeight, fixture != null && !aotDepthTwo)
            if (fixture != null) {
                check(geometry.width == 1200 && geometry.height == 1600) { "EXACT_CC0_GEOMETRY_REQUIRED" }
            } else {
                check(
                    geometry.width in 1..8192 && geometry.height in 1..8192 &&
                        geometry.width.toLong() * geometry.height <= 16_000_000L,
                ) { "BOUNDED_REAL_IMAGE_DIMENSIONS_REQUIRED" }
                val real = checkNotNull(hitomiSource)
                check(
                    bounds.outMimeType == "image/${real.naturalFormat}" &&
                        name.substringAfterLast('.').lowercase() == real.naturalFormat,
                ) { "NATURAL_HITOMI_ENCODED_FORMAT_REQUIRED" }
                report.put(
                    "input",
                    JSONObject().put("kind", "actualHitomi")
                        .put("selectedPageNumber", real.selectedPageNumber).put("selectedPageCount", 1)
                        .put("encodedSha256", inputSha).put("encodedBytes", original.size)
                        .put("mimeType", bounds.outMimeType).put("naturalFormat", real.naturalFormat)
                        .put("width", geometry.width).put("height", geometry.height),
                )
                report.put("source", real.evidence())
            }
            if (savedProfileOverlap) {
                requireSavedProfile()
                scope.engine.warmUp(checkNotNull(savedMethod))
                requireSavedProfile()
                overlap = AotReaderOverlapHarness(
                    context,
                    scope.root,
                    scope.engine,
                    runId,
                    encodedInput = original,
                    extension = name.substringAfterLast('.').lowercase(),
                    methodRaw = checkNotNull(savedMethod),
                )
                report.put("aotReaderOverlap", checkNotNull(overlap).evidence())
            }
            val translator = PageTranslator(context)
            val intent = ReaderActivity.newIntent(context, manga.id, chapter.id)
            var rendered = ByteArray(0)
            var sourceRequestsAtCompletion = 0
            var originalScreen: ScreenCrop? = null
            var translatedScreen: ScreenCrop? = null
            fun sourceObservations(): Int = fixture?.requests?.size ?: checkNotNull(hitomiSource).observationCount
            scope.launchReader(intent).use { scenario ->
                prepareReaderWindow(scenario)
                lateinit var activity: ReaderActivity
                scenario.onActivity { activity = it }
                lateinit var page: ReaderPage
                stage("readerOriginal") {
                    waitFor(60_000) {
                        requireNoWholeTranslation()
                        activity.viewModel.state.value.viewerChapters?.currChapter?.let {
                            it.pageLoader is DownloadPageLoader && it.pages?.size == 1 &&
                                it.pages!!.single().status == Page.State.Ready
                        } == true
                    }
                    val readerChapter = activity.viewModel.state.value.viewerChapters!!.currChapter
                    page = readerChapter.pages!!.single()
                    check((readerChapter.pageLoader as DownloadPageLoader).selectedTranslationController != null)
                    awaitDisplayed(scenario, page, geometry)
                    check(sha(stream(page)) == inputSha) { "READER_ORIGINAL_CHANGED" }
                    llm?.let { assertEquals("READER_LOADING_MUST_NOT_TRANSLATE", 0, it.requests.size) }
                    assertEquals(1, activity.viewModel.state.value.currentPage)
                    originalScreen = stableScreenCrop(scenario, page, geometry)
                }
                var reloadBefore = page.reloadFlow.value
                var previousTerminalRetryVersion: Long? = null
                if (rejectFirstPageRequest || boundedGatewayReplay || unresolvedServer) {
                    val failureStage = when {
                        unresolvedServer -> "unresolvedServer"
                        boundedGatewayReplay -> "boundedGatewayReplay"
                        else -> "rejectedCustomRequest"
                    }
                    stage(failureStage) {
                        val server = checkNotNull(llm)
                        val expectedCode = if (unresolvedServer) {
                            TranslationFailureCode.SERVER_DNS
                        } else if (boundedGatewayReplay) {
                            server.responseStatus = { _, _ -> 503 }
                            server.retryAfterSeconds = { n ->
                                if (n <= expectedGatewayPosts) gatewayRetryAfterSeconds else null
                            }
                            TranslationFailureCode.SERVER_HTTP
                        } else {
                            server.responseStatus = { _, body ->
                                val thinkingKeys =
                                    listOf("thinking", "enable_thinking", "reasoning", "reasoning_effort")
                                check(thinkingKeys.none(body::has))
                                400
                            }
                            TranslationFailureCode.SERVER_REQUEST
                        }
                        openActualPageActions(scenario, page, runId, scope.uuid.toString(), packetPrefix, geometry)
                        val clickTranslate = {
                            checkOnlineReaderAction(
                                context.packageName,
                                activity.stringResource(MR.strings.reader_translate_this_page),
                                activity.stringResource(MR.strings.reader_stop_page_translate),
                                click = true,
                                beforeClick = { assertEquals(reloadBefore, page.reloadFlow.value) },
                            )
                        }
                        if (unresolvedServer) {
                            val expected = activity.stringResource(translationFailureMessage(expectedCode))
                            val generic = activity.stringResource(MR.strings.reader_translate_page_failed)
                            val notice = instrumentation.uiAutomation.executeAndWaitForEvent(
                                clickTranslate,
                                { event ->
                                    event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                                        event.text.any { it.toString() == expected || it.toString() == generic }
                                },
                                60_000,
                            )
                            try {
                                assertTrue(notice.text.any { it.toString() == expected })
                                report.put("dnsToastObserved", true)
                            } finally {
                                @Suppress("DEPRECATION")
                                notice.recycle()
                            }
                        } else {
                            clickTranslate()
                        }
                        val loader = page.chapter.pageLoader as DownloadPageLoader
                        val controller = checkNotNull(loader.selectedTranslationController)
                        waitFor(120_000) {
                            controller.progress.value?.stage == OnlineTranslatedPageLoader.Stage.FAILED &&
                                TranslationBusy.active.value == 0 &&
                                activity.viewModel.state.value.onlinePageProgress == null
                        }
                        val failed = checkNotNull(controller.progress.value)
                        assertSame(page, failed.page)
                        assertEquals(expectedCode, failed.failureCode)
                        assertFalse(translator.isPageTranslated(directory, name))
                        assertEquals(inputSha, sha(pageFile.openInputStream().use(::readBoundedImage)))
                        assertEquals(inputSha, sha(stream(page)))
                        report.put("postsBeforeManualRetry", server.requests.size)
                            .put("firstTerminalStage", failed.stage.name)
                            .put("firstFailureCode", failed.failureCode?.wireValue)
                            .put("originalIntactOnFailure", true)
                        if (unresolvedServer) {
                            assertTrue(server.requests.isEmpty())
                            val corrected = if (baseFragment) server.base + "#mobile" else server.base + "/models"
                            scope.set(scope.preferences.apiBase, corrected)
                            report.put("scopedServerAddressCorrectedBeforeRetry", true)
                                .put("correctedAddressIsModelList", !baseFragment)
                                .put("correctedAddressHasFragment", baseFragment)
                        } else if (boundedGatewayReplay) {
                            report.put("retryAfterHeaderRequests", JSONArray(server.retryAfterHeaderRequests))
                                .put("gatewayRetryAfterSeconds", gatewayRetryAfterSeconds)
                            assertEquals(
                                "Automatic POST count for 503 with Retry-After $gatewayRetryAfterSeconds",
                                expectedGatewayPosts,
                                server.requests.size,
                            )
                            assertEquals((1..expectedGatewayPosts).toList(), server.retryAfterHeaderRequests.toList())
                            assertTrue(server.requests.all { it == server.requests.first() })
                        } else {
                            assertEquals(
                                "An HTTP 400 with no thinking parameter must not repeat the page",
                                1,
                                server.requests.size,
                            )
                        }
                        previousTerminalRetryVersion = failed.retryVersion
                        server.responseStatus = { _, _ -> 200 }
                        server.retryAfterSeconds = { null }
                        reloadBefore = page.reloadFlow.value
                    }
                }
                if (retryOcr != null) {
                    stage("backgroundBeforeManualRetry") {
                        firstAttemptOcrLines = completedNativeOcrLines(retryOcr)
                        assertTrue("First attempt must run native OCR", firstAttemptOcrLines > 0)
                        report.put("nativeOcrLinesBeforeStop", firstAttemptOcrLines)
                        val server = checkNotNull(llm)
                        assertEquals(1, server.requests.size)
                        val service = scope.engine
                        assertTrue(service.warm.value)
                        assertEquals(
                            EngineDiagnosticAvailability.AVAILABLE,
                            service.captureRuntimeDiagnostics().availability,
                        )
                        scenario.moveToState(Lifecycle.State.CREATED)
                        awaitEngineTestProcessState(false)
                        val stoppedAt = SystemClock.elapsedRealtime()
                        withTimeout(90_000) { service.warm.first { !it } }
                        assertEquals(
                            EngineDiagnosticAvailability.NO_OWNED_ENGINE,
                            service.captureRuntimeDiagnostics().availability,
                        )
                        report.put("backgroundEngineReleaseObservedMs", SystemClock.elapsedRealtime() - stoppedAt)
                        scenario.moveToState(Lifecycle.State.RESUMED)
                        awaitEngineTestProcessState(true)
                        prepareReaderWindow(scenario)
                        scenario.onActivity { resumed ->
                            assertSame(
                                page,
                                resumed.viewModel.state.value.viewerChapters!!.currChapter.pages!!.single(),
                            )
                        }
                        awaitDisplayed(scenario, page, geometry)
                        assertEquals(inputSha, sha(stream(page)))
                        assertEquals(
                            EngineDiagnosticAvailability.NO_OWNED_ENGINE,
                            service.captureRuntimeDiagnostics().availability,
                        )
                        assertEquals(1, server.requests.size)
                        assertEquals(firstAttemptOcrLines, completedNativeOcrLines(retryOcr))
                        report.put("readerResumedColdWithOriginal", true)
                    }
                }
                if (readerModelFolders) {
                    scope.engine.warmUp("boxfill")
                    val warm = scope.engine.captureRuntimeDiagnostics().snapshot?.ocr?.variant
                    report.put("ocrBeforeMissing", warm?.name)
                    assertEquals(OcrRuntimeVariant.MIXED, warm)
                    scope.selectEmptyReaderModelFolder(true)
                    assertFalse(scope.engine.isReady())
                    openActualPageActions(scenario, page, runId, scope.uuid.toString(), packetPrefix, geometry)
                    val missing = activity.stringResource(MR.strings.translation_models_missing_action)
                    val notice = instrumentation.uiAutomation.executeAndWaitForEvent(
                        {
                            checkOnlineReaderAction(
                                context.packageName,
                                activity.stringResource(MR.strings.reader_translate_this_page),
                                activity.stringResource(MR.strings.reader_stop_page_translate),
                                click = true,
                                beforeClick = { assertEquals(reloadBefore, page.reloadFlow.value) },
                            )
                        },
                        { event ->
                            event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                                event.text.any { it.toString() == missing }
                        },
                        12_000,
                    )
                    @Suppress("DEPRECATION")
                    notice.recycle()
                    check(activity.viewModel.state.value.dialog == null && page.reloadFlow.value == reloadBefore)
                    assertEquals(0, checkNotNull(llm).requests.size)
                    assertEquals(inputSha, sha(stream(page)))
                    report.put("missingToastObserved", true).put("postsBeforeRetry", 0)
                        .put("missingToastLocale", activity.resources.configuration.locales[0].language)
                        .put("missingToast", missing)
                    scope.removeOptionalReaderOcr()
                    scope.selectEmptyReaderModelFolder(false)
                    assertTrue(scope.engine.isReady())
                }
                if (testModelFailure) {
                    stage("modelOpenFailure") {
                        scope.withReaderModelFailure(modelFailure, readOnlyCache) { session ->
                            val shortRead = modelFailure != null && modelFailure != ReadFaultMode.OPEN
                            val expectedCode = if (readOnlyCache) {
                                TranslationFailureCode.STORAGE
                            } else {
                                TranslationFailureCode.MODEL_UNAVAILABLE
                            }
                            val cold = scope.engine.captureRuntimeDiagnostics().availability ==
                                EngineDiagnosticAvailability.NO_OWNED_ENGINE
                            check(cold && scope.engine.isReady())
                            check((session.nextReadFault.get() == null) == readOnlyCache)
                            val providerAccessesBefore = session.reads.size
                            openActualPageActions(scenario, page, runId, scope.uuid.toString(), packetPrefix, geometry)
                            val expected = activity.stringResource(translationFailureMessage(expectedCode))
                            val generic = activity.stringResource(MR.strings.reader_translate_page_failed)
                            val notice = instrumentation.uiAutomation.executeAndWaitForEvent(
                                {
                                    checkOnlineReaderAction(
                                        context.packageName,
                                        activity.stringResource(MR.strings.reader_translate_this_page),
                                        activity.stringResource(MR.strings.reader_stop_page_translate),
                                        click = true,
                                        beforeClick = { assertEquals(reloadBefore, page.reloadFlow.value) },
                                    )
                                },
                                { event ->
                                    event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED &&
                                        event.text.any { it.toString() == expected || it.toString() == generic }
                                },
                                20_000,
                            )
                            val observed = try {
                                notice.text.single { it.toString() == expected || it.toString() == generic }.toString()
                            } finally {
                                @Suppress("DEPRECATION")
                                notice.recycle()
                            }
                            val loader = page.chapter.pageLoader as DownloadPageLoader
                            val controller = checkNotNull(loader.selectedTranslationController)
                            waitFor(30_000) {
                                controller.progress.value?.stage == OnlineTranslatedPageLoader.Stage.FAILED &&
                                    TranslationBusy.active.value == 0 &&
                                    activity.viewModel.state.value.onlinePageProgress == null
                            }
                            val failed = checkNotNull(controller.progress.value)
                            val diagnostic = checkNotNull(directory.findFile(".yakuyomi_errors.txt")).openInputStream()
                                .bufferedReader().useLines { lines -> lines.single { it.startsWith("$name\t") } }
                            val typed = diagnostic.endsWith("\t[failure=${expectedCode.wireValue}]")
                            val posts = checkNotNull(llm).requests.size
                            val fileUnchanged = sha(pageFile.openInputStream().use(::readBoundedImage)) == inputSha
                            val streamUnchanged = sha(stream(page)) == inputSha
                            val translated = translator.isPageTranslated(directory, name)
                            val providerAccesses = session.reads.size - providerAccessesBefore
                            if (shortRead || readOnlyCache) scope.verifyReaderOcrCache(withMixed = !readOnlyCache)
                            report.put(
                                "modelOpenFailure",
                                JSONObject().put("coldAndPreflightReady", cold).put("observedToast", observed)
                                    .put(
                                        "terminalStage",
                                        failed.stage.name,
                                    ).put("terminalFailureCode", failed.failureCode?.wireValue)
                                    .put("retryVersion", failed.retryVersion).put("postsBeforeRetry", posts)
                                    .put(
                                        "openFaultFailureCount",
                                        session.readOpenFailures.get(),
                                    ).put("typedDiagnostic", typed)
                                    .put("sourcePrefixBytes", session.shortReadBytes.get())
                                    .put("sourceFault", modelFailure?.name ?: "PRIVATE_CACHE_READ_ONLY")
                                    .put("previousOcrCacheVerified", shortRead || readOnlyCache)
                                    .put("modelProviderAccesses", providerAccesses)
                                    .put(
                                        "pageFileUnchanged",
                                        fileUnchanged,
                                    ).put("displayStreamUnchanged", streamUnchanged)
                                    .put("isPageTranslated", translated),
                            )
                            assertSame(page, failed.page)
                            assertEquals(PageTranslator.SinglePageResult.NOT_TRANSLATED, failed.result)
                            assertEquals(
                                if (modelFailure ==
                                    ReadFaultMode.OPEN
                                ) {
                                    1
                                } else {
                                    0
                                },
                                session.readOpenFailures.get(),
                            )
                            assertEquals(if (shortRead) 257 else 0, session.shortReadBytes.get())
                            assertTrue(session.nextReadFault.get() == null)
                            assertTrue("Reader must reach the model document provider", providerAccesses > 0)
                            assertEquals(0, posts)
                            assertTrue(fileUnchanged && streamUnchanged)
                            assertFalse(translated || directory.findFile(".yakuyomi") != null)
                            assertEquals(expectedCode, failed.failureCode)
                            assertEquals(expected, observed)
                            assertTrue("Expected the model failure code in the on-device page diagnostic", typed)
                            requireNoWholeTranslation()
                            awaitDisplayed(scenario, page, geometry)
                            previousTerminalRetryVersion = failed.retryVersion
                        }
                        reloadBefore = page.reloadFlow.value
                    }
                }
                stage("pageMenu") {
                    openActualPageActions(
                        scenario,
                        page,
                        runId,
                        scope.uuid.toString(),
                        packetPrefix,
                        geometry,
                        beforeHostInput = overlap?.let { harness ->
                            {
                                requireSavedProfile()
                                harness.startChapter()
                                waitFor(60_000) { harness.readyBeforeHostInput() }
                            }
                        },
                    )
                }
                stage(if (ocrTrace == null) "nativePageTranslation" else "nativeOcrTraceCollection") {
                    checkOnlineReaderAction(
                        context.packageName,
                        context.stringResource(MR.strings.reader_translate_this_page),
                        context.stringResource(MR.strings.reader_stop_page_translate),
                        click = true,
                        beforeClick = {
                            requireSavedProfile()
                            overlap?.armReaderAttempt {
                                val progress = (page.chapter.pageLoader as DownloadPageLoader)
                                    .selectedTranslationController!!.progress.value
                                val state = activity.viewModel.state.value
                                progress != null && progress.page === page &&
                                    progress.stage == OnlineTranslatedPageLoader.Stage.TRANSLATING &&
                                    state.onlinePageIndex == page.index && state.onlinePageProgress?.queued == false
                            }
                        },
                    )
                    var earlierRetryVersion: Long? = null
                    waitFor(420_000) {
                        overlap?.sample()
                        requireNoWholeTranslation()
                        val loader = page.chapter.pageLoader as DownloadPageLoader
                        val previousVersion = previousTerminalRetryVersion
                        val currentProgress = loader.selectedTranslationController!!.progress.value
                            ?.takeIf { previousVersion == null || it.retryVersion > previousVersion }
                        currentProgress?.let { progress ->
                            if (terminalDiagnostics != null) {
                                val terminal = progress.stage == OnlineTranslatedPageLoader.Stage.FINISHED ||
                                    progress.stage == OnlineTranslatedPageLoader.Stage.FAILED
                                if (!terminal && progress.page === page && earlierRetryVersion == null) {
                                    earlierRetryVersion = progress.retryVersion
                                }
                                if (terminal && !terminalDiagnostics.getBoolean("terminalObserved")) {
                                    // Record the exact public terminal before any optional disk query can fail.
                                    terminalDiagnostics.put("terminalObserved", true).put("captureAttempts", 1)
                                        .put("terminalStage", progress.stage.name)
                                        .put("terminalResult", progress.result?.name ?: JSONObject.NULL)
                                        .put("terminalFailureCode", progress.failureCode?.wireValue ?: JSONObject.NULL)
                                        .put("retryVersion", progress.retryVersion)
                                        .put("earlierRetryVersion", earlierRetryVersion ?: JSONObject.NULL)
                                        .put(
                                            "retryVersionMatchedEarlierProgress",
                                            earlierRetryVersion?.let { it == progress.retryVersion } ?: JSONObject.NULL,
                                        )
                                    val captureStarted = SystemClock.elapsedRealtime()
                                    try {
                                        captureHitomiTerminalDiagnostics(
                                            scenario, page, progress, loader, translator, scope.engine,
                                            directory, pageFile, inputSha, earlierRetryVersion, terminalDiagnostics,
                                            checkNotNull(diagnosticContext),
                                        ).getOrThrow()
                                        if (ocrTrace != null) {
                                            val collected = ocrTrace.retain(scope, terminalDiagnostics)
                                            report.put("ocrSelectionTrace", collected)
                                                .put(
                                                    "diagnosticCollectionComplete",
                                                    collected.getBoolean("collectionComplete"),
                                                )
                                                .put(
                                                    "fullPageTranslationComplete",
                                                    collected.getBoolean("fullPageTranslationComplete"),
                                                )
                                                .put("nativeOwnerCheckExecuted", true)
                                                .put("nativeOwnerVerified", collected.getBoolean("nativeOwnerVerified"))
                                                .put("directLlmTranslatorCheckExecuted", true)
                                                .put(
                                                    "directLlmTranslatorVerified",
                                                    collected.getBoolean("directLlmTranslatorVerified"),
                                                )
                                        }
                                    } catch (diagnostic: Throwable) {
                                        terminalDiagnostics.put("captureState", "FAILED").put("capturePassed", false)
                                            .put("failureClass", diagnostic.javaClass.name)
                                            .put(
                                                "failureKind",
                                                when (diagnostic) {
                                                    is CancellationException -> "CANCELLATION"
                                                    is Error -> "FATAL"
                                                    is HitomiTerminalDiagnosticTimeout -> "LOCAL_TIMEOUT"
                                                    else -> "READ_ERROR"
                                                },
                                            )
                                        when (terminalDiagnostics.optString("capturePhase")) {
                                            "DETAILS" -> terminalDiagnostics.put("detailsState", "ERROR")
                                            "SNAPSHOT" -> terminalDiagnostics.put("snapshotState", "ERROR")
                                        }
                                        // Fatal/parent cancellation is immediate. Only ordinary read failures
                                        // may be secondary to the existing FAILED/INCOMPLETE assertion.
                                        when (diagnostic) {
                                            is CancellationException, is Error -> throw diagnostic
                                            else ->
                                                terminalDiagnosticFailure =
                                                    AssertionError("HITOMI_TERMINAL_DIAGNOSTIC_CAPTURE_FAILED")
                                        }
                                    } finally {
                                        terminalDiagnostics.put(
                                            "elapsedMs",
                                            SystemClock.elapsedRealtime() - captureStarted,
                                        )
                                    }
                                }
                            }
                            if (progress.stage == OnlineTranslatedPageLoader.Stage.FAILED) {
                                if (!oversizedGatewayFirstRequest) error("NATIVE_SELECTED_PAGE_FAILED")
                                if (TranslationBusy.active.value == 0) {
                                    report.put("terminalStage", progress.stage.name)
                                        .put("terminalFailureCode", progress.failureCode?.wireValue ?: JSONObject.NULL)
                                        .put("terminalResult", progress.result?.name ?: JSONObject.NULL)
                                        .put("physicalHttpPosts", checkNotNull(llm).requests.size)
                                    error(
                                        "OVERSIZED_GATEWAY_PAGE_FAILED: stage=${progress.stage.name} " +
                                            "failureCode=${progress.failureCode?.wireValue} " +
                                            "result=${progress.result?.name} " +
                                            "httpPosts=${llm.requests.size}",
                                    )
                                }
                            }
                            if (ocrTrace == null && progress.stage == OnlineTranslatedPageLoader.Stage.FINISHED) {
                                if (oversizedGatewayFirstRequest) {
                                    report.put("terminalStage", progress.stage.name)
                                        .put("terminalFailureCode", progress.failureCode?.wireValue ?: JSONObject.NULL)
                                        .put("terminalResult", progress.result?.name ?: JSONObject.NULL)
                                }
                                check(progress.result == PageTranslator.SinglePageResult.TRANSLATED) {
                                    "NATIVE_SELECTED_PAGE_INCOMPLETE"
                                }
                            }
                        }
                        if (ocrTrace != null) {
                            checkNotNull(terminalDiagnostics).getBoolean("terminalObserved") &&
                                terminalDiagnostics.optString("terminalStage") == "FINISHED" &&
                                TranslationBusy.active.value == 0 && page.status == Page.State.Ready
                        } else {
                            (terminalDiagnostics == null || terminalDiagnostics.getBoolean("terminalObserved")) &&
                                translator.isPageTranslated(directory, name) && TranslationBusy.active.value == 0 &&
                                page.status == Page.State.Ready && page.reloadFlow.value > reloadBefore
                        }
                    }
                    terminalDiagnosticFailure?.let { throw it }
                    if (ocrTrace != null) {
                        check(report.getBoolean("diagnosticCollectionComplete")) {
                            "ACTUAL_READER_OCR_TRACE_INCOMPLETE"
                        }
                        requireNoWholeTranslation()
                        return@stage
                    }
                    scenario.onActivity { assertSame("READER_MUST_NOT_RECREATE", activity, it) }
                    awaitDisplayed(scenario, page, geometry)
                    rendered = stream(page)
                    val persisted = pageFile.openInputStream().use { it.readBytes() }
                    check(rendered.contentEquals(persisted)) { "READER_DID_NOT_BIND_RENDERED_STREAM" }
                    check(!rendered.contentEquals(original)) { "TRANSLATED_OUTPUT_MUST_DIFFER" }
                    val beforeBitmap = checkNotNull(BitmapFactory.decodeByteArray(original, 0, original.size))
                    try {
                        val afterBitmap = checkNotNull(BitmapFactory.decodeByteArray(rendered, 0, rendered.size))
                        try {
                            assertEquals(beforeBitmap.width, afterBitmap.width)
                            assertEquals(beforeBitmap.height, afterBitmap.height)
                            assertFalse("DECODED_TRANSLATED_PIXELS_MUST_DIFFER", beforeBitmap.sameAs(afterBitmap))
                        } finally {
                            afterBitmap.recycle()
                        }
                    } finally {
                        beforeBitmap.recycle()
                    }
                    val materialsDirectory = checkNotNull(directory.findFile(".yakuyomi"))
                    val backup = checkNotNull(
                        materialsDirectory.findFile(
                            if (fixture != null) "$stem.orig.png" else OriginalMaterial.exactName(name),
                        ),
                    )
                    check(translator.originalForPreview(directory, name)?.uri == backup.uri) {
                        "ACTUAL_PRESERVED_ORIGINAL_URI_REQUIRED"
                    }
                    check(
                        sha(
                            backup.openInputStream().use(::readBoundedImage),
                        ) == inputSha,
                    ) { "ORIGINAL_BACKUP_CHANGED" }
                    val materials = Json { ignoreUnknownKeys = true }.decodeFromString<PageMaterials>(
                        checkNotNull(materialsDirectory.findFile("$stem.json")).openInputStream()
                            .bufferedReader().use { it.readText() },
                    )
                    val regions = materials.regions.filterNot { it.preserveOriginal }
                    val ocrAndKorean = if (hitomiSelection == null) {
                        regions.all { it.source.isNotBlank() && Regex("[가-힣]").containsMatchIn(it.target) }
                    } else {
                        regions.all { it.source.isNotBlank() && it.target.isNotBlank() } && regions.any {
                            Regex("[ぁ-ゖァ-ヺ一-龯]").containsMatchIn(it.source) &&
                                Regex("[가-힣]").containsMatchIn(it.target)
                        }
                    }
                    check(
                        regions.isNotEmpty() && ocrAndKorean,
                    ) { "ACTUAL_OCR_AND_KOREAN_MATERIALS_REQUIRED" }
                    if (oversizedGatewayFirstRequest) {
                        assertEquals("Neutral fixture must save exactly two translated regions", 2, regions.size)
                    }
                    if (retryOcr != null) {
                        val retriedLines = completedNativeOcrLines(retryOcr) - firstAttemptOcrLines
                        assertTrue("Reader retry must run native OCR", retriedLines > 0)
                        report.put("nativeOcrLinesOnReaderRetry", retriedLines)
                        assertTrue(scope.engine.warm.value)
                        assertEquals(
                            EngineDiagnosticAvailability.AVAILABLE,
                            scope.engine.captureRuntimeDiagnostics().availability,
                        )
                        report.put("engineReacquiredByReaderRetry", true)
                    }
                    report.put("savedTranslatableRegions", regions.size)
                    if (llm != null) {
                        if (oversizedGatewayFirstRequest) {
                            assertTrue(
                                "First POST must trigger >1 MiB 503 response",
                                llm.oversizedErrorDeclaredBytes > 1024 * 1024,
                            )
                        }
                        assertEquals("Unexpected number of page requests", expectedFixturePosts, llm.requests.size)
                        if (rejectFirstPageRequest || oversizedGatewayFirstRequest || boundedGatewayReplay) {
                            assertTrue(llm.requests.all { it == llm.requests.first() })
                        }
                        val requested = JSONArray(llm.requests.last())
                        assertEquals("ALL_PAGE_REGIONS_REQUIRED", regions.size, requested.length())
                        val requestedTexts = (0 until requested.length()).map { index ->
                            val region = requested.getJSONObject(index)
                            assertEquals(index + 1, region.getInt("id"))
                            region.getString("text")
                        }
                        check(
                            requestedTexts == regions.map {
                                it.source
                            },
                        ) { "REQUEST_MUST_CONTAIN_ALL_PAGE_OCR_REGIONS" }
                        if (verticalSplitFixture) {
                            val region = regions.single()
                            val order = region.quads.map { quad ->
                                val x = quad.map { it[0] }.average()
                                val y = quad.map { it[1] }.average()
                                when {
                                    x > 610 -> "right"
                                    y < 550 -> "upper"
                                    else -> "lower"
                                }
                            }
                            val source = requestedTexts.single()
                            val upper = source.indexOf("\u5c11\u3057\u5f85\u3063\u3066")
                            val lower = source.indexOf("\u304f\u3060\u3055\u3044\u3088")
                            report.put("verticalQuadOrder", JSONArray(order))
                            report.put("verticalTextOrderCorrect", upper >= 0 && lower > upper)
                            check(order == listOf("right", "upper", "lower") && upper >= 0 && lower > upper) {
                                "VERTICAL_SPLIT_READING_ORDER"
                            }
                        }
                        report.put(
                            "logicalPageRequests",
                            if (unresolvedServer) JSONObject.NULL else expectedLogicalPageRequests,
                        ).put("physicalHttpPosts", llm.requests.size)
                            .put(
                                "requestedRegions",
                                requested.length(),
                            ).put(
                                "logicalPageRequestsMeasured",
                                false,
                            ).put("logicalPageRequestsInferredFromFixturePayload", !unresolvedServer)
                            .put("requestPayloadObserved", true)
                    } else {
                        // Use the production factory's actual LlmTranslator without a Translator wrapper;
                        // Pipeline's typed error/usage branch and translator ownership remain unchanged.
                        if (hitomiSelection != null) report.put("directLlmTranslatorCheckExecuted", true)
                        requireDirectLlmTranslator(scope)
                        report.put("directLlmTranslatorVerified", true)
                    }
                    if (hitomiSelection != null) report.put("nativeOwnerCheckExecuted", true)
                    requireNativePipeline(scope, requireInpainter = !savedProfileOverlap)
                    if (hitomiSelection != null) report.put("nativeOwnerVerified", true)
                    requireNoWholeTranslation()
                    assertTrue(scope.downloads.queueState.value.isEmpty())
                    assertEquals(1, activity.viewModel.state.value.currentPage)
                    translatedScreen = stableScreenCrop(
                        scenario,
                        page,
                        geometry,
                        expectedGeometry = checkNotNull(originalScreen).geometry,
                        mustDifferFrom = checkNotNull(originalScreen).pixels,
                    )
                    sourceRequestsAtCompletion = sourceObservations()
                }
                if (readerModelFolders) {
                    val retried = scope.engine.captureRuntimeDiagnostics().snapshot?.ocr?.variant
                    report.put("ocrAfterReaderRetry", retried?.name)
                    assertEquals("Retry must reopen the restored folder's OCR graph", OcrRuntimeVariant.BASE, retried)
                }
                if (testModelFailure) {
                    val loader = page.chapter.pageLoader as DownloadPageLoader
                    val progress = checkNotNull(loader.selectedTranslationController?.progress?.value)
                    assertTrue(progress.retryVersion > checkNotNull(previousTerminalRetryVersion))
                    if (readOnlyCache) scope.verifyReaderOcrCache()
                    report.getJSONObject("modelOpenFailure").put("successfulRetryVersion", progress.retryVersion)
                        .put("completeCacheVerifiedAfterRetry", readOnlyCache)
                }
            }
            overlap?.let { report.put("aotReaderOverlap", it.finish()) }
            requireSavedProfile()
            if (savedProfileOverlap) {
                val observedAot = checkNotNull(overlap).evidence().getBoolean("nativeAotObserved")
                if (observedAot) requireNativePipeline(scope)
                report.getJSONObject("savedEngineProfile").put("preserved", true)
                    .put("method", EngineConfigMapping.mapInpaintMethod(checkNotNull(savedMethod)))
                    .put(
                        "nativeOwnerCheckScope",
                        if (observedAot) "detectorOcrAndObservedInpainter" else "detectorAndOcr",
                    )
            }
            if (ocrTrace == null) {
                reopenRequestBaseline = llm?.requests?.size
                stage("reopen") {
                    val beforeReopen = syntheticTrace?.counts()
                    if (llm != null) {
                        assertEquals(expectedFixturePosts, checkNotNull(reopenRequestBaseline))
                    }
                    scope.launchReader(intent).use { scenario ->
                        prepareReaderWindow(scenario)
                        lateinit var activity: ReaderActivity
                        scenario.onActivity { activity = it }
                        waitFor(60_000) {
                            requireNoWholeTranslation()
                            activity.viewModel.state.value.viewerChapters?.currChapter?.let {
                                it.pageLoader is DownloadPageLoader && it.pages?.size == 1 &&
                                    it.pages!!.single().status == Page.State.Ready
                            } == true
                        }
                        val page = activity.viewModel.state.value.viewerChapters!!.currChapter.pages!!.single()
                        awaitDisplayed(scenario, page, geometry)
                        check(stream(page).contentEquals(rendered)) { "REOPEN_DID_NOT_DISPLAY_SAVED_OUTPUT" }
                        report.put("reopenDisplayedSavedOutput", true)
                        stableScreenCrop(
                            scenario,
                            page,
                            geometry,
                            expectedGeometry = checkNotNull(translatedScreen).geometry,
                            mustEqualTo = checkNotNull(translatedScreen).pixels,
                        )
                        // Bound the negative observation after image binding; do not claim long-term stability.
                        val until = SystemClock.elapsedRealtime() + 1_500
                        while (SystemClock.elapsedRealtime() < until) {
                            requireNoWholeTranslation()
                            llm?.let {
                                assertEquals("REOPEN_MUST_NOT_REPEAT_LLM", expectedFixturePosts, it.requests.size)
                            }
                            assertEquals(
                                "REOPEN_MUST_NOT_REFETCH_SOURCE",
                                sourceRequestsAtCompletion,
                                sourceObservations(),
                            )
                            assertEquals(0, TranslationBusy.active.value)
                            SystemClock.sleep(25)
                        }
                        if (beforeReopen != null) {
                            val after = syntheticTrace.counts()
                            report.put("reopenAdditionalOkHttpCalls", after.calls - beforeReopen.calls)
                                .put("reopenAdditionalOkHttpExchanges", after.exchanges - beforeReopen.exchanges)
                            assertTrue("Translation POST expected before reopen", beforeReopen.exchanges > 0)
                            assertEquals("Saved page reopened with new HTTP traffic", beforeReopen, after)
                        }
                        report.put("reopenObservationMs", 1_500)
                        if (hitomiSource != null) report.put("reopenAdditionalSourceObservations", 0)
                    }
                }
            }
        } catch (caught: Throwable) {
            terminalDiagnosticFailure?.takeIf { it !== caught }?.let { caught.addSuppressed(it) }
            failure = caught
        } finally {
            val cleanupStarted = SystemClock.elapsedRealtime()
            var scopeClosed = false
            var overlapClosed = overlap == null
            var serverClosed: Boolean? = null
            var modelsUnchanged = false
            withContext(NonCancellable) {
                try {
                    overlap?.close()
                    overlapClosed = true
                } catch (cleanup: Throwable) {
                    failure?.addSuppressed(cleanup) ?: run { failure = cleanup }
                }
                overlap?.let { report.put("aotReaderOverlap", it.evidence()) }
                try {
                    scope.closeVerified(failure)
                    scopeClosed = true
                } catch (cleanup: Throwable) {
                    failure?.addSuppressed(cleanup) ?: run { failure = cleanup }
                }
                try {
                    translationServer?.let { server ->
                        server.close()
                        check(server.failure == null) { "OWNED_TRANSLATION_SERVER_FAILED" }
                        check(!(field(server, "worker") as Thread).isAlive) { "OWNED_TRANSLATION_SERVER_NOT_JOINED" }
                        serverClosed = true
                    }
                } catch (cleanup: Throwable) {
                    failure?.addSuppressed(cleanup) ?: run { failure = cleanup }
                }
                try {
                    modelsBefore?.let { check(modelSnapshot() == it) { "MODEL_BYTES_CHANGED" } }
                    modelsUnchanged = modelsBefore != null
                } catch (cleanup: Throwable) {
                    failure?.addSuppressed(cleanup) ?: run { failure = cleanup }
                }
            }
            val serverCleanupPassed = translationServer == null || serverClosed == true
            val serverCleanupStatus = when {
                translationServer == null -> "notApplicable"
                serverClosed == true -> "passed"
                else -> "failed"
            }
            stages.put(
                "cleanup",
                JSONObject().put("passed", scopeClosed && overlapClosed && serverCleanupPassed && modelsUnchanged)
                    .put("elapsedMs", SystemClock.elapsedRealtime() - cleanupStarted),
            )
            report.put(
                "cleanup",
                JSONObject().put("passed", scopeClosed && overlapClosed && serverCleanupPassed && modelsUnchanged)
                    .put("scopeClosed", scopeClosed).put("translationServerClosed", serverClosed ?: JSONObject.NULL)
                    .put("translationServerCleanup", serverCleanupStatus)
                    .put("modelBytesUnchanged", modelsUnchanged)
                    .apply { if (aotDepthTwo) put("aotChapterClosed", overlapClosed) },
            )
            // Always retain the actual observed fixture count, including requests made before a
            // failed assertion. Unknown logical/region/reopen observations remain explicit nulls.
            translationServer?.let { server ->
                report.put("physicalHttpPosts", server.requests.size)
                reopenRequestBaseline?.let { baseline ->
                    report.put("reopenAdditionalHttpPosts", server.requests.size - baseline)
                }
                if (oversizedGatewayFirstRequest) {
                    report.put(
                        "oversizedGateway",
                        JSONObject()
                            .put("injectedOnRequest", 1)
                            .put("statusCode", 503)
                            .put("declaredBytes", server.oversizedErrorDeclaredBytes)
                            .put("bytesWritten", server.oversizedErrorBytesWritten)
                            .put("clientClosedEarly", server.oversizedErrorClientClosedEarly)
                            .put(
                                "retryPayloadIdentical",
                                server.requests.size >= 2 && server.requests[0] == server.requests[1],
                            ),
                    )
                }
            }
            hitomiSource?.let { report.put("source", it.evidence()) }
            if (ocrTrace != null && terminalDiagnostics != null) ocrTrace.redactTerminalGeometry(terminalDiagnostics)
            if (httpTrace != null) {
                val workflowPassed = failure == null
                val translated =
                    syntheticTrace != null || terminalDiagnostics?.optString("terminalResult") == "TRANSLATED"
                report.put("readerWorkflowSuccess", workflowPassed)
                    .put("fullPageTranslationComplete", workflowPassed && translated)
                try {
                    val transport = httpTrace.finishAfterScopeClose(scopeClosed)
                    report.put("httpTransportTrace", transport)
                        .put("httpTransportCollectionComplete", transport.getBoolean("collectionComplete"))
                    if (syntheticTrace != null && workflowPassed && transport.getBoolean("collectionComplete")) {
                        val events = transport.getJSONObject("transport").getJSONArray("events")
                        val rows = (0 until events.length()).map(events::getJSONObject)
                        val wroteBody = rows.any {
                            it.optString("phase") == "REQUEST_BODY_END" && it.optLong("byteCount") > 0
                        }
                        if (!wroteBody || rows.none { it.optInt("statusCode") in 200..299 }) {
                            failure = AssertionError("Successful reader translation lacks HTTP POST evidence")
                        }
                    }
                    if (!transport.getBoolean("collectionComplete")) {
                        val incomplete = AssertionError("READER_HTTP_TRACE_INCOMPLETE")
                        failure?.addSuppressed(incomplete) ?: run { failure = incomplete }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (collection: Exception) {
                    // A secondary observer fault must not replace the original page failure or
                    // prevent its ordinary Evidence packet. Never export the exception message.
                    report.put("httpTransportCollectionComplete", false).put(
                        "httpTransportTrace",
                        JSONObject().put("schemaVersion", 1).put("collectionComplete", false)
                            .put("failure", ReaderHttpTransportObserver.safeFailure(collection)),
                    )
                    val incomplete = AssertionError("READER_HTTP_TRACE_COLLECTION_FAILED")
                    failure?.addSuppressed(incomplete) ?: run { failure = incomplete }
                }
            }
            report.put("success", failure == null).put("elapsedMs", SystemClock.elapsedRealtime() - started)
            instrumentation.sendStatus(
                2,
                Bundle().apply {
                    putString("${packetPrefix}Evidence", report.toString())
                },
            )
        }
        failure?.let { throw it }
    }

    /** Only the identified pre-ledger failure may use this recovery; no general database cleanup. */
    @Test(timeout = 120_000)
    fun removeKnownPreLedgerOrphanWithoutStartingNativeOrTranslation(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS) { "ARM64_PROCESS_REQUIRED" }
        check(args.getString("nativeSelectedPageReaderOrphanCleanup") == "true") { "EXPLICIT_ORPHAN_CLEANUP_REQUIRED" }
        fun suppliedUuid(key: String): String = args.getString(key).orEmpty().also {
            check(it.matches(Regex(UUID_PATTERN)) && UUID.fromString(it).toString() == it) { "CANONICAL_UUID_REQUIRED" }
        }
        val originalRun = suppliedUuid("nativeSelectedPageReaderOriginalRunId")
        val session = suppliedUuid("nativeSelectedPageReaderSessionUuid")
        check(originalRun == ORPHAN_RUN_ID && session == ORPHAN_SESSION_UUID) {
            "ONLY_IDENTIFIED_PRE_LEDGER_FAILURE_ALLOWED"
        }
        val prefix = "online-reader-flow-$session"
        val root = File(context.cacheDir.canonicalFile, prefix)
        val preferenceDirectory = File(context.applicationInfo.dataDir, "shared_prefs").canonicalFile
        val started = SystemClock.elapsedRealtime()
        val report = JSONObject().put("schemaVersion", 1).put("originalRunId", originalRun)
            .put("sessionUuid", session).put("passed", false).put("ownedMangaRowsRemoved", 0)
            .put("nativeInferenceStarted", false).put("serverStarted", false).put("defaultPreferencesWritten", false)
            .put("rawPreferenceBytesRequireIndependentHostCheck", true)
        var stage = "idle_guard"
        var failure: Throwable? = null
        var prewarm: OnlineReaderFlowPrewarmLease? = null
        var originalPreferences: Map<String, *>? = null
        var modelsBefore: Map<String, Pair<Long, String>>? = null
        var beforeWork: Map<String, Map<UUID, androidx.work.WorkInfo.State>>? = null
        val work by lazy { WorkManager.getInstance(context) }
        fun workSnapshot() = listOf("Downloader", "Translator", "TranslatorHeartbeat").associateWith { name ->
            work.getWorkInfosForUniqueWork(name).get(5, TimeUnit.SECONDS).also { rows ->
                check(rows.all { it.state.isFinished }) { "SHARED_WORK_MUST_BE_FINISHED" }
            }.associate { it.id to it.state }
        }
        try {
            prewarm = OnlineReaderFlowPrewarmLease.acquire(context)
            check(!TraceLog.isEnabled && EngineTrace.sink == null) { "TRACE_MUST_ALREADY_BE_OFF" }
            originalPreferences = PreferenceManager.getDefaultSharedPreferences(context).all.mapValues { (_, value) ->
                if (value is Set<*>) value.toSet() else value
            }
            check(checkNotNull(originalPreferences)["translation_diagnostic_log"] != true)
            beforeWork = workSnapshot()
            modelsBefore = modelSnapshot()
            stage = "exact_owned_files_validate"
            val tree = orphanTree(root, prefix)
            check(!File(root, "owned.json").exists()) { "PRE_LEDGER_FAILURE_ONLY" }
            val preferences = orphanPreferenceFiles(preferenceDirectory, prefix, root)
            val treeFacts = tree.associateWith(::orphanFileFact)
            val preferenceFacts = preferences.associateWith(::orphanFileFact)
            stage = "exact_orphan_transaction"
            val database = Injekt.get<Database>()
            database.transaction {
                val all = database.mangasQueries.getAllManga().awaitAsList()
                check(all.size <= 10_000)
                val orphan = all.single {
                    it.url == "/fixture/$session" && it.title == "Native selected reader fixture $session"
                }
                check(!orphan.favorite && orphan._id > 0) { "NON_LIBRARY_ORPHAN_REQUIRED" }
                check(all.filter { it.source == orphan.source } == listOf(orphan)) {
                    "SINGLETON_FIXTURE_SOURCE_REQUIRED"
                }
                check(database.chaptersQueries.getChaptersByMangaId(orphan._id, 0L).awaitAsList().isEmpty()) {
                    "PRE_CHAPTER_FAILURE_ONLY"
                }
                report.put("identifiedMangaId", orphan._id)
                check(orphanTree(root, prefix) == tree && tree.associateWith(::orphanFileFact) == treeFacts)
                check(
                    orphanPreferenceFiles(preferenceDirectory, prefix, root) == preferences &&
                        preferences.associateWith(::orphanFileFact) == preferenceFacts,
                )
                check(database.mangasQueries.deleteNonLibraryManga(listOf(orphan.source), 0L) == 1L)
                check(database.mangasQueries.getAllManga().awaitAsList() == all.filter { it._id != orphan._id }) {
                    "OTHER_MANGA_ROWS_CHANGED"
                }
                check(database.chaptersQueries.getChaptersByMangaId(orphan._id, 0L).awaitAsList().isEmpty())
            }
            report.put("ownedMangaRowsRemoved", 1)
                .put("ownedChapterRowsRemoved", 0)
                .put("otherMangaRowsUnchanged", true)
            stage = "owned_private_preferences_remove"
            NativeDiagnosticIdleGuard.requireIdle(context)
            for (file in preferences) {
                check(orphanFileFact(file) == preferenceFacts.getValue(file))
                val name = file.name.removeSuffix(".xml")
                check(name.startsWith("$prefix-") && file.name == "$name.xml")
                check(context.getSharedPreferences(name, 0).edit().clear().commit())
                check(context.deleteSharedPreferences(name))
                check(!file.exists() && !File(preferenceDirectory, "${file.name}.bak").exists())
            }
            check(preferenceDirectory.listFiles().orEmpty().none { it.name.startsWith("$prefix-") })
            report.put("ownedPreferenceFilesRemoved", preferences.size)
            stage = "owned_empty_scope_tree_remove"
            check(orphanTree(root, prefix) == tree && tree.associateWith(::orphanFileFact) == treeFacts)
            for (file in tree.asReversed()) {
                val current = orphanFileFact(file)
                val before = treeFacts.getValue(file)
                check(
                    current.device == before.device && current.inode == before.inode &&
                        current.directory == before.directory,
                )
                if (current.directory) {
                    check(checkNotNull(file.listFiles()).isEmpty())
                } else {
                    check(current == before)
                }
                check(file.delete())
            }
            check(!root.exists())
            report.put("ownedRootRemoved", true).put("ownedTreeEntriesRemoved", tree.size)
            stage = "protected_state_verify"
            check(PreferenceManager.getDefaultSharedPreferences(context).all == originalPreferences)
            check(workSnapshot() == beforeWork)
            NativeDiagnosticIdleGuard.requireIdle(context)
            check(!TraceLog.isEnabled && EngineTrace.sink == null)
            report.put("defaultPreferenceValuesUnchanged", true).put("workRowsUnchanged", true)
                .put("sharedNativeAndQueuesIdle", true)
        } catch (caught: Throwable) {
            failure = caught
            report.put("failureStage", stage).put("failureClass", caught.javaClass.name)
        } finally {
            withContext(NonCancellable) {
                prewarm?.let { lease ->
                    try {
                        lease.awaitBackground()
                        lease.restore()
                        report.put("prewarmRestored", true)
                    } catch (cleanup: Throwable) {
                        failure?.addSuppressed(cleanup) ?: run { failure = cleanup }
                        report.put("prewarmRestored", false)
                    }
                }
                try {
                    originalPreferences?.let {
                        check(PreferenceManager.getDefaultSharedPreferences(context).all == it)
                        report.put("defaultPreferenceValuesUnchanged", true)
                    }
                    beforeWork?.let {
                        check(workSnapshot() == it)
                        report.put("workRowsUnchanged", true)
                    }
                    modelsBefore?.let {
                        check(modelSnapshot() == it)
                        report.put("translationModelFilesUnchanged", true)
                            .put("verifiedTranslationModelFiles", MODEL_NAMES.size)
                    }
                    NativeDiagnosticIdleGuard.requireIdle(context)
                    check(!TraceLog.isEnabled && EngineTrace.sink == null)
                } catch (cleanup: Throwable) {
                    failure?.addSuppressed(cleanup) ?: run { failure = cleanup }
                    report.put("protectedStateVerificationPassed", false)
                }
            }
            report.put("passed", failure == null).put("elapsedMs", SystemClock.elapsedRealtime() - started)
            instrumentation.sendStatus(
                2,
                Bundle().apply { putString("nativeSelectedPageReaderOrphanCleanupEvidence", report.toString()) },
            )
        }
        failure?.let { throw it }
    }

    private data class OrphanFileFact(
        val directory: Boolean,
        val device: Long,
        val inode: Long,
        val size: Long,
        val digest: String?,
    )

    private fun orphanFileFact(file: File): OrphanFileFact {
        check(file.canonicalFile == file.absoluteFile) { "SYMLINK_OR_ALIAS_REJECTED" }
        val stat = Os.lstat(file.absolutePath)
        check(stat.st_uid == Process.myUid()) { "FOREIGN_UID_REJECTED" }
        val directory = OsConstants.S_ISDIR(stat.st_mode)
        check(directory || (OsConstants.S_ISREG(stat.st_mode) && stat.st_nlink == 1L && stat.st_size in 0L..262_144L)) {
            "ONLY_BOUNDED_SINGLE_LINK_REGULAR_FILES_ALLOWED"
        }
        return OrphanFileFact(
            directory,
            stat.st_dev,
            stat.st_ino,
            stat.st_size,
            if (directory) null else sha(file.readBytes()),
        )
    }

    private fun orphanTree(root: File, prefix: String): List<File> {
        check(root.name == prefix && root.parentFile == context.cacheDir.canonicalFile)
        // Exact six entries from the preserved read-only native1 residue inventory. Directory
        // sizes are filesystem-specific; canonical path, type, UID and inode are checked instead.
        val allowedDirectories = setOf("", "cache", "cache/chapter_disk_cache", "storage", "storage/downloads")
        val allowedFiles = setOf("cache/chapter_disk_cache/journal")
        val pending = ArrayDeque<File>().apply { add(root) }
        val entries = mutableListOf<File>()
        while (pending.isNotEmpty()) {
            check(entries.size < 32) { "UNEXPECTED_SCOPE_TREE_SIZE" }
            val file = pending.removeFirst()
            check(file == root || file.absolutePath.startsWith(root.absolutePath + File.separator))
            val fact = orphanFileFact(file)
            val relative = file.relativeTo(root).invariantSeparatorsPath
            if (fact.directory) {
                check(relative in allowedDirectories) { "UNEXPECTED_SCOPE_DIRECTORY" }
                pending.addAll(checkNotNull(file.listFiles()).sortedBy { it.name })
            } else {
                check(relative in allowedFiles) { "UNEXPECTED_SCOPE_FILE" }
                check(fact.size == 31L && file.readText(Charsets.US_ASCII) == "libcore.io.DiskLruCache\n1\n1\n1\n\n")
            }
            entries += file
        }
        val observedPaths = entries.map { it.relativeTo(root).invariantSeparatorsPath }.toSet()
        check(observedPaths == allowedDirectories + allowedFiles) {
            "EXACT_SIX_OBSERVED_SCOPE_ENTRIES_REQUIRED"
        }
        return entries
    }

    private fun orphanPreferenceFiles(directory: File, prefix: String, root: File): List<File> {
        val suffixes = setOf("settings", "active_downloads")
        val files = directory.listFiles().orEmpty().filter { it.name.startsWith("$prefix-") }.sortedBy { it.name }
        check(files.map { it.name }.toSet() == suffixes.map { "$prefix-$it.xml" }.toSet()) {
            "EXACT_TWO_OBSERVED_PRIVATE_PREFERENCE_FILES_REQUIRED"
        }
        for (absent in listOf("active_translations", "chapters_to_delete", "translation_stats")) {
            check(
                !File(directory, "$prefix-$absent.xml").exists() &&
                    !File(directory, "$prefix-$absent.xml.bak").exists(),
            )
        }
        val store = InMemoryPreferenceStore()
        val types = listOf(
            TranslationPreferences(store),
            ReaderPreferences(store),
            DownloadPreferences(store),
            LibraryPreferences(store),
        )
        val typedKeys = types.flatMap { instance ->
            instance.javaClass.declaredFields.mapNotNull { field ->
                if (!Preference::class.java.isAssignableFrom(field.type)) return@mapNotNull null
                (field.apply { isAccessible = true }.get(instance) as Preference<*>).key()
            }
        }.toSet() + Preference.appStateKey("storage_dir")
        // prepare() also copies non-credential original app-state entries into this private store.
        val originalValues = PreferenceManager.getDefaultSharedPreferences(context).all
        val allowedKeys = typedKeys + originalValues.keys
        for (file in files) {
            check(!orphanFileFact(file).directory && file.parentFile.canonicalFile == directory)
            val suffix = file.name.removePrefix("$prefix-").removeSuffix(".xml")
            check(suffix in suffixes && file.name == "$prefix-$suffix.xml") { "UNEXPECTED_OWNED_PREFERENCE_FILE" }
            check(file.length() == if (suffix == "settings") 2571L else 65L) {
                "OBSERVED_PRIVATE_PREFERENCE_SIZE_REQUIRED"
            }
            val values = context.getSharedPreferences("$prefix-$suffix", 0).all
            when (suffix) {
                "settings" -> {
                    check(
                        values.keys.isNotEmpty() &&
                            values.keys.all { it in allowedKeys && !it.startsWith("translation_api_key") },
                    )
                    check((values.keys - typedKeys).all { values[it] == originalValues[it] })
                    check(values["translation_provider"] == "custom" && values["translation_model"] == "fixture-model")
                    check(values["translation_live"] == false && values["translation_enabled"] == false)
                    val expectedStorage = android.net.Uri.fromFile(File(root, "storage")).toString()
                    check(values[Preference.appStateKey("storage_dir")] == expectedStorage)
                    val privateBase = values["translation_api_base"] as? String
                    check(privateBase?.matches(Regex("http://127\\.0\\.0\\.1:[0-9]{1,5}/v1")) == true)
                }
                else -> check(values.isEmpty()) { "PRE_DOWNLOAD_EMPTY_PRIVATE_QUEUE_REQUIRED" }
            }
        }
        check(files.any { it.name == "$prefix-settings.xml" })
        return files
    }

    private fun verticalSplitFixturePng(): ByteArray {
        val page = Bitmap.createBitmap(1200, 1600, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 72f
            textAlign = Paint.Align.CENTER
        }
        try {
            Canvas(page).apply {
                drawColor(Color.LTGRAY)
                val balloon = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
                drawRoundRect(360f, 120f, 840f, 1240f, 80f, 80f, balloon)
                balloon.color = Color.BLACK
                balloon.style = Paint.Style.STROKE
                balloon.strokeWidth = 6f
                drawRoundRect(360f, 120f, 840f, 1240f, 80f, 80f, balloon)
                fun column(text: String, x: Float, start: Float) {
                    text.forEachIndexed { index, glyph -> drawText(glyph.toString(), x, start + index * 76f, paint) }
                }
                column("今日はいい天気ですね" + "\u3048", 640f, 270f)
                column("少し待って", 540f, 270f)
                column("くださいよ", 572f, 730f)
            }
            return ByteArrayOutputStream().use { bytes ->
                check(page.compress(Bitmap.CompressFormat.PNG, 100, bytes))
                bytes.toByteArray()
            }
        } finally {
            page.recycle()
        }
    }

    private fun configure(scope: OnlineReaderFlowScope, server: FixtureTranslationServer) {
        configure(scope, server.base, "fixture-model")
    }

    internal fun configure(
        scope: OnlineReaderFlowScope,
        base: String,
        model: String,
        method: String = "boxfill",
        preserveEngineProfile: Boolean = false,
    ) {
        // Called only after prepare() has installed UUID-private preferences and RAM credentials.
        val prefs = scope.preferences
        if (preserveEngineProfile) {
            check(prefs.provider.get() == "custom" && prefs.apiBase.get() == base && prefs.model.get() == model) {
                "LIVE_ARGUMENTS_MUST_MATCH_SAVED_PROFILE"
            }
        } else {
            scope.set(prefs.provider, "custom")
            // SecretSnapshotStore's credential slot is RAM-only; the original store is never modified.
            prefs.apiKeyFor("custom").delete()
            scope.set(prefs.apiBase, base)
            scope.set(prefs.model, model)
        }
        check(prefs.activeApiKey().isBlank() && prefs.snapshot().activeApiKey().isBlank())
        scope.set(prefs.translationEnabled, false)
        scope.set(prefs.liveTranslate, false)
        scope.set(prefs.keepMaterials, true)
        scope.set(prefs.privacyAcknowledged, true)
        scope.set(prefs.nightReadEnabled, false)
        scope.set(prefs.nightReadGenerate, false)
        scope.set(prefs.translationSourcesExclude, emptySet())
        scope.set(prefs.liveTranslateCategories, emptySet())
        scope.set(prefs.liveTranslateCategoriesExclude, emptySet())
        if (!preserveEngineProfile) {
            scope.set(prefs.sourceLangName, "Japanese")
            scope.set(prefs.targetLangName, "Korean")
            scope.set(prefs.orientation, "horizontal")
            scope.set(prefs.inpaintMethod, method)
            scope.set(prefs.liveInpaintMethod, method)
            scope.set(prefs.ignoreSfx, false)
            scope.set(prefs.ocrConcurrency, "1")
            scope.set(prefs.thinking, false)
            scope.set(prefs.segThreshold, "0.12")
            scope.set(prefs.minProb, "0.5")
            scope.set(prefs.dbnetSize, 1024)
            scope.set(prefs.stripPad, 4)
            scope.set(prefs.useBicubic, "bicubic")
            scope.set(prefs.ocrUnsharp, true)
        }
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

    // Equality stays in RAM: these fields include endpoint/model values and must never be exported.
    private fun engineProfile(prefs: TranslationPreferences): List<String> {
        val snapshot = prefs.snapshot()
        return EngineConfigMapping.signatureFields(snapshot) +
            listOf(snapshot.inpaintMethod.get(), snapshot.liveInpaintMethod.get())
    }

    private fun requireNativePipeline(scope: OnlineReaderFlowScope, requireInpainter: Boolean = true) {
        val pipeline = checkNotNull(field(scope.engine, "engine") as? Pipeline) { "ACTUAL_PIPELINE_REQUIRED" }
        val owners = listOf(
            checkNotNull(field(pipeline, "detector") as? Detector),
            checkNotNull(field(pipeline, "ocr") as? Ocr),
        ) + if (requireInpainter) {
            listOf(checkNotNull(field(pipeline, "inpainter") as? Inpainter))
        } else {
            emptyList()
        }
        owners.forEach { check(field(it, "ncnnHandle") as Long != 0L) { "LIVE_NATIVE_OWNER_REQUIRED" } }
    }

    private fun requireDirectLlmTranslator(scope: OnlineReaderFlowScope) {
        val pipeline = checkNotNull(field(scope.engine, "engine") as? Pipeline) { "ACTUAL_PIPELINE_REQUIRED" }
        val translator =
            checkNotNull(field(pipeline, "translator") as? LlmTranslator) { "DIRECT_LLM_TRANSLATOR_REQUIRED" }
        assertSame("FACTORY_OWNED_LLM_TRANSLATOR_REQUIRED", translator, field(pipeline, "ownedLlmTranslator"))
    }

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
        beforeHostInput: (() -> Unit)? = null,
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
        fun captureInputPacket(activity: ReaderActivity) {
            check(readerWindowReady(activity)) { "FOCUSED_READER_WITHOUT_IME_REQUIRED" }
            check(activity.viewModel.state.value.menuVisible) { "ACTUAL_READER_CONTROLS_REQUIRED" }
            val viewer = checkNotNull(activity.viewModel.state.value.viewer as? PagerViewer)
            check((viewer.pager.adapter as PagerViewerAdapter).items.getOrNull(viewer.pager.currentItem) === page) {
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
            val point = if (geometry.cc0Balloon) {
                image.sourceToViewCoord(600f, 800f) ?: return
            } else {
                val top = image.sourceToViewCoord(0f, 0f) ?: return
                val bottom = image.sourceToViewCoord(geometry.width.toFloat(), geometry.height.toFloat()) ?: return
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
                android.graphics.PointF(content.exactCenterX() - origin[0], content.exactCenterY() - origin[1])
            }
            check(visible.contains(point.x.roundToInt(), point.y.roundToInt()))
            x = origin[0] + point.x
            y = origin[1] + point.y
            check(bounds.contains(x.roundToInt(), y.roundToInt())) { "INPUT_INSIDE_FOCUSED_DECOR_REQUIRED" }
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
        waitFor(10_000) {
            scenario.onActivity { captureInputPacket(it) }
            inputPacket != null
        }
        scenario.onActivity {
            check(readerWindowReady(it)) { "FOCUSED_READER_WITHOUT_IME_REQUIRED" }
            check(it.viewModel.state.value.menuVisible) { "ACTUAL_READER_CONTROLS_REQUIRED" }
        }
        val activeRoot = instrumentation.uiAutomation.rootInActiveWindow
        try {
            check(activeRoot?.packageName?.toString() == context.packageName) { "OWN_ACTIVE_WINDOW_REQUIRED" }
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
            beforeHostInput?.invoke()
            instrumentation.sendStatus(
                2,
                Bundle().apply { putString("${packetPrefix}Input", checkNotNull(inputPacket).toString()) },
            )
            waitFor(60_000) {
                var open = false
                scenario.onActivity {
                    open = (it.viewModel.state.value.dialog as? ReaderViewModel.Dialog.PageActions)?.page === page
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
        private val buttonsAtPoint = viewTree(activity.window.decorView).filterIsInstance<ReaderButton>().count {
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
                        (activity.viewModel.state.value.dialog as? ReaderViewModel.Dialog.PageActions)?.page === page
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
                    activeAfter = (pager.adapter as PagerViewerAdapter).items.getOrNull(pager.currentItem) === page
                }
            } finally {
                observe {
                    check(pager.longTapListener === observedLongTap) { "OWN_LONG_TAP_CALLBACK_REQUIRED" }
                    pager.longTapListener = originalLongTap
                }
                observe {
                    check(activity.window.callback === observedWindow) { "OWN_WINDOW_CALLBACK_REQUIRED" }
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
                val holder = viewTree(activity.window.decorView).filterIsInstance<PagerPageHolder>().firstOrNull {
                    it.page === page && it.isShown && it.getGlobalVisibleRect(bounds) &&
                        bounds.width() >= it.width * 0.95f
                }
                val image = holder?.let { viewTree(it).filterIsInstance<SubsamplingScaleImageView>().firstOrNull() }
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
     * CC0 keeps its exact fixed balloon oracle. Real input instead compares its visible image
     * content clipped away from system bars, controls and toasts. Both use exact stable pixels;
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
                        screenshot.getPixels(it, 0, rect.width(), rect.left, rect.top, rect.width(), rect.height())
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
                        if (previous != null && previous.geometry == before && previous.pixels.contentEquals(pixels)) {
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
                state.menuVisible || state.liveTranslateProgress != null || state.onlinePageProgress != null ||
                state.translationDownloadPending || page.status != Page.State.Ready || page.isOriginalPreview
            ) {
                return@onActivity
            }
            val holderBounds = Rect()
            val holder = viewTree(activity.window.decorView).filterIsInstance<PagerPageHolder>().singleOrNull {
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
            val top = if (input.cc0Balloon) image.sourceToViewCoord(180f, 250f) else image.sourceToViewCoord(0f, 0f)
            val bottom = if (input.cc0Balloon) {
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
            if (!input.cc0Balloon) {
                val contentViewport = Rect(
                    maxOf(visible.left, holderBounds.left, decor.left),
                    maxOf(visible.top, holderBounds.top, (decor.top + 96 * density).roundToInt() + 2),
                    minOf(visible.right, holderBounds.right, decor.right),
                    minOf(visible.bottom, holderBounds.bottom, (decor.bottom - 160 * density).roundToInt() - 2),
                )
                if (!crop.intersect(contentViewport)) return@onActivity
                crop.inset(2, 2)
            }
            if (!visible.contains(crop) || !holderBounds.contains(crop) || crop.width() < 100 || crop.height() < 100 ||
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

    private fun emptyHitomiTerminalDiagnostics(): JSONObject = JSONObject()
        .put("terminalObserved", false)
        .put("captureAttempts", 0)
        .put("captureState", "NOT_OBSERVED")
        .put("terminalStage", JSONObject.NULL)
        .put("terminalResult", JSONObject.NULL)
        .put("terminalFailureCode", JSONObject.NULL)
        .put("retryVersion", JSONObject.NULL)
        .put("earlierRetryVersion", JSONObject.NULL)
        .put("retryVersionMatchedEarlierProgress", JSONObject.NULL)
        .put("capturePassed", false)
        .put("capturePhase", JSONObject.NULL)
        .put("failureClass", JSONObject.NULL)
        .put("failureKind", JSONObject.NULL)
        .put("timeoutMs", 15_000)
        .put("elapsedMs", JSONObject.NULL)
        .put("observationsAreAtomic", false)
        .put("selectionBeforeVerified", false)
        .put("selectionAfterVerified", false)
        .put("currentRequestBeforeMatched", JSONObject.NULL)
        .put("currentRequestAfterMatched", JSONObject.NULL)
        .put("detailsQueryAttempted", false)
        .put("snapshotQueryAttempted", false)
        .put("detailsState", "NOT_QUERIED")
        .put("snapshotState", "NOT_QUERIED")
        .put("details", JSONObject.NULL)
        .put("snapshot", JSONObject.NULL)
        .put("pendingGeometry", JSONObject.NULL)
        .put("runtimeObservation", emptyHitomiRuntimeObservation())
        .put("detailsAndSnapshotAgree", JSONObject.NULL)
        .put("allReadOnlyObservationsAvailable", false)
        .put("displayBefore", JSONObject.NULL)
        .put("displayAfter", JSONObject.NULL)
        .put("sourceBefore", JSONObject.NULL)
        .put("sourceAfter", JSONObject.NULL)
        .put("sourceObservation", "UNAVAILABLE")
        .put("displayStable", JSONObject.NULL)
        .put("sourceStable", JSONObject.NULL)
        .put("sourceMatchesInput", JSONObject.NULL)
        .put("bindingSourceMatchesInput", JSONObject.NULL)
        .put("bindingDisplayMatchesObserved", JSONObject.NULL)

    private data class TerminalFileFact(val sha256: String, val bytes: Long, val modifiedAtEpochMs: Long?) {
        fun json(): JSONObject = JSONObject()
            .put("sha256", sha256)
            .put("bytes", bytes)
            .put("modifiedAtEpochMs", modifiedAtEpochMs ?: JSONObject.NULL)
    }

    private class HitomiTerminalDiagnosticTimeout : Exception("HITOMI_TERMINAL_DIAGNOSTIC_LOCAL_TIMEOUT")

    /**
     * Diagnostic reads only. This bridge is called from the instrumentation polling thread, never
     * the UI thread. Failures leave the bridge as values so an ordinary read cannot cancel its
     * parent Job. The caller immediately rethrows fatal/cancellation identities. Only this scope's
     * own cooperative timeout becomes a separate ordinary diagnostic failure.
     * Availability is explicit: these production queries return null for absent/unreadable/invalid
     * optional records, so UNAVAILABLE cannot identify which condition occurred or mean zero work.
     * allReadOnlyObservationsAvailable still covers details and the saved snapshot only; current
     * runtime availability is independent and cannot reconstruct the page's historical engine.
     */
    private fun captureHitomiTerminalDiagnostics(
        scenario: ActivityScenario<ReaderActivity>,
        page: ReaderPage,
        progress: OnlineTranslatedPageLoader.Progress,
        loader: DownloadPageLoader,
        translator: PageTranslator,
        engine: TranslationEngineService,
        directory: UniFile,
        pageFile: UniFile,
        inputSha256: String,
        earlierRetryVersion: Long?,
        evidence: JSONObject,
        parentContext: CoroutineContext,
    ): Result<Unit> = runBlocking(parentContext + Dispatchers.IO) {
        val outcome = withTimeoutOrNull(15_000) {
            try {
                evidence.put("captureState", "CAPTURING")
                    .put("capturePhase", "SELECTION_BEFORE")
                val requestBefore = requireHitomiDiagnosticSelection(
                    scenario,
                    page,
                    progress,
                    loader,
                    pageFile,
                    earlierRetryVersion,
                )
                evidence.put("selectionBeforeVerified", true)
                    .put("currentRequestBeforeMatched", requestBefore ?: JSONObject.NULL)

                evidence.put("capturePhase", "FILES_BEFORE")
                val before = terminalFileFact(pageFile)
                evidence.put("displayBefore", before.json())
                val previewBefore = translator.originalForPreview(directory, checkNotNull(pageFile.name))
                val sourceBefore = if (previewBefore != null) {
                    terminalFileFact(previewBefore).also { evidence.put("sourceObservation", "PRESERVED_ORIGINAL") }
                } else if (before.sha256 == inputSha256) {
                    before.also { evidence.put("sourceObservation", "UNCHANGED_DISPLAY") }
                } else {
                    null
                }
                evidence.put("sourceBefore", sourceBefore?.json() ?: JSONObject.NULL)
                    .put("sourceMatchesInput", sourceBefore?.let { it.sha256 == inputSha256 } ?: JSONObject.NULL)

                evidence.put("capturePhase", "DETAILS")
                    .put("detailsQueryAttempted", true)
                    .put("detailsState", "QUERYING")
                val details = translator.getPageProcessingDetails(directory, checkNotNull(pageFile.name))
                evidence.put("detailsState", if (details == null) "UNAVAILABLE" else "AVAILABLE")
                    .put(
                        "details",
                        details?.let {
                            JSONObject()
                                .put("recordedAtEpochMs", it.recordedAtEpochMs)
                                .put("outcome", hitomiDiagnosticOutcome(it.outcome))
                        } ?: JSONObject.NULL,
                    )

                evidence.put("capturePhase", "SNAPSHOT")
                    .put("snapshotQueryAttempted", true)
                    .put("snapshotState", "QUERYING")
                val snapshot = translator.getPageDiagnosticSnapshot(directory, checkNotNull(pageFile.name))
                evidence.put("snapshotState", if (snapshot == null) "UNAVAILABLE" else "AVAILABLE")
                    .put(
                        "snapshot",
                        snapshot?.let { saved ->
                            JSONObject()
                                .put("recordedAtEpochMs", saved.recordedAtEpochMs)
                                .put("outcome", hitomiDiagnosticOutcome(saved.outcome))
                                .put(
                                    "binding",
                                    JSONObject()
                                        .put("pageNameSha256", saved.binding.pageNameSha256)
                                        .put("sourceSha256", saved.binding.sourceSha256 ?: JSONObject.NULL)
                                        .put("displaySha256", saved.binding.displaySha256),
                                )
                                .put("journalPresent", saved.journal != null)
                                .put(
                                    "journal",
                                    saved.journal?.let {
                                        JSONObject()
                                            .put("complete", it.complete)
                                            .put("generation", it.generation)
                                            .put("progressSchemaVersion", it.progressSchemaVersion)
                                            .put("noTextDetected", it.noTextDetected)
                                            .put("originalSha256", it.originalSha256)
                                            .put("originalLength", it.originalLength)
                                            .put("outputSha256", it.outputSha256)
                                            .put("outputLength", it.outputLength)
                                    } ?: JSONObject.NULL,
                                )
                        } ?: JSONObject.NULL,
                    )
                    .put("allReadOnlyObservationsAvailable", details != null && snapshot != null)
                    .put("pendingGeometry", snapshot?.let(::hitomiPendingGeometry) ?: JSONObject.NULL)

                evidence.put("capturePhase", "RUNTIME")
                val runtime = evidence.getJSONObject("runtimeObservation")
                    .put("queryAttempted", true)
                    .put("queriedAtEpochMs", System.currentTimeMillis())
                    .put("queryStartedElapsedMs", SystemClock.elapsedRealtime())
                // This owner lease observes the current idle engine, not historical page inputs.
                // Failed queries retain a null finish time; no finally bookkeeping masks their cause.
                val observation = engine.captureRuntimeDiagnostics()
                runtime.put("queryFinishedElapsedMs", SystemClock.elapsedRealtime())
                    .put("availability", observation.availability.name)
                    .put(
                        "snapshot",
                        observation.snapshot?.let {
                            JSONObject(it.toDiagnosticJson().toString())
                        } ?: JSONObject.NULL,
                    )

                evidence.put("capturePhase", "FILES_AFTER")
                val after = terminalFileFact(pageFile)
                val previewAfter = translator.originalForPreview(directory, checkNotNull(pageFile.name))
                val sourceAfter = if (previewAfter != null) {
                    terminalFileFact(previewAfter)
                } else if (after.sha256 == inputSha256) {
                    after
                } else {
                    null
                }
                evidence.put("displayAfter", after.json())
                    .put("sourceAfter", sourceAfter?.json() ?: JSONObject.NULL)
                    .put("displayStable", before == after)
                    .put(
                        "sourceStable",
                        if (sourceBefore == null || sourceAfter == null) {
                            JSONObject.NULL
                        } else {
                            sourceBefore == sourceAfter && previewBefore?.uri == previewAfter?.uri
                        },
                    )

                evidence.put("capturePhase", "SELECTION_AFTER")
                val requestAfter = requireHitomiDiagnosticSelection(
                    scenario,
                    page,
                    progress,
                    loader,
                    pageFile,
                    earlierRetryVersion,
                )
                evidence.put("selectionAfterVerified", true)
                    .put("currentRequestAfterMatched", requestAfter ?: JSONObject.NULL)
                check(before == after && previewBefore?.uri == previewAfter?.uri && sourceBefore == sourceAfter) {
                    "HITOMI_DIAGNOSTIC_FILES_CHANGED"
                }
                sourceBefore?.let { check(it.sha256 == inputSha256) { "HITOMI_DIAGNOSTIC_SOURCE_MISMATCH" } }

                evidence.put("capturePhase", "BINDINGS")
                if (details != null && snapshot != null) {
                    val agree = details.recordedAtEpochMs == snapshot.recordedAtEpochMs &&
                        details.outcome == snapshot.outcome
                    evidence.put("detailsAndSnapshotAgree", agree)
                    check(agree) { "HITOMI_DIAGNOSTIC_RECORD_CHANGED" }
                }
                snapshot?.let {
                    val sourceMatches = it.binding.sourceSha256?.let { hash -> hash == inputSha256 }
                    val displayMatches = it.binding.displaySha256 == before.sha256
                    evidence.put("bindingSourceMatchesInput", sourceMatches ?: JSONObject.NULL)
                        .put("bindingDisplayMatchesObserved", displayMatches)
                    check(sourceMatches != false && displayMatches) { "HITOMI_DIAGNOSTIC_BINDING_MISMATCH" }
                }
                evidence.put("capturePhase", "COMPLETE")
                    .put("capturePassed", true)
                    .put(
                        "captureState",
                        if (details != null && snapshot != null) "CAPTURED" else "CAPTURED_WITH_UNAVAILABLE",
                    )
                Result.success(Unit)
            } catch (failure: Throwable) {
                when (failure) {
                    is CancellationException, is Error -> throw failure
                    else -> Result.failure<Unit>(failure)
                }
            }
        }
        // External parent cancellation cannot be converted into an ordinary diagnostic value.
        currentCoroutineContext().ensureActive()
        outcome ?: Result.failure(HitomiTerminalDiagnosticTimeout())
    }

    private fun emptyHitomiRuntimeObservation(): JSONObject = JSONObject()
        .put("queryAttempted", false)
        .put("availability", JSONObject.NULL)
        .put("queriedAtEpochMs", JSONObject.NULL)
        .put("queryStartedElapsedMs", JSONObject.NULL)
        .put("queryFinishedElapsedMs", JSONObject.NULL)
        .put("scope", "CURRENT_REGISTERED_OWNER_AFTER_TERMINAL")
        .put("pastPageConfigurationProven", false)
        .put("actualOcrInputTraceRecorded", false)
        .put("snapshot", JSONObject.NULL)

    /** Stored line indexes are local to each region; no global detector/OCR index is inferred. */
    private fun hitomiPendingGeometry(snapshot: PageDiagnosticSnapshot): JSONObject {
        val result = JSONObject()
            .put("schemaVersion", 1)
            .put("geometryStatus", snapshot.geometryStatus.name)
            .put("lineIndexScope", "REGION_LOCAL")
            .put("pendingRegionCount", JSONObject.NULL)
            .put("lineCount", JSONObject.NULL)
            .put("regions", JSONObject.NULL)
        val journal = snapshot.journal
        if (journal == null) {
            check(snapshot.geometryStatus == PageDiagnosticGeometryStatus.ABSENT) {
                "HITOMI_DIAGNOSTIC_GEOMETRY_STATE_MISMATCH"
            }
            return result
        }
        check(snapshot.geometryStatus == PageDiagnosticGeometryStatus.STORED_PROGRESS_VALIDATED) {
            "HITOMI_DIAGNOSTIC_GEOMETRY_STATE_MISMATCH"
        }
        val pending = journal.regions.filter { it.state == PageDiagnosticRegionState.OCR_PENDING }
        check(pending.size <= 128) { "HITOMI_DIAGNOSTIC_PENDING_REGION_BUDGET" }
        val lineCount = pending.sumOf { it.lines.size.toLong() }
        check(lineCount <= 512) { "HITOMI_DIAGNOSTIC_PENDING_LINE_BUDGET" }
        val regions = JSONArray()
        for (region in pending) {
            val lines = JSONArray()
            for (line in region.lines) {
                check(line.lineIndex >= 0 && line.quad.size == 4) { "HITOMI_DIAGNOSTIC_PENDING_LINE_SHAPE" }
                val quad = JSONArray()
                for (point in line.quad) {
                    quad.put(JSONObject().put("xBits", point.xBits).put("yBits", point.yBits))
                }
                lines.put(
                    JSONObject()
                        .put("regionLineIndex", line.lineIndex)
                        .put("quad", quad)
                        .put("scoreBits", line.scoreBits)
                        .put("direction", line.direction.name)
                        .put("intentionallyKept", line.intentionallyKept)
                        .put("hasRecognizedText", line.hasRecognizedText),
                )
            }
            regions.put(
                JSONObject()
                    .put("regionId", region.id)
                    .put("state", region.state.name)
                    .put("direction", region.direction.name)
                    .put("lines", lines),
            )
        }
        return result.put("pendingRegionCount", pending.size).put("lineCount", lineCount).put("regions", regions)
    }

    /** A callback failure is rethrown on the instrumentation thread with its original identity. */
    private fun requireHitomiDiagnosticSelection(
        scenario: ActivityScenario<ReaderActivity>,
        page: ReaderPage,
        progress: OnlineTranslatedPageLoader.Progress,
        loader: DownloadPageLoader,
        pageFile: UniFile,
        earlierRetryVersion: Long?,
    ): Boolean? {
        var callbackFailure: Throwable? = null
        var requestMatched: Boolean? = null
        scenario.onActivity { activity ->
            try {
                val state = activity.viewModel.state.value
                check(
                    progress.page === page && page.uri == pageFile.uri && page.chapter.pageLoader === loader &&
                        state.viewerChapters?.currChapter === page.chapter && state.currentPage == 1 &&
                        progress.retryVersion >= 0 &&
                        (earlierRetryVersion == null || progress.retryVersion == earlierRetryVersion),
                ) { "HITOMI_DIAGNOSTIC_SELECTION_MISMATCH" }
                requestMatched = loader.selectedTranslationController?.progress?.value?.let {
                    it.page === page && it.retryVersion == progress.retryVersion
                }
                check(requestMatched != false) { "HITOMI_DIAGNOSTIC_REQUEST_CHANGED" }
            } catch (failure: Throwable) {
                callbackFailure = failure
            }
        }
        callbackFailure?.let { throw it }
        return requestMatched
    }

    private suspend fun terminalFileFact(file: UniFile): TerminalFileFact {
        val maximumBytes = 192L * 1024 * 1024 // The production stored-page bound, not the source image budget.
        check(file.isFile && file.length() in 1..maximumBytes) { "HITOMI_DIAGNOSTIC_FILE_REQUIRED" }
        val size = file.length()
        val modified = file.lastModified()
        val digest = MessageDigest.getInstance("SHA-256")
        var bytes = 0L
        context.contentResolver.openInputStream(file.uri).use { stream ->
            checkNotNull(stream) { "HITOMI_DIAGNOSTIC_STREAM_REQUIRED" }
            val buffer = ByteArray(8192)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = stream.read(buffer)
                if (count < 0) break
                bytes += count
                check(bytes <= maximumBytes) { "HITOMI_DIAGNOSTIC_FILE_BUDGET" }
                digest.update(buffer, 0, count)
            }
        }
        check(bytes == size && file.length() == size && file.lastModified() == modified) {
            "HITOMI_DIAGNOSTIC_FILE_UNSTABLE"
        }
        return TerminalFileFact(
            digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) },
            bytes,
            modified.takeIf { it > 0 },
        )
    }

    private fun hitomiDiagnosticOutcome(outcome: PageProcessingOutcome): JSONObject = JSONObject()
        .put("reason", outcome.reason.name)
        .put(
            "counts",
            outcome.counts?.let {
                JSONObject()
                    .put("detectedLines", it.detectedLines ?: JSONObject.NULL)
                    .put("regions", it.regions)
                    .put("ocrPolicyKeptLines", it.ocrPolicyKeptLines)
                    .put("ocrPolicyKeptRegions", it.ocrPolicyKeptRegions)
                    .put("responseFilteredRegions", it.responseFilteredRegions)
                    .put("translatedRegions", it.translatedRegions)
                    .put("pendingRegions", it.pendingRegions)
            } ?: JSONObject.NULL,
        )
        .put(
            "pendingOcr",
            outcome.pendingOcr?.let {
                JSONObject()
                    .put("unrecognizedLines", it.unrecognizedLines)
                    .put("heldRecognizedLines", it.heldRecognizedLines)
            } ?: JSONObject.NULL,
        )

    private fun modelSnapshot(): Map<String, Pair<Long, String>> {
        val directory = File(context.filesDir, "models").canonicalFile
        return MODEL_NAMES.associateWith { name ->
            val file = File(directory, name)
            check(file.isFile && file.canonicalFile == file.absoluteFile && file.canonicalFile.parentFile == directory)
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            file.length() to digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
    }

    private fun field(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(owner)

    private fun stream(page: ReaderPage): ByteArray = checkNotNull(page.displayStream).invoke().use { it.readBytes() }

    private fun readBoundedImage(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            check(output.size().toLong() + count <= NativeHitomiReaderSource.MAX_IMAGE_BYTES) {
                "ENCODED_IMAGE_SIZE_BUDGET"
            }
            output.write(buffer, 0, count)
        }
        check(output.size() > 0) { "NONEMPTY_ENCODED_IMAGE_REQUIRED" }
        return output.toByteArray()
    }

    private fun viewTree(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(viewTree(view.getChildAt(index)))
    }

    private fun waitFor(timeoutMs: Long, predicate: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + timeoutMs
        while (!predicate()) {
            check(SystemClock.elapsedRealtime() < until) { "NATIVE_SELECTED_READER_STAGE_TIMED_OUT" }
            SystemClock.sleep(25)
        }
    }

    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 255) }

    private companion object {
        const val HOST_RELEASE_ACTION = "app.yomitori.yakuyomi.audit.NATIVE_SELECTED_INPUT_RELEASE"
        const val ORPHAN_RUN_ID = "e2b23c23-df69-49a7-882e-61cb2e4456f7"
        const val ORPHAN_SESSION_UUID = "711d064a-1f04-42f6-8c7f-edbb9e85bd4d"
        const val UUID_PATTERN = "[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}"
        const val INPUT_SHA = "281ffb1cc92aa692bddf6ea1429ecbb32a3ea6cfc974c09329154abd628010f3"
        val MODEL_NAMES = listOf(
            "dbnet_detect.ncnn.param",
            "dbnet_detect.ncnn.bin",
            "ocr_48px_ctc.ncnn.param",
            "ocr_48px_ctc_mixed.ncnn.param",
            "ocr_48px_ctc.ncnn.bin",
            "mit_aot_fixed512.ncnn.param",
            "mit_aot_fixed512.ncnn.bin",
        )
    }
}
