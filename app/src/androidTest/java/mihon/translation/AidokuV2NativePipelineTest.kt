package mihon.translation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.translation.CurrentModelDiagnostics
import eu.kanade.tachiyomi.data.translation.CurrentModelObservationState
import eu.kanade.tachiyomi.data.translation.CurrentModelRole
import eu.kanade.tachiyomi.data.translation.CurrentModelSelectionState
import eu.kanade.tachiyomi.data.translation.EngineConfigMapping
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import kotlinx.coroutines.runBlocking
import li.joye.yakuyomi.engine.Inpainter
import li.joye.yakuyomi.engine.InpainterConfig
import li.joye.yakuyomi.engine.PageAnalysis
import li.joye.yakuyomi.engine.PageProgress
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.RegionState
import li.joye.yakuyomi.engine.RenderConfig
import li.joye.yakuyomi.engine.Renderer
import li.joye.yakuyomi.engine.Yakuyomi
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.translation.service.TranslationPreferences
import java.io.File

/**
 * End-to-end ARM64 NCNN native verification for all 5 Aidoku V2 models + 3-gram character LM:
 *  - S1 `koharu_rfdetr_648.ncnn.{param,bin}`
 *  - S2 `manga_det_v03.ncnn.{param,bin}` + S2b `AidokuLineAssembly`
 *  - S3 `manga_rec_v03.ncnn.{param,bin}` / `manga_rec_v03_mixed.ncnn.param` + `manga_ngram_v03.bin` + Keep/Boxes
 *  - S4 `AidokuGrouping` + `AidokuRoleFilter`
 *  - S5 Single logical text-only LLM request (zero images sent) + partial resume (`PageProgress`)
 *  - S6 `mask_unet_s6.ncnn.{param,bin}` 6-channel glyph removal mask
 *  - S7 `aot_1024.ncnn.{param,bin}` whole-page aspect-preserving inpainting + `"boxfill"` `reRender`
 *  - Korean typesetting (`Renderer`) and `AGENTS.md` density/pixel invariants.
 */
@RunWith(AndroidJUnit4::class)
class AidokuV2NativePipelineTest {

    @Test(timeout = 120_000)
    fun resolveModelSetAndDiagnosticsObserveAllFiveAidokuV2ModelsAndNgram(): Unit = runBlocking {
        val context = requireIsolatedArm64Context()
        assertTrue("Expected hasAllModels == true", TranslationEngineConfig.hasAllModels(context))
        assertTrue("Expected modelsResolvable == true", TranslationEngineConfig.modelsResolvable(context))
        assertFalse("Expected modelsOutdated == false", TranslationEngineConfig.modelsOutdated(context))

        val presence = TranslationEngineConfig.modelPresence(context)
        assertEquals(5, presence.size)
        assertTrue("All 5 required roles must be present: $presence", presence.all { !it.optional && it.present })

        val bundle = checkNotNull(TranslationEngineConfig.resolveModelSet(context))
        assertEquals(19_054, bundle.alphabet.size)
        assertTrue(checkNotNull(bundle.models.layoutNcnn).endsWith("koharu_rfdetr_648.ncnn.param"))
        assertTrue(checkNotNull(bundle.models.detectorNcnn).endsWith("manga_det_v03.ncnn.param"))
        assertTrue(bundle.models.ocr.endsWith("manga_rec_v03.ncnn.param"))
        assertTrue(checkNotNull(bundle.models.maskUnetNcnn).endsWith("mask_unet_s6.ncnn.param"))
        assertTrue(checkNotNull(bundle.models.aotInpainterNcnn).endsWith("aot_1024.ncnn.param"))
        assertTrue(checkNotNull(bundle.models.ngramBin).endsWith("manga_ngram_v03.bin"))
        assertTrue(File(File(bundle.models.ocr).parentFile, "manga_rec_v03_mixed.ncnn.param").isFile)

        val observations = CurrentModelDiagnostics.capture(context)
        assertEquals(CurrentModelSelectionState.COMPLETE, observations.selectionState)
        assertEquals(13, observations.files.size)
        val byRole = observations.files.associateBy { it.role }
        for (role in CurrentModelRole.entries) {
            val row = checkNotNull(byRole[role]) { "Missing diagnostic observation for $role" }
            assertEquals("Expected OBSERVED for $role", CurrentModelObservationState.OBSERVED, row.state)
            assertNotNull(row.sha256)
            assertTrue("Expected non-empty bytes for $role", (row.observedBytes ?: 0L) > 0L)
        }
    }

    @Test(timeout = 240_000)
    fun aidokuV2FullPipelineTranslatesJapaneseMangaPageWithAot1024AndMaskUnetS6(): Unit = runBlocking {
        val context = requireIsolatedArm64Context()
        val bundle = checkNotNull(TranslationEngineConfig.resolveModelSet(context))

        FixtureTranslationServer("aidoku-v2-fixture").use { server ->
            val prefs = TranslationPreferences(InMemoryPreferenceStore()).apply {
                provider.set("custom")
                apiBase.set(server.base)
                model.set("aidoku-v2-fixture")
            }
            val cfg = EngineConfigMapping.buildEngineConfig(prefs, "auto_whole")
            assertEquals(1120, cfg.detector.dbnetInputSize)
            assertEquals(0.3f, cfg.ocr.minProb, 1e-6f)
            assertEquals(1024, cfg.inpainter.tileSize)
            assertEquals(12f, cfg.inpainter.maskDilate, 1e-6f)

            val page = buildSyntheticJapaneseMangaPage(density = 420)
            try {
                Yakuyomi.create(bundle.models, bundle.alphabet, apiKey = "", config = cfg).use { engine ->
                    val tWarm0 = System.nanoTime()
                    engine.warmUp()
                    val warmUpMs = (System.nanoTime() - tWarm0) / 1_000_000L

                    val tPage0 = System.nanoTime()
                    val result = engine.translatePage(page)
                    val pageWallMs = (System.nanoTime() - tPage0) / 1_000_000L

                    check(result is PageResult.Translated) { "Expected Translated, got $result" }
                    try {
                        val out = result.page
                        val analysis = checkNotNull(result.analysis)
                        val s6Mask = analysis.mask

                        // 1. Dimensions & Bitmap.density invariant.
                        assertEquals(page.width, out.width)
                        assertEquals(page.height, out.height)
                        assertEquals(420, out.density)
                        assertEquals(420, page.density)
                        assertFalse(page.isRecycled)

                        // 2. Single logical text-only HTTP request invariant.
                        assertEquals("Expected exactly 1 logical LLM request", 1, server.receipts.get())
                        assertEquals(1, server.requests.size)
                        val payloadJson = JSONArray(server.requests.single())
                        assertTrue("Expected >= 2 grouped dialogue blocks, got $payloadJson", payloadJson.length() >= 2)
                        val joinedOcr = buildString {
                            for (i in 0 until payloadJson.length()) {
                                append(payloadJson.getJSONObject(i).getString("text")).append(' ')
                            }
                        }
                        assertTrue(
                            "Expected Japanese speech recognized by manga_rec_v03 + manga_ngram_v03, got: $joinedOcr",
                            joinedOcr.any { it in '\u3040'..'\u9FFF' },
                        )

                        // 3. S6 mask_unet_s6 glyph mask (ARGB_8888: Color.WHITE=glyph, Color.BLACK=background)
                        //    has active stroke pixels inside balloons and 0 in outer margin.
                        assertEquals(page.width, s6Mask.width)
                        assertEquals(page.height, s6Mask.height)
                        val maskPixels = IntArray(s6Mask.width * s6Mask.height)
                        s6Mask.getPixels(maskPixels, 0, s6Mask.width, 0, 0, s6Mask.width, s6Mask.height)
                        val nonzeroMaskPixels = maskPixels.count { (it and 0xFF) > 0 }
                        assertTrue(
                            "Expected S6 mask_unet_s6 nonzero glyph pixels > 100, got $nonzeroMaskPixels",
                            nonzeroMaskPixels > 100,
                        )
                        // Outer top-left margin (0..24, 0..24) must have zero mask hits and identical pixels.
                        for (y in 0 until 24) {
                            for (x in 0 until 24) {
                                assertEquals(0, maskPixels[y * s6Mask.width + x] and 0xFF)
                                assertEquals(page.getPixel(x, y), out.getPixel(x, y))
                            }
                        }

                        // 4. Output inside speech balloons was modified (erased + Korean rendered).
                        var changedInsideBalloons = 0
                        for (region in analysis.regions) {
                            val x0 = region.x0.toInt().coerceIn(0, page.width - 1)
                            val x1 = region.x1.toInt().coerceIn(x0 + 1, page.width)
                            val y0 = region.y0.toInt().coerceIn(0, page.height - 1)
                            val y1 = region.y1.toInt().coerceIn(y0 + 1, page.height)
                            for (y in y0 until y1 step 2) {
                                for (x in x0 until x1 step 2) {
                                    if (page.getPixel(x, y) != out.getPixel(x, y)) changedInsideBalloons++
                                }
                            }
                        }
                        assertTrue(
                            "Expected modified balloon pixels > 50, got $changedInsideBalloons",
                            changedInsideBalloons > 50,
                        )

                        InstrumentationRegistry.getInstrumentation().sendStatus(
                            2,
                            Bundle().apply {
                                putLong("aidokuV2WarmUpMs", warmUpMs)
                                putLong("aidokuV2WarmPageMs", pageWallMs)
                                putLong("aidokuV2DetectMs", result.stats.detectMs)
                                putLong("aidokuV2OcrMs", result.stats.ocrMs)
                                putLong("aidokuV2TranslateMs", result.stats.translateMs)
                                putLong("aidokuV2InpaintMs", result.stats.inpaintMs)
                                putLong("aidokuV2RenderMs", result.stats.renderMs)
                                putInt("aidokuV2Lines", result.stats.lines)
                                putInt("aidokuV2Regions", result.stats.regions)
                                putInt("aidokuV2S6MaskPixels", nonzeroMaskPixels)
                                putString("aidokuV2RecognizedPreview", joinedOcr.trim())
                            },
                        )
                    } finally {
                        result.page.recycle()
                        result.analysis?.mask?.recycle()
                    }
                }
            } finally {
                page.recycle()
            }
            server.failure?.let { throw it }
        }
    }

    @Test(timeout = 240_000)
    fun partialResumeNeverReRequestsTranslatedRegionsAndReRenderWorksWithSavedS6Mask(): Unit = runBlocking {
        val context = requireIsolatedArm64Context()
        val bundle = checkNotNull(TranslationEngineConfig.resolveModelSet(context))

        FixtureTranslationServer("aidoku-v2-resume").use { server ->
            val strictPrefs = TranslationPreferences(InMemoryPreferenceStore()).apply {
                provider.set("custom")
                apiBase.set(server.base)
                model.set("aidoku-v2-resume")
                minProb.set("1.0")
            }
            val normalPrefs = TranslationPreferences(InMemoryPreferenceStore()).apply {
                provider.set("custom")
                apiBase.set(server.base)
                model.set("aidoku-v2-resume")
            }
            val strictCfg = EngineConfigMapping.buildEngineConfig(strictPrefs, "boxfill")
            val normalCfg = EngineConfigMapping.buildEngineConfig(normalPrefs, "boxfill")
            val page = buildSyntheticJapaneseMangaPage(density = 320)
            try {
                // 1. minProb = 1.0f produces PageResult.Partial (all regions OCR_PENDING, 0 HTTP requests)
                //    instead of dropping speech lines as "No text detected".
                val allPendingAnalysis = Yakuyomi.create(
                    bundle.models,
                    bundle.alphabet,
                    apiKey = "",
                    config = strictCfg,
                ).use { strictEngine ->
                    val first = strictEngine.translatePage(page)
                    check(first is PageResult.Partial) { "Expected Partial at minProb=1.0, got $first" }
                    assertEquals("Expected 0 HTTP requests when all lines are OCR_PENDING", 0, server.receipts.get())
                    val prog = checkNotNull(first.analysis.progress)
                    assertTrue("Expected >= 2 OCR_PENDING regions", prog.regions.size >= 2)
                    assertTrue(prog.regions.all { it.state == RegionState.OCR_PENDING })
                    first.page.recycle()
                    first.analysis
                }

                // 2. Construct a 1-TRANSLATED + remaining-OCR_PENDING journal from allPendingAnalysis,
                //    then resume with normal minProb = 0.30f: resumePage must ONLY request the remaining
                //    pending region(s) and NEVER re-request region 0!
                val baseProgress = checkNotNull(allPendingAnalysis.progress)
                val firstRegionDone = baseProgress.regions.mapIndexed { idx, reg ->
                    if (idx == 0) {
                        reg.copy(
                            state = RegionState.TRANSLATED,
                            lines = reg.lines.map { ln -> ln.copy(text = "約束の場所へ急ごう") },
                            translatedText = "약속 장소로 서두르자",
                        )
                    } else {
                        reg
                    }
                }
                val expectedRemainingCount = firstRegionDone.count { it.state == RegionState.OCR_PENDING }
                assertTrue(expectedRemainingCount >= 1)
                val oneDoneJournal = PageAnalysis(
                    mask = allPendingAnalysis.mask,
                    regions = emptyList(),
                    progress = PageProgress(page.width, page.height, firstRegionDone),
                )

                Yakuyomi.create(bundle.models, bundle.alphabet, apiKey = "", config = normalCfg).use { engine ->
                    val resumed = engine.resumePage(page, oneDoneJournal)
                    allPendingAnalysis.mask.recycle()
                    check(resumed is PageResult.Translated) { "Expected Translated on resumePage, got $resumed" }
                    try {
                        assertEquals("Expected exactly 1 HTTP request on resumePage", 1, server.receipts.get())
                        val resumedPayload = JSONArray(server.requests.single())
                        assertEquals(
                            "Partial resume must never re-request already translated region 0",
                            expectedRemainingCount,
                            resumedPayload.length(),
                        )

                        // 3. Verify reRender path (Inpainter + Renderer using saved S6 mask without re-running OCR/LLM).
                        val savedAnalysis = checkNotNull(resumed.analysis)
                        val aotPath = checkNotNull(TranslationEngineConfig.resolveInpaintModel(context))
                        Inpainter(aotPath, InpainterConfig(method = "boxfill")).use { boxfillInpainter ->
                            val cleaned = boxfillInpainter.inpaint(page, savedAnalysis.regions, savedAnalysis.mask)
                            try {
                                val rerendered = Renderer.render(cleaned, savedAnalysis.regions, RenderConfig(), null)
                                try {
                                    assertEquals(page.width, rerendered.width)
                                    assertEquals(page.height, rerendered.height)
                                    assertEquals(320, rerendered.density)
                                } finally {
                                    rerendered.recycle()
                                }
                            } finally {
                                if (cleaned !== page) cleaned.recycle()
                            }
                        }
                        assertEquals("reRender must not issue any additional LLM request", 1, server.receipts.get())
                    } finally {
                        resumed.page.recycle()
                        resumed.analysis?.mask?.recycle()
                    }
                }
            } finally {
                page.recycle()
            }
            server.failure?.let { throw it }
        }
    }

    companion object {
        private fun requireIsolatedArm64Context() =
            InstrumentationRegistry.getInstrumentation().targetContext.also { ctx ->
                check(ctx.packageName == "app.yomitori.yakuyomi.audit") {
                    "Isolated audit target required, got ${ctx.packageName}"
                }
                check(Process.is64Bit()) { "ARM64 64-bit process required for NCNN native pipeline verification" }
            }

        private fun buildSyntheticJapaneseMangaPage(density: Int): Bitmap {
            val w = 960
            val h = 1344
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                this.density = density
                eraseColor(Color.WHITE)
            }
            val canvas = Canvas(bmp)

            // Draw two distinct manga panel frames separated by a clean white vertical gutter (x = 460..500).
            val panelFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.rgb(228, 232, 238)
            }
            val frameBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 6f
                color = Color.BLACK
            }
            val rightPanel = RectF(504f, 64f, 912f, 1260f)
            val leftPanel = RectF(48f, 64f, 456f, 1260f)
            canvas.drawRect(rightPanel, panelFill)
            canvas.drawRect(leftPanel, panelFill)

            // Subtle screentone dots in panels so AOT-1024 reconstructs non-trivial background context.
            val tonePaint = Paint().apply { color = Color.rgb(196, 202, 212) }
            for (y in 90 until 1230 step 24) {
                for (x in 530 until 890 step 24) {
                    canvas.drawRect(x.toFloat(), y.toFloat(), x + 4f, y + 4f, tonePaint)
                }
                for (x in 74 until 430 step 24) {
                    canvas.drawRect(x.toFloat(), y.toFloat(), x + 4f, y + 4f, tonePaint)
                }
            }
            canvas.drawRect(rightPanel, frameBorder)
            canvas.drawRect(leftPanel, frameBorder)

            // Speech balloons (white fill + dark outline) in right and left panels.
            val balloonFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = Color.WHITE
            }
            val balloonStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 4f
                color = Color.BLACK
            }
            val rightBalloon = RectF(580f, 140f, 850f, 760f)
            val leftBalloon = RectF(110f, 200f, 390f, 820f)
            canvas.drawOval(rightBalloon, balloonFill)
            canvas.drawOval(rightBalloon, balloonStroke)
            canvas.drawOval(leftBalloon, balloonFill)
            canvas.drawOval(leftBalloon, balloonStroke)

            // Draw crisp vertical Japanese dialogue columns inside each speech balloon.
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 44f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            drawVerticalColumn(canvas, textPaint, "約束の場所へ", cx = 755f, topY = 265f, stepY = 54f)
            drawVerticalColumn(canvas, textPaint, "急ごう", cx = 675f, topY = 290f, stepY = 54f)
            drawVerticalColumn(canvas, textPaint, "待っていたよ", cx = 250f, topY = 325f, stepY = 54f)

            return bmp
        }

        private fun drawVerticalColumn(
            canvas: Canvas,
            paint: Paint,
            text: String,
            cx: Float,
            topY: Float,
            stepY: Float,
        ) {
            for ((idx, ch) in text.withIndex()) {
                canvas.drawText(ch.toString(), cx, topY + idx * stepY, paint)
            }
        }
    }
}
