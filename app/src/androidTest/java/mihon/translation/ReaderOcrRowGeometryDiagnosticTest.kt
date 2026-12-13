package mihon.translation

import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import li.joye.yakuyomi.engine.AnalysisRgb
import li.joye.yakuyomi.engine.InternalEngineApi
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Generated geometry only. No model, OCR, detector, translator, database or settings API is called. */
@OptIn(InternalEngineApi::class)
@RunWith(AndroidJUnit4::class)
class ReaderOcrRowGeometryDiagnosticTest {
    @Test
    fun collectGeneratedGeometryWithoutModels() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        check(arguments.getString("readerOcrRowGeometry") == "true") { "EXPLICIT_GEOMETRY_OPT_IN_REQUIRED" }
        check(arguments.getString("configureTranslation") != "true") { "PERSISTENT_CONFIGURATION_FORBIDDEN" }
        val runId = checkNotNull(arguments.getString("readerOcrRowGeometryRunId"))
        check(UUID_PATTERN.matches(runId) && UUID.fromString(runId).toString() == runId)
        val densityArgument = checkNotNull(arguments.getString("readerOcrRowGeometryDensity"))
        check(densityArgument.matches(Regex("0|[1-9][0-9]{0,3}"))) { "EXACT_RECORDED_DENSITY_ARGUMENT_REQUIRED" }
        val density = densityArgument.toInt()
        check(density in 0..1000)
        val context = instrumentation.targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        val destination = outputPath(context, runId)
        check(!Files.exists(destination.toPath(), NOFOLLOW_LINKS)) { "EXCLUSIVE_FRESH_OUTPUT_PATH_REQUIRED" }
        val counts = Counts()
        val startedNanos = System.nanoTime()
        val cleanup = JSONObject()
        val layouts = JSONArray()
        val specifications = ReaderOcrRowSplitFixtures.specifications()
        check(specifications.size == 24 && specifications.count { it.positive } == 16)
        val report = JSONObject().put("schemaVersion", 1).put("runId", runId)
            .put("scope", "GENERATED_GEOMETRY_ONLY_OFF_ON_PARITY_AND_POSTHOC_SEMANTICS")
            .put("densityArgument", density).put("densityWasNotNormalized", true)
            .put("rowSplitDeclaredSpecifications", JSONArray(specifications.map { it.json() }))
            .put("rowSplitGeneratedResults", layouts)
            .put("modelInferenceRequestedByTest", false).put("modelFilesReadByTest", 0)
            .put("detectorCallsByTest", 0).put("ocrCallsByTest", 0).put("llmCallsByTest", 0)
            .put("engineModelForwardCallsByTest", 0).put("networkRequestedByTest", false)
            .put("settingsWritesRequestedByTest", 0).put("databaseCallsByTest", 0)
            .put("wholeApplicationOperationsMeasured", false)
            .put("pixelArrayCounterScope", "Only the two full caller-raster arrays per returned drawing")
            .put("frameworkBitmapAndCanvasRenderingRequested", true)
            .put("allNativeGraphicsCallsMeasured", false).put("functionalPassed", false)
            .put("qualityImprovementProven", false).put("speedBenchmark", false)
            .put("promotionEligible", false).put("naturalGroundTruthAvailable", false)
            .put("originalReaderOrArtworkInputsReadByTest", 0)
        var failure: Throwable? = null
        var output: OutputFact? = null
        var phase = "GENERATED_GEOMETRY_START"
        try {
            requirePlanFieldContract()
            for ((index, spec) in specifications.withIndex()) {
                requireActive(startedNanos)
                phase = "GEOMETRY_LAYOUT_$index"
                counts.fixtureCallsStarted++
                val drawing = ReaderOcrRowSplitFixtures.open(spec, density)
                counts.drawingsOpened++
                try {
                    val before = bitmapEvidence(drawing.page)
                    check(before.getJSONObject("metadata").getInt("density") == density)
                    check(
                        drawing.metadata.getString("rasterSha256") ==
                            before.getString("logicalArgb32LeSha256"),
                    )
                    val pixels = pixels(drawing.page)
                    counts.pixelArraysCreated++
                    var originalPixels: IntArray? = null
                    try {
                        val original = pixels.copyOf()
                        originalPixels = original
                        counts.pixelArraysCreated++
                        val variants = JSONArray()
                        val row = JSONObject().put("layout", drawing.metadata)
                            .put("fixtureBitmap", before).put("variants", variants)
                            .put("slotAlphaMasks", slotAlphaMasks(drawing))
                            .put("parentRasterAndGeometryPreserved", true)
                        for (variant in ReaderOcrRowSplitPlanner.Variant.entries) {
                            requireActive(startedNanos)
                            variants.put(observeVariant(drawing, pixels, original, variant, counts))
                        }
                        check(pixels.contentEquals(original)) { "CALLER_PIXELS_CHANGED" }
                        sameJson(before, bitmapEvidence(drawing.page))
                        layouts.put(row)
                        counts.layoutsCompleted++
                    } finally {
                        pixels.fill(0)
                        counts.pixelArraysCleared++
                        originalPixels?.let {
                            it.fill(0)
                            counts.pixelArraysCleared++
                        }
                    }
                } finally {
                    drawing.close()
                    check(drawing.closed && drawing.page.isRecycled)
                    check(drawing.slots.all { slot -> slot.alphaPixels.none { it } })
                    counts.drawingsClosed++
                }
                instrumentation.sendStatus(
                    2,
                    Bundle().apply {
                        putString(
                            "readerOcrRowGeometryProgress",
                            JSONObject().put("schemaVersion", 1).put("runId", runId).put("phase", phase)
                                .put("counts", counts.json()).toString(),
                        )
                    },
                )
            }
            check(counts.layoutsCompleted == 24 && counts.parityComparisons == 48)
            check(counts.plansCreated == 96 && counts.diagnosticsCreated == 48)
        } catch (error: Throwable) {
            failure = error
        } finally {
            cleanup.put("openedDrawingsClosed", counts.drawingsOpened == counts.drawingsClosed)
                .put("ownedPixelArraysCleared", counts.pixelArraysCreated == counts.pixelArraysCleared)
                .put("ownedPlansCleared", counts.plansCreated == counts.plansCleared)
                .put("ownedDiagnosticsCleared", counts.diagnosticsCreated == counts.diagnosticsCleared)
                .put("ownedMembershipCopiesCleared", counts.membershipCopiesObserved == counts.membershipCopiesCleared)
            cleanup.put("passed", CLEANUP_KEYS.all { cleanup.getBoolean(it) })
            report.put("phase", "TERMINAL").put("failurePhase", if (failure == null) JSONObject.NULL else phase)
                .put("failureClass", failure?.javaClass?.name ?: JSONObject.NULL)
                .put("counts", counts.json()).put("cleanup", cleanup)
                .put("collectionComplete", failure == null && cleanup.getBoolean("passed"))
                .put("allOffOnPlanComparisonsExact", failure == null && counts.parityComparisons == 48)
            try {
                val encoded = report.toString().toByteArray(Charsets.UTF_8)
                try {
                    check(encoded.size in 1..MAX_OUTPUT_BYTES) { "BOUNDED_PRIVATE_GEOMETRY_OUTPUT_REQUIRED" }
                    output = writeExclusive(context, runId, encoded)
                } finally {
                    encoded.fill(0)
                }
            } catch (error: Throwable) {
                val original = failure
                if (original == null) {
                    failure = error
                } else if (original !== error) {
                    original.addSuppressed(error)
                }
            }
            val packet = JSONObject().put("schemaVersion", 1).put("runId", runId).put("phase", "TERMINAL")
                .put("passed", failure == null && cleanup.getBoolean("passed"))
                .put("collectionComplete", failure == null && counts.layoutsCompleted == 24)
                .put("allOffOnPlanComparisonsExact", failure == null && counts.parityComparisons == 48)
                .put("counts", counts.json()).put("cleanup", cleanup)
                .put("outputBytes", output?.bytes ?: JSONObject.NULL)
                .put("outputSha256", output?.sha256 ?: JSONObject.NULL)
                .put("failureClass", failure?.javaClass?.name ?: JSONObject.NULL)
                .put("functionalPassed", false).put("qualityImprovementProven", false)
                .put("promotionEligible", false).put("speedBenchmark", false)
                .put("modelFilesReadByTest", 0).put("engineModelForwardCallsByTest", 0)
                .put("ocrCallsByTest", 0).put("detectorCallsByTest", 0).put("llmCallsByTest", 0)
                .put("networkRequestedByTest", false).put("settingsWritesRequestedByTest", 0)
                .put("databaseCallsByTest", 0).put("wholeApplicationOperationsMeasured", false)
                .put("frameworkBitmapAndCanvasRenderingRequested", true)
                .put("allNativeGraphicsCallsMeasured", false).put("densityArgument", density)
            instrumentation.sendStatus(
                2,
                Bundle().apply { putString("readerOcrRowGeometryEvidence", packet.toString()) },
            )
        }
        failure?.let { throw it }
    }

    private class Counts {
        var fixtureCallsStarted = 0
        var drawingsOpened = 0
        var drawingsClosed = 0
        var layoutsCompleted = 0
        var plansCreated = 0
        var plansCleared = 0
        var diagnosticsCreated = 0
        var diagnosticsCleared = 0
        var membershipCopiesObserved = 0
        var membershipCopiesCleared = 0
        var pixelArraysCreated = 0
        var pixelArraysCleared = 0
        var parityComparisons = 0

        fun json() = JSONObject().put("fixtureCallsStarted", fixtureCallsStarted)
            .put("drawingsOpened", drawingsOpened).put("drawingsClosed", drawingsClosed)
            .put("layoutsCompleted", layoutsCompleted).put("plansCreated", plansCreated)
            .put("plansCleared", plansCleared).put("diagnosticsCreated", diagnosticsCreated)
            .put("diagnosticsCleared", diagnosticsCleared).put("membershipCopiesObserved", membershipCopiesObserved)
            .put("membershipCopiesCleared", membershipCopiesCleared).put("pixelArraysCreated", pixelArraysCreated)
            .put("pixelArraysCleared", pixelArraysCleared).put("parityComparisons", parityComparisons)
    }

    private fun observeVariant(
        drawing: ReaderOcrRowSplitFixtures.Drawing,
        pixels: IntArray,
        originalPixels: IntArray,
        variant: ReaderOcrRowSplitPlanner.Variant,
        counts: Counts,
    ): JSONObject {
        var baseline: ReaderOcrRowSplitPlanner.Plan? = null
        var observed: ReaderOcrRowSplitPlanner.Plan? = null
        val diagnostics = ReaderOcrRowSplitPlanner.Diagnostics()
        counts.diagnosticsCreated++
        var membership: IntArray? = null
        try {
            baseline = ReaderOcrRowSplitPlanner.plan(pixels, drawing.page.width, drawing.page.height, variant)
            counts.plansCreated++
            observed = ReaderOcrRowSplitPlanner.plan(
                pixels,
                drawing.page.width,
                drawing.page.height,
                variant,
                diagnostics = diagnostics,
            )
            counts.plansCreated++
            membership = diagnostics.componentOf
            counts.membershipCopiesObserved++
            check(diagnostics.finalReason == observed.reason && !diagnostics.cleared)
            check(baseline.coreAssignment.contentEquals(observed.coreAssignment))
            check(baseline.groups == observed.groups)
            sameJson(planJson(baseline), planJson(observed))
            check(pixels.contentEquals(originalPixels)) { "OFF_ON_CALLER_PIXELS_CHANGED" }
            val semantic = diagnosticsJson(drawing, observed, diagnostics, pixels)
            val result = recordedPlanJson(baseline).put("offOnPlanExact", true)
                .put("callerPixelsUnchanged", true).put("baselinePlan", planJson(baseline))
                .put("observedPlan", planJson(observed)).put("geometryDiagnostics", semantic)
                .put("priorPlanFieldComparisonScope", "Only fields actually recorded by the prior pair165 report")
            counts.parityComparisons++
            return result
        } finally {
            baseline?.let {
                it.clear()
                check(it.coreAssignment.all { value -> value == -1 })
                counts.plansCleared++
            }
            observed?.let {
                it.clear()
                check(it.coreAssignment.all { value -> value == -1 })
                counts.plansCleared++
            }
            diagnostics.clear()
            membership?.let {
                check(it.all { value -> value == -1 })
                counts.membershipCopiesCleared++
            }
            check(diagnostics.cleared && diagnostics.componentOf.isEmpty() && diagnostics.components.isEmpty())
            check(diagnostics.heights == null && diagnostics.rejectedPair == null && diagnostics.separation == null)
            check(diagnostics.finalReason == null && diagnostics.rejectionDetail == null)
            counts.diagnosticsCleared++
        }
    }

    private fun diagnosticsJson(
        drawing: ReaderOcrRowSplitFixtures.Drawing,
        plan: ReaderOcrRowSplitPlanner.Plan,
        diagnostics: ReaderOcrRowSplitPlanner.Diagnostics,
        pixels: IntArray,
    ): JSONObject {
        val membership = diagnostics.componentOf
        check(membership.size == pixels.size)
        check(diagnostics.components.size == plan.componentCount)
        val pointCounts = IntArray(diagnostics.components.size)
        val members = Array(pointCounts.size) { id -> IntArray(diagnostics.components[id].corePixels) }
        val minX = IntArray(pointCounts.size) { plan.width }
        val minY = IntArray(pointCounts.size) { plan.height }
        val maxX = IntArray(pointCounts.size) { -1 }
        val maxY = IntArray(pointCounts.size) { -1 }
        val slotCounts = Array(pointCounts.size) { IntArray(drawing.slots.size) }
        val noSlot = IntArray(pointCounts.size)
        val multiSlot = IntArray(pointCounts.size)
        var definedFromPlan = 0
        try {
            for (index in pixels.indices) {
                if (plan.coreAssignment[index] != -1) definedFromPlan++
                val component = membership[index]
                check(component == -1 || component in diagnostics.components.indices)
                if (component < 0) continue
                val pixel = pixels[index]
                check(pixel ushr 24 == 255)
                check(min(pixel ushr 16 and 255, min(pixel ushr 8 and 255, pixel and 255)) > 192)
                check(plan.coreAssignment[index] != -1)
                check(pointCounts[component] < members[component].size)
                members[component][pointCounts[component]++] = index
                val x = index % plan.width
                val y = index / plan.width
                minX[component] = min(minX[component], x)
                minY[component] = min(minY[component], y)
                maxX[component] = max(maxX[component], x)
                maxY[component] = max(maxY[component], y)
                var owners = 0
                for ((slotIndex, slot) in drawing.slots.withIndex()) {
                    if (slot.alphaPixels[index]) {
                        slotCounts[component][slotIndex]++
                        owners++
                    }
                }
                if (owners == 0) noSlot[component]++
                if (owners > 1) multiSlot[component]++
            }
            check(definedFromPlan == plan.definedCorePixels)
            val mapped = pointCounts.sum()
            check(mapped <= plan.definedCorePixels)
            if (diagnostics.componentsComplete) check(mapped == plan.definedCorePixels)
            val height = diagnostics.heights
            check(diagnostics.componentsComplete == (height != null))
            if (height != null) {
                check(height.sortedHeights == diagnostics.components.map { it.bounds.height }.sorted())
                check(height.median.toRawBits() == plan.medianComponentHeight.toRawBits())
                check(height.q3Index == (height.sortedHeights.size - 1) * 3 / 4)
                check(height.q3 == height.sortedHeights[height.q3Index])
                val split = height.upperClusterSplitIndex
                if (split == null) {
                    check(height.bodyHeight.toRawBits() == max(height.median, height.q3.toFloat()).toRawBits())
                } else {
                    check(split in 1 until height.sortedHeights.size)
                    check(height.sortedHeights.size - split in 1..4)
                    check(height.sortedHeights[split] >= ceil(height.sortedHeights[split - 1] * 1.75f).toInt())
                    check(height.bodyHeight.toRawBits() == height.sortedHeights[split - 1].toFloat().toRawBits())
                }
                check(height.maximum == height.sortedHeights.last())
                check(height.tallMinimum == ceil(height.bodyHeight * 1.75f).toInt())
                check(height.tallIds.size == plan.tallComponentCount)
                check(
                    height.tallIds == diagnostics.components.filter { it.bounds.height >= height.tallMinimum }
                        .map { it.id },
                )
            }
            requireDetailedRejection(plan, diagnostics)
            val components = JSONArray()
            for ((id, component) in diagnostics.components.withIndex()) {
                check(component.id == id && component.corePixels == pointCounts[id])
                check(
                    component.bounds == ReaderOcrRowSplitPlanner.Bounds(
                        minX[id],
                        minY[id],
                        maxX[id] + 1,
                        maxY[id] + 1,
                    ),
                )
                val intersections = JSONArray()
                for ((index, slot) in drawing.slots.withIndex()) {
                    intersections.put(JSONObject().put("slotId", slot.id).put("corePixels", slotCounts[id][index]))
                }
                val touched = drawing.slots.indices.filter { slotCounts[id][it] > 0 }.map { drawing.slots[it].id }
                val category = when {
                    noSlot[id] == component.corePixels -> "NO_SEMANTIC_SLOT"
                    multiSlot[id] > 0 || touched.size > 1 -> "MULTIPLE_SEMANTIC_SLOTS"
                    noSlot[id] > 0 -> "MIXED_SLOT_AND_UNLABELED_CORE"
                    touched.singleOrNull() in listOf(0, 1) -> "BODY_TEXT_SLOT"
                    touched.singleOrNull() == 2 -> "NUMBER_SLOT"
                    touched.singleOrNull() == 3 -> "FOREIGN_OR_GRAPHIC_SLOT"
                    else -> "MIXED_SLOT_AND_UNLABELED_CORE"
                }
                components.put(
                    JSONObject().put("id", id).put("bounds", boundsJson(component.bounds))
                        .put("corePixels", component.corePixels).put("height", component.bounds.height)
                        .put("corePixelLinearIndices", componentIndices(members[id]))
                        .put("tallCandidate", height?.tallIds?.contains(id) ?: JSONObject.NULL)
                        .put("semanticCategory", category).put("slotCoreIntersections", intersections)
                        .put("noSlotCorePixels", noSlot[id]).put("multipleSlotCorePixels", multiSlot[id]),
                )
            }
            return JSONObject().put("finalReason", diagnostics.finalReason?.name ?: JSONObject.NULL)
                .put("rejectionDetail", diagnostics.rejectionDetail ?: JSONObject.NULL)
                .put("componentEnumerationComplete", diagnostics.componentsComplete)
                .put("heightMetricsReached", height != null)
                .put("heightMetrics", height?.let(::heightJson) ?: JSONObject.NULL)
                .put("rejectedTallPair", diagnostics.rejectedPair?.let(::pairJson) ?: JSONObject.NULL)
                .put("largeGroupSeparation", diagnostics.separation?.let(::separationJson) ?: JSONObject.NULL)
                .put("components", components).put("mappedCorePixels", mapped)
                .put("unmappedDefinedCorePixels", plan.definedCorePixels - mapped)
                .put("componentMembershipCountsAndBoundsValidated", true)
                .put("completeCorePartitionValidated", diagnostics.componentsComplete)
                .put("semanticMasksWereDecisionInputs", false)
                .put("componentMembershipSerializedAsFullArray", false)
                .put("componentCorePixelsSerializedAsSparseIndices", true)
                .put("maximumSparseCoreIndices", ReaderOcrRowSplitPlanner.MAX_PIXELS)
                .put("coreThreshold", "min(R,G,B)>192 excluding 4-connected outer-boundary ink")
                .put("semanticOracle", "Independent full drawText alpha>0 masks; not threshold core")
                .put(
                    "slotAlphaOracleCounts",
                    JSONArray(
                        drawing.slots.map { slot ->
                            JSONObject().put("slotId", slot.id).put("visibleAlphaPixels", slot.alphaPixels.count { it })
                                .put("clippedAlphaPixels", slot.clippedAlphaPixels)
                        },
                    ),
                )
        } finally {
            pointCounts.fill(0)
            members.forEach { it.fill(0) }
            minX.fill(0)
            minY.fill(0)
            maxX.fill(0)
            maxY.fill(0)
            slotCounts.forEach { it.fill(0) }
            noSlot.fill(0)
            multiSlot.fill(0)
        }
    }

    private fun componentIndices(indices: IntArray): JSONObject {
        check(indices.isNotEmpty() && indices.size <= ReaderOcrRowSplitPlanner.MAX_PIXELS)
        val bytes = ByteArray(indices.size * 4)
        try {
            for ((index, value) in indices.withIndex()) {
                check(value in 0 until ReaderOcrRowSplitPlanner.MAX_PIXELS)
                check(index == 0 || indices[index - 1] < value)
                for (byte in 0..3) bytes[index * 4 + byte] = (value ushr (byte * 8)).toByte()
            }
            return JSONObject().put("encoding", "SORTED_INT32_LE_LINEAR_INDICES_BASE64_NO_WRAP")
                .put("count", indices.size).put("bytes", bytes.size).put("sha256", sha(bytes))
                .put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP))
        } finally {
            bytes.fill(0)
        }
    }

    private fun slotAlphaMasks(drawing: ReaderOcrRowSplitFixtures.Drawing): JSONArray {
        val width = drawing.page.width
        val height = drawing.page.height
        val area = width * height
        check(area <= ReaderOcrRowSplitPlanner.MAX_PIXELS)
        return JSONArray(
            drawing.slots.map { slot ->
                check(slot.alphaPixels.size == area)
                val bytes = ByteArray((area + 7) / 8)
                try {
                    var visible = 0
                    for ((index, present) in slot.alphaPixels.withIndex()) {
                        if (!present) continue
                        bytes[index ushr 3] = (bytes[index ushr 3].toInt() or (1 shl (index and 7))).toByte()
                        visible++
                    }
                    JSONObject().put("slotId", slot.id).put("width", width).put("height", height)
                        .put("visibleAlphaPixels", visible).put("clippedAlphaPixels", slot.clippedAlphaPixels)
                        .put(
                            "packedMask",
                            JSONObject().put("encoding", "ROW_MAJOR_ALPHA_GT_ZERO_LSB0_BITS_BASE64_NO_WRAP")
                                .put("bitCount", area).put("bytes", bytes.size).put("sha256", sha(bytes))
                                .put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP)),
                        )
                } finally {
                    bytes.fill(0)
                }
            },
        )
    }

    private fun requireDetailedRejection(
        plan: ReaderOcrRowSplitPlanner.Plan,
        diagnostics: ReaderOcrRowSplitPlanner.Diagnostics,
    ) {
        if (plan.reason == ReaderOcrRowSplitPlanner.Reason.AMBIGUOUS_LARGE_COMPONENTS) {
            val heights = checkNotNull(diagnostics.heights)
            if (heights.tallIds.size > 4) {
                check(diagnostics.rejectionDetail == "TALL_COUNT_EXCEEDS_FOUR")
                check(diagnostics.rejectedPair == null)
            } else {
                val pair = checkNotNull(diagnostics.rejectedPair)
                check(pair.firstId in heights.tallIds && pair.secondId in heights.tallIds)
                check(pair.firstId != pair.secondId)
                val first = diagnostics.components[pair.firstId].bounds
                val second = diagnostics.components[pair.secondId].bounds
                check(
                    pair.verticalOverlap == min(first.bottomExclusive, second.bottomExclusive) -
                        max(first.top, second.top),
                )
                check(
                    pair.horizontalGap == max(first.left, second.left) -
                        min(first.rightExclusive, second.rightExclusive),
                )
                check(pair.minimumHeight == min(first.height, second.height))
                check(pair.maximumHeight == max(first.height, second.height))
                check(pair.insufficientVerticalOverlap == (pair.verticalOverlap * 2 < pair.minimumHeight))
                check(pair.excessiveHorizontalGap == (pair.horizontalGap > pair.maximumHeight))
                check(pair.insufficientVerticalOverlap || pair.excessiveHorizontalGap)
            }
        }
        if (plan.reason == ReaderOcrRowSplitPlanner.Reason.LARGE_GROUP_NOT_SEPARATE) {
            val value = checkNotNull(diagnostics.separation)
            check(value.firstRowCenter == (value.firstRow.top + value.firstRow.bottomExclusive - 1) / 2)
            check(value.secondRowCenter == (value.secondRow.top + value.secondRow.bottomExclusive - 1) / 2)
            check(
                value.horizontallySeparate ==
                    (
                        value.large.rightExclusive < min(value.firstRow.left, value.secondRow.left) ||
                            value.large.left > max(value.firstRow.rightExclusive, value.secondRow.rightExclusive)
                        ),
            )
            check(
                value.overlapsFirstRowBand ==
                    (
                        value.large.top < value.firstRow.bottomExclusive &&
                            value.large.bottomExclusive > value.firstRow.top
                        ),
            )
            check(
                value.overlapsSecondRowBand ==
                    (
                        value.large.top < value.secondRow.bottomExclusive &&
                            value.large.bottomExclusive > value.secondRow.top
                        ),
            )
            check(!value.horizontallySeparate || !value.overlapsFirstRowBand || !value.overlapsSecondRowBand)
        }
    }

    private fun heightJson(value: ReaderOcrRowSplitPlanner.HeightMetrics) = JSONObject()
        .put("sortedComponentHeights", JSONArray(value.sortedHeights))
        .put("medianComponentHeightBits", value.median.toRawBits())
        .put("medianComponentHeight", value.median.toDouble()).put("q3Index", value.q3Index)
        .put("q3ComponentHeight", value.q3).put("bodyHeightBits", value.bodyHeight.toRawBits())
        .put("upperClusterSplitIndex", value.upperClusterSplitIndex ?: JSONObject.NULL)
        .put("bodyHeightPolicy", "SEPARATED_UPPER_CLUSTER_MAX_FOUR_ELSE_Q3")
        .put("bodyHeight", value.bodyHeight.toDouble()).put("maximumComponentHeight", value.maximum)
        .put("tallMinimum", value.tallMinimum).put("tallIds", JSONArray(value.tallIds))

    private fun pairJson(value: ReaderOcrRowSplitPlanner.TallPairMetric) = JSONObject()
        .put("firstId", value.firstId).put("secondId", value.secondId)
        .put("verticalOverlap", value.verticalOverlap).put("horizontalGap", value.horizontalGap)
        .put("minimumHeight", value.minimumHeight).put("maximumHeight", value.maximumHeight)
        .put("insufficientVerticalOverlap", value.insufficientVerticalOverlap)
        .put("excessiveHorizontalGap", value.excessiveHorizontalGap)

    private fun separationJson(value: ReaderOcrRowSplitPlanner.SeparationMetric) = JSONObject()
        .put("largeBounds", boundsJson(value.large)).put("firstRowBounds", boundsJson(value.firstRow))
        .put("secondRowBounds", boundsJson(value.secondRow)).put("firstRowCenter", value.firstRowCenter)
        .put("secondRowCenter", value.secondRowCenter).put("horizontallySeparate", value.horizontallySeparate)
        .put("overlapsFirstRowBand", value.overlapsFirstRowBand)
        .put("overlapsSecondRowBand", value.overlapsSecondRowBand)

    private fun planJson(plan: ReaderOcrRowSplitPlanner.Plan) = JSONObject()
        .put("width", plan.width).put("height", plan.height).put("variant", plan.variant.name)
        .put("reason", plan.reason.name).put("planned", plan.planned)
        .put("definedCoreCoverageExact", plan.definedCoreCoverageExact)
        .put("definedCorePixels", plan.definedCorePixels).put("assignedCorePixels", plan.assignedCorePixels)
        .put("componentCount", plan.componentCount).put("tallComponentCount", plan.tallComponentCount)
        .put("medianComponentHeightBits", plan.medianComponentHeight.toRawBits()).put("darkPixels", plan.darkPixels)
        .put("boundaryConnectedBrightPixels", plan.boundaryConnectedBrightPixels)
        .put("deepBoundaryConnectedBrightPixels", plan.deepBoundaryConnectedBrightPixels)
        .put("rowGapMergeLimitPixels", plan.rowGapMergeLimitPixels).put("mergedSmallGaps", plan.mergedSmallGaps)
        .put("rowSeparationPixels", plan.rowSeparationPixels)
        .put("horizontalExpandedBackgroundPixels", plan.horizontalExpandedBackgroundPixels)
        .put("coreAssignmentSize", plan.coreAssignment.size)
        .put("coreAssignmentSha256", intArrayHash(plan.coreAssignment))
        .put("coreAssignmentEncoding", "SIGNED_INT8_LOSSLESS_FROM_INT32_VALUES_MINUS2_THROUGH2_BASE64_URL_SAFE_NO_WRAP")
        .put("coreAssignmentBase64", assignmentBase64(plan.coreAssignment))
        .put("groups", groupsJson(plan))

    private fun recordedPlanJson(plan: ReaderOcrRowSplitPlanner.Plan) = JSONObject()
        .put("variant", plan.variant.name).put("plannerAccepted", plan.planned).put("plannerReason", plan.reason.name)
        .put("definedCoreCoverageExact", plan.definedCoreCoverageExact)
        .put("definedCorePixels", plan.definedCorePixels).put("assignedCorePixels", plan.assignedCorePixels)
        .put("componentCount", plan.componentCount).put("tallComponentCount", plan.tallComponentCount)
        .put("groups", groupsJson(plan)).put("parentMutation", false)

    private fun groupsJson(plan: ReaderOcrRowSplitPlanner.Plan) = JSONArray(
        plan.groups.map { group ->
            JSONObject().put("id", group.id).put("kind", group.kind.name)
                .put("inkBounds", boundsJson(group.inkBounds)).put("cellBounds", boundsJson(group.cellBounds))
                .put("corePixelCount", group.corePixelCount)
        },
    )

    private fun requirePlanFieldContract() {
        val expected = setOf(
            "width", "height", "variant", "reason", "groups", "coreAssignment", "definedCorePixels",
            "assignedCorePixels", "componentCount", "tallComponentCount", "medianComponentHeight", "darkPixels",
            "boundaryConnectedBrightPixels", "deepBoundaryConnectedBrightPixels", "rowGapMergeLimitPixels",
            "mergedSmallGaps", "rowSeparationPixels", "horizontalExpandedBackgroundPixels",
        )
        val fields = ReaderOcrRowSplitPlanner.Plan::class.java.declaredFields
            .filterNot { Modifier.isStatic(it.modifiers) || it.isSynthetic }.map { it.name }.toSet()
        check(fields == expected) { "EVERY_PLAN_BACKING_FIELD_MUST_HAVE_AN_EXACT_PARITY_CHECK" }
    }

    private fun requireActive(startedNanos: Long) {
        check(!Thread.currentThread().isInterrupted) { "GEOMETRY_COLLECTION_INTERRUPTED" }
        check(System.nanoTime() - startedNanos < MAX_COLLECTION_NANOS) { "GEOMETRY_COLLECTION_DEADLINE_EXCEEDED" }
    }

    private fun boundsJson(value: ReaderOcrRowSplitPlanner.Bounds) = JSONArray(
        listOf(value.left, value.top, value.rightExclusive, value.bottomExclusive),
    )

    private fun pixels(bitmap: Bitmap): IntArray {
        check(!bitmap.isRecycled && bitmap.width * bitmap.height <= ReaderOcrRowSplitPlanner.MAX_PIXELS)
        val pixels = IntArray(bitmap.width * bitmap.height)
        try {
            AnalysisRgb.acquire(bitmap).use { analysis ->
                analysis.bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            }
            check(pixels.all { it ushr 24 == 255 })
            return pixels
        } catch (error: Throwable) {
            pixels.fill(0)
            throw error
        }
    }

    private fun bitmapEvidence(bitmap: Bitmap): JSONObject {
        val before = metadata(bitmap)
        val argb = ReaderOcrRowSplitFixtures.pixelHash(bitmap)
        val result = AnalysisRgb.acquire(bitmap).use { analysis ->
            JSONObject().put("metadata", before).put("logicalArgb32LeSha256", argb)
                .put("whiteAnalysisMetadata", metadata(analysis.bitmap))
                .put("whiteAnalysisRgb8Sha256", rgbHash(analysis.bitmap))
        }
        sameJson(before, metadata(bitmap))
        check(ReaderOcrRowSplitFixtures.pixelHash(bitmap) == argb)
        return result
    }

    private fun metadata(bitmap: Bitmap): JSONObject {
        check(!bitmap.isRecycled && bitmap.config != Bitmap.Config.HARDWARE)
        val space = bitmap.colorSpace
        return JSONObject().put("width", bitmap.width).put("height", bitmap.height)
            .put("config", bitmap.config?.name ?: JSONObject.NULL).put("density", bitmap.density)
            .put("hasAlpha", bitmap.hasAlpha()).put("premultiplied", bitmap.isPremultiplied)
            .put("colorSpaceName", space?.name ?: JSONObject.NULL).put("colorSpaceId", space?.id ?: JSONObject.NULL)
            .put("colorSpaceModel", space?.model?.name ?: JSONObject.NULL)
            .put("colorSpaceIsSrgb", space?.isSrgb ?: JSONObject.NULL)
            .put("colorSpaceIsWideGamut", space?.isWideGamut ?: JSONObject.NULL)
    }

    private fun rgbHash(bitmap: Bitmap): String {
        val row = IntArray(bitmap.width)
        val encoded = ByteArray(bitmap.width * 3)
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            for (y in 0 until bitmap.height) {
                bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
                for ((index, pixel) in row.withIndex()) {
                    check(pixel ushr 24 == 255)
                    encoded[index * 3] = (pixel ushr 16).toByte()
                    encoded[index * 3 + 1] = (pixel ushr 8).toByte()
                    encoded[index * 3 + 2] = pixel.toByte()
                }
                digest.update(encoded)
            }
            return hex(digest.digest())
        } finally {
            row.fill(0)
            encoded.fill(0)
        }
    }

    private fun intArrayHash(values: IntArray): String {
        val encoded = ByteArray(4)
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            for (value in values) {
                for (byte in 0..3) encoded[byte] = (value ushr (byte * 8)).toByte()
                digest.update(encoded)
            }
            return hex(digest.digest())
        } finally {
            encoded.fill(0)
        }
    }

    private fun assignmentBase64(values: IntArray): String {
        val encoded = ByteArray(values.size)
        try {
            for ((index, value) in values.withIndex()) {
                check(value in -2..2)
                encoded[index] = value.toByte()
                check(encoded[index].toInt() == value)
            }
            return Base64.encodeToString(encoded, Base64.URL_SAFE or Base64.NO_WRAP)
        } finally {
            encoded.fill(0)
        }
    }

    private fun sameJson(first: JSONObject, second: JSONObject) {
        check(first.toString() == second.toString()) { "EXACT_ORDERED_JSON_PARITY_REQUIRED" }
    }

    private data class OutputFact(val bytes: Int, val sha256: String)

    private fun outputPath(context: Context, runId: String): File {
        val cache = context.cacheDir.canonicalFile
        return File(cache, "reader-ocr-row-geometry-$runId.json").also {
            check(it.parentFile == cache && it.canonicalFile == it.absoluteFile)
        }
    }

    private fun writeExclusive(
        context: Context,
        runId: String,
        bytes: ByteArray,
    ): OutputFact {
        val file = outputPath(context, runId)
        check(!Files.exists(file.toPath(), NOFOLLOW_LINKS))
        val descriptor = Os.open(
            file.path,
            OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW,
            OWNER_FILE,
        )
        var original: Throwable? = null
        try {
            val created = Os.fstat(descriptor)
            check(sameIdentity(created, regularStat(file, 0)))
            var offset = 0
            while (offset < bytes.size) {
                val count = Os.write(descriptor, bytes, offset, minOf(IO_BYTES, bytes.size - offset))
                check(count > 0)
                offset += count
            }
            Os.fsync(descriptor)
            check(sameIdentity(created, Os.fstat(descriptor)))
            check(sameIdentity(created, regularStat(file, bytes.size.toLong())))
        } catch (error: Throwable) {
            original = error
            throw error
        } finally {
            try {
                Os.close(descriptor)
            } catch (error: Throwable) {
                if (original == null) {
                    throw error
                } else if (original !== error) {
                    original.addSuppressed(error)
                }
            }
        }
        val before = regularStat(file, bytes.size.toLong())
        val readback = ByteArray(bytes.size)
        val input = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
        try {
            check(sameIdentity(before, Os.fstat(input)))
            var offset = 0
            while (offset < readback.size) {
                val count = Os.read(input, readback, offset, minOf(IO_BYTES, readback.size - offset))
                check(count > 0)
                offset += count
            }
            check(readback.contentEquals(bytes))
            check(sameIdentity(before, regularStat(file, bytes.size.toLong())))
        } finally {
            readback.fill(0)
            Os.close(input)
        }
        return OutputFact(bytes.size, sha(bytes))
    }

    private fun regularStat(file: File, bytes: Long): StructStat = Os.lstat(file.path).also {
        check(OsConstants.S_ISREG(it.st_mode) && it.st_uid == Process.myUid() && it.st_nlink == 1L)
        check(it.st_size == bytes && (it.st_mode and PERMISSION_BITS) == OWNER_FILE)
    }

    private fun sameIdentity(first: StructStat, second: StructStat): Boolean =
        first.st_dev == second.st_dev && first.st_ino == second.st_ino && first.st_uid == second.st_uid &&
            first.st_nlink == second.st_nlink && (first.st_mode and PERMISSION_BITS) ==
            (second.st_mode and PERMISSION_BITS)

    private fun sha(bytes: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

    companion object {
        private const val MAX_COLLECTION_NANOS = 180_000_000_000L
        private const val MAX_OUTPUT_BYTES = 4 * 1024 * 1024
        private const val IO_BYTES = 8192
        private const val OWNER_FILE = 0x180
        private const val PERMISSION_BITS = 0xFFF
        private val UUID_PATTERN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
        private val CLEANUP_KEYS = listOf(
            "openedDrawingsClosed",
            "ownedPixelArraysCleared",
            "ownedPlansCleared",
            "ownedDiagnosticsCleared",
            "ownedMembershipCopiesCleared",
        )
    }
}
