package mihon.translation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class RenderingQualityTest {
    private fun region(text: String, angle: Float = 0f) = TextRegion(
        listOf(TextLine(listOf(Pt(180f, 90f), Pt(250f, 90f), Pt(250f, 240f), Pt(180f, 240f)), 1f)),
        "v",
        angle,
        215f,
        165f,
        70f,
        150f,
    ).apply { translatedText = text }

    private fun Bitmap.pixels() = IntArray(width * height).also { getPixels(it, 0, width, 0, 0, width, height) }

    private fun changedBounds(before: IntArray, rendered: Bitmap): Rect {
        val after = rendered.pixels()
        val bounds = Rect(rendered.width, rendered.height, 0, 0)
        for (y in 0 until rendered.height) {
            for (x in 0 until rendered.width) {
                if (before[y * rendered.width + x] == after[y * rendered.width + x]) continue
                bounds.left = minOf(bounds.left, x)
                bounds.top = minOf(bounds.top, y)
                bounds.right = maxOf(bounds.right, x + 1)
                bounds.bottom = maxOf(bounds.bottom, y + 1)
            }
        }
        return bounds
    }

    @Test
    fun narrowKoreanBubbleUsesReadableHorizontalLayoutAndExportsMeasuredFixtures() {
        val source = Bitmap.createBitmap(512, 384, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            for (y in 300 until 340) for (x in 360 until 430) setPixel(x, y, Color.BLUE)
        }
        val protected = TextRegion(
            listOf(TextLine(listOf(Pt(360f, 300f), Pt(430f, 300f), Pt(430f, 340f), Pt(360f, 340f)), 1f)),
            "h",
        ).apply { preserveOriginal = true }
        val before = source.pixels()
        val output = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "rendering-quality")
            .apply { mkdirs() }
        val measurements = JSONArray()
        val text = "오늘은 정말 좋은 날이에요."
        val cfg = RenderConfig(fontSizeMin = 20, fontSizeMax = 20, fontScale = 1f)
        val bitmaps = ArrayList<Bitmap>()
        fun render(name: String, item: TextRegion, config: RenderConfig): Bitmap {
            val rendered = Renderer.render(source, listOf(item, protected), config)
            bitmaps.add(rendered)
            val bounds = changedBounds(before, rendered)
            assertFalse("Fixture must contain visible translated ink", bounds.isEmpty)
            assertTrue(
                bounds.left > 0 && bounds.top > 0 && bounds.right < source.width && bounds.bottom < source.height,
            )
            for (y in 300 until 340) {
                for (x in 360 until 430) {
                    assertTrue("Protected lettering changed", rendered.getPixel(x, y) == Color.BLUE)
                }
            }
            File(output, "$name.png").outputStream().use {
                assertTrue(rendered.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            measurements.put(
                JSONObject().put("fixture", name).put("text", item.translatedText)
                    .put("fontSize", 20).put("orientation", config.orientation.name).put("angle", item.angle)
                    .put("inkLeft", bounds.left).put("inkTop", bounds.top)
                    .put("inkRight", bounds.right).put("inkBottom", bounds.bottom)
                    .put("protectedPixelsUnchanged", true),
            )
            assertArrayEquals(before, source.pixels())
            return rendered
        }
        try {
            File(output, "source.png").outputStream().use { source.compress(Bitmap.CompressFormat.PNG, 100, it) }
            // Previously rowTrim=3 forced nearly one glyph per row and rejected this fixed 20 px size.
            val auto = render("narrow-korean-auto", region(text), cfg)
            val horizontal =
                render("narrow-korean-horizontal", region(text), cfg.copy(orientation = TextOrientation.HORIZONTAL))
            assertTrue("AUTO must use horizontal Korean even when the source is vertical", auto.sameAs(horizontal))
            val vertical =
                render(
                    "narrow-korean-explicit-vertical",
                    region(text),
                    cfg.copy(orientation = TextOrientation.VERTICAL),
                )
            assertFalse("Explicit vertical remains supported", auto.sameAs(vertical))
            val ink = changedBounds(before, auto)
            assertTrue("Layout should span multiple readable rows", ink.height() > 40)
            assertTrue(
                "Horizontal layout remains centered in the bubble",
                kotlin.math.abs(ink.exactCenterX() - 215f) < 10f,
            )
            render("rotated-korean", region(text, 25f), cfg)
            render("paragraphs-and-unicode", region("안녕!\n\n가족 👩‍💻\n좋아요 ❤️"), cfg)
            render(
                "vertical-unicode-paragraphs",
                region("안녕👩‍💻\n좋아❤️"),
                cfg.copy(orientation = TextOrientation.VERTICAL),
            )
            File(output, "measurements.json").writeText(measurements.toString(2))
            assertTrue(File(output, "measurements.json").length() > 0)
        } finally {
            bitmaps.forEach(Bitmap::recycle)
            source.recycle()
        }
    }

    @Test
    fun tallVerticalKoreanBubbleStaysWithinBubbleHeightAndAvoidsMidWordOverflow() {
        val source = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val before = source.pixels()
        val tallVertical = TextRegion(
            listOf(TextLine(listOf(Pt(150f, 120f), Pt(246f, 120f), Pt(246f, 372f), Pt(150f, 372f)), 1f)),
            "v",
            0f,
            198f,
            246f,
            96f,
            252f,
        ).apply {
            translatedText = "겸손 떨지 마~ 이번엔 평균 50점도 못 넘겼잖아."
        }
        try {
            val rendered = Renderer.render(source, listOf(tallVertical), RenderConfig())
            try {
                val bounds = changedBounds(before, rendered)
                assertFalse("Rendered bubble must contain visible ink", bounds.isEmpty)
                assertTrue("Ink overflowed above tall vertical bubble: top=${bounds.top}", bounds.top >= 100)
                assertTrue("Ink overflowed below tall vertical bubble: bottom=${bounds.bottom}", bounds.bottom <= 392)
                assertArrayEquals(before, source.pixels())
            } finally {
                rendered.recycle()
            }
        } finally {
            source.recycle()
        }
    }

    @Test
    fun multiLineKoreanBubbleBalancesLineWidthsWithoutIncreasingHeightOrClipping() {
        val source = Bitmap.createBitmap(512, 384, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.DKGRAY)
        }
        val canvas = Canvas(source)
        val balloon = RectF(40f, 50f, 380f, 250f)
        val balloonPaint = Paint().apply {
            color = Color.WHITE
            isAntiAlias = true
        }
        canvas.drawRoundRect(balloon, 40f, 40f, balloonPaint)
        val protectedRect = Rect(410, 290, 480, 340)
        canvas.drawRect(RectF(protectedRect), Paint().apply { color = Color.BLUE })

        val protectedRegion = TextRegion(
            listOf(
                TextLine(
                    listOf(
                        Pt(protectedRect.left.toFloat(), protectedRect.top.toFloat()),
                        Pt(protectedRect.right.toFloat(), protectedRect.top.toFloat()),
                        Pt(protectedRect.right.toFloat(), protectedRect.bottom.toFloat()),
                        Pt(protectedRect.left.toFloat(), protectedRect.bottom.toFloat()),
                    ),
                    1f,
                ),
            ),
            "h",
        ).apply { preserveOriginal = true }

        val text = "지금 정말로 그렇게 말하는 거야?"
        val horizontalBubble = TextRegion(
            listOf(TextLine(listOf(Pt(80f, 95f), Pt(340f, 95f), Pt(340f, 205f), Pt(80f, 205f)), 1f)),
            "h",
            0f,
            210f,
            150f,
            260f,
            110f,
        ).apply { translatedText = text }

        val reflowBubble = TextRegion(
            listOf(TextLine(listOf(Pt(190f, 90f), Pt(230f, 90f), Pt(230f, 210f), Pt(190f, 210f)), 1f)),
            "v",
            0f,
            210f,
            150f,
            40f,
            120f,
        ).apply { translatedText = text }

        val before = source.pixels()
        try {
            val cases = listOf(
                horizontalBubble to RenderConfig(
                    orientation = TextOrientation.HORIZONTAL,
                    fontSizeMin = 22,
                    fontSizeMax = 22,
                    fontScale = 1f,
                    expandW = 1f,
                    expandH = 1f,
                    rowTrim = 0,
                ),
                reflowBubble to RenderConfig(orientation = TextOrientation.AUTO),
            )
            for ((bubbleRegion, cfg) in cases) {
                val rendered = Renderer.render(source, listOf(bubbleRegion, protectedRegion), cfg)
                try {
                    val bounds = changedBounds(before, rendered)
                    assertFalse("Balanced Korean bubble must contain visible ink", bounds.isEmpty)
                    assertTrue(
                        "Ink escaped balloon bounds: $bounds",
                        bounds.left >= balloon.left.toInt() &&
                            bounds.top >= balloon.top.toInt() &&
                            bounds.right <= balloon.right.toInt() &&
                            bounds.bottom <= balloon.bottom.toInt(),
                    )
                    assertTrue(
                        "Multi-line Korean bubble should remain centered: centerX=${bounds.exactCenterX()}",
                        kotlin.math.abs(bounds.exactCenterX() - 210f) < 12f,
                    )
                    assertTrue(
                        "Expected compact multi-line height without vertical blowup: $bounds",
                        bounds.height() <= 160,
                    )
                    assertTrue(
                        "Expected horizontal multi-line spread inside balloon: $bounds",
                        bounds.width() > 120,
                    )
                    for (y in protectedRect.top until protectedRect.bottom) {
                        for (x in protectedRect.left until protectedRect.right) {
                            assertTrue("Protected region pixel changed at $x,$y", rendered.getPixel(x, y) == Color.BLUE)
                        }
                    }
                    assertArrayEquals(before, source.pixels())
                } finally {
                    rendered.recycle()
                }
            }
        } finally {
            source.recycle()
        }
    }
}
