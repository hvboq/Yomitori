package mihon.translation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.TextLine
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** Independent drawing instructions and alpha oracles; these are not inferred OCR expectations. */
internal object ReaderOcrRowSplitFixtures {
    data class Spec(
        val id: String,
        val positive: Boolean,
        val family: String,
        val size: Float,
        val badgeLeft: Boolean,
        val words: List<String>,
        val alteration: String = "none",
    ) {
        fun json() = JSONObject().put("id", id).put("positive", positive)
            .put("requestedFontFamily", family).put("requestedTextSize", size.toDouble())
            .put("badgeLeft", badgeLeft).put("expectedSlots", JSONArray(words))
            .put("alteration", alteration)
    }

    class Slot(val id: Int, val expected: String?, val alphaPixels: BooleanArray, val clippedAlphaPixels: Int) {
        fun clear() = alphaPixels.fill(false)
    }

    class Drawing(val spec: Spec, val page: Bitmap, val slots: List<Slot>, val metadata: JSONObject) : AutoCloseable {
        var closed = false
            private set

        fun freshParent() = TextLine(
            listOf(
                Pt(0f, 0f),
                Pt((page.width - 1).toFloat(), 0f),
                Pt((page.width - 1).toFloat(), (page.height - 1).toFloat()),
                Pt(0f, (page.height - 1).toFloat()),
            ),
            0.875f,
        )

        override fun close() {
            if (!closed) {
                slots.forEach(Slot::clear)
                page.recycle()
                closed = true
            }
        }
    }

    data class Coverage(
        val glyphAlphaPixels: Int,
        val clippedAlphaPixels: Int,
        val missingPixels: Int,
        val duplicatedPixels: Int,
        val wrongGroupPixels: Int,
        val foreignGlyphPixelsInsideCells: Int,
    ) {
        val exact get() = glyphAlphaPixels > 0 && clippedAlphaPixels == 0 && missingPixels == 0 &&
            duplicatedPixels == 0 && wrongGroupPixels == 0 && foreignGlyphPixelsInsideCells == 0

        fun json() = JSONObject().put("oracle", "Independent drawText alpha>0 masks on the generated strip grid")
            .put("glyphAlphaPixels", glyphAlphaPixels).put("clippedAlphaPixels", clippedAlphaPixels)
            .put("missingPixels", missingPixels).put("duplicatedPixels", duplicatedPixels)
            .put("wrongGroupPixels", wrongGroupPixels)
            .put("foreignGlyphPixelsInsideCells", foreignGlyphPixelsInsideCells)
            .put("exact", exact).put("thresholdCoreIsNotTheOracle", true)
    }

    fun specifications(): List<Spec> {
        val phrases = listOf(
            listOf("はばぱ、すず。", "これはばらです。", "7"),
            listOf("ことば。", "「はばぱ。」", "12"),
        )
        val values = ArrayList<Spec>()
        for ((set, words) in phrases.withIndex()) {
            for (family in listOf("sans-serif", "serif")) {
                for (size in listOf(20f, 24f)) {
                    for (left in listOf(false, true)) {
                        values += Spec("positive-${values.size}", true, family, size, left, words)
                    }
                }
            }
            check(values.size == (set + 1) * 8)
        }
        for (kind in listOf(
            "single-row",
            "vertical",
            "bridge",
            "clipped-row",
            "clipped-number",
            "boundary-ink",
            "large-graphic",
            "neighbor-next",
        )) {
            values += Spec("negative-$kind", false, "sans-serif", 24f, true, phrases[0], kind)
        }
        check(values.size == 24 && values.count { it.positive } == 16)
        check(values.map { it.id }.distinct().size == 24)
        return values
    }

    fun open(spec: Spec, density: Int): Drawing {
        val logicalWidth = 640
        val logicalHeight = 104
        val coordinateScale = 0.5f
        val width = 320
        val height = 52
        val oracleMargin = 192
        val fullWidth = width + 2 * oracleMargin
        val fullHeight = height + 2 * oracleMargin
        val face = Typeface.create(spec.family, Typeface.NORMAL)
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = spec.size
            typeface = face
        }
        val badgePaint = Paint(textPaint).apply { textSize = if (spec.size == 20f) 58f else 66f }
        val extraPaint = Paint(textPaint).apply { textSize = 18f }
        for (word in spec.words + "NEXT") {
            check(word.codePoints().allMatch { textPaint.hasGlyph(String(Character.toChars(it))) }) {
                "INDEPENDENT_ROW_SPLIT_GLYPHS_REQUIRED"
            }
        }
        val bodyX = if (spec.badgeLeft) 184f else 28f
        val badgeX = if (spec.badgeLeft) 28f else 520f
        val firstBaseline = 38f
        val secondBaseline = 80f
        val badgeBaseline = 78f
        val page = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            this.density = density
            setHasAlpha(false)
        }
        val slots = ArrayList<Slot>()
        val fullPixels = IntArray(fullWidth * fullHeight)
        var transferred = false
        try {
            val pageCanvas = Canvas(page).apply {
                drawColor(Color.BLACK)
                scale(coordinateScale, coordinateScale)
            }
            fun drawSlot(id: Int, expected: String?, action: (Canvas) -> Unit) {
                val mask = Bitmap.createBitmap(fullWidth, fullHeight, Bitmap.Config.ARGB_8888).apply {
                    this.density = density
                }
                try {
                    action(pageCanvas)
                    val maskCanvas = Canvas(mask)
                    maskCanvas.translate(oracleMargin.toFloat(), oracleMargin.toFloat())
                    maskCanvas.scale(coordinateScale, coordinateScale)
                    action(maskCanvas)
                    mask.getPixels(fullPixels, 0, fullWidth, 0, 0, fullWidth, fullHeight)
                    check(
                        (0 until fullWidth).all { x ->
                            val topAlpha = fullPixels[x] ushr 24
                            val bottomAlpha = fullPixels[(fullHeight - 1) * fullWidth + x] ushr 24
                            topAlpha == 0 && bottomAlpha == 0
                        },
                    ) { "UNCROPPED_ORACLE_HORIZONTAL_FRAME_MUST_BE_EMPTY" }
                    check(
                        (0 until fullHeight).all { y ->
                            val leftAlpha = fullPixels[y * fullWidth] ushr 24
                            val rightAlpha = fullPixels[y * fullWidth + fullWidth - 1] ushr 24
                            leftAlpha == 0 && rightAlpha == 0
                        },
                    ) { "UNCROPPED_ORACLE_VERTICAL_FRAME_MUST_BE_EMPTY" }
                    val alpha = BooleanArray(width * height)
                    var clipped = 0
                    for (y in 0 until fullHeight) {
                        for (x in 0 until fullWidth) {
                            if (fullPixels[y * fullWidth + x] ushr 24 == 0) continue
                            val sx = x - oracleMargin
                            val sy = y - oracleMargin
                            if (sx in 0 until width && sy in 0 until height) {
                                alpha[sy * width + sx] = true
                            } else {
                                clipped++
                            }
                        }
                    }
                    slots += Slot(id, expected, alpha, clipped)
                } finally {
                    fullPixels.fill(0)
                    mask.recycle()
                }
            }
            if (spec.alteration == "vertical") {
                drawSlot(0, spec.words[0]) { canvas ->
                    canvas.save()
                    canvas.rotate(90f, bodyX + 46f, 22f)
                    canvas.drawText(spec.words[0], bodyX + 46f, 22f, textPaint)
                    canvas.restore()
                }
            } else {
                val x = if (spec.alteration == "clipped-row") logicalWidth - 28f else bodyX
                drawSlot(0, spec.words[0]) { it.drawText(spec.words[0], x, firstBaseline, textPaint) }
            }
            if (spec.alteration != "single-row") {
                drawSlot(1, spec.words[1]) { it.drawText(spec.words[1], bodyX, secondBaseline, textPaint) }
            }
            if (spec.alteration == "large-graphic") {
                drawSlot(3, null) { canvas ->
                    val paint = Paint(badgePaint).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = 4f
                    }
                    canvas.drawCircle(badgeX + 30f, 50f, 26f, paint)
                    canvas.drawLine(badgeX + 8f, 24f, badgeX + 52f, 76f, paint)
                }
            } else {
                val x = if (spec.alteration == "clipped-number") -20f else badgeX
                drawSlot(2, spec.words[2]) { it.drawText(spec.words[2], x, badgeBaseline, badgePaint) }
            }
            when (spec.alteration) {
                "bridge" -> drawSlot(3, null) { canvas ->
                    val paint = Paint(textPaint).apply { strokeWidth = 3f }
                    canvas.drawLine(bodyX + 20f, 27f, bodyX + 20f, 73f, paint)
                }
                "boundary-ink" -> drawSlot(3, null) { canvas ->
                    val paint = Paint(textPaint).apply { strokeWidth = 3f }
                    canvas.drawLine(0f, 28f, bodyX + 24f, 28f, paint)
                }
                "neighbor-next" -> drawSlot(3, "NEXT") {
                    it.drawText("NEXT", bodyX + 290f, secondBaseline, extraPaint)
                }
            }
            val metadata = spec.json().put("rasterWidth", width).put("rasterHeight", height)
                .put("logicalDrawingWidth", logicalWidth).put("logicalDrawingHeight", logicalHeight)
                .put("coordinateScale", coordinateScale.toDouble())
                .put("effectiveTextPixelSize", (spec.size * coordinateScale).toDouble())
                .put("effectiveBadgePixelSize", (badgePaint.textSize * coordinateScale).toDouble())
                .put("rasterCoordinateScope", "Direct generated strip grid, before public OCR's own crop")
                .put("oracleRendering", "Independent transparent full canvas; source viewport uses integer translation")
                .put("uncroppedOracleMargin", oracleMargin)
                .put("actualTypefaceStyle", face.style).put("actualTypefaceBold", face.isBold)
                .put("fontFallbackIdentityProven", false).put("allRequestedGlyphsSupported", true)
                .put("oracleMaskBitmapsCreated", slots.size).put("oracleMaskBitmapsClosedBeforeReturn", slots.size)
                .put("rasterSha256", pixelHash(page)).put(
                    "oracleSlots",
                    JSONArray(
                        slots.map { slot ->
                            JSONObject().put("id", slot.id).put("expected", slot.expected ?: JSONObject.NULL)
                                .put("visibleAlphaPixels", slot.alphaPixels.count { it })
                                .put("clippedAlphaPixels", slot.clippedAlphaPixels)
                        },
                    ),
                )
            return Drawing(spec, page, slots, metadata).also { transferred = true }
        } finally {
            fullPixels.fill(0)
            if (!transferred) {
                slots.forEach(Slot::clear)
                page.recycle()
            }
        }
    }

    fun coverage(drawing: Drawing, plan: ReaderOcrRowSplitPlanner.Plan): Coverage {
        check(plan.width == drawing.page.width && plan.height == drawing.page.height)
        var count = 0
        var missing = 0
        var duplicates = 0
        var wrong = 0
        var foreign = 0
        for (slot in drawing.slots) {
            for (index in slot.alphaPixels.indices) {
                if (!slot.alphaPixels[index]) continue
                val x = index % plan.width
                val y = index / plan.width
                val owners = plan.groups.filter { it.cellBounds.contains(x, y) }
                if (slot.id > 2) {
                    if (owners.isNotEmpty()) foreign++
                    continue
                }
                count++
                if (owners.isEmpty()) missing++
                if (owners.size > 1) duplicates++
                if (owners.size == 1 && owners.single().id != slot.id) wrong++
            }
        }
        return Coverage(count, drawing.slots.sumOf { it.clippedAlphaPixels }, missing, duplicates, wrong, foreign)
    }

    data class WordControls(val page: Bitmap, val lines: List<TextLine>, val expected: List<String>)

    fun openWordControls(density: Int): WordControls {
        val page = Bitmap.createBitmap(1000, 220, Bitmap.Config.ARGB_8888).apply {
            this.density = density
            setHasAlpha(false)
        }
        var transferred = false
        try {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 44f
            }
            val canvas = Canvas(page).apply { drawColor(Color.WHITE) }
            val expected = listOf("HELLO", "WORLD", "7", "NEXT")
            val positions = listOf(24f to 78f, 320f to 78f, 24f to 178f, 320f to 178f)
            val lines = expected.mapIndexed { index, text ->
                val (x, y) = positions[index]
                canvas.drawText(text, x, y, paint)
                val bounds = Rect().also { paint.getTextBounds(text, 0, text.length, it) }
                TextLine(
                    listOf(
                        Pt(x + bounds.left, y + bounds.top),
                        Pt(x + bounds.right, y + bounds.top),
                        Pt(x + bounds.right, y + bounds.bottom),
                        Pt(x + bounds.left, y + bounds.bottom),
                    ),
                    0.875f,
                )
            }
            return WordControls(page, lines, expected).also { transferred = true }
        } finally {
            if (!transferred) page.recycle()
        }
    }

    fun pixelHash(bitmap: Bitmap): String {
        val row = IntArray(bitmap.width)
        val bytes = ByteArray(bitmap.width * 4)
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            for (y in 0 until bitmap.height) {
                bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
                for (index in row.indices) {
                    for (byte in 0..3) {
                        bytes[index * 4 + byte] = (row[index] ushr (byte * 8)).toByte()
                    }
                }
                digest.update(bytes)
            }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        } finally {
            row.fill(0)
            bytes.fill(0)
        }
    }
}
