package mihon.translation

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Geometry only: the planner receives pixels, while a separate Canvas alpha mask judges coverage. */
@RunWith(AndroidJUnit4::class)
class ReaderOcrRowComponentQualityTest {
    @Test
    fun preserveFullGlyphAlphaAndRejectAmbiguousLayouts() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        check(arguments.getString("rowComponentGeometry") == "true") { "EXPLICIT_GEOMETRY_OPT_IN_REQUIRED" }
        check(arguments.getString("configureTranslation") != "true") { "PERSISTENT_CONFIGURATION_FORBIDDEN" }
        val context = instrumentation.targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        val runId = checkNotNull(arguments.getString("rowComponentGeometryRunId"))
        check(UUID.fromString(runId).toString() == runId) { "CANONICAL_RUN_ID_REQUIRED" }
        val densityText = checkNotNull(arguments.getString("rowComponentGeometryDensity"))
        check(densityText.matches(Regex("0|[1-9][0-9]{0,3}")))
        val density = densityText.toInt()
        check(density in 0..1000)
        val report = evaluate(density).put("runId", runId)
        val output = ReaderOcrExactReplayDiagnosticTest.writeRowComponentGeometryReport(context, runId, report)
        instrumentation.sendStatus(
            2,
            Bundle().apply {
                putString(
                    "rowComponentGeometryEvidence",
                    JSONObject().put("schemaVersion", 1).put("scope", SCOPE).put("runId", runId)
                        .put("passed", report.getBoolean("passed")).put("counts", report.getJSONObject("counts"))
                        .put("output", output).toString(),
                )
            },
        )
        check(report.getBoolean("passed")) { "ROW_COMPONENT_INDEPENDENT_ALPHA_QUALITY_GATE_FAILED" }
    }

    companion object {
        private const val SCOPE = "GENERATED_PIXEL_ROW_COMPONENT_GEOMETRY_ONLY"

        internal fun evaluate(density: Int): JSONObject {
            check(density in 0..1000)
            val results = JSONArray()
            var positivesAccepted = 0
            var positivesExact = 0
            var negativesRejected = 0
            var drawingsClosed = 0
            var plansCreated = 0
            var plansCleared = 0
            var arraysCreated = 0
            var arraysCleared = 0
            val specifications = ReaderOcrRowSplitFixtures.specifications()
            for (specification in specifications) {
                val drawing = ReaderOcrRowSplitFixtures.open(specification, density)
                try {
                    val before = ReaderOcrRowSplitFixtures.pixelHash(drawing.page)
                    val parent = drawing.freshParent()
                    val parentBits = parent.quad.flatMap { listOf(it.x.toRawBits(), it.y.toRawBits()) }
                    val parentScore = parent.score.toRawBits()
                    val parentDensity = drawing.page.density
                    val parentHasAlpha = drawing.page.hasAlpha()
                    val crop = parentBounds(parent.quad.map { it.x to it.y }, drawing.page.width, drawing.page.height)
                    val wholePixels = IntArray(drawing.page.width * drawing.page.height)
                    arraysCreated++
                    try {
                        drawing.page.getPixels(
                            wholePixels,
                            0,
                            drawing.page.width,
                            0,
                            0,
                            drawing.page.width,
                            drawing.page.height,
                        )
                        val pixels = IntArray(crop.width * crop.height)
                        arraysCreated++
                        try {
                            for (y in 0 until crop.height) {
                                wholePixels.copyInto(
                                    pixels,
                                    y * crop.width,
                                    (crop.y0 + y) * drawing.page.width + crop.x0,
                                    (crop.y0 + y) * drawing.page.width + crop.x1,
                                )
                            }
                            check(pixels.all { it ushr 24 == 255 })
                            // No mask, slot, expected string or parent geometry is an algorithm argument.
                            val plan = ReaderOcrRowComponentPlanner.plan(pixels, crop.width, crop.height)
                            plansCreated++
                            try {
                                val coverage = coverage(drawing, crop, plan)
                                val row = JSONObject().put("fixture", drawing.metadata)
                                    .put("plan", planJson(plan)).put("independentFullAlphaCoverage", coverage.json())
                                    .put(
                                        "parentCropBounds",
                                        boundsJson(crop),
                                    ).put("parentInputDensity", drawing.page.density)
                                    .put(
                                        "parentCropPixels",
                                        "Exact integer parent rectangle, no resampling or density scaling",
                                    )
                                results.put(row)
                                if (specification.positive && plan.planned) {
                                    positivesAccepted++
                                    if (coverage.exact && plan.observedCoverageExact &&
                                        plan.groups.map { it.id } == listOf(0, 1, 2)
                                    ) {
                                        positivesExact++
                                    }
                                }
                                if (!specification.positive && !plan.planned) negativesRejected++
                                check(before == ReaderOcrRowSplitFixtures.pixelHash(drawing.page))
                                check(
                                    drawing.page.density == parentDensity && drawing.page.hasAlpha() == parentHasAlpha,
                                )
                                check(parentBits == parent.quad.flatMap { listOf(it.x.toRawBits(), it.y.toRawBits()) })
                                check(parent.score.toRawBits() == parentScore && parent.text.isEmpty())
                                val afterPixels = IntArray(pixels.size)
                                arraysCreated++
                                try {
                                    drawing.page.getPixels(
                                        afterPixels,
                                        0,
                                        crop.width,
                                        crop.x0,
                                        crop.y0,
                                        crop.width,
                                        crop.height,
                                    )
                                    check(afterPixels.contentEquals(pixels)) { "PLANNER_MUST_PRESERVE_LENT_PIXELS" }
                                } finally {
                                    afterPixels.fill(0)
                                    arraysCleared++
                                }
                                row.put("parentBitmapGeometryAndPixelsPreserved", true)
                            } finally {
                                plan.clear()
                                check(plan.supportAssignment.all { it == -1 })
                                plansCleared++
                            }
                        } finally {
                            pixels.fill(0)
                            arraysCleared++
                        }
                    } finally {
                        wholePixels.fill(0)
                        arraysCleared++
                    }
                } finally {
                    drawing.close()
                    check(drawing.closed)
                    drawingsClosed++
                }
            }
            val cleanup = drawingsClosed == 24 && plansCreated == 24 && plansCleared == 24 &&
                arraysCreated == 72 && arraysCleared == 72
            val passed = positivesAccepted == 16 && positivesExact == 16 && negativesRejected == 8 && cleanup
            return JSONObject().put("schemaVersion", 1).put("scope", SCOPE).put("density", density)
                .put("cases", results).put("passed", passed).put("geometryGatePassed", passed)
                .put("expectedPositiveFullAlphaExact", 16).put("expectedNegativeRejected", 8)
                .put("plannerInput", "Owned opaque parent pixels and dimensions only")
                .put("parentGeometryUsedOnlyForInputCrop", true)
                .put(
                    "coverageCoordinateMapping",
                    "Local group crops and support assignments plus parent crop offset to Canvas alpha",
                )
                .put("alphaOutsideParentDiscarded", false)
                .put("oracle", "Independent uncropped Canvas alpha>0 masks; not a planner threshold mask")
                .put("expectedTextPassedToPlanner", false).put("oracleCoordinatesPassedToPlanner", false)
                .put("modelsLoaded", false).put("actualReaderUiExecuted", false).put("qualityPromotion", false)
                .put("parentCompletionEvaluated", false).put("cleanupPassed", cleanup)
                .put(
                    "counts",
                    JSONObject().put("layouts", specifications.size).put("positiveAccepted", positivesAccepted)
                        .put("positiveFullAlphaExact", positivesExact).put("negativeRejected", negativesRejected)
                        .put("drawingsClosed", drawingsClosed).put("plansCreated", plansCreated)
                        .put("plansCleared", plansCleared).put("arraysCreated", arraysCreated)
                        .put("arraysCleared", arraysCleared),
                )
        }

        internal fun planJson(plan: ReaderOcrRowComponentPlanner.Plan) = JSONObject()
            .put("planned", plan.planned).put("reason", plan.reason.toString())
            .put("polarity", plan.polarity?.toString() ?: JSONObject.NULL)
            .put("width", plan.width).put("height", plan.height)
            .put("observedSupportPixels", plan.observedSupportPixels)
            .put("assignedSupportPixels", plan.assignedSupportPixels)
            .put("observedCoverageExact", plan.observedCoverageExact).put("strongPixels", plan.strongPixels)
            .put("componentCount", plan.componentCount).put("borderBackgroundPixels", plan.borderBackgroundPixels)
            .put("medianBodyHeight", plan.medianBodyHeight)
            .put(
                "groups",
                JSONArray(
                    plan.groups.map {
                        JSONObject().put("id", it.id).put("kind", it.kind.toString())
                            .put("inkBounds", boundsJson(it.inkBounds)).put("cropBounds", boundsJson(it.cropBounds))
                            .put("strongPixels", it.strongPixels).put("supportPixels", it.supportPixels)
                    },
                ),
            )

        internal fun boundsJson(bounds: ReaderOcrRowComponentPlanner.Bounds) =
            JSONArray(listOf(bounds.x0, bounds.y0, bounds.x1, bounds.y1))

        private fun parentBounds(
            points: List<Pair<Float, Float>>,
            width: Int,
            height: Int,
        ): ReaderOcrRowComponentPlanner.Bounds {
            check(points.size == 4)
            check(
                points.all { (x, y) ->
                    x.isFinite() && y.isFinite() && x == x.toInt().toFloat() &&
                        y == y.toInt().toFloat()
                },
            )
            val x0 = points.minOf { it.first.toInt() }
            val y0 = points.minOf { it.second.toInt() }
            val x1 = points.maxOf { it.first.toInt() } + 1
            val y1 = points.maxOf { it.second.toInt() } + 1
            check(
                points.toSet() == setOf(
                    x0.toFloat() to y0.toFloat(),
                    (x1 - 1).toFloat() to y0.toFloat(),
                    (x1 - 1).toFloat() to (y1 - 1).toFloat(),
                    x0.toFloat() to (y1 - 1).toFloat(),
                ),
            )
            check(x0 >= 0 && y0 >= 0 && x1 <= width && y1 <= height && x1 > x0 && y1 > y0)
            return ReaderOcrRowComponentPlanner.Bounds(x0, y0, x1, y1)
        }

        private fun coverage(
            drawing: ReaderOcrRowSplitFixtures.Drawing,
            crop: ReaderOcrRowComponentPlanner.Bounds,
            plan: ReaderOcrRowComponentPlanner.Plan,
        ): ReaderOcrRowSplitFixtures.Coverage {
            check(plan.width == crop.width && plan.height == crop.height)
            var alpha = 0
            var missing = 0
            var duplicates = 0
            var wrong = 0
            var foreign = 0
            for (slot in drawing.slots) {
                check(slot.alphaPixels.size == drawing.page.width * drawing.page.height)
                for (index in slot.alphaPixels.indices) {
                    if (!slot.alphaPixels[index]) continue
                    val globalX = index % drawing.page.width
                    val globalY = index / drawing.page.width
                    val x = globalX - crop.x0
                    val y = globalY - crop.y0
                    val insideParent = crop.contains(globalX, globalY)
                    val owners = if (insideParent) plan.groups.filter { it.cropBounds.contains(x, y) } else emptyList()
                    // Alpha outside the detector parent remains a recorded miss, including foreign slots.
                    if (!insideParent) missing++
                    if (slot.id > 2) {
                        if (owners.isNotEmpty()) foreign++
                        continue
                    }
                    alpha++
                    if (insideParent && owners.isEmpty()) missing++
                    if (owners.size > 1) duplicates++
                    val wrongOwner = owners.size == 1 && owners.single().id != slot.id
                    val assigned = if (insideParent && plan.supportAssignment.isNotEmpty()) {
                        plan.supportAssignment[y * plan.width + x]
                    } else {
                        -1
                    }
                    if (wrongOwner || (assigned >= 0 && assigned != slot.id)) wrong++
                }
            }
            return ReaderOcrRowSplitFixtures.Coverage(
                alpha,
                drawing.slots.sumOf { it.clippedAlphaPixels },
                missing,
                duplicates,
                wrong,
                foreign,
            )
        }
    }
}
