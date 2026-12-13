package mihon.translation

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import li.joye.yakuyomi.engine.EngineRuntimeDiagnosticsApi
import li.joye.yakuyomi.engine.Inpainter
import li.joye.yakuyomi.engine.InpainterConfig
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.RuntimeNetState
import li.joye.yakuyomi.engine.TextLine
import li.joye.yakuyomi.engine.TextRegion
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InpainterBitmapChunkTest {
    @Test
    fun compositeMatchesPreviousRowLoopAcrossChunkBoundaries() = withInpainter { inpainter ->
        val composite = Inpainter::class.java.getDeclaredMethod(
            "compositePixels",
            Bitmap::class.java,
            IntArray::class.java,
            Bitmap::class.java,
        ).apply { isAccessible = true }
        for (height in listOf(1, 63, 64, 65, 1600)) {
            val width = 73
            val sourcePixels = IntArray(width * height) { Color.rgb(it % 256, (it * 7) % 256, (it * 13) % 256) }
            val replacementPixels = IntArray(sourcePixels.size) {
                Color.rgb(
                    (it * 19) % 256,
                    (it * 3) % 256,
                    255 - it % 256,
                )
            }
            val original = Bitmap.createBitmap(sourcePixels, width, height, Bitmap.Config.ARGB_8888)
            val reconstructed = Bitmap.createBitmap(replacementPixels, width, height, Bitmap.Config.ARGB_8888)
            try {
                for (kind in 0..2) {
                    val mask = IntArray(sourcePixels.size) { i ->
                        when (kind) {
                            0 -> Color.BLACK
                            1 -> Color.WHITE
                            else -> Color.rgb(0, 0, (i * 31 + i / width * 17) % 256)
                        }
                    }
                    val expected = original.copy(Bitmap.Config.ARGB_8888, true)
                    val actual = original.copy(Bitmap.Config.ARGB_8888, true)
                    try {
                        val row = IntArray(width)
                        val replacement = IntArray(width)
                        for (y in 0 until height) {
                            expected.getPixels(row, 0, width, 0, y, width, 1)
                            reconstructed.getPixels(replacement, 0, width, 0, y, width, 1)
                            for (x in 0 until width) if ((mask[y * width + x] and 255) > 127) row[x] = replacement[x]
                            expected.setPixels(row, 0, width, 0, y, width, 1)
                        }
                        composite.invoke(inpainter, actual, mask, reconstructed)
                        assertArrayEquals("height=$height mask=$kind", expected.pixels(), actual.pixels())
                        assertArrayEquals(sourcePixels, original.pixels())
                        assertArrayEquals(replacementPixels, reconstructed.pixels())
                    } finally {
                        expected.recycle()
                        actual.recycle()
                    }
                }
            } finally {
                original.recycle()
                reconstructed.recycle()
            }
        }
    }

    @Test
    fun segmentationChunksMatchRowReadAndDilationIncludingPartialFinalChunk() = withInpainter { inpainter ->
        for (height in listOf(1, 63, 64, 65, 1600)) {
            val width = 73
            // Sparse and irregular ink includes pixels immediately before/after each chunk boundary.
            val source = IntArray(width * height) { i ->
                val y = i / width
                val x = i % width
                Color.rgb(0, 0, if ((x * 13 + y * 7) % 41 == 0 || (x == 36 && y % 64 in 0..1)) 255 else 127)
            }
            val segmentation = Bitmap.createBitmap(source, width, height, Bitmap.Config.ARGB_8888)
            val page = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                val regions = listOf(
                    TextRegion(
                        listOf(
                            TextLine(
                                listOf(
                                    Pt(0f, 0f),
                                    Pt(width.toFloat(), 0f),
                                    Pt(width.toFloat(), height.toFloat()),
                                    Pt(0f, height.toFloat()),
                                ),
                                1f,
                            ),
                        ),
                        "h",
                    ),
                )
                val row = IntArray(width)
                val binary = BooleanArray(source.size)
                for (y in 0 until height) {
                    segmentation.getPixels(row, 0, width, 0, y, width, 1)
                    for (x in 0 until width) binary[y * width + x] = (row[x] and 255) > 127
                }
                val expected = IntArray(source.size) { i ->
                    val x = i % width
                    val y = i / width
                    val on = (maxOf(0, y - 1)..minOf(height - 1, y + 1)).any { yy ->
                        (maxOf(0, x - 1)..minOf(width - 1, x + 1)).any { xx -> binary[yy * width + xx] }
                    }
                    if (on) Color.WHITE else Color.BLACK
                }
                val actual = inpainter.buildMask(page, regions, segmentation)
                try {
                    assertArrayEquals("height=$height", expected, actual.pixels())
                    assertArrayEquals(source, segmentation.pixels())
                } finally {
                    actual.recycle()
                }
            } finally {
                page.recycle()
                segmentation.recycle()
            }
        }
    }

    @Test
    fun aotInputsMatchBitmapReadbackAcrossDensitiesAndPreserveInputs() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(InstrumentationRegistry.getArguments().getString("aotInputBitmapAudit") == "true") {
            "AOT_INPUT_BITMAP_AUDIT_OPT_IN_REQUIRED"
        }
        check(instrumentation.targetContext.packageName == "app.yomitori.yakuyomi.audit") {
            "AOT_INPUT_BITMAP_AUDIT_PACKAGE_REQUIRED"
        }
        check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS) {
            "AOT_INPUT_BITMAP_AUDIT_ARM64_REQUIRED"
        }
        withInpainter { inpainter ->
            val prepare = Inpainter::class.java.getDeclaredMethod(
                "aotInputs",
                Bitmap::class.java,
                Bitmap::class.java,
                Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            val channelBits = IntArray(256) { (it / 127.5f - 1f).toRawBits() }
            val densityPairs = listOf(0 to 0, 160 to 320, 480 to 160)
            for (side in listOf(1, 7, 64, 768)) {
                val area = side * side
                val imagePixels = IntArray(area) { i ->
                    val alpha = when (i % 4) {
                        0 -> 0
                        1 -> 1
                        2 -> 127
                        else -> 255
                    }
                    Color.argb(alpha, i * 17 % 256, i * 31 % 256, i * 47 % 256)
                }
                val maskPixels = IntArray(area) { i ->
                    val blue = when (i % 6) {
                        0 -> 0
                        1 -> 127
                        2 -> 128
                        3 -> 255
                        4 -> 126
                        else -> 129
                    }
                    val alpha = when (i % 5) {
                        0 -> 0
                        1 -> 1
                        2 -> 128
                        else -> 255
                    }
                    Color.argb(alpha, i * 53 % 256, i * 71 % 256, blue)
                }
                for ((pairIndex, densities) in densityPairs.withIndex()) {
                    val scope = "side=$side densityPair=$pairIndex"
                    val image = Bitmap.createBitmap(imagePixels, side, side, Bitmap.Config.ARGB_8888)
                    var ownedMask: Bitmap? = null
                    try {
                        val mask = Bitmap.createBitmap(maskPixels, side, side, Bitmap.Config.ARGB_8888)
                        ownedMask = mask
                        image.density = densities.first
                        mask.density = densities.second
                        // Premultiplication/readback is Android's contract, so use actual getPixels values.
                        val beforeImage = image.pixels()
                        val beforeMask = mask.pixels()
                        val prepared = checkNotNull(prepare.invoke(inpainter, image, mask, side))
                        val imageChw = prepared.javaClass.getDeclaredMethod("getImageChw")
                            .invoke(prepared) as FloatArray
                        val floatMask = prepared.javaClass.getDeclaredMethod("getMask")
                            .invoke(prepared) as FloatArray
                        assertTrue("$scope CHW length", imageChw.size == 3 * area)
                        assertTrue("$scope mask length", floatMask.size == area)
                        for (i in 0 until area) {
                            val hole = (beforeMask[i] and 255) > 127
                            val maskBits = if (hole) 1f.toRawBits() else 0f.toRawBits()
                            if (floatMask[i].toRawBits() != maskBits) {
                                throw AssertionError("$scope mask raw-bits mismatch at pixel=$i")
                            }
                            for (plane in 0..2) {
                                val channel = (beforeImage[i] ushr ((2 - plane) * 8)) and 255
                                val expectedBits = if (hole) 0f.toRawBits() else channelBits[channel]
                                if (imageChw[plane * area + i].toRawBits() != expectedBits) {
                                    throw AssertionError("$scope CHW raw-bits mismatch at plane=$plane pixel=$i")
                                }
                            }
                        }
                        assertFalse("$scope image recycled", image.isRecycled)
                        assertFalse("$scope mask recycled", mask.isRecycled)
                        assertTrue("$scope image density changed", image.density == densities.first)
                        assertTrue("$scope mask density changed", mask.density == densities.second)
                        assertTrue("$scope image pixels changed", beforeImage.contentEquals(image.pixels()))
                        assertTrue("$scope mask pixels changed", beforeMask.contentEquals(mask.pixels()))
                    } finally {
                        ownedMask?.recycle()
                        image.recycle()
                    }
                }
            }
        }
    }

    private fun Bitmap.pixels() = IntArray(width * height).also { getPixels(it, 0, width, 0, 0, width, height) }

    @OptIn(EngineRuntimeDiagnosticsApi::class)
    private fun withInpainter(block: (Inpainter) -> Unit) {
        Inpainter(null, InpainterConfig(method = "boxfill", maskDilate = 2f, bboxPad = 0)).use { inpainter ->
            val runtime = inpainter.runtimeDiagnostics()
            assertEquals(0, runtime.requestedThreads)
            assertEquals(RuntimeNetState.CLOSED, runtime.net.state)
            block(inpainter)
        }
    }
}
