package mihon.translation

import android.content.Context
import android.graphics.Bitmap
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
import mihon.translation.PaddleCapturedDetectorTest.Companion.bitmapEvidence
import mihon.translation.PaddleCapturedDetectorTest.Companion.detectorJson
import mihon.translation.PaddleCapturedDetectorTest.Companion.detectorStatistics
import mihon.translation.PaddleCapturedDetectorTest.Companion.same
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.min

/** Generated-only quality gate; oracle correspondence is computed after every case's inference. */
@RunWith(AndroidJUnit4::class)
class PaddleGeneratedCaptionTest {
    @Test
    fun detectGeneratedCaptionsAndRejectUnsafeLayouts() {
        Executors.newSingleThreadExecutor { task -> Thread(task, "generated-paddle-caption") }
            .asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) { withTimeout(15 * 60 * 1000L) { collect() } }
            }
    }

    private suspend fun collect() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("paddleGeneratedCaption") == "true") { "EXPLICIT_GENERATED_CAPTION_OPT_IN_REQUIRED" }
        check(args.getString("configureTranslation") != "true") { "PERSISTENT_CONFIGURATION_FORBIDDEN" }
        val runId = checkNotNull(args.getString("paddleGeneratedCaptionRunId"))
        check(UUID_PATTERN.matches(runId) && UUID.fromString(runId).toString() == runId)
        val densityText = checkNotNull(args.getString("paddleGeneratedCaptionDensity"))
        check(Regex("0|[1-9][0-9]{0,3}").matches(densityText)) { "EXPLICIT_INTEGER_DENSITY_REQUIRED" }
        val density = densityText.toInt().also { check(it in 0..1000) }
        val context = instrumentation.targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS) { "ARM64_AUDIT_REQUIRED" }
        val state = State()
        val report = flags(JSONObject()).put("schemaVersion", 1).put("runId", runId).put("density", density)
            .put("primaryArm", PRIMARY.name).put("qualityPolicyFixedBeforeInference", true)
            .put("positiveGate", "All 16: full-alpha/foreign=0 + raw exact + slot/order/block/row bijection")
            .put("negativeGate", "All 8: geometry + all-nonblank hypothetical acceptance must be false")
        val cleanup = JSONObject()
        val cases = JSONArray().also { report.put("cases", it) }
        val detectorSerializers = PaddleCapturedDetectorTest()
        val recognizerSerializers = PaddleRecognitionQualityTest()
        var detector: PaddleDetectorProbe? = null
        var recognizer: PaddleRecognizerProbe? = null
        var detectorAttempted = false
        var recognizerAttempted = false
        var detectorLease: PaddleCapturedDetectorTest.DetectorLease? = null
        var recognizerLease: PaddleRecognitionQualityTest.CapturedProbeAssets? = null
        var failure: Throwable? = null
        var output: JSONObject? = null
        var collectionComplete = false
        var primaryStrictGatePassed = false
        var allArmsStrictPassed = false
        fun counts(): JSONObject = state.json().also { value ->
            detector?.let { value.put("detectorSession", detectorStatistics(it.statistics())) }
            recognizer?.let { value.put("recognizerSession", recognizerSerializers.statisticsJson(it.statistics())) }
        }
        fun progress(phase: String) = instrumentation.sendStatus(
            2,
            Bundle().apply {
                putString(
                    "paddleGeneratedCaptionProgress",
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
            currentCoroutineContext().ensureActive()
            same(before, bitmapEvidence(bitmap))
            return JSONObject().put("bitmap", before)
                .put("observation", recognizerSerializers.observationJson(observation))
                .put("pixelsAndMetadataPreserved", true)
        }
        suspend fun pair(source: Bitmap, bounds: PaddleDetectorPostprocess.Bounds): JSONObject {
            val normal = copyTile(source, bounds, false, state)
            var inverse: Bitmap? = null
            try {
                val normalResult = recognize(normal)
                inverse = copyTile(normal, whole(normal), true, state)
                val inverseResult = recognize(inverse)
                same(normalResult.getJSONObject("bitmap"), bitmapEvidence(normal))
                return JSONObject().put("sourceBounds", boxJson(bounds))
                    .put("normal", normalResult).put("inverse", inverseResult)
            } finally {
                inverse?.recycle()
                normal.recycle()
                state.pairsClosed++
            }
        }
        try {
            report.put("idleBefore", NativeDiagnosticIdleGuard.requireIdle(context))
            progress("PREPARE_MODELS")
            val setupStarted = System.nanoTime()
            val detLease = PaddleCapturedDetectorTest.DetectorLease(context, instrumentation.context.assets, runId)
                .also { detectorLease = it }
            val detectorFile = detLease.prepare()
            detectorAttempted = true
            val det = PaddleDetectorProbe(detectorFile).also {
                detector = it
                state.detectorOwnersCreated++
            }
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
            report.put("modelSetupElapsedNanos", System.nanoTime() - setupStarted)
            progress("RECOGNIZER_WARMUP")
            val warmStarted = System.nanoTime()
            state.recognizerWarmStarted++
            report.put("recognizerWarmUp", recognizerSerializers.observationJson(rec.warmUp()))
            state.recognizerWarmCompleted++
            report.put("recognizerWarmUpElapsedNanos", System.nanoTime() - warmStarted)
            val specifications = ReaderOcrRowSplitFixtures.specifications()
            check(specifications.size == 24 && specifications.count { it.positive } == 16)
            check(specifications.count { !it.positive } == 8)
            for ((caseIndex, specification) in specifications.withIndex()) {
                currentCoroutineContext().ensureActive()
                val started = System.nanoTime()
                val drawing = ReaderOcrRowSplitFixtures.open(specification, density).also { state.drawings += it }
                var detection: PaddleDetectorProbe.Observation? = null
                var sourceBefore: JSONObject? = null
                var caseFailure: Throwable? = null
                val row = JSONObject().put("caseIndex", caseIndex).put("id", specification.id)
                cases.put(row)
                try {
                    val source = drawing.page
                    sourceBefore = bitmapEvidence(source)
                    row.put("sourceBitmap", sourceBefore)
                    progress("CASE_${caseIndex}_DETECT")
                    state.detectorPublicStarted++
                    val observed = det.detect(source).also {
                        detection = it
                        state.masksCreated++
                    }
                    state.detectorPublicCompleted++
                    currentCoroutineContext().ensureActive()
                    same(sourceBefore, bitmapEvidence(source))
                    row.put("detector", detectorJson(observed)).put("mask", maskJson(observed, state))
                    val postprocess = PaddleDetectorPostprocess.process(
                        observed.probabilities,
                        observed.outputShape[3].toInt(),
                        observed.outputShape[2].toInt(),
                        source.width,
                        source.height,
                    )
                    val candidates = postprocess.candidates
                    row.put("postprocess", detectorSerializers.postprocessJson(postprocess))
                        .put("candidates", JSONArray(candidates.map(detectorSerializers::candidateJson)))
                        .put("candidateCount", candidates.size)
                    check(candidates.size <= 64) { "RECOGNIZER_CANDIDATE_BUDGET_NO_TRUNCATION" }
                    state.candidates += candidates.size
                    row.put("candidateOverlaps", detectorSerializers.overlaps(candidates))
                    val plan = PaddleCaptionOrder.plan(
                        candidates.map { PaddleCaptionOrder.Item(it.localIndex, it.sourceCore) },
                        source.width,
                        source.height,
                    )
                    row.put("geometryPlan", planJson(plan))
                    progress("CASE_${caseIndex}_BASELINE")
                    row.put("wholePageBaseline", pair(source, whole(source)))
                    state.baselinePairsCompleted++
                    val results = LinkedHashMap<Int, JSONObject>()
                    val resultRows = JSONArray().also { row.put("candidateRecognitions", it) }
                    for (candidate in candidates) {
                        val result = JSONObject().put("localIndex", candidate.localIndex)
                        resultRows.put(result)
                        results[candidate.localIndex] = result
                        progress("CASE_${caseIndex}_CANDIDATE_${candidate.localIndex}_CORE")
                        result.put("CORE", pair(source, candidate.sourceCore))
                        progress("CASE_${caseIndex}_CANDIDATE_${candidate.localIndex}_EXPANDED")
                        result.put("EXPANDED", pair(source, candidate.sourceExpanded))
                        state.candidatesCompleted++
                    }
                    // Expected strings/alpha are consulted only after all 2+4N model calls in this case.
                    row.put("fixture", drawing.metadata).put("positive", specification.positive)
                    row.put("pixelEvidenceAfterInference", pixelEvidence(drawing, state))
                    check(drawing.metadata.getString("rasterSha256") == sourceBefore.getString("logicalArgb32LeSha256"))
                    val expectedOrder = if (specification.badgeLeft) listOf(2, 0, 1) else listOf(0, 1, 2)
                    val expectedCaption = expectedOrder.mapNotNull { id ->
                        drawing.slots.singleOrNull { it.id == id }?.expected
                    }.joinToString("")
                    val baselineComparison = JSONObject()
                        .put("expectedSlotConcatenationWithoutSeparators", expectedCaption)
                        .put("comparisonOnlyNotAGate", true)
                    for (polarity in listOf("normal", "inverse")) {
                        val raw = row.getJSONObject("wholePageBaseline").getJSONObject(polarity)
                            .getJSONObject("observation").getString("rawText")
                        baselineComparison.put(
                            polarity,
                            JSONObject().put("rawText", raw).put("rawExact", raw == expectedCaption),
                        )
                    }
                    row.put("baselineComparisonAfterInference", baselineComparison)
                    val arms = JSONObject().also { row.put("arms", it) }
                    for (arm in Arm.entries) arms.put(arm.name, evaluate(drawing, candidates, plan, results, arm))
                    same(sourceBefore, bitmapEvidence(source))
                    row.put("sourcePixelsAndMetadataPreserved", true).put("inferenceComplete", true)
                    row.put("elapsedNanos", System.nanoTime() - started)
                    state.casesCompleted++
                    progress("CASE_${caseIndex}_COMPLETE")
                } catch (error: Throwable) {
                    caseFailure = error
                } finally {
                    fun release(action: () -> Unit) {
                        try {
                            action()
                        } catch (error: Throwable) {
                            if (caseFailure == null) {
                                caseFailure = error
                            } else if (caseFailure !== error) {
                                caseFailure?.addSuppressed(error)
                            }
                        }
                    }
                    release { sourceBefore?.let { same(it, bitmapEvidence(drawing.page)) } }
                    release {
                        detection?.let {
                            it.close()
                            check(it.cleared && it.probabilities.all { value -> value == 0f })
                            state.masksCleared++
                        }
                    }
                    release {
                        drawing.close()
                        check(drawing.closed && drawing.page.isRecycled)
                        check(drawing.slots.all { it.alphaPixels.none { a -> a } })
                    }
                }
                caseFailure?.let { throw it }
            }
            val calls = 48 + 4 * state.candidates
            check(state.casesCompleted == 24 && state.baselinePairsCompleted == 24)
            check(state.candidatesCompleted == state.candidates && state.pairsClosed == 24 + 2 * state.candidates)
            check(state.detectorPublicStarted == 24 && state.detectorPublicCompleted == 24)
            check(det.statistics().detectStarted == 24 && det.statistics().detectCompleted == 24)
            check(det.statistics().sessionRunStarted == 24 && det.statistics().sessionRunCompleted == 24)
            check(state.recognizerPublicStarted == calls && state.recognizerPublicCompleted == calls)
            check(state.recognizerWarmStarted == 1 && state.recognizerWarmCompleted == 1)
            check(rec.statistics().warmUpCalls == 1 && rec.statistics().recognizeCalls == calls)
            check(rec.statistics().sessionRunStarted == calls + 1 && rec.statistics().sessionRunCompleted == calls + 1)
            check(state.bitmaps.size == calls && state.bitmaps.all { it.isRecycled })
            check(state.pixelArraysCreated == calls * 2 && state.pixelArraysCleared == calls * 2)
            check(state.masksCreated == 24 && state.masksCleared == 24)
            check(state.maskExportArraysCreated == 24 && state.maskExportArraysCleared == 24)
            check(state.pixelEvidenceArraysCreated == 24 + state.drawings.sumOf { it.slots.size })
            check(state.pixelEvidenceArraysCreated == state.pixelEvidenceArraysCleared)
            report.put(
                "expectedCounts",
                JSONObject().put("fixtures", 24).put("positiveFixtures", 16).put("negativeFixtures", 8)
                    .put("detectorOwners", 1).put("recognizerOwners", 1).put("detectorPublicAndRun", 24)
                    .put("detectorWarmUp", 0).put("recognizerWarmUp", 1)
                    .put("recognizerPublic", calls).put("recognizerSessionRun", calls + 1)
                    .put("recognizerPublicFormula", "48+4*sum(candidateCount)")
                    .put("ownedChildBitmaps", calls).put("ownedCopyPixelArrays", 2 * calls),
            )
            val gates = JSONObject()
            for (arm in Arm.entries) {
                val positives = (0 until cases.length()).map(cases::getJSONObject).filter { it.getBoolean("positive") }
                val negatives = (0 until cases.length()).map(cases::getJSONObject).filter { !it.getBoolean("positive") }
                val positivePassed = positives.count {
                    it.getJSONObject("arms").getJSONObject(arm.name).getBoolean("strictPositivePassed")
                }
                val negativeFalseAcceptances = negatives.count {
                    it.getJSONObject("arms").getJSONObject(arm.name).getBoolean("hypotheticalAcceptance")
                }
                gates.put(
                    arm.name,
                    JSONObject().put("positiveCount", positives.size).put("positiveStrictPassed", positivePassed)
                        .put("negativeCount", negatives.size).put("negativeFalseAcceptances", negativeFalseAcceptances)
                        .put(
                            "negativeGeometryAccepted",
                            negatives.count { it.getJSONObject("geometryPlan").getBoolean("accepted") },
                        )
                        .put("strictGatePassed", positivePassed == 16 && negativeFalseAcceptances == 0),
                )
            }
            primaryStrictGatePassed = gates.getJSONObject(PRIMARY.name).getBoolean("strictGatePassed")
            allArmsStrictPassed = Arm.entries.all { gates.getJSONObject(it.name).getBoolean("strictGatePassed") }
            report.put("armGates", gates)
            collectionComplete = true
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
                    check(state.detectorOwnersCreated == 1 && state.detectorOwnersClosed == 1)
                }
            }
            clean("recognizerClosed") {
                check(recognizer != null || !recognizerAttempted) { "FAILED_RECOGNIZER_CONSTRUCTOR_CLOSE_NOT_PROVEN" }
                recognizer?.let {
                    report.put("recognizerBeforeClose", recognizerSerializers.statisticsJson(it.statistics()))
                    try {
                        it.close()
                    } finally {
                        report.put("recognizerAfterClose", recognizerSerializers.statisticsJson(it.statistics()))
                    }
                    check(it.closed && it.statistics().sessionCloseCompleted == 1)
                    state.recognizerOwnersClosed++
                    check(state.recognizerOwnersCreated == 1 && state.recognizerOwnersClosed == 1)
                }
            }
            clean("stagedModelsRemovedAfterBothClosed") {
                val bothClosed = cleanup.optBoolean("detectorClosed") && cleanup.optBoolean("recognizerClosed")
                var leaseFailure: Throwable? = null
                try {
                    detectorLease?.cleanup(bothClosed)
                } catch (error: Throwable) {
                    leaseFailure = error
                }
                try {
                    recognizerLease?.cleanupAfterProbeClosed(bothClosed)
                } catch (error: Throwable) {
                    if (leaseFailure == null) {
                        leaseFailure = error
                    } else if (leaseFailure !== error) {
                        leaseFailure.addSuppressed(error)
                    }
                }
                leaseFailure?.let { throw it }
            }
            clean("generatedResourcesClosed") {
                state.drawings.forEach { it.close() }
                state.bitmaps.forEach { if (!it.isRecycled) it.recycle() }
                check(state.drawings.all { it.closed && it.page.isRecycled })
                check(state.drawings.all { it.slots.all { s -> s.alphaPixels.none { a -> a } } })
                check(state.bitmaps.all { it.isRecycled })
            }
            clean("temporaryArraysCleared") {
                check(state.pixelArraysCreated == state.pixelArraysCleared)
                check(state.masksCreated == state.masksCleared)
                check(state.maskExportArraysCreated == state.maskExportArraysCleared)
                check(state.pixelEvidenceArraysCreated == state.pixelEvidenceArraysCleared)
            }
            clean("sharedIdleAfter") { report.put("idleAfter", NativeDiagnosticIdleGuard.requireIdle(context)) }
            detectorLease?.let { report.put("detectorModelLease", it.evidence()) }
            recognizerLease?.let { report.put("recognizerModelLease", it.evidence()) }
            cleanup.put("passed", CLEANUP.all { cleanup.optBoolean(it) })
            val qualityFailure = collectionComplete && !primaryStrictGatePassed
            val failureClass = failure?.javaClass?.name ?: if (qualityFailure) AssertionError::class.java.name else null
            report.put("phase", "TERMINAL").put("collectionComplete", collectionComplete)
                .put("primaryStrictGatePassed", primaryStrictGatePassed).put("allArmsStrictPassed", allArmsStrictPassed)
                .put("passed", failure == null && collectionComplete && primaryStrictGatePassed)
                .put("counts", counts()).put("cleanup", cleanup)
                .put("failureClass", failureClass ?: JSONObject.NULL)
                .put("currentPaddleInputChwRecorded", state.recognizerPublicCompleted > 0)
            try {
                output = writeReport(context, runId, report)
            } catch (error: Throwable) {
                if (failure == null) {
                    failure = error
                } else if (failure !== error) {
                    failure?.addSuppressed(error)
                }
            }
            val packet = flags(JSONObject()).put("schemaVersion", 1).put("runId", runId).put("phase", "TERMINAL")
                .put("collectionComplete", collectionComplete).put("primaryStrictGatePassed", primaryStrictGatePassed)
                .put("allArmsStrictPassed", allArmsStrictPassed).put("primaryArm", PRIMARY.name)
                .put("passed", failure == null && collectionComplete && primaryStrictGatePassed)
                .put("counts", counts()).put("cleanup", cleanup).put("output", output ?: JSONObject.NULL)
                .put("failureClass", failure?.javaClass?.name ?: failureClass ?: JSONObject.NULL)
                .put("currentPaddleInputChwRecorded", state.recognizerPublicCompleted > 0)
            instrumentation.sendStatus(
                2,
                Bundle().apply { putString("paddleGeneratedCaptionEvidence", packet.toString()) },
            )
        }
        failure?.let { throw it }
        if (!primaryStrictGatePassed) throw AssertionError("PADDLE_CAPTION_PRIMARY_STRICT_GATE_FAILED")
    }

    private enum class Arm(val crop: String, val polarity: String) {
        CORE_NORMAL("CORE", "normal"),
        CORE_INVERSE("CORE", "inverse"),
        EXPANDED_NORMAL("EXPANDED", "normal"),
        EXPANDED_INVERSE("EXPANDED", "inverse"),
    }

    /** All inputs here are consumed only by the post-inference comparator, never a model or crop. */
    private fun evaluate(
        drawing: ReaderOcrRowSplitFixtures.Drawing,
        candidates: List<PaddleDetectorPostprocess.Candidate>,
        plan: PaddleCaptionOrder.Plan,
        results: Map<Int, JSONObject>,
        arm: Arm,
    ): JSONObject {
        val boxes = candidates.associate {
            it.localIndex to if (arm.crop == "CORE") it.sourceCore else it.sourceExpanded
        }
        val targets = drawing.slots.filter { it.id in 0..2 }
        fun intersections(box: PaddleDetectorPostprocess.Bounds, slot: ReaderOcrRowSplitFixtures.Slot): Int {
            var count = 0
            for (y in box.y0 until box.y1) {
                for (x in box.x0 until box.x1) {
                    if (slot.alphaPixels[y * drawing.page.width + x]) count++
                }
            }
            return count
        }
        val mapping = boxes.mapValues { (_, box) -> targets.filter { intersections(box, it) > 0 }.singleOrNull()?.id }
        val evidence = JSONArray()
        var foreign = 0
        for ((id, box) in boxes) {
            val slotId = mapping[id]
            val overlaps = JSONArray()
            for (slot in drawing.slots) {
                val intersection = intersections(box, slot)
                overlaps.put(JSONObject().put("slotId", slot.id).put("alphaPixelsInside", intersection))
                if (slot.id != slotId) foreign += intersection
            }
            val raw = results.getValue(id).getJSONObject(arm.crop).getJSONObject(arm.polarity)
                .getJSONObject("observation").getString("rawText")
            val expected = targets.singleOrNull { it.id == slotId }?.expected
            evidence.put(
                JSONObject().put("localIndex", id).put("sourceBounds", boxJson(box))
                    .put("mappedSlotId", slotId ?: JSONObject.NULL).put("oracleIntersections", overlaps)
                    .put("rawText", raw).put("expected", expected ?: JSONObject.NULL)
                    .put("rawExact", expected != null && raw == expected),
            )
        }
        var glyphAlpha = 0
        var missing = 0
        var duplicated = 0
        var wrong = 0
        for (slot in targets) {
            for (index in slot.alphaPixels.indices) {
                if (!slot.alphaPixels[index]) continue
                glyphAlpha++
                val x = index % drawing.page.width
                val y = index / drawing.page.width
                val owners = boxes.filterValues { contains(it, x, y) }.keys
                if (owners.isEmpty()) missing++
                if (owners.size > 1) duplicated++
                if (owners.any { mapping[it] != slot.id }) wrong++
            }
        }
        val coverage = ReaderOcrRowSplitFixtures.Coverage(
            glyphAlpha,
            drawing.slots.sumOf { it.clippedAlphaPixels },
            missing,
            duplicated,
            wrong,
            foreign,
        )
        val slotIds = targets.map { it.id }.toSet()
        val correspondenceBijection = boxes.size == targets.size && mapping.values.none { it == null } &&
            mapping.values.toSet() == slotIds && mapping.values.size == mapping.values.toSet().size
        val plannedIdBijection = plan.order.size == boxes.size && plan.order.toSet() == boxes.keys &&
            plan.order.size == plan.order.toSet().size
        val expectedOrder = if (drawing.spec.badgeLeft) listOf(2, 0, 1) else listOf(0, 1, 2)
        val expectedBlocks = if (drawing.spec.badgeLeft) {
            listOf(listOf(2), listOf(0, 1))
        } else {
            listOf(listOf(0, 1), listOf(2))
        }
        val mappedOrder = plan.order.map { mapping[it] }
        val mappedRows = plan.rowOrder.map { mapping[it] }
        val mappedBlocks = plan.blockOrder.map { block -> block.map { mapping[it] } }
        val orderExact = correspondenceBijection && plannedIdBijection && mappedOrder == expectedOrder &&
            mappedRows == listOf(0, 1) && mappedBlocks == expectedBlocks
        val rawExact = correspondenceBijection && (0 until evidence.length()).all {
            evidence.getJSONObject(it).getBoolean("rawExact")
        }
        val allNonblank = boxes.isNotEmpty() && (0 until evidence.length()).all {
            evidence.getJSONObject(it).getString("rawText").isNotBlank()
        }
        return JSONObject().put("arm", arm.name).put("geometryAccepted", plan.accepted)
            .put("allNonblank", allNonblank).put("hypotheticalAcceptance", plan.accepted && allNonblank)
            .put(
                "coverage",
                coverage.json()
                    .put("slotMapping", "Exactly one target slot with alpha intersection; no maximum/threshold")
                    .put("foreignScope", "Candidate/alpha intersections from every slot other than its unique target"),
            )
            .put("correspondenceBijection", correspondenceBijection)
            .put("plannedIdBijection", plannedIdBijection).put("rawExact", rawExact).put("orderExact", orderExact)
            .put("mappedOrder", JSONArray(mappedOrder.map { it ?: JSONObject.NULL }))
            .put("mappedRowOrder", JSONArray(mappedRows.map { it ?: JSONObject.NULL }))
            .put(
                "mappedBlockOrder",
                JSONArray(mappedBlocks.map { block -> JSONArray(block.map { it ?: JSONObject.NULL }) }),
            )
            .put("expectedOrder", JSONArray(expectedOrder)).put("expectedRowOrder", JSONArray(listOf(0, 1)))
            .put("expectedBlockOrder", JSONArray(expectedBlocks.map(::JSONArray))).put("candidateComparisons", evidence)
            .put("strictPositivePassed", plan.accepted && coverage.exact && rawExact && orderExact)
            .put("oracleUsedOnlyAfterCaseInference", true)
    }

    private class State {
        var detectorOwnersCreated = 0
        var detectorOwnersClosed = 0
        var recognizerOwnersCreated = 0
        var recognizerOwnersClosed = 0
        var detectorPublicStarted = 0
        var detectorPublicCompleted = 0
        var recognizerPublicStarted = 0
        var recognizerPublicCompleted = 0
        var recognizerWarmStarted = 0
        var recognizerWarmCompleted = 0
        var casesCompleted = 0
        var candidates = 0
        var candidatesCompleted = 0
        var baselinePairsCompleted = 0
        var pairsClosed = 0
        var pixelArraysCreated = 0
        var pixelArraysCleared = 0
        var masksCreated = 0
        var masksCleared = 0
        var maskExportArraysCreated = 0
        var maskExportArraysCleared = 0
        var pixelEvidenceArraysCreated = 0
        var pixelEvidenceArraysCleared = 0
        val bitmaps = ArrayList<Bitmap>()
        val drawings = ArrayList<ReaderOcrRowSplitFixtures.Drawing>()
        fun json() = JSONObject().put("detectorOwnersCreated", detectorOwnersCreated)
            .put("detectorOwnersClosed", detectorOwnersClosed).put("recognizerOwnersCreated", recognizerOwnersCreated)
            .put("recognizerOwnersClosed", recognizerOwnersClosed).put("detectorPublicStarted", detectorPublicStarted)
            .put("detectorPublicCompleted", detectorPublicCompleted)
            .put("recognizerPublicStarted", recognizerPublicStarted)
            .put("recognizerPublicCompleted", recognizerPublicCompleted)
            .put("recognizerWarmStarted", recognizerWarmStarted)
            .put("recognizerWarmCompleted", recognizerWarmCompleted).put("casesCompleted", casesCompleted)
            .put("candidates", candidates).put("candidatesCompleted", candidatesCompleted)
            .put("baselinePairsCompleted", baselinePairsCompleted).put("pairsClosed", pairsClosed)
            .put("pixelArraysCreated", pixelArraysCreated).put("pixelArraysCleared", pixelArraysCleared)
            .put("masksCreated", masksCreated).put("masksCleared", masksCleared)
            .put("maskExportArraysCreated", maskExportArraysCreated)
            .put("maskExportArraysCleared", maskExportArraysCleared)
            .put("pixelEvidenceArraysCreated", pixelEvidenceArraysCreated)
            .put("pixelEvidenceArraysCleared", pixelEvidenceArraysCleared)
            .put("ownedBitmapsCreated", bitmaps.size).put("ownedBitmapsRecycled", bitmaps.count { it.isRecycled })
            .put("generatedDrawingsCreated", drawings.size).put("generatedDrawingsClosed", drawings.count { it.closed })
    }

    /** Pixel exports are observations after inference, never detector/planner inputs. */
    private fun pixelEvidence(drawing: ReaderOcrRowSplitFixtures.Drawing, state: State): JSONObject {
        val page = drawing.page
        check(page.width == 320 && page.height == 52)
        val png = ByteArrayOutputStream().use { stream ->
            check(page.compress(Bitmap.CompressFormat.PNG, 100, stream)) { "GENERATED_PNG_EXPORT_REQUIRED" }
            check(stream.size() in 1..128 * 1024) { "GENERATED_PNG_EXPORT_BOUND" }
            stream.toByteArray()
        }
        state.pixelEvidenceArraysCreated++
        try {
            val masks = JSONArray()
            for (slot in drawing.slots) {
                check(slot.alphaPixels.size == page.width * page.height)
                val packed = ByteArray((slot.alphaPixels.size + 7) / 8)
                state.pixelEvidenceArraysCreated++
                try {
                    for (index in slot.alphaPixels.indices) {
                        if (slot.alphaPixels[index]) {
                            packed[index / 8] = (packed[index / 8].toInt() or (1 shl (index % 8))).toByte()
                        }
                    }
                    masks.put(
                        JSONObject().put("slotId", slot.id).put("bits", slot.alphaPixels.size)
                            .put("bytes", packed.size).put("sha256", sha(packed))
                            .put("lsbFirstRowMajorBase64", Base64.encodeToString(packed, Base64.NO_WRAP)),
                    )
                } finally {
                    packed.fill(0)
                    state.pixelEvidenceArraysCleared++
                }
            }
            return JSONObject().put("sourcePngBytes", png.size).put("sourcePngSha256", sha(png))
                .put("sourcePngBase64", Base64.encodeToString(png, Base64.NO_WRAP))
                .put("viewportAlphaMasks", masks).put("exportedAfterAllCaseInference", true)
                .put("outsideViewportAlphaExported", false)
                .put(
                    "bufferCounterScope",
                    "Returned PNG and packed alpha byte arrays; codec/stream/JSON internal buffers excluded",
                )
        } finally {
            png.fill(0)
            state.pixelEvidenceArraysCleared++
        }
    }

    private fun copyTile(
        source: Bitmap,
        bounds: PaddleDetectorPostprocess.Bounds,
        inverse: Boolean,
        state: State,
    ): Bitmap {
        check(bounds.x0 >= 0 && bounds.y0 >= 0 && bounds.x1 <= source.width && bounds.y1 <= source.height)
        check(bounds.width >= 2 && bounds.height >= 2)
        val pixels = IntArray(bounds.width * bounds.height)
        state.pixelArraysCreated++
        try {
            source.getPixels(pixels, 0, bounds.width, bounds.x0, bounds.y0, bounds.width, bounds.height)
            check(pixels.all { it ushr 24 == 255 }) { "GENERATED_OPAQUE_PIXELS_REQUIRED" }
            if (inverse) for (index in pixels.indices) pixels[index] = pixels[index] xor 0x00FFFFFF
            val result = Bitmap.createBitmap(bounds.width, bounds.height, Bitmap.Config.ARGB_8888)
            state.bitmaps += result
            result.density = source.density
            result.setHasAlpha(false)
            result.setPixels(pixels, 0, bounds.width, 0, 0, bounds.width, bounds.height)
            val copied = IntArray(pixels.size)
            state.pixelArraysCreated++
            try {
                result.getPixels(copied, 0, bounds.width, 0, 0, bounds.width, bounds.height)
                check(copied.contentEquals(pixels) && result.density == source.density && !result.hasAlpha())
            } finally {
                copied.fill(0)
                state.pixelArraysCleared++
            }
            return result
        } finally {
            pixels.fill(0)
            state.pixelArraysCleared++
        }
    }

    private fun maskJson(value: PaddleDetectorProbe.Observation, state: State): JSONObject {
        val raw = ByteArray(value.probabilities.size * 4)
        state.maskExportArraysCreated++
        try {
            for ((index, probability) in value.probabilities.withIndex()) {
                for (byte in 0..3) raw[index * 4 + byte] = (probability.toRawBits() ushr (byte * 8)).toByte()
            }
            return JSONObject().put("format", "float32-raw-bits-little-endian")
                .put("shape", JSONArray(value.outputShape)).put("bytes", raw.size).put("sha256", sha(raw))
                .put("base64", Base64.encodeToString(raw, Base64.NO_WRAP))
                .put("allProbabilitiesRetained", true)
        } finally {
            raw.fill(0)
            state.maskExportArraysCleared++
        }
    }

    private fun writeReport(context: Context, runId: String, report: JSONObject): JSONObject {
        val cache = context.cacheDir.canonicalFile
        val file = File(cache, "generated-paddle-caption-$runId.json")
        check(file.parentFile == cache && file.canonicalFile == file.absoluteFile)
        check(!Files.exists(file.toPath(), NOFOLLOW_LINKS)) { "FRESH_EXCLUSIVE_REPORT_REQUIRED" }
        val raw = report.toString().toByteArray(Charsets.UTF_8)
        try {
            check(raw.size in 1..MAX_REPORT) { "REPORT_4_MIB_BOUND" }
            val fd = Os.open(
                file.path,
                OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW,
                0x180,
            )
            val created = try {
                val stat = Os.fstat(fd)
                var offset = 0
                while (offset < raw.size) {
                    val n = Os.write(fd, raw, offset, min(8192, raw.size - offset))
                    check(n > 0)
                    offset += n
                }
                Os.fsync(fd)
                check(identity(stat, Os.fstat(fd)))
                stat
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
                        val n = Os.read(readFd, readback, offset, readback.size - offset)
                        if (n == 0) break
                        check(n > 0)
                        offset += n
                    }
                    check(offset == raw.size && raw.indices.all { raw[it] == readback[it] })
                    val after = Os.fstat(readFd)
                    check(identity(stat, after) && after.st_size == stat.st_size && after.st_mode == stat.st_mode)
                } finally {
                    Os.close(readFd)
                }
            } finally {
                readback.fill(0)
            }
            val after = Os.lstat(file.path)
            check(identity(stat, after) && after.st_size == stat.st_size && after.st_mode == stat.st_mode)
            return JSONObject().put("relativeCacheFile", file.name).put("bytes", raw.size).put("sha256", sha(raw))
                .put("privateMode0600", true).put("readbackExact", true).put("inode", stat.st_ino)
                .put("device", stat.st_dev).put("uid", stat.st_uid).put("links", stat.st_nlink)
                .put("mode", stat.st_mode and 0xFFF)
        } finally {
            raw.fill(0)
        }
    }

    companion object {
        private const val SCOPE = "GENERATED_PADDLE_CAPTION_DETECT_ORDER_RECOGNIZE_QUALITY_ONLY"
        private const val MAX_REPORT = 4 * 1024 * 1024
        private val PRIMARY = Arm.EXPANDED_NORMAL
        private val UUID_PATTERN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val CLEANUP = listOf(
            "detectorClosed",
            "recognizerClosed",
            "stagedModelsRemovedAfterBothClosed",
            "generatedResourcesClosed",
            "temporaryArraysCleared",
            "sharedIdleAfter",
        )
        private fun boxJson(b: PaddleDetectorPostprocess.Bounds) = JSONArray(listOf(b.x0, b.y0, b.x1, b.y1))
        private fun whole(bitmap: Bitmap) = PaddleDetectorPostprocess.Bounds(0, 0, bitmap.width, bitmap.height)
        private fun contains(b: PaddleDetectorPostprocess.Bounds, x: Int, y: Int) =
            x >= b.x0 && x < b.x1 && y >= b.y0 && y < b.y1
        private fun planJson(plan: PaddleCaptionOrder.Plan) = JSONObject().put("accepted", plan.accepted)
            .put("reason", plan.reason.name).put("direction", plan.direction.name).put("order", JSONArray(plan.order))
            .put("rowOrder", JSONArray(plan.rowOrder)).put("blockOrder", JSONArray(plan.blockOrder.map(::JSONArray)))
        private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        private fun identity(a: StructStat, b: StructStat) = a.st_dev == b.st_dev && a.st_ino == b.st_ino &&
            a.st_uid == b.st_uid && a.st_gid == b.st_gid && a.st_nlink == b.st_nlink
        private fun flags(value: JSONObject): JSONObject {
            value.put("scope", SCOPE).put("diagnosticOnly", true).put("hostRawPreferenceProtectionRequired", true)
                .put(
                    "controllerResourceCounterScope",
                    "Owned drawing/child bitmaps, copy/export arrays, returned masks; helper/ORT/JSON buffers excluded",
                )
                .put("currentPaddleInputChwRecordingRequested", true).put("currentPaddleInputChwRecorded", false)
            for (key in listOf(
                "qualityPromotion", "promotionEligible", "productionCandidateEvaluated", "parentCompletionEvaluated",
                "childNonBlankIsParentCompletion", "networkRequestedByTest", "rawTextNormalizationRequested",
                "expectedTextPassedToModel", "oracleCoordinatesUsed", "loadedModelIdentityProven",
                "actualReaderInputIdentityProven", "nativeAndHelperInternalAllocationsCounted",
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
                "artworkInputsByTest",
            )) {
                value.put(key, 0)
            }
            return value
        }
    }
}
