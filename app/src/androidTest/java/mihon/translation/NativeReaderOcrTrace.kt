package mihon.translation

import android.content.Context
import android.graphics.Bitmap
import android.os.Process
import android.system.Os
import android.system.OsConstants
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import li.joye.yakuyomi.engine.AnalysisRgb
import li.joye.yakuyomi.engine.Detector
import li.joye.yakuyomi.engine.Inpainter
import li.joye.yakuyomi.engine.InternalEngineApi
import li.joye.yakuyomi.engine.LlmTranslator
import li.joye.yakuyomi.engine.Ocr
import li.joye.yakuyomi.engine.OcrSelectionDiagnostics
import li.joye.yakuyomi.engine.OcrSelectionDiagnostics.EventType
import li.joye.yakuyomi.engine.Pipeline
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/** Private, explicitly opted-in evidence. This never owns or retains the borrowed page bitmap. */
@OptIn(InternalEngineApi::class)
internal class NativeReaderOcrTrace(private val context: Context, private val runId: String) {
    private val collector = OcrSelectionDiagnostics(256, 32768, captureInputGeometry = true)
    private val inputs = ArrayList<JSONObject>()
    val capture = TranslationEngineService.DiagnosticCapture(collector) { bitmap, resume ->
        synchronized(inputs) {
            check(inputs.isEmpty()) { "SINGLE_READER_INPUT_OBSERVATION_REQUIRED" }
            val before = metadata(bitmap)
            val pixels = pixelSha(bitmap, rgb = false)
            val observed = AnalysisRgb.acquire(bitmap).use { input ->
                JSONObject().put("callKind", if (resume) "RESUME" else "FRESH")
                    .put("metadata", before).put("logicalArgb32LeSha256", pixels)
                    .put("whiteAnalysisMetadata", metadata(input.bitmap))
                    .put("whiteAnalysisRgb8Sha256", pixelSha(input.bitmap, rgb = true))
            }
            check(metadata(bitmap).toString() == before.toString() && pixelSha(bitmap, rgb = false) == pixels) {
                "BORROWED_INPUT_CHANGED_DURING_OBSERVATION"
            }
            inputs += observed
        }
    }

    /** Called only after the real reader terminal and its bound journal/runtime capture. */
    fun retain(scope: OnlineReaderFlowScope, terminal: JSONObject): JSONObject {
        val snapshot = collector.snapshot()
        val observedInputs = synchronized(inputs) { inputs.toList() }
        val pending = terminal.optJSONObject("pendingGeometry")
        redactTerminalGeometry(terminal)
        val events = JSONArray(snapshot.events.map(::eventJson))
        val raw = JSONObject().put("schemaVersion", 1).put("runId", runId)
            .put("diagnosticOnly", true).put("events", events)
            .put("borrowedInputs", JSONArray(observedInputs))
            .put("pendingGeometry", pending ?: JSONObject.NULL)
            .put("runtimeObservation", terminal.optJSONObject("runtimeObservation") ?: JSONObject.NULL)
            .put("scope", "CURRENT_READER_CALL_ONLY")
            .put("pastNative158InputsProven", false).put("loadedModelFileIdentityProven", false)
        val summary = JSONObject().put("schemaVersion", 1).put("collectionComplete", false)
            .put("diagnosticOnly", true).put("nativeOwnerVerified", false)
            .put("directLlmTranslatorVerified", false).put("collectorIdentityVerified", false)
            .put("borrowedInputObservations", observedInputs.size)
            .put("inputObservationFailureClass", capture.inputObservationFailureClass ?: JSONObject.NULL)
            .put("callCount", snapshot.callCount).put("lineCount", snapshot.lineCount)
            .put("recordedLines", snapshot.recordedLines).put("eventCount", snapshot.events.size)
            .put("droppedLines", snapshot.droppedLines).put("droppedEvents", snapshot.droppedEvents)
            .put("recordingFailureCount", snapshot.recordingFailureCount).put("truncated", snapshot.truncated)
            .put("fullPageTranslationComplete", terminal.optString("terminalResult") == "TRANSLATED")
            .put("traceRetainedForHost", false).put("failureClass", JSONObject.NULL)
            .put("qualityOrSpeedImprovementProven", false).put("pastNative158InputsProven", false)
            .put("loadedModelFileIdentityProven", false)
        try {
            check(capture.inputObservationFailureClass == null && observedInputs.size == 1)
            check(observedInputs.single().getString("callKind") == "FRESH")
            check(terminal.getBoolean("capturePassed") && terminal.getString("terminalStage") == "FINISHED")
            check(terminal.optString("terminalResult") in setOf("TRANSLATED", "PARTIAL"))
            val pipeline = checkNotNull(field(scope.engine, "engine") as? Pipeline)
            val ocr = checkNotNull(field(pipeline, "ocr") as? Ocr)
            val owners = listOf(
                checkNotNull(field(pipeline, "detector") as? Detector),
                ocr,
                checkNotNull(field(pipeline, "inpainter") as? Inpainter),
            )
            owners.forEach { check(field(it, "ncnnHandle") as Long != 0L) }
            summary.put("nativeOwnerVerified", true)
            check(field(ocr, "diagnostics") === collector)
            summary.put("collectorIdentityVerified", true)
            val llm = checkNotNull(field(pipeline, "translator") as? LlmTranslator)
            check(field(pipeline, "ownedLlmTranslator") === llm)
            summary.put("directLlmTranslatorVerified", true)
            check(snapshot.callCount == 1L && snapshot.lineCount in 1..256L)
            check(snapshot.lineCount == snapshot.recordedLines && !snapshot.truncated)
            check(snapshot.droppedLines == 0L && snapshot.droppedEvents == 0L && snapshot.recordingFailureCount == 0L)
            val callStart = snapshot.events.filter { it.type == EventType.CALL_START }
            val callEnd = snapshot.events.filter { it.type == EventType.CALL_END }
            check(callStart.size == 1 && callEnd.size == 1 && callEnd.single().reason == "completed")
            check(snapshot.events.all { it.callOrdinal == 1L })
            val lineEnds = snapshot.events.filter { it.type == EventType.LINE_END }
            check(
                lineEnds.size.toLong() == snapshot.lineCount &&
                    lineEnds.map { it.lineIndex }.distinct().size == lineEnds.size,
            )
            check(lineEnds.map { it.lineIndex }.sorted() == (0 until lineEnds.size).toList())
            for (end in lineEnds) {
                val line = snapshot.events.filter { it.lineIndex == end.lineIndex }
                check(end.errorClass == null && end.inputGeometry?.orderedQuadFloatBits?.size == 8)
                check(end.direction in setOf("h", "v"))
                check(end.nativeCallsStarted == end.nativeCallsCompleted)
                check(line.count { it.type == EventType.INFER }.toLong() == end.nativeCallsCompleted)
                check(
                    line.filter { it.type == EventType.INFER }.all {
                        it.inputWidth?.let { width -> width > 0 } == true &&
                            it.inputHeight?.let { height -> height > 0 } == true &&
                            it.chwSha256?.matches(Regex("[0-9a-f]{64}")) == true && it.probabilityBits != null
                    },
                )
                validateLineCoverage(line, end)
            }
            summary.put("perLineAttemptCoverageVerified", true)
            val matches = joinPending(checkNotNull(pending), lineEnds, terminal.getString("terminalResult"))
            raw.put("pendingLineMatches", matches)
            summary.put("pendingLines", matches.length())
                .put(
                    "pendingLinesWithUniqueExactMatch",
                    (0 until matches.length()).count {
                        matches.getJSONObject(it).getJSONArray("matches").length() == 1
                    },
                )
            check((0 until matches.length()).all { matches.getJSONObject(it).getJSONArray("matches").length() == 1 })
            summary.put("collectionComplete", true)
        } catch (failure: Exception) {
            if (failure is java.util.concurrent.CancellationException) throw failure
            summary.put("failureClass", failure.javaClass.name)
        }
        raw.put("collection", JSONObject(summary.toString()))
        val bytes = raw.toString().toByteArray(Charsets.UTF_8)
        check(bytes.size in 1..16 * 1024 * 1024) { "BOUNDED_PRIVATE_OCR_TRACE_REQUIRED" }
        val file = writeExclusive(bytes)
        summary.put("traceRetainedForHost", true).put("relativeCacheFile", file.name)
            .put("traceBytes", bytes.size).put("traceSha256", sha(bytes))
        terminal.optJSONObject("pendingGeometry")?.put("rawGeometryRetainedInPrivateTrace", true)
        return summary
    }

    /** Check branch-specific presence and per-line order; global concurrent interleaving is irrelevant. */
    private fun validateLineCoverage(
        line: List<OcrSelectionDiagnostics.Event>,
        end: OcrSelectionDiagnostics.Event,
    ) = validateNativeReaderOcrLineCoverage(line, end)

    /** Also used on an earlier failed capture, before any status packet is emitted. */
    fun redactTerminalGeometry(terminal: JSONObject) {
        val pending = terminal.optJSONObject("pendingGeometry") ?: return
        if (pending.optBoolean("rawGeometryOmittedFromStatus")) return
        // Only the private trace retains ordered coordinates. Status packets contain counts only.
        terminal.put(
            "pendingGeometry",
            JSONObject().put("geometryStatus", pending.optString("geometryStatus"))
                .put("lineIndexScope", "REGION_LOCAL")
                .put("pendingRegionCount", pending.opt("pendingRegionCount") ?: JSONObject.NULL)
                .put("lineCount", pending.opt("lineCount") ?: JSONObject.NULL)
                .put("rawGeometryOmittedFromStatus", true)
                .put("rawGeometryRetainedInPrivateTrace", false),
        )
    }

    private fun joinPending(
        pending: JSONObject,
        lineEnds: List<OcrSelectionDiagnostics.Event>,
        terminalResult: String,
    ): JSONArray {
        val regions = nativeReaderPendingRegions(pending, terminalResult)
        val result = JSONArray()
        for (regionIndex in 0 until regions.length()) {
            val region = regions.getJSONObject(regionIndex)
            val lines = region.getJSONArray("lines")
            for (index in 0 until lines.length()) {
                val line = lines.getJSONObject(index)
                val quad = line.getJSONArray("quad")
                check(quad.length() == 4)
                val bits = (0 until 4).flatMap {
                    val point = quad.getJSONObject(it)
                    listOf(point.getInt("xBits"), point.getInt("yBits"))
                }
                val direction = when (line.getString("direction")) {
                    "HORIZONTAL" -> "h"
                    "VERTICAL" -> "v"
                    else -> error("KNOWN_STORED_DIRECTION_REQUIRED")
                }
                val matches = lineEnds.filter {
                    it.inputGeometry?.orderedQuadFloatBits == bits &&
                        it.inputGeometry?.detectorScoreBits == line.getInt("scoreBits") && it.direction == direction
                }
                result.put(
                    JSONObject().put("regionId", region.getLong("regionId"))
                        .put("regionLineIndex", line.getInt("regionLineIndex"))
                        .put(
                            "matches",
                            JSONArray(
                                matches.map {
                                    JSONObject().put("callOrdinal", it.callOrdinal).put("callLineIndex", it.lineIndex)
                                },
                            ),
                        ),
                )
            }
        }
        return result
    }

    private fun eventJson(event: OcrSelectionDiagnostics.Event): JSONObject = JSONObject()
        .put("callOrdinal", event.callOrdinal).put("lineIndex", event.lineIndex).put("attemptIndex", event.attemptIndex)
        .put("type", event.type.name).put("role", event.role?.name ?: JSONObject.NULL)
        .put("reason", event.reason ?: JSONObject.NULL).put("stripPad", event.stripPad ?: JSONObject.NULL)
        .put("bicubic", event.bicubic ?: JSONObject.NULL).put("direction", event.direction ?: JSONObject.NULL)
        .put("stripWidth", event.stripWidth ?: JSONObject.NULL).put("stripHeight", event.stripHeight ?: JSONObject.NULL)
        .put("requestedMargin", event.requestedMargin ?: JSONObject.NULL).put(
            "actualMargin",
            event.actualMargin ?: JSONObject.NULL,
        )
        .put("selectedMargin", event.selectedMargin ?: JSONObject.NULL)
        .put("stemEvaluation", event.stemEvaluation?.name ?: JSONObject.NULL)
        .put("text", event.text ?: JSONObject.NULL).put("probabilityBits", event.probabilityBits ?: JSONObject.NULL)
        .put("inputWidth", event.inputWidth ?: JSONObject.NULL).put("inputHeight", event.inputHeight ?: JSONObject.NULL)
        .put("chwSha256", event.chwSha256 ?: JSONObject.NULL).put("quadSha256", event.quadSha256 ?: JSONObject.NULL)
        .put("bodyMode", event.bodyMode ?: JSONObject.NULL).put("bodyEnd", event.bodyEnd ?: JSONObject.NULL)
        .put("originalText", event.originalText ?: JSONObject.NULL).put("bodyText", event.bodyText ?: JSONObject.NULL)
        .put("correctedText", event.correctedText ?: JSONObject.NULL).put("accepted", event.accepted ?: JSONObject.NULL)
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

    private fun writeExclusive(bytes: ByteArray): File {
        val cache = context.cacheDir.canonicalFile
        val file = File(cache, "native-reader-ocr-trace-$runId.json")
        check(file.parentFile == cache && file.canonicalFile == file.absoluteFile && !file.exists())
        val fd = Os.open(
            file.path,
            OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW,
            0x180, // 0600
        )
        var failure: Throwable? = null
        try {
            val created = Os.fstat(fd)
            check(OsConstants.S_ISREG(created.st_mode) && created.st_uid == Process.myUid() && created.st_nlink == 1L)
            var offset = 0
            while (offset < bytes.size) {
                val count = Os.write(fd, bytes, offset, minOf(65536, bytes.size - offset))
                check(count > 0)
                offset += count
            }
            Os.fsync(fd)
            val current = Os.lstat(file.path)
            check(
                current.st_dev == created.st_dev && current.st_ino == created.st_ino &&
                    current.st_size == bytes.size.toLong(),
            )
            check(current.st_uid == Process.myUid() && current.st_nlink == 1L && current.st_mode and 0x1FF == 0x180)
        } catch (caught: Throwable) {
            failure = caught
            throw caught
        } finally {
            try {
                Os.close(fd)
            } catch (close: Throwable) {
                if (failure == null) {
                    throw close
                } else if (close !== failure) {
                    failure.addSuppressed(close)
                }
            }
        }
        check(sha(file.readBytes()) == sha(bytes))
        return file
    }

    private fun metadata(bitmap: Bitmap): JSONObject {
        check(!bitmap.isRecycled && bitmap.config != Bitmap.Config.HARDWARE)
        check(
            bitmap.width in 1..8192 && bitmap.height in 1..8192 && bitmap.width.toLong() * bitmap.height <= 16_000_000L,
        )
        val space = bitmap.colorSpace
        return JSONObject().put("width", bitmap.width).put("height", bitmap.height)
            .put("config", bitmap.config?.name ?: JSONObject.NULL).put("density", bitmap.density)
            .put("hasAlpha", bitmap.hasAlpha()).put("premultiplied", bitmap.isPremultiplied)
            .put("colorSpaceName", space?.name ?: JSONObject.NULL).put("colorSpaceId", space?.id ?: JSONObject.NULL)
            .put("colorSpaceModel", space?.model?.name ?: JSONObject.NULL)
            .put("colorSpaceIsSrgb", space?.isSrgb ?: JSONObject.NULL)
            .put("colorSpaceIsWideGamut", space?.isWideGamut ?: JSONObject.NULL)
    }

    private fun pixelSha(bitmap: Bitmap, rgb: Boolean): String {
        val row = IntArray(bitmap.width)
        val bytesPerPixel = if (rgb) 3 else 4
        val encoded = ByteArray(bitmap.width * bytesPerPixel)
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            for (y in 0 until bitmap.height) {
                bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
                for (index in row.indices) {
                    val pixel = row[index]
                    val offset = index * bytesPerPixel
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

    private fun field(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(owner)

    private fun sha(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
}

/** Completed pages may discard their journal; a partial result must still expose its saved geometry. */
internal fun nativeReaderPendingRegions(pending: JSONObject, terminalResult: String): JSONArray {
    check(pending.getInt("schemaVersion") == 1 && pending.getString("lineIndexScope") == "REGION_LOCAL")
    check(terminalResult in setOf("TRANSLATED", "PARTIAL"))
    if (pending.getString("geometryStatus") == "ABSENT") {
        check(terminalResult == "TRANSLATED") { "PARTIAL_PAGE_REQUIRES_STORED_GEOMETRY" }
        check(listOf("regions", "pendingRegionCount", "lineCount").all { pending.has(it) && pending.isNull(it) })
        return JSONArray()
    }
    check(pending.getString("geometryStatus") == "STORED_PROGRESS_VALIDATED")
    return pending.getJSONArray("regions").also { regions ->
        check(pending.getInt("pendingRegionCount") == regions.length())
        val lines = (0 until regions.length()).sumOf { regions.getJSONObject(it).getJSONArray("lines").length() }
        check(pending.getInt("lineCount") == lines)
        if (terminalResult == "TRANSLATED") check(regions.length() == 0 && lines == 0)
    }
}

/** Pure structural/selection validation; original input geometry is checked by the retaining owner. */
@OptIn(InternalEngineApi::class)
internal fun validateNativeReaderOcrLineCoverage(
    line: List<OcrSelectionDiagnostics.Event>,
    end: OcrSelectionDiagnostics.Event,
) {
    check(line.isNotEmpty() && line.last() === end && end.type == EventType.LINE_END)
    check(line.count { it.type == EventType.LINE_END } == 1 && end.errorClass == null)
    check(line.all { it.callOrdinal == end.callOrdinal && it.lineIndex == end.lineIndex })
    check(end.text != null && end.accepted == end.text.orEmpty().isNotBlank())
    check(end.intentionallyKept != null)
    val starts = line.filter { it.type == EventType.ATTEMPT_START }
    val finishes = line.filter { it.type == EventType.ATTEMPT_END }
    check(starts.size == finishes.size && starts.map { it.attemptIndex } == starts.indices.toList())
    check(finishes.map { it.attemptIndex } == starts.indices.toList())
    if (starts.isEmpty()) {
        check(
            end.reason == "preexisting" && end.accepted == true && end.intentionallyKept == false &&
                end.attemptIndex == -1 && line.size == 1,
        )
        return
    }
    check(end.attemptIndex == starts.lastIndex)
    check(
        starts.all {
            it.reason == null || it.reason == "axis-aware-crop" ||
                it.reason == "orthogonal-orientation" || it.reason == "inverted-source-rgb"
        },
    )
    val ordinaryCount = starts.takeWhile { it.reason == null }.size
    val axisAwareCount = starts.drop(ordinaryCount).takeWhile { it.reason == "axis-aware-crop" }.size
    val orthogonalStart = ordinaryCount + axisAwareCount
    val orthogonalCount = starts.drop(orthogonalStart).takeWhile { it.reason == "orthogonal-orientation" }.size
    val invertedStart = orthogonalStart + orthogonalCount
    val invertedCount = starts.size - invertedStart
    check(ordinaryCount in 1..3 && axisAwareCount in 0..1 && orthogonalCount in 0..1 && invertedCount in 0..2)
    check(starts.drop(invertedStart).all { it.reason == "inverted-source-rgb" })
    val basePad = checkNotNull(starts.first().stripPad)
    val baseBicubic = checkNotNull(starts.first().bicubic)
    check(basePad >= 0)
    fun expanded(extra: Int): Int = (basePad.toLong() + extra).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    val ordinaryPlan = listOf(
        basePad to baseBicubic,
        expanded(4) to !baseBicubic,
        expanded(8) to baseBicubic,
    ).distinct()
    check(ordinaryCount <= ordinaryPlan.size)
    check(starts.take(ordinaryCount).map { it.stripPad to it.bicubic } == ordinaryPlan.take(ordinaryCount))
    if (axisAwareCount == 1) {
        check(ordinaryCount == ordinaryPlan.size)
        check(
            finishes.take(ordinaryCount).all {
                it.reason == "blank" && it.accepted == false && it.intentionallyKept == false
            },
        )
        val axisStart = starts[ordinaryCount]
        check(axisStart.stripPad == expanded(10) && axisStart.bicubic == true)
    }
    if (orthogonalCount == 1) {
        check(ordinaryCount == ordinaryPlan.size)
        check(
            finishes.take(ordinaryCount).all {
                it.reason == "blank" && it.accepted == false && it.intentionallyKept == false
            },
        )
        if (axisAwareCount == 1) {
            check(finishes[ordinaryCount].reason == "axis-aware-rejected")
        }
        val orthoStart = starts[orthogonalStart]
        check(orthoStart.stripPad == basePad && orthoStart.bicubic == true)
    }
    if (invertedCount > 0) {
        check(ordinaryCount == ordinaryPlan.size && basePad != expanded(4))
        check(
            finishes.take(ordinaryCount).all {
                it.reason == "blank" && it.accepted == false && it.intentionallyKept == false
            },
        )
        if (axisAwareCount == 1) {
            check(finishes[ordinaryCount].reason == "axis-aware-rejected")
        }
        if (orthogonalCount == 1) {
            check(finishes[orthogonalStart].reason == "orthogonal-rejected")
        }
        check(
            starts.drop(invertedStart).map { it.stripPad to it.bicubic } ==
                listOf(basePad to true, expanded(4) to true).take(invertedCount),
        )
    }
    val crops = ArrayList<OcrSelectionDiagnostics.Event>(starts.size)
    for (index in starts.indices) {
        val attempt = line.filter { it.attemptIndex == index && it.type != EventType.LINE_END }
        val start = attempt.first()
        val finish = attempt.last()
        val axisAware = index in ordinaryCount until orthogonalStart
        val orthogonal = index in orthogonalStart until invertedStart
        val inverted = index >= invertedStart
        check(start.type == EventType.ATTEMPT_START && finish.type == EventType.ATTEMPT_END)
        check(start.stripPad != null && start.bicubic != null && finish.errorClass == null)
        check(finish.text != null && finish.direction in setOf("h", "v"))
        val crop = attempt.single { it.type == EventType.CROP }
        crops += crop
        check(attempt.indexOf(crop) == 1 && crop.stripPad == start.stripPad && crop.bicubic == start.bicubic)
        check(crop.direction == finish.direction && crop.quadSha256?.matches(Regex("[0-9a-f]{64}")) == true)
        val inferences = attempt.filter { it.type == EventType.INFER }
        val contexts = attempt.filter { it.type == EventType.CONTEXT }
        val terminals = attempt.filter { it.type == EventType.TERMINAL }
        when {
            crop.reason == "warp-null" -> {
                check(crop.stripWidth == null && crop.stripHeight == null)
                check(inferences.isEmpty() && contexts.isEmpty() && terminals.isEmpty() && attempt.size == 3)
                check(
                    finish.reason == when {
                        axisAware -> "axis-aware-rejected"
                        orthogonal -> "orthogonal-rejected"
                        inverted -> "polarity-rejected"
                        else -> "blank"
                    },
                )
                check(finish.accepted == false && finish.intentionallyKept == false && finish.text.orEmpty().isBlank())
                if (axisAware || orthogonal || inverted) check(finish.text == "" && finish.probabilityBits == null)
            }
            finish.intentionallyKept == true -> {
                check(
                    !axisAware && !orthogonal && !inverted && index == 0 && finish.accepted == false &&
                        finish.text.orEmpty().isBlank(),
                )
                check(crop.reason == "warped" && crop.stripWidth != null && crop.stripHeight != null)
                check(inferences.isEmpty() && contexts.isEmpty() && terminals.isEmpty() && attempt.size == 3)
                check(finish.reason == "ignored")
            }
            else -> {
                check(crop.reason == "warped" && crop.stripWidth?.let { it > 0 } == true)
                check(crop.stripHeight?.let { it > 0 } == true)
                check(contexts.size == 1 && terminals.size == 1 && inferences.isNotEmpty())
                val primary = inferences.single { it.role == OcrSelectionDiagnostics.InferRole.PRIMARY }
                val fallbacks = inferences.filter { it.role == OcrSelectionDiagnostics.InferRole.LEGACY_FALLBACK }
                val bodies = inferences.filter { it.role == OcrSelectionDiagnostics.InferRole.BODY }
                check(fallbacks.size <= 1 && bodies.size <= 1 && primary === inferences.first())
                check(inferences.all { it.reason == "completed" && it.errorClass == null && it.actualMargin != null })
                check(attempt.indexOf(primary) > attempt.indexOf(crop))
                val context = contexts.single()
                val terminal = terminals.single()
                check(attempt.indexOf(context) > attempt.indexOf(primary))
                check(fallbacks.all { attempt.indexOf(it) < attempt.indexOf(context) })
                check(
                    bodies.all {
                        attempt.indexOf(it) > attempt.indexOf(context) &&
                            attempt.indexOf(it) < attempt.indexOf(terminal)
                    },
                )
                check(attempt.indexOf(terminal) == attempt.lastIndex - 1)
                check(context.requestedMargin != null && context.actualMargin != null && context.selectedMargin != null)
                check(context.stemEvaluation != null && context.text != null && context.probabilityBits != null)
                val selected = inferences.single {
                    it.role != OcrSelectionDiagnostics.InferRole.BODY && it.actualMargin == context.selectedMargin
                }
                check(context.text == selected.text && context.probabilityBits == selected.probabilityBits)
                check(terminal.text != null && terminal.probabilityBits != null && terminal.reason != null)
                if (bodies.isNotEmpty()) {
                    check(terminal.bodyMode != null && terminal.bodyEnd != null && terminal.bodyText != null)
                    check(terminal.originalText != null)
                }
                check(finish.intentionallyKept == false)
                when {
                    axisAware -> {
                        check(finish.text == terminal.text && finish.probabilityBits == terminal.probabilityBits)
                        check(finish.reason in setOf("axis-aware-accepted", "axis-aware-rejected"))
                        check(finish.accepted == (finish.reason == "axis-aware-accepted"))
                        if (finish.reason == "axis-aware-accepted") {
                            val probability = Float.fromBits(checkNotNull(finish.probabilityBits))
                            check(finish.text.orEmpty().isNotBlank() && probability.isFinite() && probability >= 0.65f)
                        }
                    }
                    orthogonal -> {
                        check(finish.text == terminal.text && finish.probabilityBits == terminal.probabilityBits)
                        check(finish.reason in setOf("orthogonal-accepted", "orthogonal-rejected"))
                        check(finish.accepted == (finish.reason == "orthogonal-accepted"))
                        if (finish.reason == "orthogonal-accepted") {
                            val probability = Float.fromBits(checkNotNull(finish.probabilityBits))
                            check(finish.text.orEmpty().isNotBlank() && probability.isFinite() && probability >= 0.72f)
                        }
                    }
                    inverted -> {
                        check(
                            finish.accepted == false && finish.text == terminal.text &&
                                finish.probabilityBits == terminal.probabilityBits,
                        )
                        check(finish.reason in setOf("polarity-qualified-awaiting-agreement", "polarity-rejected"))
                        if (finish.reason == "polarity-qualified-awaiting-agreement") {
                            val probability = Float.fromBits(checkNotNull(finish.probabilityBits))
                            check(finish.text.orEmpty().isNotBlank() && probability.isFinite() && probability >= 0.99f)
                        }
                        // A rejected result may be nonblank/high-confidence when the configured
                        // threshold is higher. It must never become an accepted line through this check.
                    }
                    else -> {
                        check(finish.accepted == finish.text.orEmpty().isNotBlank())
                        check(finish.reason == if (finish.accepted == true) "accepted" else "blank")
                        if (finish.accepted == true) check(finish.text == terminal.text)
                    }
                }
                check(attempt.size == 5 + inferences.size)
            }
        }
    }
    if (axisAwareCount == 1) {
        val axisQuad = crops[ordinaryCount].quadSha256
        check(crops.take(ordinaryCount).none { it.quadSha256 == axisQuad })
    }
    if (orthogonalCount == 1) {
        check(crops[orthogonalStart].direction != crops[0].direction)
    }
    val ordinaryFinishes = finishes.take(ordinaryCount)
    check(
        ordinaryFinishes.dropLast(1).all {
            it.reason == "blank" && it.accepted == false && it.intentionallyKept == false
        },
    )
    val lastOrdinary = ordinaryFinishes.last()
    if (axisAwareCount == 1 && finishes[ordinaryCount].reason == "axis-aware-accepted") {
        check(orthogonalCount == 0 && invertedCount == 0)
        val axisFinish = finishes[ordinaryCount]
        check(end.reason == "axis-aware-recovery" && end.accepted == true && end.intentionallyKept == false)
        check(end.text == axisFinish.text && end.direction == axisFinish.direction)
        return
    }
    if (orthogonalCount == 1 && finishes[orthogonalStart].reason == "orthogonal-accepted") {
        check(invertedCount == 0)
        val orthoFinish = finishes[orthogonalStart]
        check(
            end.reason == "orthogonal-orientation-recovery" &&
                end.accepted == true && end.intentionallyKept == false,
        )
        check(end.text == orthoFinish.text && end.direction == orthoFinish.direction)
        return
    }
    if (invertedCount == 0) {
        check(end.text == lastOrdinary.text && end.direction == lastOrdinary.direction)
        when (lastOrdinary.reason) {
            "accepted" -> check(
                axisAwareCount == 0 && orthogonalCount == 0 && end.reason == "accepted" && end.accepted == true &&
                    end.intentionallyKept == false,
            )
            "ignored" -> check(
                axisAwareCount == 0 && orthogonalCount == 0 && end.reason == "ignored" && end.accepted == false &&
                    end.intentionallyKept == true,
            )
            else -> check(
                lastOrdinary.reason == "blank" && ordinaryCount == ordinaryPlan.size &&
                    end.reason == "exhausted" && end.accepted == false && end.intentionallyKept == false,
            )
        }
        return
    }
    val candidates = finishes.drop(invertedStart)
    check(
        candidates.first().reason == if (invertedCount == 1) {
            "polarity-rejected"
        } else {
            "polarity-qualified-awaiting-agreement"
        },
    )
    val agreement = invertedCount == 2 && candidates.all { it.reason == "polarity-qualified-awaiting-agreement" } &&
        candidates[0].text == candidates[1].text && candidates[0].direction == candidates[1].direction &&
        crops[invertedStart].quadSha256 != crops[invertedStart + 1].quadSha256
    if (agreement) {
        check(end.reason == "polarity-agreement" && end.accepted == true && end.intentionallyKept == false)
        check(end.text == candidates[0].text && end.direction == candidates[0].direction)
    } else {
        check(end.reason == "exhausted" && end.accepted == false && end.intentionallyKept == false)
        check(end.text == lastOrdinary.text && end.direction == lastOrdinary.direction)
    }
}
