package mihon.translation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Bundle
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import li.joye.yakuyomi.engine.AnalysisRgb
import li.joye.yakuyomi.engine.InternalEngineApi
import li.joye.yakuyomi.engine.Ocr
import li.joye.yakuyomi.engine.OcrConfig
import li.joye.yakuyomi.engine.OcrSelectionDiagnostics
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.TextLine
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.lang.reflect.InvocationTargetException

/** Offline native controls. No detector, page translation, API, saved progress or Activity. */
@OptIn(InternalEngineApi::class)
@RunWith(AndroidJUnit4::class)
class OcrPolarityRecoveryTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test
    fun sourceCropInversionMatchesWholePageBeforeWarp() {
        requireAudit()
        val diagnostics = OcrSelectionDiagnostics()
        withOcr(diagnostics) { ocr ->
            val normal = method("transformedRegion")
            val inverted = method("transformedRegionFromSource")
            val plans = listOf(
                listOf(Pt(0f, 0f), Pt(95f, 0f), Pt(95f, 79f), Pt(0f, 79f)) to false,
                listOf(Pt(7f, 16f), Pt(78f, 4f), Pt(91f, 52f), Pt(20f, 64f)) to false,
                listOf(Pt(10f, 8f), Pt(34f, 8f), Pt(34f, 72f), Pt(10f, 72f)) to true,
                listOf(Pt(0f, 0f), Pt(35f, 0f), Pt(35f, 79f), Pt(0f, 79f)) to true,
            )
            var comparisons = 0
            for (alpha in listOf(false, true)) {
                val densityReference = mutableListOf<IntArray>()
                for (density in listOf(0, 160, 420)) {
                    val source = pattern(alpha).apply { this.density = density }
                    val before = pixels(source)
                    val metadata = metadata(source)
                    try {
                        AnalysisRgb.acquire(source).use { input ->
                            val analysis = input.bitmap
                            val analysisBefore = pixels(analysis)
                            val whole = Bitmap.createBitmap(analysis.width, analysis.height, Bitmap.Config.ARGB_8888)
                            try {
                                whole.density = analysis.density
                                whole.setHasAlpha(false)
                                whole.setPixels(
                                    analysisBefore.map { it xor 0x00FFFFFF }.toIntArray(),
                                    0,
                                    analysis.width,
                                    0,
                                    0,
                                    analysis.width,
                                    analysis.height,
                                )
                                for ((planIndex, plan) in plans.withIndex()) {
                                    val (quad, vertical) = plan
                                    val expected = requireNotNull(
                                        invoke(normal, ocr, whole, quad, vertical, 48, true) as Bitmap?,
                                    )
                                    try {
                                        val actual = requireNotNull(
                                            invoke(
                                                inverted, ocr, analysis, quad, vertical, 48, true, true, null,
                                            ) as Bitmap?,
                                        )
                                        try {
                                            assertEquals(metadata(expected), metadata(actual))
                                            assertArrayEquals(
                                                "Invert before interpolation",
                                                pixels(expected),
                                                pixels(actual),
                                            )
                                            if (density == 0) {
                                                densityReference += pixels(actual)
                                            } else {
                                                assertArrayEquals(
                                                    "Pixel coordinates must ignore source density",
                                                    densityReference[planIndex],
                                                    pixels(actual),
                                                )
                                            }
                                            comparisons++
                                        } finally {
                                            actual.recycle()
                                        }
                                    } finally {
                                        expected.recycle()
                                    }
                                }
                                assertArrayEquals(analysisBefore, pixels(analysis))
                            } finally {
                                whole.recycle()
                            }
                        }
                        assertFalse(source.isRecycled)
                        assertEquals(metadata, metadata(source))
                        assertArrayEquals(before, pixels(source))
                    } finally {
                        source.recycle()
                    }
                }
            }
            assertEquals(24, comparisons)
            assertTrue("Warp controls must not run OCR inference", diagnostics.snapshot().events.isEmpty())
            evidence(
                "source-pixel-parity",
                JSONObject().put("comparisons", comparisons).put("exact", true).put("recognizeCalls", 0),
            )
        }
    }

    @Test
    fun neutralPolarityControlsDoNotRewriteSuccessfulOrEmptyInputs() = runBlocking {
        requireAudit()
        val diagnostics = OcrSelectionDiagnostics(maxLines = 32, maxEvents = 2048)
        val alphabet = context.assets.open("models/alphabet-all-v5.txt").bufferedReader().use { it.readLines() }
        val model = model()
        Ocr(model.path, alphabet, OcrConfig(concurrent = false), diagnostics).use { ocr ->
            ocr.warmUp()
            val expected = "私はここにいます"
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 60f }
            assertTrue(expected.codePoints().allMatch { paint.hasGlyph(String(Character.toChars(it))) })
            val bounds = Rect().also { paint.getTextBounds(expected, 0, expected.length, it) }
            val quad = listOf(
                Pt(24f + bounds.left, 116f + bounds.top),
                Pt(24f + bounds.right, 116f + bounds.top),
                Pt(24f + bounds.right, 116f + bounds.bottom),
                Pt(24f + bounds.left, 116f + bounds.bottom),
            )
            val cases = listOf("dark-text", "light-text", "white-blank", "black-blank", "noise")
            var invertedRecoveries = 0
            for ((caseIndex, name) in cases.withIndex()) {
                val page = Bitmap.createBitmap(720, 160, Bitmap.Config.ARGB_8888)
                try {
                    val dark = name == "light-text" || name == "black-blank"
                    Canvas(page).apply {
                        drawColor(if (dark) Color.BLACK else Color.WHITE)
                        if (name.endsWith("text")) {
                            paint.color = if (dark) Color.WHITE else Color.BLACK
                            drawText(expected, 24f, 116f, paint)
                        }
                    }
                    if (name == "noise") {
                        var state = 0x13579BDF
                        val noise = IntArray(page.width * page.height) {
                            state = state xor (state shl 13)
                            state = state xor (state ushr 17)
                            state = state xor (state shl 5)
                            if (state and 7 == 0) Color.WHITE else Color.BLACK
                        }
                        page.setPixels(noise, 0, page.width, 0, 0, page.width, page.height)
                    }
                    val before = pixels(page)
                    val beforeMetadata = metadata(page)
                    val line = TextLine(quad, 1f)
                    assertTrue(ocr.recognize(page, listOf(line)).isEmpty())
                    val snapshot = diagnostics.snapshot()
                    assertFalse(snapshot.truncated)
                    val events = snapshot.events.filter { it.callOrdinal == caseIndex.toLong() + 1 }
                    val inverted = events.filter {
                        it.type == OcrSelectionDiagnostics.EventType.ATTEMPT_START && it.reason == "inverted-source-rgb"
                    }
                    assertTrue("Recovery must have at most two inverted crops", inverted.size <= 2)
                    when (name) {
                        "dark-text" -> {
                            assertEquals(expected, line.text)
                            assertTrue("Ordinary success must not be inverted", inverted.isEmpty())
                        }
                        "light-text" -> {
                            assertEquals(expected, line.text)
                            if (inverted.isNotEmpty()) {
                                assertEquals(2, inverted.size)
                                val end = events.single { it.type == OcrSelectionDiagnostics.EventType.LINE_END }
                                assertEquals("polarity-agreement", end.reason)
                                invertedRecoveries++
                            }
                        }
                        "white-blank", "black-blank" -> assertEquals("Constant images must remain empty", "", line.text)
                        "noise" -> {
                            if (inverted.isNotEmpty()) {
                                assertTrue("Inverted noise must stay empty", line.text.isBlank())
                            }
                        }
                    }
                    assertEquals(quad, line.quad)
                    assertEquals(beforeMetadata, metadata(page))
                    assertArrayEquals(before, pixels(page))
                } finally {
                    page.recycle()
                }
            }
            evidence(
                "neutral-quality",
                JSONObject().put("cases", cases.size).put("passed", true).put("invertedRecoveries", invertedRecoveries),
            )
        }
    }

    private fun requireAudit() {
        check(context.packageName == "app.yomitori.yakuyomi.audit")
        check(InstrumentationRegistry.getArguments().getString("ocrPolarityRecovery") == "true")
        check(Process.is64Bit())
    }

    private fun model(): File = File(context.filesDir, "models/ocr_48px_ctc.ncnn.param").also {
        check(it.isFile && File(context.filesDir, "models/ocr_48px_ctc.ncnn.bin").isFile)
    }

    private fun withOcr(diagnostics: OcrSelectionDiagnostics, block: (Ocr) -> Unit) {
        val alphabet = context.assets.open("models/alphabet-all-v5.txt").bufferedReader().use { it.readLines() }
        Ocr(model().path, alphabet, OcrConfig(concurrent = false), diagnostics).use(block)
    }

    private fun pattern(alpha: Boolean): Bitmap = Bitmap.createBitmap(96, 80, Bitmap.Config.ARGB_8888).apply {
        setHasAlpha(alpha)
        val data = IntArray(width * height) { index ->
            val x = index % width
            val y = index / width
            val a = if (alpha) {
                when ((x + y) % 4) {
                    0 -> 0
                    1 -> 85
                    2 -> 170
                    else -> 255
                }
            } else {
                255
            }
            val rgb = if (x < 10 || y < 10 || x >= width - 10 || y >= height - 10) {
                0
            } else {
                (((x * 29 + y * 7) and 255) shl 16) or (((x * 11 + y * 19) and 255) shl 8) or ((x * 3 + y * 31) and 255)
            }
            (a shl 24) or rgb
        }
        setPixels(data, 0, width, 0, 0, width, height)
    }

    private fun pixels(bitmap: Bitmap): IntArray = IntArray(bitmap.width * bitmap.height).also {
        bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    }

    private fun metadata(bitmap: Bitmap): List<Any?> = listOf(
        bitmap.width,
        bitmap.height,
        bitmap.density,
        bitmap.config,
        bitmap.hasAlpha(),
        bitmap.isPremultiplied,
        bitmap.colorSpace?.name,
    )

    private fun method(name: String) =
        Ocr::class.java.declaredMethods.single { it.name == name }.apply { isAccessible = true }

    private fun invoke(method: java.lang.reflect.Method, owner: Ocr, vararg arguments: Any?): Any? = try {
        method.invoke(owner, *arguments)
    } catch (failure: InvocationTargetException) {
        throw requireNotNull(failure.cause)
    }

    private fun evidence(kind: String, body: JSONObject) {
        instrumentation.sendStatus(
            2,
            Bundle().apply { putString("ocrPolarityRecoveryEvidence", body.put("kind", kind).toString()) },
        )
    }
}
