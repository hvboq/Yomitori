package mihon.translation

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.AnalysisRgb
import li.joye.yakuyomi.engine.InternalEngineApi
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileDescriptor
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Private captured-crop comparison; raw nonblank output never means full content or parent completion. */
@OptIn(InternalEngineApi::class)
@RunWith(AndroidJUnit4::class)
class PaddleCapturedDetectorTest {
    @Test
    fun detectCapturedCropAndRecognizeEveryCandidate() {
        Executors.newSingleThreadExecutor { task -> Thread(task, "captured-paddle-detector") }
            .asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) { withTimeout(15 * 60 * 1000L) { collect() } }
            }
    }

    private suspend fun collect() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("capturedPaddleDetector") == "true") { "EXPLICIT_CAPTURED_DETECTOR_OPT_IN_REQUIRED" }
        check(args.getString("configureTranslation") != "true") { "PERSISTENT_CONFIGURATION_FORBIDDEN" }
        val runId = checkNotNull(args.getString("capturedPaddleDetectorRunId"))
        check(UUID_PATTERN.matches(runId) && UUID.fromString(runId).toString() == runId)
        val context = instrumentation.targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS) { "ARM64_AUDIT_REQUIRED" }
        val state = State()
        val report = flags(JSONObject()).put("schemaVersion", 1).put("runId", runId)
        val cleanup = JSONObject()
        var failure: Throwable? = null
        var output: JSONObject? = null
        var source: Bitmap? = null
        var input: Inputs? = null
        var detector: PaddleDetectorProbe? = null
        var recognizer: PaddleRecognizerProbe? = null
        var detected: PaddleDetectorProbe.Observation? = null
        var detectorAttempted = false
        var recognizerAttempted = false
        var detectorLease: DetectorLease? = null
        var recognizerLease: PaddleRecognitionQualityTest.CapturedProbeAssets? = null
        var collected = false
        val serializers = PaddleRecognitionQualityTest()
        fun counts(): JSONObject {
            detector?.statistics()?.let {
                state.detectorRunsStarted = it.sessionRunStarted
                state.detectorRunsCompleted = it.sessionRunCompleted
                state.detectorCloseAttempts = it.sessionCloseAttempts
                state.detectorCloseCompleted = it.sessionCloseCompleted
            }
            recognizer?.statistics()?.let {
                state.recognizerRunsStarted = it.sessionRunStarted
                state.recognizerRunsCompleted = it.sessionRunCompleted
                state.recognizerCloseAttempts = it.sessionCloseAttempts
                state.recognizerCloseCompleted = it.sessionCloseCompleted
            }
            return state.json()
        }
        fun progress(phase: String) = instrumentation.sendStatus(
            2,
            Bundle().apply {
                putString(
                    "capturedPaddleDetectorProgress",
                    JSONObject().put("schemaVersion", 1).put("runId", runId).put("scope", SCOPE)
                        .put("phase", phase).put("counts", counts()).toString(),
                )
            },
        )
        suspend fun recognize(bitmap: Bitmap): JSONObject {
            currentCoroutineContext().ensureActive()
            val before = bitmapEvidence(bitmap)
            state.recognizerPublicStarted++
            val observation = checkNotNull(recognizer).recognize(bitmap)
            state.recognizerPublicCompleted++
            same(before, bitmapEvidence(bitmap))
            return JSONObject().put("bitmap", before)
                .put("observation", serializers.observationJson(observation)).put("pixelsAndMetadataPreserved", true)
        }
        try {
            report.put("idleBefore", NativeDiagnosticIdleGuard.requireIdle(context))
            progress("CAPTURE_INPUTS")
            val loaded = Inputs.load(instrumentation.context.assets, state).also { input = it }
            report.put("inputManifest", loaded.manifest).put("inputPins", loaded.pins)
                .put("manifestPin", loaded.manifestPin)
            val original = loaded.bitmap(state).also { source = it }
            report.put("sourceBitmap", bitmapEvidence(original))
            same(loaded.metadata, report.getJSONObject("sourceBitmap"))
            currentCoroutineContext().ensureActive()
            progress("DETECT_MASK")
            val lease = DetectorLease(context, instrumentation.context.assets, runId).also { detectorLease = it }
            val file = lease.prepare()
            detectorAttempted = true
            val detectorOwner = PaddleDetectorProbe(file).also {
                detector = it
                state.detectorOwnersCreated++
            }
            state.detectorPublicStarted++
            val detection = detectorOwner.detect(original).also {
                detected = it
                state.maskArraysCreated++
            }
            state.detectorPublicCompleted++
            report.put("detector", detectorJson(detection)).put("mask", exportMask(detection, state))
            val regions = PaddleDetectorPostprocess.process(
                detection.probabilities,
                detection.outputShape[3].toInt(),
                detection.outputShape[2].toInt(),
                original.width,
                original.height,
            )
            val candidates = regions.candidates
            state.candidates = candidates.size
            report.put("postprocess", postprocessJson(regions))
                .put("candidates", JSONArray(candidates.map(::candidateJson)))
                .put("candidateStatus", if (candidates.isEmpty()) "NO_CANDIDATES" else "COLLECTED_WITHOUT_GROUND_TRUTH")
                .put("candidateRecognitionComplete", false)
            check(candidates.size <= 64) { "RECOGNIZER_CANDIDATE_BUDGET_NO_TRUNCATION" }
            report.put("candidateOverlaps", overlaps(candidates))
            currentCoroutineContext().ensureActive()
            progress("RECOGNIZER_BASELINE")
            val recLease = PaddleRecognitionQualityTest.createCapturedProbeAssets(
                context,
                instrumentation.context.assets,
                runId,
            ).also { recognizerLease = it }
            val prepared = recLease.prepare()
            recognizerAttempted = true
            val rec = PaddleRecognizerProbe(prepared.modelFile, prepared.dictionary).also {
                recognizer = it
                state.recognizerOwnersCreated++
            }
            state.recognizerWarmStarted++
            report.put("recognizerWarmUp", serializers.observationJson(rec.warmUp()))
            state.recognizerWarmCompleted++
            val baseline = copyTile(original, Bounds(0, 0, original.width, original.height), false, state)
            val baselineResult = JSONObject().also { report.put("wholeCropBaseline", it) }
            var inverseBaseline: Bitmap? = null
            try {
                baselineResult.put("normal", recognize(baseline))
                val inverse = copyTile(baseline, Bounds(0, 0, baseline.width, baseline.height), true, state)
                    .also { inverseBaseline = it }
                baselineResult.put("inverse", recognize(inverse))
                same(baselineResult.getJSONObject("normal").getJSONObject("bitmap"), bitmapEvidence(baseline))
            } finally {
                inverseBaseline?.recycle()
                baseline.recycle()
            }
            val rows = JSONArray()
            report.put("candidateRecognitions", rows)
            for ((index, candidate) in candidates.withIndex()) {
                val row = JSONObject().put("candidateIndex", index).put("variants", JSONArray())
                rows.put(row)
                val variants = listOf(
                    "CORE" to bounds(candidate.sourceCore),
                    "EXPANDED" to bounds(candidate.sourceExpanded),
                )
                for ((label, bounds) in variants) {
                    val variant = JSONObject().put("label", label).put("sourceBounds", bounds.json())
                    row.getJSONArray("variants").put(variant)
                    progress("BOX_${index}_${label}_NORMAL")
                    val normal = copyTile(original, bounds, false, state)
                    var ownedInverse: Bitmap? = null
                    try {
                        val normalResult = recognize(normal)
                        variant.put("normal", normalResult)
                        progress("BOX_${index}_${label}_INVERSE")
                        val inverse = copyTile(normal, Bounds(0, 0, normal.width, normal.height), true, state)
                            .also { ownedInverse = it }
                        variant.put("inverse", recognize(inverse))
                        same(normalResult.getJSONObject("bitmap"), bitmapEvidence(normal))
                    } finally {
                        ownedInverse?.recycle()
                        normal.recycle()
                    }
                }
                state.candidatesCompleted++
            }
            check(state.recognizerPublicCompleted == 2 + 4 * candidates.size)
            check(state.candidatesCompleted == candidates.size)
            check(rec.statistics().warmUpCalls == 1 && rec.statistics().recognizeCalls == 2 + 4 * candidates.size)
            check(
                rec.statistics().sessionRunStarted == 3 + 4 * candidates.size &&
                    rec.statistics().sessionRunCompleted == 3 + 4 * candidates.size,
            )
            check(detectorOwner.statistics().detectStarted == 1 && detectorOwner.statistics().detectCompleted == 1)
            check(
                detectorOwner.statistics().sessionRunStarted == 1 &&
                    detectorOwner.statistics().sessionRunCompleted == 1,
            )
            report.put("candidateRecognitionComplete", candidates.isNotEmpty())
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
            clean("sourcePreserved") { source?.let { same(checkNotNull(input).metadata, bitmapEvidence(it)) } }
            clean("detectorClosed") {
                check(detector != null || !detectorAttempted) { "FAILED_DETECTOR_CONSTRUCTOR_CLOSE_NOT_PROVEN" }
                detector?.let {
                    report.put("detectorBeforeClose", detectorStatistics(it.statistics()))
                    try {
                        it.close()
                    } finally {
                        report.put("detectorAfterClose", detectorStatistics(it.statistics()))
                    }
                    check(it.statistics().closed && it.statistics().sessionCloseCompleted == 1)
                    state.detectorOwnersClosed++
                }
            }
            clean("recognizerClosed") {
                check(recognizer != null || !recognizerAttempted) { "FAILED_RECOGNIZER_CONSTRUCTOR_CLOSE_NOT_PROVEN" }
                recognizer?.let {
                    report.put("recognizerBeforeClose", serializers.statisticsJson(it.statistics()))
                    try {
                        it.close()
                    } finally {
                        report.put("recognizerAfterClose", serializers.statisticsJson(it.statistics()))
                    }
                    check(it.closed && it.statistics().sessionCloseCompleted == 1)
                    state.recognizerOwnersClosed++
                }
            }
            clean("stagedModelsRemovedAfterBothClosed") {
                val closed = cleanup.optBoolean("detectorClosed") && cleanup.optBoolean("recognizerClosed")
                var leaseFailure: Throwable? = null
                try {
                    detectorLease?.cleanup(closed)
                } catch (error: Throwable) {
                    leaseFailure = error
                }
                try {
                    recognizerLease?.cleanupAfterProbeClosed(closed)
                } catch (error: Throwable) {
                    if (leaseFailure == null) {
                        leaseFailure = error
                    } else if (leaseFailure !== error) {
                        leaseFailure.addSuppressed(error)
                    }
                }
                leaseFailure?.let { throw it }
            }
            clean("maskCleared") {
                detected?.let {
                    it.close()
                    check(it.cleared && it.probabilities.all { value -> value == 0f })
                    state.maskArraysCleared++
                }
            }
            clean("ownedBitmapsRecycled") {
                state.bitmaps.forEach { if (!it.isRecycled) it.recycle() }
                check(state.bitmaps.all { it.isRecycled })
            }
            clean("temporaryArraysCleared") {
                input?.clear(state)
                check(state.pixelArraysCreated == state.pixelArraysCleared)
                check(state.assetArraysCreated == state.assetArraysCleared)
                check(state.maskExportArraysCreated == state.maskExportArraysCleared)
                check(state.maskArraysCreated == state.maskArraysCleared)
            }
            clean("inputAssetsUnchanged") { checkNotNull(input).verify(instrumentation.context.assets) }
            clean("sharedIdleAfter") { report.put("idleAfter", NativeDiagnosticIdleGuard.requireIdle(context)) }
            detectorLease?.let { report.put("detectorModelLease", it.evidence()) }
            recognizerLease?.let { report.put("recognizerModelLease", it.evidence()) }
            cleanup.put("passed", CLEANUP.all { cleanup.optBoolean(it) })
            report.put("phase", "TERMINAL").put("passed", failure == null)
                .put("collectionComplete", collected && failure == null).put("counts", counts()).put("cleanup", cleanup)
                .put("currentPaddleInputChwRecorded", state.recognizerPublicCompleted > 0)
                .put("failureClass", failure?.javaClass?.name ?: JSONObject.NULL)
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
                .put("phase", "TERMINAL").put("passed", failure == null)
                .put("collectionComplete", collected && failure == null).put("counts", counts()).put("cleanup", cleanup)
                .put("currentPaddleInputChwRecorded", state.recognizerPublicCompleted > 0)
                .put("candidateStatus", report.opt("candidateStatus") ?: JSONObject.NULL)
                .put("candidateRecognitionComplete", report.optBoolean("candidateRecognitionComplete"))
                .put("output", output ?: JSONObject.NULL)
                .put("failureClass", failure?.javaClass?.name ?: JSONObject.NULL)
            instrumentation.sendStatus(
                2,
                Bundle().apply { putString("capturedPaddleDetectorEvidence", packet.toString()) },
            )
        }
        failure?.let { throw it }
    }

    internal class State {
        var detectorOwnersCreated = 0
        var detectorOwnersClosed = 0
        var detectorPublicStarted = 0
        var detectorPublicCompleted = 0
        var detectorRunsStarted = 0
        var detectorRunsCompleted = 0
        var detectorCloseAttempts = 0
        var detectorCloseCompleted = 0
        var recognizerOwnersCreated = 0
        var recognizerOwnersClosed = 0
        var recognizerWarmStarted = 0
        var recognizerWarmCompleted = 0
        var recognizerPublicStarted = 0
        var recognizerPublicCompleted = 0
        var recognizerRunsStarted = 0
        var recognizerRunsCompleted = 0
        var recognizerCloseAttempts = 0
        var recognizerCloseCompleted = 0
        var pixelArraysCreated = 0
        var pixelArraysCleared = 0
        var assetArraysCreated = 0
        var assetArraysCleared = 0
        var maskArraysCreated = 0
        var maskArraysCleared = 0
        var maskExportArraysCreated = 0
        var maskExportArraysCleared = 0
        var candidates = 0
        var candidatesCompleted = 0
        val bitmaps = ArrayList<Bitmap>()
        fun json() = JSONObject()
            .put("detectorOwnersCreated", detectorOwnersCreated).put("detectorOwnersClosed", detectorOwnersClosed)
            .put("detectorPublicStarted", detectorPublicStarted).put("detectorPublicCompleted", detectorPublicCompleted)
            .put("detectorRunsStarted", detectorRunsStarted).put("detectorRunsCompleted", detectorRunsCompleted)
            .put("detectorCloseAttempts", detectorCloseAttempts).put("detectorCloseCompleted", detectorCloseCompleted)
            .put("recognizerOwnersCreated", recognizerOwnersCreated)
            .put("recognizerOwnersClosed", recognizerOwnersClosed)
            .put("recognizerWarmStarted", recognizerWarmStarted).put("recognizerWarmCompleted", recognizerWarmCompleted)
            .put("recognizerPublicStarted", recognizerPublicStarted)
            .put("recognizerPublicCompleted", recognizerPublicCompleted)
            .put("recognizerRunsStarted", recognizerRunsStarted).put("recognizerRunsCompleted", recognizerRunsCompleted)
            .put("recognizerCloseAttempts", recognizerCloseAttempts)
            .put("recognizerCloseCompleted", recognizerCloseCompleted)
            .put("pixelArraysCreated", pixelArraysCreated).put("pixelArraysCleared", pixelArraysCleared)
            .put("assetArraysCreated", assetArraysCreated).put("assetArraysCleared", assetArraysCleared)
            .put("maskArraysCreated", maskArraysCreated).put("maskArraysCleared", maskArraysCleared)
            .put("maskExportArraysCreated", maskExportArraysCreated)
            .put("maskExportArraysCleared", maskExportArraysCleared)
            .put("candidates", candidates).put("candidatesCompleted", candidatesCompleted)
            .put("ownedBitmapsCreated", bitmaps.size).put("ownedBitmapsRecycled", bitmaps.count { it.isRecycled })
    }

    private data class Bounds(val x0: Int, val y0: Int, val x1: Int, val y1: Int) {
        val width get() = x1 - x0
        val height get() = y1 - y0
        fun json() = JSONArray(listOf(x0, y0, x1, y1))
        fun contains(other: Bounds) = x0 <= other.x0 && y0 <= other.y0 && x1 >= other.x1 && y1 >= other.y1
        fun overlaps(other: Bounds) = x0 < other.x1 && x1 > other.x0 && y0 < other.y1 && y1 > other.y0
    }
    private fun bounds(value: PaddleDetectorPostprocess.Bounds) = Bounds(value.x0, value.y0, value.x1, value.y1)
    internal fun candidateJson(value: PaddleDetectorPostprocess.Candidate) = JSONObject()
        .put("localIndex", value.localIndex).put("scoreBits", value.score.toRawBits())
        .put("supportPixels", value.supportPixels).put("rawMapBounds", bounds(value.rawMapBounds).json())
        .put("expandedMapBounds", bounds(value.expandedMapBounds).json())
        .put("sourceCore", bounds(value.sourceCore).json()).put("sourceExpanded", bounds(value.sourceExpanded).json())
        .put("coreContained", bounds(value.sourceExpanded).contains(bounds(value.sourceCore)))
    internal fun postprocessJson(value: PaddleDetectorPostprocess.Result) = JSONObject()
        .put("componentCount", value.componentCount).put("thresholdSupportPixels", value.thresholdSupportPixels)
        .put("rejectedSmallComponents", value.rejectedSmallComponents)
        .put("rejectedLowConfidenceComponents", value.rejectedLowConfidenceComponents)
        .put(
            "policy",
            "Map-domain mask>=.2 8CC/support>=6/dims>=3/mean>=.45; " +
                "map bbox scale1.4 approximation then source floor/ceil; no rotated contours/polygon unclip/dedup",
        )
    internal fun overlaps(values: List<PaddleDetectorPostprocess.Candidate>) = JSONArray().also { rows ->
        for (a in values.indices) {
            for (b in a + 1 until values.size) {
                rows.put(
                    JSONObject().put("a", a).put("b", b)
                        .put("core", bounds(values[a].sourceCore).overlaps(bounds(values[b].sourceCore)))
                        .put("expanded", bounds(values[a].sourceExpanded).overlaps(bounds(values[b].sourceExpanded))),
                )
            }
        }
    }

    private fun copyTile(source: Bitmap, bounds: Bounds, inverse: Boolean, state: State): Bitmap {
        check(bounds.x0 >= 0 && bounds.y0 >= 0 && bounds.x1 <= source.width && bounds.y1 <= source.height)
        check(bounds.width >= 2 && bounds.height >= 2)
        val pixels = IntArray(bounds.width * bounds.height)
        state.pixelArraysCreated++
        try {
            source.getPixels(pixels, 0, bounds.width, bounds.x0, bounds.y0, bounds.width, bounds.height)
            check(pixels.all { it ushr 24 == 255 }) { "PIXEL_IDENTICAL_OPAQUE_CAPTURE_REQUIRED" }
            if (inverse) pixels.indices.forEach { pixels[it] = pixels[it] xor 0x00FFFFFF }
            val expectedHash = argbHash(pixels)
            return Bitmap.createBitmap(bounds.width, bounds.height, Bitmap.Config.ARGB_8888).also {
                state.bitmaps += it
                it.density = source.density
                it.setHasAlpha(false)
                it.setPixels(pixels, 0, bounds.width, 0, 0, bounds.width, bounds.height)
                check(it.density == source.density && !it.hasAlpha() && pixelHash(it, false) == expectedHash)
            }
        } finally {
            pixels.fill(0)
            state.pixelArraysCleared++
        }
    }

    internal class Inputs(
        val manifest: JSONObject,
        val manifestPin: JSONObject,
        val metadata: JSONObject,
        val pins: JSONObject,
        private var raw: ByteArray?,
    ) {
        fun bitmap(state: State): Bitmap {
            val meta = metadata.getJSONObject("metadata")
            check(meta.getString("config") == "ARGB_8888")
            val width = meta.getInt("width")
            val height = meta.getInt("height")
            check(width in 2..4096 && height in 2..4096 && width.toLong() * height <= 262144)
            val bytes = checkNotNull(raw)
            check(bytes.size.toLong() == width.toLong() * height * 4)
            val pixels = IntArray(width * height)
            state.pixelArraysCreated++
            try {
                for (index in pixels.indices) {
                    var value = 0
                    for (byte in 0..3) value = value or ((bytes[index * 4 + byte].toInt() and 255) shl (byte * 8))
                    pixels[index] = value
                }
                check(pixels.all { it ushr 24 == 255 }) {
                    "CAPTURE_OPAQUE_PIXELS_WITH_ORIGINAL_ALPHA_METADATA_REQUIRED"
                }
                check(meta.getInt("density") in 0..1000)
                val color = ColorSpace.Named.values().map { ColorSpace.get(it) }.distinct().single {
                    it.id == meta.getInt("colorSpaceId") && it.name == meta.getString("colorSpaceName") &&
                        it.model.name == meta.getString("colorSpaceModel") &&
                        it.isSrgb == meta.getBoolean("colorSpaceIsSrgb") &&
                        it.isWideGamut == meta.getBoolean("colorSpaceIsWideGamut")
                }
                return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888, meta.getBoolean("hasAlpha"), color)
                    .also {
                        state.bitmaps += it
                        it.density = meta.getInt("density")
                        it.setPixels(pixels, 0, width, 0, 0, width, height)
                        it.setPremultiplied(meta.getBoolean("premultiplied"))
                        same(metadata, bitmapEvidence(it))
                    }
            } finally {
                pixels.fill(0)
                state.pixelArraysCleared++
                clear(state)
            }
        }
        fun clear(state: State) {
            raw?.let {
                it.fill(0)
                state.assetArraysCleared++
                raw = null
            }
        }
        fun verify(assets: AssetManager) {
            same(manifestPin, assetPin(assets, "manifest.json", 65536))
            for (name in CAPS.keys) same(pins.getJSONObject(name), assetPin(assets, name, CAPS.getValue(name)))
        }
        companion object {
            fun load(assets: AssetManager, state: State): Inputs {
                val manifestBytes = assetBytes(assets, "manifest.json", 65536, state)
                val manifestPin = pin(manifestBytes)
                val manifest = try {
                    JSONObject(manifestBytes.toString(Charsets.UTF_8))
                } finally {
                    manifestBytes.fill(0)
                    state.assetArraysCleared++
                }
                check(manifest.getInt("schemaVersion") == 1 && manifest.getString("scope") == SCOPE)
                val pins = manifest.getJSONObject("files")
                check(pins.keys().asSequence().toSet() == CAPS.keys)
                for (name in CAPS.keys) {
                    val value = pins.getJSONObject(name)
                    check(value.keys().asSequence().toSet() == setOf("bytes", "sha256"))
                    check(value.getLong("bytes") in 1..CAPS.getValue(name))
                    check(SHA_PATTERN.matches(value.getString("sha256")))
                }
                check(pins.getJSONObject("detector.onnx").getLong("bytes") == 9880512L)
                check(pins.getJSONObject("detector.onnx").getString("sha256") == PaddleDetectorProbe.MODEL_SHA)
                val source = manifest.getJSONObject("sourceEvidence")
                check(source.getString("kind") == "SEALED_AUDIT200_CROP_EXACT_WITH_AUDIT199_WARP")
                check(
                    !source.getBoolean("actualReaderInputIdentityProven") &&
                        !source.getBoolean("freshActualOcrInputObserved") &&
                        source.getBoolean("crop200BitmapEvidenceExactWith199") &&
                        !source.getBoolean("nominalHostReconstructionUsed"),
                )
                for (key in listOf("crop200Report", "crop200CollectionSeal", "reference199Report")) {
                    val value = source.getJSONObject(key)
                    check(value.getLong("bytes") in 1..MAX_REPORT)
                    check(SHA_PATTERN.matches(value.getString("sha256")))
                }
                val meta = assetBytes(assets, "crop.meta.json", CAPS.getValue("crop.meta.json"), state)
                val metadata = try {
                    same(pins.getJSONObject("crop.meta.json"), pin(meta))
                    JSONObject(meta.toString(Charsets.UTF_8))
                } finally {
                    meta.fill(0)
                    state.assetArraysCleared++
                }
                val raw = assetBytes(assets, "crop.argb32le", CAPS.getValue("crop.argb32le"), state)
                try {
                    same(pins.getJSONObject("crop.argb32le"), pin(raw))
                    check(sha(raw) == metadata.getString("logicalArgb32LeSha256"))
                    return Inputs(manifest, manifestPin, metadata, pins, raw)
                } catch (error: Throwable) {
                    raw.fill(0)
                    state.assetArraysCleared++
                    throw error
                }
            }
        }
    }

    internal class DetectorLease(private val context: Context, private val assets: AssetManager, runId: String) {
        private val cache = context.cacheDir.canonicalFile
        private val directory = File(cache, "paddle-detector-inputs-$runId")
        private val file = File(directory, "detector.onnx")
        private var directoryIdentity: StructStat? = null
        private var fileIdentity: StructStat? = null
        private var prepared = false
        private var removed = false
        private var directoryRemoved = false
        private var before: JSONObject? = null
        private var after: JSONObject? = null
        fun prepare(): File {
            check(directory.parentFile == cache && directory.canonicalFile == directory.absoluteFile)
            check(!Files.exists(directory.toPath(), NOFOLLOW_LINKS))
            Os.mkdir(directory.path, 0x1C0)
            val created = Os.lstat(directory.path).also { directoryIdentity = it }
            check(OsConstants.S_ISDIR(created.st_mode) && created.st_uid == Process.myUid())
            check((created.st_mode and 0xFFF) in listOf(0x1C0, 0x5C0))
            Os.chmod(directory.path, 0x1C0)
            check(identity(created, Os.lstat(directory.path)))
            check((Os.lstat(directory.path).st_mode and 0xFFF) == 0x1C0)
            val fd = Os.open(
                file.path,
                OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or
                    OsConstants.O_NOFOLLOW,
                0x180,
            )
            withDescriptor(fd) {
                fileIdentity = Os.fstat(fd)
                val buffer = ByteArray(8192)
                try {
                    assets.open("detector-probe/detector.onnx").use { stream ->
                        var total = 0L
                        while (true) {
                            val n = stream.read(buffer)
                            if (n < 0) break
                            check(n > 0)
                            total += n
                            check(total <= 9880512L)
                            var offset = 0
                            while (offset < n) {
                                val count = Os.write(fd, buffer, offset, n - offset)
                                check(count > 0)
                                offset += count
                            }
                        }
                        check(total == 9880512L)
                    }
                } finally {
                    buffer.fill(0)
                }
                Os.fsync(fd)
                check(identity(checkNotNull(fileIdentity), Os.fstat(fd)))
            }
            check(identity(checkNotNull(fileIdentity), Os.lstat(file.path)))
            before = filePin(file)
            check(checkNotNull(before).getLong("bytes") == 9880512L)
            check(checkNotNull(before).getString("sha256") == PaddleDetectorProbe.MODEL_SHA)
            prepared = true
            return file
        }
        fun cleanup(bothClosed: Boolean) {
            check(bothClosed) { "BOTH_PROBES_MUST_CLOSE_BEFORE_MODEL_REMOVAL" }
            directoryIdentity?.let {
                check(identity(it, Os.lstat(directory.path)))
                check(directory.list()?.toSet().orEmpty() == if (fileIdentity == null) emptySet() else setOf(file.name))
                fileIdentity?.let { owned ->
                    check(identity(owned, Os.lstat(file.path)))
                    after = filePin(file)
                    if (prepared) same(checkNotNull(before), checkNotNull(after))
                    check(file.delete())
                    removed = true
                }
                check(directory.list()?.isEmpty() == true && directory.delete())
                directoryRemoved = true
            }
        }
        fun evidence() = JSONObject().put("prepared", prepared).put("modelBefore", before ?: JSONObject.NULL)
            .put("modelAfter", after ?: JSONObject.NULL).put("stagedFilesCreated", if (fileIdentity == null) 0 else 1)
            .put("stagedFilesRemoved", if (removed) 1 else 0).put("stageDirectoryCreated", directoryIdentity != null)
            .put("stageDirectoryRemoved", directoryRemoved)
    }

    companion object {
        private const val SCOPE = "CAPTURED_CROP_PADDLE_DETECTOR_RECOGNIZER_COMPARISON_ONLY"
        private const val MAX_REPORT = 4 * 1024 * 1024
        private val UUID_PATTERN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val SHA_PATTERN = Regex("[0-9a-f]{64}")
        private val CAPS = linkedMapOf(
            "crop.argb32le" to 1048576L,
            "crop.meta.json" to 131072L,
            "detector.onnx" to 9880512L,
        )
        private val CLEANUP = listOf(
            "sourcePreserved", "detectorClosed", "recognizerClosed",
            "stagedModelsRemovedAfterBothClosed", "maskCleared", "ownedBitmapsRecycled", "temporaryArraysCleared",
            "inputAssetsUnchanged", "sharedIdleAfter",
        )

        private fun flags(value: JSONObject): JSONObject {
            value.put("scope", SCOPE).put("diagnosticOnly", true).put("hostRawPreferenceProtectionRequired", true)
                .put("partialResultsOnly", true).put("fullContentQuality", "NOT_ASSESSED_NO_GROUND_TRUTH")
                .put(
                    "controllerResourceCounterScope",
                    "Returned input payloads, owned source/child bitmaps and pixels, " +
                        "returned detector mask and mask export bytes; helper/ORT/serialization buffers excluded",
                )
            value.put("currentPaddleInputChwRecordingRequested", true).put("currentPaddleInputChwRecorded", false)
            for (key in listOf(
                "actualReaderInputIdentityProven", "freshReaderOrNcnnOcrInputObserved",
                "qualityPromotion",
                "promotionEligible", "productionCandidateEvaluated", "parentCompletionEvaluated",
                "childNonBlankIsParentCompletion", "networkRequestedByTest", "rawTextNormalizationRequested",
                "expectedTextPassedToModel", "oracleCoordinatesUsed", "frameErasureRequested", "deduplicationRequested",
                "nativeAndHelperInternalAllocationsCounted", "loadedModelIdentityProven",
            )) {
                value.put(key, false)
            }
            for (key in listOf(
                "settingsWritesRequestedByTest",
                "databaseCallsByTest",
                "readerCallsByTest",
                "llmCallsByTest",
                "ncnnCallsByTest",
                "detectorWarmUpCalls",
            )) {
                value.put(key, 0)
            }
            return value
        }
        private fun pin(raw: ByteArray) = JSONObject().put("bytes", raw.size).put("sha256", sha(raw))
        private fun assetBytes(assets: AssetManager, name: String, cap: Long, state: State): ByteArray {
            val scratch = ByteArray(cap.toInt() + 1)
            val raw = try {
                assets.open("detector-probe/$name").use { stream ->
                    var size = 0
                    while (size < scratch.size) {
                        val n = stream.read(scratch, size, scratch.size - size)
                        if (n < 0) break
                        check(n > 0)
                        size += n
                    }
                    scratch.copyOf(size)
                }
            } finally {
                scratch.fill(0)
            }
            state.assetArraysCreated++
            if (raw.isEmpty() || raw.size > cap) {
                raw.fill(0)
                state.assetArraysCleared++
                error("INPUT_ASSET_SIZE_BOUND")
            }
            return raw
        }
        private fun assetPin(assets: AssetManager, name: String, cap: Long): JSONObject {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(8192)
            var total = 0L
            try {
                assets.open("detector-probe/$name").use { stream ->
                    while (true) {
                        val n = stream.read(buffer)
                        if (n < 0) break
                        check(n > 0)
                        total += n
                        check(total <= cap)
                        digest.update(buffer, 0, n)
                    }
                }
            } finally {
                buffer.fill(0)
            }
            check(total > 0)
            return JSONObject().put("bytes", total).put("sha256", hex(digest.digest()))
        }
        internal fun detectorStatistics(value: PaddleDetectorProbe.Statistics) = JSONObject()
            .put("detectStarted", value.detectStarted).put("detectCompleted", value.detectCompleted)
            .put("sessionRunStarted", value.sessionRunStarted).put("sessionRunCompleted", value.sessionRunCompleted)
            .put("sessionCloseAttempts", value.sessionCloseAttempts)
            .put("sessionCloseCompleted", value.sessionCloseCompleted)
            .put("closingRequested", value.closingRequested).put("closed", value.closed)
        internal fun detectorJson(value: PaddleDetectorProbe.Observation) = JSONObject()
            .put("inputWidth", value.inputWidth).put("inputHeight", value.inputHeight)
            .put("sourceWidth", value.sourceWidth).put("sourceHeight", value.sourceHeight)
            .put("sourceDensity", value.sourceDensity).put("declaredInputShape", JSONArray(value.declaredInputShape))
            .put("declaredOutputShape", JSONArray(value.declaredOutputShape))
            .put("outputShape", JSONArray(value.outputShape))
            .put("inputChwSha256", value.inputChwSha256).put("runOrdinal", value.runOrdinal)
            .put("runElapsedNanos", value.runElapsedNanos).put("preprocessing", value.preprocessing)
            .put("sourcePixelsAndMetadataPreserved", value.sourcePixelsAndMetadataPreserved)
            .put("actualExecutionPlacementMeasured", value.actualExecutionPlacementMeasured)
            .put("statisticsAfterRun", detectorStatistics(value.statisticsAfterRun))
        private fun exportMask(value: PaddleDetectorProbe.Observation, state: State): JSONObject {
            check(value.probabilities.size.toLong() * 4 <= 2L * 1024 * 1024) { "EXPORTED_MASK_BYTE_BOUND" }
            val raw = ByteArray(value.probabilities.size * 4)
            state.maskExportArraysCreated++
            try {
                for ((index, probability) in value.probabilities.withIndex()) {
                    check(probability.isFinite() && probability in 0f..1f)
                    for (byte in 0..3) raw[index * 4 + byte] = (probability.toRawBits() ushr (byte * 8)).toByte()
                }
                return JSONObject().put("format", "float32-raw-bits-little-endian")
                    .put("shape", JSONArray(value.outputShape)).put("bytes", raw.size).put("sha256", sha(raw))
                    .put("base64", Base64.encodeToString(raw, Base64.NO_WRAP)).put("allProbabilitiesRetained", true)
            } finally {
                raw.fill(0)
                state.maskExportArraysCleared++
            }
        }

        private fun metadata(bitmap: Bitmap): JSONObject {
            val color = bitmap.colorSpace
            return JSONObject().put("width", bitmap.width).put("height", bitmap.height)
                .put("config", bitmap.config?.name ?: JSONObject.NULL).put("density", bitmap.density)
                .put("hasAlpha", bitmap.hasAlpha()).put("premultiplied", bitmap.isPremultiplied)
                .put("colorSpaceName", color?.name ?: JSONObject.NULL).put("colorSpaceId", color?.id ?: JSONObject.NULL)
                .put("colorSpaceModel", color?.model?.name ?: JSONObject.NULL)
                .put("colorSpaceIsSrgb", color?.isSrgb ?: JSONObject.NULL)
                .put("colorSpaceIsWideGamut", color?.isWideGamut ?: JSONObject.NULL)
        }
        private fun pixelHash(bitmap: Bitmap, rgb: Boolean): String {
            val row = IntArray(bitmap.width)
            val raw = ByteArray(bitmap.width * if (rgb) 3 else 4)
            val hash = MessageDigest.getInstance("SHA-256")
            try {
                for (y in 0 until bitmap.height) {
                    bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
                    for (index in row.indices) {
                        val offset = index * if (rgb) 3 else 4
                        if (rgb) {
                            check(row[index] ushr 24 == 255)
                            raw[offset] = (row[index] ushr 16).toByte()
                            raw[offset + 1] = (row[index] ushr 8).toByte()
                            raw[offset + 2] = row[index].toByte()
                        } else {
                            for (byte in 0..3) raw[offset + byte] = (row[index] ushr (byte * 8)).toByte()
                        }
                    }
                    hash.update(raw)
                }
                return hex(hash.digest())
            } finally {
                row.fill(0)
                raw.fill(0)
            }
        }
        private fun argbHash(pixels: IntArray): String {
            val raw = ByteArray(pixels.size * 4)
            try {
                for (index in pixels.indices) {
                    for (byte in 0..3) {
                        raw[index * 4 + byte] = (pixels[index] ushr (byte * 8)).toByte()
                    }
                }
                return sha(raw)
            } finally {
                raw.fill(0)
            }
        }
        internal fun bitmapEvidence(bitmap: Bitmap): JSONObject {
            val before = metadata(bitmap)
            val hash = pixelHash(bitmap, false)
            val result = AnalysisRgb.acquire(bitmap).use {
                JSONObject().put("metadata", before).put("logicalArgb32LeSha256", hash)
                    .put("whiteAnalysisMetadata", metadata(it.bitmap))
                    .put("whiteAnalysisRgb8Sha256", pixelHash(it.bitmap, true))
            }
            same(before, metadata(bitmap))
            check(hash == pixelHash(bitmap, false))
            return result
        }
        private fun canonical(value: Any?): String = when (value) {
            null, JSONObject.NULL -> "null"
            is JSONObject -> value.keys().asSequence().toList().sorted().joinToString("|", "{", "}") {
                JSONObject.quote(it) + ":" + canonical(value.get(it))
            }
            is JSONArray -> (0 until value.length()).joinToString("|", "[", "]") { canonical(value.get(it)) }
            is String -> JSONObject.quote(value)
            is Number, is Boolean -> value.toString()
            else -> error("SUPPORTED_JSON_REQUIRED")
        }
        internal fun same(a: JSONObject, b: JSONObject) = check(canonical(a) == canonical(b)) { "EXACT_JSON_REQUIRED" }
        private fun sha(raw: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(raw))
        private fun hex(raw: ByteArray) = raw.joinToString("") { "%02x".format(it.toInt() and 255) }
        private fun identity(a: StructStat, b: StructStat) = a.st_dev == b.st_dev && a.st_ino == b.st_ino &&
            a.st_uid == b.st_uid && a.st_gid == b.st_gid && a.st_nlink == b.st_nlink
        private fun filePin(file: File): JSONObject {
            val before = Os.lstat(file.path)
            check(OsConstants.S_ISREG(before.st_mode) && before.st_uid == Process.myUid() && before.st_nlink == 1L)
            check((before.st_mode and 0xFFF) == 0x180)
            check(before.st_size in 0L..9880512L)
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
            check(identity(before, after) && before.st_size == after.st_size && before.st_mode == after.st_mode)
            return JSONObject().put("bytes", before.st_size).put("sha256", hex(digest.digest()))
                .put("inode", before.st_ino).put("device", before.st_dev).put("uid", before.st_uid)
                .put("mode", before.st_mode and 0xFFF).put("links", before.st_nlink)
        }
        private fun writeReport(context: Context, runId: String, report: JSONObject): JSONObject {
            val cache = context.cacheDir.canonicalFile
            val file = File(cache, "captured-paddle-detector-$runId.json")
            check(file.parentFile == cache && file.canonicalFile == file.absoluteFile)
            val raw = report.toString().toByteArray(Charsets.UTF_8)
            try {
                check(raw.size in 1..MAX_REPORT)
                val fd = Os.open(
                    file.path,
                    OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or
                        OsConstants.O_NOFOLLOW,
                    0x180,
                )
                val created = withDescriptor(fd) {
                    val created = Os.fstat(fd)
                    var offset = 0
                    while (offset < raw.size) {
                        val n = Os.write(fd, raw, offset, min(8192, raw.size - offset))
                        check(n > 0)
                        offset += n
                    }
                    Os.fsync(fd)
                    check(identity(created, Os.fstat(fd)))
                    created
                }
                check(identity(created, Os.lstat(file.path)))
                val pin = filePin(file)
                check(pin.getLong("bytes") == raw.size.toLong() && pin.getString("sha256") == sha(raw))
                return JSONObject().put("relativeCacheFile", file.name).put("bytes", raw.size)
                    .put("sha256", sha(raw)).put("privateMode0600", true)
            } finally {
                raw.fill(0)
            }
        }
        private inline fun <T> withDescriptor(fd: FileDescriptor, block: () -> T): T {
            var failure: Throwable? = null
            try {
                return block()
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
        }
    }
}
