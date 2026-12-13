package mihon.translation

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.RenderConfig
import li.joye.yakuyomi.engine.Renderer
import li.joye.yakuyomi.engine.TextLine
import li.joye.yakuyomi.engine.TextOrientation
import li.joye.yakuyomi.engine.TextRegion
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** Real Paint/Canvas layout comparisons using neutral text; no models, files, settings or Reader. */
@RunWith(AndroidJUnit4::class)
class VerticalWrappingRenderingTest {
    @Test
    fun verticalPunctuationKeepsItsNeighborsAndRejectsUnfittableGroups() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("verticalWrapping") == "true")
        check(args.getString("configureTranslation") != "true")
        val runId = checkNotNull(args.getString("verticalWrappingRunId"))
        check(UUID_PATTERN.matches(runId) && UUID.fromString(runId).toString() == runId)
        check(instrumentation.targetContext.packageName == "app.yomitori.yakuyomi.audit")
        check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS)

        val cases = listOf(
            LayoutCase("OPENING_BRACKET", "あ「い", "あ\n「い", 42f, 0, 0),
            LayoutCase("TCY_CLOSING_PUNCTUATION", "あい!?", "あい!?", 63f, 1, 0),
            LayoutCase("JAPANESE_CLOSING_HANGING", "あい、う", "あい、\nう", 63f, 1, 0),
            LayoutCase("UNFITTABLE_INSEPARABLE_GROUP", "「!?」", null, 21f, 0, 0),
        )
        val config = RenderConfig(
            orientation = TextOrientation.VERTICAL,
            fontBorder = false,
            fontSizeMin = 20,
            fontSizeMax = 20,
            fontScale = 1f,
            expandW = 1f,
            expandH = 1f,
            colTrim = 0,
            rowTrim = 0,
            colorMode = "mono",
            tateChuYoko = true,
        )
        val rows = JSONArray()
        val owned = ArrayList<Bitmap>()
        var source: Bitmap? = null
        var before: IntArray? = null
        var current: IntArray? = null
        var metadata: BitmapMetadata? = null
        var started = 0
        var completed = 0
        var matched = 0
        var mismatched = 0
        var recycled = 0
        var prematurelyRecycled = 0
        var clearedArrays = 0
        var failure: Throwable? = null
        fun counts() = JSONObject().put("caseCount", cases.size)
            .put("casesStarted", started).put("casesCompleted", completed)
            .put("caseMatches", matched).put("caseMismatches", mismatched)
            .put("ownedBitmapsCreated", owned.size).put("ownedBitmapsRecycledByTest", recycled)
            .put("ownedBitmapsAlreadyRecycledBeforeCleanup", prematurelyRecycled)
            .put("pixelArraysClearedByTest", clearedArrays)
        fun progress(phase: String) = instrumentation.sendStatus(
            2,
            Bundle().apply {
                putString(
                    "verticalWrappingProgress",
                    JSONObject().put("schemaVersion", 1).put("scope", SCOPE).put("runId", runId)
                        .put("phase", phase).put("counts", counts()).toString(),
                )
            },
        )
        fun retain(bitmap: Bitmap): Bitmap {
            check(owned.none { it === bitmap }) { "RENDERER_RETURNED_BORROWED_OR_REUSED_BITMAP" }
            owned.add(bitmap)
            return bitmap
        }
        try {
            progress("PREPARE_SOURCE")
            val page = retain(Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)).apply {
                density = 480
                eraseColor(Color.WHITE)
            }
            source = page
            val savedPixels = IntArray(page.width * page.height)
            before = savedPixels
            val observedPixels = IntArray(savedPixels.size)
            current = observedPixels
            page.getPixels(savedPixels, 0, page.width, 0, 0, page.width, page.height)
            metadata = BitmapMetadata.of(page)

            for ((index, case) in cases.withIndex()) {
                progress("CASE_$index")
                started++
                var rejected = false
                var pixelExact: Boolean? = null
                var visibleInk: Boolean? = null
                if (case.expectedText == null) {
                    try {
                        retain(Renderer.render(page, listOf(region(case.text, case.height)), config))
                    } catch (error: IllegalStateException) {
                        if (error.message != MINIMUM_FONT_REJECTION) throw error
                        rejected = true
                    }
                } else {
                    val actual = retain(
                        Renderer.render(
                            page,
                            listOf(region(case.text, case.height)),
                            config.copy(colTrim = case.colTrim),
                        ),
                    )
                    // Explicit paragraphs or extra capacity fix the expected cell placement without
                    // invoking the forced boundary being checked. Both sides use the same glyph renderer.
                    val expected = retain(
                        Renderer.render(
                            page,
                            listOf(region(case.expectedText, case.height)),
                            config.copy(colTrim = case.expectedColTrim),
                        ),
                    )
                    pixelExact = actual.sameAs(expected)
                    visibleInk = !page.sameAs(actual) && !page.sameAs(expected)
                }
                page.getPixels(observedPixels, 0, page.width, 0, 0, page.width, page.height)
                val pixelsPreserved = savedPixels.contentEquals(observedPixels)
                val metadataPreserved = BitmapMetadata.of(page) == metadata
                val matches = pixelsPreserved && metadataPreserved && if (case.expectedText == null) {
                    rejected
                } else {
                    !rejected && pixelExact == true && visibleInk == true
                }
                completed++
                if (matches) matched++ else mismatched++
                rows.put(
                    JSONObject().put("id", case.id).put("expectedRejection", case.expectedText == null)
                        .put("minimumFontLayoutRejected", rejected)
                        .put("pixelExact", pixelExact ?: JSONObject.NULL)
                        .put("visibleInkOnBothSides", visibleInk ?: JSONObject.NULL)
                        .put("borrowedPixelsPreserved", pixelsPreserved)
                        .put("borrowedMetadataPreserved", metadataPreserved).put("matches", matches),
                )
            }
            if (mismatched != 0) throw AssertionError("VERTICAL_PUNCTUATION_LAYOUT_MISMATCH")
        } catch (error: Throwable) {
            failure = error
        } finally {
            for (bitmap in owned.asReversed()) {
                try {
                    if (bitmap.isRecycled) {
                        prematurelyRecycled++
                    } else {
                        bitmap.recycle()
                        recycled++
                    }
                } catch (error: Throwable) {
                    val prior = failure
                    if (prior == null) failure = error else prior.addSuppressed(error)
                }
            }
            before?.fill(0)
            if (before != null) clearedArrays++
            current?.fill(0)
            if (current != null) clearedArrays++
            val complete = completed == cases.size
            val cleanupComplete = recycled == owned.size && prematurelyRecycled == 0 && clearedArrays == 2
            if (!cleanupComplete && failure == null) failure = AssertionError("VERTICAL_LAYOUT_CLEANUP_INCOMPLETE")
            val evidence = JSONObject().put("schemaVersion", 1).put("scope", SCOPE).put("runId", runId)
                .put("phase", "TERMINAL").put("collectionComplete", complete)
                .put("passed", failure == null && complete && mismatched == 0 && cleanupComplete)
                .put("failureClass", failure?.javaClass?.name ?: JSONObject.NULL)
                .put("counts", counts()).put("cases", rows).put("cleanupComplete", cleanupComplete)
                .put("actualRendererRenderRequested", true).put("pixelOracle", "EXPLICIT_PARAGRAPHS_OR_CAPACITY")
                .put("borrowedSourceCreated", source != null).put("sourceDensity", metadata?.density ?: JSONObject.NULL)
                .put("modelInferenceCallsRequestedByTest", 0).put("ocrOwnersRequestedByTest", 0)
                .put("detectorOwnersRequestedByTest", 0).put("ortSessionsRequestedByTest", 0)
                .put("modelFileReadsRequestedByTest", 0).put("userDataFileReadsRequestedByTest", 0)
                .put("reportFileWritesRequestedByTest", 0).put("networkRequestsRequestedByTest", 0)
                .put("settingsWritesRequestedByTest", 0).put("databaseCallsRequestedByTest", 0)
                .put("readerCallsRequestedByTest", 0)
                .put("zeroCountersScope", "DIRECT_TEST_REQUESTS_ONLY_NOT_PROCESS_STARTUP_PROOF")
                .put("rendererInternalAllocationsMeasured", false).put("wholeProcessNativeCallsMeasured", false)
                .put("imageOcrQualityEvaluated", false).put("actualReaderPathEvaluated", false)
            val raw = evidence.toString()
            check(raw.toByteArray(Charsets.UTF_8).size <= 32768)
            instrumentation.sendStatus(2, Bundle().apply { putString("verticalWrappingEvidence", raw) })
        }
        failure?.let { throw it }
        check(completed == cases.size)
    }

    private data class LayoutCase(
        val id: String,
        val text: String,
        val expectedText: String?,
        val height: Float,
        val colTrim: Int,
        val expectedColTrim: Int,
    )

    private data class BitmapMetadata(
        val width: Int,
        val height: Int,
        val density: Int,
        val config: Bitmap.Config?,
        val alpha: Boolean,
        val premultiplied: Boolean,
        val mutable: Boolean,
        val rowBytes: Int,
        val allocationBytes: Int,
        val colorSpace: String?,
    ) {
        companion object {
            fun of(bitmap: Bitmap) = BitmapMetadata(
                bitmap.width, bitmap.height, bitmap.density, bitmap.config, bitmap.hasAlpha(), bitmap.isPremultiplied,
                bitmap.isMutable, bitmap.rowBytes, bitmap.allocationByteCount,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) bitmap.colorSpace?.name else null,
            )
        }
    }

    private fun region(text: String, height: Float): TextRegion {
        val left = 60f
        val top = 70f
        val right = 180f
        val bottom = top + height
        return TextRegion(
            listOf(TextLine(listOf(Pt(left, top), Pt(right, top), Pt(right, bottom), Pt(left, bottom)), 1f)),
            "v",
            0f,
            (left + right) / 2f,
            (top + bottom) / 2f,
            right - left,
            height,
        ).apply { translatedText = text }
    }

    companion object {
        private const val SCOPE = "VERTICAL_PUNCTUATION_RENDERING_ONLY"
        private const val MINIMUM_FONT_REJECTION =
            "Translation does not fit its text region at the minimum font size"
        private val UUID_PATTERN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}
