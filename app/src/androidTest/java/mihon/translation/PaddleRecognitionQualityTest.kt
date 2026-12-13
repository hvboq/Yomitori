package mihon.translation

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.crash.TraceLog
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import li.joye.yakuyomi.engine.AnalysisRgb
import li.joye.yakuyomi.engine.EngineTrace
import li.joye.yakuyomi.engine.InternalEngineApi
import li.joye.yakuyomi.engine.TextLine
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.floor

/** Recognition-only model and preprocessing comparison on generated inputs; no production backend. */
@OptIn(InternalEngineApi::class)
@RunWith(AndroidJUnit4::class)
class PaddleRecognitionQualityTest {
    @Test
    fun recognizeGeneratedFullGlyphControlsWithoutReaderInputs() {
        Executors.newSingleThreadExecutor { task -> Thread(task, "paddle-recognition-quality") }
            .asCoroutineDispatcher().use { dispatcher ->
                runBlocking(dispatcher) { withTimeout(15 * 60 * 1000L) { collect() } }
            }
    }

    private suspend fun collect() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        check(arguments.getString("paddleRecognitionQuality") == "true") { "EXPLICIT_PADDLE_QUALITY_OPT_IN_REQUIRED" }
        check(arguments.getString("configureTranslation") != "true") { "PERSISTENT_CONFIGURATION_FORBIDDEN" }
        val runId = checkNotNull(arguments.getString("paddleRecognitionQualityRunId"))
        check(UUID_PATTERN.matches(runId) && UUID.fromString(runId).toString() == runId)
        val densityArgument = checkNotNull(arguments.getString("paddleRecognitionQualityDensity"))
        check(densityArgument.matches(Regex("0|[1-9][0-9]{0,3}")))
        val density = densityArgument.toInt()
        check(density in 0..1000)
        val context = instrumentation.targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS) { "ARM64_AUDIT_REQUIRED" }
        val cache = context.cacheDir.canonicalFile
        val outputFile = File(cache, "paddle-recognition-quality-$runId.json")
        check(outputFile.parentFile == cache && outputFile.canonicalFile == outputFile.absoluteFile)
        check(!Files.exists(outputFile.toPath(), NOFOLLOW_LINKS)) { "FRESH_EXCLUSIVE_REPORT_REQUIRED" }
        val state = State()
        val cleanup = JSONObject()
        val report = JSONObject().put("schemaVersion", 1).put("runId", runId).put("scope", SCOPE)
            .put("diagnosticOnly", true).put("passed", false).put("collectionComplete", false)
            .put("densityArgument", density).put("densityWasNotNormalized", true)
            .put("productionCandidateEvaluated", false).put("oracleCoordinatesUsed", true)
            .put("promotionEligible", false).put("qualityPromotion", false).put("qualityImprovementProven", false)
            .put("functionalTranslationPassed", false).put("actualReaderUiExecuted", false)
            .put("networkRequestedByTest", false).put("settingsWritesRequestedByTest", 0).put("databaseCallsByTest", 0)
            .put("detectorCallsByTest", 0).put("llmCallsByTest", 0).put("ncnnOcrOwnersCreated", 0)
            .put("originalReaderOrArtworkInputsReadByTest", 0).put("readerTraceImportsByTest", 0)
            .put("rawTextNormalizationRequested", false).put("expectedTextPassedToModel", false)
            .put("rawPreferencesComparedByTest", false).put("hostRawPreferenceProtectionRequired", true)
            .put("loadedHistoricalModelIdentityProven", false).put("actualReaderInputIdentityProven", false)
            .put("loadedCurrentModelFileIdentityProven", false)
            .put("backendAndPreprocessingComparedTogether", true).put("runtimeOnlyCausalityProven", false)
            .put("speedBenchmark", false).put("jniHardKillImplemented", false)
            .put(
                "preprocessingPolicy",
                "BGR planar; bilinear resize to height48; " + "ceil width clamped16..1184; no trailing margin",
            )
            .put(
                "wordControlCropPolicy",
                "Known axis-aligned quad bbox plus fixed4px context; " + "independent of NCNN warp",
            )
            .put(
                "oracleControlPolicy",
                "B equals A when contained; otherwise X union full-alpha plus2px; " + "original Y retained",
            )
        var phase = "ADMISSION"
        var failure: Throwable? = null
        var probe: PaddleRecognizerProbe? = null
        var stage: File? = null
        var stageIdentity: StructStat? = null
        val staged = ArrayList<OwnedFile>()
        var modelsBefore: JSONObject? = null
        var collected = false
        var output: JSONObject? = null

        fun progress(next: String) {
            phase = next
            instrumentation.sendStatus(
                2,
                Bundle().apply {
                    putString(
                        "paddleRecognitionQualityProgress",
                        JSONObject().put("schemaVersion", 1).put("runId", runId)
                            .put("scope", SCOPE).put("phase", phase).put("counts", state.json()).toString(),
                    )
                },
            )
        }

        try {
            check(!TraceLog.isEnabled && EngineTrace.sink == null) { "GLOBAL_TRACE_MUST_REMAIN_DISABLED" }
            report.put("idleBefore", NativeDiagnosticIdleGuard.requireIdle(context))
            modelsBefore = fingerprintModels(context)
            report.put("modelsBefore", modelsBefore)
            val directory = File(cache, "paddle-recognition-quality-inputs-$runId")
            check(directory.parentFile == cache && directory.canonicalFile == directory.absoluteFile)
            check(!Files.exists(directory.toPath(), NOFOLLOW_LINKS)) { "FRESH_PRIVATE_STAGE_REQUIRED" }
            Os.mkdir(directory.path, OWNER_DIRECTORY)
            stage = directory
            val createdDirectory = Os.lstat(directory.path)
            check(OsConstants.S_ISDIR(createdDirectory.st_mode) && createdDirectory.st_uid == Process.myUid())
            stageIdentity = createdDirectory
            val createdPermissions = createdDirectory.st_mode and 0xFFF
            // mkdir can inherit the cache parent's setgid bit; clear it before staging any asset.
            check(createdPermissions == OWNER_DIRECTORY || createdPermissions == (OWNER_DIRECTORY or 0x400))
            Os.chmod(directory.path, OWNER_DIRECTORY)
            val preparedDirectory = directoryStat(directory)
            check(
                createdDirectory.st_dev == preparedDirectory.st_dev &&
                    createdDirectory.st_ino == preparedDirectory.st_ino &&
                    createdDirectory.st_uid == preparedDirectory.st_uid &&
                    createdDirectory.st_gid == preparedDirectory.st_gid &&
                    createdDirectory.st_nlink == preparedDirectory.st_nlink,
            )
            stageIdentity = preparedDirectory
            for (asset in ASSETS) stageAsset(instrumentation.context.assets, directory, asset, staged)
            report.put("stagedAssetsBefore", stagedSnapshot(staged))
            val manifestRaw = readOwned(staged.single { it.file.name == "manifest.json" })
            val manifest = try {
                JSONObject(manifestRaw.toString(Charsets.UTF_8))
            } finally {
                manifestRaw.fill(0)
            }
            check(manifest.getString("tier") == "small" && manifest.getString("recognizerSha256") == RECOGNIZER_SHA)
            check(manifest.getString("dictionarySha256") == DICTIONARY_SHA)
            val dictionaryRaw = readOwned(staged.single { it.file.name == "dictionary.txt" })
            val dictionary = try {
                dictionaryRaw.inputStream().bufferedReader(Charsets.UTF_8).use { input ->
                    input.readLines().map { Json.decodeFromString<String>(it) }
                }
            } finally {
                dictionaryRaw.fill(0)
            }
            check(dictionary.size == 18_709)
            val codePoints = dictionary.flatMap { it.codePoints().toArray().toList() }.toSet()
            report.put("dictionaryEntries", dictionary.size).put("dictionaryDistinctCodePoints", codePoints.size)
            val decoderChecks = PaddleRecognizerProbe.requireDecoderSelfCheck()
            check(decoderChecks == 4)
            report.put("decoderPureSelfChecks", decoderChecks)
            progress("PADDLE_RECOGNIZER_OWNER")
            val owner = PaddleRecognizerProbe(File(directory, "recognizer.onnx"), dictionary)
            probe = owner
            state.ownersCreated++
            currentCoroutineContext().ensureActive()
            state.warmUpStarted++
            val warm = owner.warmUp()
            state.warmUpCompleted++
            currentCoroutineContext().ensureActive()
            report.put("warmUpObservation", observationJson(warm)).put("warmUpExcludedFromRawExact40", true)
            evaluateFixtures(owner, density, codePoints, report, state, ::progress)
            check(state.layoutsCompleted == 24 && state.controlledLayouts == 6 && state.controlledSlots == 18)
            check(state.publicStarted == 40 && state.publicCompleted == 40 && state.wordCalls == 4)
            val stats = owner.statistics()
            check(stats.warmUpCalls == 1 && stats.recognizeCalls == 40)
            check(stats.sessionRunStarted == 41 && stats.sessionRunCompleted == 41)
            report.put("probeStatisticsBeforeClose", statisticsJson(stats))
            collected = true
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
            clean("probeClosed") {
                probe?.let {
                    it.close()
                    check(it.closed)
                    val stats = it.statistics()
                    check(stats.sessionCloseAttempts == 1 && stats.sessionCloseCompleted == 1 && stats.closed)
                    state.ownersClosed++
                    report.put("probeStatisticsAfterClose", statisticsJson(stats))
                }
                check(state.ownersCreated == state.ownersClosed)
            }
            clean("generatedResourcesClosed") {
                state.bitmaps.forEach { if (!it.isRecycled) it.recycle() }
                state.drawings.forEach { it.close() }
                check(
                    state.bitmaps.all { it.isRecycled } && state.drawings.all {
                        it.closed && it.page.isRecycled &&
                            it.slots.all { slot -> slot.alphaPixels.none { value -> value } }
                    },
                )
                check(state.arraysCreated == state.arraysCleared && state.plansCreated == state.plansCleared)
            }
            clean("stagedAssetsUnchanged") {
                val after = stagedSnapshot(staged)
                report.put("stagedAssetsAfter", after)
                report.optJSONObject("stagedAssetsBefore")?.let { before ->
                    check(staged.size == ASSETS.size)
                    sameJson(before, after)
                }
            }
            clean("stagedFilesRemoved") {
                check(cleanup.optBoolean("probeClosed")) {
                    "MODEL_FILES_MUST_REMAIN_UNTIL_SUCCESSFUL_SESSION_CLOSE"
                }
                for (owned in staged) {
                    check(sameIdentity(owned.identity, regularStat(owned.file, OWNER_FILE)))
                    Files.delete(owned.file.toPath())
                    check(!Files.exists(owned.file.toPath(), NOFOLLOW_LINKS))
                    state.stagedFilesRemoved++
                }
            }
            clean("stageDirectoryRemoved") {
                stage?.let {
                    val current = Os.lstat(it.path)
                    check(OsConstants.S_ISDIR(current.st_mode) && sameIdentity(checkNotNull(stageIdentity), current))
                    check(it.list()?.isEmpty() == true) { "ONLY_EMPTY_OWN_STAGE_CAN_BE_REMOVED" }
                    Files.delete(it.toPath())
                    check(!Files.exists(it.toPath(), NOFOLLOW_LINKS))
                }
            }
            clean("modelsUnchanged") {
                val after = fingerprintModels(context)
                report.put("modelsAfter", after)
                sameJson(checkNotNull(modelsBefore), after)
            }
            clean("sharedIdleAfter") {
                check(!TraceLog.isEnabled && EngineTrace.sink == null)
                report.put("idleAfter", NativeDiagnosticIdleGuard.requireIdle(context))
            }
            cleanup.put("passed", CLEANUP_KEYS.all { cleanup.optBoolean(it) })
            report.put("phase", "TERMINAL").put("passed", failure == null)
                .put(
                    "collectionComplete",
                    collected && failure == null,
                ).put("counts", state.json()).put("cleanup", cleanup)
                .put("rawExact40", state.rawExact).put(
                    "allRawExact40",
                    state.rawExact == 40 && state.publicCompleted == 40,
                )
                .put("failureClass", failure?.javaClass?.name ?: JSONObject.NULL)
            try {
                val bytes = report.toString().toByteArray(Charsets.UTF_8)
                try {
                    check(bytes.size in 1..MAX_OUTPUT_BYTES) { "BOUNDED_PADDLE_QUALITY_REPORT_REQUIRED" }
                    output = writeReport(outputFile, bytes)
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
            val packet = JSONObject().put(
                "schemaVersion",
                1,
            ).put("runId", runId).put("scope", SCOPE).put("phase", "TERMINAL")
                .put("passed", failure == null).put("collectionComplete", collected && failure == null)
                .put("counts", state.json()).put("cleanup", cleanup).put("rawExact40", state.rawExact)
                .put("allRawExact40", state.rawExact == 40 && state.publicCompleted == 40)
                .put("outputRetainedForHost", output != null).put(
                    "outputRelativeCacheFile",
                    output?.getString("name") ?: JSONObject.NULL,
                )
                .put("outputBytes", output?.getInt("bytes") ?: JSONObject.NULL)
                .put("outputSha256", output?.getString("sha256") ?: JSONObject.NULL)
                .put(
                    "productionCandidateEvaluated",
                    false,
                ).put("oracleCoordinatesUsed", true).put("qualityPromotion", false)
                .put(
                    "promotionEligible",
                    false,
                ).put("functionalTranslationPassed", false).put("actualReaderUiExecuted", false)
                .put(
                    "networkRequestedByTest",
                    false,
                ).put("settingsWritesRequestedByTest", 0).put("databaseCallsByTest", 0)
                .put("ncnnOcrOwnersCreated", 0).put("runtimeOnlyCausalityProven", false).put("speedBenchmark", false)
                .put("failureClass", failure?.javaClass?.name ?: JSONObject.NULL)
            instrumentation.sendStatus(
                2,
                Bundle().apply {
                    putString("paddleRecognitionQualityEvidence", packet.toString())
                },
            )
        }
        failure?.let { throw it }
    }

    private suspend fun evaluateFixtures(
        probe: PaddleRecognizerProbe,
        density: Int,
        dictionaryCodePoints: Set<Int>,
        report: JSONObject,
        state: State,
        progress: (String) -> Unit,
    ) {
        val specifications = ReaderOcrRowSplitFixtures.specifications()
        val results = JSONArray()
        report.put(
            "declaredSpecifications",
            JSONArray(
                specifications.map {
                    it.json()
                },
            ),
        ).put("generatedResults", results)
        for ((index, specification) in specifications.withIndex()) {
            currentCoroutineContext().ensureActive()
            progress("PADDLE_LAYOUT_$index")
            val drawing = ReaderOcrRowSplitFixtures.open(specification, density)
            state.drawings += drawing
            try {
                val before = bitmapEvidence(drawing.page)
                check(before.getString("logicalArgb32LeSha256") == drawing.metadata.getString("rasterSha256"))
                val row = JSONObject().put("layout", drawing.metadata).put("inputOriginalBitmap", before)
                    .put("inputOriginalSha256", before.getString("logicalArgb32LeSha256")).put("slots", JSONArray())
                    .put("controlled", false)
                results.put(row)
                val pixels = pixels(drawing.page, state)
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
                            state.controlledLayouts++
                            row.put("controlled", true)
                            for (group in plan.groups) {
                                val slot = drawing.slots.single { it.id == group.id }
                                val expected = checkNotNull(slot.expected)
                                val (control, alpha) = fullGlyphBounds(drawing, slot, group.cellBounds)
                                val slotRow = JSONObject().put("slotId", group.id).put("kind", group.kind.name)
                                    .put(
                                        "baselineSourceCell",
                                        boundsJson(group.cellBounds),
                                    ).put("fullGlyphSourceCell", boundsJson(control))
                                    .put(
                                        "alphaEvidence",
                                        alpha,
                                    ).put("inputBoundsUnchanged", control == group.cellBounds)
                                    .put("expectedRawText", expected)
                                row.getJSONArray("slots").put(slotRow)
                                for ((label, bounds) in listOf("A" to group.cellBounds, "B" to control)) {
                                    val tile = copyTile(drawing.page, pixels, bounds, true, state)
                                    try {
                                        val call = recognize(probe, tile, expected, dictionaryCodePoints, state)
                                        call.put(
                                            "sourceCell",
                                            boundsJson(bounds),
                                        ).put("inputSourceQuadFloatBits", wholeTileBits(tile))
                                            .put("inputDetectorScoreBits", 0.875f.toRawBits())
                                            .put("sourceQuadIsCropCoordinateMetadataOnly", true)
                                        slotRow.put(label, call)
                                        if (label == "A") state.baselineCalls++ else state.fullGlyphCalls++
                                    } finally {
                                        tile.recycle()
                                    }
                                }
                                val a = slotRow.getJSONObject("A")
                                val b = slotRow.getJSONObject("B")
                                if (control == group.cellBounds) {
                                    sameJson(a.getJSONObject("tileBitmap"), b.getJSONObject("tileBitmap"))
                                    check(
                                        a.getJSONObject("recognition").getString("chwSha256") ==
                                            b.getJSONObject("recognition").getString("chwSha256"),
                                    )
                                    state.unchangedInputSlots++
                                } else {
                                    state.extendedXSlots++
                                }
                                state.controlledSlots++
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
            } finally {
                drawing.close()
            }
        }
        progress("PADDLE_WORD_CONTROLS")
        val words = ReaderOcrRowSplitFixtures.openWordControls(density)
        state.bitmaps += words.page
        val before = bitmapEvidence(words.page)
        val values = JSONArray()
        report.put("wordControls", JSONObject().put("inputOriginalBitmap", before).put("calls", values))
        try {
            val source = pixels(words.page, state)
            try {
                for ((index, line) in words.lines.withIndex()) {
                    val bounds = ReaderOcrRowSplitPlanner.Bounds(
                        (floor(line.quad.minOf { it.x }).toInt() - 4).coerceAtLeast(0),
                        (floor(line.quad.minOf { it.y }).toInt() - 4).coerceAtLeast(0),
                        (ceil(line.quad.maxOf { it.x }).toInt() + 4).coerceAtMost(words.page.width),
                        (ceil(line.quad.maxOf { it.y }).toInt() + 4).coerceAtMost(words.page.height),
                    )
                    val tile = copyTile(words.page, source, bounds, false, state)
                    try {
                        values.put(
                            recognize(probe, tile, words.expected[index], dictionaryCodePoints, state)
                                .put(
                                    "sourceCell",
                                    boundsJson(bounds),
                                ).put("sourceQuadFloatBits", JSONArray(geometryBits(line)))
                                .put("expectedRawText", words.expected[index]).put("wordIndex", index),
                        )
                        state.wordCalls++
                    } finally {
                        tile.recycle()
                    }
                }
            } finally {
                source.fill(0)
                state.arraysCleared++
            }
            sameJson(before, bitmapEvidence(words.page))
            report.getJSONObject("wordControls").put("originalRasterPreserved", true)
        } finally {
            words.page.recycle()
        }
    }

    private suspend fun recognize(
        probe: PaddleRecognizerProbe,
        tile: Bitmap,
        expected: String,
        dictionaryCodePoints: Set<Int>,
        state: State,
    ): JSONObject {
        currentCoroutineContext().ensureActive()
        val before = bitmapEvidence(tile)
        state.publicStarted++
        val started = System.nanoTime()
        val observation = probe.recognize(tile)
        val elapsed = System.nanoTime() - started
        state.publicCompleted++
        currentCoroutineContext().ensureActive()
        sameJson(before, bitmapEvidence(tile))
        check(
            observation.sourceWidth == tile.width && observation.sourceHeight == tile.height &&
                observation.sourceDensity == tile.density,
        )
        val exact = observation.rawText == expected
        if (exact) state.rawExact++
        val expectedCodePoints = expected.codePoints().toArray()
        return JSONObject().put("callOrdinal", state.publicCompleted).put("tileBitmap", before)
            .put("recognition", observationJson(observation)).put("rawExact", exact).put("callElapsedNanos", elapsed)
            .put("expectedCodePointCount", expectedCodePoints.size)
            .put("expectedCodePointsOutsideDictionary", expectedCodePoints.count { it !in dictionaryCodePoints })
            .put("bitmapAndSourceGeometryPreserved", true)
    }

    private fun fullGlyphBounds(
        drawing: ReaderOcrRowSplitFixtures.Drawing,
        slot: ReaderOcrRowSplitFixtures.Slot,
        baseline: ReaderOcrRowSplitPlanner.Bounds,
    ): Pair<ReaderOcrRowSplitPlanner.Bounds, JSONObject> {
        check(slot.clippedAlphaPixels == 0)
        var left = drawing.page.width
        var top = drawing.page.height
        var right = 0
        var bottom = 0
        var total = 0
        var missing = 0
        var verticalMissing = 0
        for (index in slot.alphaPixels.indices) {
            if (!slot.alphaPixels[index]) continue
            val x = index % drawing.page.width
            val y = index / drawing.page.width
            left = minOf(left, x)
            top = minOf(top, y)
            right = maxOf(right, x + 1)
            bottom = maxOf(bottom, y + 1)
            total++
            if (!contains(baseline, x, y)) missing++
            if (y < baseline.top || y >= baseline.bottomExclusive) verticalMissing++
        }
        check(total > 0 && verticalMissing == 0) { "X_ONLY_ORACLE_REQUIRES_COMPLETE_VERTICAL_ALPHA" }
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
        check(control.left >= 0 && control.rightExclusive <= drawing.page.width)
        var controlMissing = 0
        var foreignA = 0
        var foreignB = 0
        for (other in drawing.slots) {
            for (index in other.alphaPixels.indices) {
                if (!other.alphaPixels[index]) continue
                val x = index % drawing.page.width
                val y = index / drawing.page.width
                if (other.id == slot.id) {
                    if (!contains(control, x, y)) controlMissing++
                } else {
                    if (contains(baseline, x, y)) foreignA++
                    if (contains(control, x, y)) foreignB++
                }
            }
        }
        check(controlMissing == 0 && foreignA == 0 && foreignB == 0)
        check(control.top == baseline.top && control.bottomExclusive == baseline.bottomExclusive)
        return control to JSONObject().put("targetFullAlphaBounds", boundsJson(full)).put("targetAlphaPixels", total)
            .put("baselineMissingTargetAlphaPixels", missing).put("controlMissingTargetAlphaPixels", controlMissing)
            .put(
                "clippedTargetAlphaPixels",
                slot.clippedAlphaPixels,
            ).put("baselineVerticalMissingAlphaPixels", verticalMissing)
            .put("baselineForeignAlphaPixels", foreignA).put("controlForeignAlphaPixels", foreignB)
            .put("baselineAlphaCoverageExact", missing == 0).put("controlAlphaCoverageExact", true)
    }

    private fun pixels(bitmap: Bitmap, state: State): IntArray {
        val result = IntArray(bitmap.width * bitmap.height)
        state.arraysCreated++
        try {
            AnalysisRgb.acquire(bitmap).use {
                it.bitmap.getPixels(result, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            }
            check(result.all { it ushr 24 == 255 })
            return result
        } catch (error: Throwable) {
            result.fill(0)
            state.arraysCleared++
            throw error
        }
    }

    private fun copyTile(
        page: Bitmap,
        source: IntArray,
        bounds: ReaderOcrRowSplitPlanner.Bounds,
        invert: Boolean,
        state: State,
    ): Bitmap {
        check(
            bounds.left >= 0 && bounds.top >= 0 && bounds.rightExclusive <= page.width &&
                bounds.bottomExclusive <= page.height,
        )
        check(bounds.width >= 2 && bounds.height >= 2)
        val values = IntArray(bounds.width * bounds.height)
        state.arraysCreated++
        var tile: Bitmap? = null
        var transferred = false
        try {
            for (y in 0 until bounds.height) {
                for (x in 0 until bounds.width) {
                    val value = source[(bounds.top + y) * page.width + bounds.left + x]
                    values[y * bounds.width + x] = if (invert) value xor 0x00FFFFFF else value
                }
            }
            val owned = Bitmap.createBitmap(bounds.width, bounds.height, Bitmap.Config.ARGB_8888)
            tile = owned
            state.bitmaps += owned
            owned.density = page.density
            owned.setHasAlpha(false)
            owned.setPixels(values, 0, bounds.width, 0, 0, bounds.width, bounds.height)
            return owned.also { transferred = true }
        } finally {
            values.fill(0)
            state.arraysCleared++
            if (!transferred) tile?.recycle()
        }
    }

    internal fun observationJson(value: PaddleRecognizerProbe.Observation): JSONObject {
        check(value.score.isFinite() && value.probabilityMin.isFinite() && value.probabilityMax.isFinite())
        return JSONObject().put("rawText", value.rawText).put("scoreBits", value.score.toRawBits())
            .put("inputWidth", value.inputWidth).put("inputHeight", value.inputHeight).put("chwSha256", value.chwSha256)
            .put("outputShape", JSONArray(value.outputShape)).put("decodedTokenCount", value.decodedTokenCount)
            .put(
                "probabilityMinBits",
                value.probabilityMin.toRawBits(),
            ).put("probabilityMaxBits", value.probabilityMax.toRawBits())
            .put("runOrdinal", value.runOrdinal).put("runElapsedNanos", value.runElapsedNanos)
            .put(
                "sourceWidth",
                value.sourceWidth,
            ).put("sourceHeight", value.sourceHeight).put("sourceDensity", value.sourceDensity)
            .put(
                "declaredInputShape",
                JSONArray(value.declaredInputShape),
            ).put("declaredOutputShape", JSONArray(value.declaredOutputShape))
            .put("inputDtype", value.inputDtype).put("outputDtype", value.outputDtype)
            .put(
                "requestedIntraThreads",
                value.requestedIntraThreads,
            ).put("requestedInterThreads", value.requestedInterThreads)
            .put("requestedProvider", value.requestedProvider).put("actualCpuAffinityMeasured", false)
            .put("requestedOptionsProveActualExecutionPlacement", value.requestedOptionsProveActualExecutionPlacement)
    }

    internal fun statisticsJson(value: PaddleRecognizerProbe.Statistics) = JSONObject()
        .put("warmUpCalls", value.warmUpCalls).put("recognizeCalls", value.recognizeCalls)
        .put("sessionRunStarted", value.sessionRunStarted).put("sessionRunCompleted", value.sessionRunCompleted)
        .put(
            "sessionCloseAttempts",
            value.sessionCloseAttempts,
        ).put("sessionCloseCompleted", value.sessionCloseCompleted)
        .put("closingRequested", value.closingRequested).put("closed", value.closed)

    private class State {
        var ownersCreated = 0
        var ownersClosed = 0
        var warmUpStarted = 0
        var warmUpCompleted = 0
        var publicStarted = 0
        var publicCompleted = 0
        var rawExact = 0
        var layoutsCompleted = 0
        var controlledLayouts = 0
        var controlledSlots = 0
        var baselineCalls = 0
        var fullGlyphCalls = 0
        var wordCalls = 0
        var unchangedInputSlots = 0
        var extendedXSlots = 0
        var arraysCreated = 0
        var arraysCleared = 0
        var plansCreated = 0
        var plansCleared = 0
        var stagedFilesRemoved = 0
        val bitmaps = ArrayList<Bitmap>()
        val drawings = ArrayList<ReaderOcrRowSplitFixtures.Drawing>()
        fun json() = JSONObject().put("ownersCreated", ownersCreated).put("ownersClosed", ownersClosed)
            .put("warmUpStarted", warmUpStarted).put("warmUpCompleted", warmUpCompleted)
            .put("publicStarted", publicStarted).put("publicCompleted", publicCompleted).put("rawExact", rawExact)
            .put(
                "layoutsCompleted",
                layoutsCompleted,
            ).put("controlledLayouts", controlledLayouts).put("controlledSlots", controlledSlots)
            .put("baselineCalls", baselineCalls).put("fullGlyphCalls", fullGlyphCalls).put("wordCalls", wordCalls)
            .put("unchangedInputSlots", unchangedInputSlots).put("extendedXSlots", extendedXSlots)
            .put("ownedPixelArraysCreated", arraysCreated).put("ownedPixelArraysCleared", arraysCleared)
            .put("plansCreated", plansCreated).put("plansCleared", plansCleared)
            .put("ownedBitmapsCreated", bitmaps.size).put("ownedBitmapsRecycled", bitmaps.count { it.isRecycled })
            .put("generatedDrawingsCreated", drawings.size).put("generatedDrawingsClosed", drawings.count { it.closed })
            .put("stagedFilesRemoved", stagedFilesRemoved)
    }

    /** Assets only: the caller owns the probe and must verify its successful close before removal. */
    internal class CapturedProbeAssets internal constructor(
        private val context: Context,
        private val assets: AssetManager,
        private val runId: String,
    ) {
        internal data class Prepared(val modelFile: File, val dictionary: List<String>, val beforeSnapshot: JSONObject)

        private val helper = PaddleRecognitionQualityTest()
        private val owned = ArrayList<OwnedFile>()
        private var stage: File? = null
        private var stageIdentity: StructStat? = null
        private var before: JSONObject? = null
        private var after: JSONObject? = null
        private var prepareAttempted = false
        private var prepared = false
        private var cleanupAttempted = false
        private var removedFiles = 0
        private var directoryRemoved = false
        private val cleanup = JSONObject()

        fun prepare(): Prepared {
            check(!prepareAttempted && !cleanupAttempted) { "CAPTURED_ASSET_PREPARE_ONCE_REQUIRED" }
            prepareAttempted = true
            check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
            check(UUID_PATTERN.matches(runId) && UUID.fromString(runId).toString() == runId)
            val cache = context.cacheDir.canonicalFile
            val directory = File(cache, "paddle-captured-quad-inputs-$runId")
            check(directory.parentFile == cache && directory.canonicalFile == directory.absoluteFile)
            check(!Files.exists(directory.toPath(), NOFOLLOW_LINKS)) { "FRESH_PRIVATE_STAGE_REQUIRED" }
            Os.mkdir(directory.path, OWNER_DIRECTORY)
            stage = directory
            val created = Os.lstat(directory.path)
            check(OsConstants.S_ISDIR(created.st_mode) && created.st_uid == Process.myUid())
            stageIdentity = created
            val permissions = created.st_mode and 0xFFF
            check(permissions == OWNER_DIRECTORY || permissions == (OWNER_DIRECTORY or 0x400))
            Os.chmod(directory.path, OWNER_DIRECTORY)
            val ready = helper.directoryStat(directory)
            check(
                created.st_dev == ready.st_dev && created.st_ino == ready.st_ino &&
                    created.st_uid == ready.st_uid && created.st_gid == ready.st_gid &&
                    created.st_nlink == ready.st_nlink,
            )
            stageIdentity = ready
            for (asset in ASSETS) helper.stageAsset(assets, directory, asset, owned)
            val snapshot = helper.stagedSnapshot(owned)
            before = snapshot
            val manifestRaw = helper.readOwned(owned.single { it.file.name == "manifest.json" })
            val manifest = try {
                JSONObject(manifestRaw.toString(Charsets.UTF_8))
            } finally {
                manifestRaw.fill(0)
            }
            check(manifest.getString("tier") == "small" && manifest.getString("recognizerSha256") == RECOGNIZER_SHA)
            check(manifest.getString("dictionarySha256") == DICTIONARY_SHA)
            val dictionaryRaw = helper.readOwned(owned.single { it.file.name == "dictionary.txt" })
            val dictionary = try {
                dictionaryRaw.inputStream().bufferedReader(Charsets.UTF_8).use { input ->
                    input.readLines().map { Json.decodeFromString<String>(it) }
                }
            } finally {
                dictionaryRaw.fill(0)
            }
            check(dictionary.size == 18_709)
            prepared = true
            return Prepared(File(directory, "recognizer.onnx"), dictionary, JSONObject(snapshot.toString()))
        }

        /** False retains model files. Any cleanup failure is observable through evidence and thrown. */
        fun cleanupAfterProbeClosed(probeClosed: Boolean): JSONObject {
            check(!cleanupAttempted) { "CAPTURED_ASSET_CLEANUP_ONCE_REQUIRED" }
            cleanupAttempted = true
            cleanup.put("probeClosedBeforeRemoval", probeClosed)
            var failure: Throwable? = null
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
            clean("stagedAssetsUnchanged") {
                val snapshot = helper.stagedSnapshot(owned)
                after = snapshot
                before?.let {
                    check(owned.size == ASSETS.size)
                    helper.sameJson(it, snapshot)
                }
            }
            clean("stagedFilesRemoved") {
                check(probeClosed) { "MODEL_FILES_MUST_REMAIN_UNTIL_SUCCESSFUL_SESSION_CLOSE" }
                var fileFailure: Throwable? = null
                for (file in owned) {
                    try {
                        check(helper.sameIdentity(file.identity, helper.regularStat(file.file, OWNER_FILE)))
                        Files.delete(file.file.toPath())
                        check(!Files.exists(file.file.toPath(), NOFOLLOW_LINKS))
                        removedFiles++
                    } catch (error: Throwable) {
                        if (fileFailure == null) {
                            fileFailure = error
                        } else if (fileFailure !== error) {
                            fileFailure?.addSuppressed(error)
                        }
                    }
                }
                fileFailure?.let { throw it }
            }
            clean("stageDirectoryRemoved") {
                stage?.let {
                    val current = Os.lstat(it.path)
                    check(
                        OsConstants.S_ISDIR(current.st_mode) &&
                            helper.sameIdentity(checkNotNull(stageIdentity), current),
                    )
                    check(it.list()?.isEmpty() == true) { "ONLY_EMPTY_OWN_STAGE_CAN_BE_REMOVED" }
                    Files.delete(it.toPath())
                    check(!Files.exists(it.toPath(), NOFOLLOW_LINKS))
                    directoryRemoved = true
                }
            }
            cleanup.put(
                "passed",
                listOf("stagedAssetsUnchanged", "stagedFilesRemoved", "stageDirectoryRemoved").all {
                    cleanup.optBoolean(it)
                },
            )
            failure?.let { throw it }
            return evidence()
        }

        fun evidence(): JSONObject = JSONObject().put("prepareAttempted", prepareAttempted).put("prepared", prepared)
            .put("passed", cleanup.optBoolean("passed"))
            .put("stagedFilesCreated", owned.size).put("stagedFilesRemoved", removedFiles)
            .put("stageDirectoryCreated", stage != null).put("stageDirectoryRemoved", directoryRemoved)
            .put("stageDirectoryIdentity", stageIdentity?.let { helper.identityJson(it) } ?: JSONObject.NULL)
            .put("stagedAssetsBefore", before?.let { JSONObject(it.toString()) } ?: JSONObject.NULL)
            .put("stagedAssetsAfter", after?.let { JSONObject(it.toString()) } ?: JSONObject.NULL)
            .put("cleanup", JSONObject(cleanup.toString()))
    }

    private data class Asset(val name: String, val bytes: Long, val sha256: String)
    private data class OwnedFile(val file: File, val identity: StructStat, val asset: Asset)

    private fun stageAsset(assets: AssetManager, directory: File, asset: Asset, owners: MutableList<OwnedFile>) {
        check(ASSETS.sumOf { it.bytes } <= MAX_STAGE_BYTES)
        val file = File(directory, asset.name)
        check(file.parentFile == directory && file.canonicalFile == file.absoluteFile)
        val fd = Os.open(
            file.path,
            OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW,
            OWNER_FILE,
        )
        try {
            val identity = Os.fstat(fd)
            check(sameIdentity(identity, regularStat(file, OWNER_FILE)))
            owners += OwnedFile(file, identity, asset)
            val buffer = ByteArray(IO_BYTES)
            try {
                var count = 0L
                assets.open("paddle/small/${asset.name}").use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        check(read > 0 && count + read <= asset.bytes)
                        var offset = 0
                        while (offset < read) {
                            val wrote = Os.write(fd, buffer, offset, read - offset)
                            check(wrote > 0)
                            offset += wrote
                        }
                        count += read
                    }
                }
                check(count == asset.bytes)
                Os.fsync(fd)
                check(sameIdentity(identity, Os.fstat(fd)))
            } finally {
                buffer.fill(0)
            }
        } finally {
            Os.close(fd)
        }
        val fact = fingerprint(file, MAX_STAGE_BYTES, OWNER_FILE)
        check(fact.getLong("bytes") == asset.bytes && fact.getString("sha256") == asset.sha256)
    }

    private fun readOwned(owned: OwnedFile): ByteArray {
        check(owned.asset.bytes <= 128 * 1024)
        val before = regularStat(owned.file, OWNER_FILE)
        check(sameIdentity(owned.identity, before) && before.st_size == owned.asset.bytes)
        val bytes = ByteArray(owned.asset.bytes.toInt())
        val fd = Os.open(owned.file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
        var complete = false
        try {
            check(sameIdentity(owned.identity, Os.fstat(fd)))
            var offset = 0
            while (offset < bytes.size) {
                val read = Os.read(fd, bytes, offset, bytes.size - offset)
                check(read > 0)
                offset += read
            }
            val after = regularStat(owned.file, OWNER_FILE)
            check(
                sameIdentity(owned.identity, after) && after.st_size == owned.asset.bytes &&
                    Os.fstat(fd).st_size == owned.asset.bytes,
            )
            check(sha(bytes) == owned.asset.sha256)
            complete = true
            return bytes
        } finally {
            Os.close(fd)
            if (!complete) bytes.fill(0)
        }
    }

    private fun stagedSnapshot(owners: List<OwnedFile>) = JSONObject().put(
        "files",
        JSONArray(
            owners.map { owned ->
                check(sameIdentity(owned.identity, regularStat(owned.file, OWNER_FILE)))
                fingerprint(owned.file, MAX_STAGE_BYTES, OWNER_FILE).also {
                    check(it.getLong("bytes") == owned.asset.bytes && it.getString("sha256") == owned.asset.sha256)
                }
            },
        ),
    )

    private fun fingerprintModels(context: Context): JSONObject {
        val files = context.filesDir.canonicalFile
        check(files.name == "files" && files.parentFile == File(context.applicationInfo.dataDir).canonicalFile)
        val directory = File(files, "models")
        check(
            directory.parentFile == files && directory.canonicalFile == directory.absoluteFile && directory.isDirectory,
        )
        return JSONObject().put(
            "files",
            JSONArray(
                MODEL_NAMES.map { name ->
                    fingerprint(
                        File(directory, name),
                        1024L * 1024 * 1024,
                    )
                },
            ),
        )
    }

    private fun fingerprint(file: File, cap: Long, permissions: Int? = null): JSONObject {
        check(file.canonicalFile == file.absoluteFile)
        val before = regularStat(file, permissions)
        check(before.st_size in 1..cap)
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(IO_BYTES)
        val fd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
        try {
            check(sameIdentity(before, Os.fstat(fd)))
            var total = 0L
            while (true) {
                val read = Os.read(fd, buffer, 0, buffer.size)
                if (read == 0) break
                check(read > 0 && total + read <= before.st_size)
                digest.update(buffer, 0, read)
                total += read
            }
            check(total == before.st_size)
            val after = regularStat(file, permissions)
            check(sameIdentity(before, Os.fstat(fd)) && sameIdentity(before, after) && before.st_size == after.st_size)
            return identityJson(before).put("name", file.name).put("bytes", total).put("sha256", hex(digest.digest()))
        } finally {
            buffer.fill(0)
            Os.close(fd)
        }
    }

    private fun writeReport(file: File, bytes: ByteArray): JSONObject {
        check(!Files.exists(file.toPath(), NOFOLLOW_LINKS))
        val fd = Os.open(
            file.path,
            OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW,
            OWNER_FILE,
        )
        try {
            val created = Os.fstat(fd)
            check(sameIdentity(created, regularStat(file, OWNER_FILE)))
            var offset = 0
            while (offset < bytes.size) {
                val wrote = Os.write(fd, bytes, offset, minOf(IO_BYTES, bytes.size - offset))
                check(wrote > 0)
                offset += wrote
            }
            Os.fsync(fd)
            check(sameIdentity(created, Os.fstat(fd)))
        } finally {
            Os.close(fd)
        }
        val fact = fingerprint(file, MAX_OUTPUT_BYTES.toLong(), OWNER_FILE)
        check(fact.getLong("bytes") == bytes.size.toLong() && fact.getString("sha256") == sha(bytes))
        return JSONObject().put("name", file.name).put("bytes", bytes.size).put("sha256", sha(bytes))
    }

    private fun regularStat(file: File, permissions: Int? = null) = Os.lstat(file.path).also {
        check(OsConstants.S_ISREG(it.st_mode) && it.st_uid == Process.myUid() && it.st_nlink == 1L)
        if (permissions != null) check(it.st_mode and 0xFFF == permissions)
    }

    private fun directoryStat(file: File) = Os.lstat(file.path).also {
        check(
            OsConstants.S_ISDIR(it.st_mode) && it.st_uid == Process.myUid() && it.st_mode and 0xFFF == OWNER_DIRECTORY,
        )
    }

    private fun sameIdentity(a: StructStat, b: StructStat) = a.st_dev == b.st_dev && a.st_ino == b.st_ino &&
        a.st_uid == b.st_uid && a.st_gid == b.st_gid && a.st_nlink == b.st_nlink && a.st_mode == b.st_mode

    private fun identityJson(value: StructStat) = JSONObject().put("device", value.st_dev).put("inode", value.st_ino)
        .put("uid", value.st_uid).put("gid", value.st_gid).put("mode", value.st_mode).put("links", value.st_nlink)

    private fun metadata(bitmap: Bitmap): JSONObject {
        check(!bitmap.isRecycled && bitmap.config == Bitmap.Config.ARGB_8888)
        val space = bitmap.colorSpace
        return JSONObject().put("width", bitmap.width).put("height", bitmap.height).put("density", bitmap.density)
            .put("config", bitmap.config?.name ?: JSONObject.NULL).put("hasAlpha", bitmap.hasAlpha())
            .put("premultiplied", bitmap.isPremultiplied).put("colorSpaceName", space?.name ?: JSONObject.NULL)
            .put("colorSpaceId", space?.id ?: JSONObject.NULL).put(
                "colorSpaceModel",
                space?.model?.name ?: JSONObject.NULL,
            )
            .put("colorSpaceIsSrgb", space?.isSrgb ?: JSONObject.NULL).put(
                "colorSpaceIsWideGamut",
                space?.isWideGamut ?: JSONObject.NULL,
            )
    }

    private fun bitmapEvidence(bitmap: Bitmap): JSONObject {
        val before = metadata(bitmap)
        val argb = pixelHash(bitmap, false)
        val result = AnalysisRgb.acquire(bitmap).use {
            JSONObject().put("metadata", before).put("logicalArgb32LeSha256", argb)
                .put(
                    "whiteAnalysisMetadata",
                    metadata(it.bitmap),
                ).put("whiteAnalysisRgb8Sha256", pixelHash(it.bitmap, true))
        }
        sameJson(before, metadata(bitmap))
        check(pixelHash(bitmap, false) == argb)
        return result
    }

    private fun pixelHash(bitmap: Bitmap, rgb: Boolean): String {
        val row = IntArray(bitmap.width)
        val bytes = ByteArray(bitmap.width * if (rgb) 3 else 4)
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            for (y in 0 until bitmap.height) {
                bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
                for ((x, color) in row.withIndex()) {
                    val size = if (rgb) 3 else 4
                    if (rgb) {
                        bytes[x * size] = (color ushr 16).toByte()
                        bytes[x * size + 1] = (color ushr 8).toByte()
                        bytes[x * size + 2] = color.toByte()
                    } else {
                        for (i in 0..3) bytes[x * size + i] = (color ushr (8 * i)).toByte()
                    }
                }
                digest.update(bytes)
            }
            return hex(digest.digest())
        } finally {
            row.fill(0)
            bytes.fill(0)
        }
    }

    private fun contains(b: ReaderOcrRowSplitPlanner.Bounds, x: Int, y: Int) =
        x >= b.left && x < b.rightExclusive && y >= b.top && y < b.bottomExclusive

    private fun boundsJson(b: ReaderOcrRowSplitPlanner.Bounds) = JSONArray(
        listOf(b.left, b.top, b.rightExclusive, b.bottomExclusive),
    )
    private fun geometryBits(line: TextLine) = line.quad.flatMap { listOf(it.x.toRawBits(), it.y.toRawBits()) }
    private fun wholeTileBits(bitmap: Bitmap) = JSONArray(
        listOf(
            0f,
            0f,
            (bitmap.width - 1).toFloat(),
            0f,
            (bitmap.width - 1).toFloat(),
            (bitmap.height - 1).toFloat(),
            0f,
            (bitmap.height - 1).toFloat(),
        ).map { it.toRawBits() },
    )
    private fun sameJson(a: JSONObject, b: JSONObject) {
        check(a.toString() == b.toString())
    }
    private fun sha(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

    companion object {
        internal fun createCapturedProbeAssets(context: Context, assets: AssetManager, runId: String) =
            CapturedProbeAssets(context, assets, runId)

        private const val SCOPE = "GENERATED_PADDLE_RECOGNITION_AND_PREPROCESSING_ORACLE_CONTROL_ONLY"
        private const val RECOGNIZER_SHA = "5435fd747c9e0efe15a96d0b378d5bd157e9492ed8fd80edf08f30d02fa24634"
        private const val DICTIONARY_SHA = "7959f3fee8d7a0b24f1e94a54d01041b2ea8d0ae61381358bf536bbc88ed6a0a"
        private const val MAX_STAGE_BYTES = 26L * 1024 * 1024
        private const val MAX_OUTPUT_BYTES = 4 * 1024 * 1024
        private const val IO_BYTES = 65536
        private const val OWNER_FILE = 0x180
        private const val OWNER_DIRECTORY = 0x1C0
        private val UUID_PATTERN = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
        private val ASSETS = listOf(
            Asset("recognizer.onnx", 21_159_378, RECOGNIZER_SHA),
            Asset("dictionary.txt", 112_369, DICTIONARY_SHA),
            Asset("manifest.json", 296, "47f2743c85ee7cf4660516429a7c8095c6a54897b9afa1e6bbfcc8bdd080018f"),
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
        private val CLEANUP_KEYS = listOf(
            "probeClosed",
            "generatedResourcesClosed",
            "stagedAssetsUnchanged",
            "stagedFilesRemoved",
            "stageDirectoryRemoved",
            "modelsUnchanged",
            "sharedIdleAfter",
        )
    }
}
