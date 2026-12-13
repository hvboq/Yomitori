package mihon.translation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import kotlinx.coroutines.runBlocking
import li.joye.yakuyomi.engine.Detector
import li.joye.yakuyomi.engine.EngineConfig
import li.joye.yakuyomi.engine.EngineTrace
import li.joye.yakuyomi.engine.Inpainter
import li.joye.yakuyomi.engine.InpainterConfig
import li.joye.yakuyomi.engine.InternalEngineApi
import li.joye.yakuyomi.engine.NcnnBackend
import li.joye.yakuyomi.engine.Ocr
import li.joye.yakuyomi.engine.OcrConfig
import li.joye.yakuyomi.engine.OcrLineProgress
import li.joye.yakuyomi.engine.OcrSelectionDiagnostics
import li.joye.yakuyomi.engine.OcrSelectionDiagnostics.EventType
import li.joye.yakuyomi.engine.OcrSelectionDiagnostics.InferRole
import li.joye.yakuyomi.engine.PageAnalysis
import li.joye.yakuyomi.engine.PageProgress
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.Pipeline
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.RegionProgress
import li.joye.yakuyomi.engine.RegionState
import li.joye.yakuyomi.engine.RenderConfig
import li.joye.yakuyomi.engine.Renderer
import li.joye.yakuyomi.engine.TextLine
import li.joye.yakuyomi.engine.TextOrientation
import li.joye.yakuyomi.engine.TextRegion
import li.joye.yakuyomi.engine.TranslationContext
import li.joye.yakuyomi.engine.Translator
import li.joye.yakuyomi.engine.TranslatorConfig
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
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/** Native ARM64 verification for axis-aware OCR recovery, vertical wave-dash control, and overhang masking. */
@OptIn(InternalEngineApi::class)
@RunWith(AndroidJUnit4::class)
class OcrAxisAwareAndVerticalPunctuationNativeTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun axisAwareRecoverySavesTightVerticalColumnAndMaintainsDiagnosticsParity() = runBlocking<Unit> {
        requireAudit()
        Injekt.get<TranslationEngineService>().shutdown()
        val alphabet = loadAlphabet()
        val ocrParam = model("ocr_48px_ctc")
        val cfg = OcrConfig(concurrent = false)
        val diagnostics = OcrSelectionDiagnostics(maxLines = 32, maxEvents = 4096, captureInputGeometry = true)

        val page = Bitmap.createBitmap(420, 640, Bitmap.Config.ARGB_8888)
        try {
            Canvas(page).apply {
                drawColor(Color.WHITE)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 44f
                }
                // Two closely spaced vertical Japanese columns.
                drawVerticalColumn(this, "私はここにいます", cx = 250f, startY = 80f, stepY = 56f, paint = paint)
                drawVerticalColumn(this, "今日もよろしくお願いします", cx = 196f, startY = 80f, stepY = 48f, paint = paint)
            }
            val before = page.pixels()
            val cleanQuad = listOf(Pt(226f, 34f), Pt(274f, 34f), Pt(274f, 520f), Pt(226f, 520f))
            // Tightly clipped vertically at top/bottom with closely adjacent left column.
            val tightQuad = listOf(Pt(228f, 48f), Pt(272f, 48f), Pt(272f, 504f), Pt(228f, 504f))

            Ocr(ocrParam.path, alphabet, cfg).use { off ->
                Ocr(ocrParam.path, alphabet, cfg, diagnostics).use { on ->
                    off.warmUp()
                    on.warmUp()
                    assertTrue(diagnostics.snapshot().events.isEmpty())

                    for ((callIdx, quad) in listOf(cleanQuad, tightQuad).withIndex()) {
                        val offLine = TextLine(quad.map { Pt(it.x, it.y) }, 1f)
                        val onLine = TextLine(quad.map { Pt(it.x, it.y) }, 1f)

                        val offKept = off.recognize(page, listOf(offLine))
                        val onKept = on.recognize(page, listOf(onLine))

                        assertEquals(offLine.text, onLine.text)
                        assertEquals(offLine.direction, onLine.direction)
                        assertEquals(offLine in offKept, onLine in onKept)
                        assertEquals(quad, offLine.quad)
                        assertEquals(quad, onLine.quad)
                        assertEquals("v", onLine.direction)
                        assertTrue("Vertical Japanese column should recognize nonblank text", onLine.text.isNotBlank())

                        val snapshot = diagnostics.snapshot()
                        assertFalse(snapshot.truncated)
                        assertEquals(0L, snapshot.droppedLines)
                        assertEquals(0L, snapshot.droppedEvents)
                        assertEquals(0L, snapshot.recordingFailureCount)

                        val ordinal = callIdx.toLong() + 1L
                        val lineEvents = snapshot.events.filter { it.callOrdinal == ordinal && it.lineIndex == 0 }
                        val lineEnd = lineEvents.single { it.type == EventType.LINE_END }
                        assertEquals(lineEnd.nativeCallsStarted, lineEnd.nativeCallsCompleted)
                        assertEquals(
                            lineEvents.count { it.type == EventType.INFER }.toLong(),
                            lineEnd.nativeCallsCompleted,
                        )
                        validateNativeReaderOcrLineCoverage(lineEvents, lineEnd)
                    }
                }
            }
            assertArrayEquals(before, page.pixels())
        } finally {
            page.recycle()
        }
    }

    @Test
    fun verticalWaveDashControlPreservesLiteralUnderscoreAndStraightChoonpu() = runBlocking<Unit> {
        requireAudit()
        Injekt.get<TranslationEngineService>().shutdown()
        val alphabet = loadAlphabet()
        val ocrParam = model("ocr_48px_ctc")
        val cfg = OcrConfig(concurrent = false)
        val diagnostics = OcrSelectionDiagnostics(maxLines = 32, maxEvents = 4096, captureInputGeometry = true)

        val cases = listOf("wave-dash", "straight-choonpu", "ascii-underscore")
        Ocr(ocrParam.path, alphabet, cfg).use { off ->
            Ocr(ocrParam.path, alphabet, cfg, diagnostics).use { on ->
                off.warmUp()
                on.warmUp()

                for ((caseIdx, kind) in cases.withIndex()) {
                    val page = Bitmap.createBitmap(240, 360, Bitmap.Config.ARGB_8888)
                    try {
                        Canvas(page).apply {
                            drawColor(Color.WHITE)
                            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                color = Color.BLACK
                                textSize = 48f
                            }
                            when (kind) {
                                "wave-dash" -> {
                                    drawVerticalColumn(this, "え", cx = 120f, startY = 100f, stepY = 58f, paint = paint)
                                    // Draw a vertical S-wave (~) centered below 'え'.
                                    val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                        color = Color.BLACK
                                        strokeWidth = 4f
                                        style = Paint.Style.STROKE
                                    }
                                    var prevX = 120f
                                    var prevY = 148f
                                    for (i in 1..44) {
                                        val t = i / 44.0
                                        val x = (120.0 + 7.0 * sin(2.0 * Math.PI * t)).toFloat()
                                        val y = 148f + i
                                        drawLine(prevX, prevY, x, y, stroke)
                                        prevX = x
                                        prevY = y
                                    }
                                }
                                "straight-choonpu" -> {
                                    drawVerticalColumn(this, "え", cx = 120f, startY = 100f, stepY = 58f, paint = paint)
                                    // Straight vertical bar representing prolonged sound mark ー.
                                    drawRect(117f, 148f, 123f, 200f, paint)
                                }
                                "ascii-underscore" -> {
                                    drawVerticalColumn(
                                        this,
                                        "HP_",
                                        cx = 120f,
                                        startY = 100f,
                                        stepY = 54f,
                                        paint = paint,
                                    )
                                }
                            }
                        }
                        val before = page.pixels()
                        val quad = listOf(Pt(88f, 44f), Pt(152f, 44f), Pt(152f, 232f), Pt(88f, 232f))
                        val offLine = TextLine(quad.map { Pt(it.x, it.y) }, 1f)
                        val onLine = TextLine(quad.map { Pt(it.x, it.y) }, 1f)

                        val offKept = off.recognize(page, listOf(offLine))
                        val onKept = on.recognize(page, listOf(onLine))

                        assertEquals("OFF/ON text mismatch for $kind", offLine.text, onLine.text)
                        assertEquals("OFF/ON direction mismatch for $kind", offLine.direction, onLine.direction)
                        assertEquals("OFF/ON keep mismatch for $kind", offLine in offKept, onLine in onKept)
                        assertEquals("v", onLine.direction)
                        if (kind == "straight-choonpu" || kind == "ascii-underscore") {
                            assertFalse(
                                "Control '$kind' must not be rewritten to wave-dash: ${onLine.text}",
                                onLine.text.endsWith('\u301C'),
                            )
                        }

                        val snapshot = diagnostics.snapshot()
                        assertFalse(snapshot.truncated)
                        val ordinal = caseIdx.toLong() + 1L
                        val lineEvents = snapshot.events.filter { it.callOrdinal == ordinal && it.lineIndex == 0 }
                        val lineEnd = lineEvents.single { it.type == EventType.LINE_END }
                        validateNativeReaderOcrLineCoverage(lineEvents, lineEnd)

                        // If vertical body re-inference ran, verify clean InferRole.BODY -> TERMINAL linkage.
                        val bodyInfers = lineEvents.filter { it.type == EventType.INFER && it.role == InferRole.BODY }
                        for (bodyInfer in bodyInfers) {
                            val terminal = lineEvents.single {
                                it.type == EventType.TERMINAL && it.attemptIndex == bodyInfer.attemptIndex
                            }
                            assertNotNull(terminal.bodyMode)
                            assertNotNull(terminal.bodyEnd)
                            assertNotNull(terminal.originalText)
                            assertNotNull(terminal.bodyText)
                        }
                        assertArrayEquals(before, page.pixels())
                    } finally {
                        page.recycle()
                    }
                }
            }
        }
    }

    @Test
    fun orthogonalOrientationRecoverySavesMisclassifiedShortBubblesWithDiagnosticsParity(): Unit = runBlocking {
        requireAudit()
        Injekt.get<TranslationEngineService>().shutdown()
        val alphabet = loadAlphabet()
        val ocrParam = model("ocr_48px_ctc")
        val cfg = OcrConfig(concurrent = false)
        val diagnostics = OcrSelectionDiagnostics(maxLines = 32, maxEvents = 4096, captureInputGeometry = true)

        val page = Bitmap.createBitmap(560, 260, Bitmap.Config.ARGB_8888)
        try {
            Canvas(page).apply {
                drawColor(Color.WHITE)
                val jpPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 36f
                }
                val latinPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 46f
                    isFakeBoldText = true
                }
                // (a) Vertical "えっ" inside slightly wide near-square quad (w=82, h=76 -> sortPnts isV=false).
                drawVerticalColumn(this, "えっ", cx = 80f, startY = 104f, stepY = 34f, paint = jpPaint)
                // (b) Vertical "あ！" inside slightly wide near-square quad (w=82, h=76 -> sortPnts isV=false).
                drawVerticalColumn(this, "あ！", cx = 200f, startY = 104f, stepY = 34f, paint = jpPaint)
                // (c) Horizontal "OK" inside slightly tall near-square quad (w=74, h=78 -> sortPnts isV=true).
                val okWidth = latinPaint.measureText("OK")
                drawText("OK", 320f - okWidth / 2f, 126f, latinPaint)
                // (d) Negative control 1: blank near-square bubble at cx=420.
                // (e) Negative control 2: single straight bar inside near-square bubble at cx=510.
                drawRect(507f, 84f, 513f, 136f, jpPaint)
            }
            val before = page.pixels()

            val verticalEhQuad = listOf(Pt(39f, 70f), Pt(121f, 70f), Pt(121f, 146f), Pt(39f, 146f))
            val verticalAhExclQuad = listOf(Pt(159f, 70f), Pt(241f, 70f), Pt(241f, 146f), Pt(159f, 146f))
            val horizontalOkQuad = listOf(Pt(283f, 71f), Pt(357f, 71f), Pt(357f, 149f), Pt(283f, 149f))
            val blankQuad = listOf(Pt(384f, 74f), Pt(456f, 74f), Pt(456f, 144f), Pt(384f, 144f))
            val barQuad = listOf(Pt(474f, 74f), Pt(546f, 74f), Pt(546f, 144f), Pt(474f, 144f))

            val quads = listOf(
                "vertical-eh" to verticalEhQuad,
                "vertical-ah-excl" to verticalAhExclQuad,
                "horizontal-ok" to horizontalOkQuad,
                "blank-control" to blankQuad,
                "bar-control" to barQuad,
            )

            Ocr(ocrParam.path, alphabet, cfg).use { off ->
                Ocr(ocrParam.path, alphabet, cfg, diagnostics).use { on ->
                    off.warmUp()
                    on.warmUp()
                    assertTrue(diagnostics.snapshot().events.isEmpty())

                    for ((callIdx, entry) in quads.withIndex()) {
                        val (label, quad) = entry
                        val offLine = TextLine(quad.map { Pt(it.x, it.y) }, 1f)
                        val onLine = TextLine(quad.map { Pt(it.x, it.y) }, 1f)

                        val offKept = off.recognize(page, listOf(offLine))
                        val onKept = on.recognize(page, listOf(onLine))

                        assertEquals("OFF/ON text mismatch for $label", offLine.text, onLine.text)
                        assertEquals("OFF/ON direction mismatch for $label", offLine.direction, onLine.direction)
                        assertEquals("OFF/ON keep mismatch for $label", offLine in offKept, onLine in onKept)
                        assertEquals("Quad mutated for $label", quad, offLine.quad)
                        assertEquals("Quad mutated for $label", quad, onLine.quad)

                        val snapshot = diagnostics.snapshot()
                        assertFalse(snapshot.truncated)
                        assertEquals(0L, snapshot.droppedLines)
                        assertEquals(0L, snapshot.droppedEvents)
                        assertEquals(0L, snapshot.recordingFailureCount)

                        val ordinal = callIdx.toLong() + 1L
                        val lineEvents = snapshot.events.filter { it.callOrdinal == ordinal && it.lineIndex == 0 }
                        val lineEnd = lineEvents.single { it.type == EventType.LINE_END }
                        assertEquals(lineEnd.nativeCallsStarted, lineEnd.nativeCallsCompleted)
                        assertEquals(
                            lineEvents.count { it.type == EventType.INFER }.toLong(),
                            lineEnd.nativeCallsCompleted,
                        )
                        validateNativeReaderOcrLineCoverage(lineEvents, lineEnd)

                        when (label) {
                            "horizontal-ok" -> {
                                assertEquals("Horizontal OK must recover via orthogonal flip", "OK", onLine.text)
                                assertEquals("h", onLine.direction)
                                assertEquals("orthogonal-orientation-recovery", lineEnd.reason)
                            }
                            "vertical-eh", "vertical-ah-excl" -> {
                                assertTrue(
                                    "Positive short bubble '$label' should recognize text",
                                    onLine.text.isNotBlank(),
                                )
                            }
                            "blank-control" -> {
                                assertEquals("Blank control must stay blank", "", onLine.text)
                                assertEquals("exhausted", lineEnd.reason)
                            }
                            "bar-control" -> {
                                assertFalse(
                                    "Single bar control must not be accepted by orthogonal recovery",
                                    lineEnd.reason == "orthogonal-orientation-recovery",
                                )
                            }
                        }
                    }
                }
            }
            assertArrayEquals(before, page.pixels())
        } finally {
            page.recycle()
        }
    }

    @Test
    fun verticalWaveDashSuffixOnOffWhitePaperPreservesStraightBarControl(): Unit = runBlocking {
        requireAudit()
        Injekt.get<TranslationEngineService>().shutdown()
        val alphabet = loadAlphabet()
        val ocrParam = model("ocr_48px_ctc")
        val cfg = OcrConfig(concurrent = false)
        val diagnostics = OcrSelectionDiagnostics(maxLines = 32, maxEvents = 4096, captureInputGeometry = true)

        val offWhite = Color.rgb(247, 247, 247)
        val cases = listOf("offwhite-wave-excl", "offwhite-straight-excl")
        Ocr(ocrParam.path, alphabet, cfg).use { off ->
            Ocr(ocrParam.path, alphabet, cfg, diagnostics).use { on ->
                off.warmUp()
                on.warmUp()

                for ((caseIdx, kind) in cases.withIndex()) {
                    val page = Bitmap.createBitmap(240, 420, Bitmap.Config.ARGB_8888)
                    try {
                        Canvas(page).apply {
                            drawColor(offWhite)
                            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                color = Color.BLACK
                                textSize = 48f
                            }
                            drawVerticalColumn(this, "え", cx = 120f, startY = 100f, stepY = 58f, paint = paint)
                            if (kind == "offwhite-wave-excl") {
                                val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                    color = Color.BLACK
                                    strokeWidth = 4f
                                    style = Paint.Style.STROKE
                                }
                                var prevX = 120f
                                var prevY = 144f
                                for (i in 1..44) {
                                    val t = i / 44.0
                                    val x = (120.0 + 7.0 * sin(2.0 * Math.PI * t)).toFloat()
                                    val y = 144f + i
                                    drawLine(prevX, prevY, x, y, stroke)
                                    prevX = x
                                    prevY = y
                                }
                            } else {
                                drawRect(117f, 144f, 123f, 188f, paint)
                            }
                            drawVerticalColumn(this, "！", cx = 120f, startY = 248f, stepY = 58f, paint = paint)
                        }
                        val before = page.pixels()
                        val quad = listOf(Pt(88f, 44f), Pt(152f, 44f), Pt(152f, 276f), Pt(88f, 276f))
                        val offLine = TextLine(quad.map { Pt(it.x, it.y) }, 1f)
                        val onLine = TextLine(quad.map { Pt(it.x, it.y) }, 1f)

                        val offKept = off.recognize(page, listOf(offLine))
                        val onKept = on.recognize(page, listOf(onLine))

                        assertEquals("OFF/ON text mismatch for $kind", offLine.text, onLine.text)
                        assertEquals("OFF/ON direction mismatch for $kind", offLine.direction, onLine.direction)
                        assertEquals("OFF/ON keep mismatch for $kind", offLine in offKept, onLine in onKept)
                        assertEquals("v", onLine.direction)
                        if (kind == "offwhite-straight-excl") {
                            assertFalse(
                                "Straight bar control must not be rewritten to wave-dash: ${onLine.text}",
                                onLine.text.contains('\u301C'),
                            )
                        }

                        val snapshot = diagnostics.snapshot()
                        assertFalse(snapshot.truncated)
                        val ordinal = caseIdx.toLong() + 1L
                        val lineEvents = snapshot.events.filter { it.callOrdinal == ordinal && it.lineIndex == 0 }
                        val lineEnd = lineEvents.single { it.type == EventType.LINE_END }
                        validateNativeReaderOcrLineCoverage(lineEvents, lineEnd)

                        val bodyInfers = lineEvents.filter { it.type == EventType.INFER && it.role == InferRole.BODY }
                        for (bodyInfer in bodyInfers) {
                            val terminal = lineEvents.single {
                                it.type == EventType.TERMINAL && it.attemptIndex == bodyInfer.attemptIndex
                            }
                            assertNotNull(terminal.bodyMode)
                            assertNotNull(terminal.bodyEnd)
                            assertNotNull(terminal.originalText)
                            assertNotNull(terminal.bodyText)
                        }
                        assertArrayEquals(before, page.pixels())
                    } finally {
                        page.recycle()
                    }
                }
            }
        }
    }

    @Test
    fun overhangingExclamationInWhiteBubbleErasedByBothAotFlatAndBoxfill() = runBlocking<Unit> {
        requireAudit()
        Injekt.get<TranslationEngineService>().shutdown()
        val aotParam = model("mit_aot_fixed512")

        val side = 512
        val page = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val textMask = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLACK) }
        val line = TextLine(
            listOf(Pt(160f, 100f), Pt(200f, 100f), Pt(200f, 260f), Pt(160f, 260f)),
            1f,
        ).apply { direction = "v" }
        val bubble = TextRegion(listOf(line), "v")
        val protectedCaption = TextRegion(
            listOf(TextLine(listOf(Pt(270f, 240f), Pt(370f, 240f), Pt(370f, 300f), Pt(270f, 300f)), 1f)),
            "h",
        ).apply { preserveOriginal = true }

        val paint = Paint()
        Canvas(page).apply {
            paint.color = Color.BLACK
            // Body ink inside bbox + 16px allow (y up to 276).
            drawRect(172f, 118f, 188f, 270f, paint)
            // Stroke near left allow edge so radius=12 dilation extends outside bbox ± pad.
            drawRect(148f, 170f, 156f, 188f, paint)
            // Overhanging '!' protruding 8px below y1 + pad = 276 into white bubble interior.
            drawRect(177f, 274f, 183f, 281f, paint)
            drawRect(177f, 283f, 183f, 286f, paint)
            // Protected caption.
            paint.color = Color.rgb(30, 80, 180)
            drawRect(280f, 250f, 360f, 290f, paint)
        }
        Canvas(textMask).apply {
            paint.color = Color.WHITE
            drawRect(172f, 118f, 188f, 270f, paint)
            drawRect(148f, 170f, 156f, 188f, paint)
            drawRect(177f, 274f, 183f, 281f, paint)
            drawRect(177f, 283f, 183f, 286f, paint)
            drawRect(280f, 250f, 360f, 290f, paint)
        }
        val before = page.pixels()
        try {
            Inpainter(aotParam.path, InpainterConfig(method = "aot")).use { aot ->
                val (cleaned, aotCalls) = traceAotCalls {
                    aot.inpaint(page, listOf(bubble, protectedCaption), textMask)
                }
                try {
                    assertEquals("Flat white shortcut must handle full extended mask without AOT", 0, aotCalls)
                    assertFalse(bubble.onArt)
                    val after = cleaned.pixels()
                    for (y in 274 until 286) {
                        for (x in 177 until 183) {
                            assertEquals(
                                "Overhanging '!' pixel remained in AOT at ($x,$y)",
                                Color.WHITE,
                                after[y * side + x],
                            )
                        }
                    }
                    for (y in 240 until 300) {
                        for (x in 270 until 370) {
                            assertEquals(
                                "Protected caption modified in AOT at ($x,$y)",
                                before[y * side + x],
                                after[y * side + x],
                            )
                        }
                    }
                } finally {
                    cleaned.recycle()
                }
            }

            val boxfillPage = page.copy(Bitmap.Config.ARGB_8888, true)
            try {
                // Gray halo at x=140..143 (outside bbox ± pad, inside bbox ± (pad + radius)).
                paint.color = Color.DKGRAY
                Canvas(boxfillPage).drawRect(140f, 170f, 144f, 188f, paint)
                val boxfillBefore = boxfillPage.pixels()
                Inpainter(null, InpainterConfig(method = "boxfill")).use { boxfill ->
                    val cleaned = boxfill.inpaint(boxfillPage, listOf(bubble, protectedCaption), textMask)
                    try {
                        val after = cleaned.pixels()
                        for (y in 274 until 286) {
                            for (x in 177 until 183) {
                                assertEquals(
                                    "Overhanging '!' pixel remained in boxfill at ($x,$y)",
                                    Color.WHITE,
                                    after[y * side + x],
                                )
                            }
                        }
                        for (y in 170 until 188) {
                            for (x in 140 until 144) {
                                assertEquals(
                                    "Boxfill clipped radius=12 dilated halo at ($x,$y)",
                                    Color.WHITE,
                                    after[y * side + x],
                                )
                            }
                        }
                        for (y in 240 until 300) {
                            for (x in 270 until 370) {
                                assertEquals(
                                    "Protected caption modified in boxfill at ($x,$y)",
                                    boxfillBefore[y * side + x],
                                    after[y * side + x],
                                )
                            }
                        }
                    } finally {
                        cleaned.recycle()
                    }
                }
                assertArrayEquals(boxfillBefore, boxfillPage.pixels())
            } finally {
                boxfillPage.recycle()
            }
            assertArrayEquals(before, page.pixels())
        } finally {
            textMask.recycle()
            page.recycle()
        }
    }

    @Test
    fun slantedNegativeAngleCaptionsRecoverWhileControlsStayClean() = runBlocking<Unit> {
        requireAudit()
        Injekt.get<TranslationEngineService>().shutdown()
        val ocrModel = model("ocr_48px_ctc")
        val alphabet = loadAlphabet()
        val page = Bitmap.createBitmap(1200, 1200, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(page)
            canvas.drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 68f
            }

            fun drawRotatedHorizontal(text: String, cx: Float, cy: Float, angleDeg: Float): List<Pt> {
                val bounds = Rect()
                paint.getTextBounds(text, 0, text.length, bounds)
                val x = cx - (bounds.left + bounds.right) / 2f
                val y = cy - (bounds.top + bounds.bottom) / 2f
                val m = Matrix().apply { postRotate(angleDeg, cx, cy) }
                canvas.save()
                canvas.concat(m)
                canvas.drawText(text, x, y, paint)
                canvas.restore()
                val left = x + bounds.left
                val top = y + bounds.top
                val right = x + bounds.right
                val bottom = y + bounds.bottom
                val pts = floatArrayOf(left, top, right, top, right, bottom, left, bottom)
                m.mapPoints(pts)
                return listOf(Pt(pts[0], pts[1]), Pt(pts[2], pts[3]), Pt(pts[4], pts[5]), Pt(pts[6], pts[7]))
            }

            fun drawRotatedVertical(text: String, cx: Float, cy: Float, angleDeg: Float): List<Pt> {
                val step = 76f
                val startY = cy - (text.length - 1) * step / 2f + 24f
                val m = Matrix().apply { postRotate(angleDeg, cx, cy) }
                canvas.save()
                canvas.concat(m)
                drawVerticalColumn(canvas, text, cx, startY, step, paint)
                canvas.restore()
                val halfW = 38f
                val top = cy - text.length * step / 2f
                val bottom = cy + text.length * step / 2f
                val pts = floatArrayOf(cx - halfW, top, cx + halfW, top, cx + halfW, bottom, cx - halfW, bottom)
                m.mapPoints(pts)
                return listOf(Pt(pts[0], pts[1]), Pt(pts[2], pts[3]), Pt(pts[4], pts[5]), Pt(pts[6], pts[7]))
            }

            val qNeg51 = drawRotatedHorizontal("広い道", 300f, 320f, -51f)
            val qNeg47 = drawRotatedHorizontal("秋の空", 860f, 320f, -47f)
            val qZeroH = drawRotatedHorizontal("小さな橋", 340f, 880f, 0f)
            val qNeg38V = drawRotatedVertical("西の空", 880f, 860f, -38f)
            val expected = listOf("広い道", "秋の空", "小さな橋", "西の空")
            val quads = listOf(qNeg51, qNeg47, qZeroH, qNeg38V)

            val before = page.pixels()
            val cfg = OcrConfig(concurrent = false)

            val offLines = quads.map { TextLine(it, 0.92f) }
            Ocr(ocrModel.path, alphabet, cfg).use { ocr ->
                ocr.warmUp()
                val kept = ocr.recognize(page, offLines)
                assertTrue("Expected no ignored lines", kept.isEmpty())
            }

            val diagnostics = OcrSelectionDiagnostics()
            val onLines = quads.map { TextLine(it, 0.92f) }
            Ocr(ocrModel.path, alphabet, cfg, diagnostics).use { ocr ->
                ocr.warmUp()
                val kept = ocr.recognize(page, onLines)
                assertTrue("Expected no ignored lines with diagnostics", kept.isEmpty())
            }

            assertEquals(expected, offLines.map { it.text })
            assertEquals(offLines.map { it.text }, onLines.map { it.text })
            assertEquals(offLines.map { it.direction }, onLines.map { it.direction })

            val snapshot = diagnostics.snapshot()
            assertFalse("Diagnostics must not truncate", snapshot.truncated)
            assertEquals(0L, snapshot.recordingFailureCount)

            for (idx in 0..1) {
                val events = snapshot.events.filter { it.lineIndex == idx }
                assertTrue(
                    "Slanted line $idx must run slanted-reverse attempt",
                    events.any { it.type == EventType.ATTEMPT_START && it.reason == "slanted-reverse" },
                )
                assertEquals(
                    "slanted-reverse-recovery",
                    events.last { it.type == EventType.LINE_END }.reason,
                )
            }
            val uprightHEvents = snapshot.events.filter { it.lineIndex == 2 }
            assertFalse(
                "Upright horizontal control must never trigger slanted-reverse",
                uprightHEvents.any { it.type == EventType.ATTEMPT_START && it.reason == "slanted-reverse" },
            )
            val tiltedVEvents = snapshot.events.filter { it.lineIndex == 3 }
            assertEquals(
                "Tilted true vertical column must keep upright reading",
                "accepted",
                tiltedVEvents.last { it.type == EventType.LINE_END }.reason,
            )
            assertArrayEquals(before, page.pixels())
        } finally {
            page.recycle()
        }
    }

    @Test
    fun cycle1TiltedFuriganaMaskProtectedRetryAndEmptyFilterParity() = runBlocking<Unit> {
        requireAudit()
        Injekt.get<TranslationEngineService>().shutdown()

        // 1) Tilted (+8 deg) furigana suppression vs Inpainter.buildMask oblique erasure reach:
        val suppressMethod = Class.forName("li.joye.yakuyomi.engine.RegionGroupingRefinementKt")
            .getDeclaredMethod("suppressAttachedFuriganaRegions", List::class.java, Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val angleDeg = 8f
        val rad = Math.toRadians(angleDeg.toDouble())
        val cosA = cos(rad).toFloat()
        val sinA = sin(rad).toFloat()
        fun tiltedLine(
            cx: Float,
            cy: Float,
            dx0: Float,
            dy0: Float,
            dx1: Float,
            dy1: Float,
            text: String,
        ): TextLine {
            val local = listOf(Pt(dx0, dy0), Pt(dx1, dy0), Pt(dx1, dy1), Pt(dx0, dy1))
            val world = local.map { p -> Pt(cx + cosA * p.x - sinA * p.y, cy + sinA * p.x + cosA * p.y) }
            return TextLine(world, 1f).apply {
                direction = "v"
                this.text = text
            }
        }
        val parentLine = tiltedLine(200f, 200f, -15f, -150f, 15f, 150f, "今日の予定を話す")
        val parent = TextRegion(
            listOf(parentLine),
            "v",
            angle = angleDeg,
            cx = 200f,
            cy = 200f,
            boxW = 30f,
            boxH = 300f,
        )
        val attachedRubyLine = tiltedLine(200f, 200f, 16f, -110f, 26f, -30f, "きょう")
        val attachedRuby = TextRegion(
            listOf(attachedRubyLine),
            "v",
            angle = angleDeg,
            cx = attachedRubyLine.quad.map { it.x }.average().toFloat(),
            cy = attachedRubyLine.quad.map { it.y }.average().toFloat(),
            boxW = 10f,
            boxH = 80f,
        )

        @Suppress("UNCHECKED_CAST")
        val suppressed = suppressMethod.invoke(null, listOf(parent, attachedRuby), 16) as List<TextRegion>
        assertEquals(1, suppressed.size)

        val maskPage = Bitmap.createBitmap(400, 420, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val fullSeg = Bitmap.createBitmap(400, 420, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        try {
            Inpainter(null, InpainterConfig(method = "boxfill", bboxPad = 16)).use { inpainter ->
                val removal = inpainter.buildMask(maskPage, suppressed, fullSeg)
                try {
                    val rcx = attachedRuby.cx.roundToInt()
                    val rcy = attachedRuby.cy.roundToInt()
                    assertEquals(
                        "Suppressed tilted furigana center must fall inside Inpainter's oblique removal mask",
                        Color.WHITE,
                        removal.getPixel(rcx, rcy),
                    )
                } finally {
                    removal.recycle()
                }
            }
        } finally {
            fullSeg.recycle()
            maskPage.recycle()
        }

        // 2) Renderer avoidProtected retry pass with 1px AA margin next to upright protected region:
        val renderPage = Bitmap.createBitmap(360, 200, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            Canvas(this).drawRect(190f, 50f, 320f, 150f, Paint().apply { color = Color.DKGRAY })
        }
        try {
            val beforeRender = renderPage.pixels()
            val active = TextRegion(
                listOf(
                    TextLine(listOf(Pt(40f, 52f), Pt(188f, 52f), Pt(188f, 148f), Pt(40f, 148f)), 1f).apply {
                        direction = "h"
                        text = "こんにちは"
                    },
                ),
                "h",
            ).apply {
                translatedText = "안녕하세요 반갑습니다 오늘도 좋은 하루 보내세요"
            }
            val protectedNeighbor = TextRegion(
                listOf(
                    TextLine(listOf(Pt(190f, 50f), Pt(320f, 50f), Pt(320f, 150f), Pt(190f, 150f)), 1f).apply {
                        direction = "h"
                        text = ""
                    },
                ),
                "h",
            ).apply {
                preserveOriginal = true
            }
            val rendered = Renderer.render(
                renderPage,
                listOf(active, protectedNeighbor),
                RenderConfig(orientation = TextOrientation.HORIZONTAL, expandW = 1.35f),
            )
            try {
                val afterRender = rendered.pixels()
                for (y in 50 until 150) {
                    for (x in 190 until 320) {
                        assertEquals(
                            "Protected pixel altered at ($x,$y)",
                            beforeRender[y * 360 + x],
                            afterRender[y * 360 + x],
                        )
                    }
                }
            } finally {
                rendered.recycle()
            }
        } finally {
            renderPage.recycle()
        }

        // 3) Pipeline with empty filterText="" translates normally + resumePage forwards full-page siblingQuads:
        val detModel = model("dbnet_detect")
        val ocrModel = model("ocr_48px_ctc")
        val aotModel = model("mit_aot_fixed512")
        val alphabet = loadAlphabet()
        val pipePage = Bitmap.createBitmap(520, 320, Bitmap.Config.ARGB_8888).apply {
            Canvas(this).apply {
                drawColor(Color.WHITE)
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 48f
                }
                drawText("明日の予定", 60f, 120f, p)
                drawText("楽しい時間", 60f, 220f, p)
            }
        }
        val dummyMask = Bitmap.createBitmap(520, 320, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        try {
            val scripted = object : Translator {
                override val translationContext = TranslationContext.fromTranslator(TranslatorConfig(filterText = ""))
                override suspend fun translate(queries: List<String>): List<String> =
                    queries.mapIndexed { idx, _ -> "번역문${idx + 1}" }
            }
            Detector(detModel.path).use { detector ->
                Ocr(ocrModel.path, alphabet, OcrConfig(concurrent = false)).use { ocr ->
                    Inpainter(aotModel.path, InpainterConfig(method = "boxfill")).use { inpainter ->
                        val cfg = EngineConfig(translator = TranslatorConfig(filterText = ""))
                        val pipeline = Pipeline(detector, ocr, scripted, inpainter, cfg)

                        val fresh = pipeline.translatePage(pipePage)
                        assertTrue(
                            "Expected Translated when filterText is empty string, got $fresh",
                            fresh is PageResult.Translated,
                        )
                        val freshTranslated = fresh as PageResult.Translated
                        freshTranslated.page.recycle()
                        freshTranslated.analysis?.mask?.recycle()

                        val progress = PageProgress(
                            width = 520,
                            height = 320,
                            regions = listOf(
                                RegionProgress(
                                    id = 0,
                                    direction = "h",
                                    angle = 0f,
                                    cx = 180f,
                                    cy = 104f,
                                    boxW = 260f,
                                    boxH = 56f,
                                    lines = listOf(
                                        OcrLineProgress(
                                            quad = listOf(
                                                Pt(50f, 76f),
                                                Pt(310f, 76f),
                                                Pt(310f, 132f),
                                                Pt(50f, 132f),
                                            ),
                                            score = 0.95f,
                                            direction = "h",
                                            text = "明日の予定",
                                        ),
                                    ),
                                    state = RegionState.TRANSLATED,
                                    translatedText = "내일의 예정",
                                ),
                                RegionProgress(
                                    id = 1,
                                    direction = "h",
                                    angle = 0f,
                                    cx = 180f,
                                    cy = 204f,
                                    boxW = 260f,
                                    boxH = 56f,
                                    lines = listOf(
                                        OcrLineProgress(
                                            quad = listOf(
                                                Pt(50f, 176f),
                                                Pt(310f, 176f),
                                                Pt(310f, 232f),
                                                Pt(50f, 232f),
                                            ),
                                            score = 0.95f,
                                            direction = "h",
                                            text = "",
                                        ),
                                    ),
                                    state = RegionState.OCR_PENDING,
                                    translatedText = "",
                                ),
                            ),
                        )
                        val resumed = pipeline.resumePage(pipePage, PageAnalysis(dummyMask, emptyList(), progress))
                        assertTrue(
                            "Expected Translated on resume with empty filterText, got $resumed",
                            resumed is PageResult.Translated,
                        )
                        val resumedTranslated = resumed as PageResult.Translated
                        assertEquals("내일의 예정", resumedTranslated.analysis?.regions?.get(0)?.translatedText)
                        assertEquals("번역문1", resumedTranslated.analysis?.regions?.get(1)?.translatedText)
                        assertFalse("Caller mask must remain unrecycled", dummyMask.isRecycled)
                        resumedTranslated.page.recycle()
                        resumedTranslated.analysis?.mask?.recycle()
                    }
                }
            }
        } finally {
            dummyMask.recycle()
            pipePage.recycle()
        }
    }

    @Test
    fun cycle2Arm64CtcStripBufferDetectorAndSpeculativeParity(): Unit = runBlocking {
        requireAudit()
        Injekt.get<TranslationEngineService>().shutdown()
        val detModel = model("dbnet_detect")
        val ocrModel = model("ocr_48px_ctc")
        val aotModel = model("mit_aot_fixed512")
        val alphabet = loadAlphabet()

        // 1. ARM64 NEON emittedOnly=true vs emittedOnly=false CTC parity + 0-bit StripBuffer CHW parity
        val srcPage = Bitmap.createBitmap(440, 320, Bitmap.Config.ARGB_8888)
        try {
            Canvas(srcPage).apply {
                drawColor(Color.WHITE)
                val grayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 36f
                }
                drawText("今日の天気は晴れ！", 36f, 92f, grayPaint)
                drawVerticalColumn(this, "本当にすごいね", 340f, 52f, 38f, grayPaint)
                val colorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.rgb(210, 35, 60)
                    textSize = 34f
                }
                drawText("ドーン！", 40f, 210f, colorPaint)
            }
            Ocr(ocrModel.path, alphabet, OcrConfig(concurrent = false)).use { ocr ->
                val toStrip = Ocr::class.java.declaredMethods.single { it.name == "transformedStripFromSource" }
                    .apply { isAccessible = true }
                val stripToChwBuf = Ocr::class.java.declaredMethods.single { it.name == "stripBufferToChwWithMargin" }
                    .apply { isAccessible = true }
                val stripToChwBmp = Ocr::class.java.declaredMethods.single { it.name == "stripToChwWithMargin" }
                    .apply { isAccessible = true }
                val ctcCollapse = Ocr.Companion::class.java.declaredMethods.single { it.name.startsWith("ctcCollapse") }
                    .apply { isAccessible = true }
                val peMethod = Ocr.Companion::class.java.declaredMethods.single { it.name.startsWith("sinusoidalPe") }
                    .apply { isAccessible = true }
                val handle = Ocr::class.java.getDeclaredField("ncnnHandle").apply { isAccessible = true }.getLong(ocr)

                val cases = listOf(
                    Triple(listOf(Pt(28f, 48f), Pt(300f, 48f), Pt(300f, 108f), Pt(28f, 108f)), false, false),
                    Triple(listOf(Pt(314f, 18f), Pt(368f, 18f), Pt(368f, 304f), Pt(314f, 304f)), true, false),
                    Triple(listOf(Pt(30f, 166f), Pt(210f, 166f), Pt(210f, 224f), Pt(30f, 224f)), false, true),
                )
                for ((pts, isV, invert) in cases) {
                    val stripBuf = checkNotNull(toStrip.invoke(ocr, srcPage, pts, isV, 48, true, invert, false, null))
                    val px = stripBuf.javaClass.getDeclaredField("pixels")
                        .apply { isAccessible = true }.get(stripBuf) as IntArray
                    val sw = stripBuf.javaClass.getDeclaredField("width")
                        .apply { isAccessible = true }.getInt(stripBuf)
                    val sh = stripBuf.javaClass.getDeclaredField("height")
                        .apply { isAccessible = true }.getInt(stripBuf)
                    val bmp = Bitmap.createBitmap(px, sw, sh, Bitmap.Config.ARGB_8888)
                    try {
                        val chwFromBuf = checkNotNull(stripToChwBuf.invoke(ocr, stripBuf, 32))
                        val chwFromBmp = checkNotNull(stripToChwBmp.invoke(ocr, bmp, 32))
                        val arrBuf = chwFromBuf.javaClass.getDeclaredField("chw")
                            .apply { isAccessible = true }.get(chwFromBuf) as FloatArray
                        val arrBmp = chwFromBmp.javaClass.getDeclaredField("chw")
                            .apply { isAccessible = true }.get(chwFromBmp) as FloatArray
                        val w = chwFromBuf.javaClass.getDeclaredField("w")
                            .apply { isAccessible = true }.getInt(chwFromBuf)
                        val h = chwFromBuf.javaClass.getDeclaredField("h")
                            .apply { isAccessible = true }.getInt(chwFromBuf)
                        assertEquals(arrBmp.size, arrBuf.size)
                        for (i in arrBuf.indices) {
                            assertEquals(
                                "CHW raw float bit mismatch at $i",
                                arrBmp[i].toRawBits(),
                                arrBuf[i].toRawBits(),
                            )
                        }
                        val t = w / 4 - 1
                        val pe = peMethod.invoke(Ocr.Companion, t) as FloatArray
                        val idxFull = IntArray(t)
                        val logpFull = FloatArray(t)
                        val idxEmitted = IntArray(t)
                        val logpEmitted = FloatArray(t)
                        assertEquals(
                            t,
                            NcnnBackend.ocrCtc(
                                handle,
                                arrBuf,
                                w,
                                h,
                                pe,
                                t,
                                alphabet.size,
                                idxFull,
                                logpFull,
                                true,
                                false,
                            ),
                        )
                        assertEquals(
                            t,
                            NcnnBackend.ocrCtc(
                                handle,
                                arrBuf,
                                w,
                                h,
                                pe,
                                t,
                                alphabet.size,
                                idxEmitted,
                                logpEmitted,
                                true,
                                true,
                            ),
                        )
                        assertArrayEquals("NEON argmax idx mismatch", idxFull, idxEmitted)
                        @Suppress("UNCHECKED_CAST")
                        val collapsedFull = ctcCollapse.invoke(
                            Ocr.Companion,
                            idxFull,
                            logpFull,
                            t,
                            alphabet,
                        ) as Pair<String, Float>

                        @Suppress("UNCHECKED_CAST")
                        val collapsedEmitted = ctcCollapse.invoke(
                            Ocr.Companion,
                            idxEmitted,
                            logpEmitted,
                            t,
                            alphabet,
                        ) as Pair<String, Float>
                        assertEquals(collapsedFull.first, collapsedEmitted.first)
                        assertEquals(collapsedFull.second.toRawBits(), collapsedEmitted.second.toRawBits())
                    } finally {
                        bmp.recycle()
                    }
                }
            }

            // 2. Single-channel dbOut vs 2-channel dbOut parity on ARM64 DBNet
            val detHandle = NcnnBackend.createNetEx(
                detModel.path,
                File(detModel.parentFile, "dbnet_detect.ncnn.bin").path,
                1,
                true,
                true,
            )
            check(detHandle != 0L)
            try {
                val pre = Detector.preprocess(srcPage, 512, false)
                val area = pre.w * pre.h
                val db1 = FloatArray(area)
                val mask1 = FloatArray(area)
                val db2 = FloatArray(2 * area)
                val mask2 = FloatArray(area)
                val rc1 = NcnnBackend.detectDbnet(detHandle, pre.chw, pre.w, pre.h, db1, mask1)
                val rc2 = NcnnBackend.detectDbnet(detHandle, pre.chw, pre.w, pre.h, db2, mask2)
                assertEquals(rc2, rc1)
                for (i in 0 until area) {
                    assertEquals(db2[i].toRawBits(), db1[i].toRawBits())
                    assertEquals(mask2[i].toRawBits(), mask1[i].toRawBits())
                }
            } finally {
                NcnnBackend.releaseNet(detHandle)
            }
        } finally {
            srcPage.recycle()
        }

        // 3. Speculative AOT hit on page with dialogue + echoed "14" page number (1 AOT call instead of 2)
        val specPage = Bitmap.createBitmap(520, 420, Bitmap.Config.ARGB_8888)
        try {
            Canvas(specPage).apply {
                drawColor(Color.rgb(210, 220, 235))
                // Textured background so AOT is actually exercised instead of flat-fill shortcut
                val stripe = Paint().apply { color = Color.rgb(155, 170, 195) }
                for (y in 0 until 420 step 8) {
                    drawRect(0f, y.toFloat(), 520f, (y + 3).toFloat(), stripe)
                }
                val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 42f
                    isFakeBoldText = true
                }
                drawText("明日は行くよ", 60f, 130f, textPaint)
                drawText("14", 240f, 360f, textPaint)
            }
            val echoDigitsTranslator = object : Translator {
                override suspend fun translate(queries: List<String>): List<String> =
                    queries.map { q -> if (q.trim().all { it.isDigit() }) q.trim() else "내일은 갈게" }
            }
            Detector(detModel.path).use { detector ->
                Ocr(ocrModel.path, alphabet, OcrConfig(concurrent = false)).use { ocr ->
                    Inpainter(aotModel.path, InpainterConfig(method = "aot")).use { inpainter ->
                        val pipeline = Pipeline(detector, ocr, echoDigitsTranslator, inpainter, EngineConfig())
                        val previousSink = EngineTrace.sink
                        val aotCalls = AtomicInteger()
                        val result = try {
                            EngineTrace.sink = { msg ->
                                if (msg.startsWith("ncnn.inpaint.call ")) aotCalls.incrementAndGet()
                                previousSink?.invoke(msg)
                            }
                            pipeline.translatePage(specPage)
                        } finally {
                            EngineTrace.sink = previousSink
                        }
                        assertTrue("Expected Translated, got $result", result is PageResult.Translated)
                        val translated = result as PageResult.Translated
                        try {
                            assertEquals(
                                "Speculative AOT must hit (1 AOT call instead of 2) when numeric region is echoed",
                                1,
                                aotCalls.get(),
                            )
                        } finally {
                            translated.page.recycle()
                            translated.analysis?.mask?.recycle()
                        }
                    }
                }
            }
        } finally {
            specPage.recycle()
        }
    }

    private fun requireAudit() {
        assertEquals("app.yomitori.yakuyomi.audit", context.packageName)
        assertTrue("Actual 64-bit ARM64 process is required", Process.is64Bit())
    }

    private fun model(name: String): File = File(context.filesDir, "models/$name.ncnn.param").also {
        assertTrue("Missing model param: ${it.path}", it.isFile)
        assertTrue("Missing model bin: $name", File(context.filesDir, "models/$name.ncnn.bin").isFile)
    }

    private fun loadAlphabet(): List<String> =
        context.assets.open("models/alphabet-all-v5.txt").bufferedReader().use { it.readLines() }

    private fun drawVerticalColumn(
        canvas: Canvas,
        text: String,
        cx: Float,
        startY: Float,
        stepY: Float,
        paint: Paint,
    ) {
        for ((index, ch) in text.withIndex()) {
            val glyph = ch.toString()
            val glyphWidth = paint.measureText(glyph)
            val x = (cx - glyphWidth / 2f).roundToInt().toFloat()
            val y = startY + index * stepY
            canvas.drawText(glyph, x, y, paint)
        }
    }

    private suspend fun traceAotCalls(block: suspend () -> Bitmap): Pair<Bitmap, Int> {
        val previous = EngineTrace.sink
        val calls = AtomicInteger()
        return try {
            EngineTrace.sink = { message ->
                if (message.startsWith("ncnn.inpaint.call ")) calls.incrementAndGet()
                previous?.invoke(message)
            }
            block() to calls.get()
        } finally {
            EngineTrace.sink = previous
        }
    }

    private fun Bitmap.pixels(): IntArray = IntArray(width * height).also {
        getPixels(it, 0, width, 0, 0, width, height)
    }
}
