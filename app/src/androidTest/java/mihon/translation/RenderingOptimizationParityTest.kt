package mihon.translation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import androidx.test.ext.junit.runners.AndroidJUnit4
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.RenderConfig
import li.joye.yakuyomi.engine.Renderer
import li.joye.yakuyomi.engine.TextLine
import li.joye.yakuyomi.engine.TextOrientation
import li.joye.yakuyomi.engine.TextRegion
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.text.BreakIterator
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * On-device verification for Wave 2 typesetting optimizations (T1-A..D, [H-04], [H-05], [M-04], [M-05]):
 * 1. Paint.measureText(s, a, b) == Paint.measureText(s.substring(a, b)) across scripts and typefaces.
 * 2. Exact pixel-for-pixel Bitmap.sameAs parity against an independent unoptimized reference renderer.
 * 3. Zero stale-path contamination on bitmap-only emoji lines following wide Korean lines.
 */
@RunWith(AndroidJUnit4::class)
class RenderingOptimizationParityTest {

    private fun Bitmap.pixels(): IntArray =
        IntArray(width * height).also { getPixels(it, 0, width, 0, 0, width, height) }

    private fun boxRegion(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        text: String,
        direction: String = "h",
        angle: Float = 0f,
        onArt: Boolean = false,
        preserveOriginal: Boolean = false,
    ): TextRegion = TextRegion(
        lines = listOf(
            TextLine(listOf(Pt(left, top), Pt(right, top), Pt(right, bottom), Pt(left, bottom)), 1f),
        ),
        direction = direction,
        angle = angle,
        cx = (left + right) / 2f,
        cy = (top + bottom) / 2f,
        boxW = right - left,
        boxH = bottom - top,
    ).apply {
        translatedText = text
        this.onArt = onArt
        this.preserveOriginal = preserveOriginal
    }

    @Test
    fun paintMeasureTextRangeMatchesSubstringAcrossScriptsAndTypefaces() {
        val typefaces = listOf(
            "DEFAULT" to Typeface.DEFAULT,
            "DEFAULT_BOLD" to Typeface.DEFAULT_BOLD,
            "MONOSPACE" to Typeface.MONOSPACE,
            "ITALIC" to Typeface.create(Typeface.DEFAULT, Typeface.ITALIC),
        )
        val samples = listOf(
            "지금 정말로 그렇게 말하는 거야⁉ 너... 괜찮아‼",
            "\u1100\u1161나다라마바사",
            "AVAWTo fi fl ffi ffl WAVE To",
            "e\u0301 a\u0308 n\u0303 cafe\u0301",
            "🔥 👩\u200D💻 👍🏽 🇰🇷 ❤\uFE0F 😀",
            "가나·다라・50％ (테스트) 「안녕⁉」",
        )
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        for ((tfName, tf) in typefaces) {
            paint.typeface = tf
            for (size in listOf(14f, 22f, 36f)) {
                paint.textSize = size
                for (sample in samples) {
                    val clusters = ReferenceRenderer.textClusters(sample)
                    val offsets = IntArray(clusters.size + 1)
                    var pos = 0
                    for (i in clusters.indices) {
                        offsets[i] = pos
                        pos += clusters[i].length
                    }
                    offsets[clusters.size] = pos
                    for (i in 0 until clusters.size) {
                        for (j in i + 1..clusters.size) {
                            val a = offsets[i]
                            val b = offsets[j]
                            val expected = paint.measureText(sample.substring(a, b))
                            val actual = paint.measureText(sample, a, b)
                            assertEquals(
                                "Range measureText diverged ($tfName size=$size [$a,$b] of '$sample')",
                                expected,
                                actual,
                                0f,
                            )
                        }
                    }
                }
            }
        }
    }

    @Test
    fun koreanLineFollowedByBitmapEmojiLineHasZeroStalePathContamination() {
        val page = Bitmap.createBitmap(360, 260, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            val canvas = Canvas(this)
            canvas.drawRect(250f, 170f, 330f, 230f, Paint().apply { color = Color.BLUE })
        }
        val before = page.pixels()
        val protectedRegion = boxRegion(250f, 170f, 330f, 230f, "", preserveOriginal = true)
        val emojiRegions = listOf(
            boxRegion(16f, 24f, 224f, 150f, "오늘은 정말 좋은 날이에요!\n🔥\n👩\u200D💻"),
            boxRegion(8f, 166f, 232f, 244f, "넓은 한국어 문장 다음에 이모지\n🔥"),
            protectedRegion,
        )
        val cfg = RenderConfig(
            orientation = TextOrientation.HORIZONTAL,
            fontSizeMin = 12,
            fontSizeMax = 36,
            fontBorder = true,
            fontScale = 1f,
        )
        try {
            val expected = ReferenceRenderer.render(page, emojiRegions, cfg, Typeface.DEFAULT)
            val actual = Renderer.render(page, emojiRegions, cfg, Typeface.DEFAULT)
            try {
                assertFalse("Rendered page must contain visible ink", page.sameAs(actual))
                assertTrue("Bitmap emoji after Korean line diverged from reference", expected.sameAs(actual))
                for (y in 170 until 230) {
                    for (x in 250 until 330) {
                        assertEquals("Protected pixel modified at ($x,$y)", Color.BLUE, actual.getPixel(x, y))
                    }
                }
                assertArrayEquals("Source bitmap mutated", before, page.pixels())
            } finally {
                expected.recycle()
                actual.recycle()
            }
        } finally {
            page.recycle()
        }
    }

    @Test
    fun exactPixelParityAcrossHorizontalVerticalDenseRotatedItalicFontScaleAndProtectedFixtures() {
        fun assertParity(
            name: String,
            page: Bitmap,
            regions: List<TextRegion>,
            cfg: RenderConfig = RenderConfig(),
            tf: Typeface? = null,
        ) {
            val before = page.pixels()
            val expected = ReferenceRenderer.render(page, regions, cfg, tf)
            val actual = Renderer.render(page, regions, cfg, tf)
            try {
                assertFalse("$name must contain visible rendered ink", page.sameAs(actual))
                assertTrue("$name pixel output diverged from unoptimized reference", expected.sameAs(actual))
                assertArrayEquals("$name mutated input page", before, page.pixels())
            } finally {
                expected.recycle()
                actual.recycle()
            }
        }

        // 1. Horizontal (4 regions, Korean + punctuation including ⁉ ‼ · ％).
        Bitmap.createBitmap(640, 640, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }.useBitmap { page ->
            val regions = listOf(
                boxRegion(40f, 40f, 280f, 160f, "지금 정말로 그렇게 말하는 거야⁉"),
                boxRegion(340f, 40f, 590f, 170f, "겸손 떨지 마~ 평균 50％ 넘겼어‼"),
                boxRegion(40f, 250f, 290f, 410f, "오늘·내일・모레까지\n\n계속 진행해 보자."),
                boxRegion(340f, 260f, 590f, 440f, "과찬이십니다... 정말 감사드립니다!"),
            )
            assertParity("horizontal-4", page, regions, RenderConfig(orientation = TextOrientation.HORIZONTAL))
        }

        // 2. Vertical with horizontal bubble reflow (oval + rectangular white balloons on dark art).
        Bitmap.createBitmap(640, 520, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.DKGRAY)
            val c = Canvas(this)
            val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
            c.drawOval(RectF(30f, 30f, 300f, 260f), white)
            c.drawRoundRect(RectF(340f, 40f, 610f, 270f), 32f, 32f, white)
            c.drawRect(RectF(60f, 310f, 580f, 480f), white)
        }.useBitmap { page ->
            val regions = listOf(
                boxRegion(150f, 70f, 184f, 215f, "잠시만 기다려", direction = "v"),
                boxRegion(106f, 70f, 140f, 200f, "주세요⁉", direction = "v"),
                boxRegion(480f, 80f, 514f, 230f, "내일도 잘", direction = "v"),
                boxRegion(436f, 80f, 470f, 220f, "부탁드립니다‼", direction = "v"),
            )
            assertParity("vertical-reflow-4", page, regions, RenderConfig(orientation = TextOrientation.AUTO))
        }

        // 3. Dense 12-region page across light and dark backgrounds (exercises bgLuminance chunking & wrapping).
        Bitmap.createBitmap(720, 960, Bitmap.Config.ARGB_8888).apply {
            val c = Canvas(this)
            c.drawColor(Color.WHITE)
            c.drawRect(0f, 480f, 720f, 960f, Paint().apply { color = Color.rgb(24, 24, 28) })
        }.useBitmap { page ->
            val texts = listOf(
                "첫 번째 말풍선입니다.",
                "두 번째 대사예요⁉",
                "세 번째 긴 문장은 균형 있게 줄바꿈됩니다.",
                "네 번째: 평균 50％ 이상!",
                "다섯 번째\n두 줄 텍스트",
                "여섯 번째 테스트 문장입니다.",
                "일곱 번째 어두운 배경 위 흰 글씨",
                "여덟 번째 대사도 선명하게‼",
                "아홉 번째 과찬이십니다...",
                "열 번째 문장·기호・점검",
                "열한 번째 짧은 말",
                "열두 번째 마무리 문장입니다.",
            )
            val regions = ArrayList<TextRegion>(12)
            for (i in 0 until 12) {
                val col = i % 3
                val row = i / 3
                val left = 24f + col * 232f
                val top = 28f + row * 230f
                regions.add(boxRegion(left, top, left + 204f, top + 184f, texts[i]))
            }
            assertParity("dense-12", page, regions, RenderConfig(orientation = TextOrientation.HORIZONTAL))
        }

        // 4. Rotated (±15°).
        Bitmap.createBitmap(640, 400, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }.useBitmap { page ->
            val regions = listOf(
                boxRegion(50f, 90f, 270f, 250f, "기울어진 말풍선 테스트입니다!", angle = 15f),
                boxRegion(360f, 90f, 580f, 250f, "반대 방향 회전 테스트예요⁉", angle = -15f),
            )
            assertParity("rotated-plus-minus-15", page, regions, RenderConfig(orientation = TextOrientation.HORIZONTAL))
        }

        // 5. Italic typeface.
        Bitmap.createBitmap(512, 320, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }.useBitmap { page ->
            val regions = listOf(
                boxRegion(36f, 40f, 476f, 150f, "이탤릭 글꼴에서도 경계와 여백이 정확해야 합니다!"),
                boxRegion(60f, 180f, 452f, 280f, "AVAWTo Italic fi fl ⁉"),
            )
            assertParity(
                "italic",
                page,
                regions,
                RenderConfig(orientation = TextOrientation.HORIZONTAL),
                Typeface.create(Typeface.DEFAULT, Typeface.ITALIC),
            )
        }

        // 6. fontScale = 1.2f ([H-04] maxSize preservation).
        Bitmap.createBitmap(512, 384, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }.useBitmap { page ->
            val regions = listOf(
                boxRegion(60f, 40f, 452f, 150f, "글꼴 배율 1.2 적용 테스트"),
                boxRegion(80f, 190f, 432f, 340f, "여러 줄 한국어 문장도\n확대 배율에서 정확히 맞춥니다."),
            )
            assertParity(
                "font-scale-1.2",
                page,
                regions,
                RenderConfig(
                    orientation = TextOrientation.HORIZONTAL,
                    fontSizeMin = 10,
                    fontSizeMax = 48,
                    fontScale = 1.2f,
                ),
            )
        }

        // 7. Protected regions (pass 1 hits the protected block, forcing avoidProtected = true shrink recovery).
        Bitmap.createBitmap(512, 384, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            Canvas(this).drawRect(212f, 115f, 295f, 185f, Paint().apply { color = Color.RED })
        }.useBitmap { page ->
            val translatedOnly = boxRegion(120f, 95f, 240f, 205f, "침범회피", onArt = false)
            val protectedBox = boxRegion(212f, 115f, 295f, 185f, "", preserveOriginal = true)
            val cfg = RenderConfig(orientation = TextOrientation.HORIZONTAL, fontSizeMin = 10, fontSizeMax = 44)
            val unguarded = Renderer.render(page, listOf(translatedOnly), cfg)
            try {
                assertFalse(
                    "Pass 1 must touch the protected coordinates so recovery is exercised",
                    page.sameAs(unguarded),
                )
            } finally {
                unguarded.recycle()
            }
            assertParity(
                "protected-region-recovery",
                page,
                listOf(translatedOnly, protectedBox),
                cfg,
            )
        }
    }

    @Test
    fun verticalBubbleWithSubpixelNegativeEdgeStillReflowsOnEnclosedWhiteBackground() {
        val page = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.DKGRAY)
            Canvas(this).drawRect(40f, 0f, 280f, 210f, Paint().apply { color = Color.WHITE })
        }
        val before = page.pixels()
        val negativeTopRegion = boxRegion(140f, -0.25f, 176f, 180f, "안녕\n반가워", direction = "v")
        val clampedZeroRegion = boxRegion(140f, 0f, 176f, 180f, "안녕\n반가워", direction = "v")
        val cfg = RenderConfig(orientation = TextOrientation.AUTO)
        try {
            val actual = Renderer.render(page, listOf(negativeTopRegion), cfg, Typeface.DEFAULT)
            val expected = Renderer.render(page, listOf(clampedZeroRegion), cfg, Typeface.DEFAULT)
            try {
                assertFalse("Reflowed bubble must contain visible ink", page.sameAs(actual))
                assertTrue(
                    "Sub-pixel negative top edge must render identically to clamped top=0",
                    expected.sameAs(actual),
                )
                val pixels = actual.pixels()
                var minInkX = actual.width
                var maxInkX = -1
                for (y in 0 until 210) {
                    val row = y * actual.width
                    for (x in 40 until 280) {
                        if (pixels[row + x] != Color.WHITE) {
                            if (x < minInkX) minInkX = x
                            if (x > maxInkX) maxInkX = x
                        }
                    }
                }
                assertTrue(
                    "Expected reflowed ink to widen left beyond narrow column (minInkX=$minInkX)",
                    minInkX < 120,
                )
                assertTrue(
                    "Expected reflowed ink to widen right beyond narrow column (maxInkX=$maxInkX)",
                    maxInkX > 196,
                )
                assertArrayEquals("Source bitmap must remain unmutated", before, page.pixels())
            } finally {
                expected.recycle()
                actual.recycle()
            }
        } finally {
            page.recycle()
        }
    }

    private inline fun Bitmap.useBitmap(block: (Bitmap) -> Unit) {
        try {
            block(this)
        } finally {
            recycle()
        }
    }
}

/**
 * Independent, unoptimized pre-Wave-2 reference implementation of Renderer for exact Bitmap.sameAs parity checks.
 * Uses linear wrap scans, 1-column reflow getPixels, full-region bgLuminance, fresh Path/Rect allocations per line,
 * and zero fitsInk fast-accept or wrap caching.
 */
private object ReferenceRenderer {
    private const val STROKE_RATIO = 0.10f
    private const val MAX_TCY = 4
    private const val REFLOW_WHITE_MIN_CHANNEL = 245
    private const val REFLOW_WHITE_MAX_CHROMA = 8
    private const val MAX_BALANCE_SPANS = 64
    private const val MAX_BALANCE_LINES = 16
    private const val WIDOW_PENALTY = 0.15f
    private const val TOP_HEAVY_TIE_BREAK = 1e-4f
    private const val NO_LINE_START =
        ",.!?:;%)]}、。，．：；！？”’）〕】｝」』》〉…‥ー~〜～―—ゝゞヽヾ々ぁぃぅぇぉっゃゅょゎァィゥェォッャュョヮ‼⁉⁇⁈·・％"
    private const val NO_LINE_END = "([{‘“（〔【｛「『《〈"
    private const val NO_START =
        ",.!?:;%)]}、。，．：；！？”’）〕】｝」』》〉…‥ーゝゞヽヾ々ぁぃぅぇぉっゃゅょゎァィゥェォッャュョヮ‼⁉⁇⁈·・％"
    private const val NO_END = "([{‘“（〔【｛「『《〈"
    private const val ROTATE_CHARS = "ー－—―‐~〜～…‥（）()「」『』【】〔〕［］｛｝〈〉《》＜＞<>｜|：;"

    private data class PixelBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width: Int get() = right - left
    }

    private data class ReflowColumn(val index: Int, val bounds: PixelBounds, val text: String)
    private data class ReflowArea(val members: Set<Int>, val bounds: PixelBounds, val text: String)
    private data class Wrapped(val lines: List<String>, val midWordSplits: Int)
    private data class GlyphInk(val path: Path, val bounds: RectF)
    private class ProtectedPixelOverlap : IllegalStateException("overlap")

    fun render(page: Bitmap, regions: List<TextRegion>, cfg: RenderConfig, tf: Typeface?): Bitmap = try {
        renderAttempt(page, regions, cfg, tf, avoidProtected = false)
    } catch (_: ProtectedPixelOverlap) {
        renderAttempt(page, regions, cfg, tf, avoidProtected = true)
    }

    private fun renderAttempt(
        page: Bitmap,
        regions: List<TextRegion>,
        cfg: RenderConfig,
        tf: Typeface?,
        avoidProtected: Boolean,
    ): Bitmap {
        val out = page.copy(Bitmap.Config.ARGB_8888, true)
        try {
            val canvas = Canvas(out)
            val face = tf ?: Typeface.DEFAULT
            val fill = Paint().apply {
                color = Color.BLACK
                isAntiAlias = true
                typeface = face
            }
            val stroke = Paint().apply {
                color = Color.WHITE
                style = Paint.Style.STROKE
                strokeWidth = 4f
                isAntiAlias = true
                typeface = face
            }
            val reflow = horizontalReflow(page, regions, cfg)
            val reserved = reflow.map {
                RectF(
                    it.bounds.left.toFloat(),
                    it.bounds.top.toFloat(),
                    it.bounds.right.toFloat(),
                    it.bounds.bottom.toFloat(),
                )
            }
            val uprightProtected = regions.filter { it.preserveOriginal }.mapNotNull { r ->
                val b = PixelBounds(
                    floor(r.x0).toInt().coerceIn(0, page.width),
                    floor(r.y0).toInt().coerceIn(0, page.height),
                    ceil(r.x1).toInt().coerceIn(0, page.width),
                    ceil(r.y1).toInt().coerceIn(0, page.height),
                )
                if (b.left >= b.right || b.top >= b.bottom) null else b
            }
            val protectedRects = if (avoidProtected) {
                uprightProtected.map {
                    RectF(
                        (it.left - 1).coerceAtLeast(0).toFloat(),
                        (it.top - 1).coerceAtLeast(0).toFloat(),
                        (it.right + 1).coerceAtMost(page.width).toFloat(),
                        (it.bottom + 1).coerceAtMost(page.height).toFloat(),
                    )
                }
            } else {
                emptyList()
            }
            val forbidden = reserved + protectedRects
            for ((index, region) in regions.withIndex()) {
                if (region.preserveOriginal) continue
                val area = reflow.firstOrNull { index in it.members }
                if (area != null && index != area.members.minOrNull()) continue
                val text = area?.text ?: region.translatedText.ifBlank { region.sourceText }
                if (text.isBlank()) continue
                val (fillColor, outlineColor) = textColors(page, region, cfg)
                fill.color = fillColor
                stroke.color = outlineColor
                if (area != null) {
                    val bounds = RectF(
                        area.bounds.left.toFloat(),
                        area.bounds.top.toFloat(),
                        area.bounds.right.toFloat(),
                        area.bounds.bottom.toFloat(),
                    )
                    drawHorizontal(
                        canvas,
                        bounds.left,
                        bounds.top,
                        bounds.right,
                        bounds.bottom,
                        text,
                        fill,
                        stroke,
                        cfg.copy(expandW = 1f, expandH = 1f, rowTrim = 0),
                        false,
                        bounds,
                        protectedRects,
                    )
                    continue
                }
                val vertical = when (cfg.orientation) {
                    TextOrientation.AUTO -> region.direction == "v" && !hasHangul(text)
                    TextOrientation.VERTICAL -> true
                    TextOrientation.HORIZONTAL -> false
                }
                val rotate = abs(region.angle) >= 1f
                val x0: Float
                val y0: Float
                val x1: Float
                val y1: Float
                if (rotate) {
                    x0 = region.cx - region.boxW / 2f
                    y0 = region.cy - region.boxH / 2f
                    x1 = region.cx + region.boxW / 2f
                    y1 = region.cy + region.boxH / 2f
                    canvas.save()
                    canvas.rotate(region.angle, region.cx, region.cy)
                } else {
                    x0 = region.x0
                    y0 = region.y0
                    x1 = region.x1
                    y1 = region.y1
                }
                if (vertical) {
                    drawVertical(canvas, x0, y0, x1, y1, text, fill, stroke, cfg, region.onArt, forbidden)
                } else {
                    drawHorizontal(
                        canvas,
                        x0,
                        y0,
                        x1,
                        y1,
                        text,
                        fill,
                        stroke,
                        cfg,
                        region.onArt,
                        null,
                        forbidden,
                        sourceVertical = region.direction == "v",
                    )
                }
                if (rotate) canvas.restore()
            }
            checkProtectedPixels(page, out, uprightProtected)
            return out
        } catch (e: Throwable) {
            out.recycle()
            throw e
        }
    }

    private fun checkProtectedPixels(source: Bitmap, rendered: Bitmap, bounds: List<PixelBounds>) {
        val maxWidth = bounds.maxOfOrNull { it.width } ?: return
        val before = IntArray(maxWidth)
        val after = IntArray(maxWidth)
        for (box in bounds) {
            for (y in box.top until box.bottom) {
                source.getPixels(before, 0, box.width, box.left, y, box.width, 1)
                rendered.getPixels(after, 0, box.width, box.left, y, box.width, 1)
                if ((0 until box.width).any { before[it] != after[it] }) throw ProtectedPixelOverlap()
            }
        }
    }

    private fun isReflowClearWhite(argb: Int): Boolean {
        if ((argb ushr 24) != 255) return false
        val r = (argb ushr 16) and 255
        val g = (argb ushr 8) and 255
        val b = argb and 255
        val minC = minOf(r, g, b)
        val maxC = maxOf(r, g, b)
        return minC >= REFLOW_WHITE_MIN_CHANNEL && maxC - minC <= REFLOW_WHITE_MAX_CHROMA
    }

    private fun horizontalReflow(page: Bitmap, regions: List<TextRegion>, cfg: RenderConfig): List<ReflowArea> {
        if (cfg.orientation == TextOrientation.VERTICAL) return emptyList()
        fun bounds(r: TextRegion, expand: Boolean): PixelBounds {
            val padX = if (expand) (r.x1 - r.x0) * maxOf(0f, cfg.expandW - 1f) / 2f else 0f
            val padY = if (expand) (r.y1 - r.y0) * maxOf(0f, cfg.expandH - 1f) / 2f else 0f
            return PixelBounds(
                floor(r.x0 - padX).toInt(),
                floor(r.y0 - padY).toInt(),
                ceil(r.x1 + padX).toInt(),
                ceil(r.y1 + padY).toInt(),
            )
        }
        val columns = regions.mapIndexedNotNull { index, r ->
            val text = r.translatedText
            val box = bounds(r, false)
            if (r.preserveOriginal || r.direction != "v" || abs(r.angle) >= 1f ||
                !hasHangul(text) || box.width < 8 || box.bottom - box.top < 8
            ) {
                null
            } else {
                ReflowColumn(index, box, text)
            }
        }
        if (columns.isEmpty()) return emptyList()
        val obstacles = regions.mapIndexed { i, r -> i to bounds(r, !r.preserveOriginal) }.toMap()
        val pixels = IntArray(maxOf(page.width, page.height))
        fun plain(count: Int) = (0 until count).all { isReflowClearWhite(pixels[it]) }
        return planBubbleReflow(columns, obstacles, page.width, page.height) { box ->
            if (box.width == 1) {
                val h = box.bottom - box.top
                page.getPixels(pixels, 0, 1, box.left, box.top, 1, h)
                plain(h)
            } else {
                (box.top until box.bottom).all { y ->
                    page.getPixels(pixels, 0, box.width, box.left, y, box.width, 1)
                    plain(box.width)
                }
            }
        }
    }

    private fun planBubbleReflow(
        columns: List<ReflowColumn>,
        obstacles: Map<Int, PixelBounds>,
        width: Int,
        height: Int,
        clear: (PixelBounds) -> Boolean,
    ): List<ReflowArea> {
        fun intersects(a: PixelBounds, b: PixelBounds) =
            a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom
        fun union(a: PixelBounds, b: PixelBounds) =
            PixelBounds(min(a.left, b.left), min(a.top, b.top), max(a.right, b.right), max(a.bottom, b.bottom))
        fun blocked(box: PixelBounds, members: Set<Int>) =
            obstacles.any { (idx, o) -> idx !in members && intersects(box, o) }
        fun within(box: PixelBounds) =
            box.left >= 0 && box.top >= 0 && box.right <= width && box.bottom <= height
        fun adjacent(a: PixelBounds, b: PixelBounds): Boolean {
            val overlap = min(a.bottom, b.bottom) - max(a.top, b.top)
            val gap = max(a.left, b.left) - min(a.right, b.right)
            return overlap >= min(a.bottom - a.top, b.bottom - b.top) * 0.65f &&
                gap >= 0 && gap <= max(a.width, b.width) * 1.5f &&
                max(a.width, b.width) <= min(a.width, b.width) * 1.6f
        }
        val plans = ArrayList<ReflowArea>()
        val consumed = HashSet<Int>()
        for (seed in columns.sortedByDescending { it.bounds.right }) {
            if (seed.index in consumed || !within(seed.bounds)) continue
            val group = arrayListOf(seed)
            var box = seed.bounds
            while (group.size < 8) {
                val next = columns.filter { it.index !in consumed && it !in group }
                    .sortedBy { abs(it.bounds.left - box.left) }
                    .firstOrNull { candidate ->
                        val joined = union(box, candidate.bounds)
                        val members = group.map { it.index }.toSet() + candidate.index
                        group.any { adjacent(it.bounds, candidate.bounds) } && within(joined) &&
                            !blocked(joined, members) && clear(joined)
                    } ?: break
                group.add(next)
                box = union(box, next.bounds)
            }
            val members = group.map { it.index }.toSet()
            if (blocked(box, members) || !clear(box)) continue
            val limit = group.maxOf { it.bounds.width } * 4
            val inset = (group.maxOf { it.bounds.width } / 8).coerceIn(8, 16)
            val sourceHeight = box.bottom - box.top
            val candidates = listOf(0, sourceHeight / 8, sourceHeight / 4).distinct().mapNotNull { trim ->
                val band = PixelBounds(box.left, box.top + trim, box.right, box.bottom - trim)
                var left = band.left
                var right = band.right
                var leftWall = false
                var rightWall = false
                while (left > 0 && band.left - left < limit) {
                    val strip = PixelBounds(left - 1, band.top, left, band.bottom)
                    if (blocked(strip, members)) break
                    if (!clear(strip)) {
                        leftWall = true
                        break
                    }
                    left--
                }
                while (right < width && right - band.right < limit) {
                    val strip = PixelBounds(right, band.top, right + 1, band.bottom)
                    if (blocked(strip, members)) break
                    if (!clear(strip)) {
                        rightWall = true
                        break
                    }
                    right++
                }
                if (!leftWall || !rightWall) return@mapNotNull null
                val area = PixelBounds(left + inset, band.top + inset, right - inset, band.bottom - inset)
                if (area.width < group.maxOf { it.bounds.width } * 1.5f || area.bottom <= area.top ||
                    blocked(area, members) || plans.any { intersects(it.bounds, area) } || !clear(area)
                ) {
                    null
                } else {
                    area
                }
            }
            val area = candidates.maxWithOrNull(
                compareBy<PixelBounds> { it.width }.thenBy { it.bottom - it.top },
            ) ?: continue
            plans.add(
                ReflowArea(
                    members,
                    area,
                    group.sortedByDescending { it.bounds.right }.joinToString(" ") { it.text },
                ),
            )
            consumed.addAll(members)
        }
        return plans
    }

    private fun textColors(page: Bitmap, r: TextRegion, cfg: RenderConfig): Pair<Int, Int> {
        if (cfg.colorMode == "mono" || r.onArt) return Color.BLACK to Color.WHITE
        val w = page.width
        val h = page.height
        val x0 = r.x0.toInt().coerceIn(0, w - 1)
        val y0 = r.y0.toInt().coerceIn(0, h - 1)
        val x1 = r.x1.toInt().coerceIn(x0 + 1, w)
        val y1 = r.y1.toInt().coerceIn(y0 + 1, h)
        val bw = x1 - x0
        val bh = y1 - y0
        val px = IntArray(bw * bh)
        page.getPixels(px, 0, bw, x0, y0, bw, bh)
        var sum = 0.0
        for (p in px) {
            sum += 0.299 * ((p shr 16) and 0xFF) + 0.587 * ((p shr 8) and 0xFF) + 0.114 * (p and 0xFF)
        }
        val lum = (sum / px.size).toFloat()
        return if (lum < cfg.bgDark) Color.WHITE to Color.BLACK else Color.BLACK to Color.WHITE
    }

    private fun textInkPath(text: String, x: Float, baseline: Float, paint: Paint): Path {
        val glyphs = Path()
        paint.getTextPath(text, 0, text.length, x, baseline, glyphs)
        val ink = Path()
        if (!glyphs.isEmpty) paint.getFillPath(glyphs, ink)
        val runBounds = Rect()
        paint.getTextBounds(text, 0, text.length, runBounds)
        if (!runBounds.isEmpty) {
            val fallback = RectF(runBounds).apply {
                offset(x, baseline)
                if (paint.style != Paint.Style.FILL) inset(-paint.strokeWidth / 2f, -paint.strokeWidth / 2f)
            }
            ink.addRect(fallback, Path.Direction.CW)
        }
        return ink
    }

    private fun transformedInk(canvas: Canvas, text: String, x: Float, baseline: Float, paint: Paint): GlyphInk? {
        val ink = textInkPath(text, x, baseline, paint)
        if (ink.isEmpty) return null
        @Suppress("DEPRECATION")
        ink.transform(canvas.matrix)
        return GlyphInk(ink, RectF().also { ink.computeBounds(it, true) })
    }

    private fun textFitsInsidePage(
        canvas: Canvas,
        text: String,
        x: Float,
        baseline: Float,
        paint: Paint,
        allowed: RectF?,
        forbidden: List<RectF>,
    ): Boolean {
        val ink = transformedInk(canvas, text, x, baseline, paint) ?: return true
        val b = ink.bounds
        return b.left >= 0f && b.top >= 0f && b.right <= canvas.width && b.bottom <= canvas.height &&
            (allowed == null || allowed.contains(b)) && forbidden.none { RectF.intersects(it, b) }
    }

    private fun drawTextInsidePage(
        canvas: Canvas,
        text: String,
        x: Float,
        baseline: Float,
        paint: Paint,
        allowed: RectF?,
        forbidden: List<RectF>,
    ) {
        val ink = transformedInk(canvas, text, x, baseline, paint)
        if (ink != null) {
            val b = ink.bounds
            check(b.left >= 0f && b.top >= 0f && b.right <= canvas.width && b.bottom <= canvas.height)
            check(allowed == null || allowed.contains(b))
            check(forbidden.none { RectF.intersects(it, b) })
        }
        canvas.drawText(text, x, baseline, paint)
    }

    private fun horizontalLineHeight(paint: Paint): Float = paint.fontMetrics.let {
        maxOf(paint.textSize * 1.18f, it.descent - it.ascent + it.leading)
    }

    private fun centeredPageWidth(canvas: Canvas, cx: Float, cy: Float): Float {
        @Suppress("DEPRECATION")
        val transform = canvas.matrix
        val center = floatArrayOf(cx, cy)
        val axis = floatArrayOf(1f, 0f)
        transform.mapPoints(center)
        transform.mapVectors(axis)
        if (center[0] < 0f || center[0] > canvas.width || center[1] < 0f || center[1] > canvas.height) return 0f
        val halfX = if (abs(axis[0]) > 0.000001f) {
            minOf(center[0], canvas.width - center[0]) / abs(axis[0])
        } else {
            Float.POSITIVE_INFINITY
        }
        val halfY = if (abs(axis[1]) > 0.000001f) {
            minOf(center[1], canvas.height - center[1]) / abs(axis[1])
        } else {
            Float.POSITIVE_INFINITY
        }
        return 2f * minOf(halfX, halfY)
    }

    private fun fittingFontSize(minSize: Int, maxSize: Int, scale: Float, fits: (Int) -> Boolean): Int {
        for (candidate in maxSize downTo minSize) {
            if (!fits(candidate)) continue
            val scaled = (candidate * scale).roundToInt().coerceIn(minSize, maxSize)
            if (fits(scaled)) return scaled
        }
        error("Translation does not fit")
    }

    private fun drawHorizontal(
        canvas: Canvas,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        text: String,
        fill: Paint,
        stroke: Paint,
        cfg: RenderConfig,
        onArt: Boolean,
        allowed: RectF?,
        forbidden: List<RectF>,
        sourceVertical: Boolean = false,
    ) {
        val bw = (x1 - x0) * cfg.expandW
        val effectiveExpandH = if (
            sourceVertical && allowed == null && cfg.fontSizeMin < cfg.fontSizeMax &&
            (y1 - y0) > (x1 - x0) * 1.2f
        ) {
            minOf(cfg.expandH, 1.08f)
        } else {
            cfg.expandH
        }
        val rowRoom = (y1 - y0) * effectiveExpandH
        var wrapRoom = bw
        var pageWrap = false
        fun configureSize(size: Int) {
            fill.textSize = size.toFloat()
            stroke.textSize = size.toFloat()
            stroke.strokeWidth = maxOf(2f, size * (if (onArt) cfg.artStrokeRatio else STROKE_RATIO))
        }
        fun wrapWidth(size: Int): Float {
            val room = wrapRoom - if ((allowed != null || pageWrap) && cfg.fontBorder) stroke.strokeWidth else 0f
            return room - minOf(cfg.rowTrim.coerceAtLeast(0) * size.toFloat(), room * 0.25f)
        }
        fun fitsInk(lines: List<String>, includePage: Boolean): Boolean {
            if (allowed == null && !includePage) return true
            val lh = horizontalLineHeight(fill)
            val fm = fill.fontMetrics
            var baseline = (y0 + y1) / 2f - lines.size * lh / 2f + (lh - fm.descent - fm.ascent) / 2f
            for (line in lines) {
                val tx = (x0 + x1) / 2f - fill.measureText(line) / 2f
                for (paint in if (cfg.fontBorder) listOf(fill, stroke) else listOf(fill)) {
                    if (includePage) {
                        if (!textFitsInsidePage(canvas, line, tx, baseline, paint, allowed, forbidden)) return false
                        continue
                    }
                    val ink = textInkPath(line, tx, baseline, paint)
                    if (!ink.isEmpty) {
                        val b = RectF()
                        ink.computeBounds(b, true)
                        if (allowed != null && !allowed.contains(b)) return false
                    }
                }
                baseline += lh
            }
            return true
        }
        fun fitsLayout(s: Int, includePage: Boolean): Boolean {
            configureSize(s)
            val width = wrapWidth(s)
            if (!width.isFinite() || width <= 0f) return false
            val ls = wrapMeasured(text, width, fill::measureText).lines
            val maxW = ls.maxOfOrNull { fill.measureText(it) } ?: 0f
            return ls.size * horizontalLineHeight(fill) <= rowRoom && maxW <= wrapRoom && fitsInk(ls, includePage)
        }
        val preferred = fittingFontSize(cfg.fontSizeMin, min(rowRoom.toInt(), cfg.fontSizeMax), cfg.fontScale) {
            fitsLayout(it, includePage = false)
        }
        var fitted = (preferred downTo cfg.fontSizeMin).firstOrNull { fitsLayout(it, includePage = true) }
        if (fitted == null && cfg.fontSizeMin < cfg.fontSizeMax) {
            val pageRoom = centeredPageWidth(canvas, (x0 + x1) / 2f, (y0 + y1) / 2f)
            if (pageRoom > 0f && pageRoom < bw) {
                wrapRoom = pageRoom
                pageWrap = true
                fitted = (preferred downTo cfg.fontSizeMin).firstOrNull { fitsLayout(it, includePage = true) }
                if (fitted == null) {
                    wrapRoom = bw
                    pageWrap = false
                }
            }
        }
        if (fitted != null && !pageWrap && cfg.fontSizeMin < cfg.fontSizeMax && hasHangul(text)) {
            configureSize(fitted)
            val baseWrap = wrapMeasured(text, wrapWidth(fitted), fill::measureText)
            if (baseWrap.midWordSplits > 0) {
                val floorSize = maxOf(cfg.fontSizeMin, (fitted * 0.60f).roundToInt())
                val zeroSplitFloor = maxOf(cfg.fontSizeMin, 14)
                val partialSplitFloor = maxOf(cfg.fontSizeMin, 16)
                var bestSize = fitted
                var bestSplits = baseWrap.midWordSplits
                for (candidate in fitted - 1 downTo floorSize) {
                    if (!fitsLayout(candidate, includePage = true)) continue
                    val wrap = wrapMeasured(text, wrapWidth(candidate), fill::measureText)
                    if (wrap.midWordSplits == 0 && candidate >= zeroSplitFloor) {
                        bestSize = candidate
                        break
                    }
                    if (wrap.midWordSplits < bestSplits && candidate >= partialSplitFloor) {
                        bestSize = candidate
                        bestSplits = wrap.midWordSplits
                    }
                }
                fitted = bestSize
            }
        }
        val size = fitted ?: preferred
        configureSize(size)
        val lines = wrapMeasured(text, wrapWidth(size), fill::measureText).lines
        val lh = horizontalLineHeight(fill)
        val fm = fill.fontMetrics
        val tcx = (x0 + x1) / 2f
        var baseline = (y0 + y1) / 2f - lines.size * lh / 2f + (lh - fm.descent - fm.ascent) / 2f
        for (ln in lines) {
            val tx = tcx - fill.measureText(ln) / 2f
            if (cfg.fontBorder) drawTextInsidePage(canvas, ln, tx, baseline, stroke, allowed, forbidden)
            drawTextInsidePage(canvas, ln, tx, baseline, fill, allowed, forbidden)
            baseline += lh
        }
    }

    private fun drawVertical(
        canvas: Canvas,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        text: String,
        fill: Paint,
        stroke: Paint,
        cfg: RenderConfig,
        onArt: Boolean,
        forbidden: List<RectF>,
    ) {
        val paragraphs = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
            .map { toVerticalCells(it, cfg.tateChuYoko) }
        fun columnsAt(cpc: Int) = paragraphs.flatMap {
            if (it.isEmpty()) listOf(emptyList()) else splitColumnsV(it, cpc)
        }
        val bw = (x1 - x0) * cfg.expandW
        val colRoom = (y1 - y0) * cfg.expandH
        fun fitsLayout(s: Int): Boolean {
            val lh = s * 1.05f
            val cw = s * 1.1f
            val cpc = maxOf(1, (colRoom / lh).toInt() - cfg.colTrim)
            val cols = columnsAt(cpc)
            return cols.size * cw <= bw && cols.maxOf { it.size } * lh <= colRoom
        }
        fun configureSize(size: Int) {
            fill.textSize = size.toFloat()
            stroke.textSize = size.toFloat()
            stroke.strokeWidth = maxOf(2f, size * (if (onArt) cfg.artStrokeRatio else STROKE_RATIO))
        }
        fun visitCells(size: Int, draw: Boolean): Boolean {
            val lh = size * 1.05f
            val cw = size * 1.1f
            val cpc = maxOf(1, (colRoom / lh).toInt() - cfg.colTrim)
            val columns = columnsAt(cpc)
            val cols = columns.size
            val rightCx = (x0 + x1) / 2f + cols * cw / 2f - cw / 2f
            val startCy = (y0 + y1) / 2f - columns.maxOf { it.size } * lh / 2f
            for (col in 0 until cols) {
                val cx = rightCx - col * cw
                var cy = startCy
                for (cell in columns[col]) {
                    val fits = if (cell.length in 2..MAX_TCY && cell.all(::isTcyChar)) {
                        drawTcy(canvas, cell, cx, cy + lh / 2f, cw, fill, stroke, cfg.fontBorder, forbidden, draw)
                    } else {
                        drawCharV(canvas, cell, cx, cy + lh / 2f, fill, stroke, cfg.fontBorder, forbidden, draw)
                    }
                    if (!fits) return false
                    cy += lh
                }
            }
            return true
        }
        val preferred = fittingFontSize(
            cfg.fontSizeMin,
            min(colRoom.toInt(), cfg.fontSizeMax),
            cfg.fontScale,
            ::fitsLayout,
        )
        val size = (preferred downTo cfg.fontSizeMin).firstOrNull { candidate ->
            configureSize(candidate)
            fitsLayout(candidate) && visitCells(candidate, draw = false)
        } ?: preferred
        configureSize(size)
        visitCells(size, draw = true)
    }

    private fun isTcyChar(c: Char) = c in '0'..'9' || c in 'A'..'Z' || c in 'a'..'z' || c == '!' || c == '?'

    private fun toVerticalCells(chars: String, enabled: Boolean): List<String> {
        val graphemes = textClusters(chars)
        if (!enabled) return graphemes
        val cells = ArrayList<String>()
        var i = 0
        while (i < graphemes.size) {
            if (graphemes[i].length == 1 && isTcyChar(graphemes[i][0])) {
                var j = i + 1
                while (j < graphemes.size && graphemes[j].length == 1 && isTcyChar(graphemes[j][0])) j++
                if (j - i in 2..MAX_TCY) {
                    cells.add(graphemes.subList(i, j).joinToString(""))
                } else {
                    cells.addAll(graphemes.subList(i, j))
                }
                i = j
            } else {
                cells.add(graphemes[i])
                i++
            }
        }
        return cells
    }

    private fun splitColumnsV(cells: List<String>, cpc: Int): List<List<String>> {
        val cols = ArrayList<List<String>>()
        var i = 0
        var next = 0
        val n = cells.size
        while (i < n) {
            var end = minOf(i + cpc, n)
            if (end < n) {
                var previous = end - 1
                while (previous >= i && cells[previous].isBlank()) previous--
                if (previous >= i && cells[previous].firstOrNull()?.let { it in NO_END } == true) {
                    do {
                        end = previous
                        previous--
                        while (previous >= i && cells[previous].isBlank()) previous--
                    } while (previous >= i && cells[previous].firstOrNull()?.let { it in NO_END } == true)
                    if (previous < i) {
                        end = minOf(i + cpc, n)
                        while (end < n &&
                            (cells[end - 1].isBlank() || cells[end - 1].firstOrNull()?.let { it in NO_END } == true)
                        ) {
                            end++
                        }
                    }
                }
            }
            next = maxOf(next, end)
            while (next < n && cells[next].isBlank()) next++
            while (next < n && cells[next].firstOrNull()?.let { it in NO_START } == true) {
                end = next + 1
                next = end
                while (next < n && cells[next].isBlank()) next++
            }
            cols.add(cells.subList(i, end).toList())
            i = end
        }
        return cols
    }

    private fun drawTcy(
        canvas: Canvas,
        group: String,
        cx: Float,
        cyc: Float,
        cellW: Float,
        fill: Paint,
        stroke: Paint,
        border: Boolean,
        forbidden: List<RectF>,
        draw: Boolean,
    ): Boolean {
        val w = fill.measureText(group)
        val fm = fill.fontMetrics
        val baseline = cyc - (fm.ascent + fm.descent) / 2f
        val target = cellW * 0.92f
        val scaleX = if (w > target) target / w else 1f
        canvas.save()
        try {
            if (scaleX != 1f) canvas.scale(scaleX, 1f, cx, baseline)
            val tx = cx - w / 2f
            if (!draw) {
                return (!border || textFitsInsidePage(canvas, group, tx, baseline, stroke, null, forbidden)) &&
                    textFitsInsidePage(canvas, group, tx, baseline, fill, null, forbidden)
            }
            if (border) drawTextInsidePage(canvas, group, tx, baseline, stroke, null, forbidden)
            drawTextInsidePage(canvas, group, tx, baseline, fill, null, forbidden)
            return true
        } finally {
            canvas.restore()
        }
    }

    private fun drawCharV(
        canvas: Canvas,
        s: String,
        cx: Float,
        cyc: Float,
        fill: Paint,
        stroke: Paint,
        border: Boolean,
        forbidden: List<RectF>,
        draw: Boolean,
    ): Boolean {
        val w = fill.measureText(s)
        val fm = fill.fontMetrics
        val baseline = cyc - (fm.ascent + fm.descent) / 2f
        val rotate = s.length == 1 && s[0] in ROTATE_CHARS
        if (rotate) {
            canvas.save()
            canvas.rotate(90f, cx, cyc)
        }
        try {
            if (!draw) {
                return (!border || textFitsInsidePage(canvas, s, cx - w / 2f, baseline, stroke, null, forbidden)) &&
                    textFitsInsidePage(canvas, s, cx - w / 2f, baseline, fill, null, forbidden)
            }
            if (border) drawTextInsidePage(canvas, s, cx - w / 2f, baseline, stroke, null, forbidden)
            drawTextInsidePage(canvas, s, cx - w / 2f, baseline, fill, null, forbidden)
            return true
        } finally {
            if (rotate) canvas.restore()
        }
    }

    fun textClusters(text: String): List<String> {
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(text) }
        val result = ArrayList<String>()
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            val cluster = text.substring(start, end)
            val cp = cluster.codePointAt(0)
            val type = Character.getType(cp)
            val extension = type == Character.NON_SPACING_MARK.toInt() ||
                type == Character.COMBINING_SPACING_MARK.toInt() ||
                type == Character.ENCLOSING_MARK.toInt() ||
                cp == 0x200D || cp in 0xFE00..0xFE0F || cp in 0xE0100..0xE01EF || cp in 0x1F3FB..0x1F3FF
            val previous = result.lastOrNull()
            val flagPair = cp in 0x1F1E6..0x1F1FF && previous != null &&
                previous.codePointCount(0, previous.length) == 1 && previous.codePointAt(0) in 0x1F1E6..0x1F1FF
            if (previous != null && (extension || previous.endsWith('\u200D') || flagPair)) {
                result[result.lastIndex] = previous + cluster
            } else {
                result.add(cluster)
            }
            start = end
            end = iterator.next()
        }
        return result
    }

    private fun hasHangul(text: String): Boolean = text.any {
        it.code in 0xAC00..0xD7A3 || it.code in 0x1100..0x11FF || it.code in 0x3130..0x318F ||
            it.code in 0xA960..0xA97F || it.code in 0xD7B0..0xD7FF
    }

    private fun wrapMeasured(text: String, maxWidth: Float, measure: (String) -> Float): Wrapped {
        val lines = ArrayList<String>()
        var splits = 0
        for (p in text.replace("\r\n", "\n").replace('\r', '\n').split('\n')) {
            splits += wrapParagraph(textClusters(p), maxWidth, measure, lines)
        }
        return Wrapped(lines, splits)
    }

    private fun wrapParagraph(
        cells: List<String>,
        maxWidth: Float,
        measure: (String) -> Float,
        lines: MutableList<String>,
    ): Int {
        val tailEnd = cells.indexOfLast { !it.isBlank() } + 1
        if (tailEnd == 0) {
            lines.add("")
            return 0
        }
        val hangul = IntArray(cells.size + 1)
        var finalWordStart = 0
        for (i in tailEnd - 1 downTo 0) {
            val isH = hasHangul(cells[i])
            hangul[i] = hangul[i + 1] + if (isH) 1 else 0
            if (finalWordStart == 0 && !isH && !cells[i].all { it in NO_LINE_START }) finalWordStart = i + 1
        }
        fun line(from: Int, to: Int) = cells.subList(from, to).joinToString("").trimEnd()
        fun legal(at: Int): Boolean {
            var left = at - 1
            var right = at
            while (left >= 0 && cells[left].isBlank()) left--
            while (right < cells.size && cells[right].isBlank()) right++
            val before = cells.getOrNull(left)?.lastOrNull()
            val after = cells.getOrNull(right)?.firstOrNull()
            return (before == null || before !in NO_LINE_END) && (after == null || after !in NO_LINE_START)
        }
        val greedy = ArrayList<String>()
        var splits = 0
        var start = 0
        while (start < cells.size) {
            while (start < cells.size && cells[start].isBlank()) start++
            if (start == cells.size) break
            var end = start
            while (end < cells.size && measure(line(start, end + 1)) <= maxWidth) end++
            if (end == cells.size) {
                greedy.add(line(start, end))
                break
            }
            val wb = (start + 1..end).lastOrNull { cells.getOrNull(it)?.isBlank() == true && legal(it) }
            val boundary = wb ?: (end downTo start + 1).firstOrNull(::legal)
            if (boundary != null) {
                end = boundary
            } else {
                end = maxOf(start + 1, end)
                while (end < cells.size && !legal(end)) end++
            }
            if (wb == null) {
                splits++
                if (start >= finalWordStart && hangul[end] == 1) {
                    val bal = (start + 1 until end).filter { sp ->
                        legal(sp) && hangul[start] - hangul[sp] >= 2 && hangul[sp] >= 2 &&
                            measure(line(start, sp)) <= maxWidth && measure(line(sp, tailEnd)) <= maxWidth
                    }.minByOrNull { sp -> abs(measure(line(start, sp)) - measure(line(sp, tailEnd))) }
                    if (bal != null) end = bal
                }
            }
            greedy.add(line(start, end))
            start = end
        }
        val balanced = if (hangul[0] > 0 && splits == 0 && greedy.size in 2..MAX_BALANCE_LINES) {
            balanceKorean(cells, tailEnd, hangul, maxWidth, greedy.size, measure, ::line, ::legal)
        } else {
            null
        }
        if (balanced != null) {
            lines.addAll(balanced)
            return 0
        }
        lines.addAll(greedy)
        return splits
    }

    private fun balanceKorean(
        cells: List<String>,
        tailEnd: Int,
        hangul: IntArray,
        maxWidth: Float,
        maxLines: Int,
        measure: (String) -> Float,
        line: (Int, Int) -> String,
        legal: (Int) -> Boolean,
    ): List<String>? {
        var first = 0
        while (first < tailEnd && cells[first].isBlank()) first++
        if (first >= tailEnd) return null
        val spanStarts = IntArray(MAX_BALANCE_SPANS)
        val spanEnds = IntArray(MAX_BALANCE_SPANS)
        var spanCount = 0
        var cur = first
        var pos = first
        while (pos < tailEnd) {
            if (cells[pos].isBlank()) {
                val blankStart = pos
                while (pos < tailEnd && cells[pos].isBlank()) pos++
                if (legal(blankStart)) {
                    if (spanCount >= MAX_BALANCE_SPANS) return null
                    spanStarts[spanCount] = cur
                    spanEnds[spanCount] = blankStart
                    spanCount++
                    cur = pos
                }
            } else {
                pos++
            }
        }
        if (spanCount >= MAX_BALANCE_SPANS) return null
        spanStarts[spanCount] = cur
        spanEnds[spanCount] = tailEnd
        spanCount++
        if (spanCount <= maxLines) return null
        val widths = FloatArray(spanCount * spanCount) { -1f }
        val maxEnd = IntArray(spanCount) { -1 }
        var sumSingle = 0f
        for (i in 0 until spanCount) {
            for (j in i until spanCount) {
                val w = measure(line(spanStarts[i], spanEnds[j]))
                if (!w.isFinite() || w < 0f || w > maxWidth) break
                widths[i * spanCount + j] = w
                maxEnd[i] = j
            }
            val sw = widths[i * spanCount + i]
            if (sw < 0f) return null
            sumSingle += sw
        }
        val totalW = measure(line(spanStarts[0], spanEnds[spanCount - 1]))
        val avgGap = if (totalW.isFinite()) ((totalW - sumSingle) / (spanCount - 1)).coerceAtLeast(0f) else 0f
        val expSum = if (totalW.isFinite()) (totalW - (maxLines - 1) * avgGap).coerceAtLeast(0f) else sumSingle
        val targetW = (expSum / maxLines).coerceIn(0f, maxWidth)
        fun cost(i: Int, j: Int, isLast: Boolean): Float {
            val w = widths[i * spanCount + j]
            val diff = (w - targetW) / maxWidth
            var c = diff * diff
            if (isLast) {
                val lh = hangul[spanStarts[i]] - hangul[spanEnds[j]]
                val singleShort = i == j && (lh == 1 || (targetW > 0f && w < targetW * 0.45f))
                val severelyShort = targetW > 0f && w < targetW * 0.35f
                if (singleShort || severelyShort) c += WIDOW_PENALTY
            } else {
                c += TOP_HEAVY_TIE_BREAK * ((maxWidth - w) / maxWidth)
            }
            return c
        }
        val dp = Array(maxLines) { FloatArray(spanCount) { Float.POSITIVE_INFINITY } }
        val nextBreak = Array(maxLines) { IntArray(spanCount) { -1 } }
        for (i in 0 until spanCount) {
            if (widths[i * spanCount + (spanCount - 1)] >= 0f) {
                dp[0][i] = cost(i, spanCount - 1, isLast = true)
                nextBreak[0][i] = spanCount
            }
        }
        for (l in 1 until maxLines) {
            val maxStart = spanCount - l - 1
            for (i in 0..maxStart) {
                val limitJ = minOf(maxEnd[i], spanCount - l - 1)
                var bestC = Float.POSITIVE_INFINITY
                var bestN = -1
                for (j in i..limitJ) {
                    val rem = dp[l - 1][j + 1]
                    if (!rem.isFinite()) continue
                    val tot = cost(i, j, isLast = false) + rem
                    if (tot < bestC) {
                        bestC = tot
                        bestN = j + 1
                    }
                }
                dp[l][i] = bestC
                nextBreak[l][i] = bestN
            }
        }
        val bestL = (0 until maxLines).firstOrNull { dp[it][0].isFinite() } ?: return null
        val out = ArrayList<String>(bestL + 1)
        var idx = 0
        for (rem in bestL downTo 0) {
            val nxt = nextBreak[rem][idx]
            if (nxt !in (idx + 1)..spanCount) return null
            out.add(line(spanStarts[idx], spanEnds[nxt - 1]))
            idx = nxt
        }
        return if (idx == spanCount) out else null
    }
}
