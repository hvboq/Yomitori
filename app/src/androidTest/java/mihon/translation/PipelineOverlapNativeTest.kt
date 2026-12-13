package mihon.translation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.Detector
import li.joye.yakuyomi.engine.EngineConfig
import li.joye.yakuyomi.engine.EngineTrace
import li.joye.yakuyomi.engine.Grouping
import li.joye.yakuyomi.engine.Inpainter
import li.joye.yakuyomi.engine.InpainterConfig
import li.joye.yakuyomi.engine.Ocr
import li.joye.yakuyomi.engine.OcrConfig
import li.joye.yakuyomi.engine.PageAnalysis
import li.joye.yakuyomi.engine.PageProgress
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.Pipeline
import li.joye.yakuyomi.engine.ProcessingStage
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.RegionState
import li.joye.yakuyomi.engine.RenderConfig
import li.joye.yakuyomi.engine.Renderer
import li.joye.yakuyomi.engine.TextLine
import li.joye.yakuyomi.engine.TextOrientation
import li.joye.yakuyomi.engine.TextRegion
import li.joye.yakuyomi.engine.Translator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * On-device ARM64 verification for S4 speculative translate||inpaint overlap (flat boxfill +
 * textured gradient AOT), TextFilter mismatch fallback, failure precedence, cancellation safety,
 * partial resume overlap, and C-OCR2b hi-res overhang cleaning in both AOT and boxfill modes.
 */
@RunWith(AndroidJUnit4::class)
class PipelineOverlapNativeTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun modelPath(name: String): String = File(context.filesDir, "models/$name.ncnn.param").path

    private suspend fun requireAuditArm64AndIdle() {
        check(context.packageName == "app.yomitori.yakuyomi.audit") {
            "Isolated audit package required"
        }
        check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS) {
            "ARM64 process required"
        }
        Injekt.get<TranslationEngineService>().shutdown()
    }

    private fun loadAlphabet(): List<String> =
        context.assets.open("models/alphabet-all-v5.txt").bufferedReader().use { it.readLines() }

    private fun fixedRenderConfig() = RenderConfig(
        orientation = TextOrientation.HORIZONTAL,
        fontSizeMin = 24,
        fontSizeMax = 34,
        fontScale = 1f,
    )

    @Test
    fun flatBoxfillOverlapTimingAndBitExactParityVsSequential(): Unit = runBlocking {
        requireAuditArm64AndIdle()
        withTimeout(180_000) {
            val page = whiteBubblesPage()
            val beforePixels = page.pixels()
            val renderCfg = fixedRenderConfig()
            val inpaintCfg = InpainterConfig(method = "boxfill")
            val engineCfg = EngineConfig(
                ocr = OcrConfig(concurrency = 1),
                inpainter = inpaintCfg,
                render = renderCfg,
            )
            val translator = object : Translator {
                override suspend fun translate(queries: List<String>): List<String> {
                    delay(300)
                    return queries.mapIndexed { idx, _ -> "평면 번역 문장 ${idx + 1}." }
                }
            }
            var result: PageResult? = null
            var seqCleaned: Bitmap? = null
            var seqRendered: Bitmap? = null
            try {
                Detector(modelPath("dbnet_detect")).use { detector ->
                    Ocr(modelPath("ocr_48px_ctc"), loadAlphabet(), engineCfg.ocr).use { ocr ->
                        Inpainter(null, inpaintCfg).use { inpainter ->
                            val pipeline = Pipeline(detector, ocr, translator, inpainter, engineCfg, Typeface.DEFAULT)
                            pipeline.warmUp()
                            result = pipeline.translatePage(page)
                            val translated = result as? PageResult.Translated
                            assertNotNull("Expected PageResult.Translated, got $result", translated)
                            val analysis = requireNotNull(translated!!.analysis)
                            assertTrue("Expected at least 2 detected regions", analysis.regions.size >= 2)
                            assertTrue(
                                "Overlapped wallMs (${translated.stats.wallMs}) must be < " +
                                    "totalMs (${translated.stats.totalMs})",
                                translated.stats.wallMs < translated.stats.totalMs,
                            )

                            // Sequential control: run Inpainter + Renderer directly and compare bit-for-bit.
                            val seqRegions = analysis.regions.map { cloneForSequential(it) }
                            seqCleaned = inpainter.inpaint(page, seqRegions, analysis.mask)
                            seqRendered = Renderer.render(
                                requireNotNull(seqCleaned),
                                seqRegions,
                                renderCfg,
                                Typeface.DEFAULT,
                            )
                            assertTrue(
                                "Overlapped boxfill output must be bit-exact with sequential execution",
                                translated.page.sameAs(seqRendered),
                            )
                        }
                    }
                }
                assertArrayEquals("Source bitmap must remain unmutated", beforePixels, page.pixels())
            } finally {
                seqRendered?.recycle()
                seqCleaned?.recycle()
                releaseResult(result, page)
                page.recycle()
            }
        }
    }

    @Test
    fun texturedGradientAotOverlapTracesThreadContextAndMatchesSequentialAot(): Unit = runBlocking {
        requireAuditArm64AndIdle()
        withTimeout(240_000) {
            val page = gradientBubblesPage()
            val beforePixels = page.pixels()
            val renderCfg = fixedRenderConfig()
            val inpaintCfg = InpainterConfig(method = "aot", tileSize = 768)
            val engineCfg = EngineConfig(
                ocr = OcrConfig(concurrency = 1),
                inpainter = inpaintCfg,
                render = renderCfg,
            )
            val roleLocal = ThreadLocal<String?>()
            val expectedRole = "overlap-aot-context-role"
            val inpaintCallCount = AtomicInteger()
            val inpaintCallAtNs = AtomicLong(0L)
            val translateReturnAtNs = AtomicLong(0L)
            val observedRoleInAot = AtomicReference<String?>()

            val translator = object : Translator {
                override suspend fun translate(queries: List<String>): List<String> {
                    delay(500)
                    translateReturnAtNs.set(System.nanoTime())
                    return queries.mapIndexed { idx, _ -> "그라데이션 번역 ${idx + 1}." }
                }
            }

            var result: PageResult? = null
            var seqCleaned: Bitmap? = null
            var seqRendered: Bitmap? = null
            val previousSink = EngineTrace.sink
            try {
                Detector(modelPath("dbnet_detect")).use { detector ->
                    Ocr(modelPath("ocr_48px_ctc"), loadAlphabet(), engineCfg.ocr).use { ocr ->
                        Inpainter(modelPath("mit_aot_fixed512"), inpaintCfg).use { inpainter ->
                            val pipeline = Pipeline(detector, ocr, translator, inpainter, engineCfg, Typeface.DEFAULT)
                            pipeline.warmUp()
                            EngineTrace.sink = { message ->
                                if (message.startsWith("ncnn.inpaint.call ")) {
                                    inpaintCallCount.incrementAndGet()
                                    inpaintCallAtNs.compareAndSet(0L, System.nanoTime())
                                    observedRoleInAot.compareAndSet(null, roleLocal.get())
                                }
                                previousSink?.invoke(message)
                            }
                            result = withContext(roleLocal.asContextElement(expectedRole)) {
                                pipeline.translatePage(page)
                            }
                            EngineTrace.sink = previousSink

                            val translated = result as? PageResult.Translated
                            assertNotNull("Expected PageResult.Translated, got $result", translated)
                            val analysis = requireNotNull(translated!!.analysis)
                            assertTrue("Gradient fixture must detect regions", analysis.regions.isNotEmpty())
                            assertTrue("Gradient bubbles must stay onArt=true", analysis.regions.all { it.onArt })
                            val savedProgress = requireNotNull(analysis.progress)
                            assertEquals(
                                "Persisted progress onArt must match post-inpaint analysis regions",
                                analysis.regions.map { it.onArt },
                                savedProgress.regions.map { it.onArt },
                            )
                            assertTrue(
                                "Persisted progress gradient bubbles must stay onArt=true",
                                savedProgress.regions.all { it.onArt },
                            )
                            assertEquals("Expected exactly one native AOT call", 1, inpaintCallCount.get())
                            assertTrue("ncnn.inpaint.call timestamp must be recorded", inpaintCallAtNs.get() > 0L)
                            assertTrue("Translator return timestamp must be recorded", translateReturnAtNs.get() > 0L)
                            assertTrue(
                                "ncnn.inpaint.call (${inpaintCallAtNs.get()}) must start BEFORE " +
                                    "translator.translate returns (${translateReturnAtNs.get()})",
                                inpaintCallAtNs.get() < translateReturnAtNs.get(),
                            )
                            assertEquals(
                                "ThreadContextElement must propagate into speculative AOT coroutine",
                                expectedRole,
                                observedRoleInAot.get(),
                            )
                            assertTrue(
                                "Overlapped AOT wallMs (${translated.stats.wallMs}) must be < " +
                                    "totalMs (${translated.stats.totalMs})",
                                translated.stats.wallMs < translated.stats.totalMs,
                            )

                            // Sequential AOT parity check.
                            val seqRegions = analysis.regions.map { cloneForSequential(it) }
                            seqCleaned = inpainter.inpaint(page, seqRegions, analysis.mask)
                            assertEquals(
                                "onArt metadata must match sequential AOT",
                                seqRegions.map { it.onArt },
                                analysis.regions.map { it.onArt },
                            )
                            seqRendered = Renderer.render(
                                requireNotNull(seqCleaned),
                                seqRegions,
                                renderCfg,
                                Typeface.DEFAULT,
                            )
                            assertTrue(
                                "Overlapped AOT rendered bitmap must be Bitmap.sameAs identical to sequential AOT",
                                translated.page.sameAs(seqRendered),
                            )
                        }
                    }
                }
                assertArrayEquals("Source bitmap must remain unmutated", beforePixels, page.pixels())
            } finally {
                EngineTrace.sink = previousSink
                seqRendered?.recycle()
                seqCleaned?.recycle()
                releaseResult(result, page)
                page.recycle()
            }
        }
    }

    @Test
    fun textFilterMismatchFallsBackToSequentialInpaintAndPreservesFilteredRegion(): Unit = runBlocking {
        requireAuditArm64AndIdle()
        withTimeout(180_000) {
            val page = whiteBubblesPage()
            val beforePixels = page.pixels()
            val renderCfg = fixedRenderConfig()
            val inpaintCfg = InpainterConfig(method = "boxfill")
            val engineCfg = EngineConfig(
                ocr = OcrConfig(concurrency = 1),
                inpainter = inpaintCfg,
                render = renderCfg,
            )
            // First region returns "123" (dropped by TextFilter); remaining regions translate normally.
            val translator = object : Translator {
                override suspend fun translate(queries: List<String>): List<String> {
                    delay(250)
                    return queries.mapIndexed { idx, _ ->
                        if (idx == 0) "123" else "번역 완료 문장 ${idx + 1}."
                    }
                }
            }
            var result: PageResult? = null
            try {
                Detector(modelPath("dbnet_detect")).use { detector ->
                    Ocr(modelPath("ocr_48px_ctc"), loadAlphabet(), engineCfg.ocr).use { ocr ->
                        Inpainter(null, inpaintCfg).use { inpainter ->
                            val pipeline = Pipeline(detector, ocr, translator, inpainter, engineCfg, Typeface.DEFAULT)
                            result = pipeline.translatePage(page)
                        }
                    }
                }
                val translated = result as? PageResult.Translated
                assertNotNull("Expected PageResult.Translated, got $result", translated)
                val regions = requireNotNull(translated!!.analysis).regions
                assertTrue("Expected at least 2 regions", regions.size >= 2)
                assertTrue("Filtered region 0 must have preserveOriginal=true", regions[0].preserveOriginal)
                assertTrue("Remaining regions must be translated", regions.drop(1).all { !it.preserveOriginal })

                val afterPixels = translated.page.pixels()
                val filtered = regions[0]
                val x0 = filtered.x0.toInt().coerceIn(0, page.width - 1)
                val y0 = filtered.y0.toInt().coerceIn(0, page.height - 1)
                val x1 = filtered.x1.toInt().coerceIn(x0 + 1, page.width)
                val y1 = filtered.y1.toInt().coerceIn(y0 + 1, page.height)
                for (y in y0 until y1) {
                    for (x in x0 until x1) {
                        val idx = y * page.width + x
                        assertEquals(
                            "Filtered region pixel at ($x,$y) must survive bit-for-bit after fallback",
                            beforePixels[idx],
                            afterPixels[idx],
                        )
                    }
                }
                assertFalse("Translated regions must change output pixels", beforePixels.contentEquals(afterPixels))
                assertArrayEquals("Source bitmap must remain unmutated", beforePixels, page.pixels())
            } finally {
                releaseResult(result, page)
                page.recycle()
            }
        }
    }

    @Test
    fun translateFailurePreservesTranslateStagePrecedenceAndSourceIntegrity(): Unit = runBlocking {
        requireAuditArm64AndIdle()
        withTimeout(180_000) {
            val page = whiteBubblesPage()
            val beforePixels = page.pixels()
            val inpaintCfg = InpainterConfig(method = "boxfill")
            val engineCfg = EngineConfig(
                ocr = OcrConfig(concurrency = 1),
                inpainter = inpaintCfg,
                render = fixedRenderConfig(),
            )
            val translator = object : Translator {
                override suspend fun translate(queries: List<String>): List<String> {
                    // Let speculative boxfill run to completion before failing translation.
                    delay(250)
                    throw IllegalStateException("forced-translate-failure")
                }
            }
            var result: PageResult? = null
            try {
                Detector(modelPath("dbnet_detect")).use { detector ->
                    Ocr(modelPath("ocr_48px_ctc"), loadAlphabet(), engineCfg.ocr).use { ocr ->
                        Inpainter(null, inpaintCfg).use { inpainter ->
                            val pipeline = Pipeline(detector, ocr, translator, inpainter, engineCfg, Typeface.DEFAULT)
                            result = pipeline.translatePage(page)
                        }
                    }
                }
                val failed = result as? PageResult.Failed
                assertNotNull("Expected PageResult.Failed, got $result", failed)
                assertEquals(ProcessingStage.TRANSLATE, failed!!.failure?.stage)
                assertTrue("Failure reason must attribute translate stage", failed.reason.startsWith("translate:"))
                assertFalse("Source bitmap must remain alive", page.isRecycled)
                assertArrayEquals("Source bitmap must remain unmutated", beforePixels, page.pixels())
            } finally {
                releaseResult(result, page)
                page.recycle()
            }
        }
    }

    @Test
    fun midTranslateCancellationPropagatesCleanlyAndPreservesSource(): Unit = runBlocking {
        requireAuditArm64AndIdle()
        withTimeout(240_000) {
            val page = gradientBubblesPage()
            val beforePixels = page.pixels()
            val inpaintCfg = InpainterConfig(method = "aot", tileSize = 768)
            val engineCfg = EngineConfig(
                ocr = OcrConfig(concurrency = 1),
                inpainter = inpaintCfg,
                render = fixedRenderConfig(),
            )
            val translatorEntered = CompletableDeferred<Unit>()
            val translator = object : Translator {
                override suspend fun translate(queries: List<String>): List<String> {
                    translatorEntered.complete(Unit)
                    delay(10_000)
                    return queries.map { "취소되어야 함" }
                }
            }
            val enters = AtomicInteger()
            val exits = AtomicInteger()
            val previousSink = EngineTrace.sink
            var unexpectedResult: PageResult? = null
            try {
                Detector(modelPath("dbnet_detect")).use { detector ->
                    Ocr(modelPath("ocr_48px_ctc"), loadAlphabet(), engineCfg.ocr).use { ocr ->
                        Inpainter(modelPath("mit_aot_fixed512"), inpaintCfg).use { inpainter ->
                            val pipeline = Pipeline(detector, ocr, translator, inpainter, engineCfg, Typeface.DEFAULT)
                            pipeline.warmUp()
                            EngineTrace.sink = { message ->
                                if (message.startsWith("ncnn.inpaint.enter ")) enters.incrementAndGet()
                                if (message.startsWith("ncnn.inpaint.exit ")) exits.incrementAndGet()
                                previousSink?.invoke(message)
                            }
                            val job = async {
                                pipeline.translatePage(page).also { unexpectedResult = it }
                            }
                            translatorEntered.await()
                            delay(100)
                            job.cancel()
                            var caughtCancel = false
                            try {
                                job.await()
                            } catch (_: CancellationException) {
                                caughtCancel = true
                            }
                            assertTrue("CancellationException must propagate to caller", caughtCancel)
                            assertTrue("Child job must be cancelled", job.isCancelled)
                            assertEquals(
                                "Every started native AOT forward must exit before processPage unwinds",
                                enters.get(),
                                exits.get(),
                            )
                        }
                    }
                }
                assertFalse("Source bitmap must remain alive", page.isRecycled)
                assertArrayEquals("Source bitmap must remain unmutated", beforePixels, page.pixels())
            } finally {
                EngineTrace.sink = previousSink
                releaseResult(unexpectedResult, page)
                page.recycle()
            }
        }
    }

    @Test
    fun partialResumeOverlapPreservesPriorTranslationAndCompletesPendingRegion(): Unit = runBlocking {
        requireAuditArm64AndIdle()
        withTimeout(240_000) {
            val page = gradientBubblesPage()
            val beforePixels = page.pixels()
            val renderCfg = fixedRenderConfig()
            val inpaintCfg = InpainterConfig(method = "aot", tileSize = 768)
            val engineCfg = EngineConfig(
                ocr = OcrConfig(concurrency = 1),
                inpainter = inpaintCfg,
                render = renderCfg,
            )
            val seenQueries = AtomicReference<List<String>>(emptyList())
            val inpaintCallAtNs = AtomicLong(0L)
            val translateReturnAtNs = AtomicLong(0L)
            val translator = object : Translator {
                override suspend fun translate(queries: List<String>): List<String> {
                    seenQueries.set(queries)
                    delay(500)
                    translateReturnAtNs.set(System.nanoTime())
                    return queries.mapIndexed { idx, _ -> "재개된 번역 ${idx + 1}." }
                }
            }
            var savedMask: Bitmap? = null
            var result: PageResult? = null
            val previousSink = EngineTrace.sink
            try {
                Detector(modelPath("dbnet_detect")).use { detector ->
                    Ocr(modelPath("ocr_48px_ctc"), loadAlphabet(), engineCfg.ocr).use { ocr ->
                        val detection = detector.detect(page)
                        savedMask = detection.textMask
                        val savedMaskBefore = detection.textMask.pixels()
                        ocr.recognize(page, detection.lines)
                        val regions = Grouping.group(detection.lines)
                        assertTrue("Expected at least 2 regions for partial resume", regions.size >= 2)

                        // Mark region 0 as already translated and regions[1..] as OCR_PENDING.
                        regions[0].translatedText = "기존 번역입니다."
                        val states = regions.mapIndexed { index, region ->
                            if (index == 0) {
                                RegionState.TRANSLATED
                            } else {
                                region.translatedText = ""
                                region.lines.forEach { it.text = "" }
                                RegionState.OCR_PENDING
                            }
                        }
                        val progress = PageProgress.capture(page.width, page.height, regions, states)
                        val previousAnalysis = PageAnalysis(detection.textMask, regions, progress)

                        Inpainter(modelPath("mit_aot_fixed512"), inpaintCfg).use { inpainter ->
                            val pipeline = Pipeline(detector, ocr, translator, inpainter, engineCfg, Typeface.DEFAULT)
                            pipeline.warmUp()
                            EngineTrace.sink = { message ->
                                if (message.startsWith("ncnn.inpaint.call ")) {
                                    inpaintCallAtNs.compareAndSet(0L, System.nanoTime())
                                }
                                previousSink?.invoke(message)
                            }
                            result = pipeline.resumePage(page, previousAnalysis)
                            EngineTrace.sink = previousSink
                        }

                        val translated = result as? PageResult.Translated
                        assertNotNull("Expected PageResult.Translated on resume, got $result", translated)
                        val finalRegions = requireNotNull(translated!!.analysis).regions
                        assertEquals(regions.size, finalRegions.size)
                        assertEquals(
                            "Partial resume must only translate pending regions",
                            regions.size - 1,
                            seenQueries.get().size,
                        )
                        assertEquals("기존 번역입니다.", finalRegions[0].translatedText)
                        for (i in 1 until finalRegions.size) {
                            assertEquals("재개된 번역 $i.", finalRegions[i].translatedText)
                        }
                        assertTrue(
                            "Partial resume AOT must overlap before translate returns",
                            inpaintCallAtNs.get() in 1L until translateReturnAtNs.get(),
                        )
                        assertTrue(
                            "Partial resume wallMs (${translated.stats.wallMs}) must be < " +
                                "totalMs (${translated.stats.totalMs})",
                            translated.stats.wallMs < translated.stats.totalMs,
                        )
                        assertFalse("Caller-owned previous mask must stay unrecycled", detection.textMask.isRecycled)
                        assertArrayEquals(
                            "Caller-owned previous mask must remain unmutated",
                            savedMaskBefore,
                            detection.textMask.pixels(),
                        )
                    }
                }
                assertArrayEquals("Source bitmap must remain unmutated", beforePixels, page.pixels())
            } finally {
                EngineTrace.sink = previousSink
                releaseResult(result, page)
                savedMask?.recycle()
                page.recycle()
            }
        }
    }

    @Test
    fun hiResVerticalOverhangStemAndDetachedDotCleanedInBothAotAndBoxfill(): Unit = runBlocking {
        requireAuditArm64AndIdle()
        withTimeout(180_000) {
            val side = 640
            val page = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
            val mask = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
            // Hi-res 60px-wide vertical bubble (lineCross = 60 -> reachPx = 20, detachedMaxGap = 13).
            val verticalLine = TextLine(
                listOf(Pt(160f, 100f), Pt(220f, 100f), Pt(220f, 280f), Pt(160f, 280f)),
                1f,
            ).apply { direction = "v" }
            val bubble = TextRegion(listOf(verticalLine), "v")
            val protectedCaption = TextRegion(
                listOf(
                    TextLine(
                        listOf(Pt(280f, 260f), Pt(420f, 260f), Pt(420f, 340f), Pt(280f, 340f)),
                        1f,
                    ).apply { direction = "h" },
                ),
                "h",
            ).apply { preserveOriginal = true }

            val paint = Paint()
            Canvas(page).apply {
                paint.color = Color.BLACK
                // Main body strokes inside allow (y1 + pad = 296).
                drawRect(176f, 120f, 204f, 292f, paint)
                // Overhanging '!' stem (y=292..306, extending 10px past bboxPad 296).
                drawRect(186f, 292f, 194f, 306f, paint)
                // Detached '!' dot 4px below stem (y=310..314, reaching 18px beyond bboxPad; center 16px beyond).
                drawRect(186f, 310f, 194f, 314f, paint)
                // Protected nearby caption must remain pixel-identical.
                paint.color = Color.BLUE
                drawRect(290f, 270f, 410f, 330f, paint)
            }
            Canvas(mask).apply {
                paint.color = Color.WHITE
                drawRect(176f, 120f, 204f, 292f, paint)
                drawRect(186f, 292f, 194f, 306f, paint)
                drawRect(186f, 310f, 194f, 314f, paint)
                drawRect(290f, 270f, 410f, 330f, paint)
            }

            val beforePixels = page.pixels()
            val previousSink = EngineTrace.sink
            try {
                // 1. AOT mode (flat white shortcut should handle entire overhang with 0 AOT calls).
                val aotCalls = AtomicInteger()
                EngineTrace.sink = { message ->
                    if (message.startsWith("ncnn.inpaint.call ")) aotCalls.incrementAndGet()
                    previousSink?.invoke(message)
                }
                Inpainter(modelPath("mit_aot_fixed512"), InpainterConfig(method = "aot")).use { inpainter ->
                    val cleaned = inpainter.inpaint(page, listOf(bubble, protectedCaption), mask)
                    try {
                        assertEquals(
                            "Flat hi-res white bubble must use flat shortcut with 0 AOT calls",
                            0,
                            aotCalls.get(),
                        )
                        assertFalse(bubble.onArt)
                        val after = cleaned.pixels()
                        for (y in 292 until 306) {
                            for (x in 186 until 194) {
                                assertEquals("AOT missed hi-res stem at ($x,$y)", Color.WHITE, after[y * side + x])
                            }
                        }
                        for (y in 310 until 314) {
                            for (x in 186 until 194) {
                                assertEquals(
                                    "AOT missed hi-res detached dot at ($x,$y)",
                                    Color.WHITE,
                                    after[y * side + x],
                                )
                            }
                        }
                        for (y in 260 until 340) {
                            for (x in 280 until 420) {
                                assertEquals(
                                    "Protected caption modified in AOT at ($x,$y)",
                                    beforePixels[y * side + x],
                                    after[y * side + x],
                                )
                            }
                        }
                    } finally {
                        cleaned.recycle()
                    }
                }
                EngineTrace.sink = previousSink

                // 2. Boxfill mode.
                Inpainter(null, InpainterConfig(method = "boxfill")).use { inpainter ->
                    val cleaned = inpainter.inpaint(page, listOf(bubble, protectedCaption), mask)
                    try {
                        val after = cleaned.pixels()
                        for (y in 292 until 306) {
                            for (x in 186 until 194) {
                                assertEquals("Boxfill missed hi-res stem at ($x,$y)", Color.WHITE, after[y * side + x])
                            }
                        }
                        for (y in 310 until 314) {
                            for (x in 186 until 194) {
                                assertEquals(
                                    "Boxfill missed hi-res detached dot at ($x,$y)",
                                    Color.WHITE,
                                    after[y * side + x],
                                )
                            }
                        }
                        for (y in 260 until 340) {
                            for (x in 280 until 420) {
                                assertEquals(
                                    "Protected caption modified in boxfill at ($x,$y)",
                                    beforePixels[y * side + x],
                                    after[y * side + x],
                                )
                            }
                        }
                    } finally {
                        cleaned.recycle()
                    }
                }
                assertArrayEquals("Source bitmap must remain unmutated", beforePixels, page.pixels())
            } finally {
                EngineTrace.sink = previousSink
                mask.recycle()
                page.recycle()
            }
        }
    }

    private fun cloneForSequential(region: TextRegion): TextRegion = TextRegion(
        lines = region.lines.map { line ->
            TextLine(line.quad.map { Pt(it.x, it.y) }, line.score).apply {
                direction = line.direction
                text = line.text
            }
        },
        direction = region.direction,
        angle = region.angle,
        cx = region.cx,
        cy = region.cy,
        boxW = region.boxW,
        boxH = region.boxH,
    ).apply {
        translatedText = region.translatedText
        preserveOriginal = region.preserveOriginal
    }

    private fun releaseResult(result: PageResult?, original: Bitmap) {
        when (result) {
            is PageResult.Translated -> {
                if (result.page !== original && !result.page.isRecycled) result.page.recycle()
                result.analysis?.mask?.let { if (!it.isRecycled) it.recycle() }
            }
            is PageResult.Partial -> {
                if (result.page !== original && !result.page.isRecycled) result.page.recycle()
                if (!result.analysis.mask.isRecycled) result.analysis.mask.recycle()
            }
            is PageResult.Skipped -> result.analysis?.mask?.let { if (!it.isRecycled) it.recycle() }
            is PageResult.Failed, null -> Unit
        }
    }

    private fun Bitmap.pixels(): IntArray = IntArray(width * height).also {
        getPixels(it, 0, width, 0, 0, width, height)
    }

    private fun whiteBubblesPage(): Bitmap = Bitmap.createBitmap(1200, 1600, Bitmap.Config.ARGB_8888).apply {
        val canvas = Canvas(this)
        canvas.drawColor(Color.LTGRAY)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        fun bubble(top: Float, bottom: Float) {
            paint.color = Color.DKGRAY
            canvas.drawRect(62f, top - 8f, 1138f, bottom + 8f, paint)
            paint.color = Color.WHITE
            canvas.drawRoundRect(RectF(70f, top, 1130f, bottom), 70f, 70f, paint)
            paint.color = Color.BLACK
        }
        paint.textSize = 60f
        bubble(120f, 650f)
        canvas.drawText("こんにちは。", 200f, 340f, paint)
        canvas.drawText("今日もよろしくお願いします。", 150f, 470f, paint)
        bubble(850f, 1450f)
        canvas.drawText("明日の会議は午後三時です。", 180f, 1080f, paint)
        canvas.drawText("少し待ってください。", 240f, 1210f, paint)
        setHasAlpha(false)
    }

    // Matches AotReaderOverlapHarness.fixturePng(): smooth LinearGradient prevents flatBackground shortcut.
    private fun gradientBubblesPage(): Bitmap = Bitmap.createBitmap(1200, 1600, Bitmap.Config.ARGB_8888).apply {
        val canvas = Canvas(this)
        canvas.drawColor(Color.LTGRAY)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        fun bubble(top: Float, bottom: Float) {
            paint.color = Color.DKGRAY
            canvas.drawRect(62f, top - 8f, 1138f, bottom + 8f, paint)
            paint.shader = LinearGradient(
                70f,
                top,
                1130f,
                bottom,
                Color.rgb(210, 210, 210),
                Color.rgb(250, 250, 250),
                Shader.TileMode.CLAMP,
            )
            canvas.drawRoundRect(RectF(70f, top, 1130f, bottom), 70f, 70f, paint)
            paint.shader = null
            paint.color = Color.BLACK
        }
        paint.textSize = 60f
        bubble(120f, 650f)
        canvas.drawText("こんにちは。", 200f, 340f, paint)
        canvas.drawText("今日もよろしくお願いします。", 150f, 470f, paint)
        bubble(850f, 1450f)
        canvas.drawText("明日の会議は午後三時です。", 180f, 1080f, paint)
        canvas.drawText("少し待ってください。", 240f, 1210f, paint)
        setHasAlpha(false)
    }

    @Test
    fun concurrentOneThreadAotAndDbnetForwardsRemainStableAndBitExact(): Unit = runBlocking {
        requireAuditArm64AndIdle()
        withTimeout(180_000) {
            val gradPage = gradientBubblesPage()
            val bubblePage = whiteBubblesPage()
            var refDet: li.joye.yakuyomi.engine.Detection? = null
            var gradDet: li.joye.yakuyomi.engine.Detection? = null
            var refAot: Bitmap? = null
            try {
                Detector(modelPath("dbnet_detect")).use { detector ->
                    detector.warmUp()
                    Inpainter(modelPath("mit_aot_fixed512"), InpainterConfig(method = "aot")).use { inpainter ->
                        inpainter.warmUp()
                        refDet = detector.detect(bubblePage)
                        gradDet = detector.detect(gradPage)
                        val gradRegions = Grouping.group(gradDet!!.lines)
                        refAot = inpainter.inpaint(gradPage, gradRegions, gradDet!!.textMask)
                        val refMaskPx = refDet!!.textMask.pixels()
                        val refAotPx = refAot!!.pixels()
                        repeat(3) { round ->
                            val aotDeferred = async(Dispatchers.Default) {
                                inpainter.inpaint(gradPage, gradRegions, gradDet!!.textMask)
                            }
                            val detDeferred = async(Dispatchers.Default) {
                                detector.detect(bubblePage)
                            }
                            val concAot = aotDeferred.await()
                            val concDet = detDeferred.await()
                            try {
                                assertEquals("Round $round DBNet line count", refDet!!.lines.size, concDet.lines.size)
                                assertEquals(
                                    "Round $round DBNet quads",
                                    refDet!!.lines.map {
                                        it.quad
                                    },
                                    concDet.lines.map { it.quad },
                                )
                                assertArrayEquals(
                                    "Round $round DBNet mask diverged",
                                    refMaskPx,
                                    concDet.textMask.pixels(),
                                )
                                assertArrayEquals("Round $round AOT pixels diverged", refAotPx, concAot.pixels())
                            } finally {
                                concDet.textMask.recycle()
                                concAot.recycle()
                            }
                        }
                    }
                }
            } finally {
                refAot?.let { if (!it.isRecycled) it.recycle() }
                gradDet?.textMask?.let { if (!it.isRecycled) it.recycle() }
                refDet?.textMask?.let { if (!it.isRecycled) it.recycle() }
                gradPage.recycle()
                bubblePage.recycle()
            }
        }
    }
}
