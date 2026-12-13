package mihon.translation

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import android.util.Base64
import androidx.preference.PreferenceManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.translation.EngineConfigMapping
import eu.kanade.tachiyomi.data.translation.OcrProgressCodec
import eu.kanade.tachiyomi.data.translation.PageSizeCap
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.Detector
import li.joye.yakuyomi.engine.DetectorConfig
import li.joye.yakuyomi.engine.DetectorRuntimeSnapshot
import li.joye.yakuyomi.engine.EngineRuntimeDiagnosticsApi
import li.joye.yakuyomi.engine.HorizontalOcrContextPolicy
import li.joye.yakuyomi.engine.HorizontalOcrCropPolicy
import li.joye.yakuyomi.engine.InternalEngineApi
import li.joye.yakuyomi.engine.NcnnBackend
import li.joye.yakuyomi.engine.NcnnFlavor
import li.joye.yakuyomi.engine.Ocr
import li.joye.yakuyomi.engine.OcrConfig
import li.joye.yakuyomi.engine.OcrCtcDiagnosticApi
import li.joye.yakuyomi.engine.OcrCtcTopKDiagnosticResult
import li.joye.yakuyomi.engine.OcrRuntimeSnapshot
import li.joye.yakuyomi.engine.OcrSelectionDiagnostics
import li.joye.yakuyomi.engine.PageProgress
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.RegionState
import li.joye.yakuyomi.engine.RuntimeNetSnapshot
import li.joye.yakuyomi.engine.TextLine
import li.joye.yakuyomi.engine.TranslationContext
import li.joye.yakuyomi.engine.configurationDiagnostics
import mihon.translation.PaddleCapturedDetectorTest.Companion.bitmapEvidence
import mihon.translation.PaddleCapturedDetectorTest.Companion.same
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.domain.translation.service.TranslationPreferences
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.IdentityHashMap
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt

/** Public NCNN ROI recognition on a sealed crop; no parent completion or Reader equivalence. */
@OptIn(InternalEngineApi::class, EngineRuntimeDiagnosticsApi::class, OcrCtcDiagnosticApi::class)
@RunWith(AndroidJUnit4::class)
class NcnnCapturedSubregionTest {
    @Test
    fun recognizeSealedDetectorSubregionsWithoutReader() {
        Executors.newSingleThreadExecutor { task -> Thread(task, "captured-ncnn-subregions") }
            .asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) { withTimeout(15 * 60 * 1000L) { collect() } }
            }
    }

    @Test
    fun redetectSealedCropAndRecognizeAllQuadsWithoutReader() {
        Executors.newSingleThreadExecutor { task -> Thread(task, "captured-ncnn-redetect") }
            .asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) { withTimeout(15 * 60 * 1000L) { collectRedetected() } }
            }
    }

    @Test
    fun redetectPendingCaptureAndRecognizeAllQuadsWithoutReader() {
        Executors.newSingleThreadExecutor { task -> Thread(task, "pending-ncnn-roi") }
            .asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) { withTimeout(15 * 60 * 1000L) { collectPendingCapture() } }
            }
    }

    @Test
    fun diagnosePendingCapturedCandidateLossAndCtcSuffixWithoutReader() {
        Executors.newSingleThreadExecutor { task -> Thread(task, "pending-ncnn-probability-ctc") }
            .asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) { withTimeout(15 * 60 * 1000L) { collectPendingCapture(true) } }
            }
    }

    @Test
    fun recognizePendingSegmentationMaskComponentsWithoutReader() {
        Executors.newSingleThreadExecutor { task -> Thread(task, "pending-ncnn-mask-components") }
            .asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) {
                    withTimeout(15 * 60 * 1000L) { collectPendingCapture(maskComponents = true) }
                }
            }
    }

    @Test
    fun comparePendingSegmentationMaskComponentPolarityWithoutReader() {
        Executors.newSingleThreadExecutor { task -> Thread(task, "pending-ncnn-mask-polarity") }
            .asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) {
                    withTimeout(15 * 60 * 1000L) { collectPendingCapture(maskPolarity = true) }
                }
            }
    }

    @Test
    fun comparePendingNativeQuadPublicContextPoliciesWithoutReader() {
        Executors.newSingleThreadExecutor { task -> Thread(task, "pending-ncnn-public-context") }
            .asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) {
                    withTimeout(15 * 60 * 1000L) { collectPendingCapture(publicContextPolicies = true) }
                }
            }
    }

    @Test
    fun comparePendingSegmentationMaskSquareOrientationsWithoutReader() {
        Executors.newSingleThreadExecutor { task -> Thread(task, "pending-ncnn-square-orientation") }
            .asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) {
                    withTimeout(15 * 60 * 1000L) { collectPendingCapture(maskSquareOrientation = true) }
                }
            }
    }

    @Test
    fun comparePendingSegmentationMaskSquareFactorialWithoutReader() {
        Executors.newSingleThreadExecutor { task -> Thread(task, "pending-ncnn-square-factorial") }
            .asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) {
                    withTimeout(15 * 60 * 1000L) { collectPendingCapture(maskSquareFactorial = true) }
                }
            }
    }

    private suspend fun collectPendingCapture(
        diagnostics: Boolean = false,
        maskComponents: Boolean = false,
        maskPolarity: Boolean = false,
        publicContextPolicies: Boolean = false,
        maskSquareOrientation: Boolean = false,
        maskSquareFactorial: Boolean = false,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("pendingNcnnRoi") == "true") { "EXPLICIT_PENDING_NCNN_ROI_REQUIRED" }
        val extraArgument = args.getString("pendingNcnnProbabilityAndCtc")
        check(extraArgument == null || extraArgument in setOf("false", "true"))
        check((extraArgument == "true") == diagnostics) {
            "EXPLICIT_PROBABILITY_CTC_SELECTOR_AND_OPT_IN_MUST_AGREE"
        }
        val maskArgument = args.getString("pendingNcnnMaskComponents")
        check(maskArgument == null || maskArgument in setOf("false", "true"))
        check((maskArgument == "true") == maskComponents && !(diagnostics && maskComponents)) {
            "EXPLICIT_MASK_COMPONENT_SELECTOR_AND_OPT_IN_MUST_AGREE"
        }
        val polarityArgument = args.getString("pendingNcnnMaskPolarity")
        check(polarityArgument == null || polarityArgument in setOf("false", "true"))
        check((polarityArgument == "true") == maskPolarity && !(maskPolarity && (diagnostics || maskComponents))) {
            "EXPLICIT_MASK_POLARITY_SELECTOR_AND_OPT_IN_MUST_AGREE"
        }
        if (maskPolarity) {
            check(extraArgument == "false" && maskArgument == "false") {
                "MASK_POLARITY_REQUIRES_OTHER_DIAGNOSTICS_EXPLICITLY_DISABLED"
            }
        }
        val publicContextArgument = args.getString("pendingNcnnPublicContextPolicies")
        check(publicContextArgument == null || publicContextArgument in setOf("false", "true"))
        check(
            (publicContextArgument == "true") == publicContextPolicies &&
                !(publicContextPolicies && (diagnostics || maskComponents || maskPolarity)),
        ) { "EXPLICIT_PUBLIC_CONTEXT_SELECTOR_AND_OPT_IN_MUST_AGREE" }
        if (publicContextPolicies) {
            check(extraArgument == "false" && maskArgument == "false" && polarityArgument == "false") {
                "PUBLIC_CONTEXT_REQUIRES_OTHER_DIAGNOSTICS_EXPLICITLY_DISABLED"
            }
        }
        val squareArgument = args.getString("pendingNcnnMaskSquareOrientation")
        check(squareArgument == null || squareArgument in setOf("false", "true"))
        check((squareArgument == "true") == maskSquareOrientation) {
            "EXPLICIT_SQUARE_ORIENTATION_SELECTOR_AND_OPT_IN_MUST_AGREE"
        }
        if (maskSquareOrientation) {
            check(
                extraArgument == "false" && maskArgument == "false" && polarityArgument == "false" &&
                    publicContextArgument == "false",
            ) {
                "SQUARE_ORIENTATION_REQUIRES_OTHER_DIAGNOSTICS_EXPLICITLY_DISABLED"
            }
        }
        val factorialArgument = args.getString("pendingNcnnMaskSquareFactorial")
        check(factorialArgument == null || factorialArgument in setOf("false", "true"))
        check((factorialArgument == "true") == maskSquareFactorial) {
            "EXPLICIT_SQUARE_FACTORIAL_SELECTOR_AND_OPT_IN_MUST_AGREE"
        }
        if (maskSquareFactorial) {
            check(
                extraArgument == "false" && maskArgument == "false" && polarityArgument == "false" &&
                    publicContextArgument == "false" && squareArgument == "false",
            ) { "SQUARE_FACTORIAL_REQUIRES_ALL_OTHER_DIAGNOSTICS_EXPLICITLY_DISABLED" }
        }
        check(args.getString("configureTranslation") != "true")
        val runId = pendingUuid(checkNotNull(args.getString("pendingNcnnRoiRunId")))
        val manifestSha = pendingSha(checkNotNull(args.getString("pendingNcnnRoiManifestSha256")))
        val bindingSha = pendingSha(checkNotNull(args.getString("pendingNcnnRoiStagingBindingSha256")))
        val context = instrumentation.targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit")
        check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS)
        val report = JSONObject().put("schemaVersion", 1).put("scope", PENDING_SCOPE).put("runId", runId)
            .put("diagnosticOnly", true).put("fullContentQuality", "NOT_ASSESSED_NO_GROUND_TRUTH")
            .put("actualReaderInputIdentityProven", false).put("pastLoadedModelFileIdentityProven", false)
            .put("parentCompletionEvaluated", false).put("parentTextWritten", false)
            .put("childNonBlankIsParentCompletion", false).put("qualityPromotion", false)
            .put("promotionEligible", false).put("productionCandidateEvaluated", false)
            .put("configurationOverride", JSONObject.NULL).put("runtimeVariableFieldExemptions", JSONArray())
            .put("expectedTextPassedToModel", false).put("nativeQuadRepairRequested", false)
            .put("candidateSelectionRequested", false).put("forcedOrientationRequested", false)
            .put("nativeEmissionOrderPreserved", true).put("candidateCap", REDETECT_CAP)
            .put("candidateOverflowPolicy", "FAIL_WHOLE_RUN_NO_TRUNCATION")
            .put("invalidCandidatePolicy", "FAIL_WHOLE_RUN_NO_SKIP_OR_REPAIR")
            .put("journalWrites", 0).put("settingsWrites", 0).put("modelWrites", 0)
            .put("readerCalls", 0).put("translationCalls", 0).put("httpCalls", 0)
            .put("inputBindingVerified", false).put("successfulRegionDataPassedToNative", false)
            .put("sourceCaptureCleanupByTest", false).put("stagingCleanupByHostRequired", true)
        val groups = JSONArray().also { report.put("groups", it) }
        val rows = JSONArray().also { report.put("recognitions", it) }
        val cleanup = JSONObject().also { report.put("cleanup", it) }
        if (maskPolarity) report.put("maskPolarityRequested", true)
        if (publicContextPolicies) report.put("publicContextPoliciesRequested", true)
        val extra = if (diagnostics) PendingProbabilityAndCtc(report) else null
        val factorialExtra = if (maskSquareFactorial) PendingSquareFactorial(report) else null
        if (maskSquareFactorial) report.put("maskSquareFactorialRequested", true)
        val squareExtra = when {
            maskSquareOrientation -> PendingSquareOrientation(report)
            maskSquareFactorial -> PendingSquareOrientation(report, factorialExtra)
            else -> null
        }
        if (maskSquareOrientation || maskSquareFactorial) report.put("maskSquareOrientationRequested", true)
        val maskExtra = if (maskComponents || maskPolarity || maskSquareOrientation || maskSquareFactorial) {
            PendingMaskComponents(report, maskPolarity, squareExtra)
        } else {
            null
        }
        val publicContextExtra = if (publicContextPolicies) PendingPublicContextPolicies(report) else null
        val state = PaddleCapturedDetectorTest.State()
        val counts = Counts()
        val trace = OcrSelectionDiagnostics(if (maskExtra != null) REDETECT_CAP * 2 else REDETECT_CAP, 8192, true)
        var baselineTrace: OcrSelectionDiagnostics.Snapshot? = null
        val nativeLines = ArrayList<NativeLineWitness>()
        val freshLines = ArrayList<NativeLineWitness>()
        var inputs: PendingInputs? = null
        var source: Bitmap? = null
        var sourceEvidence: JSONObject? = null
        var models: JSONObject? = null
        var detector: Detector? = null
        var ocr: Ocr? = null
        var detectorAttempted = false
        var ocrAttempted = false
        var detectorCreated = 0
        var detectorClosed = 0
        var detectorCalls = 0
        var detectorReturns = 0
        var failure: Throwable? = null
        var collected = false
        var baselineCloseAttempted = false
        fun closeBaselineOcr() {
            check(ocr != null || !ocrAttempted) { "FAILED_OCR_CONSTRUCTOR_CLOSE_NOT_PROVEN" }
            ocr?.let {
                if (!baselineCloseAttempted) {
                    baselineCloseAttempted = true
                    it.close()
                    check(handle(it) == 0L)
                    counts.ownersClosed++
                }
                check(handle(it) == 0L && counts.ownersCreated == counts.ownersClosed) {
                    "BASELINE_OCR_CLOSE_NOT_PROVEN_NO_AUTOMATIC_RETRY"
                }
            }
            check(counts.ownersCreated == counts.ownersClosed)
        }
        fun progress(phase: String) = instrumentation.sendStatus(
            2,
            Bundle().apply {
                putString(
                    "pendingNcnnRoiProgress",
                    JSONObject().put("scope", PENDING_SCOPE)
                        .put("runId", runId).put("phase", phase).put("detectorCalls", detectorCalls)
                        .put("ocrCalls", counts.publicStarted).toString(),
                )
            },
        )
        try {
            report.put("idleBefore", NativeDiagnosticIdleGuard.requireIdle(context))
            progress("LOAD_SEALED_INPUT")
            val loaded = PendingInputs(context, runId, manifestSha, bindingSha).also { inputs = it }
            loaded.load()
            report.put("inputBinding", loaded.proof()).put("inputBindingVerified", true)
            val metadata = loaded.json("metadata.json")
            val journal = metadata.getJSONObject("journal")
            check(
                pendingInt(metadata, "schemaVersion") == 1 &&
                    pendingString(metadata, "phase") == "FIRST_PARTIAL_COMMITTED",
            )
            check(pendingString(metadata, "runId") == loaded.sourceRunId)
            check(pendingString(metadata, "runtimeSource") == "CALLER_SUPPLIED_AVAILABLE_CURRENT_OWNER_SNAPSHOT")
            check(pendingString(metadata, "loadedModelFileIdentity") == "NOT_RECORDED")
            check(pendingBoolean(metadata, "originalEncodedBytesBoundToJournal"))
            check(pendingBoolean(metadata, "sourceGeometryComesFromCommittedProgress"))
            check(pendingString(metadata, "rawMaskRepresentation") == "JOURNAL_RAW_MASK_ENCODED_BYTES_UNMODIFIED")
            for (key in listOf(
                "actualBorrowedBitmapPixelsCaptured",
                "decoderMetadataCaptured",
                "ocrSelectionTraceCaptured",
                "chwCaptured",
                "pastReaderDInputIdentityProven",
                "pastLoadedModelFileIdentityProven",
            )) {
                check(!pendingBoolean(metadata, key))
            }
            for (key in listOf("productionSettingsWrites", "modelWrites", "apiOrNetworkRequests")) {
                check(pendingInt(metadata, key) == 0)
            }
            pendingUuid(pendingString(journal, "revision"))
            check(journal.get("baseRevision") === JSONObject.NULL && pendingLong(journal, "generation") == 1L)
            check(!pendingBoolean(journal, "complete") && pendingString(journal, "originalProvenance") == "EXACT_BYTES")
            for ((name, sizeKey, shaKey) in listOf(
                Triple("original.bin", "originalBytes", "originalSha256"),
                Triple("raw-mask.bin", "rawMaskBytes", "rawMaskSha256"),
            )) {
                check(pendingLong(journal, sizeKey) == loaded.raw(name).size.toLong())
                check(pendingSha(pendingString(journal, shaKey)) == sha(loaded.raw(name)))
            }
            pendingSha(pendingString(journal, "previousOutputSha256"))
            pendingSha(pendingString(journal, "outputSha256"))
            check(pendingLong(journal, "outputBytes") > 0L)
            val width = pendingInt(journal, "width")
            val height = pendingInt(journal, "height")
            val original = loaded.raw("original.bin")
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            check(BitmapFactory.decodeByteArray(original, 0, original.size, bounds) == null)
            check(PageSizeCap.check(bounds.outWidth, bounds.outHeight) == PageSizeCap.Verdict.Ok)
            check(bounds.outWidth == width && bounds.outHeight == height)
            val bitmap = checkNotNull(BitmapFactory.decodeByteArray(original, 0, original.size)).also {
                source = it
                state.bitmaps += it
            }
            check(bitmap.width == width && bitmap.height == height)
            sourceEvidence = bitmapEvidence(bitmap)
            report.put(
                "freshDecodedBitmap",
                sourceEvidence,
            ).put("freshDecodeMethod", "PAGE_TRANSLATOR_BOUNDS_CAP_DEFAULT_DECODE_EQUIVALENT")
                .put("borrowedReaderBitmapMetadataOrPixelsAvailable", false)
            val page = OcrProgressCodec.decode(pendingUtf8(loaded.raw("progress.json")), width, height)
            check(page.hasPending)
            val progressPin = metadata.getJSONObject("progress")
            check(pendingString(progressPin, "file") == "progress.json")
            check(pendingLong(progressPin, "bytes") == loaded.raw("progress.json").size.toLong())
            check(pendingSha(pendingString(progressPin, "sha256")) == sha(loaded.raw("progress.json")))
            check(pendingInt(progressPin, "regionCount") == page.regions.size)
            check(pendingInt(progressPin, "pendingRegionCount") == page.pendingRegionIds.size)
            val pending = page.regions.filter { it.state == RegionState.OCR_PENDING }
            check(pending.size in 1..REDETECT_CAP)
            if (publicContextPolicies) check(pending.size == 1) { "ONE_PUBLIC_CONTEXT_PENDING_GROUP_REQUIRED" }
            val expectedRuntime = metadata.getJSONObject("runtime")
            val expectedDetector = expectedRuntime.getJSONObject("detector")
            val expectedOcr = expectedRuntime.getJSONObject("ocr")
            val detectorConfig = restorePendingDetector(expectedDetector.getJSONObject("configuration"))
            val config = restorePendingOcr(expectedOcr.getJSONObject("configuration"))
            if (publicContextPolicies) {
                check(config.horizontalContextPolicy == HorizontalOcrContextPolicy.GUARDED_32) {
                    "CAPTURED_BASELINE_PUBLIC_CONTEXT_MUST_BE_GUARDED_32"
                }
            }
            val directory = modelDirectory(context)
            models = fingerprintModels(directory)
            report.put("modelsBefore", models).put("capturedLoadedModelBytesIdentityProven", false)
            progress("CREATE_CONTROLLED_OWNERS")
            detectorAttempted = true
            val detectorOwner = Detector(File(directory, "dbnet_detect.ncnn.param").path, detectorConfig).also {
                detector = it
                detectorCreated++
            }
            pendingRuntime(
                report,
                "detector",
                expectedDetector,
                pendingDetectorRuntime(detectorOwner.runtimeDiagnostics()),
            )
            val dictionaryRaw = readAsset(context.assets, "models/alphabet-all-v5.txt", 2 * 1024 * 1024, counts)
            val dictionary = try {
                report.put(
                    "alphabetAssetPin",
                    JSONObject().put("bytes", dictionaryRaw.size).put("sha256", sha(dictionaryRaw)),
                )
                dictionaryRaw.inputStream().bufferedReader(Charsets.UTF_8).use { it.readLines() }
            } finally {
                dictionaryRaw.fill(0)
                counts.arraysCleared++
            }
            ocrAttempted = true
            val owner = Ocr(File(directory, "ocr_48px_ctc.ncnn.param").path, dictionary, config, trace).also {
                ocr = it
                counts.ownersCreated++
            }
            pendingRuntime(report, "ocr", expectedOcr, pendingOcrRuntime(owner.runtimeDiagnostics()))
            report.put("controlledRuntimeExactBeforeInference", true)
            counts.warmStarted++
            owner.warmUp()
            counts.warmCompleted++
            check(trace.snapshot().callCount == 0L && trace.snapshot().events.isEmpty())
            for (region in pending) {
                currentCoroutineContext().ensureActive()
                val blank = region.lines.count { it.text.isBlank() && !it.intentionallyKept }
                check(blank > 0)
                val points = region.lines.flatMap { it.quad }
                // Include unresolved and held lines in the same group.
                // Use original integer pixels without resampling.
                val left = floor(points.minOf { it.x }.toDouble()).toInt().coerceIn(0, width)
                val top = floor(points.minOf { it.y }.toDouble()).toInt().coerceIn(0, height)
                val right = (floor(points.maxOf { it.x }.toDouble()).toLong() + 1L).coerceAtMost(width.toLong()).toInt()
                val bottom = (
                    floor(
                        points.maxOf {
                            it.y
                        }.toDouble(),
                    ).toLong() + 1L
                    ).coerceAtMost(height.toLong()).toInt()
                check(right - left >= 2 && bottom - top >= 2) { "NONEMPTY_PIXEL_ROI_REQUIRED" }
                val roi = Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top).also {
                    if (it !== bitmap) state.bitmaps += it
                }
                check(roi.width == right - left && roi.height == bottom - top && roi.density == bitmap.density)
                val roiEvidence = bitmapEvidence(roi)
                val group = JSONObject().put("regionId", region.id).put("unresolvedLines", blank)
                    .put("heldLines", region.lines.size - blank).put("unionLineCount", region.lines.size)
                    .put("left", left).put("top", top).put("rightExclusive", right).put("bottomExclusive", bottom)
                    .put("bitmap", roiEvidence).put("nativeCandidates", JSONArray()).also { groups.put(it) }
                progress("DETECT_PENDING_GROUP")
                detectorCalls++
                val detectorStart = System.nanoTime()
                val detection = detectorOwner.detect(roi)
                detectorReturns++
                group.put("detectorElapsedNanos", System.nanoTime() - detectorStart)
                check(detection.textMask !== roi && detection.textMask !== bitmap)
                state.bitmaps += detection.textMask
                group.put("returnedMask", bitmapEvidence(detection.textMask))
                detection.textMask.recycle()
                group.put("nativeCandidateCount", detection.lines.size)
                check(detection.lines.size.toLong() + nativeLines.size <= REDETECT_CAP) {
                    "NATIVE_CANDIDATE_CAP_EXCEEDED_NO_TRUNCATION"
                }
                val natives = detection.lines.map(::NativeLineWitness)
                if (publicContextPolicies) {
                    check(natives.size == 3) { "THREE_UNCHANGED_NATIVE_PUBLIC_CONTEXT_QUADS_REQUIRED" }
                }
                nativeLines += natives
                val invalid = natives.mapIndexed { index, native ->
                    val reason = invalidNativeLine(native.line, roi)
                    group.getJSONArray("nativeCandidates").put(
                        JSONObject().put("nativeIndex", index)
                            .put("quadFloatBits", JSONArray(native.geometry)).put("detectorScoreBits", native.scoreBits)
                            .put("inputDirection", native.line.direction).put("valid", reason == null)
                            .put("invalidReason", reason ?: JSONObject.NULL),
                    )
                    reason
                }
                check(invalid.all { it == null }) { "INVALID_NATIVE_CANDIDATE_NO_REPAIR_OR_SKIPPING" }
                extra?.detector(
                    detectorOwner,
                    roi,
                    detectorConfig,
                    region.id,
                    natives,
                    group.getJSONObject("returnedMask"),
                )
                for ((index, native) in natives.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val line = TextLine(native.line.quad.map { Pt(it.x, it.y) }, native.line.score).apply {
                        direction = native.line.direction
                    }
                    val fresh = NativeLineWitness(line).also { freshLines += it }
                    check(fresh.geometry == native.geometry && fresh.scoreBits == native.scoreBits)
                    check(
                        line.text.isEmpty() && line.translatedText.isEmpty() && line.direction == native.line.direction,
                    )
                    progress("RECOGNIZE_NATIVE_QUAD")
                    counts.publicStarted++
                    val started = System.nanoTime()
                    val kept = owner.recognize(roi, listOf(line))
                    counts.publicCompleted++
                    val elapsed = System.nanoTime() - started
                    val observed = trace.snapshot()
                    requireTrace(observed, REDETECT_CAP, 4096)
                    val ordinal = counts.publicCompleted.toLong()
                    check(observed.callCount == ordinal)
                    val events = observed.events.filter { it.callOrdinal == ordinal }
                    check(events.count { it.type == OcrSelectionDiagnostics.EventType.CALL_START } == 1)
                    check(events.count { it.type == OcrSelectionDiagnostics.EventType.CALL_END } == 1)
                    check(events.filter { it.lineIndex >= 0 }.all { it.lineIndex == 0 })
                    val end = events.single { it.type == OcrSelectionDiagnostics.EventType.LINE_END }
                    val infers = events.filter { it.type == OcrSelectionDiagnostics.EventType.INFER }
                    check(
                        infers.withIndex().all { (i, e) ->
                            e.nativeCallsStarted == i + 1L &&
                                e.nativeCallsCompleted == i + 1L
                        },
                    )
                    check(
                        end.nativeCallsStarted == infers.size.toLong() &&
                            end.nativeCallsCompleted == infers.size.toLong(),
                    )
                    check(
                        end.inputGeometry?.orderedQuadFloatBits == native.geometry &&
                            end.inputGeometry?.detectorScoreBits == native.scoreBits,
                    )
                    check(fresh.geometryPreserved() && line.translatedText.isEmpty() && kept.all { it === line })
                    check(nativeLines.all { it.untouched() })
                    same(roiEvidence, bitmapEvidence(roi))
                    val row = JSONObject().put("regionId", region.id).put("nativeIndex", index)
                        .put("orderedLocalQuadFloatBits", JSONArray(fresh.geometry))
                        .put(
                            "orderedSourceQuadFloatBits",
                            JSONArray(
                                bits(
                                    native.line.quad.map {
                                        Pt(
                                            it.x + left,
                                            it.y + top,
                                        )
                                    },
                                ),
                            ),
                        )
                        .put("detectorScoreBits", fresh.scoreBits).put("inputDirection", native.line.direction)
                        .put("finalDirection", line.direction).put("rawText", line.text)
                        .put("rawUtf16Length", line.text.length).put("intentionallyKept", line in kept)
                        .put("callOrdinal", ordinal).put("publicElapsedNanos", elapsed)
                        .put("events", JSONArray(events.map(::eventJson)))
                    pendingAppend(report, rows, row)
                    extra?.candidate(owner, dictionary, roi, region.id, index, native, line, events, config)
                }
                same(roiEvidence, bitmapEvidence(roi))
                if (publicContextExtra != null) {
                    publicContextExtra.retain(
                        region.id,
                        roi,
                        roiEvidence,
                        left,
                        top,
                        natives,
                        region.lines.size - blank,
                    )
                } else if (roi !== bitmap) {
                    roi.recycle()
                }
            }
            val observed = trace.snapshot()
            requireTrace(observed, REDETECT_CAP, 4096)
            check(counts.publicCompleted == nativeLines.size && counts.publicStarted == counts.publicCompleted)
            check(
                observed.callCount == nativeLines.size.toLong() && observed.recordedLines == observed.callCount &&
                    observed.lineCount == observed.callCount,
            )
            check(detectorCalls == pending.size && detectorReturns == detectorCalls)
            extra?.requireCollected(pending.size, nativeLines.size)
            maskExtra?.let {
                baselineTrace = observed
                it.collect(loaded.raw("raw-mask.bin"), bitmap, page, owner, trace, config)
            }
            squareExtra?.collect(bitmap, owner, trace, config)
            publicContextExtra?.let {
                baselineTrace = observed
                it.collect(directory, dictionary, config, owner, trace, observed, ::closeBaselineOcr)
            }
            report.put("outcome", if (nativeLines.isEmpty()) "NO_CANDIDATES" else "ALL_NATIVE_CANDIDATES_RECOGNIZED")
            collected = true
        } catch (error: Throwable) {
            failure = error
        } finally {
            fun clean(key: String, action: () -> Unit) {
                try {
                    action()
                    cleanup.put(key, true)
                } catch (error: Throwable) {
                    cleanup.put(key, false)
                    if (failure == null) {
                        failure = error
                    } else if (failure !== error) {
                        failure?.addSuppressed(error)
                    }
                }
            }
            clean("sourceAndGeometryPreserved") {
                source?.let { same(checkNotNull(sourceEvidence), bitmapEvidence(it)) }
                check(nativeLines.all { it.untouched() })
                check(freshLines.all { it.geometryPreserved() && it.line.translatedText.isEmpty() })
            }
            clean("privateDetectorClosed") {
                check(detector != null || !detectorAttempted) { "FAILED_DETECTOR_CONSTRUCTOR_CLOSE_NOT_PROVEN" }
                detector?.let {
                    it.close()
                    check(
                        Detector::class.java.getDeclaredField("ncnnHandle").apply {
                            isAccessible = true
                        }.getLong(it) ==
                            0L,
                    )
                    detectorClosed++
                }
                check(detectorCreated == detectorClosed)
            }
            clean("privateOcrClosed") {
                closeBaselineOcr()
            }
            clean("inputFilesUnchanged") { inputs?.verify() }
            clean("modelFilesUnchanged") { models?.let { same(it, fingerprintModels(modelDirectory(context))) } }
            clean("ownedBitmapsReleased") {
                var recycleFailure: Throwable? = null
                state.bitmaps.forEach {
                    try {
                        if (!it.isRecycled) it.recycle()
                    } catch (error: Throwable) {
                        if (recycleFailure ==
                            null
                        ) {
                            recycleFailure = error
                        } else if (recycleFailure !==
                            error
                        ) {
                            recycleFailure?.addSuppressed(error)
                        }
                    }
                }
                recycleFailure?.let { throw it }
                check(state.bitmaps.all { it.isRecycled })
            }
            clean("ownedInputArraysCleared") {
                inputs?.clear()
                check(inputs?.cleared() != false && counts.arraysCreated == counts.arraysCleared)
            }
            extra?.let { diagnostic ->
                try {
                    diagnostic.close()
                } catch (error: Throwable) {
                    if (failure == null) {
                        failure = error
                    } else if (failure !== error) {
                        failure?.addSuppressed(error)
                    }
                }
            }
            maskExtra?.let { diagnostic ->
                try {
                    diagnostic.close()
                } catch (error: Throwable) {
                    if (failure == null) {
                        failure = error
                    } else if (failure !== error) {
                        failure?.addSuppressed(error)
                    }
                }
            }
            publicContextExtra?.let { diagnostic ->
                try {
                    diagnostic.close()
                } catch (error: Throwable) {
                    if (failure == null) {
                        failure = error
                    } else if (failure !== error) {
                        failure?.addSuppressed(error)
                    }
                }
            }
            squareExtra?.let { diagnostic ->
                try {
                    diagnostic.close()
                } catch (error: Throwable) {
                    if (failure == null) {
                        failure = error
                    } else if (failure !== error) {
                        failure?.addSuppressed(error)
                    }
                }
            }
            factorialExtra?.let { diagnostic ->
                try {
                    diagnostic.close()
                } catch (error: Throwable) {
                    if (failure == null) {
                        failure = error
                    } else if (failure !== error) {
                        failure?.addSuppressed(error)
                    }
                }
            }
            clean("sharedIdleAfter") { report.put("idleAfter", NativeDiagnosticIdleGuard.requireIdle(context)) }
            extra?.finish(collected && failure == null)
            maskExtra?.finish(collected && failure == null)
            squareExtra?.finish(collected && failure == null)
            factorialExtra?.finish(collected && failure == null)
            publicContextExtra?.finish(collected && failure == null)
            report.put(
                "counts",
                counts.json(state, baselineTrace ?: trace.snapshot()).put("detectorOwnersCreated", detectorCreated)
                    .put("detectorOwnersClosed", detectorClosed).put("detectorCalls", detectorCalls)
                    .put("detectorReturns", detectorReturns).put("nativeCandidates", nativeLines.size),
            )
                .put("collectionComplete", collected).put(
                    "cleanupPassed",
                    PENDING_CLEANUP.all { cleanup.optBoolean(it) } && extra?.resourcesReleased != false &&
                        maskExtra?.resourcesReleased != false && publicContextExtra?.resourcesReleased != false &&
                        squareExtra?.resourcesReleased != false && factorialExtra?.resourcesReleased != false,
                )
                .put("diagnosticPassed", collected && failure == null)
                .put("failureClass", failure?.javaClass?.name ?: JSONObject.NULL)
                .put(
                    "suppressedFailureClasses",
                    JSONArray(
                        failure?.suppressed?.map {
                            it.javaClass.name
                        } ?: emptyList<String>(),
                    ),
                )
            try {
                val descriptor = writeReport(
                    context,
                    runId,
                    report,
                    when {
                        maskSquareFactorial -> PENDING_SQUARE_FACTORIAL_PREFIX
                        maskSquareOrientation -> PENDING_SQUARE_ORIENTATION_PREFIX
                        publicContextPolicies -> PENDING_PUBLIC_CONTEXT_PREFIX
                        maskPolarity -> PENDING_POLARITY_PREFIX
                        else -> PENDING_PREFIX
                    },
                )
                instrumentation.sendStatus(
                    2,
                    Bundle().apply {
                        putString("pendingNcnnRoiReport", descriptor.toString())
                    },
                )
            } catch (error: Throwable) {
                if (failure == null) {
                    failure = error
                } else if (failure !== error) {
                    failure?.addSuppressed(error)
                }
            }
        }
        failure?.let { throw it }
        check(collected)
    }

    private data class PendingPublicContextGroup(
        val regionId: Int,
        val bitmap: Bitmap,
        val evidence: JSONObject,
        val left: Int,
        val top: Int,
        val natives: List<NativeLineWitness>,
        val heldLines: Int,
    )

    /** Compare complete public calls; raw INFER events remain separate from the selected public text. */
    private inner class PendingPublicContextPolicies(private val report: JSONObject) {
        private val retained = ArrayList<PendingPublicContextGroup>()
        private val rows = JSONArray()
        private val trace = OcrSelectionDiagnostics(REDETECT_CAP, 4096, true)
        private val payload = JSONObject().put("schemaVersion", 1).put("requested", true)
            .put("armOrder", JSONArray(listOf("GUARDED_32", "LEGACY_16")))
            .put("baselineArmSource", "TOP_LEVEL_RECOGNITIONS_UNMODIFIED")
            .put("policiesOnlyConfigurationDelta", true).put("additionalDetectionCalls", 0)
            .put("candidateSelectionRequested", false).put("explicitSourceInversionRequested", false)
            .put("publicRecoveryMayRun", true).put("actualPartialResumeTest", false)
            .put("bestArmSelectionPerformed", false).put("speedComparisonClaimed", false)
            .put("memoryBenchmarkClaimed", false).put("parentCompletionPromoted", false)
            .put("productionApplied", false).put("expectedTextPassedToModel", false)
            .put("baselineOwnerClosedBeforeLegacyCreation", false).put("ocrOwnersOverlapped", false)
            .put("legacyOwnerHandleClosed", false).put("legacyRecognitions", rows)
            .put("baselineRuntimeObservationScope", "AFTER_BASELINE_PUBLIC_CALLS_BEFORE_BASELINE_CLOSE")
            .put("legacyRuntimeObservationScope", "AFTER_CONSTRUCTION_AND_AFTER_PUBLIC_CALLS_BEFORE_CLOSE")
            .put(
                "resourceCounterScope",
                "Additional owner/warm/public calls and helper borrowed references; explicit owned arrays/bitmaps; " +
                    "shared report-bound, snapshot, JSON and bitmap-evidence helper internals excluded",
            )
            .put("additionalInternalNativeForwardCountMeasured", false).put("passed", false)
        private var owner: Ocr? = null
        private var attempted = false
        private var created = 0
        private var closed = 0
        private var warmStarted = 0
        private var warmCompleted = 0
        private var publicStarted = 0
        private var publicCompleted = 0
        private var retainedRois = 0
        private var releasedRois = 0
        private var retainedLines = 0
        private var releasedLines = 0
        private var complete = false
        var resourcesReleased = false
            private set

        init {
            report.put("publicContextDiagnostics", payload)
        }

        fun retain(
            regionId: Int,
            bitmap: Bitmap,
            evidence: JSONObject,
            left: Int,
            top: Int,
            natives: List<NativeLineWitness>,
            heldLines: Int,
        ) {
            check(retained.isEmpty() && natives.size == 3 && heldLines == 1) {
                "ONE_FROZEN_GROUP_THREE_NATIVE_QUADS_AND_ONE_HELD_CONTROL_REQUIRED"
            }
            check(natives.all { it.untouched() })
            same(evidence, bitmapEvidence(bitmap))
            retained += PendingPublicContextGroup(regionId, bitmap, evidence, left, top, natives.toList(), heldLines)
            retainedRois++
            retainedLines += natives.size
        }

        private fun traceJson(value: OcrSelectionDiagnostics.Snapshot) = JSONObject()
            .put("callCount", value.callCount).put("lineCount", value.lineCount)
            .put("recordedLines", value.recordedLines).put("droppedLines", value.droppedLines)
            .put("droppedEvents", value.droppedEvents).put("recordingFailureCount", value.recordingFailureCount)
            .put("truncated", value.truncated)
            .put("inferenceEvents", value.events.count { it.type == OcrSelectionDiagnostics.EventType.INFER })
            .put("events", JSONArray(value.events.map(::eventJson)))

        suspend fun collect(
            directory: File,
            dictionary: List<String>,
            config: OcrConfig,
            baselineOwner: Ocr,
            baselineTrace: OcrSelectionDiagnostics,
            baseline: OcrSelectionDiagnostics.Snapshot,
            closeBaseline: () -> Unit,
        ) {
            check(retained.size == 1 && retainedLines == 3 && retained.single().heldLines == 1)
            check(config.horizontalContextPolicy == HorizontalOcrContextPolicy.GUARDED_32)
            requireTrace(baseline, REDETECT_CAP, 4096)
            check(baseline.callCount == 3L && baseline.recordedLines == 3L && baseline.lineCount == 3L)
            check(baselineTrace.snapshot() == baseline)
            val baselineRows = report.getJSONArray("recognitions")
            check(baselineRows.length() == 3)
            val originalRows = baselineRows.toString()
            payload.put("baselineRecognitionsBeforeLegacy", JSONArray(originalRows))
                .put("baselineTraceBeforeLegacy", traceJson(baseline))
                .put("heldSavedLineControlCount", retained.single().heldLines)
                .put("nativeCandidatesFrozenBeforeLegacyOwnerCreation", true)
            val legacyConfig = config.copy(horizontalContextPolicy = HorizontalOcrContextPolicy.LEGACY_16)
            val baselineParameters = parameters(config)
            val legacyParameters = parameters(legacyConfig)
            for (key in CONFIG_KEYS) {
                check(
                    if (key == "horizontalContextPolicy") {
                        baselineParameters.getString(key) == "GUARDED_32" &&
                            legacyParameters.getString(key) == "LEGACY_16"
                    } else {
                        baselineParameters.get(key) == legacyParameters.get(key)
                    },
                )
            }
            payload.put("baselineConfiguration", baselineParameters).put("legacyConfiguration", legacyParameters)
            val baselineRuntime = pendingOcrRuntime(baselineOwner.runtimeDiagnostics())
            same(baselineParameters, baselineRuntime.getJSONObject("configuration"))
            same(report.getJSONObject("ocrRuntimeComparison").getJSONObject("actual"), baselineRuntime)
            payload.put("baselineRuntimeAfter", baselineRuntime)
            val baselineContext = baselineOwner.intentionalFilterContext
            val expectedBaselineContext = TranslationContext.forOcrPolicy(
                config.ignoreBubble,
                config.horizontalContextPolicy,
                config.horizontalCropPolicy,
            )
            check(baselineContext == expectedBaselineContext)
            val fingerprintComparison = JSONObject()
                .put("scope", "ACTUAL_OCR_INTENTIONAL_FILTER_CONTEXT_ONLY_NOT_PIPELINE_CONTEXT")
                .put("baselineActual", pendingSha(baselineContext.semanticFingerprint))
                .put("baselineExpected", pendingSha(expectedBaselineContext.semanticFingerprint))
            payload.put("filterSemanticFingerprintComparison", fingerprintComparison)
            check(retained.all { group -> group.natives.all { it.untouched() } })
            closeBaseline()
            check(handle(baselineOwner) == 0L && baselineTrace.snapshot() == baseline)
            payload.put("baselineOwnerClosedBeforeLegacyCreation", true)
            currentCoroutineContext().ensureActive()
            attempted = true
            val legacyOwner = Ocr(
                File(directory, "ocr_48px_ctc.ncnn.param").path,
                dictionary,
                legacyConfig,
                trace,
            ).also {
                owner = it
                created++
            }
            check(legacyOwner !== baselineOwner)
            val expectedRuntime = JSONObject(baselineRuntime.toString()).put("configuration", legacyParameters)
            val legacyRuntime = pendingOcrRuntime(legacyOwner.runtimeDiagnostics())
            same(expectedRuntime, legacyRuntime)
            payload.put("legacyRuntimeBefore", legacyRuntime)
            val legacyContext = legacyOwner.intentionalFilterContext
            val expectedLegacyContext = TranslationContext.forOcrPolicy(
                legacyConfig.ignoreBubble,
                legacyConfig.horizontalContextPolicy,
                legacyConfig.horizontalCropPolicy,
            )
            check(legacyContext == expectedLegacyContext && legacyContext != baselineContext)
            fingerprintComparison.put("legacyActual", pendingSha(legacyContext.semanticFingerprint))
                .put("legacyExpected", pendingSha(expectedLegacyContext.semanticFingerprint))
                .put("eachMatchesConfigurationPolicy", true).put("policiesDistinct", true)
            warmStarted++
            legacyOwner.warmUp()
            warmCompleted++
            check(trace.snapshot().callCount == 0L && trace.snapshot().events.isEmpty())
            for (group in retained) {
                same(group.evidence, bitmapEvidence(group.bitmap))
                for ((index, native) in group.natives.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    check(native.untouched())
                    val line = TextLine(native.line.quad.map { Pt(it.x, it.y) }, native.line.score).apply {
                        direction = native.line.direction
                    }
                    val witness = NativeLineWitness(line)
                    check(witness.geometry == native.geometry && witness.scoreBits == native.scoreBits)
                    check(line.text.isEmpty() && line.translatedText.isEmpty())
                    publicStarted++
                    val start = System.nanoTime()
                    val kept = legacyOwner.recognize(group.bitmap, listOf(line))
                    val elapsed = System.nanoTime() - start
                    publicCompleted++
                    val actual = trace.snapshot()
                    requireTrace(actual, REDETECT_CAP, 4096)
                    val ordinal = publicCompleted.toLong()
                    check(actual.callCount == ordinal && actual.recordedLines == ordinal && actual.lineCount == ordinal)
                    val events = actual.events.filter { it.callOrdinal == ordinal }
                    check(events.count { it.type == OcrSelectionDiagnostics.EventType.CALL_START } == 1)
                    check(events.count { it.type == OcrSelectionDiagnostics.EventType.CALL_END } == 1)
                    check(events.filter { it.lineIndex >= 0 }.all { it.lineIndex == 0 })
                    val end = events.single { it.type == OcrSelectionDiagnostics.EventType.LINE_END }
                    val infers = events.filter { it.type == OcrSelectionDiagnostics.EventType.INFER }
                    check(
                        infers.withIndex().all { (i, event) ->
                            event.nativeCallsStarted == i + 1L && event.nativeCallsCompleted == i + 1L
                        },
                    )
                    check(
                        end.nativeCallsStarted == infers.size.toLong() &&
                            end.nativeCallsCompleted == infers.size.toLong(),
                    )
                    check(
                        end.inputGeometry?.orderedQuadFloatBits == native.geometry &&
                            end.inputGeometry?.detectorScoreBits == native.scoreBits,
                    )
                    check(end.text == line.text && end.intentionallyKept == (line in kept))
                    check(witness.geometryPreserved() && line.translatedText.isEmpty() && kept.all { it === line })
                    check(group.natives.all { it.untouched() })
                    val baselineRow = baselineRows.getJSONObject(index)
                    check(
                        baselineRow.getInt("regionId") == group.regionId &&
                            baselineRow.getInt("nativeIndex") == index,
                    )
                    check(baselineRow.getInt("detectorScoreBits") == native.scoreBits)
                    val baselineEvents = baselineRow.getJSONArray("events")
                    val baselineCrop = (0 until baselineEvents.length()).map(baselineEvents::getJSONObject)
                        .first { it.getString("type") == "CROP" }
                    same(baselineCrop, eventJson(events.first { it.type == OcrSelectionDiagnostics.EventType.CROP }))
                    same(group.evidence, bitmapEvidence(group.bitmap))
                    pendingAppend(
                        report,
                        rows,
                        JSONObject().put("regionId", group.regionId).put("nativeIndex", index)
                            .put("policy", "LEGACY_16").put("orderedLocalQuadFloatBits", JSONArray(witness.geometry))
                            .put(
                                "orderedSourceQuadFloatBits",
                                JSONArray(
                                    bits(
                                        native.line.quad.map {
                                            Pt(it.x + group.left, it.y + group.top)
                                        },
                                    ),
                                ),
                            )
                            .put("detectorScoreBits", witness.scoreBits).put("inputDirection", native.line.direction)
                            .put("finalDirection", line.direction).put("publicText", line.text)
                            .put("publicUtf16Length", line.text.length).put("intentionallyKept", line in kept)
                            .put("resultScope", "PUBLIC_RECOGNIZE_AFTER_FILTER_CORRECTION_AND_RECOVERY")
                            .put("minProbabilityBits", legacyConfig.minProb.toRawBits())
                            .put("callOrdinal", ordinal).put("publicElapsedNanos", elapsed)
                            .put("elapsedScope", "PUBLIC_CALL_ONLY_NOT_A_SPEED_COMPARISON")
                            .put("firstCropMatchesBaseline", true).put("inputBitmapMatchesBaseline", true)
                            .put("sourceGeometryMatchesBaseline", true)
                            .put("events", JSONArray(events.map(::eventJson))),
                    )
                }
                same(group.evidence, bitmapEvidence(group.bitmap))
            }
            val after = trace.snapshot()
            requireTrace(after, REDETECT_CAP, 4096)
            check(publicStarted == 3 && publicCompleted == 3 && rows.length() == 3)
            check(after.callCount == 3L && after.recordedLines == 3L && after.lineCount == 3L)
            check(baselineRows.toString() == originalRows && baselineTrace.snapshot() == baseline)
            check(legacyOwner.intentionalFilterContext == legacyContext)
            check(baselineOwner.intentionalFilterContext == baselineContext)
            fingerprintComparison.put(
                "legacyActualAfter",
                pendingSha(legacyOwner.intentionalFilterContext.semanticFingerprint),
            )
            same(legacyRuntime, pendingOcrRuntime(legacyOwner.runtimeDiagnostics()))
            payload.put("legacyRuntimeAfter", pendingOcrRuntime(legacyOwner.runtimeDiagnostics()))
                .put("legacyTrace", traceJson(after))
                .put("baselineTraceAfterLegacy", traceJson(baselineTrace.snapshot()))
                .put("baselineRecognitionsUnchanged", true).put("baselineTraceUnchanged", true)
            complete = true
        }

        fun close() {
            var failure: Throwable? = null
            try {
                check(owner != null || !attempted) { "FAILED_LEGACY_OCR_CONSTRUCTOR_CLOSE_NOT_PROVEN" }
                owner?.let {
                    it.close()
                    check(handle(it) == 0L)
                    closed++
                    payload.put("legacyOwnerHandleClosed", true)
                }
                check(created == closed)
            } catch (error: Throwable) {
                failure = error
            } finally {
                releasedRois += retained.size
                releasedLines += retained.sumOf { it.natives.size }
                retained.clear()
                resourcesReleased = failure == null && created == closed && retainedRois == releasedRois &&
                    retainedLines == releasedLines && retained.isEmpty()
            }
            failure?.let { throw it }
        }

        fun finish(ok: Boolean) {
            payload.put("collectionComplete", complete).put("resourcesReleased", resourcesReleased)
                .put("passed", ok && complete && resourcesReleased).put("legacyTrace", traceJson(trace.snapshot()))
                .put(
                    "counts",
                    JSONObject().put("ownersConstructionAttempted", attempted)
                        .put("ownersCreated", created).put("ownersClosed", closed)
                        .put("warmUpStarted", warmStarted).put("warmUpCompleted", warmCompleted)
                        .put("publicStarted", publicStarted).put("publicCompleted", publicCompleted)
                        .put("borrowedRoiReferencesRetained", retainedRois)
                        .put("borrowedRoiReferencesReleased", releasedRois)
                        .put("frozenNativeLineReferencesRetained", retainedLines)
                        .put("frozenNativeLineReferencesReleased", releasedLines)
                        .put("ownedPrimitiveArraysCreated", 0).put("ownedPrimitiveArraysCleared", 0)
                        .put("ownedBitmapsCreated", 0).put("ownedBitmapsRecycled", 0),
                )
        }
    }

    private data class SquareOrientationPlan(
        val row: JSONObject,
        val quad: List<Pt>,
        val reads: JSONArray,
        val eligible: Boolean,
    )

    /** Raw view counterfactual only; never a public OCR or parent result. */
    private inner class PendingSquareOrientation(
        report: JSONObject,
        private val factorial: PendingSquareFactorial? = null,
    ) {
        private val plans = ArrayList<SquareOrientationPlan>()
        private val rows = JSONArray()
        private val owned = IdentityHashMap<Any, Unit>()
        private val payload = JSONObject()
            .put("schemaVersion", 2)
            .put("requested", true)
            .put("observationScope", "RAW_DIAGNOSTIC_NO_QUALITY_PROMOTION")
            .put("planningRule", "ALL_FIXED_MASK_COMPONENTS_GUARDED_THEN_EXACT_SQUARE_PIXEL_BBOX_ONLY")
            .put("semanticOrExpectedTextSelection", false)
            .put("forcedPublicOrientation", false)
            .put("rawArmOrder", JSONArray(listOf("ACTUAL_V", "CW90_PIXEL_H_VIEW")))
            .put("rawTextIsPublicSelectedText", false)
            .put("minProbabilityGateAppliedToRaw", false)
            .put("parentCompletionPromoted", false)
            .put("productionApplied", false)
            .put("additionalPublicCalls", 0)
            .put("additionalDirectBackendBypassCallsites", 0)
            .put("ocrCtcApiEntryAccounting", "DERIVED_ONE_PER_COMPLETED_PRIVATE_INFER_CURRENT_ENGINE")
            .put("ocrCtcApiEntriesMeasuredByHook", false)
            .put("additionalOwnersCreated", 0)
            .put("additionalWarmUpCalls", 0)
            .put("rawOwnerBorrowedFromMaskPrimary", true)
            .put("internalNativeForwardCountMeasured", false)
            .put("tensorRotationEquivalenceClaimed", false)
            .put("speedComparisonClaimed", false)
            .put("tensorScope", "Same production CHW/unsharp/right32 algorithm on two pixel orientations")
            .put("rawViewsPrivateOnly", true)
            .put("components", rows)
            .put("passed", false)
            .put(
                "resourceScope",
                "Explicit returned CHW/rotation/packed arrays and V/H bitmaps; " +
                    "transform/preprocess/hash/bitmap-evidence/JSON/Base64 internals excluded",
            )
        private var arraysCreated = 0
        private var arraysCleared = 0
        private var bitmapsCreated = 0
        private var bitmapsRecycled = 0
        private var rawStarted = 0
        private var rawCompleted = 0
        private var complete = false
        var resourcesReleased = false
            private set

        init {
            report.put("squareOrientationDiagnostics", payload)
        }

        private fun <T : Any> own(value: T): T {
            check(value is IntArray || value is ByteArray || value is FloatArray || value is Bitmap)
            check(owned.put(value, Unit) == null)
            if (value is Bitmap) bitmapsCreated++ else arraysCreated++
            return value
        }
        private fun release(value: Any) {
            check(owned.containsKey(value))
            owned.remove(value)
            when (value) {
                is IntArray -> value.fill(0)
                is ByteArray -> value.fill(0)
                is FloatArray -> value.fill(0f)
                is Bitmap -> if (!value.isRecycled) value.recycle()
                else -> error("UNSUPPORTED_SQUARE_RESOURCE")
            }
            if (value is Bitmap) bitmapsRecycled++ else arraysCleared++
        }
        private fun cw(pixels: IntArray, width: Int, height: Int): IntArray {
            check(width in 1..48 && height in 1..48 && pixels.size == width * height)
            return IntArray(pixels.size).also { result ->
                for (y in 0 until height) {
                    for (x in 0 until width) {
                        result[x * height + height - 1 - y] = pixels[y * width + x]
                    }
                }
            }
        }
        private fun ccw(pixels: IntArray, width: Int, height: Int): IntArray {
            check(width in 1..48 && height in 1..48 && pixels.size == width * height)
            return IntArray(pixels.size).also { result ->
                for (y in 0 until height) {
                    for (x in 0 until width) {
                        result[(width - 1 - x) * height + y] = pixels[y * width + x]
                    }
                }
            }
        }
        private fun neutral(): Int {
            val original = own(IntArray(6) { -0x1000000 or (it + 1) })
            val clockwise = own(cw(original, 2, 3))
            val counterclockwise = own(ccw(original, 2, 3))
            val transpose = own(IntArray(6) { i -> original[(i % 3) * 2 + i / 3] })
            val restored = own(ccw(clockwise, 3, 2))
            try {
                check(listOf(5, 3, 1, 6, 4, 2).withIndex().all { (i, value) -> clockwise[i] == (-0x1000000 or value) })
                check(
                    listOf(2, 4, 6, 1, 3, 5).withIndex().all { (i, value) ->
                        counterclockwise[i] ==
                            (-0x1000000 or value)
                    },
                )
                check(restored.contentEquals(original))
                check(!clockwise.contentEquals(counterclockwise) && !clockwise.contentEquals(transpose))
                check(!counterclockwise.contentEquals(transpose))
                return 5
            } finally {
                listOf(original, clockwise, counterclockwise, transpose, restored).forEach(::release)
            }
        }
        fun plan(entry: JSONObject, quad: List<Pt>, reads: JSONArray, reasons: List<String>) {
            check(plans.size < REDETECT_CAP)
            val width = entry.getInt("rightExclusive") - entry.getInt("left")
            val height = entry.getInt("bottomExclusive") - entry.getInt("top")
            val square = width == height
            val row = JSONObject()
                .put("componentId", entry.getInt("componentId"))
                .put("sourceQuadFloatBits", JSONArray(bits(quad)))
                .put("width", width)
                .put("height", height)
                .put("allExistingGuardsPassed", reasons.isEmpty())
                .put("exactSquareGeometry", square)
                .put("configuredPrimarySourceRead", JSONObject(reads.getJSONObject(0).toString()))
                .put("sourceInversionRequested", false)
                .put("rawObservationRequested", square && reasons.isEmpty())
                .put(
                    "skipReason",
                    if (reasons.isNotEmpty()) {
                        "EXISTING_GUARD_REJECTED"
                    } else if (!square) {
                        "NON_SQUARE"
                    } else {
                        JSONObject.NULL
                    },
                )
                .put("rawRecognitions", JSONArray())
            rows.put(row)
            plans += SquareOrientationPlan(row, quad.map { Pt(it.x, it.y) }, reads, square && reasons.isEmpty())
        }
        private fun invoke(owner: Ocr, name: String, vararg args: Any?): Any? {
            val method = Ocr::class.java.declaredMethods.single { it.name == name }.apply { isAccessible = true }
            return try {
                method.invoke(owner, *args)
            } catch (
                error: InvocationTargetException,
            ) {
                throw error.targetException
            }
        }
        private fun chwField(chw: Any, name: String) = chw.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(chw)
        private fun rawView(bitmap: Bitmap, pixels: IntArray): JSONObject {
            check(bitmap.width == 48 && bitmap.height == 48 && pixels.size == 2304 && pixels.all { it ushr 24 == 255 })
            val packed = own(ByteArray(9216))
            return try {
                ByteBuffer.wrap(packed).order(ByteOrder.LITTLE_ENDIAN).also { buffer ->
                    pixels.forEach { buffer.putInt(it) }
                }
                JSONObject()
                    .put("bitmap", bitmapEvidence(bitmap))
                    .put(
                        "logicalArgb32Le",
                        JSONObject()
                            .put("encoding", "LOGICAL_GETPIXELS_ARGB32_LE")
                            .put("bytes", packed.size)
                            .put("sha256", sha(packed))
                            .put("base64", Base64.encodeToString(packed, Base64.NO_WRAP)),
                    )
            } finally {
                release(packed)
            }
        }

        @Suppress("UNCHECKED_CAST")
        suspend fun collect(source: Bitmap, owner: Ocr, trace: OcrSelectionDiagnostics, config: OcrConfig) {
            val rawScope = "PRIVATE_INFER_CTC_BEFORE_TERMINAL_CORRECTION_MIN_PROB_AND_PUBLIC_RECOVERY"
            check(Build.VERSION.SDK_INT >= 26 && config.stripPad == 4 && config.textHeight == 48 && config.useBicubic)
            check(config.horizontalContextPolicy == HorizontalOcrContextPolicy.GUARDED_32)
            check(plans.size == 2) { "BOTH_FIXED_MASK_COMPONENTS_MUST_BE_PLANNED_BEFORE_RAW_CALLS" }
            val eligibleCount = plans.count { it.eligible }
            payload.put("allComponentGuardsEvaluatedBeforeAnyRawCall", true)
                .put("eligibleSquareCount", eligibleCount)
            if (eligibleCount == 0) payload.put("outcome", "NO_ELIGIBLE_EXACT_SQUARE")
            check(eligibleCount > 0) { "NONZERO_ELIGIBLE_EXACT_SQUARE_REQUIRED" }
            payload.put("neutralChecksPassed", neutral())
                .put("configuration", parameters(config))
                .put("fixedRightWhiteMargin", 32)
            val before = trace.snapshot()
            payload.put("baselineTraceCallsBefore", before.callCount)
            val inferStart = rawStarted
            for (plan in plans) {
                currentCoroutineContext().ensureActive()
                if (!plan.eligible) continue
                val expanded = invoke(owner, "expandQuad", plan.quad, 4, source.width, source.height) as List<Pt>
                val sorted = invoke(owner, "sortPnts", expanded) as Pair<List<Pt>, Boolean>
                check(sorted.second)
                val expected = plan.reads.getJSONObject(0)
                check(
                    bits(sorted.first) ==
                        expected.getJSONArray("orderedQuadFloatBits").let { a -> (0 until a.length()).map(a::getInt) },
                )
                check(expected.getBoolean("vertical"))
                val v =
                    own(
                        checkNotNull(
                            invoke(
                                owner,
                                "transformedRegion",
                                source,
                                sorted.first,
                                sorted.second,
                                48,
                                config.useBicubic,
                            ) as Bitmap?,
                        ),
                    )
                try {
                    check(v.width == 48 && v.height == 48 && v.config == Bitmap.Config.ARGB_8888)
                    val vp = own(IntArray(2304))
                    var hp: IntArray? = null
                    var inverse: IntArray? = null
                    val verify = own(IntArray(2304))
                    try {
                        v.getPixels(vp, 0, 48, 0, 0, 48, 48)
                        check(vp.all { it ushr 24 == 255 })
                        val horizontalPixels = own(cw(vp, 48, 48)).also { hp = it }
                        val restoredPixels = own(ccw(horizontalPixels, 48, 48)).also { inverse = it }
                        check(restoredPixels.contentEquals(vp))
                        val h =
                            own(
                                Bitmap.createBitmap(
                                    48,
                                    48,
                                    Bitmap.Config.ARGB_8888,
                                    v.hasAlpha(),
                                    checkNotNull(v.colorSpace),
                                ),
                            )
                        try {
                            h.density = v.density
                            h.setPremultiplied(v.isPremultiplied)
                            h.setPixels(horizontalPixels, 0, 48, 0, 0, 48, 48)
                            h.getPixels(verify, 0, 48, 0, 0, 48, 48)
                            check(verify.contentEquals(horizontalPixels) && verify.all { it ushr 24 == 255 })
                            check(h.config == v.config && h.density == v.density && h.hasAlpha() == v.hasAlpha())
                            check(h.isPremultiplied == v.isPremultiplied && h.colorSpace == v.colorSpace)
                            plan.row.put("actualNativeVertical", true)
                                .put("actualV", rawView(v, vp))
                                .put("clockwiseH", rawView(h, horizontalPixels))
                                .put("clockwisePermutationPixels", 2304)
                                .put("inverseRoundTripPixels", 2304)
                                .put("metadataAndActualAlphaVerified", true)
                            val resultRows = plan.row.getJSONArray("rawRecognitions")
                            for ((arm, bitmap) in listOf("ACTUAL_V" to v, "CW90_PIXEL_H_VIEW" to h)) {
                                currentCoroutineContext().ensureActive()
                                val tensor = checkNotNull(invoke(owner, "stripToChwWithMargin", bitmap, 32))
                                val chw = own(chwField(tensor, "chw") as FloatArray)
                                try {
                                    val width = chwField(tensor, "w") as Int
                                    val height = chwField(tensor, "h") as Int
                                    check(height == 48 && width in 80..8199 && chw.size == width * height * 3)
                                    check(chw.all { it.isFinite() })
                                    for (channel in 0..2) {
                                        for (y in 0 until height) {
                                            for (x in 48 until width) {
                                                check(
                                                    chw[channel * width * height + y * width + x].toRawBits() ==
                                                        1f.toRawBits(),
                                                )
                                            }
                                        }
                                    }
                                    val tensorSha = diagnosticFloatSha(chw)
                                    rawStarted++
                                    val start = System.nanoTime()
                                    val prediction = invoke(owner, "infer", tensor) as Pair<String, Float>
                                    val elapsed = System.nanoTime() - start
                                    rawCompleted++
                                    currentCoroutineContext().ensureActive()
                                    check(diagnosticFloatSha(chw) == tensorSha)
                                    check(
                                        prediction.first.length <= 4096 && prediction.second.isFinite() &&
                                            prediction.second in 0f..1f,
                                    )
                                    resultRows.put(
                                        JSONObject()
                                            .put("arm", arm)
                                            .put("rawText", prediction.first)
                                            .put("rawUtf16Length", prediction.first.length)
                                            .put("rawProbabilityBits", prediction.second.toRawBits())
                                            .put("rawScope", rawScope)
                                            .put("tensorWidth", width)
                                            .put("tensorHeight", height)
                                            .put("rightWhiteMargin", 32)
                                            .put("configuredUnsharp", config.ocrUnsharp)
                                            .put("chwFloat32LeSha256", tensorSha)
                                            .put("chwPreservedAcrossPrivateInfer", true)
                                            .put("privateInferOrdinal", rawCompleted)
                                            .put("privateInferElapsedNanos", elapsed),
                                    )
                                } finally {
                                    release(chw)
                                }
                            }
                            factorial?.collect(plan.row, v, h, owner, config)
                            v.getPixels(verify, 0, 48, 0, 0, 48, 48)
                            check(verify.contentEquals(vp))
                            h.getPixels(verify, 0, 48, 0, 0, 48, 48)
                            check(verify.contentEquals(horizontalPixels))
                            same(plan.row.getJSONObject("actualV").getJSONObject("bitmap"), bitmapEvidence(v))
                            same(plan.row.getJSONObject("clockwiseH").getJSONObject("bitmap"), bitmapEvidence(h))
                            plan.row.put("bothViewPixelsPreservedAfterPreprocessAndRawCalls", true)
                                .put("bothViewMetadataPreservedAfterRawCalls", true)
                        } finally {
                            release(h)
                        }
                    } finally {
                        listOfNotNull(vp, hp, inverse, verify).forEach(::release)
                    }
                } finally {
                    release(v)
                }
            }
            check(rawStarted == rawCompleted && rawCompleted - inferStart == eligibleCount * 2)
            factorial?.requireCollected(eligibleCount)
            check(trace.snapshot() == before)
            payload.put("baselineTraceCallsAfter", trace.snapshot().callCount)
                .put("baselineTraceUnchanged", true)
                .put("outcome", "ALL_ELIGIBLE_RAW_VIEW_PAIRS_COLLECTED")
            complete = true
        }
        fun close() {
            var failure: Throwable? = null
            for (item in owned.keys.toList()) {
                try {
                    release(item)
                } catch (error: Throwable) {
                    if (failure == null) {
                        failure = error
                    } else if (failure !== error) {
                        failure.addSuppressed(error)
                    }
                }
            }
            plans.clear()
            resourcesReleased = owned.isEmpty() && arraysCreated == arraysCleared && bitmapsCreated == bitmapsRecycled
            if (!resourcesReleased) {
                val error = IllegalStateException("SQUARE_RESOURCE_RELEASE_NOT_PROVEN")
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
            failure?.let { throw it }
        }
        fun finish(ok: Boolean) {
            payload.put("collectionComplete", complete)
                .put("resourcesReleased", resourcesReleased)
                .put("passed", ok && complete && resourcesReleased)
                .put(
                    "counts",
                    JSONObject()
                        .put("privateInferStarted", rawStarted)
                        .put("privateInferCompleted", rawCompleted)
                        .put("ocrCtcApiEntriesDerivedFromCompletedPrivateInfer", rawCompleted)
                        .put("ownedPrimitiveArraysCreated", arraysCreated)
                        .put("ownedPrimitiveArraysCleared", arraysCleared)
                        .put("ownedBitmapsCreated", bitmapsCreated)
                        .put("ownedBitmapsRecycled", bitmapsRecycled),
                )
        }
    }

    /** Same-run pixel factors and separate-forward finite CTC observations; no public selection. */
    private inner class PendingSquareFactorial(report: JSONObject) {
        private val owned = IdentityHashMap<Any, Unit>()
        private val components = JSONArray()
        private val rawScope = "PRIVATE_INFER_CTC_BEFORE_TERMINAL_CORRECTION_MIN_PROB_AND_PUBLIC_RECOVERY"
        private val topKNumericGuardMessage = "NCNN OCR top-K diagnostic failed: rc=-5"
        private val payload = JSONObject()
            .put("schemaVersion", 1).put("requested", true)
            .put("scope", "SAME_CROP_ORIENTATION_X_POST_WARP_RGB_POLARITY_RAW_AND_FINITE_CTC_ONLY")
            .put("internalSquareReferenceRequested", true).put("externalSquareOrientationFlagEnabled", false)
            .put("normalRawSource", "EXISTING_SAME_RUN_SQUARE_SCHEMA2_NORMAL_RAW")
            .put("normalRawReexecuted", false)
            .put("armOrder", JSONArray(listOf("NORMAL_V", "NORMAL_H", "INVERTED_V", "INVERTED_H")))
            .put("inversionScope", "POST_WARP_RGB_XOR_00FFFFFF_BEFORE_SAME_UNSHARP")
            .put("sourceInversionRequested", false).put("alphaChannelInversionRequested", false)
            .put("rightWhiteMargin", 32).put("rightMarginInverted", false)
            .put("semanticOrExpectedTextSelection", false).put("parentCompletionPromoted", false)
            .put("productionApplied", false).put("publicSelectionPerformed", false)
            .put("emptyRawZeroProbabilityIsNoEmissionSentinel", true)
            .put("topKVsRawComparisonScope", "SEPARATE_FORWARD_SAME_CHW_RAW_TEXT_AND_PROBABILITY_BITS")
            .put("topKRankZeroGreedyParityScope", "SAME_FORWARD_EXISTING_DIAGNOSTIC_API")
            .put("productionTop1LogitsFiniteDirectlyObserved", false)
            .put("historicalNumericsCauseProven", false).put("internalNativeForwardCountMeasured", false)
            .put("jniEntriesMeasuredByHook", false).put("rawPrivateBackendBypassCallsites", 0)
            .put("directTopKDiagnosticApiCallsites", 1)
            .put("additionalPublicCalls", 0).put("additionalOwnersCreated", 0).put("additionalWarmUpCalls", 0)
            .put("counterScope", "Same-run normal raw reused; inverse private infer and separate topK API calls")
            .put(
                "resourceScope",
                "Explicit pixel/packed/CHW/returned topK arrays and inverse bitmaps; " +
                    "API-internal shape/failure arrays, preprocessing, " +
                    "hash, bitmap-evidence and JSON internals excluded",
            )
            .put("components", components).put("passed", false)
        private var arraysCreated = 0
        private var arraysCleared = 0
        private var bitmapsCreated = 0
        private var bitmapsRecycled = 0
        private var normalReused = 0
        private var rawStarted = 0
        private var rawCompleted = 0
        private var topKStarted = 0
        private var topKCompleted = 0
        private var topKStepsStarted = 0
        private var topKStepsCompleted = 0
        private var complete = false
        var resourcesReleased = false
            private set

        init {
            report.put("factorialDiagnostics", payload)
        }

        private fun <T : Any> own(value: T): T {
            check(value is IntArray || value is FloatArray || value is ByteArray || value is Bitmap)
            check(owned.put(value, Unit) == null)
            if (value is Bitmap) bitmapsCreated++ else arraysCreated++
            return value
        }

        private fun invoke(owner: Ocr, name: String, vararg args: Any?): Any? {
            val method = Ocr::class.java.declaredMethods.single { it.name == name }.apply { isAccessible = true }
            return try {
                method.invoke(owner, *args)
            } catch (error: InvocationTargetException) {
                throw error.targetException
            }
        }

        private fun field(owner: Ocr, name: String): Any =
            checkNotNull(Ocr::class.java.getDeclaredField(name).apply { isAccessible = true }.get(owner))

        private fun tensorField(tensor: Any, name: String): Any =
            checkNotNull(tensor.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(tensor))

        private fun inverseBitmap(source: Bitmap, pixels: IntArray, verify: IntArray): Bitmap {
            val result = own(
                Bitmap.createBitmap(
                    48,
                    48,
                    Bitmap.Config.ARGB_8888,
                    source.hasAlpha(),
                    checkNotNull(source.colorSpace),
                ),
            )
            result.density = source.density
            result.setPremultiplied(source.isPremultiplied)
            result.setPixels(pixels, 0, 48, 0, 0, 48, 48)
            result.getPixels(verify, 0, 48, 0, 0, 48, 48)
            check(verify.contentEquals(pixels) && verify.all { it ushr 24 == 255 })
            same(bitmapEvidence(source).getJSONObject("metadata"), bitmapEvidence(result).getJSONObject("metadata"))
            return result
        }

        private fun rawView(bitmap: Bitmap, pixels: IntArray): JSONObject {
            val packed = own(ByteArray(9216))
            val buffer = ByteBuffer.wrap(packed).order(ByteOrder.LITTLE_ENDIAN)
            pixels.forEach { buffer.putInt(it) }
            return JSONObject().put("bitmap", bitmapEvidence(bitmap)).put(
                "logicalArgb32Le",
                JSONObject().put("encoding", "LOGICAL_GETPIXELS_ARGB32_LE").put("bytes", packed.size)
                    .put("sha256", sha(packed)).put("base64", Base64.encodeToString(packed, Base64.NO_WRAP)),
            )
        }

        private fun topKPayload(result: OcrCtcTopKDiagnosticResult) = JSONObject()
            .put("steps", result.steps).put("vocabularySize", result.vocabularySize).put("k", result.k)
            .put("ids", JSONArray(result.ids.toList())).put("logp", JSONArray(result.logp.map { it.toDouble() }))
            .put("logpFloat32Bits", JSONArray(result.logp.map { it.toRawBits() }))
            .put("blankLogp", JSONArray(result.blankLogp.map { it.toDouble() }))
            .put("blankLogpFloat32Bits", JSONArray(result.blankLogp.map { it.toRawBits() }))
            .put("greedyIds", JSONArray(result.greedyIds.toList()))
            .put("greedyLogp", JSONArray(result.greedyLogp.map { it.toDouble() }))
            .put("greedyLogpFloat32Bits", JSONArray(result.greedyLogp.map { it.toRawBits() }))

        @Suppress("UNCHECKED_CAST")
        suspend fun collect(sourceRow: JSONObject, v: Bitmap, h: Bitmap, owner: Ocr, config: OcrConfig) {
            currentCoroutineContext().ensureActive()
            check(config.textHeight == 48 && config.stripPad == 4 && config.useBicubic)
            check(config.horizontalContextPolicy == HorizontalOcrContextPolicy.GUARDED_32)
            payload.put("configuration", parameters(config))
            val originalV = bitmapEvidence(v)
            val originalH = bitmapEvidence(h)
            check(v.width == 48 && v.height == 48 && h.width == 48 && h.height == 48)
            val originals = sourceRow.getJSONArray("rawRecognitions")
            check(originals.length() == 2 && sourceRow.getBoolean("rawObservationRequested"))
            check(originals.getJSONObject(0).getString("arm") == "ACTUAL_V")
            check(originals.getJSONObject(1).getString("arm") == "CW90_PIXEL_H_VIEW")
            val arms = JSONArray()
            val row = JSONObject().put("componentId", sourceRow.getInt("componentId"))
                .put("sourceQuadFloatBits", sourceRow.getJSONArray("sourceQuadFloatBits"))
                .put("configuredPrimarySourceRead", sourceRow.getJSONObject("configuredPrimarySourceRead"))
                .put("normalVBitmap", originalV).put("normalHBitmap", originalH)
                .put("arms", arms).put("collectionComplete", false)
            components.put(row)
            val thread = Thread.currentThread().id
            val handle = field(owner, "ncnnHandle") as Long
            val threads = field(owner, "threads") as Int
            val dictionary = field(owner, "dictionary") as List<String>
            val pe = (
                Ocr::class.java.getDeclaredField("PE" + '$' + "delegate").apply { isAccessible = true }
                    .get(null) as Lazy<*>
                ).value as FloatArray
            check(handle != 0L && threads > 0 && dictionary.isNotEmpty())
            row.put("actualOwnerThreads", threads).put("actualAlphabetSize", dictionary.size)
                .put("sameOwnerHandleRetained", false)
            val vp = own(IntArray(2304)).also { v.getPixels(it, 0, 48, 0, 0, 48, 48) }
            val hp = own(IntArray(2304)).also { h.getPixels(it, 0, 48, 0, 0, 48, 48) }
            check(vp.all { it ushr 24 == 255 } && hp.all { it ushr 24 == 255 })
            val inverseVp = own(IntArray(2304) { vp[it] xor 0x00FFFFFF })
            val inverseHp = own(IntArray(2304) { hp[it] xor 0x00FFFFFF })
            check(
                (0 until 2304).all {
                    (inverseVp[it] xor 0x00FFFFFF) == vp[it] && (inverseHp[it] xor 0x00FFFFFF) == hp[it] &&
                        inverseVp[it] ushr 24 == vp[it] ushr 24 && inverseHp[it] ushr 24 == hp[it] ushr 24
                },
            )
            val verify = own(IntArray(2304))
            val inverseV = inverseBitmap(v, inverseVp, verify)
            val inverseH = inverseBitmap(h, inverseHp, verify)
            row.put("inverseV", rawView(inverseV, inverseVp)).put("inverseH", rawView(inverseH, inverseHp))
                .put("inversePixelsVerified", 4608).put("inverseRoundTripPixels", 4608)
            for ((name, bitmap, reused) in listOf(
                Triple("NORMAL_V", v, originals.getJSONObject(0)),
                Triple("NORMAL_H", h, originals.getJSONObject(1)),
                Triple("INVERTED_V", inverseV, null),
                Triple("INVERTED_H", inverseH, null),
            )) {
                currentCoroutineContext().ensureActive()
                val arm = JSONObject().put("arm", name).put("rawReusedFromSameRunSquare", reused != null)
                    .put("topKInvocationStarted", false).put("topKInvocationCompleted", false)
                    .put("existingApiReportedRcMinus5", false).put("rawVsTopKSeparateForwardExact", false)
                arms.put(arm)
                val tensor = checkNotNull(invoke(owner, "stripToChwWithMargin", bitmap, 32))
                val chw = own(tensorField(tensor, "chw") as FloatArray)
                check(tensorField(tensor, "w") == 80 && tensorField(tensor, "h") == 48 && chw.size == 11520)
                check(chw.all { it.isFinite() && it in -1f..1f })
                check(
                    (0 until 3).all { channel ->
                        (0 until 48).all { y ->
                            (48 until 80).all { x -> chw[channel * 3840 + y * 80 + x].toRawBits() == 1f.toRawBits() }
                        }
                    },
                )
                val tensorSha = diagnosticFloatSha(chw)
                val raw: JSONObject
                if (reused != null) {
                    check(reused.getString("chwFloat32LeSha256") == tensorSha)
                    raw = JSONObject(reused.toString())
                    normalReused++
                } else {
                    rawStarted++
                    val started = System.nanoTime()
                    val prediction = invoke(owner, "infer", tensor) as Pair<String, Float>
                    val elapsed = System.nanoTime() - started
                    rawCompleted++
                    currentCoroutineContext().ensureActive()
                    check(
                        prediction.first.length <= 4096 && prediction.second.isFinite() && prediction.second in 0f..1f,
                    )
                    check(diagnosticFloatSha(chw) == tensorSha)
                    raw = JSONObject().put("arm", if (name == "INVERTED_V") "ACTUAL_V" else "CW90_PIXEL_H_VIEW")
                        .put("rawText", prediction.first).put("rawUtf16Length", prediction.first.length)
                        .put("rawProbabilityBits", prediction.second.toRawBits()).put("rawScope", rawScope)
                        .put("tensorWidth", 80).put("tensorHeight", 48).put("rightWhiteMargin", 32)
                        .put("configuredUnsharp", config.ocrUnsharp).put("chwFloat32LeSha256", tensorSha)
                        .put("chwPreservedAcrossPrivateInfer", true).put("privateInferOrdinal", rawCompleted)
                        .put("privateInferElapsedNanos", elapsed)
                }
                arm.put("raw", raw).put("tensorShaExactWithRaw", true)
                check(
                    diagnosticFloatSha(chw) == tensorSha && Thread.currentThread().id == thread &&
                        field(owner, "ncnnHandle") == handle,
                )
                check(topKStepsStarted + 19 <= 2048 && pe.size >= 19 * 320)
                currentCoroutineContext().ensureActive()
                topKStarted++
                topKStepsStarted += 19
                arm.put("topKInvocationStarted", true).put("topKOrdinal", topKStarted)
                val started = System.nanoTime()
                val result = try {
                    NcnnBackend.ocrCtcTopKDiagnostic(handle, chw, 80, 48, pe, 19, threads)
                } catch (error: Throwable) {
                    arm.put("topKFailureClass", error.javaClass.name)
                        .put(
                            "existingApiReportedRcMinus5",
                            error is IllegalStateException && error.message == topKNumericGuardMessage,
                        )
                    throw error
                }
                topKCompleted++
                topKStepsCompleted += result.steps
                listOf(result.ids, result.logp, result.blankLogp, result.greedyIds, result.greedyLogp).forEach {
                    own(it)
                }
                arm.put("topKInvocationCompleted", true).put("topKApiElapsedNanos", System.nanoTime() - started)
                currentCoroutineContext().ensureActive()
                arm.put("topK", topKPayload(result))
                check(result.steps == 19 && result.k == 8 && result.vocabularySize == dictionary.size)
                check(result.ids.all { it in dictionary.indices } && result.greedyIds.all { it in dictionary.indices })
                check(
                    result.logp.all { it.isFinite() } && result.blankLogp.all { it.isFinite() } &&
                        result.greedyLogp.all { it.isFinite() },
                )
                val collapse = Ocr.Companion::class.java.declaredMethods.single { it.name.startsWith("ctcCollapse") }
                    .apply { isAccessible = true }
                val decoded = try {
                    collapse.invoke(
                        Ocr.Companion,
                        result.greedyIds,
                        result.greedyLogp,
                        19,
                        dictionary,
                    ) as Pair<String, Float>
                } catch (error: InvocationTargetException) {
                    throw error.targetException
                }
                val sameRaw = decoded.first == raw.getString("rawText") &&
                    decoded.second.toRawBits() == raw.getInt("rawProbabilityBits")
                arm.put(
                    "topKDecode",
                    JSONObject().put("rawText", decoded.first)
                        .put(
                            "rawUtf16Length",
                            decoded.first.length,
                        ).put("rawProbabilityBits", decoded.second.toRawBits())
                        .put("greedyBlankSteps", result.greedyIds.count { it == 0 }),
                )
                    .put("topKFiniteShapeAlphabetAndIdsVerified", true).put("rawVsTopKSeparateForwardExact", sameRaw)
                    .put("chwPreservedAfterTopK", diagnosticFloatSha(chw) == tensorSha)
                check(sameRaw && diagnosticFloatSha(chw) == tensorSha)
                check(Thread.currentThread().id == thread && field(owner, "ncnnHandle") == handle)
            }
            for ((bitmap, pixels) in listOf(v to vp, h to hp, inverseV to inverseVp, inverseH to inverseHp)) {
                bitmap.getPixels(verify, 0, 48, 0, 0, 48, 48)
                check(verify.contentEquals(pixels))
            }
            same(originalV, bitmapEvidence(v))
            same(originalH, bitmapEvidence(h))
            same(row.getJSONObject("inverseV").getJSONObject("bitmap"), bitmapEvidence(inverseV))
            same(row.getJSONObject("inverseH").getJSONObject("bitmap"), bitmapEvidence(inverseH))
            row.put("borrowedNormalViewsAndOwnedInverseViewsPreserved", true)
                .put("sameOwnerHandleRetained", true).put("collectionComplete", true)
        }

        fun requireCollected(eligible: Int) {
            check(eligible > 0 && components.length() == eligible && normalReused == eligible * 2)
            check(rawStarted == eligible * 2 && rawCompleted == rawStarted)
            check(
                topKStarted == eligible * 4 && topKCompleted == topKStarted &&
                    topKStepsStarted == eligible * 76 && topKStepsCompleted == topKStepsStarted,
            )
            check(arraysCreated == eligible * 31 && bitmapsCreated == eligible * 2)
            payload.put("eligibleSquareCount", eligible)
            complete = true
        }

        fun close() {
            var failure: Throwable? = null
            for (item in owned.keys.toList()) {
                try {
                    when (item) {
                        is IntArray -> item.fill(0)
                        is FloatArray -> item.fill(0f)
                        is ByteArray -> item.fill(0)
                        is Bitmap -> if (!item.isRecycled) item.recycle()
                        else -> error("UNSUPPORTED_FACTORIAL_RESOURCE")
                    }
                    owned.remove(item)
                    if (item is Bitmap) bitmapsRecycled++ else arraysCleared++
                } catch (error: Throwable) {
                    if (failure == null) {
                        failure = error
                    } else if (failure !== error) {
                        failure.addSuppressed(error)
                    }
                }
            }
            resourcesReleased = owned.isEmpty() && arraysCreated == arraysCleared && bitmapsCreated == bitmapsRecycled
            if (!resourcesReleased) {
                val error = IllegalStateException("FACTORIAL_RESOURCE_RELEASE_NOT_PROVEN")
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
            failure?.let { throw it }
        }

        fun finish(ok: Boolean) {
            payload.put("collectionComplete", complete).put("resourcesReleased", resourcesReleased)
                .put("passed", ok && complete && resourcesReleased)
                .put(
                    "counts",
                    JSONObject().put("sameRunNormalRawReused", normalReused)
                        .put(
                            "additionalPrivateInferStarted",
                            rawStarted,
                        ).put("additionalPrivateInferCompleted", rawCompleted)
                        .put("ocrCtcApiEntriesDerivedFromCompletedAdditionalRaw", rawCompleted)
                        .put("topKApiStarted", topKStarted).put("topKApiCompleted", topKCompleted)
                        .put("topKCtcStepsStarted", topKStepsStarted).put("topKCtcStepsCompleted", topKStepsCompleted)
                        .put(
                            "ownedPrimitiveArraysCreated",
                            arraysCreated,
                        ).put("ownedPrimitiveArraysCleared", arraysCleared)
                        .put("ownedBitmapsCreated", bitmapsCreated).put("ownedBitmapsRecycled", bitmapsRecycled),
                )
        }
    }

    private data class MaskComponent(
        val id: Int,
        val pixels: Int,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val boundaryContact: Boolean,
        val outsideSeedPixels: Int,
    )

    private fun maskContains(quad: List<Pt>, x: Double, y: Double): Boolean {
        var positive = false
        var negative = false
        for (i in quad.indices) {
            val a = quad[i]
            val b = quad[(i + 1) % 4]
            val cross = (b.x.toDouble() - a.x) * (y - a.y) - (b.y.toDouble() - a.y) * (x - a.x)
            if (cross > 1e-8) positive = true
            if (cross < -1e-8) negative = true
            if (positive && negative) return false
        }
        return true
    }

    /** Binary segmentation support is a localization hint, never a glyph or textness oracle. */
    private fun maskComponents(
        pixels: IntArray,
        width: Int,
        height: Int,
        quad: List<Pt>,
        labels: IntArray,
        queue: IntArray,
        cap: Int = REDETECT_CAP,
    ): List<MaskComponent> {
        check(width > 0 && height > 0 && width.toLong() * height <= 1_048_576L)
        check(pixels.size == width * height && labels.size == pixels.size && queue.size == pixels.size)
        check(pixels.all { it == -1 || it == -0x1000000 }) { "OPAQUE_BINARY_MASK_REQUIRED" }
        check(quad.size == 4 && quad.all { it.x.isFinite() && it.y.isFinite() })
        val turns = quad.indices.map { i ->
            val a = quad[i]
            val b = quad[(i + 1) % 4]
            val c = quad[(i + 2) % 4]
            (b.x.toDouble() - a.x) * (c.y.toDouble() - b.y) -
                (b.y.toDouble() - a.y) * (c.x.toDouble() - b.x)
        }
        check(turns.all { it > 1e-8 } || turns.all { it < -1e-8 }) { "CONVEX_MASK_QUAD_REQUIRED" }
        labels.fill(0)
        queue.fill(0)
        for (i in pixels.indices) if (pixels[i] == -1) labels[i] = -1
        val result = ArrayList<MaskComponent>()
        for (seed in pixels.indices) {
            if (labels[seed] != -1 || !maskContains(quad, seed % width + .5, seed / width + .5)) continue
            check(result.size < cap) { "MASK_COMPONENT_OVERFLOW_NO_TRUNCATION" }
            val id = result.size + 1
            var head = 0
            var tail = 1
            var x0 = width
            var y0 = height
            var x1 = 0
            var y1 = 0
            var boundary = false
            var outside = 0
            queue[0] = seed
            labels[seed] = id
            while (head < tail) {
                val pixel = queue[head++]
                val x = pixel % width
                val y = pixel / width
                if (!maskContains(quad, x + .5, y + .5)) outside++
                x0 = minOf(x0, x)
                y0 = minOf(y0, y)
                x1 = maxOf(x1, x + 1)
                y1 = maxOf(y1, y + 1)
                if (x == 0 || y == 0 || x == width - 1 || y == height - 1) boundary = true
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nx = x + dx
                        val ny = y + dy
                        if (nx !in 0 until width || ny !in 0 until height) continue
                        val adjacent = ny * width + nx
                        if (labels[adjacent] == -1) {
                            labels[adjacent] = id
                            queue[tail++] = adjacent
                        }
                    }
                }
            }
            result += MaskComponent(id, tail, x0, y0, x1, y1, boundary, outside)
        }
        check(result.sumOf { it.pixels } == labels.count { it > 0 })
        check(
            labels.indices.none {
                labels[it] == -1 && maskContains(quad, it % width + .5, it / width + .5)
            },
        )
        return result
    }

    private inner class PendingMaskComponents(
        report: JSONObject,
        private val polarity: Boolean = false,
        private val squareExtra: PendingSquareOrientation? = null,
    ) {
        private val rows = JSONArray()
        private val recognitions = JSONArray()
        private val payload = JSONObject().put("schemaVersion", 1).put("requested", true)
            .put("planningInputs", "ORIGINAL_BINARY_MASK_AND_SAVED_BLANK_SEED_QUAD_ONLY")
            .put("connectivity", 8).put("coordinateRule", "PIXEL_CENTERS_EXCLUSIVE_BBOX")
            .put("componentGrowthScope", "ADAPTIVE_WINDOW_UNTIL_SEEDED_COMPONENTS_CLOSE")
            .put("windowMarginsFromOriginalUnion", "0,16,32,64,...; bounded before allocation")
            .put("semanticSelectionOrMergeOrRowSplit", false).put("candidatePadding", 0)
            .put("glyphCoverageOrTextnessProven", false).put("parentCompletionPromoted", false)
            .put("productionApplied", false).put("expectedTextPassedToPlannerOrModel", false)
            .put("heldLinesSelectedAsMaskCandidates", 0).put("successfulLinesSelectedAsMaskCandidates", 0)
            .put(
                "counterScope",
                if (polarity) {
                    "Baseline public trace unchanged; paired same-owner configured-pad private primaries"
                } else {
                    "Baseline public trace unchanged; one same-owner configured-pad private primary"
                },
            )
            .put("publicRecoveryExecuted", false).put("additionalPrimaryTraceCaptured", false)
            .put("additionalNativeForwardCountMeasured", false)
            .put("resourceScope", "Explicit mask diagnostic arrays and bitmap; helper JSON/hash internals excluded")
            .put("lines", rows).put("recognitions", recognitions).put("passed", false)
        private val owned = IdentityHashMap<Any, Unit>()
        private var arraysCreated = 0
        private var arraysCleared = 0
        private var bitmapsCreated = 0
        private var bitmapsRecycled = 0
        private var primaryStarted = 0
        private var primaryCompleted = 0
        private var totalPixels = 0L
        private var totalComponents = 0
        private var complete = false
        private var mask: Bitmap? = null
        private var maskEvidence: JSONObject? = null
        var resourcesReleased = false
            private set

        init {
            if (polarity) {
                payload.put("polarityComparisonRequested", true)
                    .put("armOrder", JSONArray(listOf("NORMAL", "INVERTED")))
                    .put("fixedSourceGeometryAndConfiguration", true)
                    .put("bestArmSelectionPerformed", false)
            }
            report.put("maskComponentDiagnostics", payload)
        }

        private fun <T : Any> own(value: T): T {
            check(value is IntArray || value is ByteArray || value is Bitmap)
            check(owned.put(value, Unit) == null)
            if (value is Bitmap) bitmapsCreated++ else arraysCreated++
            return value
        }

        private fun release(value: Any) {
            check(owned.containsKey(value))
            when (value) {
                is IntArray -> value.fill(0)
                is ByteArray -> value.fill(0)
                is Bitmap -> if (!value.isRecycled) value.recycle()
                else -> error("UNSUPPORTED_MASK_RESOURCE")
            }
            owned.remove(value)
            if (value is Bitmap) bitmapsRecycled++ else arraysCleared++
        }

        private fun neutralChecks(): Int {
            val pixels = own(IntArray(400) { -0x1000000 })
            val labels = own(IntArray(400))
            val queue = own(IntArray(400))
            val quad = listOf(Pt(1f, 1f), Pt(19f, 1f), Pt(19f, 19f), Pt(1f, 19f))
            fun scan(cap: Int = REDETECT_CAP) = maskComponents(pixels, 20, 20, quad, labels, queue, cap)
            try {
                for (y in 3..5) for (x in 3..5) pixels[y * 20 + x] = -1
                for (y in 10..12) for (x in 11..14) pixels[y * 20 + x] = -1
                val two = scan()
                check(two.map { it.pixels } == listOf(9, 12))
                check(two[0].left == 3 && two[0].right == 6 && two[1].bottom == 13)
                check(two.none { it.boundaryContact || it.outsideSeedPixels != 0 } && pixels.count { it == -1 } == 21)
                check(runCatching { scan(1) }.exceptionOrNull() is IllegalStateException)
                pixels.fill(-0x1000000)
                check(scan().isEmpty())
                pixels[84] = -1
                pixels[105] = -1
                check(scan().single().pixels == 2)
                pixels.fill(-0x1000000)
                pixels[81] = -1
                pixels[80] = -1
                check(scan().single().let { it.outsideSeedPixels == 1 && it.boundaryContact && it.pixels == 2 })
                pixels[0] = 0
                check(runCatching { scan() }.exceptionOrNull() is IllegalStateException)
                return 8
            } finally {
                release(pixels)
                release(labels)
                release(queue)
            }
        }

        @Suppress("UNCHECKED_CAST")
        private fun sourceReads(owner: Ocr, quad: List<Pt>, source: Bitmap): JSONArray {
            fun invoke(name: String, vararg arguments: Any?): Any? {
                val method = Ocr::class.java.declaredMethods.single { it.name == name }.apply { isAccessible = true }
                return try {
                    method.invoke(owner, *arguments)
                } catch (error: InvocationTargetException) {
                    throw error.targetException
                }
            }
            val reads = JSONArray()
            for (pad in listOf(4, 8, 12)) {
                val expanded = invoke("expandQuad", quad, pad, source.width, source.height) as List<Pt>
                val sorted = invoke("sortPnts", expanded) as Pair<List<Pt>, Boolean>
                val ordered = sorted.first
                val x0 = (floor(ordered.minOf { it.x }.toDouble()).toInt() - 2).coerceAtLeast(0)
                val y0 = (floor(ordered.minOf { it.y }.toDouble()).toInt() - 2).coerceAtLeast(0)
                val x1 = (kotlin.math.ceil(ordered.maxOf { it.x }.toDouble()).toInt() + 2)
                    .coerceAtMost(source.width - 1) + 1
                val y1 = (kotlin.math.ceil(ordered.maxOf { it.y }.toDouble()).toInt() + 2)
                    .coerceAtMost(source.height - 1) + 1
                val packed = own(ByteArray(32))
                try {
                    val buffer = ByteBuffer.wrap(packed).order(ByteOrder.LITTLE_ENDIAN)
                    bits(ordered).forEach { buffer.putInt(it) }
                    reads.put(
                        JSONObject().put("stripPad", pad)
                            .put("orderedQuadFloatBits", JSONArray(bits(ordered)))
                            .put("orderedQuadSha256", sha(packed)).put("vertical", sorted.second)
                            .put("sourceReadHalfOpen", JSONArray(listOf(x0, y0, x1, y1))),
                    )
                } finally {
                    release(packed)
                }
            }
            return reads
        }

        /** A larger recovery crop would read a held line; observe only the unchanged primary body. */
        private suspend fun primary(
            owner: Ocr,
            source: Bitmap,
            line: TextLine,
            config: OcrConfig,
            invertSource: Boolean,
            prediction: (String, Float, List<Pt>) -> Unit,
        ): Boolean = suspendCoroutineUninterceptedOrReturn { continuation ->
            val method = Ocr::class.java.declaredMethods.single {
                it.name == "recognizeOneFromSource"
            }.apply { isAccessible = true }
            check(method.parameterCount == 9)
            try {
                method.invoke(
                    owner, source, line, config.useBicubic, 4, true, null, invertSource, prediction, continuation,
                )
            } catch (error: InvocationTargetException) {
                throw error.targetException
            }
        }

        suspend fun collect(
            encoded: ByteArray,
            source: Bitmap,
            progress: PageProgress,
            owner: Ocr,
            trace: OcrSelectionDiagnostics,
            config: OcrConfig,
        ) {
            check(config.stripPad == 4 && config.textHeight == 48)
            if (polarity) check(config.useBicubic) { "PAIRED_SOURCE_POLARITY_REQUIRES_UNCHANGED_BICUBIC" }
            payload.put("configuredStripPad", config.stripPad)
                .put("configuredMinProbabilityBits", config.minProb.toRawBits())
                .put("configuredIgnoreBubble", config.ignoreBubble).put("configuredBicubic", config.useBicubic)
                .put("sourceReadHalo", 2).put("inclusiveSourceReadEndConvertedToExclusive", true)
                .put("sourceReadEligibilityScope", "EXECUTED_CONFIGURED_PAD4_PRIMARY_ONLY")
            payload.put("neutralChecksPassed", neutralChecks())
            val before = trace.snapshot()
            payload.put("baselineTraceCalls", before.callCount)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            check(BitmapFactory.decodeByteArray(encoded, 0, encoded.size, bounds) == null)
            check(PageSizeCap.check(bounds.outWidth, bounds.outHeight) == PageSizeCap.Verdict.Ok)
            check(bounds.outWidth == source.width && bounds.outHeight == source.height)
            val decoded = own(checkNotNull(BitmapFactory.decodeByteArray(encoded, 0, encoded.size)))
            mask = decoded
            check(decoded.width == source.width && decoded.height == source.height)
            val evidence = bitmapEvidence(decoded).also { maskEvidence = it }
            payload.put("maskBitmap", evidence).put("encodedMaskSha256", sha(encoded))
            val row = own(IntArray(decoded.width))
            val sourceRow = own(IntArray(source.width))
            try {
                for (y in 0 until decoded.height) {
                    currentCoroutineContext().ensureActive()
                    decoded.getPixels(row, 0, row.size, 0, y, row.size, 1)
                    check(row.all { it == -1 || it == -0x1000000 }) { "FULL_OPAQUE_BINARY_MASK_REQUIRED" }
                    source.getPixels(sourceRow, 0, sourceRow.size, 0, y, sourceRow.size, 1)
                    check(sourceRow.all { it ushr 24 == 255 }) { "OPAQUE_SOURCE_REQUIRED_FOR_PRIVATE_PRIMARY" }
                }
            } finally {
                release(row)
                release(sourceRow)
            }
            payload.put("binaryPixelsValidated", decoded.width.toLong() * decoded.height)
                .put("sourcePixelsVerifiedOpaque", source.width.toLong() * source.height)
            val allLines = progress.regions.flatMap { it.lines }
            check(progress.regions.size <= 128 && allLines.size <= 256)
            for (region in progress.regions.filter { it.state == RegionState.OCR_PENDING }) {
                val points = region.lines.flatMap { it.quad }
                val unionLeft = floor(points.minOf { it.x }.toDouble()).toInt().coerceIn(0, source.width)
                val unionTop = floor(points.minOf { it.y }.toDouble()).toInt().coerceIn(0, source.height)
                val unionRight = (floor(points.maxOf { it.x }.toDouble()).toLong() + 1L)
                    .coerceAtMost(source.width.toLong()).toInt()
                val unionBottom = (floor(points.maxOf { it.y }.toDouble()).toLong() + 1L)
                    .coerceAtMost(source.height.toLong()).toInt()
                for ((lineIndex, saved) in region.lines.withIndex()) {
                    if (saved.text.isNotBlank() || saved.intentionallyKept) continue
                    currentCoroutineContext().ensureActive()
                    val windows = JSONArray()
                    val lineRow = JSONObject().put("regionId", region.id).put("lineIndex", lineIndex)
                        .put("sourceQuadFloatBits", JSONArray(bits(saved.quad)))
                        .put("unionLeft", unionLeft).put("unionTop", unionTop)
                        .put("unionRightExclusive", unionRight).put("unionBottomExclusive", unionBottom)
                        .put("scanWindows", windows)
                    rows.put(lineRow)
                    var margin = 0
                    var finished = false
                    while (!finished) {
                        currentCoroutineContext().ensureActive()
                        val left = (unionLeft - margin).coerceAtLeast(0)
                        val top = (unionTop - margin).coerceAtLeast(0)
                        val right = (unionRight + margin).coerceAtMost(source.width)
                        val bottom = (unionBottom + margin).coerceAtMost(source.height)
                        val width = right - left
                        val height = bottom - top
                        val area = width.toLong() * height
                        check(width >= 2 && height >= 2 && area <= 1_048_576L)
                        check(totalPixels + area <= 2_097_152L)
                        totalPixels += area
                        val pixels = own(IntArray(area.toInt()))
                        val labels = own(IntArray(area.toInt()))
                        val queue = own(IntArray(area.toInt()))
                        try {
                            decoded.getPixels(pixels, 0, width, left, top, width, height)
                            val local = saved.quad.map { Pt(it.x - left, it.y - top) }
                            val components = maskComponents(pixels, width, height, local, labels, queue)
                            val touchesWindow = components.any { it.boundaryContact }
                            windows.put(
                                JSONObject().put("margin", margin).put("left", left).put("top", top)
                                    .put("width", width).put("height", height).put("components", components.size)
                                    .put("supportPixels", components.sumOf { it.pixels })
                                    .put("outsideSeedQuadPixels", components.sumOf { it.outsideSeedPixels })
                                    .put("boundaryContact", touchesWindow),
                            )
                            if (touchesWindow &&
                                (left > 0 || top > 0 || right < source.width || bottom < source.height)
                            ) {
                                margin = if (margin == 0) 16 else Math.multiplyExact(margin, 2)
                                continue
                            }
                            finished = true
                            totalComponents += components.size
                            check(totalComponents <= REDETECT_CAP)
                            val entries = JSONArray()
                            lineRow.put("left", left).put("top", top).put("width", width).put("height", height)
                                .put("observedSupportPixels", components.sumOf { it.pixels })
                                .put("seedSupportPixels", components.sumOf { it.pixels - it.outsideSeedPixels })
                                .put("rawComponentCount", components.size).put("components", entries)
                            val protectedLines = allLines.filter { it !== saved }
                            for (component in components) {
                                val x0 = component.left + left
                                val y0 = component.top + top
                                val x1 = component.right + left
                                val y1 = component.bottom + top
                                val cropWidth = x1 - x0
                                val cropHeight = y1 - y0
                                val support = own(ByteArray(cropWidth * cropHeight))
                                var foreign = 0
                                var overlap = 0
                                var boxOverlap = 0
                                val nearbyProtected = protectedLines.filter {
                                    it.quad.minOf { p -> p.x } < x1 && it.quad.maxOf { p -> p.x } > x0 &&
                                        it.quad.minOf { p -> p.y } < y1 && it.quad.maxOf { p -> p.y } > y0
                                }
                                try {
                                    for (y in component.top until component.bottom) {
                                        for (x in component.left until component.right) {
                                            val index = y * width + x
                                            val protectedPixel = nearbyProtected.any {
                                                maskContains(it.quad, x + left + .5, y + top + .5)
                                            }
                                            if (protectedPixel) boxOverlap++
                                            if (labels[index] == component.id) {
                                                support[(y - component.top) * cropWidth + x - component.left] = 1
                                                if (protectedPixel) overlap++
                                            } else if (pixels[index] == -1) {
                                                foreign++
                                            }
                                        }
                                    }
                                    val reasons = mutableListOf<String>()
                                    if (component.pixels < 6 || cropWidth < 2 ||
                                        cropHeight < 2
                                    ) {
                                        reasons += "SMALL_SUPPORT"
                                    }
                                    if (component.boundaryContact) reasons += "GROUP_ROI_BOUNDARY"
                                    if (overlap != 0) reasons += "OTHER_SAVED_LINE_SUPPORT_OVERLAP"
                                    if (boxOverlap != 0) reasons += "OTHER_SAVED_LINE_BOX_OVERLAP"
                                    if (foreign != 0) reasons += "FOREIGN_MASK_IN_BBOX"
                                    val inputWidthBound = kotlin.math.ceil(
                                        (maxOf(cropWidth, cropHeight).toDouble() + 24) /
                                            minOf(cropWidth, cropHeight) * 48,
                                    ).toInt() + 33
                                    if (inputWidthBound > 8199) reasons += "OCR_WIDTH_UPPER_BOUND"
                                    val quad = listOf(
                                        Pt(x0.toFloat(), y0.toFloat()),
                                        Pt(x1.toFloat(), y0.toFloat()),
                                        Pt(x1.toFloat(), y1.toFloat()),
                                        Pt(x0.toFloat(), y1.toFloat()),
                                    )
                                    val reads = sourceReads(owner, quad, source)
                                    fun readOverlap(readIndex: Int): Boolean {
                                        val box = reads.getJSONObject(readIndex).getJSONArray("sourceReadHalfOpen")
                                        return protectedLines.any {
                                            it.quad.minOf { p -> p.x } < box.getInt(2) &&
                                                it.quad.maxOf { p -> p.x } > box.getInt(0) &&
                                                it.quad.minOf { p -> p.y } < box.getInt(3) &&
                                                it.quad.maxOf { p -> p.y } > box.getInt(1)
                                        }
                                    }
                                    val primaryReadOverlap = readOverlap(0)
                                    val recoveryReadOverlap = (1 until reads.length()).any(::readOverlap)
                                    if (primaryReadOverlap) reasons += "POTENTIAL_PRIMARY_SOURCE_READ_OVERLAP"
                                    val entry = JSONObject().put("componentId", component.id)
                                        .put("supportPixels", component.pixels).put("left", x0).put("top", y0)
                                        .put("rightExclusive", x1).put("bottomExclusive", y1)
                                        .put("supportGridU8Sha256", sha(support))
                                        .put("sourceQuadFloatBits", JSONArray(bits(quad)))
                                        .put("inheritedScoreBits", saved.score.toRawBits())
                                        .put("inheritedDirection", saved.direction).put("scoreIsNewConfidence", false)
                                        .put("boundaryContact", component.boundaryContact)
                                        .put("outsideSeedQuadPixels", component.outsideSeedPixels)
                                        .put("otherSavedLineSupportPixels", overlap)
                                        .put("otherSavedLineBoxPixels", boxOverlap)
                                        .put("ocrInputWidthConservativeUpperBound", inputWidthBound)
                                        .put("configuredRecoverySourceReads", reads)
                                        .put("sourceReadOverlapsOtherSavedQuadBboxes", primaryReadOverlap)
                                        .put("nonExecutedRecoveryReadOverlapsOtherSavedQuadBboxes", recoveryReadOverlap)
                                        .put("foreignMaskPixelsInBox", foreign).put("rejections", JSONArray(reasons))
                                        .put("ocrObservationEligible", reasons.isEmpty())
                                        .put("solidMaskIsNotTextnessProof", true)
                                    entries.put(entry)
                                    squareExtra?.plan(entry, quad, reads, reasons)
                                    if (reasons.isNotEmpty()) continue
                                    val pairStart = primaryCompleted
                                    for (invertSource in if (polarity) listOf(false, true) else listOf(false)) {
                                        currentCoroutineContext().ensureActive()
                                        val line = TextLine(quad, saved.score).apply { direction = saved.direction }
                                        val witness = NativeLineWitness(line)
                                        var predicted: JSONObject? = null
                                        check(primaryStarted < REDETECT_CAP * 2)
                                        primaryStarted++
                                        val start = System.nanoTime()
                                        val kept =
                                            primary(owner, source, line, config, invertSource) {
                                                    text,
                                                    probability,
                                                    ordered,
                                                ->
                                                check(predicted == null && probability.isFinite())
                                                check(
                                                    bits(ordered) ==
                                                        reads.getJSONObject(0).getJSONArray("orderedQuadFloatBits")
                                                            .let { value ->
                                                                (0 until value.length()).map(value::getInt)
                                                            },
                                                )
                                                predicted =
                                                    JSONObject().put("text", text).put("utf16Length", text.length)
                                                        .put("probabilityBits", probability.toRawBits())
                                                        .put("orderedSourceQuadFloatBits", JSONArray(bits(ordered)))
                                            }
                                        val elapsed = System.nanoTime() - start
                                        primaryCompleted++
                                        val actual = trace.snapshot()
                                        requireTrace(actual, REDETECT_CAP * 2, 8192)
                                        check(actual == before)
                                        check(witness.geometryPreserved())
                                        check(line.translatedText.isEmpty())
                                        check(kept || predicted != null)
                                        check(
                                            line.direction ==
                                                if (reads.getJSONObject(0).getBoolean("vertical")) "v" else "h",
                                        )
                                        val recognition = JSONObject().put(
                                            "regionId",
                                            region.id,
                                        ).put("lineIndex", lineIndex)
                                            .put(
                                                "componentId",
                                                component.id,
                                            ).put("sourceQuadFloatBits", JSONArray(bits(quad)))
                                            .put("inheritedScoreBits", saved.score.toRawBits())
                                            .put(
                                                "initialDirection",
                                                saved.direction,
                                            ).put("finalDirection", line.direction)
                                            .put("selectedText", line.text).put("selectedUtf16Length", line.text.length)
                                            .put("intentionallyKept", kept).put("primaryOrdinal", primaryCompleted)
                                            .put("primaryPrediction", predicted ?: JSONObject.NULL)
                                            .put("predictionObserved", predicted != null)
                                            .put(
                                                "predictionScope",
                                                "SELECTED_PRIVATE_PRIMARY_BEFORE_MIN_PROB_GATE_NOT_INFER_RAW",
                                            )
                                            .put("primaryElapsedNanos", elapsed)
                                            .put("elapsedScope", "PRIVATE_PRIMARY_BODY_ONLY")
                                            .put("additionalTraceEventsRecorded", false)
                                        if (polarity) {
                                            recognition.put("arm", if (invertSource) "INVERTED" else "NORMAL")
                                                .put("invertSource", invertSource).put("configuredStripPad", 4)
                                                .put(
                                                    "orderedSourceQuadFloatBits",
                                                    reads.getJSONObject(0).getJSONArray("orderedQuadFloatBits"),
                                                )
                                                .put(
                                                    "sourceReadHalfOpen",
                                                    reads.getJSONObject(0).getJSONArray("sourceReadHalfOpen"),
                                                )
                                                .put("configuredMinProbabilityBits", config.minProb.toRawBits())
                                                .put("configuredBicubic", config.useBicubic)
                                                .put("configuredIgnoreBubble", config.ignoreBubble)
                                        }
                                        recognitions.put(recognition)
                                    }
                                    check(primaryCompleted - pairStart == if (polarity) 2 else 1)
                                } finally {
                                    release(support)
                                }
                            }
                        } finally {
                            release(pixels)
                            release(labels)
                            release(queue)
                        }
                    }
                }
            }
            val after = trace.snapshot()
            requireTrace(after, REDETECT_CAP * 2, 8192)
            check(after == before && primaryStarted == primaryCompleted)
            payload.put("actualTotalTraceCalls", after.callCount)
                .put(
                    "actualTotalTraceInferenceEvents",
                    after.events.count {
                        it.type ==
                            OcrSelectionDiagnostics.EventType.INFER
                    },
                )
                .put("baselineTracePrefixUnchanged", after.events.take(before.events.size) == before.events)
            check(after.events.take(before.events.size) == before.events)
            same(evidence, bitmapEvidence(decoded))
            payload.put("maskBitmapUnmodified", true)
            complete = true
        }

        fun close() {
            var failure: Throwable? = null
            try {
                maskEvidence?.let { expected -> mask?.let { same(expected, bitmapEvidence(it)) } }
            } catch (error: Throwable) {
                failure = error
            }
            for (value in owned.keys.toList()) {
                try {
                    release(value)
                } catch (error: Throwable) {
                    if (failure == null) {
                        failure = error
                    } else if (failure !== error) {
                        failure.addSuppressed(error)
                    }
                }
            }
            resourcesReleased = owned.isEmpty() && arraysCreated == arraysCleared && bitmapsCreated == bitmapsRecycled
            check(resourcesReleased)
            failure?.let { throw it }
        }

        fun finish(ok: Boolean) {
            payload.put("collectionComplete", complete).put("resourcesReleased", resourcesReleased)
                .put("passed", ok && complete && resourcesReleased)
                .put(
                    "counts",
                    JSONObject().put("roiPixelsScanned", totalPixels)
                        .put("rawComponents", totalComponents).put("additionalPublicStarted", 0)
                        .put("additionalPublicCompleted", 0).put("privatePrimaryStarted", primaryStarted)
                        .put("privatePrimaryCompleted", primaryCompleted)
                        .put(
                            "ownedPrimitiveArraysCreated",
                            arraysCreated,
                        ).put("ownedPrimitiveArraysCleared", arraysCleared)
                        .put("ownedBitmapsCreated", bitmapsCreated).put("ownedBitmapsRecycled", bitmapsRecycled),
                )
        }
    }

    /** Bounded, explicitly selected extra forwards; never changes production decoding or candidates. */
    private inner class PendingProbabilityAndCtc(private val report: JSONObject) {
        private val groups = JSONArray()
        private val candidates = JSONArray()
        private val cleanup = JSONObject().put("ownedPrimitiveArraysCleared", false)
            .put("ownedBitmapsRecycled", false).put("allExplicitResourcesReleased", false)
        private val payload = JSONObject().put("schemaVersion", 1).put("requested", true)
            .put("probabilityAndCtcDiagnosticRequested", true)
            .put("detectorGroups", groups).put("ocrCandidates", candidates).put("cleanup", cleanup)
            .put("passed", false).put("productionDecodingChanged", false).put("parentCompletionPromoted", false)
            .put("old212ReferencePassedToModel", false).put("upstreamWholePipelineParityClaimed", false)
            .put("ocrArmNames", JSONArray(listOf("white32", "white16", "black32")))
            .put("ctcInterpretation", "Nominal content T is not a receptive-field or attention causality boundary")
            .put(
                "resourceCounterScope",
                "Explicit extra primitive arrays and bitmaps; helper/hash/JSON/JNI internals and borrowed PE excluded",
            )
        private val owned = IdentityHashMap<Any, Unit>()
        private var arrayCreated = 0
        private var arrayCleared = 0
        private var bitmapCreated = 0
        private var bitmapRecycled = 0
        private var dbStarted = 0
        private var dbReturned = 0
        private var dbValidated = 0
        private var ocrStarted = 0
        private var ocrCompleted = 0
        private var totalDbCells = 0L
        private var capturedDbCells = 0L
        private var totalCtcSteps = 0
        private var completedCtcSteps = 0
        private var cropStarted = 0
        private var cropCompleted = 0
        private var complete = false
        var resourcesReleased = false
            private set

        init {
            report.put("probabilityAndCtcDiagnostics", payload)
        }

        private fun <T : Any> own(value: T): T {
            check(!owned.containsKey(value))
            check(value is FloatArray || value is IntArray || value is ByteArray || value is Bitmap)
            owned[value] = Unit
            if (value is Bitmap) bitmapCreated++ else arrayCreated++
            return value
        }

        private fun release(value: Any) {
            check(owned.containsKey(value))
            when (value) {
                is FloatArray -> value.fill(0f)
                is IntArray -> value.fill(0)
                is ByteArray -> value.fill(0)
                is Bitmap -> if (!value.isRecycled) value.recycle()
                else -> error("UNSUPPORTED_DIAGNOSTIC_RESOURCE")
            }
            owned.remove(value)
            if (value is Bitmap) bitmapRecycled++ else arrayCleared++
        }

        fun detector(
            owner: Detector,
            page: Bitmap,
            config: DetectorConfig,
            regionId: Int,
            expected: List<NativeLineWitness>,
            expectedMask: JSONObject,
        ) {
            val declared = declaredDetectorContext(page, config)
            val width = declared.getInt("inputWidth")
            val height = declared.getInt("inputHeight")
            val area = width.toLong() * height
            check(area in 1..524288L && totalDbCells + area <= 524288L) { "DB_CH0_REPORT_CELL_CAP" }
            val current = report.toString().toByteArray(Charsets.UTF_8)
            try {
                check(current.size.toLong() + ((area * 4 + 2) / 3) * 4 + 512 * 1024 <= MAX_REPORT) {
                    "DB_CH0_REPORT_RESERVE_REQUIRED_BEFORE_PREPROCESS"
                }
            } finally {
                current.fill(0)
            }
            totalDbCells += area
            val thread = Thread.currentThread().id
            val handleField = Detector::class.java.getDeclaredField("ncnnHandle").apply { isAccessible = true }
            val actualHandle = handleField.getLong(owner).also { check(it != 0L) }
            val flavor = Detector::class.java.getDeclaredField("flavor").apply { isAccessible = true }
                .get(owner) as NcnnFlavor
            val input = Detector.preprocess(page, config.dbnetInputSize, config.detectUnsharp)
            own(input.chw)
            val db = own(FloatArray((area * 2).toInt()))
            val mask = own(FloatArray(area.toInt()))
            try {
                check(input.w == width && input.h == height && input.chw.size.toLong() == area * 3)
                check(input.chw.all { it.isFinite() })
                dbStarted++
                val started = System.nanoTime()
                val result = NcnnBackend.detectDbnet(actualHandle, input.chw, width, height, db, mask, flavor)
                val elapsed = System.nanoTime() - started
                dbReturned++
                check(Thread.currentThread().id == thread && handleField.getLong(owner) == actualHandle)
                check(result > 0)
                val mw = result / 10000
                val mh = result % 10000
                check(mw > 0 && mh > 0 && mw.toLong() * mh <= area)
                check(db.all { it.isFinite() } && (0 until mw * mh).all { mask[it].isFinite() })
                dbValidated++
                val raw = own(ByteArray((area * 4).toInt()))
                val ch0 = try {
                    val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until area.toInt()) buffer.putInt(db[i].toRawBits())
                    JSONObject().put("representation", "RAW_FLOAT32_LE_CH0_LOGITS").put("channels", 1)
                        .put("width", width).put("height", height).put("bytes", raw.size)
                        .put("sha256", sha(raw)).put("base64", Base64.encodeToString(raw, Base64.NO_WRAP))
                } finally {
                    release(raw)
                }
                capturedDbCells += area
                val row = JSONObject().put("regionId", regionId).put("dbCh0", ch0)
                    .put(
                        "input",
                        JSONObject().put("width", width).put("height", height)
                            .put("ratioBits", input.ratio.toRawBits())
                            .put("chwFloat32LeSha256", diagnosticFloatSha(input.chw))
                            .put("configuration", project(config.configurationDiagnostics(), DETECTOR_CONFIG_KEYS)),
                    )
                    .put("maskWidth", mw).put("maskHeight", mh).put("nativeForwardElapsedNanos", elapsed)
                    .put("publicSeparateForwardGeometryScoreMaskExact", false)
                    .put("dbCh0IsSeparateFromReturnedSegmentationHead", true)
                pendingAppend(report, groups, row)
                val detection = Detector.postprocess(db, mask, mw, mh, input, page.width, page.height, config)
                check(detection.textMask !== page)
                val returnedMask = own(detection.textMask)
                try {
                    val actual = detection.lines.map(::NativeLineWitness)
                    row.put(
                        "postprocessCandidates",
                        JSONArray(
                            actual.mapIndexed { index, value ->
                                val reason = invalidNativeLine(value.line, page)
                                JSONObject().put("nativeIndex", index).put("quadFloatBits", JSONArray(value.geometry))
                                    .put(
                                        "detectorScoreBits",
                                        value.scoreBits,
                                    ).put("inputDirection", value.line.direction)
                                    .put("valid", reason == null).put("invalidReason", reason ?: JSONObject.NULL)
                            },
                        ),
                    )
                    row.put("nativeCandidateCount", actual.size)
                        .put("rawDbPostprocessMaskEvidence", bitmapEvidence(returnedMask))
                    check(actual.size == expected.size)
                    check(
                        actual.indices.all { index ->
                            actual[index].geometry == expected[index].geometry &&
                                actual[index].scoreBits == expected[index].scoreBits &&
                                actual[index].line.direction == expected[index].line.direction
                        },
                    )
                    same(expectedMask, bitmapEvidence(returnedMask))
                    row.put("publicSeparateForwardGeometryScoreMaskExact", true)
                } finally {
                    release(returnedMask)
                }
            } finally {
                release(input.chw)
                release(db)
                release(mask)
            }
        }

        fun candidate(
            owner: Ocr,
            dictionary: List<String>,
            page: Bitmap,
            regionId: Int,
            nativeIndex: Int,
            native: NativeLineWitness,
            publicLine: TextLine,
            events: List<OcrSelectionDiagnostics.Event>,
            config: OcrConfig,
        ) {
            check(native.line.direction == "h" && publicLine.direction == "h")
            check(config.textHeight == 48 && config.useBicubic && config.ocrUnsharp && config.stripPad == 4)
            val primary = events.single {
                it.type == OcrSelectionDiagnostics.EventType.INFER &&
                    it.role == OcrSelectionDiagnostics.InferRole.PRIMARY
            }
            check(primary.attemptIndex == 0 && primary.actualMargin == 32)
            val probe = OcrDiagnosticProbe(owner, dictionary)
            val variant = OcrDiagnosticVariant("pending-white32", config.stripPad, 32, config.ocrUnsharp)
            cropStarted++
            val (cropped, expanded) = probe.crop(page, native.line.quad, variant)
            cropCompleted++
            check(cropped !== page)
            val strip = own(cropped)
            val stripEvidence = bitmapEvidence(strip)
            check(strip.height == 48 && strip.width in 1..8167)
            val white32Steps = (strip.width + 32) / 4 - 1
            val white16Steps = (strip.width + 16) / 4 - 1
            check(totalCtcSteps + white32Steps * 2 + white16Steps <= 2048) {
                "ALL_THREE_CTC_ARMS_MUST_FIT_BEFORE_TENSOR_ALLOCATION"
            }
            val arms = JSONArray()
            val row = JSONObject().put("regionId", regionId).put("nativeIndex", nativeIndex)
                .put("quadFloatBits", JSONArray(native.geometry)).put("detectorScoreBits", native.scoreBits)
                .put("inputDirection", native.line.direction).put("strip", stripEvidence)
                .put("expandedQuadBits", JSONArray(bits(expanded))).put("expandedQuadOrder", "BEFORE_PRODUCTION_SORT")
                .put("arms", arms).put("stripCreatedOnce", true)
                .put("contentBitsIdenticalAcrossArms", false)
                .put("margin32PublicSeparateForwardRawExact", false)
            pendingAppend(report, candidates, row)
            try {
                val white32 = diagnosticTensor(probe, strip, variant)
                val white16 = diagnosticTensor(probe, strip, variant.copy(name = "pending-white16", rightMargin = 16))
                val black = OcrDiagnosticTensor(own(white32.chw.copyOf()), white32.width, white32.height, null)
                val whiteHash = diagnosticFloatSha(white32.chw)
                for (channel in 0 until 3) {
                    for (y in 0 until black.height) {
                        for (x in strip.width until black.width) {
                            black.chw[channel * black.width * black.height + y * black.width + x] = -1f
                        }
                    }
                }
                val expectedContent = contentSha(white32, strip.width, 1f)
                check(contentSha(white16, strip.width, 1f) == expectedContent)
                check(contentSha(black, strip.width, -1f) == expectedContent)
                for (channel in 0 until 3) {
                    for (y in 0 until strip.height) {
                        for (x in 0 until strip.width) {
                            val original = white32.chw[channel * white32.width * strip.height + y * white32.width + x]
                            val narrow = white16.chw[channel * white16.width * strip.height + y * white16.width + x]
                            val dark = black.chw[channel * black.width * strip.height + y * black.width + x]
                            check(
                                original.toRawBits() == narrow.toRawBits() && original.toRawBits() == dark.toRawBits(),
                            )
                        }
                    }
                }
                check(diagnosticFloatSha(white32.chw) == whiteHash)
                check(primary.inputWidth == white32.width && primary.inputHeight == white32.height)
                check(primary.chwSha256 == whiteHash)
                row.put("contentBitsIdenticalAcrossArms", true)
                    .put("contentFloat32LeSha256", expectedContent).put("publicPrimaryChwExact", true)
                for ((name, tensor, suffix) in listOf(
                    Triple("white32", white32, 1f),
                    Triple("white16", white16, 1f),
                    Triple("black32", black, -1f),
                )) {
                    val arm = JSONObject().put("name", name)
                        .put("rightMargin", tensor.width - strip.width).put("contentWidth", strip.width)
                        .put("suffixFloatBits", suffix.toRawBits())
                        .put("suffixElements", (tensor.width - strip.width) * tensor.height * 3)
                        .put("contentFloat32LeSha256", expectedContent).put("tensor", tensor.json())
                        .put("counterfactualSuffixOnly", name == "black32")
                        .put("sourceWhiteTensorSha256", if (name == "black32") whiteHash else JSONObject.NULL)
                    val started = System.nanoTime()
                    val result = topK(owner, tensor)
                    try {
                        arm.put("topK", topKPayload(result))
                            .put("nativeApiElapsedNanos", System.nanoTime() - started)
                        val decoded = decode(result, dictionary, strip.width / 4 - 1)
                        arm.put("decode", decoded)
                        check(
                            diagnosticFloatSha(tensor.chw) ==
                                arm.getJSONObject("tensor").getString("float32LittleEndianSha256"),
                        )
                        arm.put("tensorInputUnmodifiedAfterForward", true)
                        pendingAppend(report, arms, arm)
                        if (name == "white32") {
                            check(decoded.getString("rawText") == primary.text)
                            check(decoded.getInt("probabilityBits") == primary.probabilityBits)
                            check(decoded.getString("rawText") == publicLine.text)
                            row.put("margin32PublicSeparateForwardRawExact", true)
                        }
                    } finally {
                        listOf(result.ids, result.logp, result.blankLogp, result.greedyIds, result.greedyLogp)
                            .forEach(::release)
                    }
                }
                check(diagnosticFloatSha(white32.chw) == whiteHash)
                same(stripEvidence, bitmapEvidence(strip))
                listOf(white32, white16, black).forEach { tensor ->
                    release(tensor.chw)
                    tensor.production?.let { release(chwArray(it)) }
                }
                row.put("productionWhiteTensorUnmodified", true).put("stripUnmodifiedAcrossArms", true)
            } finally {
                release(strip)
            }
        }

        private fun diagnosticTensor(
            probe: OcrDiagnosticProbe,
            strip: Bitmap,
            variant: OcrDiagnosticVariant,
        ) = probe.tensor(strip, variant).also {
            own(it.chw)
            it.production?.let { production -> own(chwArray(production)) }
        }

        private fun chwArray(value: Any) = value.javaClass.getDeclaredField("chw")
            .apply { isAccessible = true }.get(value) as FloatArray

        private fun contentSha(tensor: OcrDiagnosticTensor, contentWidth: Int, suffix: Float): String {
            check(contentWidth in 1 until tensor.width && tensor.height == 48)
            val raw = own(ByteArray(contentWidth * tensor.height * 3 * 4))
            try {
                val buffer = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
                val area = tensor.width * tensor.height
                for (channel in 0 until 3) {
                    for (y in 0 until tensor.height) {
                        for (x in 0 until tensor.width) {
                            val value = tensor.chw[channel * area + y * tensor.width + x]
                            check(value.isFinite())
                            if (x < contentWidth) {
                                buffer.putInt(value.toRawBits())
                            } else {
                                check(value.toRawBits() == suffix.toRawBits())
                            }
                        }
                    }
                }
                check(!buffer.hasRemaining())
                return sha(raw)
            } finally {
                release(raw)
            }
        }

        private fun ocrField(name: String) = Ocr::class.java.getDeclaredField(name).apply { isAccessible = true }

        private fun topK(owner: Ocr, tensor: OcrDiagnosticTensor): OcrCtcTopKDiagnosticResult {
            val thread = Thread.currentThread().id
            val actualHandle = handle(owner).also { check(it != 0L) }
            val threads = ocrField("threads").getInt(owner)
            val pe = (ocrField("PE" + '$' + "delegate").get(null) as Lazy<*>).value as FloatArray
            val steps = tensor.width / 4 - 1
            check(steps in 1..2048 && totalCtcSteps + steps <= 2048 && steps * 320 <= pe.size)
            totalCtcSteps += steps
            ocrStarted++
            return NcnnBackend.ocrCtcTopKDiagnostic(
                actualHandle,
                tensor.chw,
                tensor.width,
                tensor.height,
                pe,
                steps,
                threads,
            ).also {
                own(it.ids)
                own(it.logp)
                own(it.blankLogp)
                own(it.greedyIds)
                own(it.greedyLogp)
                check(Thread.currentThread().id == thread && handle(owner) == actualHandle)
                ocrCompleted++
                completedCtcSteps += it.steps
            }
        }

        private fun topKPayload(result: OcrCtcTopKDiagnosticResult) = JSONObject()
            .put("steps", result.steps).put("vocabularySize", result.vocabularySize).put("k", result.k)
            .put("layout", "Flat step-major arrays: topK offset = step * k + rank; blank/greedy offset = step")
            .put("ids", JSONArray(result.ids.toList())).put("logp", JSONArray(result.logp.map { it.toDouble() }))
            .put("logpFloat32Bits", JSONArray(result.logp.map { it.toRawBits() }))
            .put("blankLogp", JSONArray(result.blankLogp.map { it.toDouble() }))
            .put("blankLogpFloat32Bits", JSONArray(result.blankLogp.map { it.toRawBits() }))
            .put("greedyIds", JSONArray(result.greedyIds.toList()))
            .put("greedyLogp", JSONArray(result.greedyLogp.map { it.toDouble() }))
            .put("greedyLogpFloat32Bits", JSONArray(result.greedyLogp.map { it.toRawBits() }))

        @Suppress("UNCHECKED_CAST")
        private fun decode(result: OcrCtcTopKDiagnosticResult, dictionary: List<String>, contentT: Int): JSONObject {
            check(result.k == 8 && result.vocabularySize == dictionary.size)
            val text = StringBuilder()
            val runs = JSONArray()
            val emissions = JSONArray()
            var sum = 0.0
            var start = 0
            while (start < result.steps) {
                val id = result.greedyIds[start]
                check(id in dictionary.indices)
                var end = start + 1
                while (end < result.steps && result.greedyIds[end] == id) end++
                val token = dictionary[id]
                val tokenClass = when {
                    id == 0 -> "BLANK"
                    token == "<SP>" || token.all { it.isWhitespace() } -> "SPACE"
                    token.isNotEmpty() && token.all { it.code in 33..126 } -> "ASCII"
                    else -> "OTHER"
                }
                val run = JSONObject().put("startStep", start).put("endExclusive", end).put("id", id)
                    .put("token", token).put("tokenClass", tokenClass).put("emitted", id != 0)
                    .put("firstLogpBits", result.greedyLogp[start].toRawBits())
                    .put("firstBlankLogpBits", result.blankLogp[start].toRawBits())
                    .put("firstMinusBlankBits", (result.greedyLogp[start] - result.blankLogp[start]).toRawBits())
                    .put("startsAtOrBeyondNominalContentT", start >= contentT)
                runs.put(run)
                if (id != 0) {
                    text.append(if (token == "<SP>") " " else token)
                    sum += result.greedyLogp[start]
                    emissions.put(JSONObject(run.toString()).put("ordinal", emissions.length()))
                }
                start = end
            }
            val probability = if (emissions.length() == 0) 0f else exp(sum / emissions.length()).toFloat()
            val collapse = Ocr.Companion::class.java.declaredMethods.single { it.name.startsWith("ctcCollapse") }
                .apply { isAccessible = true }
            val actual = try {
                collapse.invoke(
                    Ocr.Companion,
                    result.greedyIds,
                    result.greedyLogp,
                    result.steps,
                    dictionary,
                ) as Pair<String, Float>
            } catch (error: InvocationTargetException) {
                throw error.targetException
            }
            check(actual.first == text.toString() && actual.second.toRawBits() == probability.toRawBits())
            return JSONObject().put("rawText", text.toString()).put("probabilityBits", probability.toRawBits())
                .put("runs", runs).put("emissions", emissions).put("nominalContentTimeSteps", contentT)
                .put("rank0SameForwardLegacyParity", true).put("productionCollapseParity", true)
                .put("nominalContentBoundaryIsCausalPaddingProof", false)
        }

        fun requireCollected(groupCount: Int, candidateCount: Int) {
            check(groups.length() == groupCount && candidates.length() == candidateCount)
            check(dbStarted == groupCount && dbReturned == dbStarted && dbValidated == dbStarted)
            check(ocrStarted == candidateCount * 3 && ocrCompleted == ocrStarted)
            check(cropStarted == candidateCount && cropCompleted == cropStarted)
            check(capturedDbCells == totalDbCells && completedCtcSteps == totalCtcSteps)
            check(owned.isEmpty() && arrayCreated == arrayCleared && bitmapCreated == bitmapRecycled)
            complete = true
        }

        fun close() {
            var failure: Throwable? = null
            owned.keys.toList().forEach {
                try {
                    release(it)
                } catch (error: Throwable) {
                    if (failure == null) {
                        failure = error
                    } else if (failure !== error) {
                        failure?.addSuppressed(error)
                    }
                }
            }
            cleanup.put("ownedPrimitiveArraysCleared", arrayCreated == arrayCleared)
                .put("ownedBitmapsRecycled", bitmapCreated == bitmapRecycled)
            resourcesReleased = owned.isEmpty() && arrayCreated == arrayCleared && bitmapCreated == bitmapRecycled
            cleanup.put("allExplicitResourcesReleased", resourcesReleased)
            failure?.let { throw it }
            check(resourcesReleased)
        }

        fun finish(success: Boolean) {
            payload.put(
                "counts",
                JSONObject().put("detectorForwardStarted", dbStarted)
                    .put("detectorForwardReturned", dbReturned).put("detectorForwardValidated", dbValidated)
                    .put("ocrTopKForwardStarted", ocrStarted).put("ocrTopKForwardCompleted", ocrCompleted)
                    .put("totalDbCh0Cells", capturedDbCells).put("totalDbCh0CellsReserved", totalDbCells)
                    .put("totalCtcTimeSteps", completedCtcSteps).put("totalCtcTimeStepsRequested", totalCtcSteps)
                    .put("stripCropsStarted", cropStarted).put("stripCropsCompleted", cropCompleted)
                    .put("ownedPrimitiveArraysCreated", arrayCreated).put("ownedPrimitiveArraysCleared", arrayCleared)
                    .put("ownedBitmapsCreated", bitmapCreated).put("ownedBitmapsRecycled", bitmapRecycled),
            )
                .put("collectionComplete", complete).put("passed", success && complete && resourcesReleased)
        }
    }

    /** Original capture identities are provenance; only the new binding identifies these staged inodes. */
    private inner class PendingInputs(
        context: Context,
        val runId: String,
        val manifestSha: String,
        val bindingSha: String,
    ) {
        private val cache = context.cacheDir.canonicalFile
        private val directory = File(cache, "pending-ncnn-input-$runId")
        private val cacheIdentity = Os.lstat(cache.path)
        private val directoryIdentity = Os.lstat(directory.path)
        private val arrays = linkedMapOf<String, ByteArray>()
        private val stats = linkedMapOf<String, StructStat>()
        private val hashes = linkedMapOf<String, String>()
        lateinit var sourceRunId: String
            private set

        fun raw(name: String) = checkNotNull(arrays[name])
        fun json(name: String) = JSONObject(pendingUtf8(raw(name)))
        fun clear() = arrays.values.forEach { it.fill(0) }
        fun cleared() = arrays.values.all { raw -> raw.all { it == 0.toByte() } }

        private fun directorySafe() {
            check(cache.name == "cache" && cache.canonicalFile == cache.absoluteFile)
            check(directory.parentFile == cache && directory.canonicalFile == directory.absoluteFile)
            check(!Files.isSymbolicLink(cache.toPath()) && !Files.isSymbolicLink(directory.toPath()))
            val parent = Os.lstat(cache.path)
            check(OsConstants.S_ISDIR(parent.st_mode) && parent.st_uid == Process.myUid())
            check(
                parent.st_dev == cacheIdentity.st_dev && parent.st_ino == cacheIdentity.st_ino &&
                    parent.st_uid == cacheIdentity.st_uid && parent.st_gid == cacheIdentity.st_gid &&
                    parent.st_mode == cacheIdentity.st_mode,
            )
            val current = Os.lstat(directory.path)
            check(
                OsConstants.S_ISDIR(current.st_mode) && current.st_uid == Process.myUid() &&
                    (current.st_mode and 0xFFF) == 0x1C0,
            )
            check(identity(current, directoryIdentity) && current.st_mode == directoryIdentity.st_mode)
            val fd = Os.open(directory.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
            try {
                check(identity(current, Os.fstat(fd)) && current.st_mode == Os.fstat(fd).st_mode)
            } finally {
                Os.close(fd)
            }
        }

        private fun regular(stat: StructStat, cap: Int) {
            check(OsConstants.S_ISREG(stat.st_mode) && stat.st_uid == Process.myUid() && stat.st_nlink == 1L)
            check((stat.st_mode and 0xFFF) == 0x180 && stat.st_size in 1L..cap.toLong())
        }

        private fun read(name: String) {
            directorySafe()
            val cap = checkNotNull(PENDING_FILES[name])
            val file = File(directory, name)
            check(file.parentFile == directory && file.canonicalFile == file.absoluteFile)
            val before = Os.lstat(file.path).also { regular(it, cap) }
            check(arrays.values.sumOf { it.size.toLong() } + before.st_size <= 64L * 1024 * 1024)
            val fd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
            var bytes: ByteArray? = null
            try {
                val opened = Os.fstat(fd)
                check(pendingStable(before, opened))
                val raw = ByteArray(opened.st_size.toInt()).also { bytes = it }
                var offset = 0
                while (offset < raw.size) {
                    val count = Os.read(fd, raw, offset, min(8192, raw.size - offset))
                    check(count > 0)
                    offset += count
                }
                val end = ByteArray(1)
                try {
                    check(Os.read(fd, end, 0, 1) == 0)
                } finally {
                    end.fill(0)
                }
                check(pendingStable(before, Os.fstat(fd)) && pendingStable(before, Os.lstat(file.path)))
                hashes[name] = sha(raw)
                stats[name] = before
                arrays[name] = raw
                bytes = null
            } finally {
                bytes?.fill(0)
                Os.close(fd)
            }
            directorySafe()
        }

        fun load() {
            try {
                directorySafe()
                check(directory.list()?.toSet() == PENDING_FILES.keys)
                read("staging-binding.json")
                check(hashes["staging-binding.json"] == bindingSha)
                val binding = json("staging-binding.json")
                pendingKeys(
                    binding,
                    setOf(
                        "schemaVersion",
                        "scope",
                        "runId",
                        "sourceCaptureRunId",
                        "sourceManifestSha256",
                        "sourceDescriptorSha256",
                        "directoryIdentity",
                        "files",
                    ),
                )
                check(
                    pendingInt(binding, "schemaVersion") == 1 &&
                        pendingString(binding, "scope") == "PENDING_CAPTURE_NCNN_ROI_STAGING",
                )
                check(pendingString(binding, "runId") == runId)
                sourceRunId = pendingUuid(pendingString(binding, "sourceCaptureRunId"))
                check(sourceRunId != runId)
                check(pendingSha(pendingString(binding, "sourceManifestSha256")) == manifestSha)
                same(binding.getJSONObject("directoryIdentity"), pendingIdentity(directoryIdentity))
                val entries = pendingEntries(
                    binding.getJSONArray("files"),
                    PENDING_FILES.keys - "staging-binding.json",
                    setOf("name", "bytes", "sha256", "identity"),
                )
                for ((name, entry) in entries) {
                    read(name)
                    check(pendingLong(entry, "bytes") == raw(name).size.toLong())
                    check(pendingSha(pendingString(entry, "sha256")) == hashes[name])
                    same(entry.getJSONObject("identity"), pendingIdentity(checkNotNull(stats[name])))
                }
                check(hashes["manifest.json"] == manifestSha)
                check(pendingSha(pendingString(binding, "sourceDescriptorSha256")) == hashes["source-descriptor.json"])
                val manifest = json("manifest.json")
                val descriptor = json("source-descriptor.json")
                pendingKeys(
                    manifest,
                    setOf(
                        "schemaVersion", "phase", "runId", "relativeDirectory", "directoryIdentity", "files",
                        "payloadFileCount", "payloadBytes",
                        "retainedFileCountIncludingManifest", "manifestSelfHashIncluded",
                        "hostExportAndCleanupRequired", "successfulFilesAutomaticallyRemoved",
                    ),
                )
                pendingKeys(
                    descriptor,
                    setOf(
                        "schemaVersion", "runId", "relativeDirectory", "directoryIdentity", "manifestBytes",
                        "manifestSha256", "files", "fileCount", "totalBytes",
                    ),
                )
                for (document in listOf(manifest, descriptor)) {
                    check(pendingInt(document, "schemaVersion") == 1 && pendingString(document, "runId") == sourceRunId)
                    check(pendingString(document, "relativeDirectory") == "application-reader-pending-$sourceRunId")
                    pendingOriginalIdentity(document.getJSONObject("directoryIdentity"), true)
                }
                same(manifest.getJSONObject("directoryIdentity"), descriptor.getJSONObject("directoryIdentity"))
                check(pendingString(manifest, "phase") == "FIRST_PARTIAL_COMMITTED")
                check(
                    pendingInt(manifest, "payloadFileCount") == 4 &&
                        pendingInt(manifest, "retainedFileCountIncludingManifest") == 5,
                )
                check(
                    !pendingBoolean(manifest, "manifestSelfHashIncluded") &&
                        pendingBoolean(manifest, "hostExportAndCleanupRequired"),
                )
                check(!pendingBoolean(manifest, "successfulFilesAutomaticallyRemoved"))
                check(
                    pendingInt(descriptor, "fileCount") == 5 &&
                        pendingLong(descriptor, "manifestBytes") == raw("manifest.json").size.toLong(),
                )
                check(pendingSha(pendingString(descriptor, "manifestSha256")) == manifestSha)
                val payloadNames =
                    PENDING_FILES.keys - setOf("manifest.json", "source-descriptor.json", "staging-binding.json")
                val original =
                    pendingEntries(
                        manifest.getJSONArray("files"),
                        payloadNames,
                        setOf("name", "bytes", "sha256", "identity"),
                    )
                val described =
                    pendingEntries(
                        descriptor.getJSONArray("files"),
                        payloadNames + "manifest.json",
                        setOf("name", "bytes", "identity"),
                    )
                for ((name, entry) in described) {
                    check(pendingLong(entry, "bytes") == raw(name).size.toLong())
                    pendingOriginalIdentity(entry.getJSONObject("identity"), false)
                    original[name]?.let { old ->
                        check(pendingLong(old, "bytes") == raw(name).size.toLong())
                        check(pendingSha(pendingString(old, "sha256")) == hashes[name])
                        same(old.getJSONObject("identity"), entry.getJSONObject("identity"))
                    }
                }
                check(pendingLong(manifest, "payloadBytes") == payloadNames.sumOf { raw(it).size.toLong() })
                check(
                    pendingLong(descriptor, "totalBytes") ==
                        (payloadNames + "manifest.json").sumOf { raw(it).size.toLong() },
                )
                verify()
            } catch (error: Throwable) {
                // The caller verifies the staged files before clearing this loader's private arrays.
                throw error
            }
        }

        fun verify() {
            directorySafe()
            check(directory.list()?.toSet() == PENDING_FILES.keys)
            for ((name, stat) in stats) {
                val file = File(directory, name)
                check(pendingStable(stat, Os.lstat(file.path)))
                val fd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
                val buffer = ByteArray(8192)
                try {
                    check(pendingStable(stat, Os.fstat(fd)))
                    val digest = MessageDigest.getInstance("SHA-256")
                    var bytes = 0L
                    while (true) {
                        val count = Os.read(fd, buffer, 0, buffer.size)
                        check(count >= 0)
                        if (count == 0) break
                        bytes += count
                        check(bytes <= stat.st_size)
                        digest.update(buffer, 0, count)
                    }
                    check(bytes == stat.st_size && hex(digest.digest()) == hashes[name])
                    check(pendingStable(stat, Os.fstat(fd)) && pendingStable(stat, Os.lstat(file.path)))
                    check(sha(raw(name)) == hashes[name])
                } finally {
                    buffer.fill(0)
                    Os.close(fd)
                }
            }
            directorySafe()
        }

        fun proof() = JSONObject().put("sourceCaptureRunId", sourceRunId).put("stagingRunId", runId)
            .put("sourceManifestSha256", manifestSha).put("stagingBindingSha256", bindingSha)
            .put("sourceIdentityUsedAsStagingIdentity", false).put("hostSourceDescriptorCopyBytesUnmodified", true)
            .put("sourceDescriptorOriginalSdkPacketBytesIdentityClaimed", false)
            .put(
                "files",
                JSONArray(
                    stats.map { (name, stat) ->
                        JSONObject().put("name", name).put("bytes", stat.st_size)
                            .put("sha256", hashes[name]).put("stagingIdentity", pendingIdentity(stat))
                    },
                ),
            )
    }

    private fun pendingKeys(value: JSONObject, keys: Set<String>) = check(value.keys().asSequence().toSet() == keys)
    private fun pendingAppend(report: JSONObject, rows: JSONArray, row: JSONObject) {
        // Reserve space for failure and cleanup evidence; overflow fails, never truncates a successful report.
        val current = report.toString()
        val next = row.toString()
        check(current.length <= MAX_REPORT && next.length <= MAX_REPORT) { "PRIVATE_REPORT_BOUND" }
        val currentBytes = current.toByteArray(Charsets.UTF_8)
        val nextBytes = next.toByteArray(Charsets.UTF_8)
        try {
            check(currentBytes.size.toLong() + nextBytes.size + 1 <= MAX_REPORT - 256 * 1024) { "PRIVATE_REPORT_BOUND" }
        } finally {
            currentBytes.fill(0)
            nextBytes.fill(0)
        }
        rows.put(row)
    }
    private fun pendingString(value: JSONObject, key: String) = value.get(key).let {
        check(it is String)
        it
    }
    private fun pendingInt(value: JSONObject, key: String) = value.get(key).let {
        check(it is Int)
        it
    }
    private fun pendingLong(value: JSONObject, key: String) = value.get(key).let {
        check(it is Int || it is Long)
        (it as Number).toLong()
    }
    private fun pendingBoolean(value: JSONObject, key: String) = value.get(key).let {
        check(it is Boolean)
        it
    }
    private fun pendingUuid(value: String) = value.also {
        check(UUID_PATTERN.matches(it) && UUID.fromString(it).toString() == it)
    }
    private fun pendingSha(value: String) = value.also { check(SHA_PATTERN.matches(it)) }
    private fun pendingUtf8(value: ByteArray) = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(value)).toString()
    private fun pendingStable(a: StructStat, b: StructStat) = identity(a, b) && a.st_mode == b.st_mode &&
        a.st_size == b.st_size && a.st_mtime == b.st_mtime && a.st_ctime == b.st_ctime
    private fun pendingIdentity(stat: StructStat) = JSONObject().put("device", stat.st_dev).put("inode", stat.st_ino)
        .put("uid", stat.st_uid).put("gid", stat.st_gid).put("mode", stat.st_mode).put("links", stat.st_nlink)
    private fun pendingOriginalIdentity(value: JSONObject, directory: Boolean) {
        pendingKeys(value, setOf("device", "inode", "uid", "gid", "mode", "links"))
        check(pendingLong(value, "device") >= 0 && pendingLong(value, "inode") > 0)
        check(pendingInt(value, "uid") >= 0 && pendingInt(value, "gid") >= 0 && pendingLong(value, "links") > 0)
        val mode = pendingInt(value, "mode")
        check(
            if (directory) {
                OsConstants.S_ISDIR(mode) && (mode and 0xFFF) == 0x1C0
            } else {
                OsConstants.S_ISREG(mode) && (mode and 0xFFF) == 0x180 && pendingLong(value, "links") == 1L
            },
        )
    }
    private fun pendingEntries(rows: JSONArray, names: Set<String>, keys: Set<String>): Map<String, JSONObject> {
        check(rows.length() == names.size)
        val result = linkedMapOf<String, JSONObject>()
        for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            pendingKeys(row, keys)
            val name = pendingString(row, "name")
            check(name in names && name !in result)
            result[name] = row
        }
        check(result.keys == names)
        return result
    }

    private fun restorePendingDetector(json: JSONObject): DetectorConfig {
        pendingKeys(json, DETECTOR_CONFIG_KEYS.toSet())
        val config = DetectorConfig(
            minSide = Float.fromBits(pendingInt(json, "minSideBits")),
            segThreshold = Float.fromBits(pendingInt(json, "segThresholdBits")),
            dbnetInputSize = pendingInt(json, "dbnetInputSize"),
            detectUnsharp = pendingBoolean(json, "detectUnsharp"),
            dbBinThreshold = Float.fromBits(pendingInt(json, "dbBinThresholdBits")),
            dbBoxThreshold = Float.fromBits(pendingInt(json, "dbBoxThresholdBits")),
            dbUnclipRatio = Float.fromBits(pendingInt(json, "dbUnclipRatioBits")),
        )
        check(
            config.minSide.isFinite() && config.minSide > 0f && config.dbUnclipRatio.isFinite() &&
                config.dbUnclipRatio > 0f,
        )
        check(
            listOf(config.segThreshold, config.dbBinThreshold, config.dbBoxThreshold).all {
                it.isFinite() &&
                    it in 0f..1f
            },
        )
        check(config.dbnetInputSize in 32..4096)
        same(json, project(config.configurationDiagnostics(), DETECTOR_CONFIG_KEYS))
        return config
    }

    private fun restorePendingOcr(json: JSONObject): OcrConfig {
        pendingKeys(json, CONFIG_KEYS.toSet())
        val config =
            OcrConfig(
                textHeight = pendingInt(json, "textHeight"), minTextLength = pendingInt(json, "minTextLength"),
                ignoreBubble = pendingInt(
                    json,
                    "ignoreBubble",
                ),
                minProb = Float.fromBits(pendingInt(json, "minProbBits")),
                stripPad = pendingInt(
                    json,
                    "stripPad",
                ),
                concurrent = pendingBoolean(json, "concurrent"), concurrency = pendingInt(json, "concurrency"),
                useBicubic = pendingBoolean(json, "useBicubic"), ocrUnsharp = pendingBoolean(json, "ocrUnsharp"),
                ncnnFp16Storage = pendingBoolean(
                    json,
                    "ncnnFp16Storage",
                ),
                ncnnFp16Arith = pendingBoolean(json, "ncnnFp16Arith"),
                ncnnMixed = pendingBoolean(json, "ncnnMixed"),
                horizontalContextPolicy = HorizontalOcrContextPolicy.valueOf(
                    pendingString(json, "horizontalContextPolicy"),
                ),
                horizontalCropPolicy = HorizontalOcrCropPolicy.valueOf(pendingString(json, "horizontalCropPolicy")),
            )
        check(config.textHeight == 48 && config.minTextLength in 0..1024 && config.ignoreBubble in 0..50)
        check(
            config.minProb.isFinite() && config.minProb in 0f..1f && config.stripPad in 0..64 &&
                config.concurrency in 1..32,
        )
        same(json, parameters(config))
        return config
    }

    private fun pendingNet(value: RuntimeNetSnapshot) = JSONObject().put("state", value.state.name)
        .put("options", value.options?.let { project(it, NET_KEYS) } ?: JSONObject.NULL)
    private fun pendingDetectorRuntime(value: DetectorRuntimeSnapshot) = JSONObject()
        .put(
            "configuration",
            project(value.configuration, DETECTOR_CONFIG_KEYS),
        ).put("requestedThreads", value.requestedThreads)
        .put(
            "serializeInference",
            value.serializeInference,
        ).put("lowPriority", value.lowPriority).put("net", pendingNet(value.net))
    private fun pendingOcrRuntime(
        value: OcrRuntimeSnapshot,
    ) = JSONObject().put("configuration", project(value.configuration, CONFIG_KEYS))
        .put("variant", value.variant.name).put("requestedThreads", value.requestedThreads)
        .put(
            "alphabet",
            JSONObject().put("state", value.alphabet.state.name).put("entryCount", value.alphabet.entryCount)
                .put("utf8Bytes", value.alphabet.utf8Bytes ?: JSONObject.NULL).put(
                    "sha256",
                    value.alphabet.sha256 ?: JSONObject.NULL,
                ),
        )
        .put("net", pendingNet(value.net))
    private fun pendingRuntime(report: JSONObject, name: String, expected: JSONObject, actual: JSONObject) {
        val row = JSONObject().put("expected", expected).put("actual", actual).put("exact", false)
        report.put(name + "RuntimeComparison", row)
        pendingKeys(expected, actual.keys().asSequence().toSet())
        pendingInt(expected, "requestedThreads")
        val net = expected.getJSONObject("net")
        pendingKeys(net, setOf("state", "options"))
        check(pendingString(net, "state") == "OPEN")
        val options = net.getJSONObject("options")
        pendingKeys(options, NET_KEYS.toSet())
        NET_KEYS.forEach {
            if (it == "numThreads" ||
                it == "openmpBlocktime"
            ) {
                pendingInt(options, it)
            } else {
                pendingBoolean(options, it)
            }
        }
        if (name == "detector") {
            pendingBoolean(expected, "serializeInference")
            pendingBoolean(expected, "lowPriority")
        } else {
            pendingString(expected, "variant")
            val alphabet = expected.getJSONObject("alphabet")
            pendingKeys(alphabet, setOf("state", "entryCount", "utf8Bytes", "sha256"))
            pendingString(alphabet, "state")
            check(pendingInt(alphabet, "entryCount") > 0 && pendingLong(alphabet, "utf8Bytes") > 0)
            pendingSha(pendingString(alphabet, "sha256"))
        }
        same(expected, actual)
        row.put("exact", true)
    }

    private suspend fun collectRedetected() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("capturedNcnnRedetect") == "true")
        check(args.getString("configureTranslation") != "true")
        val runId = checkNotNull(args.getString("capturedNcnnRedetectRunId"))
        check(UUID_PATTERN.matches(runId) && UUID.fromString(runId).toString() == runId)
        val context = instrumentation.targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit")
        check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS)
        val manifestSize = checkNotNull(args.getString("capturedNcnnManifestBytes")).also {
            check(Regex("[1-9][0-9]{0,5}").matches(it))
        }.toInt().also { check(it in 1..65536) }
        val manifestSha = checkNotNull(args.getString("capturedNcnnManifestSha256")).also {
            check(SHA_PATTERN.matches(it))
        }
        val reportSha = checkNotNull(args.getString("capturedNcnnSourceReportSha256")).also {
            check(SHA_PATTERN.matches(it))
        }
        val state = PaddleCapturedDetectorTest.State()
        val counts = Counts()
        val trace = OcrSelectionDiagnostics(REDETECT_CAP, 8192, true)
        val report = redetectFlags(JSONObject(), 0).put("schemaVersion", 1).put("runId", runId)
        val cleanup = JSONObject()
        val nativeRows = JSONArray().also { report.put("nativeCandidates", it) }
        val rows = JSONArray().also { report.put("recognitions", it) }
        val originalLines = ArrayList<NativeLineWitness>()
        val freshLines = ArrayList<NativeLineWitness>()
        var returnedLines: List<TextLine>? = null
        var source: Bitmap? = null
        var originalBitmap: JSONObject? = null
        var input: PaddleCapturedDetectorTest.Inputs? = null
        var detector: Detector? = null
        var ocr: Ocr? = null
        var detectorAttempted = false
        var ocrAttempted = false
        var detectorOwnersCreated = 0
        var detectorOwnersClosed = 0
        var detectorStarted = 0
        var detectorCompleted = 0
        var masksReturned = 0
        var masksRecycled = 0
        var mask: Bitmap? = null
        var invalidCandidates = 0
        var modelsBefore: JSONObject? = null
        var saved: OcrConfig? = null
        var failure: Throwable? = null
        var complete = false
        var outcome = "NOT_DETECTED"
        var output: JSONObject? = null
        fun counters() = counts.json(state, trace.snapshot())
            .put("detectorOwnersCreated", detectorOwnersCreated).put("detectorOwnersClosed", detectorOwnersClosed)
            .put("detectorPublicStarted", detectorStarted).put("detectorPublicCompleted", detectorCompleted)
            .put("masksReturned", masksReturned).put("masksRecycled", masksRecycled)
            .put("returnedCandidates", returnedLines?.size ?: 0).put("invalidCandidates", invalidCandidates)
        fun progress(phase: String) = instrumentation.sendStatus(
            2,
            Bundle().apply {
                putString(
                    "capturedNcnnRedetectProgress",
                    JSONObject().put("schemaVersion", 1).put("scope", REDETECT_SCOPE)
                        .put("runId", runId).put("phase", phase).put("counts", counters()).toString(),
                )
            },
        )
        fun closeDetector() {
            detector?.let {
                it.close()
                check(
                    Detector::class.java.getDeclaredField("ncnnHandle").apply {
                        isAccessible = true
                    }.getLong(it) == 0L,
                )
                detectorOwnersClosed++
                detector = null
            }
        }
        fun recycleMask() {
            mask?.let {
                if (!it.isRecycled) {
                    it.recycle()
                    masksRecycled++
                }
            }
        }
        try {
            report.put("idleBefore", NativeDiagnosticIdleGuard.requireIdle(context))
            progress("PREPARE_INPUTS")
            val loaded = PaddleCapturedDetectorTest.Inputs.load(instrumentation.context.assets, state).also {
                input = it
            }
            val bitmap = loaded.bitmap(state).also { source = it }
            originalBitmap = bitmapEvidence(bitmap)
            val raw = readAsset(instrumentation.context.assets, "ncnn-subregion/manifest.json", 65536, counts)
            val manifest = try {
                check(raw.size == manifestSize && sha(raw) == manifestSha)
                JSONObject(raw.toString(Charsets.UTF_8))
            } finally {
                raw.fill(0)
                counts.arraysCleared++
            }
            validateManifest(manifest, loaded, bitmap, reportSha)
            report.put("manifestPin", JSONObject().put("bytes", manifestSize).put("sha256", manifestSha))
                .put("sourceReportPin", manifest.getJSONObject("sourceReportPin"))
                .put("inputManifestPin", loaded.manifestPin).put("sourceBitmap", originalBitmap)
            val snapshot = savedConfiguration(context).also { saved = it }
            val config = snapshot.copy(concurrency = 1)
            check(config.copy(concurrency = snapshot.concurrency) == snapshot)
            report.put("savedOcrConfiguration", parameters(snapshot)).put(
                "effectiveOcrConfiguration",
                parameters(config),
            )
                .put("savedOcrConfigurationSha256", sha(parameters(snapshot).toString().toByteArray(Charsets.UTF_8)))
                .put(
                    "configurationOverride",
                    JSONObject().put("onlyField", "concurrency").put(
                        "from",
                        snapshot
                            .concurrency,
                    ).put("to", 1),
                )
                .put("ocrPreferenceProjectionKeyCount", OCR_KEYS.size).put("ocrProjectionTypedReadsAndIsSetExact", true)
                .put("diagnosticOcrMappingExact", true).put("persistentPreferencesSnapshotMethodCalled", false)
            val detectorConfig = DetectorConfig()
            report.put(
                "effectiveDetectorConfiguration",
                project(
                    detectorConfig.configurationDiagnostics(),
                    DETECTOR_CONFIG_KEYS,
                ),
            )
                .put("detectorInputContext", declaredDetectorContext(bitmap, detectorConfig))
            val directory = modelDirectory(context)
            modelsBefore = fingerprintModels(directory)
            report.put("modelsBefore", modelsBefore)
            progress("PREPARE_DETECTOR")
            detectorAttempted = true
            val detectorOwner = Detector(File(directory, "dbnet_detect.ncnn.param").path, detectorConfig).also {
                detector = it
                detectorOwnersCreated++
            }
            val detectorRuntime = detectorOwner.runtimeDiagnostics()
            check(detectorRuntime.configuration == detectorConfig.configurationDiagnostics())
            report.put(
                "detectorRuntime",
                JSONObject()
                    .put("configuration", project(detectorRuntime.configuration, DETECTOR_CONFIG_KEYS))
                    .put("requestedThreads", detectorRuntime.requestedThreads)
                    .put("serializeInference", detectorRuntime.serializeInference).put(
                        "lowPriority",
                        detectorRuntime.lowPriority,
                    )
                    .put("netState", detectorRuntime.net.state.name)
                    .put("netOptions", detectorRuntime.net.options?.let { project(it, NET_KEYS) } ?: JSONObject.NULL),
            )
            progress("DETECT")
            detectorStarted++
            val started = System.nanoTime()
            val detection = detectorOwner.detect(bitmap)
            val elapsed = System.nanoTime() - started
            detectorCompleted++
            returnedLines = detection.lines
            check(detection.textMask !== bitmap)
            mask = detection.textMask.also {
                state.bitmaps += it
                masksReturned++
            }
            report.put("detectorPublicElapsedNanos", elapsed).put("returnedMask", bitmapEvidence(checkNotNull(mask)))
            for ((index, line) in detection.lines.withIndex()) {
                val witness = NativeLineWitness(line)
                originalLines += witness
                val invalid = invalidNativeLine(line, bitmap)
                if (invalid != null) invalidCandidates++
                nativeRows.put(
                    JSONObject().put("nativeIndex", index).put("quadFloatBits", JSONArray(witness.geometry))
                        .put("detectorScoreBits", witness.scoreBits).put("valid", invalid == null)
                        .put("invalidReason", invalid ?: JSONObject.NULL),
                )
            }
            same(checkNotNull(originalBitmap), bitmapEvidence(bitmap))
            recycleMask()
            closeDetector()
            outcome = when {
                detection.lines.size > REDETECT_CAP -> "CANDIDATE_CAP_EXCEEDED"
                invalidCandidates != 0 -> "INVALID_CANDIDATES"
                detection.lines.isEmpty() -> "NO_CANDIDATES"
                else -> "CANDIDATES_DETECTED"
            }
            progress("DETECTED")
            check(detection.lines.size <= REDETECT_CAP) { "NATIVE_CANDIDATE_CAP_EXCEEDED_NO_TRUNCATION" }
            check(invalidCandidates == 0) { "INVALID_NATIVE_CANDIDATE_NO_REPAIR_OR_SKIPPING" }
            check(returnedLines?.size == originalLines.size)
            if (originalLines.isEmpty()) {
                outcome = "NO_CANDIDATES"
            } else {
                val dictionaryRaw = readAsset(context.assets, "models/alphabet-all-v5.txt", 2 * 1024 * 1024, counts)
                val dictionary = try {
                    report.put(
                        "alphabetAssetPin",
                        JSONObject().put("bytes", dictionaryRaw.size).put(
                            "sha256",
                            sha(dictionaryRaw),
                        ),
                    )
                    dictionaryRaw.inputStream().bufferedReader(Charsets.UTF_8).use { it.readLines() }.also {
                        check(it.size == 19264)
                    }
                } finally {
                    dictionaryRaw.fill(0)
                    counts.arraysCleared++
                }
                progress("PREPARE_OCR")
                ocrAttempted = true
                val owner = Ocr(File(directory, "ocr_48px_ctc.ncnn.param").path, dictionary, config, trace).also {
                    ocr = it
                    counts.ownersCreated++
                }
                report.put("intentionalFilterSemanticFingerprint", owner.intentionalFilterContext.semanticFingerprint)
                val runtime = owner.runtimeDiagnostics()
                check(runtime.configuration == config.configurationDiagnostics())
                report.put(
                    "runtime",
                    JSONObject().put("variant", runtime.variant.name).put(
                        "requestedThreads",
                        runtime.requestedThreads,
                    )
                        .put("alphabetEntries", runtime.alphabet.entryCount).put(
                            "alphabetCanonicalSha256",
                            runtime
                                .alphabet.sha256 ?: JSONObject.NULL,
                        )
                        .put("netState", runtime.net.state.name).put(
                            "netOptions",
                            runtime.net.options?.let {
                                project(it, NET_KEYS)
                            } ?: JSONObject.NULL,
                        ),
                )
                progress("WARMUP")
                counts.warmStarted++
                owner.warmUp()
                counts.warmCompleted++
                check(trace.snapshot().callCount == 0L && trace.snapshot().events.isEmpty())
                for ((index, native) in originalLines.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    progress("REGION_$index")
                    val line = TextLine(native.line.quad.map { Pt(it.x, it.y) }, native.line.score)
                    val fresh = NativeLineWitness(line).also { freshLines += it }
                    check(
                        fresh.geometry == native.geometry && fresh.scoreBits == native.scoreBits && line.text
                            .isEmpty(),
                    )
                    same(checkNotNull(originalBitmap), bitmapEvidence(bitmap))
                    counts.publicStarted++
                    val callStarted = System.nanoTime()
                    val kept = owner.recognize(bitmap, listOf(line))
                    val callElapsed = System.nanoTime() - callStarted
                    counts.publicCompleted++
                    currentCoroutineContext().ensureActive()
                    val observed = trace.snapshot()
                    requireTrace(observed, REDETECT_CAP, 4096)
                    val ordinal = index + 1L
                    check(observed.callCount == ordinal)
                    val events = observed.events.filter { it.callOrdinal == ordinal }
                    check(events.count { it.type == OcrSelectionDiagnostics.EventType.CALL_START } == 1)
                    check(events.count { it.type == OcrSelectionDiagnostics.EventType.CALL_END } == 1)
                    check(events.filter { it.lineIndex >= 0 }.all { it.lineIndex == 0 })
                    val end = events.single { it.type == OcrSelectionDiagnostics.EventType.LINE_END }
                    val inference = events.filter { it.type == OcrSelectionDiagnostics.EventType.INFER }
                    check(
                        inference.withIndex().all { (i, e) ->
                            e.nativeCallsStarted == i + 1L && e
                                .nativeCallsCompleted == i + 1L
                        },
                    )
                    check(
                        end.nativeCallsStarted == inference.size.toLong() && end
                            .nativeCallsCompleted == inference.size.toLong(),
                    )
                    check(
                        end.inputGeometry?.orderedQuadFloatBits == native.geometry && end
                            .inputGeometry?.detectorScoreBits == native.scoreBits,
                    )
                    check(fresh.geometryPreserved() && line.translatedText.isEmpty() && kept.all { it === line })
                    check(originalLines.all { it.untouched() })
                    same(checkNotNull(originalBitmap), bitmapEvidence(bitmap))
                    rows.put(
                        JSONObject().put("nativeIndex", index).put("inputQuadFloatBits", JSONArray(fresh.geometry))
                            .put(
                                "detectorScoreBits",
                                fresh.scoreBits,
                            ).put("rawText", line.text).put("rawUtf16Length", line.text.length)
                            .put(
                                "direction",
                                line.direction,
                            ).put("intentionallyKept", line in kept).put("callOrdinal", ordinal)
                            .put("publicElapsedNanos", callElapsed).put("events", JSONArray(events.map(::eventJson)))
                            .put("bitmapAndGeometryPreserved", true),
                    )
                }
                outcome = "ALL_CANDIDATES_RECOGNIZED"
            }
            val n = originalLines.size.toLong()
            val observed = trace.snapshot()
            requireTrace(observed, REDETECT_CAP, 4096)
            check(counts.publicStarted.toLong() == n && counts.publicCompleted.toLong() == n)
            check(observed.callCount == n && observed.lineCount == n && observed.recordedLines == n)
            check(state.detectorOwnersCreated == 0 && state.recognizerOwnersCreated == 0)
            complete = true
        } catch (error: Throwable) {
            failure = error
        } finally {
            fun clean(key: String, action: () -> Unit) {
                try {
                    action()
                    cleanup.put(key, true)
                } catch (error: Throwable) {
                    cleanup.put(key, false)
                    if (failure == null) {
                        failure = error
                    } else if (failure !== error) {
                        failure?.addSuppressed(error)
                    }
                }
            }
            clean("sourceAndGeometryPreserved") {
                source?.let { same(checkNotNull(originalBitmap), bitmapEvidence(it)) }
                check(freshLines.all { it.geometryPreserved() && it.line.translatedText.isEmpty() })
            }
            clean("nativeLinesPreserved") {
                returnedLines?.let {
                    check(
                        it.size == originalLines.size && it.indices.all { i ->
                            it[i] === originalLines[i].line
                        },
                    )
                }
                check(originalLines.all { it.untouched() })
            }
            clean("returnedMaskRecycled") {
                recycleMask()
                check(masksReturned == masksRecycled)
            }
            clean("detectorClosed") {
                check(detector != null || detectorOwnersCreated > 0 || !detectorAttempted) {
                    "FAILED_DETECTOR_CONSTRUCTOR_CLOSE_NOT_PROVEN"
                }
                closeDetector()
                check(detectorOwnersCreated == detectorOwnersClosed)
            }
            clean("privateOcrClosed") {
                check(ocr != null || !ocrAttempted) { "FAILED_OCR_CONSTRUCTOR_CLOSE_NOT_PROVEN" }
                ocr?.let {
                    it.close()
                    check(handle(it) == 0L)
                    counts.ownersClosed++
                }
                check(counts.ownersCreated == counts.ownersClosed)
            }
            clean("inputAssetsUnchanged") { input?.verify(instrumentation.context.assets) }
            clean("ownedBuffersAndBitmapsReleased") {
                input?.clear(state)
                state.bitmaps.forEach { if (!it.isRecycled) it.recycle() }
                check(
                    state.bitmaps.all { it.isRecycled } && state.assetArraysCreated == state
                        .assetArraysCleared && state.pixelArraysCreated == state.pixelArraysCleared,
                )
                check(counts.arraysCreated == counts.arraysCleared)
            }
            clean("savedOcrConfigurationUnchanged") { saved?.let { check(it == savedConfiguration(context)) } }
            clean("modelFilesUnchanged") { modelsBefore?.let { same(it, fingerprintModels(modelDirectory(context))) } }
            clean("sharedIdleAfter") { report.put("idleAfter", NativeDiagnosticIdleGuard.requireIdle(context)) }
            cleanup.put(
                "passed",
                (
                    CLEANUP + listOf(
                        "nativeLinesPreserved",
                        "returnedMaskRecycled",
                        "detectorClosed",
                    )
                    ).all { cleanup.optBoolean(it) },
            )
            redetectFlags(report, detectorStarted).put("phase", "TERMINAL").put("outcome", outcome)
                .put("collectionComplete", complete).put(
                    "passed",
                    failure == null && complete && cleanup
                        .getBoolean("passed"),
                )
                .put(
                    "failureClass",
                    failure?.javaClass?.name ?: JSONObject.NULL,
                ).put("counts", counters()).put("cleanup", cleanup)
            try {
                output = writeReport(context, runId, report, REDETECT_PREFIX)
            } catch (error: Throwable) {
                if (failure == null) {
                    failure = error
                } else if (failure !== error) {
                    failure?.addSuppressed(error)
                }
            }
            val packet = redetectFlags(JSONObject(), detectorStarted).put("schemaVersion", 1).put("runId", runId)
                .put("phase", "TERMINAL").put("outcome", outcome).put("collectionComplete", complete)
                .put("passed", failure == null && complete && cleanup.getBoolean("passed"))
                .put("failureClass", failure?.javaClass?.name ?: JSONObject.NULL).put("counts", counters())
                .put("cleanup", cleanup).put("output", output ?: JSONObject.NULL)
            instrumentation.sendStatus(
                2,
                Bundle().apply {
                    putString(
                        "capturedNcnnRedetectEvidence",
                        packet
                            .toString(),
                    )
                },
            )
        }
        failure?.let { throw it }
        check(complete)
    }

    private class NativeLineWitness(val line: TextLine) {
        val geometry = line.quad.flatMap { listOf(it.x.toRawBits(), it.y.toRawBits()) }
        val scoreBits = line.score.toRawBits()
        private val direction = line.direction
        private val text = line.text
        private val translatedText = line.translatedText
        fun geometryPreserved() = geometry == line.quad.flatMap {
            listOf(it.x.toRawBits(), it.y.toRawBits())
        } && scoreBits == line.score.toRawBits()
        fun untouched() = geometryPreserved() && line.direction == direction && line.text == text && line
            .translatedText == translatedText
    }

    private fun invalidNativeLine(line: TextLine, source: Bitmap): String? {
        if (line.quad.size != 4) return "POINT_COUNT"
        if (!line.score.isFinite() || line.score !in 0f..1f) return "SCORE_DOMAIN"
        if (line.quad.any { !it.x.isFinite() || !it.y.isFinite() }) return "NONFINITE_POINT"
        if (line.quad.any { it.x !in 0f..source.width.toFloat() || it.y !in 0f..source.height.toFloat() }) {
            return "POINT_DOMAIN"
        }
        val edges = line.quad.indices.map { i ->
            val a = line.quad[i]
            val b = line.quad[(i + 1) % 4]
            val c = line.quad[(i + 2) % 4]
            (b.x.toDouble() - a.x) * (c.y.toDouble() - b.y) - (b.y.toDouble() - a.y) * (c.x.toDouble() - b.x)
        }
        if (edges.any { it == 0.0 } || !(
                edges.all { it > 0.0 } || edges.all {
                    it < 0.0
                }
                )
        ) {
            return "DEGENERATE_OR_NONCONVEX_QUAD"
        }
        return null
    }

    private fun declaredDetectorContext(source: Bitmap, config: DetectorConfig): JSONObject {
        val ratio = config.dbnetInputSize.toFloat() / maxOf(source.width, source.height)
        val w = (source.width * ratio).roundToInt().coerceAtLeast(1)
        val h = (source.height * ratio).roundToInt().coerceAtLeast(1)
        return JSONObject().put("calculatedFromDeclaredPreprocessing", true).put("nativeInputObserved", false)
            .put("scaledWidth", w).put("scaledHeight", h).put("inputWidth", w + (256 - w % 256) % 256)
            .put("inputHeight", h + (256 - h % 256) % 256).put("paddingSide", "RIGHT_BOTTOM").put("paddingRgb", 0)
            .put("normalization", "RGB /127.5f -1").put("actualReaderDetectorInputIdentityProven", false)
    }

    private fun redetectFlags(value: JSONObject, detectorCalls: Int) = flags(value)
        .put("scope", REDETECT_SCOPE).put("detectorCallsByTest", detectorCalls).put("detectorWarmUpCalls", 0)
        .put(
            "candidateCap",
            REDETECT_CAP,
        ).put("nativeEmissionOrderPreserved", true).put("candidateSelectionRequested", false)
        .put("nativeQuadRepairRequested", false).put("forcedOrientationRequested", false)
        .put("nativeCandidateDomain", "FINITE_FLOAT_QUAD_INCLUSIVE_0_WIDTH_0_HEIGHT_AND_SCORE_0_1")
        .put("invalidCandidatePolicy", "FAIL_WHOLE_RUN_NO_SKIP_OR_REPAIR")
        .put("candidateOverflowPolicy", "FAIL_WHOLE_RUN_NO_TRUNCATION")
        .put("oldRegionManifestUsedOnlyForSourceAttestation", true).put("oldRegionsPassedToDetectorOrOcr", false)
        .put("detectorConfigurationSource", "DECLARED_DEFAULT_DIAGNOSTIC_NOT_SAVED_READER")
        .put("savedReaderDetectorConfigurationProven", false).put("detectorNativeInputObserved", false)
        .put("detectorInternalForwardCountMeasured", false).put("readingOrderEstablished", false)
        .put(
            "controllerResourceCounterScope",
            "Inputs loader and returned manifest/dictionary arrays; " +
                "owned source and returned detector mask bitmaps; " +
                "helper/Detector/OCR/trace/JSON/report internal allocations excluded",
        )

    private suspend fun collect() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("capturedNcnnSubregions") == "true")
        check(args.getString("configureTranslation") != "true")
        val runId = checkNotNull(args.getString("capturedNcnnSubregionsRunId"))
        check(UUID_PATTERN.matches(runId) && UUID.fromString(runId).toString() == runId)
        val context = instrumentation.targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit")
        check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS)
        val manifestBytes = checkNotNull(args.getString("capturedNcnnManifestBytes"))
        check(Regex("[1-9][0-9]{0,5}").matches(manifestBytes))
        val manifestSize = manifestBytes.toInt().also { check(it in 1..65536) }
        val manifestSha = checkNotNull(args.getString("capturedNcnnManifestSha256")).also {
            check(SHA_PATTERN.matches(it))
        }
        val sourceReportSha = checkNotNull(args.getString("capturedNcnnSourceReportSha256")).also {
            check(SHA_PATTERN.matches(it))
        }
        val state = PaddleCapturedDetectorTest.State()
        val counts = Counts()
        val trace = OcrSelectionDiagnostics(8, 4096, true)
        val report = flags(JSONObject()).put("schemaVersion", 1).put("runId", runId)
        val cleanup = JSONObject()
        val rows = JSONArray().also { report.put("regions", it) }
        val lines = ArrayList<Pair<TextLine, Pair<List<Int>, Int>>>()
        var source: Bitmap? = null
        var originalBitmap: JSONObject? = null
        var input: PaddleCapturedDetectorTest.Inputs? = null
        var ocr: Ocr? = null
        var attempted = false
        var modelsBefore: JSONObject? = null
        var saved: OcrConfig? = null
        var failure: Throwable? = null
        var complete = false
        var output: JSONObject? = null
        fun counters() = counts.json(state, trace.snapshot())
        fun progress(phase: String) = instrumentation.sendStatus(
            2,
            Bundle().apply {
                putString(
                    "capturedNcnnSubregionProgress",
                    JSONObject().put("schemaVersion", 1).put("scope", SCOPE)
                        .put("runId", runId).put("phase", phase).put("counts", counters()).toString(),
                )
            },
        )
        try {
            report.put("idleBefore", NativeDiagnosticIdleGuard.requireIdle(context))
            progress("PREPARE_INPUTS")
            val loaded = PaddleCapturedDetectorTest.Inputs.load(instrumentation.context.assets, state).also {
                input = it
            }
            val bitmap = loaded.bitmap(state).also { source = it }
            originalBitmap = bitmapEvidence(bitmap)
            val raw = readAsset(instrumentation.context.assets, "ncnn-subregion/manifest.json", 65536, counts)
            val manifest = try {
                check(raw.size == manifestSize && sha(raw) == manifestSha)
                JSONObject(raw.toString(Charsets.UTF_8))
            } finally {
                raw.fill(0)
                counts.arraysCleared++
            }
            val regions = validateManifest(manifest, loaded, bitmap, sourceReportSha)
            report.put("manifestPin", JSONObject().put("bytes", manifestSize).put("sha256", manifestSha))
                .put("sourceReportPin", manifest.getJSONObject("sourceReportPin"))
                .put("inputManifestPin", loaded.manifestPin).put("sourceBitmap", originalBitmap)
                .put("exclusiveBoundsQuadConversion", "x1-1,y1-1")
            val snapshot = savedConfiguration(context).also { saved = it }
            val config = snapshot.copy(concurrency = 1)
            check(config.copy(concurrency = snapshot.concurrency) == snapshot)
            report.put("savedOcrConfiguration", parameters(snapshot)).put(
                "effectiveOcrConfiguration",
                parameters(config),
            )
                .put("savedOcrConfigurationSha256", sha(parameters(snapshot).toString().toByteArray(Charsets.UTF_8)))
                .put(
                    "configurationOverride",
                    JSONObject().put("onlyField", "concurrency").put(
                        "from",
                        snapshot
                            .concurrency,
                    ).put("to", 1),
                )
                .put("ocrPreferenceProjectionKeyCount", OCR_KEYS.size).put("ocrProjectionTypedReadsAndIsSetExact", true)
                .put("diagnosticOcrMappingExact", true).put("persistentPreferencesSnapshotMethodCalled", false)
            val modelDirectory = modelDirectory(context)
            modelsBefore = fingerprintModels(modelDirectory)
            report.put("modelsBefore", modelsBefore)
            val dictionaryRaw = readAsset(context.assets, "models/alphabet-all-v5.txt", 2 * 1024 * 1024, counts)
            val dictionary = try {
                report.put(
                    "alphabetAssetPin",
                    JSONObject().put("bytes", dictionaryRaw.size).put("sha256", sha(dictionaryRaw)),
                )
                dictionaryRaw.inputStream().bufferedReader(Charsets.UTF_8).use {
                    it.readLines()
                }.also { check(it.size == 19264) }
            } finally {
                dictionaryRaw.fill(0)
                counts.arraysCleared++
            }
            progress("PREPARE_NCNN")
            attempted = true
            val owner = Ocr(File(modelDirectory, "ocr_48px_ctc.ncnn.param").path, dictionary, config, trace)
                .also {
                    ocr = it
                    counts.ownersCreated++
                }
            report.put("intentionalFilterSemanticFingerprint", owner.intentionalFilterContext.semanticFingerprint)
            progress("WARMUP")
            counts.warmStarted++
            owner.warmUp()
            counts.warmCompleted++
            check(trace.snapshot().callCount == 0L && trace.snapshot().events.isEmpty())
            val runtime = owner.runtimeDiagnostics()
            check(runtime.configuration == config.configurationDiagnostics())
            report.put(
                "runtime",
                JSONObject().put("variant", runtime.variant.name).put(
                    "requestedThreads",
                    runtime.requestedThreads,
                )
                    .put("alphabetEntries", runtime.alphabet.entryCount).put(
                        "alphabetCanonicalSha256",
                        runtime
                            .alphabet.sha256 ?: JSONObject.NULL,
                    )
                    .put("netState", runtime.net.state.name).put(
                        "netOptions",
                        runtime.net.options?.let {
                            project(it, NET_KEYS)
                        } ?: JSONObject.NULL,
                    ),
            )
            for (index in 0 until regions.length()) {
                currentCoroutineContext().ensureActive()
                val region = regions.getJSONObject(index)
                progress("REGION_${region.getString("id")}")
                val bounds = region.getJSONArray("bounds")
                val x0 = bounds.getInt(0).toFloat()
                val y0 = bounds.getInt(1).toFloat()
                val x1 = (bounds.getInt(2) - 1).toFloat()
                val y1 = (bounds.getInt(3) - 1).toFloat()
                val line =
                    TextLine(
                        listOf(Pt(x0, y0), Pt(x1, y0), Pt(x1, y1), Pt(x0, y1)),
                        Float.fromBits(region.getInt("scoreBits")),
                    )
                val geometry = bits(line.quad)
                lines += line to (geometry to line.score.toRawBits())
                val row = JSONObject().put("region", region).put("inputQuadFloatBits", JSONArray(geometry))
                rows.put(row)
                same(checkNotNull(originalBitmap), bitmapEvidence(bitmap))
                val ordinal = trace.snapshot().callCount + 1
                counts.publicStarted++
                val started = System.nanoTime()
                val kept = owner.recognize(bitmap, listOf(line))
                val elapsed = System.nanoTime() - started
                counts.publicCompleted++
                currentCoroutineContext().ensureActive()
                val observed = trace.snapshot()
                requireTrace(observed)
                check(observed.callCount == ordinal)
                val events = observed.events.filter { it.callOrdinal == ordinal }
                check(events.count { it.type == OcrSelectionDiagnostics.EventType.CALL_START } == 1)
                check(events.count { it.type == OcrSelectionDiagnostics.EventType.CALL_END } == 1)
                val end = events.single { it.type == OcrSelectionDiagnostics.EventType.LINE_END }
                check(events.filter { it.lineIndex >= 0 }.all { it.lineIndex == 0 })
                val inference = events.filter { it.type == OcrSelectionDiagnostics.EventType.INFER }
                check(
                    inference.withIndex().all { (i, event) ->
                        event.nativeCallsStarted == i + 1L && event
                            .nativeCallsCompleted == i + 1L
                    },
                )
                check(
                    end.nativeCallsStarted == inference.size.toLong() && end.nativeCallsCompleted == inference
                        .size.toLong(),
                )
                check(
                    end.inputGeometry?.orderedQuadFloatBits == geometry && end
                        .inputGeometry?.detectorScoreBits == line.score.toRawBits(),
                )
                check(
                    bits(line.quad) == geometry && line.score.toRawBits() == region.getInt("scoreBits") &&
                        line.translatedText.isEmpty(),
                )
                check(kept.all { it === line })
                same(checkNotNull(originalBitmap), bitmapEvidence(bitmap))
                row.put("rawText", line.text).put("rawUtf16Length", line.text.length).put("direction", line.direction)
                    .put(
                        "intentionallyKept",
                        line in kept,
                    ).put("callOrdinal", ordinal).put("publicElapsedNanos", elapsed)
                    .put("events", JSONArray(events.map(::eventJson))).put("bitmapAndGeometryPreserved", true)
            }
            requireTrace(trace.snapshot())
            check(counts.publicStarted == 7 && counts.publicCompleted == 7 && trace.snapshot().callCount == 7L)
            check(trace.snapshot().lineCount == 7L && trace.snapshot().recordedLines == 7L)
            check(state.detectorOwnersCreated == 0 && state.recognizerOwnersCreated == 0)
            complete = true
        } catch (error: Throwable) {
            failure = error
        } finally {
            fun clean(key: String, action: () -> Unit) {
                try {
                    action()
                    cleanup.put(key, true)
                } catch (error: Throwable) {
                    cleanup.put(key, false)
                    if (failure == null) {
                        failure = error
                    } else if (failure !== error) {
                        failure?.addSuppressed(error)
                    }
                }
            }
            clean("sourceAndGeometryPreserved") {
                source?.let { same(checkNotNull(originalBitmap), bitmapEvidence(it)) }
                check(
                    lines.all { (line, original) ->
                        bits(line.quad) == original.first &&
                            line.score.toRawBits() == original.second &&
                            line.translatedText.isEmpty()
                    },
                )
            }
            clean("privateOcrClosed") {
                check(ocr != null || !attempted) { "FAILED_OCR_CONSTRUCTOR_CLOSE_NOT_PROVEN" }
                ocr?.let {
                    it.close()
                    check(handle(it) == 0L)
                    counts.ownersClosed++
                }
                check(counts.ownersCreated == counts.ownersClosed)
            }
            clean("inputAssetsUnchanged") { input?.verify(instrumentation.context.assets) }
            clean("ownedBuffersAndBitmapsReleased") {
                input?.clear(state)
                state.bitmaps.forEach { if (!it.isRecycled) it.recycle() }
                check(
                    state.bitmaps.all { it.isRecycled } && state.assetArraysCreated == state
                        .assetArraysCleared && state.pixelArraysCreated == state.pixelArraysCleared,
                )
                check(counts.arraysCreated == counts.arraysCleared)
            }
            clean("savedOcrConfigurationUnchanged") { saved?.let { check(it == savedConfiguration(context)) } }
            clean("modelFilesUnchanged") { modelsBefore?.let { same(it, fingerprintModels(modelDirectory(context))) } }
            clean("sharedIdleAfter") { report.put("idleAfter", NativeDiagnosticIdleGuard.requireIdle(context)) }
            cleanup.put("passed", CLEANUP.all { cleanup.optBoolean(it) })
            val passed = failure == null && complete && cleanup.getBoolean("passed")
            report.put("phase", "TERMINAL").put("collectionComplete", complete).put("passed", passed)
                .put(
                    "failureClass",
                    failure?.javaClass?.name ?: JSONObject.NULL,
                ).put("counts", counters()).put("cleanup", cleanup)
            try {
                output = writeReport(context, runId, report)
            } catch (error: Throwable) {
                if (failure == null) {
                    failure = error
                } else if (failure !== error) {
                    failure?.addSuppressed(error)
                }
            }
            val packet = flags(JSONObject()).put("schemaVersion", 1).put("scope", SCOPE).put("runId", runId)
                .put("phase", "TERMINAL")
                .put("collectionComplete", complete).put(
                    "passed",
                    failure == null && complete && cleanup
                        .getBoolean("passed"),
                )
                .put(
                    "failureClass",
                    failure?.javaClass?.name ?: JSONObject.NULL,
                ).put("counts", counters()).put("cleanup", cleanup)
                .put("output", output ?: JSONObject.NULL)
            instrumentation.sendStatus(
                2,
                Bundle().apply {
                    putString(
                        "capturedNcnnSubregionEvidence",
                        packet
                            .toString(),
                    )
                },
            )
        }
        failure?.let { throw it }
        check(complete)
    }

    private fun validateManifest(
        value: JSONObject,
        input: PaddleCapturedDetectorTest.Inputs,
        source: Bitmap,
        reportSha: String,
    ): JSONArray {
        check(value.keys().asSequence().toSet() == MANIFEST_KEYS)
        check(value.getInt("schemaVersion") == 1 && value.getString("scope") == SCOPE)
        check(
            !value.getBoolean("expectedTextIncluded") && !value.getBoolean("detectorRerunRequested") && !value
                .getBoolean("parentCompletionRequested"),
        )
        check(
            !value.getBoolean(
                "actualReaderInputIdentityProven",
            ) && value.getBoolean("publicOcrAddsItsOwnPaddingOrientationAndRecovery"),
        )
        check(
            value.getString(
                "exclusiveBoundsQuadConversion",
            ) == "x1-1,y1-1" && value.getDouble("syntheticWholeScore") == 0.875,
        )
        val pin = value.getJSONObject("sourceReportPin")
        check(
            pin.keys().asSequence().toSet() == setOf("bytes", "sha256") &&
                pin.getInt("bytes") in 1..MAX_REPORT &&
                pin.getString("sha256") == reportSha,
        )
        same(input.manifestPin, value.getJSONObject("inputManifestPin"))
        same(
            input.metadata,
            value
                .getJSONObject("sourceBitmap"),
        )
        val rows = value.getJSONArray("regions")
        check(rows.length() == 7)
        for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            check(
                row.keys().asSequence().toSet() == setOf(
                    "id",
                    "label",
                    "candidateIndex",
                    "bounds",
                    "scoreBits",
                    "scoreSynthetic",
                ),
            )
            val label = if (index == 0) {
                "WHOLE"
            } else if (index <= 3) {
                "CORE"
            } else {
                "EXPANDED"
            }
            val candidate = if (index == 0) -1 else (index - 1) % 3
            check(
                row.getString(
                    "label",
                ) == label && row.get("candidateIndex") is Int && row.getInt("candidateIndex") == candidate,
            )
            check(row.getString("id") == if (index == 0) "WHOLE" else "${label}_$candidate")
            check(row.get("scoreBits") is Int)
            val score = Float.fromBits(row.getInt("scoreBits"))
            check(score.isFinite() && score in 0f..1f)
            check(row.getBoolean("scoreSynthetic") == (index == 0))
            val b = row.getJSONArray("bounds")
            check(b.length() == 4 && (0..3).all { b.get(it) is Int })
            check(b.getInt(0) >= 0 && b.getInt(1) >= 0 && b.getInt(2) <= source.width && b.getInt(3) <= source.height)
            check(b.getInt(2) - b.getInt(0) >= 2 && b.getInt(3) - b.getInt(1) >= 2)
            if (index == 0) check((0..3).map(b::getInt) == listOf(0, 0, source.width, source.height) && score == 0.875f)
            if (index >= 4) {
                val core = rows.getJSONObject(index - 3)
                val c = core.getJSONArray("bounds")
                check(core.getInt("scoreBits") == row.getInt("scoreBits"))
                check(
                    b.getInt(0) <= c.getInt(0) && b.getInt(1) <= c.getInt(1) && b.getInt(2) >= c.getInt(2) &&
                        b.getInt(3) >= c.getInt(3),
                )
            }
        }
        return rows
    }

    private fun savedConfiguration(context: Context): OcrConfig {
        val raw = PreferenceManager.getDefaultSharedPreferences(context).all.filterKeys { it in OCR_KEYS }
        val captured = raw.mapNotNull { (key, value) ->
            value?.let { InMemoryPreferenceStore.InMemoryPreference(key, it, it) }
        }
        val memory = InMemoryPreferenceStore(captured.asSequence())
        check(memory.getAll().keys == raw.keys && memory.getAll().values.all { it is Preference<*> })
        val preferences = TranslationPreferences(memory)
        val getters: List<Preference<*>> = listOf(
            preferences.minProb,
            preferences.ignoreSfx,
            preferences.stripPad,
            preferences.useBicubic,
            preferences.ocrUnsharp,
            preferences.ocrConcurrency,
        )
        check(getters.map { it.key() }.toSet() == OCR_KEYS)
        for (preference in getters) {
            val key = preference.key()
            val present = raw.containsKey(key)
            val value = raw[key]
            check(
                !present || when (key) {
                    "translation_ignore_sfx", "translation_ocr_unsharp" -> value is Boolean
                    "translation_strip_pad" -> value is Int
                    else -> value is String
                },
            )
            check(
                preference.isSet() == present && preference.get() == if (present) {
                    value
                } else {
                    preference
                        .defaultValue()
                },
            )
        }
        // All non-OCR getters in this mapping see memory defaults, never persistent credentials.
        val config = EngineConfigMapping.buildEngineConfig(preferences, "boxfill").ocr
        check(
            config.configurationDiagnostics() == EngineConfigMapping.diagnosticConfiguration(
                preferences,
                "boxfill",
            ).ocr,
        )
        return config
    }

    private class Counts {
        var ownersCreated = 0
        var ownersClosed = 0
        var warmStarted = 0
        var warmCompleted = 0
        var publicStarted = 0
        var publicCompleted = 0
        var arraysCreated = 0
        var arraysCleared = 0
        fun json(input: PaddleCapturedDetectorTest.State, trace: OcrSelectionDiagnostics.Snapshot) = JSONObject()
            .put("ncnnOwnersCreated", ownersCreated).put("ncnnOwnersClosed", ownersClosed).put(
                "warmUpStarted",
                warmStarted,
            ).put("warmUpCompleted", warmCompleted)
            .put(
                "publicStarted",
                publicStarted,
            ).put(
                "publicCompleted",
                publicCompleted,
            ).put("ownedAssetArraysCreated", arraysCreated).put("ownedAssetArraysCleared", arraysCleared)
            .put("inputAssetArraysCreated", input.assetArraysCreated).put(
                "inputAssetArraysCleared",
                input
                    .assetArraysCleared,
            )
            .put("inputPixelArraysCreated", input.pixelArraysCreated).put(
                "inputPixelArraysCleared",
                input
                    .pixelArraysCleared,
            )
            .put("ownedBitmapsCreated", input.bitmaps.size).put(
                "ownedBitmapsRecycled",
                input.bitmaps.count {
                    it
                        .isRecycled
                },
            )
            .put("traceCalls", trace.callCount).put("traceLines", trace.lineCount).put(
                "traceInferenceEvents",
                trace.events.count { it.type == OcrSelectionDiagnostics.EventType.INFER },
            )
            .put(
                "traceDroppedLines",
                trace.droppedLines,
            ).put(
                "traceDroppedEvents",
                trace.droppedEvents,
            ).put("traceRecordingFailures", trace.recordingFailureCount).put("traceTruncated", trace.truncated)
    }

    private fun readAsset(assets: AssetManager, name: String, cap: Int, counts: Counts): ByteArray {
        val scratch = ByteArray(cap + 1)
        val raw = try {
            assets.open(name).use { stream ->
                var size = 0
                while (size < scratch.size) {
                    val n = stream.read(scratch, size, scratch.size - size)
                    if (n < 0) {
                        break
                    }
                    check(n > 0)
                    size += n
                }
                scratch.copyOf(size)
            }
        } finally {
            scratch.fill(0)
        }
        counts.arraysCreated++
        if (raw.isEmpty() || raw.size > cap) {
            raw.fill(0)
            counts.arraysCleared++
            error("ASSET_BOUND")
        }
        return raw
    }

    private fun modelDirectory(context: Context): File {
        val files = context.filesDir.canonicalFile
        check(files.name == "files" && files.parentFile == File(context.applicationInfo.dataDir).canonicalFile)
        return File(files, "models").also {
            check(
                it.isDirectory && it.canonicalFile == it.absoluteFile && it
                    .parentFile == files,
            )
        }
    }

    private fun fingerprintModels(directory: File) = JSONObject().put(
        "files",
        JSONArray(
            MODEL_NAMES.map { name ->
                val file = File(directory, name)
                check(file.parentFile == directory && file.canonicalFile == file.absoluteFile)
                val before = Os.lstat(file.path)
                check(
                    OsConstants.S_ISREG(before.st_mode) && before.st_uid == Process.myUid() && before
                        .st_nlink == 1L && before.st_size in 1..1024L * 1024 * 1024,
                )
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(8192)
                try {
                    file.inputStream().use { stream ->
                        while (true) {
                            val n = stream.read(buffer)
                            if (n < 0) break
                            check(n > 0)
                            digest.update(buffer, 0, n)
                        }
                    }
                } finally {
                    buffer.fill(0)
                }
                val after = Os.lstat(file.path)
                check(
                    identity(before, after) && before.st_size == after.st_size &&
                        before.st_mtime == after.st_mtime && before.st_mode == after.st_mode,
                )
                JSONObject().put(
                    "name",
                    name,
                ).put("bytes", before.st_size).put("sha256", hex(digest.digest())).put("inode", before.st_ino)
                    .put("device", before.st_dev).put("uid", before.st_uid).put("mode", before.st_mode).put(
                        "links",
                        before.st_nlink,
                    ).put("modifiedSeconds", before.st_mtime)
            },
        ),
    )

    private fun requireTrace(
        value: OcrSelectionDiagnostics.Snapshot,
        maximumCalls: Int = 7,
        maximumInferences: Int = 512,
    ) {
        check(
            !value.truncated && value.droppedLines == 0L && value.droppedEvents == 0L && value
                .recordingFailureCount == 0L,
        )
        check(value.callCount <= maximumCalls && value.events.none { it.errorClass != null })
        check(value.events.count { it.type == OcrSelectionDiagnostics.EventType.INFER } <= maximumInferences)
    }

    private fun eventJson(value: OcrSelectionDiagnostics.Event) = project(value, EVENT_KEYS).put(
        "inputGeometry",
        value.inputGeometry?.let {
            JSONObject().put("orderedQuadFloatBits", JSONArray(it.orderedQuadFloatBits)).put(
                "detectorScoreBits",
                it
                    .detectorScoreBits,
            )
        } ?: JSONObject.NULL,
    )
    private fun parameters(config: OcrConfig) = project(config.configurationDiagnostics(), CONFIG_KEYS)
    private fun project(value: Any, keys: List<String>) = JSONObject().also { json ->
        keys.forEach { key ->
            val item = value.javaClass.methods.single {
                it.name == "get" + key.replaceFirstChar { it.uppercaseChar() } && it.parameterCount == 0
            }.invoke(value)
            check(item == null || item is Enum<*> || item is String || item is Number || item is Boolean)
            json.put(key, if (item is Enum<*>) item.name else item ?: JSONObject.NULL)
        }
    }
    private fun bits(points: List<Pt>) = points.flatMap { listOf(it.x.toRawBits(), it.y.toRawBits()) }
    private fun handle(owner: Ocr) = Ocr::class.java.getDeclaredField("ncnnHandle").apply {
        isAccessible =
            true
    }.getLong(owner)
    private fun sha(value: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(value))
    private fun hex(value: ByteArray) = value.joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun identity(a: StructStat, b: StructStat) = a.st_dev == b.st_dev && a.st_ino == b.st_ino && a
        .st_uid == b.st_uid && a.st_gid == b.st_gid && a.st_nlink == b.st_nlink

    private fun writeReport(
        context: Context,
        runId: String,
        report: JSONObject,
        prefix: String =
            "captured-ncnn-subregions-",
    ): JSONObject {
        check(
            prefix == "captured-ncnn-subregions-" || prefix == REDETECT_PREFIX ||
                prefix == PENDING_PREFIX || prefix == PENDING_POLARITY_PREFIX ||
                prefix == PENDING_PUBLIC_CONTEXT_PREFIX || prefix == PENDING_SQUARE_ORIENTATION_PREFIX ||
                prefix == PENDING_SQUARE_FACTORIAL_PREFIX,
        )
        val cache = context.cacheDir.canonicalFile
        val file = File(cache, "$prefix$runId.json")
        check(
            file.parentFile == cache && file.canonicalFile == file.absoluteFile && !Files.exists(
                file.toPath(),
                NOFOLLOW_LINKS,
            ),
        )
        val raw = report.toString().toByteArray(Charsets.UTF_8)
        var owned: StructStat? = null
        try {
            check(raw.size in 1..MAX_REPORT)
            val fd = Os.open(
                file.path,
                OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants
                    .O_EXCL or OsConstants.O_NOFOLLOW,
                0x180,
            )
            val created = try {
                val before = Os.fstat(fd).also { owned = it }
                var offset = 0
                while (offset < raw.size) {
                    val n = Os.write(fd, raw, offset, min(8192, raw.size - offset))
                    check(n > 0)
                    offset += n
                }
                Os.fsync(fd)
                check(identity(before, Os.fstat(fd)))
                before
            } finally {
                Os.close(fd)
            }
            val stat = Os.lstat(file.path)
            check(identity(created, stat) && OsConstants.S_ISREG(stat.st_mode) && stat.st_uid == Process.myUid())
            check(stat.st_nlink == 1L && (stat.st_mode and 0xFFF) == 0x180 && stat.st_size == raw.size.toLong())
            val readback = ByteArray(raw.size + 1)
            try {
                val readFd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
                try {
                    check(identity(stat, Os.fstat(readFd)))
                    var offset = 0
                    while (offset < readback.size) {
                        val n = Os.read(
                            readFd,
                            readback,
                            offset,
                            readback
                                .size - offset,
                        )
                        if (n == 0) break
                        check(n > 0)
                        offset += n
                    }
                    check(offset == raw.size && raw.indices.all { raw[it] == readback[it] })
                    val after = Os.fstat(readFd)
                    check(
                        identity(stat, after) && stat.st_mode == after
                            .st_mode && stat.st_size == after.st_size,
                    )
                } finally {
                    Os.close(readFd)
                }
            } finally {
                readback.fill(0)
            }
            val after = Os.lstat(file.path)
            check(
                identity(stat, after) && stat.st_mode == after.st_mode &&
                    stat.st_size == after.st_size,
            )
            return JSONObject().put(
                "relativeCacheFile",
                file.name,
            ).put("bytes", raw.size).put("sha256", sha(raw)).put("privateMode0600", true)
                .put("readbackExact", true).put("inode", stat.st_ino).put("device", stat.st_dev).put(
                    "uid",
                    stat
                        .st_uid,
                ).put("links", stat.st_nlink).put("mode", stat.st_mode and 0xFFF)
        } catch (error: Throwable) {
            owned?.let { created ->
                try {
                    if (Files.exists(file.toPath(), NOFOLLOW_LINKS)) {
                        val actual = Os.lstat(file.path)
                        check(
                            identity(created, actual) && OsConstants.S_ISREG(actual.st_mode) && actual
                                .st_uid == Process.myUid(),
                        )
                        check(actual.st_nlink == 1L && (actual.st_mode and 0xFFF) == 0x180)
                        Files.delete(file.toPath())
                        check(!Files.exists(file.toPath(), NOFOLLOW_LINKS))
                    }
                } catch (cleanup: Throwable) {
                    if (cleanup !== error) error.addSuppressed(cleanup)
                }
            }
            throw error
        } finally {
            raw.fill(0)
        }
    }

    companion object {
        private const val PENDING_SCOPE = "PENDING_CAPTURE_NCNN_ROI_REDETECT_ALL_QUADS_ONLY"
        private const val PENDING_PREFIX = "pending-ncnn-roi-"
        private const val PENDING_POLARITY_PREFIX = "pending-ncnn-mask-polarity-"
        private const val PENDING_PUBLIC_CONTEXT_PREFIX = "pending-ncnn-public-context-"
        private const val PENDING_SQUARE_ORIENTATION_PREFIX = "pending-ncnn-square-orientation-"
        private const val PENDING_SQUARE_FACTORIAL_PREFIX = "pending-ncnn-square-factorial-"
        private val PENDING_FILES = linkedMapOf(
            "original.bin" to 16 * 1024 * 1024,
            "progress.json" to OcrProgressCodec.MAX_PAYLOAD_BYTES,
            "raw-mask.bin" to 32 * 1024 * 1024,
            "metadata.json" to 256 * 1024,
            "manifest.json" to 256 * 1024,
            "source-descriptor.json" to 256 * 1024,
            "staging-binding.json" to 256 * 1024,
        )
        private val PENDING_CLEANUP = listOf(
            "sourceAndGeometryPreserved",
            "privateDetectorClosed",
            "privateOcrClosed",
            "inputFilesUnchanged",
            "modelFilesUnchanged",
            "ownedBitmapsReleased",
            "ownedInputArraysCleared",
            "sharedIdleAfter",
        )
        private const val SCOPE = "SEALED_201_CROP_NCNN_PUBLIC_SUBREGIONS_ONLY"
        private const val REDETECT_SCOPE = "SEALED_201_CROP_NCNN_REDETECT_ALL_QUADS_ONLY"
        private const val REDETECT_PREFIX = "captured-ncnn-redetect-"
        private const val REDETECT_CAP = 64
        private val DETECTOR_CONFIG_KEYS = listOf(
            "minSideBits",
            "segThresholdBits",
            "dbnetInputSize",
            "detectUnsharp",
            "dbBinThresholdBits",
            "dbBoxThresholdBits",
            "dbUnclipRatioBits",
        )
        private const val MAX_REPORT = 4 * 1024 * 1024
        private val UUID_PATTERN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val SHA_PATTERN = Regex("[0-9a-f]{64}")
        private val OCR_KEYS = setOf(
            "translation_min_prob",
            "translation_ignore_sfx",
            "translation_strip_pad",
            "translation_use_bicubic",
            "translation_ocr_unsharp",
            "translation_ocr_concurrency",
        )
        private val CONFIG_KEYS = listOf(
            "textHeight", "minTextLength", "ignoreBubble", "minProbBits",
            "stripPad", "concurrent", "concurrency", "useBicubic", "ocrUnsharp", "ncnnFp16Storage",
            "ncnnFp16Arith", "ncnnMixed", "horizontalContextPolicy", "horizontalCropPolicy",
        )
        private val NET_KEYS = listOf(
            "numThreads", "openmpBlocktime", "lightmode", "useWinogradConvolution",
            "useWinograd23Convolution", "useWinograd43Convolution", "useWinograd63Convolution",
            "useSgemmConvolution", "usePackingLayout", "useFp16Packed", "useFp16Storage", "useFp16Arithmetic",
            "useBf16Storage", "useBf16Packed", "useInt8Inference", "useInt8Packed", "useInt8Storage",
            "useInt8Arithmetic", "useLocalPoolAllocator", "useMappedModelLoading", "useA53A55OptimizedKernel",
            "useVulkanCompute",
        )
        private val EVENT_KEYS = listOf(
            "callOrdinal", "lineIndex", "attemptIndex", "type", "role", "reason",
            "stripPad", "bicubic", "direction", "stripWidth", "stripHeight", "requestedMargin", "actualMargin",
            "selectedMargin", "stemEvaluation", "text", "probabilityBits", "inputWidth", "inputHeight",
            "chwSha256", "quadSha256", "bodyMode", "bodyEnd", "originalText", "bodyText", "correctedText",
            "accepted", "intentionallyKept", "nativeCallsStarted", "nativeCallsCompleted", "errorClass",
        )
        private val MODEL_NAMES = listOf(
            "dbnet_detect.ncnn.param",
            "dbnet_detect.ncnn.bin",
            "ocr_48px_ctc.ncnn.param",
            "ocr_48px_ctc_mixed.ncnn.param",
            "ocr_48px_ctc.ncnn.bin",
            "mit_aot_fixed512.ncnn.param",
            "mit_aot_fixed512.ncnn.bin",
        )
        private val MANIFEST_KEYS = setOf(
            "schemaVersion", "scope", "sourceReportPin", "inputManifestPin",
            "sourceBitmap", "regions", "expectedTextIncluded", "syntheticWholeScore", "detectorRerunRequested",
            "parentCompletionRequested", "actualReaderInputIdentityProven",
            "publicOcrAddsItsOwnPaddingOrientationAndRecovery", "exclusiveBoundsQuadConversion",
        )
        private val CLEANUP = listOf(
            "sourceAndGeometryPreserved",
            "privateOcrClosed",
            "inputAssetsUnchanged",
            "ownedBuffersAndBitmapsReleased",
            "savedOcrConfigurationUnchanged",
            "modelFilesUnchanged",
            "sharedIdleAfter",
        )
        private fun flags(value: JSONObject): JSONObject {
            value.put("scope", SCOPE).put("diagnosticOnly", true).put(
                "hostRawPreferenceProtectionRequired",
                true,
            ).put("partialResultsOnly", true)
                .put(
                    "fullContentQuality",
                    "NOT_ASSESSED_NO_GROUND_TRUTH",
                ).put("allLinesAreFreshDiagnosticObjects", true)
                .put(
                    "publicOcrAddsItsOwnPaddingOrientationAndRecovery",
                    true,
                ).put("warmUpInternalForwardCountMeasured", false)
                .put("jniInternalForwardCountMeasured", false)
                .put(
                    "controllerResourceCounterScope",
                    "Returned manifest/dictionary arrays, Inputs loader asset/pixel arrays and owned source bitmap; " +
                        "helper evidence/hash/verification/report and OCR/trace/JSON/stream internals excluded",
                )
            for (key in listOf(
                "actualReaderInputIdentityProven", "publicOcrPaddleInputIdentityProven",
                "productionCandidateEvaluated", "parentCompletionEvaluated", "parentTextWritten",
                "childNonBlankIsParentCompletion", "qualityPromotion", "promotionEligible",
                "expectedTextPassedToModel", "rawTextNormalizationRequested", "networkRequestedByTest",
                "loadedModelIdentityProven",
            )) {
                value.put(key, false)
            }
            for (key in listOf(
                "settingsWritesRequestedByTest",
                "databaseCallsByTest",
                "readerCallsByTest",
                "llmCallsByTest",
                "detectorCallsByTest",
                "paddleCallsByTest",
                "ortSessionRunsByTest",
                "externalModelStageFilesCreated",
            )) {
                value.put(key, 0)
            }
            return value
        }
    }
}
