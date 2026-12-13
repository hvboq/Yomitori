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
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.crash.TraceLog
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.AnalysisRgb
import li.joye.yakuyomi.engine.EngineRuntimeDiagnosticsApi
import li.joye.yakuyomi.engine.EngineTrace
import li.joye.yakuyomi.engine.HorizontalOcrContextPolicy
import li.joye.yakuyomi.engine.HorizontalOcrCropPolicy
import li.joye.yakuyomi.engine.InternalEngineApi
import li.joye.yakuyomi.engine.Ocr
import li.joye.yakuyomi.engine.OcrConfig
import li.joye.yakuyomi.engine.OcrRuntimeSnapshot
import li.joye.yakuyomi.engine.OcrSelectionDiagnostics
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.TextLine
import li.joye.yakuyomi.engine.Yakuyomi
import li.joye.yakuyomi.engine.configurationDiagnostics
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Private current-Reader replay probes and an independently admitted generated native quality probe.
 * No detector, Reader UI, translation client, settings mutation or quality promotion is requested.
 */
@OptIn(InternalEngineApi::class, EngineRuntimeDiagnosticsApi::class)
@RunWith(AndroidJUnit4::class)
class ReaderOcrExactReplayDiagnosticTest {
    @Test
    fun replayReaderPendingLinesAndCompareOcrPrecision() {
        Executors.newSingleThreadExecutor { task -> Thread(task, "reader-ocr-exact-replay") }
            .asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) {
                    withTimeout(15 * 60 * 1000L) { collect() }
                }
            }
    }

    @Test
    fun replayCurrentInputsThenEvaluateRowSplit() {
        Executors.newSingleThreadExecutor { task -> Thread(task, "reader-ocr-row-split") }
            .asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) {
                    withTimeout(15 * 60 * 1000L) { collect(rowSplit = true) }
                }
            }
    }

    @Test
    fun evaluateGeneratedRowSplitQualityWithoutReaderInputs() {
        Executors.newSingleThreadExecutor { task -> Thread(task, "reader-ocr-row-neutral") }
            .asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) {
                    withTimeout(15 * 60 * 1000L) { collectNeutralRowSplit() }
                }
            }
    }

    @Test
    fun collectHorizontalFullGlyphControlWithoutReaderInputs() {
        Executors.newSingleThreadExecutor { task -> Thread(task, "reader-ocr-full-glyph-control") }
            .asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) {
                    withTimeout(15 * 60 * 1000L) { collectNeutralRowSplit(fullGlyphControl = true) }
                }
            }
    }

    @Test
    fun compareCapturedQuadRecognizersWithoutReader() {
        Executors.newSingleThreadExecutor { task -> Thread(task, "captured-quad-recognition") }
            .asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) { withTimeout(15 * 60 * 1000L) { collectCapturedQuadRecognition() } }
            }
    }

    @Test
    fun evaluateCapturedRowsWithoutReader() {
        Executors.newSingleThreadExecutor { task -> Thread(task, "captured-row-recognition") }
            .asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) {
                    withTimeout(15 * 60 * 1000L) { collectCapturedQuadRecognition(rowComponents = true) }
                }
            }
    }

    @Test
    fun captureNaturalCropPixelsWithoutRecognition() {
        Executors.newSingleThreadExecutor { task -> Thread(task, "captured-crop-pixels") }
            .asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) { withTimeout(5 * 60 * 1000L) { collectCapturedCropPixels() } }
            }
    }

    private suspend fun collectCapturedCropPixels() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        check(arguments.getString("capturedCropPixels") == "true") { "EXPLICIT_CAPTURED_CROP_PIXELS_OPT_IN_REQUIRED" }
        check(arguments.getString("configureTranslation") != "true") { "PERSISTENT_CONFIGURATION_FORBIDDEN" }
        val runId = checkNotNull(arguments.getString("capturedCropPixelsRunId"))
        check(UUID_PATTERN.matches(runId) && UUID.fromString(runId).toString() == runId)
        val context = instrumentation.targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS) { "ARM64_AUDIT_REQUIRED" }
        val state = CapturedQuadState()
        var exportArraysCreated = 0
        var exportArraysCleared = 0
        fun counts() = state.json().put("exportArgbByteArraysCreated", exportArraysCreated)
            .put("exportArgbByteArraysCleared", exportArraysCleared)
        val cleanup = JSONObject()
        val report = capturedCropFlags(JSONObject()).put("schemaVersion", 1).put("runId", runId)
        var input: CapturedQuadInput? = null
        var native: Ocr? = null
        var constructionAttempted = false
        var modelBefore: JSONObject? = null
        var failure: Throwable? = null
        var collected = false
        var output: OutputFact? = null
        fun progress(phase: String) {
            instrumentation.sendStatus(
                2,
                Bundle().apply {
                    putString(
                        "capturedCropPixelsProgress",
                        JSONObject().put("schemaVersion", 1).put("runId", runId).put("scope", CAPTURED_CROP_SCOPE)
                            .put("phase", phase).put("counts", counts()).toString(),
                    )
                },
            )
        }
        try {
            check(!TraceLog.isEnabled && EngineTrace.sink == null) { "GLOBAL_TRACE_MUST_REMAIN_DISABLED" }
            report.put("idleBefore", NativeDiagnosticIdleGuard.requireIdle(context))
            modelBefore = fingerprintModels(modelDirectory(context))
            report.put("modelsBefore", modelBefore)
            progress("CAPTURE_INPUTS")
            val captured = capturedQuadInput(instrumentation.context.assets, state).also { input = it }
            report.put("inputManifest", captured.manifest).put("inputAssetPins", captured.pins)
                .put(
                    "sourceOcrConfigurationEvidence",
                    captured.manifest.getJSONObject("sourceOcrConfigurationEvidence"),
                )
                .put("originalBitmap", captured.originalBitmap)
                .put("sourceLineGeometry", JSONObject(captured.geometry.toString()))
            currentCoroutineContext().ensureActive()
            val config = OcrConfig()
            sameJson(captured.manifest.getJSONObject("expectedOcrConfiguration"), configurationJson(config))
            capturedObservedConfiguration(captured.manifest.getJSONObject("sourceOcrConfigurationEvidence"), config)
            report.put("currentOcrConfiguration", configurationJson(config))
                .put("currentConfigurationMatchesManifest", true).put("historicalFullRuntimeSnapshotRecorded", false)
            progress("NATURAL_CROP")
            val dictionaryBytes = capturedAssetBytes(context.assets, "models/alphabet-all-v5.txt", 2L * 1024 * 1024)
            state.inputAssetByteArraysCreated++
            val dictionary = try {
                dictionaryBytes.inputStream().bufferedReader().use { it.readLines() }.also { check(it.size == 19_264) }
            } finally {
                dictionaryBytes.fill(0)
                state.inputAssetByteArraysCleared++
            }
            constructionAttempted = true
            val ocr = Ocr(File(modelDirectory(context), "ocr_48px_ctc.ncnn.param").path, dictionary, config).also {
                native = it
                state.ncnnOwnersCreated++
            }
            report.put("runtimeAfterConstruction", runtimeJson(ocr.runtimeDiagnostics()))
            currentCoroutineContext().ensureActive()
            val reconstruction = Reconstruction(ocr)
            val crop = reconstruction.ownedCrop(captured.page, captured.reference, 0).also { state.bitmaps += it }
            check(crop.width in 2..4096 && crop.height in 2..256 && crop.width.toLong() * crop.height <= 262144)
            val primary = captured.reference.events.single {
                it.getInt("attemptIndex") == 0 && it.getString("type") == "INFER" && it.getString("role") == "PRIMARY"
            }
            val verified = reconstruction.verifyOwnedCrop(crop, primary)
            report.put(
                "savedSourceChwEvidence",
                JSONObject().put("width", verified.getInt("width")).put("height", verified.getInt("height"))
                    .put("actualMargin", verified.getInt("actualMargin"))
                    .put("chwSha256", verified.getString("chwSha256"))
                    .put("savedSourceChwExact", true).put("freshActualOcrInputObserved", false)
                    .put("normalWarpEqualityWith199NotYetHostVerified", true),
            )
            val evidence = bitmapEvidence(crop)
            report.put("naturalCropBitmap", evidence).put("cropAlphaMetadataModified", false)
            progress("EXPORT_PIXELS")
            val pixels = IntArray(crop.width * crop.height)
            state.ownedPixelArraysCreated++
            try {
                crop.getPixels(pixels, 0, crop.width, 0, 0, crop.width, crop.height)
                val raw = ByteArray(pixels.size * 4)
                exportArraysCreated++
                try {
                    check(raw.size in 1..1024 * 1024)
                    for (index in pixels.indices) {
                        for (byte in 0..3) raw[index * 4 + byte] = (pixels[index] ushr (byte * 8)).toByte()
                    }
                    val hash = sha(raw)
                    check(hash == evidence.getString("logicalArgb32LeSha256"))
                    report.put(
                        "logicalArgb32LeExport",
                        JSONObject().put("format", "logical-getPixels-argb32-little-endian-v1")
                            .put("width", crop.width).put("height", crop.height).put("density", crop.density)
                            .put("bytes", raw.size).put("sha256", hash)
                            .put("base64", Base64.encodeToString(raw, Base64.NO_WRAP))
                            .put(
                                "pixelByteOrder",
                                "B,G,R,A; least significant byte first " +
                                    "from each logical ARGB Int",
                            ),
                    )
                    sameJson(evidence, bitmapEvidence(crop))
                } finally {
                    raw.fill(0)
                    exportArraysCleared++
                }
            } finally {
                pixels.fill(0)
                state.ownedPixelArraysCleared++
            }
            currentCoroutineContext().ensureActive()
            collected = true
        } catch (error: Throwable) {
            failure = error
        } finally {
            fun clean(key: String, block: () -> Unit) {
                try {
                    block()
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
            clean("originalRasterAndGeometryPreserved") {
                input?.let {
                    sameJson(it.originalBitmap, bitmapEvidence(it.page))
                    sameJson(report.getJSONObject("sourceLineGeometry"), it.geometry)
                    val line = it.reference.fresh()
                    check(
                        geometryBits(line.quad) == it.reference.bits &&
                            line.score.toRawBits() == it.reference.scoreBits,
                    )
                }
            }
            clean("privateOcrClosed") {
                check(native != null || !constructionAttempted) { "FAILED_OCR_CONSTRUCTOR_CLOSE_NOT_PROVEN" }
                native?.let {
                    it.close()
                    check(handle(it) == 0L)
                    state.ncnnOwnersClosed++
                }
                check(state.ncnnOwnersCreated == state.ncnnOwnersClosed)
            }
            clean("ownedBitmapsRecycled") {
                state.bitmaps.forEach { if (!it.isRecycled) it.recycle() }
                check(state.bitmaps.all { it.isRecycled })
            }
            clean("temporaryArraysCleared") {
                check(state.inputAssetByteArraysCreated == state.inputAssetByteArraysCleared)
                check(state.ownedPixelArraysCreated == state.ownedPixelArraysCleared)
                check(exportArraysCreated == exportArraysCleared)
            }
            clean("modelsUnchanged") {
                val after = fingerprintModels(modelDirectory(context))
                report.put("modelsAfter", after)
                sameJson(checkNotNull(modelBefore), after)
            }
            clean("inputAssetsUnchanged") { checkNotNull(input).verifyAssets(instrumentation.context.assets) }
            clean("sharedIdleAfter") {
                check(!TraceLog.isEnabled && EngineTrace.sink == null)
                report.put("idleAfter", NativeDiagnosticIdleGuard.requireIdle(context))
            }
            cleanup.put(
                "passed",
                listOf(
                    "originalRasterAndGeometryPreserved",
                    "privateOcrClosed",
                    "ownedBitmapsRecycled",
                    "temporaryArraysCleared",
                    "modelsUnchanged",
                    "inputAssetsUnchanged",
                    "sharedIdleAfter",
                ).all { cleanup.optBoolean(it) },
            )
            report.put("phase", "TERMINAL").put("passed", failure == null)
                .put("collectionComplete", collected && failure == null)
                .put("counts", counts()).put("cleanup", cleanup).put("ocrConstructionAttempted", constructionAttempted)
                .put("failureClass", failure?.javaClass?.name ?: JSONObject.NULL)
            try {
                val bytes = report.toString().toByteArray(Charsets.UTF_8)
                try {
                    check(bytes.size in 1..MAX_OUTPUT_BYTES)
                    output = writeExclusive(context, runId, bytes, "captured-crop-pixels")
                } finally {
                    bytes.fill(0)
                }
            } catch (error: Throwable) {
                if (failure == null) {
                    failure = error
                } else if (failure !== error) {
                    failure?.addSuppressed(error)
                }
            }
            val packet = capturedCropFlags(JSONObject()).put("schemaVersion", 1).put("runId", runId)
                .put("phase", "TERMINAL").put("passed", failure == null)
                .put("collectionComplete", collected && failure == null)
                .put("counts", counts()).put("cleanup", cleanup).put("outputRetainedForHost", output != null)
                .put("outputRelativeCacheFile", output?.name ?: JSONObject.NULL)
                .put("outputBytes", output?.bytes ?: JSONObject.NULL)
                .put("outputSha256", output?.sha256 ?: JSONObject.NULL)
                .put("failureClass", failure?.javaClass?.name ?: JSONObject.NULL)
            instrumentation.sendStatus(2, Bundle().apply { putString("capturedCropPixelsEvidence", packet.toString()) })
        }
        failure?.let { throw it }
    }

    private suspend fun collectCapturedQuadRecognition(rowComponents: Boolean = false) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        val argumentPrefix = if (rowComponents) "capturedRowRecognition" else "capturedQuadRecognition"
        val outputPrefix = if (rowComponents) "captured-row-recognition" else "captured-quad-recognition"
        val scope = if (rowComponents) CAPTURED_ROW_SCOPE else CAPTURED_QUAD_SCOPE
        check(arguments.getString(argumentPrefix) == "true") { "EXPLICIT_CAPTURED_RECOGNITION_OPT_IN_REQUIRED" }
        check(arguments.getString("configureTranslation") != "true") { "PERSISTENT_CONFIGURATION_FORBIDDEN" }
        val runId = checkNotNull(arguments.getString(argumentPrefix + "RunId"))
        check(UUID_PATTERN.matches(runId) && UUID.fromString(runId).toString() == runId)
        val context = instrumentation.targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS) { "ARM64_AUDIT_REQUIRED" }
        val state = CapturedQuadState()
        val cleanup = JSONObject()
        val report = capturedRecognitionFlags(JSONObject(), rowComponents).put("schemaVersion", 1).put("runId", runId)
        var failure: Throwable? = null
        var collected = false
        var output: OutputFact? = null
        var input: CapturedQuadInput? = null
        var native: Ocr? = null
        var probe: PaddleRecognizerProbe? = null
        var probeConstructionAttempted = false
        var lease: PaddleRecognitionQualityTest.CapturedProbeAssets? = null
        var modelBefore: JSONObject? = null
        var currentLine: TextLine? = null
        var rows: CapturedRows? = null
        val serializers = PaddleRecognitionQualityTest()
        fun progress(phase: String) {
            instrumentation.sendStatus(
                2,
                Bundle().apply {
                    putString(
                        argumentPrefix + "Progress",
                        JSONObject().put("schemaVersion", 1).put("runId", runId).put("scope", scope)
                            .put("phase", phase).put("counts", state.json()).toString(),
                    )
                },
            )
        }
        fun syncProbe() {
            probe?.statistics()?.let {
                state.paddleSessionRunStarted = it.sessionRunStarted
                state.paddleSessionRunCompleted = it.sessionRunCompleted
                state.paddleSessionCloseAttempts = it.sessionCloseAttempts
                state.paddleSessionCloseCompleted = it.sessionCloseCompleted
            }
        }
        try {
            check(!TraceLog.isEnabled && EngineTrace.sink == null) { "GLOBAL_TRACE_MUST_REMAIN_DISABLED" }
            report.put("idleBefore", NativeDiagnosticIdleGuard.requireIdle(context))
            modelBefore = fingerprintModels(modelDirectory(context))
            report.put("modelsBefore", modelBefore)
            progress("CAPTURE_INPUTS")
            val captured = capturedQuadInput(instrumentation.context.assets, state).also { input = it }
            report.put("inputManifest", captured.manifest).put("inputAssetPins", captured.pins)
                .put(
                    "sourceOcrConfigurationEvidence",
                    captured.manifest.getJSONObject("sourceOcrConfigurationEvidence"),
                )
                .put("originalBitmap", captured.originalBitmap)
                .put("sourceLineGeometry", captured.geometry)
                .put("sourceColorSpaceIdentityRecorded", false)
                .put(
                    "controllerResourceCounterScope",
                    if (rowComponents) {
                        "Returned input payloads, owned page/crop/child/inverse bitmaps and pixel arrays; " +
                            "generated geometry has separate counters"
                    } else {
                        "Returned full input payload arrays and page/crop/inverse owners only"
                    },
                )
                .put("nativeAndProbeInternalAllocationsCounted", false)
                .put("historicalTraceRawTextExported", false).put("currentRawTextRecordedInPrivateReport", true)
                .put("ncnnWarmupInternalForwardCountMeasured", false)
            val config = OcrConfig()
            sameJson(captured.manifest.getJSONObject("expectedOcrConfiguration"), configurationJson(config))
            capturedObservedConfiguration(captured.manifest.getJSONObject("sourceOcrConfigurationEvidence"), config)
            report.put("currentOcrConfiguration", configurationJson(config))
                .put("currentConfigurationMatchesManifest", true).put("historicalFullRuntimeSnapshotRecorded", false)
            if (rowComponents) {
                progress("GENERATED_GEOMETRY_GATE")
                val geometry = ReaderOcrRowComponentQualityTest.evaluate(captured.page.density)
                report.put("generatedGeometryGate", geometry).put("geometryGatePassed", geometry.getBoolean("passed"))
            }
            progress("NCNN_BASELINE")
            val dictionaryBytes = capturedAssetBytes(context.assets, "models/alphabet-all-v5.txt", 2L * 1024 * 1024)
            state.inputAssetByteArraysCreated++
            val dictionary = try {
                dictionaryBytes.inputStream().bufferedReader().use { it.readLines() }.also { check(it.size == 19_264) }
            } finally {
                dictionaryBytes.fill(0)
                state.inputAssetByteArraysCleared++
            }
            val collector = OcrSelectionDiagnostics(
                maxLines = if (rowComponents) 16 else 8,
                maxEvents = if (rowComponents) 2048 else 512,
            )
            val ocr = Ocr(File(modelDirectory(context), "ocr_48px_ctc.ncnn.param").path, dictionary, config, collector)
                .also {
                    native = it
                    state.ncnnOwnersCreated++
                }
            state.ncnnWarmUpStarted++
            ocr.warmUp()
            state.ncnnWarmUpCompleted++
            currentCoroutineContext().ensureActive()
            val line = captured.reference.fresh().also { currentLine = it }
            state.ncnnPublicStarted++
            val kept = ocr.recognize(captured.page, listOf(line))
            state.ncnnPublicCompleted++
            currentCoroutineContext().ensureActive()
            val snapshot = collector.snapshot()
            state.ncnnTraceInferenceBoundaries = snapshot.events.count { it.type.name == "INFER" }
            val baseline = JSONObject().put("runtime", runtimeJson(ocr.runtimeDiagnostics()))
                .put("traceSnapshot", snapshotJson(snapshot)).put("events", JSONArray(snapshot.events.map(::eventJson)))
                .put("rawText", line.text).put("intentionallyKept", line in kept)
                .put("perLineTraceParity", false).put("globalInterleavingCompared", false)
                .put("sourceMetadataEventCount", captured.reference.events.size)
                .put("currentMetadataEventCount", snapshot.events.count { it.lineIndex == 0 })
                .put("sourceInferenceBoundaries", captured.reference.events.count { it.getString("type") == "INFER" })
                .put("historicalCandidateRawTextCompared", false)
            report.put("ncnnBaseline", baseline)
            capturedTraceParity(captured.reference, snapshot, line, kept)
            baseline.put("perLineTraceParity", true)
            progress("CROP_GATE")
            val reconstruction = Reconstruction(ocr)
            val crop = reconstruction.ownedCrop(captured.page, captured.reference, 0).also { state.bitmaps += it }
            val primary = captured.reference.events.single {
                it.getInt("attemptIndex") == 0 && it.getString("type") == "INFER" && it.getString("role") == "PRIMARY"
            }
            val normal = JSONObject().put("sourceWarpEvidence", bitmapEvidence(crop))
                .put("verifiedNcnnInput", reconstruction.verifyOwnedCrop(crop, primary))
            report.put("normalCrop", normal)
            val cropHash = pixelSha(crop, false)
            crop.setHasAlpha(false)
            check(pixelSha(crop, false) == cropHash)
            normal.put("paddleInputBitmap", bitmapEvidence(crop)).put("ownedCropOpaqueMetadataPrepared", true)
                .put("ownedCropPixelsUnchanged", true).put("axisAlignedSourceBboxUsed", false)
            if (rowComponents) {
                progress("PIXEL_COMPONENT_PLAN")
                rows = prepareCapturedRows(crop, state, report)
            }
            if (!rowComponents || checkNotNull(rows).plan.planned) {
                progress("PADDLE_RECOGNIZER")
                val staged = PaddleRecognitionQualityTest.createCapturedProbeAssets(
                    context,
                    instrumentation.context.assets,
                    runId,
                )
                    .also { lease = it }
                val prepared = staged.prepare()
                report.put("paddleModelAssets", staged.evidence())
                probeConstructionAttempted = true
                val paddle = PaddleRecognizerProbe(prepared.modelFile, prepared.dictionary).also {
                    probe = it
                    state.paddleOwnersCreated++
                }
                state.paddleWarmUpStarted++
                currentCoroutineContext().ensureActive()
                report.put("paddleWarmUp", serializers.observationJson(paddle.warmUp()))
                state.paddleWarmUpCompleted++
                syncProbe()
                currentCoroutineContext().ensureActive()
                if (rowComponents) {
                    recognizeCapturedRows(
                        ocr, collector, paddle, checkNotNull(rows), state, report, serializers, ::progress, ::syncProbe,
                    )
                } else {
                    progress("PADDLE_NORMAL")
                    val beforeNormal = bitmapEvidence(crop)
                    state.paddlePublicStarted++
                    report.put("paddleNormal", serializers.observationJson(paddle.recognize(crop)))
                    state.paddlePublicCompleted++
                    syncProbe()
                    currentCoroutineContext().ensureActive()
                    sameJson(beforeNormal, bitmapEvidence(crop))
                    val inverse = capturedInverse(crop, state)
                    val beforeInverse = bitmapEvidence(inverse)
                    report.put("inverseCrop", beforeInverse)
                        .put(
                            "inversePolicy",
                            "RGB channel complement AFTER the verified normal owned crop; original alpha retained",
                        )
                    progress("PADDLE_INVERSE")
                    state.paddlePublicStarted++
                    report.put("paddleInverse", serializers.observationJson(paddle.recognize(inverse)))
                    state.paddlePublicCompleted++
                    syncProbe()
                    currentCoroutineContext().ensureActive()
                    sameJson(beforeInverse, bitmapEvidence(inverse))
                    sameJson(beforeNormal, bitmapEvidence(crop))
                }
                val stats = paddle.statistics()
                val expectedRecognizeCalls = if (rowComponents) checkNotNull(rows).plan.groups.size * 2 else 2
                check(stats.warmUpCalls == 1 && stats.recognizeCalls == expectedRecognizeCalls)
                check(
                    stats.sessionRunStarted == 1 + expectedRecognizeCalls &&
                        stats.sessionRunCompleted == 1 + expectedRecognizeCalls,
                )
                check(
                    stats.sessionCloseAttempts == 0 && stats.sessionCloseCompleted == 0 &&
                        !stats.closed && !stats.closingRequested,
                )
            }
            if (rowComponents) {
                val candidateStatus = when {
                    !report.getBoolean("geometryGatePassed") -> "GEOMETRY_GATE_FAILED"
                    checkNotNull(rows).plan.planned -> "COLLECTED_WITHOUT_FULL_CONTENT_GROUND_TRUTH"
                    else -> "PLAN_REJECTED"
                }
                report.put("candidateStatus", candidateStatus)
                    .put("childComparisonCollectionComplete", checkNotNull(rows).plan.planned)
                    .put(
                        "childComparisonNotStartedReason",
                        if (checkNotNull(rows).plan.planned) JSONObject.NULL else "PLAN_REJECTED",
                    )
            }
            collected = true
        } catch (error: Throwable) {
            failure = error
        } finally {
            fun clean(key: String, block: () -> Unit) {
                try {
                    block()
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
            clean("originalRasterAndGeometryPreserved") {
                input?.let {
                    sameJson(it.originalBitmap, bitmapEvidence(it.page))
                    currentLine?.let { line ->
                        check(
                            geometryBits(line.quad) == it.reference.bits &&
                                line.score.toRawBits() == it.reference.scoreBits,
                        )
                    }
                }
            }
            clean("privateOcrClosed") {
                native?.let {
                    it.close()
                    check(handle(it) == 0L)
                    state.ncnnOwnersClosed++
                }
                check(state.ncnnOwnersCreated == state.ncnnOwnersClosed)
            }
            clean("paddleProbeClosed") {
                check(probe != null || !probeConstructionAttempted) { "FAILED_PROBE_CONSTRUCTOR_CLOSE_NOT_PROVEN" }
                probe?.let {
                    report.put("probeStatisticsBeforeClose", serializers.statisticsJson(it.statistics()))
                    try {
                        it.close()
                    } finally {
                        syncProbe()
                        report.put("probeStatisticsAfterClose", serializers.statisticsJson(it.statistics()))
                    }
                    check(it.closed && it.statistics().sessionCloseCompleted == 1)
                    state.paddleOwnersClosed++
                }
                check(state.paddleOwnersCreated == state.paddleOwnersClosed)
            }
            clean("paddleModelAssetsRemoved") {
                lease?.let {
                    try {
                        val proof = it.cleanupAfterProbeClosed(cleanup.optBoolean("paddleProbeClosed"))
                        check(proof.getBoolean("passed"))
                        if (collected) {
                            check(proof.getInt("stagedFilesRemoved") == 3 && proof.getBoolean("stageDirectoryRemoved"))
                        }
                    } finally {
                        val evidence = it.evidence()
                        report.put("paddleModelAssets", evidence)
                        state.stagedFilesRemoved = evidence.optInt("stagedFilesRemoved", 0)
                    }
                }
            }
            clean("ownedBitmapsRecycled") {
                state.bitmaps.forEach { if (!it.isRecycled) it.recycle() }
                check(state.bitmaps.all { it.isRecycled })
            }
            if (rowComponents) {
                clean("rowPlannerBuffersCleared") {
                    rows?.let {
                        it.plan.clear()
                        check(it.plan.supportAssignment.all { owner -> owner == -1 })
                        it.pixels.fill(0)
                        state.ownedPixelArraysCleared++
                    }
                }
            }
            clean("temporaryArraysCleared") {
                check(state.inputAssetByteArraysCreated == state.inputAssetByteArraysCleared)
                check(state.ownedPixelArraysCreated == state.ownedPixelArraysCleared)
            }
            clean("modelsUnchanged") {
                val after = fingerprintModels(modelDirectory(context))
                report.put("modelsAfter", after)
                sameJson(checkNotNull(modelBefore), after)
            }
            clean("inputAssetsUnchanged") { checkNotNull(input).verifyAssets(instrumentation.context.assets) }
            clean("sharedIdleAfter") {
                check(!TraceLog.isEnabled && EngineTrace.sink == null)
                report.put("idleAfter", NativeDiagnosticIdleGuard.requireIdle(context))
            }
            cleanup.put(
                "passed",
                CAPTURED_QUAD_CLEANUP.all { cleanup.optBoolean(it) } &&
                    (!rowComponents || cleanup.optBoolean("rowPlannerBuffersCleared")),
            )
            report.put("phase", "TERMINAL").put("passed", failure == null)
                .put(
                    "collectionComplete",
                    collected && failure == null,
                ).put("counts", state.json()).put("cleanup", cleanup)
                .put("collectionStatus", if (collected && failure == null) "COMPLETE" else "FAILED")
                .put("probeConstructionAttempted", probeConstructionAttempted)
                .put("failureClass", failure?.javaClass?.name ?: JSONObject.NULL)
            try {
                val bytes = report.toString().toByteArray(Charsets.UTF_8)
                try {
                    check(bytes.size in 1..MAX_OUTPUT_BYTES)
                    output = writeExclusive(context, runId, bytes, outputPrefix)
                } finally {
                    bytes.fill(0)
                }
            } catch (error: Throwable) {
                if (failure == null) {
                    failure = error
                } else if (failure !== error) {
                    failure?.addSuppressed(error)
                }
            }
            val packet = capturedRecognitionFlags(
                JSONObject(),
                rowComponents,
            ).put("schemaVersion", 1).put("runId", runId)
                .put("phase", "TERMINAL").put("passed", failure == null)
                .put(
                    "collectionComplete",
                    collected && failure == null,
                ).put("counts", state.json()).put("cleanup", cleanup)
                .put("collectionStatus", if (collected && failure == null) "COMPLETE" else "FAILED")
                .put("outputRetainedForHost", output != null).put(
                    "outputRelativeCacheFile",
                    output?.name ?: JSONObject.NULL,
                )
                .put("outputBytes", output?.bytes ?: JSONObject.NULL).put(
                    "outputSha256",
                    output?.sha256 ?: JSONObject.NULL,
                )
                .put("failureClass", failure?.javaClass?.name ?: JSONObject.NULL)
            if (rowComponents) {
                for (key in listOf("candidateStatus", "geometryGatePassed", "childComparisonCollectionComplete")) {
                    packet.put(key, report.opt(key) ?: JSONObject.NULL)
                }
            }
            instrumentation.sendStatus(
                2,
                Bundle().apply {
                    putString(argumentPrefix + "Evidence", packet.toString())
                },
            )
        }
        failure?.let { throw it }
    }

    private data class CapturedRows(
        val crop: Bitmap,
        val pixels: IntArray,
        val plan: ReaderOcrRowComponentPlanner.Plan,
    )

    private fun prepareCapturedRows(crop: Bitmap, state: CapturedQuadState, report: JSONObject): CapturedRows {
        check(crop.width in 2..4096 && crop.height in 2..256 && crop.width.toLong() * crop.height <= 262144)
        val before = bitmapEvidence(crop)
        val pixels = IntArray(crop.width * crop.height)
        state.ownedPixelArraysCreated++
        var plan: ReaderOcrRowComponentPlanner.Plan? = null
        var transferred = false
        try {
            AnalysisRgb.acquire(crop).use {
                it.bitmap.getPixels(pixels, 0, crop.width, 0, 0, crop.width, crop.height)
            }
            check(pixels.all { it ushr 24 == 255 })
            val candidate = ReaderOcrRowComponentPlanner.plan(pixels, crop.width, crop.height).also { plan = it }
            sameJson(before, bitmapEvidence(crop))
            val after = IntArray(pixels.size)
            state.ownedPixelArraysCreated++
            try {
                AnalysisRgb.acquire(crop).use {
                    it.bitmap.getPixels(after, 0, crop.width, 0, 0, crop.width, crop.height)
                }
                check(after.contentEquals(pixels)) { "PLANNER_MUST_PRESERVE_LENT_PIXELS" }
            } finally {
                after.fill(0)
                state.ownedPixelArraysCleared++
            }
            report.put("pixelPlan", ReaderOcrRowComponentQualityTest.planJson(candidate))
                .put("plannerInput", "Owned white-analysis RGB pixels of the verified natural normal crop")
                .put("plannerInputBitmap", before).put("plannerReceivedOracleCoordinates", false)
                .put("plannerReceivedExpectedText", false)
            if (candidate.planned) {
                check(candidate.observedCoverageExact)
                check(candidate.groups.map { it.id } == listOf(0, 1, 2))
                check(candidate.groups.count { it.kind == ReaderOcrRowComponentPlanner.Kind.ROW } == 2)
                check(candidate.groups.count { it.kind == ReaderOcrRowComponentPlanner.Kind.SIDE } == 1)
            }
            return CapturedRows(crop, pixels, candidate).also { transferred = true }
        } finally {
            if (!transferred) {
                plan?.clear()
                pixels.fill(0)
                state.ownedPixelArraysCleared++
            }
        }
    }

    private suspend fun recognizeCapturedRows(
        ocr: Ocr,
        collector: OcrSelectionDiagnostics,
        paddle: PaddleRecognizerProbe,
        rows: CapturedRows,
        state: CapturedQuadState,
        report: JSONObject,
        serializers: PaddleRecognitionQualityTest,
        progress: (String) -> Unit,
        syncProbe: () -> Unit,
    ) {
        val results = JSONArray()
        val counts = JSONObject().put("expectedGroups", rows.plan.groups.size).put("groupsCompleted", 0)
            .put("ncnnNonBlankGroups", 0).put("paddleNormalNonBlankGroups", 0).put("paddleInverseNonBlankGroups", 0)
        report.put("childResults", results).put("childCounts", counts)
            .put("declaredChildComparisons", JSONArray(listOf("NCNN_NORMAL", "PADDLE_NORMAL", "PADDLE_RGB_INVERSE")))
            .put("fullContentQuality", "NOT_ASSESSED_NO_INDEPENDENT_CAPTION_TRANSCRIPTION")
            .put("childNonBlankIsParentCompletion", false).put("parentTextWritten", false)
            .put("allGroupsRequired", true).put("childNcnnHistoricalInputParityClaimed", false)
        fun increment(key: String) = counts.put(key, counts.getInt(key) + 1)
        for (group in rows.plan.groups) {
            currentCoroutineContext().ensureActive()
            progress("CHILD_${group.id}_NCNN_NORMAL")
            val tile = capturedRowTile(rows, group.cropBounds, state)
            val before = bitmapEvidence(tile)
            val line = wholeTileLine(tile)
            val bits = geometryBits(line.quad)
            val score = line.score.toRawBits()
            val ordinal = collector.snapshot().callCount + 1
            val row = JSONObject().put("groupId", group.id).put("kind", group.kind.toString())
                .put("sourceCropBounds", ReaderOcrRowComponentQualityTest.boundsJson(group.cropBounds))
                .put("normalBitmap", before)
            results.put(row)
            state.ncnnPublicStarted++
            val started = System.nanoTime()
            val kept = ocr.recognize(tile, listOf(line))
            val elapsed = System.nanoTime() - started
            state.ncnnPublicCompleted++
            val snapshot = collector.snapshot()
            requireRowTrace(snapshot)
            check(snapshot.callCount == ordinal)
            val events = snapshot.events.filter { it.callOrdinal == ordinal }
            check(
                events.count {
                    it.type.name == "CALL_START"
                } == 1 && events.count { it.type.name == "CALL_END" } == 1,
            )
            check(events.count { it.type.name == "LINE_END" } == 1)
            state.ncnnTraceInferenceBoundaries += events.count { it.type.name == "INFER" }
            check(geometryBits(line.quad) == bits && line.score.toRawBits() == score)
            sameJson(before, bitmapEvidence(tile))
            row.put(
                "ncnnNormal",
                JSONObject().put("rawText", line.text).put("rawUtf16Length", line.text.length)
                    .put("direction", line.direction).put("intentionallyKept", line in kept)
                    .put("publicElapsedNs", elapsed).put("callOrdinal", ordinal)
                    .put("events", JSONArray(events.map(::eventJson))).put("bitmapAndGeometryPreserved", true),
            )
            if (line.text.isNotBlank() && line !in kept) increment("ncnnNonBlankGroups")
            currentCoroutineContext().ensureActive()
            progress("CHILD_${group.id}_PADDLE_NORMAL")
            state.paddlePublicStarted++
            val normal = paddle.recognize(tile)
            state.paddlePublicCompleted++
            syncProbe()
            row.put("paddleNormal", serializers.observationJson(normal))
            if (normal.rawText.isNotBlank()) increment("paddleNormalNonBlankGroups")
            sameJson(before, bitmapEvidence(tile))
            val inverse = capturedInverse(tile, state)
            val inverseBefore = bitmapEvidence(inverse)
            row.put("inverseBitmap", inverseBefore)
            currentCoroutineContext().ensureActive()
            progress("CHILD_${group.id}_PADDLE_RGB_INVERSE")
            state.paddlePublicStarted++
            val inverted = paddle.recognize(inverse)
            state.paddlePublicCompleted++
            syncProbe()
            row.put("paddleInverse", serializers.observationJson(inverted))
            if (inverted.rawText.isNotBlank()) increment("paddleInverseNonBlankGroups")
            sameJson(inverseBefore, bitmapEvidence(inverse))
            sameJson(before, bitmapEvidence(tile))
            increment("groupsCompleted")
        }
        check(counts.getInt("groupsCompleted") == rows.plan.groups.size)
    }

    private fun capturedRowTile(
        rows: CapturedRows,
        bounds: ReaderOcrRowComponentPlanner.Bounds,
        state: CapturedQuadState,
    ): Bitmap {
        check(bounds.x0 >= 0 && bounds.y0 >= 0 && bounds.x1 <= rows.crop.width && bounds.y1 <= rows.crop.height)
        check(bounds.width >= 2 && bounds.height >= 2)
        val pixels = IntArray(bounds.width * bounds.height)
        state.ownedPixelArraysCreated++
        try {
            for (y in 0 until bounds.height) {
                for (x in 0 until bounds.width) {
                    pixels[y * bounds.width + x] = rows.pixels[(bounds.y0 + y) * rows.crop.width + bounds.x0 + x]
                }
            }
            return Bitmap.createBitmap(bounds.width, bounds.height, Bitmap.Config.ARGB_8888).also {
                state.bitmaps += it
                it.density = rows.crop.density
                it.setHasAlpha(false)
                it.setPixels(pixels, 0, bounds.width, 0, 0, bounds.width, bounds.height)
                check(it.density == rows.crop.density && !it.hasAlpha())
            }
        } finally {
            pixels.fill(0)
            state.ownedPixelArraysCleared++
        }
    }

    private class CapturedQuadState {
        var ncnnOwnersCreated = 0
        var ncnnOwnersClosed = 0
        var ncnnWarmUpStarted = 0
        var ncnnWarmUpCompleted = 0
        var ncnnPublicStarted = 0
        var ncnnPublicCompleted = 0
        var ncnnTraceInferenceBoundaries = 0
        var paddleOwnersCreated = 0
        var paddleOwnersClosed = 0
        var paddleWarmUpStarted = 0
        var paddleWarmUpCompleted = 0
        var paddlePublicStarted = 0
        var paddlePublicCompleted = 0
        var paddleSessionRunStarted = 0
        var paddleSessionRunCompleted = 0
        var paddleSessionCloseAttempts = 0
        var paddleSessionCloseCompleted = 0
        var ownedPixelArraysCreated = 0
        var ownedPixelArraysCleared = 0
        var inputAssetByteArraysCreated = 0
        var inputAssetByteArraysCleared = 0
        var stagedFilesRemoved = 0
        val bitmaps = ArrayList<Bitmap>()
        fun json() = JSONObject().put("ncnnOwnersCreated", ncnnOwnersCreated).put("ncnnOwnersClosed", ncnnOwnersClosed)
            .put("ncnnWarmUpStarted", ncnnWarmUpStarted).put("ncnnWarmUpCompleted", ncnnWarmUpCompleted)
            .put("ncnnPublicStarted", ncnnPublicStarted).put("ncnnPublicCompleted", ncnnPublicCompleted)
            .put("ncnnTraceInferenceBoundaries", ncnnTraceInferenceBoundaries)
            .put("paddleOwnersCreated", paddleOwnersCreated).put("paddleOwnersClosed", paddleOwnersClosed)
            .put("paddleWarmUpStarted", paddleWarmUpStarted).put("paddleWarmUpCompleted", paddleWarmUpCompleted)
            .put("paddlePublicStarted", paddlePublicStarted).put("paddlePublicCompleted", paddlePublicCompleted)
            .put(
                "paddleSessionRunStarted",
                paddleSessionRunStarted,
            ).put("paddleSessionRunCompleted", paddleSessionRunCompleted)
            .put("paddleSessionCloseAttempts", paddleSessionCloseAttempts)
            .put("paddleSessionCloseCompleted", paddleSessionCloseCompleted)
            .put("ownedBitmapsCreated", bitmaps.size).put("ownedBitmapsRecycled", bitmaps.count { it.isRecycled })
            .put(
                "ownedPixelArraysCreated",
                ownedPixelArraysCreated,
            ).put("ownedPixelArraysCleared", ownedPixelArraysCleared)
            .put("inputAssetByteArraysCreated", inputAssetByteArraysCreated)
            .put(
                "inputAssetByteArraysCleared",
                inputAssetByteArraysCleared,
            ).put("stagedFilesRemoved", stagedFilesRemoved)
    }

    private data class CapturedQuadInput(
        val manifest: JSONObject,
        val pins: JSONObject,
        val page: Bitmap,
        val originalBitmap: JSONObject,
        val geometry: JSONObject,
        val reference: ReferenceLine,
    ) {
        fun verifyAssets(assets: AssetManager) {
            sameJson(manifestPin, capturedAssetPin(assets, "capture-probe/manifest.json", CAPTURED_MANIFEST_CAP))
            for (name in CAPTURED_FILES.keys) {
                sameJson(
                    pins.getJSONObject(name),
                    capturedAssetPin(assets, "capture-probe/$name", checkNotNull(CAPTURED_FILES[name])),
                )
            }
        }
        lateinit var manifestPin: JSONObject
    }

    private fun capturedQuadInput(assets: AssetManager, state: CapturedQuadState): CapturedQuadInput {
        val payloads = ArrayList<ByteArray>()
        var page: Bitmap? = null
        var transferred = false
        fun read(path: String, cap: Long, pin: JSONObject? = null): ByteArray =
            capturedAssetBytes(assets, path, cap, pin).also {
                payloads += it
                state.inputAssetByteArraysCreated++
            }
        try {
            val manifestBytes = read("capture-probe/manifest.json", CAPTURED_MANIFEST_CAP)
            val manifestPin = JSONObject().put("bytes", manifestBytes.size).put("sha256", sha(manifestBytes))
            val manifest = JSONObject(manifestBytes.toString(Charsets.UTF_8))
            check(manifest.getInt("schemaVersion") == 1 && manifest.getString("scope") == CAPTURED_QUAD_SCOPE)
            val sourceId = manifest.getString("sourceCaptureRunId")
            check(UUID_PATTERN.matches(sourceId) && UUID.fromString(sourceId).toString() == sourceId)
            val targetPage = manifest.getInt("targetPage")
            val targetLine = manifest.getInt("targetLineIndex")
            check(targetPage in 1..100_000 && targetLine in 0..511)
            val pins = manifest.getJSONObject("files")
            check(pins.keys().asSequence().toSet() == CAPTURED_FILES.keys)
            val bytes = CAPTURED_FILES.mapValues { (name, cap) ->
                read("capture-probe/$name", cap, pins.getJSONObject(name))
            }
            val meta = JSONObject(checkNotNull(bytes["analysis.meta.json"]).toString(Charsets.UTF_8))
            val geometry = JSONObject(checkNotNull(bytes["geometry.json"]).toString(Charsets.UTF_8))
            val trace = JSONObject(checkNotNull(bytes["trace.json"]).toString(Charsets.UTF_8))
            val expected = manifest.getJSONObject("bitmap")
            val width = expected.getInt("width")
            val height = expected.getInt("height")
            val density = expected.getInt("density")
            boundedDimensions(width, height)
            check(
                width.toLong() * height * 4 <= checkNotNull(CAPTURED_FILES["analysis.argb32le"]) && density in 0..1000,
            )
            check(
                meta.getInt("schemaVersion") == 1 && meta.getInt("page") == targetPage &&
                    meta.getString("role") == "analysis",
            )
            check(
                meta.getString("representation") == "GET_PIXELS_ARGB32_LE" &&
                    meta.getString("byteOrder") == "LITTLE_ENDIAN",
            )
            check(meta.getString("channelByteOrder") == "B,G,R,A" && meta.getInt("bytesPerLogicalPixel") == 4)
            check(!meta.getBoolean("nativeBitmapBuffer") && !meta.getBoolean("alpha8NativeBuffer"))
            check(meta.getInt("width") == width && meta.getInt("height") == height && meta.getInt("density") == density)
            check(meta.getString("config") == "ARGB_8888" && expected.getString("config") == "ARGB_8888")
            check(meta.getBoolean("hasAlpha") == expected.getBoolean("hasAlpha"))
            check(meta.getBoolean("isPremultiplied") == expected.getBoolean("premultiplied"))
            val rawPin = pins.getJSONObject("analysis.argb32le")
            val rawRecord = meta.getJSONObject("rawFile")
            check(rawRecord.getString("directoryName") == "ocr-replay-$sourceId")
            check(rawRecord.getInt("page") == targetPage && rawRecord.getString("role") == "analysis")
            check(
                rawRecord.getLong("bytes") == rawPin.getLong("bytes") &&
                    rawRecord.getString("sha256") == rawPin.getString("sha256"),
            )
            check(geometry.getInt("pageOneBased") == targetPage && geometry.getInt("width") == width)
            check(geometry.getInt("height") == height && geometry.getInt("density") == density)
            val rows = geometry.getJSONArray("lines").objects()
            check(rows.size in 1..512 && rows.map { it.getInt("lineIndex") } == rows.indices.toList())
            val selected = rows.single { it.getInt("lineIndex") == targetLine }
            check(selected.getBoolean("finalEmpty") && !selected.getBoolean("finalWhitespaceOnly"))
            check(
                selected.getInt("finalTextLength") == 0 && !selected.getBoolean("intentionallyKept") &&
                    !selected.getBoolean("vertical"),
            )
            val quad = selected.getJSONArray("quad")
            check(quad.length() == 4)
            val bits = (0 until 4).flatMap { index ->
                val point = quad.getJSONArray(index)
                check(point.length() == 2)
                (0 until 2).map { axis ->
                    val value = point.getDouble(axis)
                    val number = value.toFloat()
                    check(number.isFinite() && number.toDouble() == value && number >= 0f)
                    check(number <= if (axis == 0) width.toFloat() else height.toFloat())
                    number.toRawBits()
                }
            }
            val score = selected.getDouble("detectorScore").toFloat()
            check(score.isFinite() && score in 0f..1f && score.toDouble() == selected.getDouble("detectorScore"))
            check(
                trace.getString("format") == "ocr-selection-input-metadata-v1" && !trace.getBoolean("rawTextExported"),
            )
            check(trace.getString("chwHashFormat") == "float32-raw-bits-little-endian")
            val allEvents = trace.getJSONArray("events").objects()
            check(allEvents.size in 1..4096)
            check(allEvents.map { it.getInt("globalEventOrdinal") } == allEvents.indices.toList())
            check(
                allEvents.first().getString("type") == "CALL_START" && allEvents.last().getString("type") == "CALL_END",
            )
            val events = allEvents.filter { it.getInt("lineIndex") == targetLine }
            check(events.isNotEmpty() && events.all { it.getLong("callOrdinal") == 1L })
            check(events.single { it.getString("type") == "LINE_END" }.getInt("outputTextLength") == 0)
            val reference = ReferenceLine(targetLine, bits, score.toRawBits(), "h", events)
            val raw = checkNotNull(bytes["analysis.argb32le"])
            check(
                raw.size.toLong() == width.toLong() * height * 4 &&
                    rawPin.getString("sha256") == expected.getString("logicalArgb32LeSha256"),
            )
            val pixels = IntArray(width * height)
            state.ownedPixelArraysCreated++
            try {
                ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(pixels)
                check(pixels.all { it ushr 24 == 255 }) { "CAPTURED_WHITE_RGB_MUST_BE_OPAQUE" }
                page = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { state.bitmaps += it }
                checkNotNull(page).apply {
                    this.density = density
                    setHasAlpha(expected.getBoolean("hasAlpha"))
                    setPremultiplied(expected.getBoolean("premultiplied"))
                    setPixels(pixels, 0, width, 0, 0, width, height)
                }
            } finally {
                pixels.fill(0)
                state.ownedPixelArraysCleared++
            }
            val bitmap = checkNotNull(page)
            check(pixelSha(bitmap, false) == expected.getString("logicalArgb32LeSha256"))
            check(pixelSha(bitmap, true) == expected.getString("whiteAnalysisRgb8Sha256"))
            return CapturedQuadInput(manifest, pins, bitmap, bitmapEvidence(bitmap), selected, reference).also {
                it.manifestPin = manifestPin
                transferred = true
            }
        } finally {
            payloads.forEach {
                it.fill(0)
                state.inputAssetByteArraysCleared++
            }
            if (!transferred) page?.recycle()
        }
    }

    private fun capturedObservedConfiguration(evidence: JSONObject, config: OcrConfig) {
        check(
            !evidence.getBoolean("completeRuntimeSnapshotRecorded") &&
                evidence.getBoolean("usesTestDefaultConfigurations"),
        )
        val observed = evidence.getJSONObject("observedConfig")
        check(observed.getDouble("minProbability").toFloat().toRawBits() == config.minProb.toRawBits())
        check(
            observed.getInt("ocrConcurrency") == config.concurrency &&
                observed.getBoolean("ocrConcurrent") == config.concurrent,
        )
        check(
            observed.getBoolean("ocrUnsharp") == config.ocrUnsharp &&
                observed.getBoolean("ocrBicubic") == config.useBicubic,
        )
        check(observed.getInt("ocrStripPad") == config.stripPad)
    }

    private fun capturedTraceParity(
        reference: ReferenceLine,
        snapshot: OcrSelectionDiagnostics.Snapshot,
        line: TextLine,
        kept: Set<TextLine>,
    ) {
        check(snapshot.callCount == 1L && snapshot.lineCount == 1L && snapshot.recordedLines == 1L)
        check(
            !snapshot.truncated && snapshot.droppedLines == 0L && snapshot.droppedEvents == 0L &&
                snapshot.recordingFailureCount == 0L,
        )
        check(snapshot.events.all { it.errorClass == null })
        val observed = snapshot.events.filter { it.lineIndex == 0 }.map { event ->
            val item = eventJson(event)
            for (key in listOf(
                "text",
                "probabilityBits",
                "originalText",
                "bodyText",
                "correctedText",
                "inputGeometry",
                "errorClass",
            )) {
                item.remove(key)
            }
            item.put("lineIndex", reference.sourceIndex).put("outputTextLength", event.text?.length)
                .put("outputProbabilityBits", event.probabilityBits)
            item.keys().asSequence().toList().filter { item.isNull(it) }.forEach(item::remove)
            item
        }
        check(observed.size == reference.events.size)
        reference.events.zip(observed).forEach { (expected, actual) ->
            val saved = JSONObject(expected.toString()).apply { remove("globalEventOrdinal") }
            sameJson(saved, actual)
        }
        check(line.text.isEmpty() && line.direction == reference.direction && kept.isEmpty())
        check(geometryBits(line.quad) == reference.bits && line.score.toRawBits() == reference.scoreBits)
    }

    private fun capturedInverse(normal: Bitmap, state: CapturedQuadState): Bitmap {
        val pixels = IntArray(normal.width * normal.height)
        state.ownedPixelArraysCreated++
        try {
            normal.getPixels(pixels, 0, normal.width, 0, 0, normal.width, normal.height)
            pixels.indices.forEach { index ->
                check(pixels[index] ushr 24 == 255)
                pixels[index] = pixels[index] xor 0x00FFFFFF
            }
            return Bitmap.createBitmap(normal.width, normal.height, Bitmap.Config.ARGB_8888).also {
                state.bitmaps += it
                it.density = normal.density
                it.setHasAlpha(false)
                it.setPixels(pixels, 0, normal.width, 0, 0, normal.width, normal.height)
            }
        } finally {
            pixels.fill(0)
            state.ownedPixelArraysCleared++
        }
    }

    private suspend fun collectNeutralRowSplit(fullGlyphControl: Boolean = false) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        val argumentPrefix = if (fullGlyphControl) "readerOcrFullGlyphControl" else "readerOcrRowNeutral"
        val outputPrefix = if (fullGlyphControl) "reader-ocr-full-glyph-control" else "reader-ocr-row-neutral"
        check(arguments.getString(argumentPrefix) == "true") { "EXPLICIT_NEUTRAL_OPT_IN_REQUIRED" }
        check(arguments.getString("configureTranslation") != "true") { "PERSISTENT_CONFIGURATION_FORBIDDEN" }
        val runId = checkNotNull(arguments.getString(argumentPrefix + "RunId"))
        check(UUID_PATTERN.matches(runId) && UUID.fromString(runId).toString() == runId)
        val densityArgument = checkNotNull(arguments.getString(argumentPrefix + "Density"))
        check(densityArgument.matches(Regex("0|[1-9][0-9]{0,3}"))) { "EXPLICIT_DENSITY_ARGUMENT_REQUIRED" }
        val density = densityArgument.toInt()
        check(density in 0..1000)
        val context = instrumentation.targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS) { "ARM64_AUDIT_REQUIRED" }
        val cache = context.cacheDir.canonicalFile
        val destination = File(cache, "$outputPrefix-$runId.json")
        check(destination.parentFile == cache && destination.canonicalFile == destination.absoluteFile)
        check(!Files.exists(destination.toPath(), NOFOLLOW_LINKS)) { "EXCLUSIVE_FRESH_OUTPUT_PATH_REQUIRED" }
        val config = OcrConfig(concurrency = 1)
        val counts = Counts()
        val state = RowSplitState()
        val owners = ArrayList<Ocr>()
        val cleanup = JSONObject()
        val report = JSONObject().put("schemaVersion", 1).put("runId", runId)
            .put("scope", "GENERATED_NEUTRAL_NATIVE_ROW_SPLIT_ONLY")
            .put("diagnosticOnly", true).put("passed", false).put("collectionComplete", false)
            .put("densityArgument", density).put("densityWasNotNormalized", true)
            .put("requestedConfig", configurationJson(config))
            .put("runtimeParityScope", "STANDALONE_OWNER_BEFORE_AFTER_ONLY")
            .put("readerRuntimeParityProven", false).put("loadedModelFileIdentityProven", false)
            .put("modelFileIdentityScope", "CURRENT_DISK_CANDIDATES_ONLY")
            .put("originalReaderOrArtworkInputsReadByTest", 0).put("readerTraceImportsByTest", 0)
            .put("actualReaderUiExecuted", false).put("functionalTranslationPassed", false)
            .put("networkRequestedByTest", false).put("settingsWritesRequestedByTest", 0)
            .put("databaseCallsByTest", 0).put("detectorCallsByTest", 0).put("llmCallsByTest", 0)
            .put("rawPreferencesComparedByTest", false).put("hostRawPreferenceProtectionRequired", true)
            .put("candidateQualityGatesPrimaryVariant", "HORIZONTAL_CELL")
            .put("candidateQualityGatesPassed", false).put("qualityImprovementProven", false)
            .put("promotionEligible", false).put("speedBenchmark", false)
            .put("independentNaturalGroundTruthEstablished", false)
            .put("originalParentCompletedByCandidate", false).put("productionParentMutationRequested", false)
            .put("generatedOracleCoordinateScope", "Direct generated strip grid before public crop")
        if (fullGlyphControl) markFullGlyphControl(report, state)
        var phase = "ADMISSION"
        var failure: Throwable? = null
        var dictionaryBytes: ByteArray? = null
        var modelBefore: JSONObject? = null
        var collectionComplete = false
        var output: OutputFact? = null

        fun progress(next: String) {
            phase = next
            val packet = JSONObject().put("schemaVersion", 1).put("runId", runId).put("phase", phase)
                .put("counts", counts.json()).put("rowSplitCounts", state.json())
            if (fullGlyphControl) markFullGlyphControl(packet, state)
            instrumentation.sendStatus(
                2,
                Bundle().apply {
                    putString(argumentPrefix + "Progress", packet.toString())
                },
            )
        }

        try {
            if (!fullGlyphControl) {
                requireRowQualityGateSelfCheck()
                report.put("qualityGateSelfCheckPassed", true)
            }
            check(!TraceLog.isEnabled && EngineTrace.sink == null) { "GLOBAL_TRACE_MUST_REMAIN_DISABLED" }
            report.put("idleBefore", NativeDiagnosticIdleGuard.requireIdle(context))
            val models = modelDirectory(context)
            modelBefore = fingerprintModels(models)
            report.put("modelsBefore", modelBefore).put("currentCpuSupportsFp16", Yakuyomi.ncnnCpuSupportsFp16())
                .put("currentMixedParamPresent", File(models, "ocr_48px_ctc_mixed.ncnn.param").isFile)
                .put("kernelDtypeMeasured", false)
            val importedDictionary = context.assets.open("models/alphabet-all-v5.txt").use { it.readBytes() }
            dictionaryBytes = importedDictionary
            val dictionary = importedDictionary.inputStream().bufferedReader().use { it.readLines() }
            check(dictionary.size == 19_264)
            val trace = OcrSelectionDiagnostics(512, 65536, captureInputGeometry = true)
            state.collector = trace
            progress(if (fullGlyphControl) "FULL_GLYPH_CONTROL_OCR_OWNER" else "NEUTRAL_OCR_OWNER")
            val owner = Ocr(File(models, "ocr_48px_ctc.ncnn.param").path, dictionary, config, trace)
            owners += owner
            counts.privateOcrCreated++
            try {
                owner.use { ocr ->
                    val runtime = runtimeJson(ocr.runtimeDiagnostics())
                    sameJson(configurationJson(config), runtime.getJSONObject("configuration"))
                    check(runtime.getInt("requestedThreads") == 1)
                    report.put("rowSplitActualRuntime", runtime)
                    if (fullGlyphControl) report.put("actualRuntimeBefore", runtime)
                    counts.warmUpStarted++
                    ocr.warmUp()
                    counts.warmUpCompleted++
                    state.candidateWarmUpCompleted = true
                    check(trace.snapshot().callCount == 0L && trace.snapshot().events.isEmpty())
                    if (fullGlyphControl) {
                        evaluateFullGlyphControl(context, ocr, trace, density, report, state, ::progress)
                        check(state.layoutsCompleted == 24 && state.generatedParentCompleted == 0)
                        check(state.candidateStarted == 36 && state.candidateCompleted == 36)
                    } else {
                        evaluateGeneratedRowSplit(context, ocr, trace, density, report, state, ::progress)
                        check(state.layoutsCompleted == 24 && state.generatedParentCompleted == 24)
                    }
                    check(state.neutralControlCompleted == 1 && state.totalStarted == state.totalCompleted)
                    requireRowTrace(trace.snapshot())
                    check(trace.snapshot().callCount == state.totalCompleted.toLong())
                    val runtimeAfter = runtimeJson(ocr.runtimeDiagnostics())
                    sameJson(runtime, runtimeAfter)
                    if (fullGlyphControl) report.put("actualRuntimeAfter", runtimeAfter)
                    collectionComplete = true
                }
            } finally {
                if (handle(owner) == 0L) counts.privateOcrClosed++
            }
        } catch (error: Throwable) {
            failure = error
            report.put("failurePhase", phase)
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
            clean("privateOcrClosed") {
                owners.forEach { check(handle(it) == 0L) }
                check(counts.privateOcrCreated == counts.privateOcrClosed)
            }
            clean("generatedResourcesClosed") {
                state.bitmaps.forEach { if (!it.isRecycled) it.recycle() }
                state.drawings.forEach { it.close() }
                state.requireClosed()
            }
            clean("diagnosticsComplete") {
                requireRowTrace(checkNotNull(state.collector).snapshot())
            }
            clean("dictionaryBytesCleared") {
                checkNotNull(dictionaryBytes).fill(0)
            }
            clean("modelsUnchanged") {
                val after = fingerprintModels(modelDirectory(context))
                report.put("modelsAfter", after)
                sameJson(checkNotNull(modelBefore), after)
            }
            clean("sharedIdleAfter") {
                check(!TraceLog.isEnabled && EngineTrace.sink == null)
                report.put("idleAfter", NativeDiagnosticIdleGuard.requireIdle(context))
            }
            cleanup.put(
                "passed",
                listOf(
                    "privateOcrClosed",
                    "generatedResourcesClosed",
                    "diagnosticsComplete",
                    "dictionaryBytesCleared",
                    "modelsUnchanged",
                    "sharedIdleAfter",
                ).all { cleanup.optBoolean(it) },
            )
            counts.publicRecognizeStarted = state.totalStarted
            counts.publicRecognizeCompleted = state.totalCompleted
            counts.publicTraceInferenceBoundaries = state.inferenceBoundaries
            state.collector?.let { report.put("rowSplitTraceSnapshot", snapshotJson(it.snapshot())) }
            report.put("phase", "TERMINAL").put("passed", failure == null)
                .put("collectionComplete", collectionComplete && failure == null)
                .put("rowSplitCollectionComplete", collectionComplete && failure == null)
                .put("counts", counts.json()).put("rowSplitCounts", state.json()).put("cleanup", cleanup)
                .put("candidatePublicOcrCalls", state.candidateCompleted)
                .put("candidateQualityGates", state.variantQuality())
                .put(
                    "candidateQualityGatesPassed",
                    state.variantPassed(ReaderOcrRowSplitPlanner.Variant.HORIZONTAL_CELL),
                )
                .put("allVariantsQualityPassed", ReaderOcrRowSplitPlanner.Variant.entries.all(state::variantPassed))
                .put("failureClass", failure?.javaClass?.name ?: JSONObject.NULL)
            if (fullGlyphControl) markFullGlyphControl(report, state)
            try {
                val bytes = report.toString().toByteArray(Charsets.UTF_8)
                try {
                    check(bytes.size in 1..MAX_OUTPUT_BYTES) { "BOUNDED_PRIVATE_NEUTRAL_OUTPUT_REQUIRED" }
                    output = writeExclusive(context, runId, bytes, outputPrefix)
                } finally {
                    bytes.fill(0)
                }
            } catch (error: Throwable) {
                if (failure == null) {
                    failure = error
                } else if (failure !== error) {
                    failure?.addSuppressed(error)
                }
            }
            val packet = JSONObject().put("schemaVersion", 1).put("runId", runId).put("phase", "TERMINAL")
                .put("scope", "GENERATED_NEUTRAL_NATIVE_ROW_SPLIT_ONLY").put("diagnosticOnly", true)
                .put("passed", failure == null).put("collectionComplete", collectionComplete && failure == null)
                .put("rowSplitCollectionComplete", collectionComplete && failure == null)
                .put(
                    "candidateQualityGatesPassed",
                    state.variantPassed(ReaderOcrRowSplitPlanner.Variant.HORIZONTAL_CELL),
                )
                .put("candidateQualityGates", state.variantQuality())
                .put("allVariantsQualityPassed", ReaderOcrRowSplitPlanner.Variant.entries.all(state::variantPassed))
                .put("counts", counts.json()).put("rowSplitCounts", state.json()).put("cleanup", cleanup)
                .put("outputRetainedForHost", output != null)
                .put("outputRelativeCacheFile", output?.name ?: JSONObject.NULL)
                .put("outputBytes", output?.bytes ?: JSONObject.NULL).put(
                    "outputSha256",
                    output?.sha256 ?: JSONObject.NULL,
                )
                .put("failureClass", failure?.javaClass?.name ?: JSONObject.NULL)
                .put("readerRuntimeParityProven", false).put("loadedModelFileIdentityProven", false)
                .put("actualReaderUiExecuted", false).put("functionalTranslationPassed", false)
                .put("networkRequestedByTest", false).put("settingsWritesRequestedByTest", 0)
                .put("databaseCallsByTest", 0).put("qualityImprovementProven", false)
                .put("promotionEligible", false).put("speedBenchmark", false)
            if (fullGlyphControl) {
                markFullGlyphControl(packet, state)
                packet.put("fullGlyphControlCounts", report.optJSONObject("fullGlyphControlCounts") ?: JSONObject.NULL)
            }
            instrumentation.sendStatus(
                2,
                Bundle().apply { putString(argumentPrefix + "Evidence", packet.toString()) },
            )
        }
        failure?.let { throw it }
    }

    private suspend fun collect(rowSplit: Boolean = false) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        val flag = if (rowSplit) "readerOcrRowSplit" else "readerOcrExactReplay"
        val runIdKey = if (rowSplit) "readerOcrRowSplitRunId" else "readerOcrExactReplayRunId"
        val progressKey = if (rowSplit) "readerOcrRowSplitProgress" else "readerOcrExactReplayProgress"
        val evidenceKey = if (rowSplit) "readerOcrRowSplitEvidence" else "readerOcrExactReplayEvidence"
        check(arguments.getString(flag) == "true") { "EXPLICIT_REPLAY_OPT_IN_REQUIRED" }
        check(arguments.getString("configureTranslation") != "true") { "PERSISTENT_CONFIGURATION_FORBIDDEN" }
        val runId = checkNotNull(arguments.getString(runIdKey))
        check(UUID.fromString(runId).toString() == runId && UUID_PATTERN.matches(runId))
        val context = instrumentation.targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS) { "ARM64_AUDIT_REQUIRED" }

        val tracePin = argumentPin(arguments, "readerOcrReplayTrace", "trace.json", MAX_TRACE_INPUT_BYTES)
        val imagePin = argumentPin(arguments, "readerOcrReplayImage", "page.avif", MAX_IMAGE_INPUT_BYTES)
        val counts = Counts()
        val baseline = JSONObject().put("passed", false).put("bitmapExact", false)
            .put("runtimeParityPassed", false).put("publicTraceExact", false)
            .put("publicResultExact", false).put("nominalInputsMatchActualPublic", false)
            .put("rawControlValidated", false)
        val conditions = JSONArray()
        val cleanup = JSONObject().put("passed", false).put("privateOcrClosed", false)
            .put("bitmapRecycled", false).put("temporaryArraysCleared", false)
            .put("modelsUnchanged", false).put("inputManifestUnchanged", false).put("sharedIdleAfter", false)
        val report = JSONObject().put("schemaVersion", 1).put("runId", runId)
            .put("passed", false).put("collectionComplete", false).put("diagnosticOnly", true)
            .put("promotionEligible", false).put("qualityImprovementProven", false)
            .put("speedBenchmark", false).put("baseline", baseline).put("conditions", conditions)
            .put("sourceTracePin", tracePin.json()).put("imagePin", imagePin.json())
            .put("cleanup", cleanup).put("candidatePublicOcrCalls", 0).put("rawPrecisionOnly", true)
            .put("actualReaderUiExecuted", false).put("functionalTranslationPassed", false)
            .put("networkRequestedByTest", false).put("settingsWritesRequestedByTest", 0)
            .put("rawPreferencesComparedByTest", false).put("hostRawPreferenceProtectionRequired", true)
            .put(
                "temporaryArrayClearScope",
                "Owned import/dictionary byte buffers and reconstructed CHW arrays only",
            )
            .put("pastNative158InputsProven", false).put("loadedModelFileIdentityProven", false)
            .put("currentObserverOffOnPairRepeated", false)
        var phase = "ADMISSION"
        var failure: Throwable? = null
        var inputs: InputSet? = null
        var traceBytes: ByteArray? = null
        var imageBytes: ByteArray? = null
        var dictionaryBytes: ByteArray? = null
        var page: Bitmap? = null
        var modelBefore: JSONObject? = null
        var inputBefore: JSONObject? = null
        var baselineCollector: OcrSelectionDiagnostics? = null
        val tensors = ArrayList<FrozenInput>()
        val owners = ArrayList<Ocr>()
        val rowState = if (rowSplit) RowSplitState() else null
        var output: OutputFact? = null
        if (rowSplit) {
            report.put("scope", "EXACT_CURRENT_BASELINE_THEN_DIAGNOSTIC_ROW_SPLIT_COLLECTION_ONLY")
                .put("rawPrecisionOnly", false).put("rowSplitCounts", checkNotNull(rowState).json())
                .put("rowSplitCollectionComplete", false).put("candidateQualityGatesPassed", false)
                .put("candidateQualityGatesPrimaryVariant", "HORIZONTAL_CELL")
                .put("independentNaturalGroundTruthEstablished", false)
                .put("productionParentMutationRequested", false)
                .put("candidateInputPolicy", "Owned disjoint cell tiles; opaque white-analysis RGB inversion")
                .put("generatedOracleCoordinateScope", "Direct generated strip grid before public crop")
                .put("naturalCandidateDoubleWarp", true).put("originalParentCompletedByCandidate", false)
                .put(
                    "temporaryArrayClearScope",
                    "Owned import/dictionary/CHW, row pixel copies/plans and fixture alpha masks only",
                )
        }

        fun progress(next: String) {
            phase = next
            report.put("phase", phase).put("counts", counts.json())
            val packet = JSONObject().put("schemaVersion", 1).put("runId", runId).put("phase", phase)
                .put("counts", counts.json()).put("baselineReplayPassed", baseline.optBoolean("passed"))
                .put("rawControlValidated", baseline.optBoolean("rawControlValidated"))
            if (rowSplit) packet.put("rowSplitCounts", checkNotNull(rowState).json())
            instrumentation.sendStatus(
                2,
                Bundle().apply { putString(progressKey, packet.toString()) },
            )
        }

        try {
            check(!TraceLog.isEnabled && EngineTrace.sink == null) { "GLOBAL_TRACE_MUST_REMAIN_DISABLED" }
            report.put("idleBefore", NativeDiagnosticIdleGuard.requireIdle(context))
            val activeInputs = InputSet(context, runId, listOf(tracePin, imagePin))
            inputs = activeInputs
            inputBefore = activeInputs.verify()
            report.put("inputManifestBefore", inputBefore)
            val importedTraceBytes = activeInputs.read("trace.json")
            traceBytes = importedTraceBytes
            val importedImageBytes = activeInputs.read("page.avif")
            imageBytes = importedImageBytes
            val source = Reference(JSONObject(importedTraceBytes.toString(Charsets.UTF_8)), runId)
            report.put("sourceTraceRunId", source.runId)
                .put("sourceLineCount", source.lineCount).put("selectedPendingLines", source.lines.size)
                .put("sourceLineIndexScope", "SOURCE_RECOGNIZE_CALL_LOCAL")
            val models = modelDirectory(context)
            modelBefore = fingerprintModels(models)
            report.put("modelsBefore", modelBefore).put("currentCpuSupportsFp16", Yakuyomi.ncnnCpuSupportsFp16())
                .put("currentMixedParamPresent", File(models, "ocr_48px_ctc_mixed.ncnn.param").isFile)
                .put("kernelDtypeMeasured", false)
            val importedDictionary = context.assets.open("models/alphabet-all-v5.txt").use { it.readBytes() }
            dictionaryBytes = importedDictionary
            val dictionary = importedDictionary.inputStream().bufferedReader().use { it.readLines() }
            check(dictionary.size == 19_264)

            progress("BITMAP_GATE")
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(importedImageBytes, 0, importedImageBytes.size, bounds)
            check(bounds.outWidth == source.bitmap.getJSONObject("metadata").getInt("width"))
            check(bounds.outHeight == source.bitmap.getJSONObject("metadata").getInt("height"))
            boundedDimensions(bounds.outWidth, bounds.outHeight)
            val decoded = checkNotNull(
                importedImageBytes.inputStream().use { BitmapFactory.decodeStream(it, null, null) },
            ) { "NATIVE_IMAGE_DECODE_REQUIRED" }
            page = decoded
            val bitmapEvidence = bitmapEvidence(decoded)
            sameJson(source.bitmap.getJSONObject("metadata"), bitmapEvidence.getJSONObject("metadata"))
            check(
                source.bitmap.getString("logicalArgb32LeSha256") ==
                    bitmapEvidence.getString("logicalArgb32LeSha256"),
            )
            sameJson(
                source.bitmap.getJSONObject("whiteAnalysisMetadata"),
                bitmapEvidence.getJSONObject("whiteAnalysisMetadata"),
            )
            check(
                source.bitmap.getString("whiteAnalysisRgb8Sha256") ==
                    bitmapEvidence.getString("whiteAnalysisRgb8Sha256"),
            )
            baseline.put("bitmapExact", true).put("bitmap", bitmapEvidence)
            report.put("densityChangedByTest", false)
            currentCoroutineContext().ensureActive()

            val cfg = source.configuration()
            val modes = if (rowSplit) {
                listOf("B0" to cfg)
            } else {
                listOf(
                    "B0" to cfg,
                    "C1" to cfg.copy(ncnnMixed = false, ncnnFp16Storage = false, ncnnFp16Arith = false),
                    "C2" to cfg.copy(ncnnMixed = false, ncnnFp16Storage = true, ncnnFp16Arith = false),
                )
            }
            val model = File(models, "ocr_48px_ctc.ncnn.param")
            for ((mode, modeConfig) in modes) {
                currentCoroutineContext().ensureActive()
                if (mode != "B0") {
                    check(baseline.getBoolean("rawControlValidated")) { "B0_RAW_CONTROL_REQUIRED" }
                }
                NativeDiagnosticIdleGuard.requireIdle(context)
                val condition = JSONObject().put("condition", mode).put("privateOwnerClosed", false)
                    .put("requestedConfig", configurationJson(modeConfig)).put("rawTrials", JSONArray())
                    .put("iterationCount", 2)
                    .put("rawRepeatability", JSONObject.NULL).put("kernelDtypeMeasured", false)
                conditions.put(condition)
                val collector = if (mode == "B0") {
                    OcrSelectionDiagnostics(2, 128, captureInputGeometry = true).also {
                        baselineCollector = it
                    }
                } else {
                    null
                }
                progress(if (mode == "B0") "BASELINE_OWNER" else "PRECISION_${mode}_OWNER")
                val owner = if (collector == null) {
                    Ocr(model.path, dictionary, modeConfig)
                } else {
                    Ocr(model.path, dictionary, modeConfig, collector)
                }
                owners += owner
                counts.privateOcrCreated++
                try {
                    owner.use { ocr ->
                        val runtime = runtimeJson(ocr.runtimeDiagnostics())
                        condition.put("actualRuntime", runtime)
                        sameJson(configurationJson(modeConfig), runtime.getJSONObject("configuration"))
                        val runtimeThreads = runtime.getInt("requestedThreads")
                        check(runtime.getString("variant") == "BASE" && runtimeThreads == 1)
                        sameJson(
                            source.runtime.getJSONObject("alphabet"),
                            runtime.getJSONObject("alphabet"),
                        )
                        if (mode == "B0") {
                            sameJson(source.runtime, runtime)
                            baseline.put("runtimeParityPassed", true)
                        }
                        val probe = OcrDiagnosticProbe(ocr, dictionary)
                        condition.put("probeMetadata", probe.metadata())
                        counts.warmUpStarted++
                        ocr.warmUp()
                        counts.warmUpCompleted++
                        condition.put("warmUpCompleted", true)
                        if (collector != null) {
                            val warmSnapshot = collector.snapshot()
                            check(warmSnapshot.events.isEmpty() && warmSnapshot.callCount == 0L)
                            baseline.put("warmUpExcludedFromTrace", true)
                            progress("BASELINE_PUBLIC")
                            val fresh = source.lines.map { it.fresh() }
                            counts.publicRecognizeStarted++
                            val kept = ocr.recognize(decoded, fresh)
                            counts.publicRecognizeCompleted++
                            val snapshot = collector.snapshot()
                            counts.publicTraceInferenceBoundaries = snapshot.events.count {
                                it.type.name == "INFER"
                            }
                            baseline.put("observedEvents", JSONArray(snapshot.events.map(::eventJson)))
                            val publicLines = fresh.mapIndexed { localIndex, line ->
                                val reference = source.lines[localIndex]
                                val geometry = JSONObject()
                                    .put("orderedQuadFloatBits", JSONArray(geometryBits(line.quad)))
                                    .put("detectorScoreBits", line.score.toRawBits())
                                JSONObject().put("replayLineIndex", localIndex)
                                    .put("sourceCallOrdinal", 1)
                                    .put("sourceCallLineIndex", reference.sourceIndex)
                                    .put("inputGeometry", geometry)
                                    .put("text", line.text).put("direction", line.direction)
                                    .put("intentionallyKept", line in kept)
                            }
                            baseline.put("publicLines", JSONArray(publicLines))
                            baseline.put("snapshot", snapshotJson(snapshot))
                            source.verifyBaseline(snapshot, fresh, kept)
                            sameJson(bitmapEvidence, bitmapEvidence(decoded))
                            baseline.put("publicTraceExact", true).put("publicResultExact", true)

                            progress("NOMINAL_INPUT_GATE")
                            AnalysisRgb.acquire(decoded).use { analysis ->
                                sameJson(
                                    source.bitmap.getJSONObject("whiteAnalysisMetadata"),
                                    metadata(analysis.bitmap),
                                )
                                check(
                                    pixelSha(analysis.bitmap, true) ==
                                        source.bitmap.getString("whiteAnalysisRgb8Sha256"),
                                )
                                val reconstruction = Reconstruction(ocr)
                                for ((localIndex, line) in source.lines.withIndex()) {
                                    val infers = line.events.filter { it.getString("type") == "INFER" }
                                    for (event in infers) {
                                        val input = reconstruction.input(
                                            analysis.bitmap,
                                            line,
                                            localIndex,
                                            event,
                                        )
                                        tensors += input
                                        counts.tensorCount = tensors.size
                                    }
                                }
                            }
                            check(tensors.size == 4)
                            counts.tensorCount = tensors.size
                            sameJson(bitmapEvidence, bitmapEvidence(decoded))
                            val nominalInputs = tensors.mapIndexed { index, input -> input.json(index) }
                            baseline.put("nominalInputs", JSONArray(nominalInputs))
                                .put("nominalInputsMatchActualPublic", true).put("passed", true)
                        }
                        check(baseline.getBoolean("passed") && tensors.size == 4)
                        progress("PRECISION_${mode}_RAW")
                        val trials = condition.getJSONArray("rawTrials")
                        val first = ArrayList<JSONObject>()
                        for (repeat in 0..1) {
                            for ((tensorIndex, input) in tensors.withIndex()) {
                                currentCoroutineContext().ensureActive()
                                check(diagnosticFloatSha(input.tensor.chw) == input.expectedSha)
                                counts.rawInferenceStarted++
                                val inferred = probe.infer(input.tensor, baseline = false)
                                counts.rawInferenceCompleted++
                                check(diagnosticFloatSha(input.tensor.chw) == input.expectedSha)
                                val recordedInfer = source.lines[input.localLineIndex].events.single {
                                    it.getString("type") == "INFER" &&
                                        it.getInt("attemptIndex") == input.attemptIndex
                                }
                                val text = inferred.getString("text")
                                val probability = inferred.getDouble("probability").toFloat()
                                val probabilityBits = probability.toRawBits()
                                val matchesRecorded = text == recordedInfer.getString("text") &&
                                    probabilityBits == recordedInfer.getInt("probabilityBits")
                                val result = JSONObject().put("iteration", repeat)
                                    .put("tensorIndex", tensorIndex)
                                    .put("sourceReplayLineIndex", input.localLineIndex)
                                    .put("attemptIndex", input.attemptIndex).put("role", "PRIMARY")
                                    .put("width", input.tensor.width).put("height", input.tensor.height)
                                    .put("actualMargin", input.margin)
                                    .put("tensorSha256", input.expectedSha)
                                    .put("text", text).put("probabilityBits", probabilityBits)
                                    .put("matchesRecordedPublicInfer", matchesRecorded)
                                    .put("decoderParity", inferred.getBoolean("decoderParity"))
                                    .put("timeSteps", inferred.getInt("timeSteps"))
                                check(inferred.isNull("productionInferParity"))
                                if (repeat == 0) first += result
                                trials.put(result)
                            }
                        }
                        val repeatability = first.indices.all { index ->
                            val initial = first[index]
                            val repeated = trials.getJSONObject(index + tensors.size)
                            initial.getString("text") == repeated.getString("text") &&
                                initial.getInt("probabilityBits") == repeated.getInt("probabilityBits")
                        }
                        condition.put("rawRepeatability", repeatability)
                            .put("explicitNativeCalls", probe.explicitNativeCalls)
                            .put("privateInferParityCalls", probe.privateInferParityCalls)
                        check(probe.explicitNativeCalls == 8 && probe.privateInferParityCalls == 0)
                        sameJson(runtime, runtimeJson(ocr.runtimeDiagnostics()))
                        sameJson(bitmapEvidence, bitmapEvidence(decoded))
                        if (mode == "B0") {
                            progress("BASELINE_RAW_CONTROL_GATE")
                            val allRecordedMatch = trials.length() == 8 &&
                                trials.objects().all { it.getBoolean("matchesRecordedPublicInfer") }
                            check(allRecordedMatch && repeatability) { "B0_RAW_CONTROL_MISMATCH" }
                            baseline.put("rawControlValidated", true)
                        }
                    }
                } finally {
                    if (handle(owner) == 0L) {
                        counts.privateOcrClosed++
                        condition.put("privateOwnerClosed", true)
                    }
                }
                check(condition.getBoolean("privateOwnerClosed"))
            }
            val expectedModes = if (rowSplit) 1 else 3
            val expectedRaw = if (rowSplit) 8 else 24
            check(conditions.length() == expectedModes && counts.rawInferenceStarted == expectedRaw)
            check(counts.rawInferenceCompleted == expectedRaw)
            check(counts.publicRecognizeStarted == 1 && counts.publicRecognizeCompleted == 1)
            if (rowSplit) {
                check(baseline.getBoolean("rawControlValidated")) { "B0_RAW_CONTROL_REQUIRED_BEFORE_ROW_SPLIT" }
                progress("ROW_SPLIT_CANDIDATES")
                evaluateRowSplit(
                    context, model, dictionary, cfg, source, decoded, report, counts,
                    checkNotNull(rowState), owners,
                ) { progress(it) }
                sameJson(bitmapEvidence, bitmapEvidence(decoded))
                report.put("rowSplitCollectionComplete", true)
            }
            report.put("precisionComparisonComplete", !rowSplit).put("collectionComplete", true)
        } catch (error: Throwable) {
            failure = error
            report.put("failurePhase", phase).put("failureClass", error.javaClass.name)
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
            baselineCollector?.let { collector ->
                val snapshot = collector.snapshot()
                counts.publicTraceInferenceBoundaries = snapshot.events.count { it.type.name == "INFER" }
                report.put("baselineFinalSnapshot", snapshotJson(snapshot))
                if (!baseline.optBoolean("publicTraceExact")) {
                    baseline.put("observedEventsAtFailure", JSONArray(snapshot.events.map(::eventJson)))
                }
            }
            clean("privateOcrClosed") {
                owners.forEach { check(handle(it) == 0L) }
                check(counts.privateOcrCreated == counts.privateOcrClosed)
            }
            clean("bitmapRecycled") {
                page?.let {
                    it.recycle()
                    check(it.isRecycled)
                }
            }
            clean("temporaryArraysCleared") {
                traceBytes?.fill(0)
                imageBytes?.fill(0)
                dictionaryBytes?.fill(0)
                tensors.forEach { it.tensor.chw.fill(0f) }
                rowState?.requireClosed()
            }
            clean("modelsUnchanged") {
                val before = checkNotNull(modelBefore)
                val after = fingerprintModels(modelDirectory(context))
                report.put("modelsAfter", after)
                sameJson(before, after)
            }
            clean("inputManifestUnchanged") {
                val after = checkNotNull(inputs).verify()
                report.put("inputManifestAfter", after)
                sameJson(checkNotNull(inputBefore), after)
            }
            clean("sharedIdleAfter") {
                check(!TraceLog.isEnabled && EngineTrace.sink == null)
                report.put("idleAfter", NativeDiagnosticIdleGuard.requireIdle(context))
            }
            cleanup.put("passed", CLEANUP_KEYS.all { cleanup.optBoolean(it) })
            report.put("phase", "TERMINAL").put("counts", counts.json())
                .put("passed", failure == null).put("precisionComparisonComplete", failure == null && !rowSplit)
                .put("collectionComplete", failure == null)
            if (rowSplit) {
                report.put("rowSplitCounts", checkNotNull(rowState).json())
                    .put("rowSplitCollectionComplete", failure == null)
                    .put("candidatePublicOcrCalls", rowState.candidateCompleted)
                    .put("candidateQualityGates", rowState.variantQuality())
                    .put(
                        "candidateQualityGatesPassed",
                        rowState.variantPassed(ReaderOcrRowSplitPlanner.Variant.HORIZONTAL_CELL),
                    )
                    .put(
                        "allVariantsQualityPassed",
                        ReaderOcrRowSplitPlanner.Variant.entries.all(rowState::variantPassed),
                    )
                rowState.collector?.let { report.put("rowSplitTraceSnapshot", snapshotJson(it.snapshot())) }
            }
            try {
                val bytes = report.toString().toByteArray(Charsets.UTF_8)
                try {
                    check(bytes.size in 1..MAX_OUTPUT_BYTES)
                    output = if (rowSplit) {
                        writeExclusive(context, runId, bytes, "reader-ocr-row-split")
                    } else {
                        writeExclusive(context, runId, bytes)
                    }
                } finally {
                    bytes.fill(0)
                }
            } catch (error: Throwable) {
                if (failure == null) {
                    failure = error
                } else if (failure !== error) {
                    failure?.addSuppressed(error)
                }
            }
            val packet = JSONObject().put("schemaVersion", 1).put("runId", runId).put("phase", "TERMINAL")
                .put("passed", failure == null).put("diagnosticOnly", true)
                .put("collectionComplete", failure == null)
                .put("baselineReplayPassed", baseline.optBoolean("passed"))
                .put("bitmapGatePassed", baseline.optBoolean("bitmapExact"))
                .put("runtimeParityPassed", baseline.optBoolean("runtimeParityPassed"))
                .put("baselineTraceExact", baseline.optBoolean("publicTraceExact"))
                .put("baselinePublicResultExact", baseline.optBoolean("publicResultExact"))
                .put("nominalInputsMatchActualPublic", baseline.optBoolean("nominalInputsMatchActualPublic"))
                .put("rawControlValidated", baseline.optBoolean("rawControlValidated"))
                .put("precisionComparisonComplete", failure == null && !rowSplit).put("conditions", conditions.length())
                .put("counts", counts.json()).put("cleanup", cleanup)
                .put("inputManifestBefore", inputBefore ?: JSONObject.NULL)
                .put("inputManifestAfter", report.optJSONObject("inputManifestAfter") ?: JSONObject.NULL)
                .put("outputRetainedForHost", output != null)
                .put("outputRelativeCacheFile", output?.name ?: JSONObject.NULL)
                .put("outputBytes", output?.bytes ?: JSONObject.NULL)
                .put("outputSha256", output?.sha256 ?: JSONObject.NULL)
                .put("failureClass", failure?.javaClass?.name ?: JSONObject.NULL)
                .put("promotionEligible", false).put("qualityImprovementProven", false).put("speedBenchmark", false)
                .put("settingsWritesRequestedByTest", 0).put("networkRequestedByTest", false)
                .put("inputFilesDeletedByTest", 0)
                .put("candidatePublicOcrCalls", rowState?.candidateCompleted ?: 0)
            if (rowSplit) {
                packet.put("scope", "DIAGNOSTIC_COLLECTION_ONLY_NOT_CANDIDATE_QUALITY_SUCCESS")
                    .put("rowSplitCollectionComplete", failure == null)
                    .put("candidateQualityGatesPassed", report.optBoolean("candidateQualityGatesPassed"))
                    .put("rowSplitCounts", checkNotNull(rowState).json())
                    .put("independentNaturalGroundTruthEstablished", false)
                    .put("originalParentCompletedByCandidate", false)
            }
            instrumentation.sendStatus(
                2,
                Bundle().apply { putString(evidenceKey, packet.toString()) },
            )
        }
        failure?.let { throw it }
    }

    private class RowSplitState {
        var generatedParentStarted = 0
        var generatedParentCompleted = 0
        var candidateStarted = 0
        var candidateCompleted = 0
        var neutralControlStarted = 0
        var neutralControlCompleted = 0
        var inferenceBoundaries = 0
        var layoutsCompleted = 0
        var positiveVariantExact = 0
        var negativeFalseAccepts = 0
        var plansCreated = 0
        var plansCleared = 0
        var arraysCreated = 0
        var arraysCleared = 0
        var candidateWarmUpCompleted = false
        var neutralWordControlRawExact: Boolean? = null
        val variantPositiveExact = ReaderOcrRowSplitPlanner.Variant.entries.associateWith { 0 }.toMutableMap()
        val variantPositiveCoverageExact = ReaderOcrRowSplitPlanner.Variant.entries.associateWith { 0 }.toMutableMap()
        val variantNegativeFalseAccepts = ReaderOcrRowSplitPlanner.Variant.entries.associateWith { 0 }.toMutableMap()
        val bitmaps = ArrayList<Bitmap>()
        val drawings = ArrayList<ReaderOcrRowSplitFixtures.Drawing>()
        var collector: OcrSelectionDiagnostics? = null
        val totalStarted get() = generatedParentStarted + candidateStarted + neutralControlStarted
        val totalCompleted get() = generatedParentCompleted + candidateCompleted + neutralControlCompleted

        fun json() = JSONObject().put("generatedParentPublicStarted", generatedParentStarted)
            .put("generatedParentPublicCompleted", generatedParentCompleted)
            .put("candidatePublicStarted", candidateStarted).put("candidatePublicCompleted", candidateCompleted)
            .put("neutralSingleLineControlPublicStarted", neutralControlStarted)
            .put("neutralSingleLineControlPublicCompleted", neutralControlCompleted)
            .put("totalPublicStarted", totalStarted).put("totalPublicCompleted", totalCompleted)
            .put("traceInferenceBoundaries", inferenceBoundaries).put("layoutsCompleted", layoutsCompleted)
            .put("positiveVariantExact", positiveVariantExact).put("negativeFalseAccepts", negativeFalseAccepts)
            .put("plansCreated", plansCreated).put("plansCleared", plansCleared)
            .put("ownedPixelArraysCreated", arraysCreated).put("ownedPixelArraysCleared", arraysCleared)
            .put("ownedBitmapsCreated", bitmaps.size).put("ownedBitmapsRecycled", bitmaps.count { it.isRecycled })
            .put("generatedRastersCreated", drawings.size).put("generatedRastersClosed", drawings.count { it.closed })
            .put(
                "bitmapCounterScope",
                "Owned candidate tiles, natural strip and neutral control; generated rasters counted separately",
            )
            .put("candidateWarmUpCompleted", candidateWarmUpCompleted)
            .put("neutralWordControlRawExact", neutralWordControlRawExact ?: JSONObject.NULL)
            .put("variantQualityGates", variantQuality())
            .put("maximumPublicCalls", 256).put("maximumTraceInferenceBoundaries", 2000)
            .put("warmUpInternalNativeForwardCountMeasured", false)

        fun variantQuality() = JSONArray(
            ReaderOcrRowSplitPlanner.Variant.entries.map { variant ->
                JSONObject().put("variant", variant.name).put("expectedPositiveLayouts", 16)
                    .put("positiveExact", variantPositiveExact.getValue(variant))
                    .put("positiveAlphaCoverageExact", variantPositiveCoverageExact.getValue(variant))
                    .put("expectedNegativeLayouts", 8)
                    .put("negativeFalseAccepts", variantNegativeFalseAccepts.getValue(variant))
                    .put("neutralWordControlRawExact", neutralWordControlRawExact ?: JSONObject.NULL)
                    .put("passed", variantPassed(variant))
            },
        )

        fun variantPassed(variant: ReaderOcrRowSplitPlanner.Variant) =
            layoutsCompleted == 24 && variantPositiveExact.getValue(variant) == 16 &&
                variantPositiveCoverageExact.getValue(variant) == 16 &&
                variantNegativeFalseAccepts.getValue(variant) == 0 && neutralWordControlRawExact == true

        fun requireClosed() {
            check(plansCreated == plansCleared && arraysCreated == arraysCleared)
            check(bitmaps.all { it.isRecycled })
            check(
                drawings.all { drawing ->
                    drawing.closed && drawing.page.isRecycled && drawing.slots.all { slot ->
                        slot.alphaPixels.none { bit -> bit }
                    }
                },
            )
        }
    }

    private suspend fun evaluateRowSplit(
        context: Context,
        model: File,
        dictionary: List<String>,
        config: OcrConfig,
        source: Reference,
        page: Bitmap,
        report: JSONObject,
        counts: Counts,
        state: RowSplitState,
        owners: MutableList<Ocr>,
        progress: (String) -> Unit,
    ) {
        check(counts.privateOcrCreated == counts.privateOcrClosed && counts.rawInferenceCompleted == 8)
        NativeDiagnosticIdleGuard.requireIdle(context)
        val trace = OcrSelectionDiagnostics(512, 65536, captureInputGeometry = true)
        state.collector = trace
        val owner = Ocr(model.path, dictionary, config, trace)
        owners += owner
        counts.privateOcrCreated++
        val natural = JSONArray()
        report.put("rowSplitNaturalResults", natural)
        try {
            owner.use { ocr ->
                sameJson(source.runtime, runtimeJson(ocr.runtimeDiagnostics()))
                report.put("rowSplitActualRuntime", runtimeJson(ocr.runtimeDiagnostics()))
                counts.warmUpStarted++
                ocr.warmUp()
                counts.warmUpCompleted++
                state.candidateWarmUpCompleted = true
                check(trace.snapshot().callCount == 0L && trace.snapshot().events.isEmpty())
                evaluateGeneratedRowSplit(context, ocr, trace, page.density, report, state, progress)

                progress("ROW_SPLIT_CURRENT_PARENT")
                val missing = source.lines.single { line ->
                    line.events.single { it.getString("type") == "LINE_END" }.getString("text").isBlank()
                }
                AnalysisRgb.acquire(page).use { analysis ->
                    val reconstruction = Reconstruction(ocr)
                    val strip = reconstruction.ownedCrop(analysis.bitmap, missing, 0)
                    state.bitmaps += strip
                    try {
                        val primary = missing.events.single {
                            it.getString("type") == "INFER" && it.getInt("attemptIndex") == 0 &&
                                it.getString("role") == "PRIMARY"
                        }
                        report.put("rowSplitNaturalOwnedCrop", reconstruction.verifyOwnedCrop(strip, primary))
                            .put("naturalParentGeometryChanged", false)
                            .put("naturalParentIndependentGroundTruth", JSONObject.NULL)
                        val before = bitmapEvidence(strip)
                        val pixels = rowPixels(strip, state)
                        try {
                            for (variant in ReaderOcrRowSplitPlanner.Variant.entries) {
                                natural.put(evaluateRowVariant(ocr, trace, strip, pixels, variant, state, null))
                            }
                        } finally {
                            pixels.fill(0)
                            state.arraysCleared++
                        }
                        sameJson(before, bitmapEvidence(strip))
                    } finally {
                        strip.recycle()
                    }
                }
                check(state.layoutsCompleted == 24 && state.generatedParentCompleted == 24)
                check(state.totalStarted == state.totalCompleted && state.totalCompleted <= 256)
                requireRowTrace(trace.snapshot())
                sameJson(source.runtime, runtimeJson(ocr.runtimeDiagnostics()))
                report.put("rowSplitTraceSnapshot", snapshotJson(trace.snapshot()))
                    .put("candidatePublicOcrCalls", state.candidateCompleted)
                    .put("rowSplitPositiveVariantExpected", 32)
                    .put("rowSplitNegativeVariantExpected", 16)
                    .put("candidateQualityGatesPrimaryVariant", "HORIZONTAL_CELL")
                    .put("candidateQualityGates", state.variantQuality())
                    .put("allVariantsQualityPassed", ReaderOcrRowSplitPlanner.Variant.entries.all(state::variantPassed))
                    .put(
                        "candidateQualityGatesPassed",
                        state.variantPassed(ReaderOcrRowSplitPlanner.Variant.HORIZONTAL_CELL),
                    )
                    .put("qualityImprovementProven", false).put("promotionEligible", false)
            }
        } finally {
            if (handle(owner) == 0L) counts.privateOcrClosed++
            report.put("rowSplitCounts", state.json())
            report.put("rowSplitTraceSnapshot", snapshotJson(trace.snapshot()))
        }
    }

    private suspend fun evaluateGeneratedRowSplit(
        context: Context,
        ocr: Ocr,
        trace: OcrSelectionDiagnostics,
        density: Int,
        report: JSONObject,
        state: RowSplitState,
        progress: (String) -> Unit,
    ) {
        val specifications = ReaderOcrRowSplitFixtures.specifications()
        report.put("rowSplitDeclaredSpecifications", JSONArray(specifications.map { it.json() }))
            .put("rowSplitExpectedGeneratedLayouts", 24).put("rowSplitExpectedPositiveLayouts", 16)
            .put("rowSplitExpectedNegativeLayouts", 8)
            .put(
                "generatedGroundTruthScope",
                "Predeclared drawText strings and independent alpha masks; no normalization",
            )
            .put(
                "candidateAcceptancePolicy",
                "Exactly three non-kept nonblank children; large component must be ASCII digits",
            )
            .put("candidateAcceptanceUsesGroundTruth", false)
            .put("candidateSourceOutsideTileContextChanged", true)
        val generated = JSONArray()
        report.put("rowSplitGeneratedResults", generated)
        val rasterHashes = ArrayList<String>()
        for ((index, specification) in specifications.withIndex()) {
            currentCoroutineContext().ensureActive()
            NativeDiagnosticIdleGuard.requireIdle(context)
            progress("ROW_SPLIT_GENERATED_$index")
            val drawing = ReaderOcrRowSplitFixtures.open(specification, density)
            state.drawings += drawing
            try {
                val before = bitmapEvidence(drawing.page)
                val parent = drawing.freshParent()
                val parentObservation = observeRowPublic(
                    ocr,
                    trace,
                    drawing.page,
                    listOf(parent),
                    "GENERATED_PARENT",
                    state,
                )
                val row = JSONObject().put("layout", drawing.metadata).put("parentPublic", parentObservation)
                    .put("variants", JSONArray())
                generated.put(row)
                rasterHashes += drawing.metadata.getString("rasterSha256")
                val pixels = rowPixels(drawing.page, state)
                try {
                    for (variant in ReaderOcrRowSplitPlanner.Variant.entries) {
                        val result = evaluateRowVariant(ocr, trace, drawing.page, pixels, variant, state, drawing)
                        row.getJSONArray("variants").put(result)
                        if (specification.positive && result.getBoolean("independentOracleExact")) {
                            state.positiveVariantExact++
                            state.variantPositiveExact[variant] = state.variantPositiveExact.getValue(variant) + 1
                        }
                        if (specification.positive &&
                            result.getJSONObject("independentAlphaCoverage").getBoolean("exact")
                        ) {
                            state.variantPositiveCoverageExact[variant] =
                                state.variantPositiveCoverageExact.getValue(variant) + 1
                        }
                        if (!specification.positive && result.getBoolean("atomicCandidateAccepted")) {
                            state.negativeFalseAccepts++
                            state.variantNegativeFalseAccepts[variant] =
                                state.variantNegativeFalseAccepts.getValue(variant) + 1
                        }
                    }
                } finally {
                    pixels.fill(0)
                    state.arraysCleared++
                }
                sameJson(before, bitmapEvidence(drawing.page))
                check(geometryBits(parent.quad) == geometryBits(drawing.freshParent().quad))
                check(parent.score.toRawBits() == 0.875f.toRawBits())
                row.put("parentRasterAndGeometryPreserved", true)
                state.layoutsCompleted++
            } finally {
                drawing.close()
            }
        }
        report.put("generatedRasterDistinctHashes", rasterHashes.distinct().size)
            .put("generatedRasterDuplicateHashes", rasterHashes.size - rasterHashes.distinct().size)
            .put("requestedFontFamiliesProveDifferentFontBinaries", false)

        evaluateRowWordControl(ocr, trace, density, report, state, progress)
    }

    private suspend fun evaluateRowWordControl(
        ocr: Ocr,
        trace: OcrSelectionDiagnostics,
        density: Int,
        report: JSONObject,
        state: RowSplitState,
        progress: (String) -> Unit,
    ) {
        progress("ROW_SPLIT_NEUTRAL_SINGLE_LINE_CONTROL")
        val wordControl = ReaderOcrRowSplitFixtures.openWordControls(density)
        state.bitmaps += wordControl.page
        try {
            val observation = observeRowPublic(
                ocr,
                trace,
                wordControl.page,
                wordControl.lines,
                "NEUTRAL_CONTROL",
                state,
            )
            state.neutralWordControlRawExact = wordControl.lines.map { it.text } == wordControl.expected &&
                observation.getJSONArray("lines").objects().none { it.getBoolean("intentionallyKept") }
            report.put(
                "neutralWordControl",
                JSONObject().put("words", JSONArray(wordControl.expected)).put("publicObservation", observation)
                    .put("rawExact", state.neutralWordControlRawExact)
                    .put("priorEncodedRasterByteIdentityClaimed", false)
                    .put("scope", "Historical word set drawn anew; separate from the 24 structural layouts"),
            )
        } finally {
            wordControl.page.recycle()
        }
    }

    private fun markFullGlyphControl(json: JSONObject, state: RowSplitState) {
        for (key in listOf(
            "candidateQualityGatesPrimaryVariant",
            "candidateQualityGatesPassed",
            "candidateQualityGates",
            "allVariantsQualityPassed",
            "qualityGateSelfCheckPassed",
        )) {
            json.remove(key)
        }
        json.put("scope", "GENERATED_HORIZONTAL_FULL_GLYPH_ORACLE_CONTROL_ONLY")
            .put("productionCandidateEvaluated", false).put("oracleCoordinatesUsed", true)
            .put("qualityPromotion", false).put("candidateQualityGateResultsApplicable", false)
            .put("candidatePublicOcrCalls", 0).put("oracleControlPublicCalls", state.candidateCompleted)
            .put("oracleControlPublicStarted", state.candidateStarted)
            .put("expectedOracleControlPublicCalls", 36)
            .put("fullGlyphControlCollectionComplete", json.optBoolean("collectionComplete"))
            .put("wholePageCompletionEvaluated", false)
            .put(
                "counterScope",
                "rowSplitCounts.candidate* count only CONTROL_BASELINE and CONTROL_FULL_GLYPH calls; no production candidate",
            )
    }

    private suspend fun evaluateFullGlyphControl(
        context: Context,
        ocr: Ocr,
        trace: OcrSelectionDiagnostics,
        density: Int,
        report: JSONObject,
        state: RowSplitState,
        progress: (String) -> Unit,
    ) {
        val specifications = ReaderOcrRowSplitFixtures.specifications()
        val results = JSONArray()
        val totals = JSONObject()
        for (key in listOf(
            "layoutsCompleted", "controlledLayouts", "controlledSlots", "baselinePublicCalls", "fullGlyphPublicCalls",
            "unchangedInputSlots", "extendedXSlots", "unchangedInputRawRepeatableSlots",
            "baselineBodyRawExact", "fullGlyphBodyRawExact", "baselineNumberRawExact", "fullGlyphNumberRawExact",
            "baselineMissingAlphaPixels", "baselineMissingAlphaSourceRgbBlackPixels",
            "baselineMissingAlphaSourceRgbNonBlackPixels", "wordControlPublicCalls",
        )) {
            totals.put(key, 0)
        }
        fun add(key: String, amount: Int = 1) {
            totals.put(key, totals.getInt(key) + amount)
        }
        report.put("fullGlyphDeclaredSpecifications", JSONArray(specifications.map { it.json() }))
            .put("fullGlyphGeneratedResults", results).put("fullGlyphControlCounts", totals)
            .put("expectedGeneratedLayouts", 24).put("expectedControlledPositiveLayouts", 6)
            .put("expectedControlledSlots", 18).put("expectedOracleControlPublicCalls", 36)
            .put(
                "oracleControlPolicy",
                "B equals A when target alpha is contained; otherwise X union full-alpha plus 2px; Y unchanged",
            )
            .put("expectedTextPassedToOcr", false).put("rawTextNormalizationRequested", false)
            .put("oracleMasksModified", false)
        for ((index, specification) in specifications.withIndex()) {
            currentCoroutineContext().ensureActive()
            NativeDiagnosticIdleGuard.requireIdle(context)
            progress("FULL_GLYPH_CONTROL_LAYOUT_$index")
            val drawing = ReaderOcrRowSplitFixtures.open(specification, density)
            state.drawings += drawing
            try {
                val before = bitmapEvidence(drawing.page)
                check(before.getJSONObject("metadata").getInt("density") == density)
                check(before.getString("logicalArgb32LeSha256") == drawing.metadata.getString("rasterSha256"))
                val row = JSONObject().put("layout", drawing.metadata).put("inputOriginalBitmap", before)
                    .put("inputOriginalSha256", before.getString("logicalArgb32LeSha256"))
                    .put("controlled", false).put("slots", JSONArray())
                results.put(row)
                val pixels = rowPixels(drawing.page, state)
                try {
                    val plan = ReaderOcrRowSplitPlanner.plan(
                        pixels,
                        drawing.page.width,
                        drawing.page.height,
                        ReaderOcrRowSplitPlanner.Variant.HORIZONTAL_CELL,
                        "h",
                    )
                    state.plansCreated++
                    try {
                        row.put("plannerAccepted", plan.planned).put("plannerReason", plan.reason.name)
                            .put("definedCoreCoverageExact", plan.definedCoreCoverageExact)
                            .put(
                                "definedCorePixels",
                                plan.definedCorePixels,
                            ).put("assignedCorePixels", plan.assignedCorePixels)
                        if (specification.positive && plan.planned) {
                            check(plan.definedCoreCoverageExact && plan.groups.map { it.id } == listOf(0, 1, 2))
                            check(drawing.slots.map { it.id } == listOf(0, 1, 2))
                            row.put("controlled", true)
                            add("controlledLayouts")
                            for (group in plan.groups) {
                                val slot = drawing.slots.single { it.id == group.id }
                                val expected = checkNotNull(slot.expected)
                                val (controlBounds, alpha) = fullGlyphControlBounds(
                                    drawing,
                                    slot,
                                    group.cellBounds,
                                    pixels,
                                )
                                val unchanged = controlBounds == group.cellBounds
                                val slotRow = JSONObject().put("slotId", group.id).put("kind", group.kind.name)
                                    .put("baselineSourceCell", rowBounds(group.cellBounds))
                                    .put("fullGlyphSourceCell", rowBounds(controlBounds)).put("alphaEvidence", alpha)
                                    .put("inputBoundsUnchanged", unchanged).put("expectedRawText", expected)
                                row.getJSONArray("slots").put(slotRow)
                                for ((label, bounds) in listOf("A" to group.cellBounds, "B" to controlBounds)) {
                                    val tile = rowTile(drawing.page, pixels, bounds, state)
                                    try {
                                        val tileBefore = bitmapEvidence(tile)
                                        val line = wholeTileLine(tile)
                                        val observation = observeRowPublic(
                                            ocr,
                                            trace,
                                            tile,
                                            listOf(line),
                                            if (label == "A") "CONTROL_BASELINE" else "CONTROL_FULL_GLYPH",
                                            state,
                                        )
                                        sameJson(tileBefore, bitmapEvidence(tile))
                                        val rawExact = line.text == expected &&
                                            !observation.getJSONArray(
                                                "lines",
                                            ).getJSONObject(0).getBoolean("intentionallyKept")
                                        slotRow.put(
                                            label,
                                            JSONObject().put(
                                                "sourceCell",
                                                rowBounds(bounds),
                                            ).put("tileBitmap", tileBefore)
                                                .put("publicObservation", observation).put("rawExact", rawExact)
                                                .put("actualInferInputs", controlInferInputs(observation)),
                                        )
                                        add(if (label == "A") "baselinePublicCalls" else "fullGlyphPublicCalls")
                                        if (rawExact) {
                                            add(
                                                (if (label == "A") "baseline" else "fullGlyph") +
                                                    (if (group.id == 2) "NumberRawExact" else "BodyRawExact"),
                                            )
                                        }
                                    } finally {
                                        tile.recycle()
                                    }
                                }
                                val a = slotRow.getJSONObject("A")
                                val b = slotRow.getJSONObject("B")
                                val inputA = a.getJSONArray("actualInferInputs")
                                val inputB = b.getJSONArray("actualInferInputs")
                                check(inputA.length() > 0 && inputB.length() > 0)
                                val allInputsEqual = inputA.toString() == inputB.toString()
                                val rawA = a.getJSONObject("publicObservation").getJSONArray("lines").getJSONObject(0)
                                val rawB = b.getJSONObject("publicObservation").getJSONArray("lines").getJSONObject(0)
                                val rawEqual = rawA.getString("text") == rawB.getString("text") &&
                                    rawA.getString("direction") == rawB.getString("direction") &&
                                    rawA.getBoolean("intentionallyKept") == rawB.getBoolean("intentionallyKept")
                                if (unchanged) {
                                    sameJson(a.getJSONObject("tileBitmap"), b.getJSONObject("tileBitmap"))
                                    sameJson(inputA.getJSONObject(0), inputB.getJSONObject(0))
                                    add("unchangedInputSlots")
                                    if (rawEqual) add("unchangedInputRawRepeatableSlots")
                                } else {
                                    add("extendedXSlots")
                                }
                                slotRow.put("allActualInferInputsEqual", allInputsEqual).put("rawAEqualsB", rawEqual)
                                    .put("unchangedFirstActualInputExact", if (unchanged) true else JSONObject.NULL)
                                add("baselineMissingAlphaPixels", alpha.getInt("baselineMissingTargetAlphaPixels"))
                                add(
                                    "baselineMissingAlphaSourceRgbBlackPixels",
                                    alpha.getInt("missingAlphaSourceRgbBlackPixels"),
                                )
                                add(
                                    "baselineMissingAlphaSourceRgbNonBlackPixels",
                                    alpha.getInt("missingAlphaSourceRgbNonBlackPixels"),
                                )
                                add("controlledSlots")
                            }
                        }
                    } finally {
                        plan.clear()
                        check(plan.coreAssignment.all { it == -1 })
                        state.plansCleared++
                    }
                } finally {
                    pixels.fill(0)
                    state.arraysCleared++
                }
                sameJson(before, bitmapEvidence(drawing.page))
                row.put("originalRasterPreserved", true)
                state.layoutsCompleted++
                add("layoutsCompleted")
            } finally {
                drawing.close()
            }
        }
        check(totals.getInt("controlledLayouts") == 6 && totals.getInt("controlledSlots") == 18)
        check(totals.getInt("baselinePublicCalls") == 18 && totals.getInt("fullGlyphPublicCalls") == 18)
        evaluateRowWordControl(ocr, trace, density, report, state, progress)
        totals.put("wordControlPublicCalls", state.neutralControlCompleted)
    }

    private fun fullGlyphControlBounds(
        drawing: ReaderOcrRowSplitFixtures.Drawing,
        slot: ReaderOcrRowSplitFixtures.Slot,
        baseline: ReaderOcrRowSplitPlanner.Bounds,
        pixels: IntArray,
    ): Pair<ReaderOcrRowSplitPlanner.Bounds, JSONObject> {
        val width = drawing.page.width
        check(slot.alphaPixels.size == pixels.size && slot.clippedAlphaPixels == 0) {
            "UNCLIPPED_FULL_ALPHA_CONTROL_REQUIRED"
        }
        var left = width
        var top = drawing.page.height
        var right = 0
        var bottom = 0
        var total = 0
        var missing = 0
        var yMissing = 0
        var sourceBlack = 0
        var missingSourceBlack = 0
        for (index in slot.alphaPixels.indices) {
            if (!slot.alphaPixels[index]) continue
            val x = index % width
            val y = index / width
            left = minOf(left, x)
            top = minOf(top, y)
            right = maxOf(right, x + 1)
            bottom = maxOf(bottom, y + 1)
            total++
            val black = (pixels[index] and 0x00FFFFFF) == 0
            if (black) sourceBlack++
            if (y < baseline.top || y >= baseline.bottomExclusive) yMissing++
            if (!contains(baseline, x, y)) {
                missing++
                if (black) missingSourceBlack++
            }
        }
        check(total > 0 && yMissing == 0) { "FULL_ALPHA_VERTICAL_LOSS_CANNOT_BE_FIXED_BY_X_CONTROL" }
        val full = ReaderOcrRowSplitPlanner.Bounds(left, top, right, bottom)
        val control = if (missing == 0) {
            baseline
        } else {
            ReaderOcrRowSplitPlanner.Bounds(
                minOf(baseline.left, left - 2),
                baseline.top,
                maxOf(baseline.rightExclusive, right + 2),
                baseline.bottomExclusive,
            )
        }
        check(control.left >= 0 && control.rightExclusive <= width) { "FULL_ALPHA_X_CONTEXT_EXCEEDS_SOURCE" }
        check(control.top == baseline.top && control.bottomExclusive == baseline.bottomExclusive)
        var controlMissing = 0
        var baselineForeign = 0
        var controlForeign = 0
        for (other in drawing.slots) {
            for (index in other.alphaPixels.indices) {
                if (!other.alphaPixels[index]) continue
                val x = index % width
                val y = index / width
                if (other.id == slot.id) {
                    if (!contains(control, x, y)) controlMissing++
                } else {
                    if (contains(baseline, x, y)) baselineForeign++
                    if (contains(control, x, y)) controlForeign++
                }
            }
        }
        check(controlMissing == 0 && baselineForeign == 0 && controlForeign == 0) {
            "ISOLATED_FULL_ALPHA_CONTROL_REQUIRED"
        }
        if (missing == 0) check(control == baseline) { "UNCUT_INPUT_CONTROL_MUST_BE_IDENTICAL" }
        val evidence = JSONObject().put("targetFullAlphaBounds", rowBounds(full)).put("targetAlphaPixels", total)
            .put("clippedTargetAlphaPixels", slot.clippedAlphaPixels)
            .put("baselineMissingTargetAlphaPixels", missing).put("controlMissingTargetAlphaPixels", controlMissing)
            .put("baselineAlphaCoverageExact", missing == 0).put("controlAlphaCoverageExact", true)
            .put("baselineVerticalMissingAlphaPixels", yMissing)
            .put("baselineForeignAlphaPixels", baselineForeign).put("controlForeignAlphaPixels", controlForeign)
            .put("targetAlphaSourceRgbBlackPixels", sourceBlack).put(
                "targetAlphaSourceRgbNonBlackPixels",
                total - sourceBlack,
            )
            .put("missingAlphaSourceRgbBlackPixels", missingSourceBlack)
            .put("missingAlphaSourceRgbNonBlackPixels", missing - missingSourceBlack)
            .put(
                "sourceRgbScope",
                "Opaque white-analysis RGB before tile complement; zero equals declared black fixture background",
            )
            .put("oracleCoordinatesUsedForDiagnosticControlOnly", true)
        return control to evidence
    }

    private fun contains(bounds: ReaderOcrRowSplitPlanner.Bounds, x: Int, y: Int) =
        x >= bounds.left && x < bounds.rightExclusive && y >= bounds.top && y < bounds.bottomExclusive

    private fun wholeTileLine(tile: Bitmap) = TextLine(
        listOf(
            Pt(0f, 0f),
            Pt((tile.width - 1).toFloat(), 0f),
            Pt((tile.width - 1).toFloat(), (tile.height - 1).toFloat()),
            Pt(0f, (tile.height - 1).toFloat()),
        ),
        0.875f,
    )

    private fun controlInferInputs(observation: JSONObject) = JSONArray(
        observation.getJSONArray("events").objects().filter { it.getString("type") == "INFER" }.map { event ->
            JSONObject().put("attemptIndex", event.getInt("attemptIndex")).put("role", event.getString("role"))
                .put("inputWidth", event.getInt("inputWidth")).put("inputHeight", event.getInt("inputHeight"))
                .put("actualMargin", event.getInt("actualMargin")).put("chwSha256", event.getString("chwSha256"))
        },
    )

    private fun requireRowQualityGateSelfCheck() {
        val state = RowSplitState().apply {
            layoutsCompleted = 24
            neutralWordControlRawExact = true
            ReaderOcrRowSplitPlanner.Variant.entries.forEach { variant ->
                variantPositiveExact[variant] = 16
                variantPositiveCoverageExact[variant] = 16
            }
        }
        check(ReaderOcrRowSplitPlanner.Variant.entries.all(state::variantPassed))
        state.neutralWordControlRawExact = false
        check(ReaderOcrRowSplitPlanner.Variant.entries.none(state::variantPassed))
        state.neutralWordControlRawExact = true
        val variant = ReaderOcrRowSplitPlanner.Variant.HORIZONTAL_CELL
        state.variantPositiveCoverageExact[variant] = 15
        check(!state.variantPassed(variant))
        state.variantPositiveCoverageExact[variant] = 16
        state.variantNegativeFalseAccepts[variant] = 1
        check(!state.variantPassed(variant))
    }

    private suspend fun evaluateRowVariant(
        ocr: Ocr,
        trace: OcrSelectionDiagnostics,
        strip: Bitmap,
        pixels: IntArray,
        variant: ReaderOcrRowSplitPlanner.Variant,
        state: RowSplitState,
        drawing: ReaderOcrRowSplitFixtures.Drawing?,
    ): JSONObject {
        val plan = ReaderOcrRowSplitPlanner.plan(pixels, strip.width, strip.height, variant, "h")
        state.plansCreated++
        try {
            val result = JSONObject().put("variant", variant.name).put("plannerAccepted", plan.planned)
                .put("plannerReason", plan.reason.name).put("definedCoreCoverageExact", plan.definedCoreCoverageExact)
                .put("definedCorePixels", plan.definedCorePixels).put("assignedCorePixels", plan.assignedCorePixels)
                .put("componentCount", plan.componentCount).put("tallComponentCount", plan.tallComponentCount)
                .put("groups", JSONArray()).put("children", JSONArray())
                .put("coreCoverageIsSemanticCoverage", false).put("atomicCandidateAccepted", false)
                .put("independentOracleExact", false)
                .put("independentGroundTruthAvailable", drawing != null)
                .put("sourceTileInversion", "Opaque white-analysis RGB channel complement; no original mutation")
                .put("directionForced", false).put("parentMutation", false)
            val coverage = drawing?.let { ReaderOcrRowSplitFixtures.coverage(it, plan) }
            result.put("independentAlphaCoverage", coverage?.json() ?: JSONObject.NULL)
            val texts = ArrayList<String>()
            val keptChildren = ArrayList<Boolean>()
            for (group in plan.groups) {
                result.getJSONArray("groups").put(
                    JSONObject().put("id", group.id).put("kind", group.kind.name)
                        .put("inkBounds", rowBounds(group.inkBounds)).put("cellBounds", rowBounds(group.cellBounds))
                        .put("corePixelCount", group.corePixelCount),
                )
            }
            if (plan.planned) {
                check(plan.definedCoreCoverageExact && plan.groups.map { it.id } == listOf(0, 1, 2))
                for (group in plan.groups) {
                    currentCoroutineContext().ensureActive()
                    val tile = rowTile(strip, pixels, group.cellBounds, state)
                    try {
                        val child = TextLine(
                            listOf(
                                Pt(0f, 0f),
                                Pt((tile.width - 1).toFloat(), 0f),
                                Pt((tile.width - 1).toFloat(), (tile.height - 1).toFloat()),
                                Pt(0f, (tile.height - 1).toFloat()),
                            ),
                            0.875f,
                        )
                        val observation = observeRowPublic(ocr, trace, tile, listOf(child), "CANDIDATE", state)
                        texts += child.text
                        val kept = observation.getJSONArray("lines").getJSONObject(0).getBoolean("intentionallyKept")
                        keptChildren += kept
                        result.getJSONArray("children").put(
                            JSONObject().put("groupId", group.id).put("kind", group.kind.name)
                                .put("sourceCell", rowBounds(group.cellBounds))
                                .put("tileBitmap", bitmapEvidence(tile)).put("publicObservation", observation),
                        )
                    } finally {
                        tile.recycle()
                    }
                }
                val accepted = texts.size == 3 && texts.all { it.isNotBlank() } && keptChildren.none { it } &&
                    texts[2].isNotEmpty() && texts[2].all { it in '0'..'9' }
                result.put("atomicCandidateAccepted", accepted)
                if (drawing != null) {
                    val exact = accepted && coverage?.exact == true && texts == drawing.spec.words
                    result.put("independentOracleExact", exact)
                }
            }
            if (drawing != null) {
                val gate = if (drawing.spec.positive) {
                    result.getBoolean("independentOracleExact")
                } else {
                    !result.getBoolean("atomicCandidateAccepted")
                }
                result.put("candidateQualityGatePassed", gate)
            } else {
                result.put("candidateQualityGatePassed", JSONObject.NULL)
                    .put("qualityImprovementProven", false).put("parentCompletionPermitted", false)
            }
            return result
        } finally {
            plan.clear()
            check(plan.coreAssignment.all { it == -1 })
            state.plansCleared++
        }
    }

    private suspend fun observeRowPublic(
        ocr: Ocr,
        collector: OcrSelectionDiagnostics,
        bitmap: Bitmap,
        lines: List<TextLine>,
        category: String,
        state: RowSplitState,
    ): JSONObject {
        currentCoroutineContext().ensureActive()
        check(state.totalStarted < 256 && state.inferenceBoundaries < 2000)
        val before = bitmapEvidence(bitmap)
        val bits = lines.map { geometryBits(it.quad) }
        val scores = lines.map { it.score.toRawBits() }
        val ordinal = collector.snapshot().callCount + 1
        when (category) {
            "GENERATED_PARENT" -> state.generatedParentStarted++
            "CANDIDATE", "CONTROL_BASELINE", "CONTROL_FULL_GLYPH" -> state.candidateStarted++
            "NEUTRAL_CONTROL" -> state.neutralControlStarted++
            else -> error("DECLARED_PUBLIC_CALL_CATEGORY_REQUIRED")
        }
        val kept = ocr.recognize(bitmap, lines)
        when (category) {
            "GENERATED_PARENT" -> state.generatedParentCompleted++
            "CANDIDATE", "CONTROL_BASELINE", "CONTROL_FULL_GLYPH" -> state.candidateCompleted++
            "NEUTRAL_CONTROL" -> state.neutralControlCompleted++
        }
        val snapshot = collector.snapshot()
        requireRowTrace(snapshot)
        check(snapshot.callCount == ordinal)
        val events = snapshot.events.filter { it.callOrdinal == ordinal }
        check(events.count { it.type.name == "CALL_START" } == 1 && events.count { it.type.name == "CALL_END" } == 1)
        check(events.count { it.type.name == "LINE_END" } == lines.size)
        state.inferenceBoundaries += events.count { it.type.name == "INFER" }
        check(state.inferenceBoundaries <= 2000)
        sameJson(before, bitmapEvidence(bitmap))
        check(
            lines.indices.all {
                geometryBits(lines[it].quad) == bits[it] && lines[it].score.toRawBits() == scores[it]
            },
        )
        return JSONObject().put("category", category).put("callOrdinal", ordinal)
            .put("bitmapAndGeometryPreserved", true).put("events", JSONArray(events.map(::eventJson)))
            .put("inferenceBoundaries", events.count { it.type.name == "INFER" })
            .put(
                "lines",
                JSONArray(
                    lines.mapIndexed { index, line ->
                        JSONObject().put("index", index).put("text", line.text).put("direction", line.direction)
                            .put("intentionallyKept", line in kept)
                    },
                ),
            )
    }

    private fun rowPixels(bitmap: Bitmap, state: RowSplitState): IntArray {
        check(bitmap.width in 2..4096 && bitmap.height in 2..256 && bitmap.width.toLong() * bitmap.height <= 262144)
        val pixels = IntArray(bitmap.width * bitmap.height)
        state.arraysCreated++
        try {
            AnalysisRgb.acquire(bitmap).use {
                it.bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            }
            check(pixels.all { it ushr 24 == 255 })
            return pixels
        } catch (error: Throwable) {
            pixels.fill(0)
            state.arraysCleared++
            throw error
        }
    }

    private fun rowTile(
        strip: Bitmap,
        pixels: IntArray,
        bounds: ReaderOcrRowSplitPlanner.Bounds,
        state: RowSplitState,
    ): Bitmap {
        check(bounds.left >= 0 && bounds.top >= 0)
        check(bounds.rightExclusive <= strip.width && bounds.bottomExclusive <= strip.height)
        check(bounds.width >= 2 && bounds.height >= 2)
        val tilePixels = IntArray(bounds.width * bounds.height)
        state.arraysCreated++
        var tile: Bitmap? = null
        var transferred = false
        try {
            for (y in 0 until bounds.height) {
                for (x in 0 until bounds.width) {
                    val source = pixels[(bounds.top + y) * strip.width + bounds.left + x]
                    tilePixels[y * bounds.width + x] = 0xFF000000.toInt() or
                        ((255 - (source ushr 16 and 255)) shl 16) or
                        ((255 - (source ushr 8 and 255)) shl 8) or (255 - (source and 255))
                }
            }
            val owned = Bitmap.createBitmap(bounds.width, bounds.height, Bitmap.Config.ARGB_8888)
            tile = owned
            state.bitmaps += owned
            owned.density = strip.density
            owned.setHasAlpha(false)
            owned.setPixels(tilePixels, 0, bounds.width, 0, 0, bounds.width, bounds.height)
            return owned.also { transferred = true }
        } finally {
            tilePixels.fill(0)
            state.arraysCleared++
            if (!transferred) tile?.recycle()
        }
    }

    private fun rowBounds(bounds: ReaderOcrRowSplitPlanner.Bounds) = JSONArray(
        listOf(bounds.left, bounds.top, bounds.rightExclusive, bounds.bottomExclusive),
    )

    private fun requireRowTrace(snapshot: OcrSelectionDiagnostics.Snapshot) {
        check(!snapshot.truncated && snapshot.droppedLines == 0L && snapshot.droppedEvents == 0L)
        check(snapshot.recordingFailureCount == 0L && snapshot.events.none { it.errorClass != null })
        check(snapshot.callCount <= 256 && snapshot.events.count { it.type.name == "INFER" } <= 2000)
    }

    private class Counts {
        var publicRecognizeStarted = 0
        var publicRecognizeCompleted = 0
        var publicTraceInferenceBoundaries = 0
        var warmUpStarted = 0
        var warmUpCompleted = 0
        var rawInferenceStarted = 0
        var rawInferenceCompleted = 0
        var privateOcrCreated = 0
        var privateOcrClosed = 0
        var tensorCount = 0
        fun json() = JSONObject().put("publicRecognizeStarted", publicRecognizeStarted)
            .put("publicRecognizeCompleted", publicRecognizeCompleted)
            .put("publicTraceInferenceBoundaries", publicTraceInferenceBoundaries)
            .put("warmUpStarted", warmUpStarted).put("warmUpCompleted", warmUpCompleted)
            .put("rawInferenceStarted", rawInferenceStarted).put("rawInferenceCompleted", rawInferenceCompleted)
            .put("privateOcrCreated", privateOcrCreated).put("privateOcrClosed", privateOcrClosed)
            .put("tensorCount", tensorCount).put("privateInferParityCalls", 0)
            .put("warmUpInternalNativeForwardCountMeasured", false)
    }

    private class Reference(val raw: JSONObject, currentRunId: String) {
        val runId = raw.getString("runId")
        val runtime: JSONObject
        val bitmap: JSONObject
        val lineCount: Int
        val lines: List<ReferenceLine>

        init {
            check(UUID.fromString(runId).toString() == runId && runId != currentRunId)
            check(raw.getInt("schemaVersion") == 1 && raw.getBoolean("diagnosticOnly"))
            check(raw.getString("scope") == "CURRENT_READER_CALL_ONLY")
            val collection = raw.getJSONObject("collection")
            for (key in listOf("collectionComplete", "nativeOwnerVerified", "directLlmTranslatorVerified")) {
                check(collection.getBoolean(key))
            }
            check(collection.getBoolean("collectorIdentityVerified") && !collection.getBoolean("truncated"))
            check(collection.getLong("callCount") == 1L)
            lineCount = collection.getInt("lineCount")
            check(lineCount == 42 && collection.getInt("recordedLines") == lineCount)
            for (key in listOf("droppedLines", "droppedEvents", "recordingFailureCount")) {
                check(collection.getLong(key) == 0L)
            }
            check(!collection.getBoolean("fullPageTranslationComplete"))
            val borrowed = raw.getJSONArray("borrowedInputs")
            check(borrowed.length() == 1)
            bitmap = borrowed.getJSONObject(0)
            check(bitmap.getString("callKind") == "FRESH")
            val observation = raw.getJSONObject("runtimeObservation")
            check(observation.getString("availability") == "AVAILABLE")
            check(observation.getString("scope") == "CURRENT_REGISTERED_OWNER_AFTER_TERMINAL")
            runtime = observation.getJSONObject("snapshot").getJSONObject("ocr")
            check(runtime.getString("variant") == "BASE" && runtime.getInt("requestedThreads") == 1)
            val events = raw.getJSONArray("events").objects()
            check(events.size == 308 && events.size == collection.getInt("eventCount"))
            check(events.first().getString("type") == "CALL_START" && events.last().getString("type") == "CALL_END")
            check(events.all { it.getLong("callOrdinal") == 1L && it.isNull("errorClass") })
            val ends = events.filter { it.getString("type") == "LINE_END" }
            check(ends.map { it.getInt("lineIndex") }.sorted() == (0 until lineCount).toList())
            val pending = raw.getJSONObject("pendingGeometry")
            check(pending.getString("lineIndexScope") == "REGION_LOCAL")
            check(pending.getInt("pendingRegionCount") == 1 && pending.getInt("lineCount") == 2)
            val pendingRows = pending.getJSONArray("regions").objects().flatMap { region ->
                region.getJSONArray("lines").objects().map { line -> region.getLong("regionId") to line }
            }
            val matches = raw.getJSONArray("pendingLineMatches").objects()
            check(pendingRows.size == 2 && matches.size == 2)
            lines = pendingRows.map { (regionId, line) ->
                val quad = line.getJSONArray("quad").objects()
                check(quad.size == 4)
                val bits = quad.flatMap { listOf(it.getInt("xBits"), it.getInt("yBits")) }
                val score = line.getInt("scoreBits")
                val direction = when (line.getString("direction")) {
                    "HORIZONTAL" -> "h"
                    "VERTICAL" -> "v"
                    else -> error("SUPPORTED_STORED_DIRECTION_REQUIRED")
                }
                val end = ends.single {
                    it.getJSONObject("inputGeometry").getJSONArray("orderedQuadFloatBits").ints() == bits &&
                        it.getJSONObject("inputGeometry").getInt("detectorScoreBits") == score &&
                        it.getString("direction") == direction
                }
                val sourceIndex = end.getInt("lineIndex")
                val matched = matches.single {
                    it.getLong("regionId") == regionId &&
                        it.getInt("regionLineIndex") == line.getInt("regionLineIndex")
                }.getJSONArray("matches")
                check(matched.length() == 1 && matched.getJSONObject(0).getLong("callOrdinal") == 1L)
                check(matched.getJSONObject(0).getInt("callLineIndex") == sourceIndex)
                ReferenceLine(
                    sourceIndex,
                    bits,
                    score,
                    direction,
                    events.filter { it.getInt("lineIndex") == sourceIndex },
                )
            }
            check(lines.map { it.sourceIndex }.distinct().size == 2)
            check(lines.sumOf { it.events.count { event -> event.getString("type") == "INFER" } } == 4)
            check(lines.all { it.direction == "h" }) { "CURRENT_HORIZONTAL_PENDING_INPUT_REQUIRED" }
            val width = bitmap.getJSONObject("metadata").getInt("width")
            val height = bitmap.getJSONObject("metadata").getInt("height")
            boundedDimensions(width, height)
            check(lines.all { line -> line.fresh().quad.all { it.x <= width && it.y <= height } })
        }

        fun configuration(): OcrConfig {
            val json = runtime.getJSONObject("configuration")
            val config = OcrConfig(
                textHeight = json.getInt("textHeight"), minTextLength = json.getInt("minTextLength"),
                ignoreBubble = json.getInt("ignoreBubble"), minProb = Float.fromBits(json.getInt("minProbBits")),
                stripPad = json.getInt("stripPad"), concurrent = json.getBoolean("concurrent"),
                concurrency = json.getInt("concurrency"), useBicubic = json.getBoolean("useBicubic"),
                ocrUnsharp = json.getBoolean("ocrUnsharp"), ncnnFp16Storage = json.getBoolean("ncnnFp16Storage"),
                ncnnFp16Arith = json.getBoolean("ncnnFp16Arith"), ncnnMixed = json.getBoolean("ncnnMixed"),
                horizontalContextPolicy = HorizontalOcrContextPolicy.valueOf(
                    json.getString("horizontalContextPolicy"),
                ),
                horizontalCropPolicy = HorizontalOcrCropPolicy.valueOf(json.getString("horizontalCropPolicy")),
            )
            check(config == OcrConfig(concurrency = 1)) { "CURRENT_RECORDED_CONFIG_REQUIRED" }
            sameJson(json, configurationJson(config))
            return config
        }

        fun verifyBaseline(snapshot: OcrSelectionDiagnostics.Snapshot, fresh: List<TextLine>, kept: Set<TextLine>) {
            check(snapshot.callCount == 1L && snapshot.lineCount == 2L && snapshot.recordedLines == 2L)
            check(!snapshot.truncated && snapshot.droppedLines == 0L && snapshot.droppedEvents == 0L)
            check(snapshot.recordingFailureCount == 0L && snapshot.events.size == 28)
            check(snapshot.events.count { it.type.name == "INFER" } == 4)
            check(snapshot.events.first().type.name == "CALL_START")
            check(snapshot.events.last().type.name == "CALL_END")
            check(snapshot.events.all { it.callOrdinal == 1L && it.errorClass == null })
            for ((localIndex, reference) in lines.withIndex()) {
                val observed = snapshot.events.filter { it.lineIndex == localIndex }.map(::eventJson)
                val expected = reference.events.map { JSONObject(it.toString()).put("lineIndex", localIndex) }
                check(observed.size == expected.size)
                observed.indices.forEach { sameJson(expected[it], observed[it]) }
                val end = reference.events.single { it.getString("type") == "LINE_END" }
                check(fresh[localIndex].text == end.getString("text"))
                check(fresh[localIndex].direction == reference.direction)
                check((fresh[localIndex] in kept) == end.getBoolean("intentionallyKept"))
                check(geometryBits(fresh[localIndex].quad) == reference.bits)
                check(fresh[localIndex].score.toRawBits() == reference.scoreBits)
            }
        }
    }

    private data class ReferenceLine(
        val sourceIndex: Int,
        val bits: List<Int>,
        val scoreBits: Int,
        val direction: String,
        val events: List<JSONObject>,
    ) {
        fun fresh(): TextLine {
            check(bits.size == 8)
            val quad = (0 until 4).map { Pt(Float.fromBits(bits[it * 2]), Float.fromBits(bits[it * 2 + 1])) }
            check(quad.all { it.x.isFinite() && it.y.isFinite() && it.x >= 0f && it.y >= 0f })
            check(geometryBits(quad) == bits && Float.fromBits(scoreBits).isFinite())
            return TextLine(quad, Float.fromBits(scoreBits)).also { check(it.text.isBlank()) }
        }
    }

    private data class FrozenInput(
        val localLineIndex: Int,
        val attemptIndex: Int,
        val tensor: OcrDiagnosticTensor,
        val expectedSha: String,
        val margin: Int,
    ) {
        fun json(index: Int) = JSONObject().put("tensorIndex", index).put("sourceReplayLineIndex", localLineIndex)
            .put("attemptIndex", attemptIndex).put("width", tensor.width).put("height", tensor.height)
            .put("actualMargin", margin).put("sha256", expectedSha)
            .put("role", "PRIMARY").put("nominalReconstructionVerifiedAgainstActualPublicInput", true)
    }

    /** Reconstructs nominal preprocessing; exact actual-public CHW gates are mandatory before use. */
    private class Reconstruction(private val ocr: Ocr) {
        private val methods = Ocr::class.java.declaredMethods.associateBy { it.name }

        @Suppress("UNCHECKED_CAST")
        fun ownedCrop(page: Bitmap, line: ReferenceLine, attempt: Int): Bitmap {
            val start = line.events.single {
                it.getInt("attemptIndex") == attempt && it.getString("type") == "ATTEMPT_START"
            }
            val crop = line.events.single {
                it.getInt("attemptIndex") == attempt && it.getString("type") == "CROP"
            }
            val quad = line.fresh().quad
            check(quad.all { it.x <= page.width && it.y <= page.height })
            val expanded = call(
                method("expandQuad"),
                ocr,
                quad,
                start.getInt("stripPad"),
                page.width,
                page.height,
            ) as List<Pt>
            val sorted = call(method("sortPnts"), ocr, expanded) as Pair<List<Pt>, Boolean>
            check(!sorted.second && crop.getString("direction") == "h")
            val bits = FloatArray(8) { index ->
                if (index % 2 == 0) sorted.first[index / 2].x else sorted.first[index / 2].y
            }
            try {
                check(diagnosticFloatSha(bits) == crop.getString("quadSha256"))
            } finally {
                bits.fill(0f)
            }
            val owned = checkNotNull(
                call(
                    method("transformedRegion"),
                    ocr,
                    page,
                    sorted.first,
                    false,
                    48,
                    start.getBoolean("bicubic"),
                ) as Bitmap?,
            )
            try {
                check(owned.width == crop.getInt("stripWidth") && owned.height == crop.getInt("stripHeight"))
                return owned
            } catch (error: Throwable) {
                owned.recycle()
                throw error
            }
        }

        fun verifyOwnedCrop(strip: Bitmap, infer: JSONObject): JSONObject {
            val before = bitmapEvidence(strip)
            val margin = infer.getInt("actualMargin")
            val chw = checkNotNull(call(method("stripToChwWithMargin"), ocr, strip, margin))
            val data = chwField(chw, "chw") as FloatArray
            try {
                val width = chwField(chw, "w") as Int
                val height = chwField(chw, "h") as Int
                check(width == infer.getInt("inputWidth") && height == infer.getInt("inputHeight"))
                check(diagnosticFloatSha(data) == infer.getString("chwSha256"))
                sameJson(before, bitmapEvidence(strip))
                return JSONObject().put("bitmap", before).put("width", width).put("height", height)
                    .put("actualMargin", margin).put("chwSha256", infer.getString("chwSha256"))
                    .put("primaryActualInputExact", true).put("cropVerifiedAgainstCurrentSourceEvent", true)
                    .put("temporaryChwCleared", true).put("axisAlignedSourceBboxUsed", false)
            } finally {
                data.fill(0f)
            }
        }

        @Suppress("UNCHECKED_CAST")
        fun input(page: Bitmap, line: ReferenceLine, localIndex: Int, infer: JSONObject): FrozenInput {
            check(infer.getString("role") == "PRIMARY") { "CURRENT_PRIMARY_INPUT_REQUIRED" }
            val attempt = infer.getInt("attemptIndex")
            val start = line.events.single {
                it.getInt("attemptIndex") == attempt && it.getString("type") == "ATTEMPT_START"
            }
            val crop = line.events.single { it.getInt("attemptIndex") == attempt && it.getString("type") == "CROP" }
            val quad = line.fresh().quad
            check(quad.all { it.x <= page.width && it.y <= page.height })
            val expanded = call(
                method("expandQuad"),
                ocr,
                quad,
                start.getInt("stripPad"),
                page.width,
                page.height,
            ) as List<Pt>
            val sorted = call(method("sortPnts"), ocr, expanded) as Pair<List<Pt>, Boolean>
            check(!sorted.second && crop.getString("direction") == "h")
            val orderedBits = FloatArray(8) { index ->
                if (index % 2 == 0) sorted.first[index / 2].x else sorted.first[index / 2].y
            }
            try {
                check(diagnosticFloatSha(orderedBits) == crop.getString("quadSha256"))
            } finally {
                orderedBits.fill(0f)
            }
            val strip = checkNotNull(
                call(
                    method("transformedRegion"),
                    ocr,
                    page,
                    sorted.first,
                    false,
                    48,
                    start.getBoolean("bicubic"),
                ) as Bitmap?,
            )
            var values: FloatArray? = null
            var transferred = false
            try {
                check(strip.width == crop.getInt("stripWidth") && strip.height == crop.getInt("stripHeight"))
                val margin = infer.getInt("actualMargin")
                val chw = checkNotNull(call(method("stripToChwWithMargin"), ocr, strip, margin))
                val width = chwField(chw, "w") as Int
                val height = chwField(chw, "h") as Int
                val data = chwField(chw, "chw") as FloatArray
                values = data
                val hash = infer.getString("chwSha256")
                check(width == infer.getInt("inputWidth") && height == infer.getInt("inputHeight"))
                check(data.size == width * height * 3 && diagnosticFloatSha(data) == hash)
                return FrozenInput(
                    localIndex,
                    attempt,
                    OcrDiagnosticTensor(data, width, height, null),
                    hash,
                    margin,
                ).also {
                    transferred = true
                }
            } finally {
                strip.recycle()
                if (!transferred) values?.fill(0f)
            }
        }
        private fun method(name: String) = checkNotNull(methods[name]).apply { isAccessible = true }
        private fun chwField(value: Any, name: String) = value.javaClass.getDeclaredField(name)
            .apply { isAccessible = true }.get(value)
        private fun call(method: Method, owner: Any, vararg args: Any?): Any? = try {
            method.invoke(owner, *args)
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }
    }

    private data class Pin(val name: String, val bytes: Long, val sha256: String) {
        fun json() = JSONObject().put("name", name).put("bytes", bytes).put("sha256", sha256)
    }

    private class InputSet(context: Context, runId: String, pins: List<Pin>) {
        private val cache = context.cacheDir.canonicalFile
        private val cacheIdentity = Os.lstat(cache.path)
        private val directory = File(cache, "reader-ocr-replay-inputs-$runId")
        private val directoryIdentity = directoryStat(directory)
        private val files = pins.associate { pin ->
            val file = File(directory, pin.name)
            pin.name to PinnedFile(file, pin, regularStat(file, pin.bytes))
        }
        private fun boundary() {
            check(cache.isDirectory && cache.canonicalFile == cache && cacheIdentity.st_uid == Process.myUid())
            check(sameIdentity(cacheIdentity, Os.lstat(cache.path)))
            check(directory.parentFile == cache && directory.canonicalFile == directory.absoluteFile)
            check(sameIdentity(directoryIdentity, directoryStat(directory)))
            check(checkNotNull(directory.list()).toSet() == setOf("trace.json", "page.avif"))
            check(files.values.all { it.identity.st_dev == directoryIdentity.st_dev })
        }
        fun read(name: String): ByteArray {
            boundary()
            val bytes = checkNotNull(files[name]).read()
            try {
                boundary()
                return bytes
            } catch (error: Throwable) {
                bytes.fill(0)
                throw error
            }
        }
        fun verify(): JSONObject {
            boundary()
            val rows = JSONArray()
            for ((_, file) in files.toSortedMap()) {
                file.read().fill(0)
                rows.put(file.json())
            }
            boundary()
            return JSONObject().put("inputDirectoryName", directory.name)
                .put("inputDirectory", identityJson(directoryIdentity)).put("inputFiles", rows)
        }
    }

    private data class PinnedFile(val file: File, val pin: Pin, val identity: StructStat) {
        fun read(): ByteArray {
            check(file.canonicalFile == file.absoluteFile && sameIdentity(identity, regularStat(file, pin.bytes)))
            val bytes = ByteArray(pin.bytes.toInt())
            val eof = ByteArray(1)
            val fd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
            var complete = false
            try {
                check(sameIdentity(identity, Os.fstat(fd)))
                var offset = 0
                while (offset < bytes.size) {
                    val count = Os.read(fd, bytes, offset, minOf(bytes.size - offset, IO_BYTES))
                    check(count > 0)
                    offset += count
                }
                check(Os.read(fd, eof, 0, 1) == 0 && sha(bytes) == pin.sha256)
                check(sameIdentity(identity, Os.fstat(fd)) && sameIdentity(identity, regularStat(file, pin.bytes)))
                complete = true
                return bytes
            } finally {
                eof.fill(0)
                try {
                    Os.close(fd)
                } catch (error: Throwable) {
                    bytes.fill(0)
                    throw error
                } finally {
                    if (!complete) bytes.fill(0)
                }
            }
        }
        fun json() = identityJson(identity).put("name", file.name).put("bytes", pin.bytes)
            .put("nlink", identity.st_nlink).put("sha256", pin.sha256)
    }

    private data class OutputFact(val name: String, val bytes: Int, val sha256: String)

    companion object {
        private const val CAPTURED_QUAD_SCOPE = "CAPTURED_FRESH_FETCH_QUAD_RECOGNIZER_COMPARISON_ONLY"
        private const val CAPTURED_ROW_SCOPE = "CAPTURED_FRESH_FETCH_PIXEL_ROW_COMPONENT_RECOGNIZER_COMPARISON_ONLY"
        private const val CAPTURED_CROP_SCOPE = "CAPTURED_FRESH_FETCH_CROP_PIXELS_ONLY"
        private const val CAPTURED_MANIFEST_CAP = 64L * 1024
        private val CAPTURED_FILES = linkedMapOf(
            "analysis.argb32le" to 32L * 1024 * 1024,
            "analysis.meta.json" to 128L * 1024,
            "geometry.json" to 1024L * 1024,
            "trace.json" to 512L * 1024,
        )
        private val CAPTURED_QUAD_CLEANUP = listOf(
            "privateOcrClosed", "paddleProbeClosed", "ownedBitmapsRecycled", "temporaryArraysCleared",
            "paddleModelAssetsRemoved", "modelsUnchanged", "inputAssetsUnchanged",
            "originalRasterAndGeometryPreserved", "sharedIdleAfter",
        )
        private fun capturedQuadFlags(value: JSONObject): JSONObject {
            value.put("scope", CAPTURED_QUAD_SCOPE).put("diagnosticOnly", true)
                .put("backendAndPreprocessingComparedTogether", true).put("hostRawPreferenceProtectionRequired", true)
            for (key in listOf(
                "actualReaderInputIdentityProven", "historicalReaderPixelIdentityProven",
                "loadedHistoricalModelIdentityProven", "loadedCurrentModelFileIdentityProven",
                "actualReaderUiExecuted", "functionalTranslationPassed", "productionCandidateEvaluated",
                "promotionEligible", "qualityImprovementProven", "qualityPromotion", "speedBenchmark",
                "networkRequestedByTest", "rawTextNormalizationRequested", "expectedTextPassedToModel",
                "oracleCoordinatesUsed", "rowSplittingRequested", "sourceInversionReplayParityClaimed",
                "runtimeOnlyCausalityProven", "rawPreferencesComparedByTest", "jniHardKillImplemented",
                "rawHistoricalInferenceTextCompared",
            )) {
                value.put(key, false)
            }
            for (key in listOf(
                "settingsWritesRequestedByTest",
                "databaseCallsByTest",
                "detectorCallsByTest",
                "llmCallsByTest",
                "originalReaderInputsReadByTest",
            )) {
                value.put(key, 0)
            }
            return value.put("freshFetchCaptureInputsReadByTest", 1)
        }
        private fun capturedRecognitionFlags(value: JSONObject, rowComponents: Boolean): JSONObject {
            capturedQuadFlags(value)
            if (rowComponents) {
                value.put("scope", CAPTURED_ROW_SCOPE).put("rowSplittingRequested", true)
                    .put("pixelDerivedPlannerEvaluated", true).put("allGroupsRequired", true)
                    .put("fullContentQuality", "NOT_ASSESSED_NO_INDEPENDENT_CAPTION_TRANSCRIPTION")
                    .put("parentCompletionEvaluated", false).put("parentTextWritten", false)
                    .put("childNonBlankIsParentCompletion", false)
            }
            return value
        }

        private fun capturedCropFlags(value: JSONObject): JSONObject = capturedQuadFlags(value)
            .put("scope", CAPTURED_CROP_SCOPE).put("backendAndPreprocessingComparedTogether", false)
            .put("ocrModelForwardRequested", false).put("modelFree", false)
            .put("nativeRuntimeInitializationMayExecuteInternalPrimitives", true)
            .put("allNativeForwardCallsMeasured", false)
            .put("freshActualOcrInputObserved", false).put("normalWarpEqualityWith199NotYetHostVerified", true)
            .put("cropAlphaMetadataModified", false).put("hostRawPreferenceProtectionRequired", true)
            .put("nativeAndHelperInternalAllocationsCounted", false)
            .put(
                "controllerResourceCounterScope",
                "Returned input asset payloads, page/crop bitmap owners, export IntArray and raw ARGB ByteArray; " +
                    "JSON/Base64 strings, report serialization and helper internal buffers excluded",
            )

        internal fun writeRowComponentGeometryReport(context: Context, runId: String, report: JSONObject): JSONObject {
            check(context.packageName == "app.yomitori.yakuyomi.audit")
            check(UUID_PATTERN.matches(runId) && UUID.fromString(runId).toString() == runId)
            val bytes = report.toString().toByteArray(Charsets.UTF_8)
            try {
                check(bytes.size in 1..MAX_OUTPUT_BYTES)
                val output = writeExclusive(context, runId, bytes, "row-component-geometry")
                return JSONObject().put("relativeCacheFile", output.name).put("bytes", output.bytes)
                    .put("sha256", output.sha256).put("privateMode0600", true)
            } finally {
                bytes.fill(0)
            }
        }
        private fun capturedAssetBytes(
            assets: AssetManager,
            path: String,
            cap: Long,
            pin: JSONObject? = null,
        ): ByteArray {
            val size = pin?.let {
                check(it.get("bytes") is Int || it.get("bytes") is Long)
                check(it.getLong("bytes") in 1..cap && SHA_PATTERN.matches(it.getString("sha256")))
                it.getLong("bytes").toInt()
            }
            val buffer = ByteArray(size ?: cap.toInt())
            var transferred = false
            try {
                var count = 0
                assets.open(path).use { input ->
                    while (count < buffer.size) {
                        val read = input.read(buffer, count, minOf(IO_BYTES, buffer.size - count))
                        if (read < 0) break
                        check(read > 0)
                        count += read
                    }
                    check(input.read() == -1) { "BOUNDED_CAPTURE_ASSET_REQUIRED" }
                }
                check(count > 0 && (size == null || count == size))
                if (pin != null) check(sha(buffer) == pin.getString("sha256"))
                if (size != null) return buffer.also { transferred = true }
                return buffer.copyOf(count)
            } finally {
                if (!transferred) buffer.fill(0)
            }
        }
        private fun capturedAssetPin(assets: AssetManager, path: String, cap: Long): JSONObject {
            val buffer = ByteArray(IO_BYTES)
            val digest = MessageDigest.getInstance("SHA-256")
            var count = 0L
            try {
                assets.open(path).use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        check(read > 0 && count + read <= cap)
                        digest.update(buffer, 0, read)
                        count += read
                    }
                }
                check(count > 0)
                return JSONObject().put("bytes", count).put("sha256", hex(digest.digest()))
            } finally {
                buffer.fill(0)
            }
        }
        private const val MAX_TRACE_INPUT_BYTES = 512L * 1024
        private const val MAX_IMAGE_INPUT_BYTES = 8L * 1024 * 1024
        private const val MAX_OUTPUT_BYTES = 4 * 1024 * 1024
        private const val OWNER_FILE = 0x180
        private const val OWNER_DIRECTORY = 0x1C0
        private const val PERMISSION_BITS = 0xFFF
        private const val DIRECTORY_SGID = 0x400
        private const val IO_BYTES = 65536
        private val UUID_PATTERN = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
        private val SHA_PATTERN = Regex("[a-f0-9]{64}")
        private val CLEANUP_KEYS = listOf(
            "privateOcrClosed",
            "bitmapRecycled",
            "temporaryArraysCleared",
            "modelsUnchanged",
            "inputManifestUnchanged",
            "sharedIdleAfter",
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
        private val CONFIG_KEYS = listOf(
            "textHeight", "minTextLength", "ignoreBubble", "minProbBits", "stripPad", "concurrent", "concurrency",
            "useBicubic", "ocrUnsharp", "ncnnFp16Storage", "ncnnFp16Arith", "ncnnMixed",
            "horizontalContextPolicy", "horizontalCropPolicy",
        )
        private val NET_KEYS = listOf(
            "numThreads", "openmpBlocktime", "lightmode", "useWinogradConvolution", "useWinograd23Convolution",
            "useWinograd43Convolution", "useWinograd63Convolution", "useSgemmConvolution", "usePackingLayout",
            "useFp16Packed", "useFp16Storage", "useFp16Arithmetic", "useBf16Storage", "useBf16Packed",
            "useInt8Inference", "useInt8Packed", "useInt8Storage", "useInt8Arithmetic", "useLocalPoolAllocator",
            "useMappedModelLoading", "useA53A55OptimizedKernel", "useVulkanCompute",
        )
        private fun argumentPin(args: Bundle, key: String, name: String, cap: Long): Pin {
            val bytes = checkNotNull(args.getString(key + "Bytes")).toLong()
            val hash = checkNotNull(args.getString(key + "Sha256"))
            check(bytes in 1..cap && SHA_PATTERN.matches(hash))
            return Pin(name, bytes, hash)
        }
        private fun project(value: Any, keys: List<String>): JSONObject = JSONObject().also { json ->
            for (key in keys) {
                val getter = "get" + key.replaceFirstChar { it.uppercaseChar() }
                val method = value.javaClass.methods.single { it.name == getter && it.parameterCount == 0 }
                val item = method.invoke(value)
                json.put(key, if (item is Enum<*>) item.name else item ?: JSONObject.NULL)
            }
        }
        private fun configurationJson(config: OcrConfig) = project(config.configurationDiagnostics(), CONFIG_KEYS)
        private fun runtimeJson(snapshot: OcrRuntimeSnapshot): JSONObject = JSONObject()
            .put("configuration", project(snapshot.configuration, CONFIG_KEYS))
            .put("variant", snapshot.variant.name)
            .put("requestedThreads", snapshot.requestedThreads)
            .put(
                "alphabet",
                JSONObject().put("state", snapshot.alphabet.state.name)
                    .put("entryCount", snapshot.alphabet.entryCount)
                    .put("utf8Bytes", snapshot.alphabet.utf8Bytes ?: JSONObject.NULL)
                    .put("sha256", snapshot.alphabet.sha256 ?: JSONObject.NULL),
            )
            .put(
                "net",
                JSONObject().put("state", snapshot.net.state.name)
                    .put("options", snapshot.net.options?.let { project(it, NET_KEYS) } ?: JSONObject.NULL),
            )
        private fun snapshotJson(snapshot: OcrSelectionDiagnostics.Snapshot) = JSONObject()
            .put("callCount", snapshot.callCount).put("lineCount", snapshot.lineCount)
            .put("recordedLines", snapshot.recordedLines).put("droppedLines", snapshot.droppedLines)
            .put("droppedEvents", snapshot.droppedEvents)
            .put("recordingFailureCount", snapshot.recordingFailureCount)
            .put("truncated", snapshot.truncated).put("eventCount", snapshot.events.size)
        private fun eventJson(event: OcrSelectionDiagnostics.Event): JSONObject = JSONObject()
            .put("callOrdinal", event.callOrdinal).put("lineIndex", event.lineIndex)
            .put("attemptIndex", event.attemptIndex)
            .put("type", event.type.name).put("role", event.role?.name ?: JSONObject.NULL)
            .put("reason", event.reason ?: JSONObject.NULL).put("stripPad", event.stripPad ?: JSONObject.NULL)
            .put("bicubic", event.bicubic ?: JSONObject.NULL).put("direction", event.direction ?: JSONObject.NULL)
            .put("stripWidth", event.stripWidth ?: JSONObject.NULL)
            .put("stripHeight", event.stripHeight ?: JSONObject.NULL)
            .put("requestedMargin", event.requestedMargin ?: JSONObject.NULL)
            .put("actualMargin", event.actualMargin ?: JSONObject.NULL)
            .put("selectedMargin", event.selectedMargin ?: JSONObject.NULL)
            .put("stemEvaluation", event.stemEvaluation?.name ?: JSONObject.NULL)
            .put("text", event.text ?: JSONObject.NULL)
            .put("probabilityBits", event.probabilityBits ?: JSONObject.NULL)
            .put("inputWidth", event.inputWidth ?: JSONObject.NULL)
            .put("inputHeight", event.inputHeight ?: JSONObject.NULL)
            .put("chwSha256", event.chwSha256 ?: JSONObject.NULL)
            .put("quadSha256", event.quadSha256 ?: JSONObject.NULL)
            .put("bodyMode", event.bodyMode ?: JSONObject.NULL).put("bodyEnd", event.bodyEnd ?: JSONObject.NULL)
            .put("originalText", event.originalText ?: JSONObject.NULL)
            .put("bodyText", event.bodyText ?: JSONObject.NULL)
            .put("correctedText", event.correctedText ?: JSONObject.NULL)
            .put("accepted", event.accepted ?: JSONObject.NULL)
            .put("intentionallyKept", event.intentionallyKept ?: JSONObject.NULL)
            .put("nativeCallsStarted", event.nativeCallsStarted ?: JSONObject.NULL)
            .put("nativeCallsCompleted", event.nativeCallsCompleted ?: JSONObject.NULL)
            .put("errorClass", event.errorClass ?: JSONObject.NULL)
            .put(
                "inputGeometry",
                event.inputGeometry?.let {
                    JSONObject().put("orderedQuadFloatBits", JSONArray(it.orderedQuadFloatBits))
                        .put("detectorScoreBits", it.detectorScoreBits)
                } ?: JSONObject.NULL,
            )
        private fun geometryBits(quad: List<Pt>) = quad.flatMap { listOf(it.x.toRawBits(), it.y.toRawBits()) }
        private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
        private fun JSONArray.ints() = (0 until length()).map { getInt(it) }
        private fun canonical(value: Any?): String = when (value) {
            null, JSONObject.NULL -> "null"
            is JSONObject -> value.keys().asSequence().toList().sorted().joinToString(
                prefix = "{",
                postfix = "}",
                separator = ",",
            ) { JSONObject.quote(it) + ":" + canonical(value.get(it)) }
            is JSONArray -> (0 until value.length()).joinToString(prefix = "[", postfix = "]", separator = ",") {
                canonical(value.get(it))
            }
            is String -> JSONObject.quote(value)
            is Number, is Boolean -> value.toString()
            else -> error("UNSUPPORTED_DIAGNOSTIC_JSON_VALUE")
        }
        private fun sameJson(expected: JSONObject, actual: JSONObject) {
            check(canonical(expected) == canonical(actual)) { "EXACT_DIAGNOSTIC_VALUE_MISMATCH" }
        }
        private fun modelDirectory(context: Context): File {
            val files = context.filesDir.canonicalFile
            val data = File(context.applicationInfo.dataDir).canonicalFile
            check(files.isDirectory && files.name == "files" && files.parentFile == data)
            return File(files, "models").also {
                check(it.isDirectory && it.canonicalFile == it.absoluteFile && it.parentFile == files)
            }
        }
        private fun fingerprintModels(directory: File): JSONObject = JSONObject().put(
            "files",
            JSONArray(
                MODEL_NAMES.map { name ->
                    val file = File(directory, name)
                    check(file.parentFile == directory && file.canonicalFile == file.absoluteFile)
                    val stat = Os.lstat(file.path)
                    check(OsConstants.S_ISREG(stat.st_mode) && stat.st_uid == Process.myUid() && stat.st_nlink == 1L)
                    check(stat.st_size in 1..1024L * 1024 * 1024)
                    val digest = MessageDigest.getInstance("SHA-256")
                    file.inputStream().use { input ->
                        val buffer = ByteArray(IO_BYTES)
                        try {
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                check(count > 0)
                                digest.update(buffer, 0, count)
                            }
                        } finally {
                            buffer.fill(0)
                        }
                    }
                    val after = Os.lstat(file.path)
                    check(sameIdentity(stat, after) && stat.st_size == after.st_size && after.st_nlink == 1L)
                    identityJson(stat).put("name", name).put("bytes", stat.st_size).put("sha256", hex(digest.digest()))
                },
            ),
        )
        private fun boundedDimensions(width: Int, height: Int) {
            check(width in 1..8192 && height in 1..8192 && width.toLong() * height <= 16_000_000L)
        }
        private fun metadata(bitmap: Bitmap): JSONObject {
            check(!bitmap.isRecycled && bitmap.config != Bitmap.Config.HARDWARE)
            boundedDimensions(bitmap.width, bitmap.height)
            val space = bitmap.colorSpace
            return JSONObject().put("width", bitmap.width).put("height", bitmap.height)
                .put("config", bitmap.config?.name ?: JSONObject.NULL).put("density", bitmap.density)
                .put("hasAlpha", bitmap.hasAlpha()).put("premultiplied", bitmap.isPremultiplied)
                .put("colorSpaceName", space?.name ?: JSONObject.NULL)
                .put("colorSpaceId", space?.id ?: JSONObject.NULL)
                .put("colorSpaceModel", space?.model?.name ?: JSONObject.NULL)
                .put("colorSpaceIsSrgb", space?.isSrgb ?: JSONObject.NULL)
                .put("colorSpaceIsWideGamut", space?.isWideGamut ?: JSONObject.NULL)
        }
        private fun bitmapEvidence(bitmap: Bitmap): JSONObject {
            val before = metadata(bitmap)
            val pixels = pixelSha(bitmap, false)
            val result = AnalysisRgb.acquire(bitmap).use { analysis ->
                JSONObject().put("metadata", before).put("logicalArgb32LeSha256", pixels)
                    .put("whiteAnalysisMetadata", metadata(analysis.bitmap))
                    .put("whiteAnalysisRgb8Sha256", pixelSha(analysis.bitmap, true))
            }
            sameJson(before, metadata(bitmap))
            check(pixelSha(bitmap, false) == pixels)
            return result
        }
        private fun pixelSha(bitmap: Bitmap, rgb: Boolean): String {
            val row = IntArray(bitmap.width)
            val encoded = ByteArray(bitmap.width * if (rgb) 3 else 4)
            val digest = MessageDigest.getInstance("SHA-256")
            try {
                for (y in 0 until bitmap.height) {
                    bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
                    for (index in row.indices) {
                        val pixel = row[index]
                        val offset = index * if (rgb) 3 else 4
                        if (rgb) {
                            check(pixel ushr 24 == 255)
                            encoded[offset] = (pixel ushr 16).toByte()
                            encoded[offset + 1] = (pixel ushr 8).toByte()
                            encoded[offset + 2] = pixel.toByte()
                        } else {
                            encoded[offset] = pixel.toByte()
                            encoded[offset + 1] = (pixel ushr 8).toByte()
                            encoded[offset + 2] = (pixel ushr 16).toByte()
                            encoded[offset + 3] = (pixel ushr 24).toByte()
                        }
                    }
                    digest.update(encoded)
                }
                return hex(digest.digest())
            } finally {
                row.fill(0)
                encoded.fill(0)
            }
        }
        private fun handle(ocr: Ocr) = Ocr::class.java.getDeclaredField("ncnnHandle")
            .apply { isAccessible = true }.getLong(ocr)
        private fun directoryStat(file: File): StructStat {
            check(file.canonicalFile == file.absoluteFile)
            return Os.lstat(file.path).also {
                check(OsConstants.S_ISDIR(it.st_mode) && it.st_uid == Process.myUid())
                val mode = it.st_mode and PERMISSION_BITS
                check(mode == OWNER_DIRECTORY || mode == (OWNER_DIRECTORY or DIRECTORY_SGID))
            }
        }
        private fun regularStat(file: File, size: Long): StructStat {
            check(file.canonicalFile == file.absoluteFile)
            return Os.lstat(file.path).also {
                check(OsConstants.S_ISREG(it.st_mode) && it.st_uid == Process.myUid() && it.st_nlink == 1L)
                check(it.st_size == size && (it.st_mode and PERMISSION_BITS) == OWNER_FILE)
            }
        }
        private fun sameIdentity(first: StructStat, second: StructStat): Boolean =
            first.st_dev == second.st_dev && first.st_ino == second.st_ino && first.st_uid == second.st_uid &&
                (first.st_mode and PERMISSION_BITS) == (second.st_mode and PERMISSION_BITS)
        private fun identityJson(stat: StructStat) = JSONObject().put("device", stat.st_dev)
            .put("inode", stat.st_ino).put("uid", stat.st_uid).put("mode", stat.st_mode and PERMISSION_BITS)
        private fun writeExclusive(
            context: Context,
            runId: String,
            bytes: ByteArray,
            prefix: String = "reader-ocr-replay",
        ): OutputFact {
            check(
                prefix in
                    setOf(
                        "reader-ocr-replay",
                        "reader-ocr-row-split",
                        "reader-ocr-row-neutral",
                        "reader-ocr-full-glyph-control",
                        "captured-quad-recognition",
                        "captured-row-recognition",
                        "captured-crop-pixels",
                        "row-component-geometry",
                    ),
            )
            val cache = context.cacheDir.canonicalFile
            val file = File(cache, "$prefix-$runId.json")
            check(file.parentFile == cache && file.canonicalFile == file.absoluteFile)
            check(!Files.exists(file.toPath(), NOFOLLOW_LINKS))
            val fd = Os.open(
                file.path,
                OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW,
                OWNER_FILE,
            )
            var failure: Throwable? = null
            try {
                val created = Os.fstat(fd)
                check(sameIdentity(created, regularStat(file, 0)))
                var offset = 0
                while (offset < bytes.size) {
                    val count = Os.write(fd, bytes, offset, minOf(IO_BYTES, bytes.size - offset))
                    check(count > 0)
                    offset += count
                }
                Os.fsync(fd)
                check(sameIdentity(created, Os.fstat(fd)))
                check(sameIdentity(created, regularStat(file, bytes.size.toLong())))
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                try {
                    Os.close(fd)
                } catch (error: Throwable) {
                    if (failure == null) {
                        throw error
                    } else if (failure !== error) {
                        failure.addSuppressed(error)
                    }
                }
            }
            val stat = regularStat(file, bytes.size.toLong())
            val pin = Pin(file.name, bytes.size.toLong(), sha(bytes))
            PinnedFile(file, pin, stat).read().fill(0)
            return OutputFact(file.name, bytes.size, pin.sha256)
        }
        private fun sha(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}
