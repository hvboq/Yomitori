package mihon.translation

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import androidx.test.ext.junit.runners.AndroidJUnit4
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.RenderConfig
import li.joye.yakuyomi.engine.Renderer
import li.joye.yakuyomi.engine.RotRect
import li.joye.yakuyomi.engine.TextLine
import li.joye.yakuyomi.engine.TextOrientation
import li.joye.yakuyomi.engine.TextRegion
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RenderingBoundaryTest {
    private fun locatedRegion(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        text: String,
        angle: Float = 0f,
        boxWidth: Float = right - left,
        boxHeight: Float = bottom - top,
    ) = TextRegion(
        listOf(TextLine(listOf(Pt(left, top), Pt(right, top), Pt(right, bottom), Pt(left, bottom)), 1f)),
        "h",
        angle,
        (left + right) / 2f,
        (top + bottom) / 2f,
        boxWidth,
        boxHeight,
    ).apply { translatedText = text }

    private fun region(width: Float, text: String) = TextRegion(
        listOf(TextLine(listOf(Pt(20f, 20f), Pt(20f + width, 20f), Pt(20f + width, 100f), Pt(20f, 100f)), 1f)),
        "h",
    ).apply { translatedText = text }

    private fun Bitmap.pixels() = IntArray(width * height).also { getPixels(it, 0, width, 0, 0, width, height) }

    @Test
    fun pageEdgesRejectClippedHorizontalVerticalAndRotatedGlyphs() {
        val source = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val before = source.pixels()
        val horizontal = RenderConfig(
            orientation = TextOrientation.HORIZONTAL,
            fontSizeMin = 20,
            fontSizeMax = 20,
            fontScale = 1f,
            rowTrim = 0,
            fontBorder = false,
        )
        val cases = listOf(
            // Room must fit the full run even with the device's Korean fallback font metrics.
            // Expansion changes available layout room, not the center used for drawing.
            locatedRegion(0f, 0f, 80f, 80f, "가\n나\n다\n라\n마") to horizontal.copy(expandH = 3f),
            locatedRegion(0f, 80f, 8f, 160f, "한") to horizontal.copy(expandW = 4f),
            locatedRegion(50f, 240f, 150f, 256f, "가\n나") to horizontal.copy(expandH = 6f),
            locatedRegion(248f, 80f, 256f, 160f, "한") to horizontal.copy(
                orientation = TextOrientation.VERTICAL,
                colTrim = 0,
                expandW = 3f,
            ),
            locatedRegion(0f, 100f, 80f, 120f, "가\n나\n다\n라\n마", 90f, 20f, 80f) to horizontal.copy(expandH = 3f),
        )
        try {
            for ((index, pair) in cases.withIndex()) {
                val (region, config) = pair
                // A centered control must actually render with identical font, text, box size,
                // expansion and rotation. Thus the edge failure cannot be a font-fit rejection.
                val dx = 128f - region.cx
                val dy = 128f - region.cy
                val centered = locatedRegion(
                    region.x0 + dx,
                    region.y0 + dy,
                    region.x1 + dx,
                    region.y1 + dy,
                    region.translatedText,
                    region.angle,
                    region.boxW,
                    region.boxH,
                )
                val control = Renderer.render(source, listOf(centered), config)
                try {
                    assertFalse("Case $index must fit and draw at page center", source.sameAs(control))
                } finally {
                    control.recycle()
                }
                assertArrayEquals(before, source.pixels())
                val failure = assertThrows(IllegalStateException::class.java) {
                    Renderer.render(source, listOf(region), config).recycle()
                }
                assertTrue("Case $index: ${failure.message}", failure.message.orEmpty().contains("beyond the page"))
                assertArrayEquals(before, source.pixels())
            }
        } finally {
            source.recycle()
        }
    }

    @Test
    fun outlineCannotExtendBeyondPageWhenFillFits() {
        val source = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val region = locatedRegion(1f, 80f, 21f, 160f, "한").apply { onArt = true }
        val config = RenderConfig(
            orientation = TextOrientation.HORIZONTAL,
            fontSizeMin = 20,
            fontSizeMax = 20,
            fontScale = 1f,
            rowTrim = 0,
            artStrokeRatio = 1f,
        )
        try {
            // An expanded layout rectangle may cross the edge; fitting ink must remain accepted.
            Renderer.render(source, listOf(region), config.copy(fontBorder = false)).recycle()
            val failure = assertThrows(IllegalStateException::class.java) {
                Renderer.render(source, listOf(region), config)
            }
            assertTrue(failure.message.orEmpty(), failure.message.orEmpty().contains("beyond the page"))
        } finally {
            source.recycle()
        }
    }

    @Test
    fun mixedKoreanAndEmojiCannotClipOnlyTheBitmapGlyphAtPageEdges() {
        val source = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val before = source.pixels()
        val config = RenderConfig(
            orientation = TextOrientation.HORIZONTAL,
            fontSizeMin = 20,
            fontSizeMax = 20,
            fontScale = 1f,
            rowTrim = 0,
            expandW = 3f,
            fontBorder = false,
        )
        val regions = listOf(
            locatedRegion(0f, 80f, 20f, 160f, "😀가"),
            locatedRegion(236f, 80f, 256f, 160f, "가😀"),
        )
        try {
            for (region in regions) {
                val mixedText = region.translatedText
                region.translatedText = "가"
                Renderer.render(source, listOf(region), config).recycle()
                region.translatedText = mixedText
                val failure = assertThrows(IllegalStateException::class.java) {
                    Renderer.render(source, listOf(region), config)
                }
                assertTrue(failure.message.orEmpty(), failure.message.orEmpty().contains("beyond the page"))
                assertArrayEquals(before, source.pixels())
            }
        } finally {
            source.recycle()
        }
    }

    @Test
    fun oversizedHorizontalAndVerticalTranslationsFailWithoutChangingInput() {
        val source = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val before = source.pixels()
        try {
            for (orientation in listOf(TextOrientation.HORIZONTAL, TextOrientation.VERTICAL)) {
                assertThrows(IllegalStateException::class.java) {
                    Renderer.render(
                        source,
                        listOf(region(80f, "긴 번역문입니다. ".repeat(200))),
                        RenderConfig(orientation = orientation),
                    )
                }
                assertArrayEquals(before, source.pixels())
            }
        } finally {
            source.recycle()
        }
    }

    @Test
    fun tinyRegionFailsInsteadOfSilentlyDroppingTranslation() {
        val source = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val before = source.pixels()
        try {
            assertThrows(IllegalStateException::class.java) {
                Renderer.render(source, listOf(region(7f, "안녕")))
            }
            assertArrayEquals(before, source.pixels())
        } finally {
            source.recycle()
        }
    }

    @Test
    fun drawingOverProtectedLetteringFailsWithoutChangingInput() {
        val source = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val before = source.pixels()
        try {
            val protected = region(160f, "원문").apply { preserveOriginal = true }
            assertThrows(IllegalStateException::class.java) {
                Renderer.render(
                    source,
                    listOf(region(160f, "안녕하세요"), protected),
                    RenderConfig(orientation = TextOrientation.HORIZONTAL),
                )
            }
            assertArrayEquals(before, source.pixels())
        } finally {
            source.recycle()
        }
    }

    @Test
    fun automaticFontAvoidsProtectedOriginalWhenSmallerInkFits() {
        val source = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            // A neutral colored block stands for an original caption that must remain untouched.
            for (y in 104 until 152) {
                for (x in 80 until 100) setPixel(x, y, Color.BLUE)
            }
        }
        val before = source.pixels()
        val translated = locatedRegion(40f, 80f, 216f, 176f, "MMMM")
        val protected = locatedRegion(80f, 104f, 100f, 152f, "").apply { preserveOriginal = true }
        val config = RenderConfig(
            orientation = TextOrientation.HORIZONTAL,
            fontSizeMin = 12,
            fontSizeMax = 40,
            fontScale = 1f,
            rowTrim = 0,
            expandW = 1f,
            expandH = 1f,
            fontBorder = false,
            colorMode = "mono",
        )
        fun protectedPixels(bitmap: Bitmap) = IntArray(20 * 48).also {
            bitmap.getPixels(it, 0, 20, 80, 104, 20, 48)
        }
        val originalProtectedPixels = protectedPixels(source)
        try {
            // Establish that the fixture needs a smaller font, using public render calls and
            // actual pixels. These controls do not inspect the renderer's private fit geometry.
            val large = Renderer.render(
                source,
                listOf(translated),
                config.copy(fontSizeMin = 40),
                Typeface.MONOSPACE,
            )
            try {
                assertFalse(
                    "The preferred font must overlap the neutral protected block",
                    originalProtectedPixels.contentEquals(protectedPixels(large)),
                )
            } finally {
                large.recycle()
            }
            val small = Renderer.render(
                source,
                listOf(translated, protected),
                config.copy(fontSizeMax = 12),
                Typeface.MONOSPACE,
            )
            try {
                assertFalse("The minimum font must still draw visible text", source.sameAs(small))
                assertArrayEquals(originalProtectedPixels, protectedPixels(small))
            } finally {
                small.recycle()
            }
            // A fixed size that collides must remain a failure; the minimum is not negotiable.
            assertThrows(IllegalStateException::class.java) {
                Renderer.render(
                    source,
                    listOf(translated, protected),
                    config.copy(fontSizeMin = 40),
                    Typeface.MONOSPACE,
                ).recycle()
            }
            assertArrayEquals(before, source.pixels())
            // Automatic fitting must choose a safe smaller size, draw the complete translation
            // and preserve every protected pixel without relaxing the configured minimum.
            val rendered = Renderer.render(source, listOf(translated, protected), config, Typeface.MONOSPACE)
            try {
                assertFalse("Avoiding the block must not silently omit the translation", source.sameAs(rendered))
                assertArrayEquals(originalProtectedPixels, protectedPixels(rendered))
                assertArrayEquals(before, source.pixels())
            } finally {
                rendered.recycle()
            }
        } finally {
            source.recycle()
        }
    }

    @Test
    fun protectedOriginalWithNoSafeFontStillFailsAndPreservesSource() {
        val source = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val before = source.pixels()
        val translated = locatedRegion(40f, 80f, 216f, 176f, "MMMM")
        val protected = locatedRegion(40f, 80f, 216f, 176f, "").apply { preserveOriginal = true }
        val config = RenderConfig(
            orientation = TextOrientation.HORIZONTAL,
            fontSizeMin = 12,
            fontSizeMax = 40,
            fontScale = 1f,
            rowTrim = 0,
            expandW = 1f,
            expandH = 1f,
            fontBorder = false,
            colorMode = "mono",
        )
        try {
            val control = Renderer.render(source, listOf(translated), config, Typeface.MONOSPACE)
            try {
                assertFalse("The text must fit in the absence of protected pixels", source.sameAs(control))
            } finally {
                control.recycle()
            }
            assertThrows(IllegalStateException::class.java) {
                Renderer.render(source, listOf(translated, protected), config, Typeface.MONOSPACE).recycle()
            }
            assertArrayEquals(before, source.pixels())
        } finally {
            source.recycle()
        }
    }

    @Test
    fun protectedOriginalInRunWhitespaceMustRemainAccepted() {
        val source = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            for (y in 104 until 152) {
                for (x in 116 until 140) setPixel(x, y, Color.BLUE)
            }
        }
        val before = source.pixels()
        // Internal whitespace survives wrapping because this complete run fits on one line.
        val translated = locatedRegion(40f, 80f, 216f, 176f, "M        M")
        val protected = locatedRegion(116f, 104f, 140f, 152f, "").apply { preserveOriginal = true }
        val config = RenderConfig(
            orientation = TextOrientation.HORIZONTAL,
            fontSizeMin = 20,
            fontSizeMax = 20,
            fontScale = 1f,
            rowTrim = 0,
            expandW = 1f,
            expandH = 1f,
            fontBorder = false,
            colorMode = "mono",
        )
        fun protectedPixels(bitmap: Bitmap) = IntArray(24 * 48).also {
            bitmap.getPixels(it, 0, 24, 116, 104, 24, 48)
        }
        try {
            val control = Renderer.render(source, listOf(translated), config, Typeface.MONOSPACE)
            try {
                assertFalse("The unprotected control must draw both letters", source.sameAs(control))
                assertArrayEquals(protectedPixels(source), protectedPixels(control))
                // The protected rectangle occupies only whitespace, so adding protection must
                // preserve the exact image accepted without that protection.
                val rendered = Renderer.render(source, listOf(translated, protected), config, Typeface.MONOSPACE)
                try {
                    assertArrayEquals(control.pixels(), rendered.pixels())
                    assertArrayEquals(before, source.pixels())
                } finally {
                    rendered.recycle()
                }
            } finally {
                control.recycle()
            }
        } finally {
            source.recycle()
        }
    }

    @Test
    fun rotatedAutomaticFontAvoidsProtectedOriginalWhenSmallerInkFits() {
        // Rotating the horizontal case 90 degrees around (128,128) maps the protected
        // rectangle (80,104)-(100,152) to page rectangle (104,80)-(152,100).
        assertProtectedFontRecovery(
            translated = locatedRegion(40f, 80f, 216f, 176f, "MMMM", angle = 90f),
            orientation = TextOrientation.HORIZONTAL,
            protectedLeft = 104,
            protectedTop = 80,
            protectedRight = 152,
            protectedBottom = 100,
        )
    }

    @Test
    fun rotatedOutlineAutomaticFontAvoidsProtectedOriginalWhenSmallerInkFits() {
        assertProtectedFontRecovery(
            translated = locatedRegion(40f, 80f, 216f, 176f, "MMMM", angle = 90f),
            orientation = TextOrientation.HORIZONTAL,
            protectedLeft = 104,
            protectedTop = 80,
            protectedRight = 152,
            protectedBottom = 100,
            fontBorder = true,
        )
    }

    @Test
    fun verticalAutomaticFontAvoidsProtectedOriginalWhenSmallerInkFits() {
        // A single glyph exercises the vertical-cell path, independently of TCY grouping.
        // Its left stem crosses [112, 121] at 40 px but clears 121 at 12 px even with wider OEM overlay fonts.
        assertProtectedFontRecovery(
            translated = locatedRegion(80f, 40f, 176f, 216f, "M"),
            orientation = TextOrientation.VERTICAL,
            protectedLeft = 112,
            protectedTop = 104,
            protectedRight = 121,
            protectedBottom = 152,
        )
    }

    @Test
    fun obliqueProtectedOriginalStillConstrainsFontFitting() {
        val side = 256
        val axis = 0.70710677f
        val cx = 88f
        val cy = 168f
        val originalArea = RotRect(cx, cy, axis, -axis, 22f, 36f)
        val protected = TextRegion(listOf(TextLine(originalArea.corners(), 1f)), "h", -45f, cx, cy, 22f, 36f)
            .apply { preserveOriginal = true }
        val translated = locatedRegion(32f, 80f, 224f, 176f, "MMMM", angle = -45f)
        val config = RenderConfig(
            orientation = TextOrientation.HORIZONTAL,
            fontSizeMin = 12,
            fontSizeMax = 44,
            fontScale = 1f,
            rowTrim = 0,
            expandW = 1f,
            expandH = 1f,
            fontBorder = false,
            colorMode = "mono",
        )
        val indices = (0 until side * side).filter {
            val x = it % side + 0.5f - cx
            val y = it / side + 0.5f - cy
            kotlin.math.abs((x - y) * axis) < 11f && kotlin.math.abs((x + y) * axis) < 18f
        }
        val source = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            for (i in indices) setPixel(i % side, i / side, Color.BLUE)
        }
        try {
            val preferred = config.copy(fontSizeMin = 44)
            val control = Renderer.render(source, listOf(translated), preferred, Typeface.MONOSPACE)
            try {
                val pixels = control.pixels()
                assertTrue(indices.any { pixels[it] != Color.BLUE })
            } finally {
                control.recycle()
            }
            assertThrows(IllegalStateException::class.java) {
                Renderer.render(source, listOf(translated, protected), preferred, Typeface.MONOSPACE).recycle()
            }
            val rendered = Renderer.render(source, listOf(translated, protected), config, Typeface.MONOSPACE)
            try {
                val pixels = rendered.pixels()
                assertFalse(source.sameAs(rendered))
                assertTrue(indices.all { pixels[it] == Color.BLUE })
            } finally {
                rendered.recycle()
            }
        } finally {
            source.recycle()
        }
    }

    private fun assertProtectedFontRecovery(
        translated: TextRegion,
        orientation: TextOrientation,
        protectedLeft: Int,
        protectedTop: Int,
        protectedRight: Int,
        protectedBottom: Int,
        fontBorder: Boolean = false,
    ) {
        val source = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
            for (y in protectedTop until protectedBottom) {
                for (x in protectedLeft until protectedRight) setPixel(x, y, Color.BLUE)
            }
        }
        val before = source.pixels()
        val protected = locatedRegion(
            protectedLeft.toFloat(),
            protectedTop.toFloat(),
            protectedRight.toFloat(),
            protectedBottom.toFloat(),
            "",
        ).apply { preserveOriginal = true }
        val config = RenderConfig(
            orientation = orientation,
            fontSizeMin = 12,
            fontSizeMax = 40,
            fontScale = 1f,
            colTrim = 0,
            rowTrim = 0,
            expandW = 1f,
            expandH = 1f,
            fontBorder = fontBorder,
            colorMode = "mono",
            tateChuYoko = false,
        )
        fun protectedPixels(bitmap: Bitmap): IntArray {
            val width = protectedRight - protectedLeft
            val height = protectedBottom - protectedTop
            return IntArray(width * height).also {
                bitmap.getPixels(it, 0, width, protectedLeft, protectedTop, width, height)
            }
        }
        val originalProtectedPixels = protectedPixels(source)
        try {
            val large = Renderer.render(
                source,
                listOf(translated),
                config.copy(fontSizeMin = 40),
                Typeface.MONOSPACE,
            )
            try {
                assertFalse(
                    "The preferred glyphs must change the neutral protected pixels",
                    originalProtectedPixels.contentEquals(protectedPixels(large)),
                )
            } finally {
                large.recycle()
            }
            val small = Renderer.render(
                source,
                listOf(translated, protected),
                config.copy(fontSizeMax = 12),
                Typeface.MONOSPACE,
            )
            try {
                assertFalse("The minimum font must still draw visible text", source.sameAs(small))
                assertArrayEquals(originalProtectedPixels, protectedPixels(small))
            } finally {
                small.recycle()
            }
            assertThrows(IllegalStateException::class.java) {
                Renderer.render(
                    source,
                    listOf(translated, protected),
                    config.copy(fontSizeMin = 40),
                    Typeface.MONOSPACE,
                ).recycle()
            }
            assertArrayEquals(before, source.pixels())
            val rendered = Renderer.render(source, listOf(translated, protected), config, Typeface.MONOSPACE)
            try {
                assertFalse("Recovery must draw the translation", source.sameAs(rendered))
                assertArrayEquals(originalProtectedPixels, protectedPixels(rendered))
                assertArrayEquals(before, source.pixels())
            } finally {
                rendered.recycle()
            }
        } finally {
            source.recycle()
        }
    }

    @Test
    fun fittingKoreanTranslationStillRenders() {
        val source = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        try {
            val rendered = Renderer.render(
                source,
                listOf(region(160f, "안녕하세요")),
                RenderConfig(orientation = TextOrientation.HORIZONTAL),
            )
            try {
                assertFalse(source.sameAs(rendered))
            } finally {
                rendered.recycle()
            }
        } finally {
            source.recycle()
        }
    }
}
