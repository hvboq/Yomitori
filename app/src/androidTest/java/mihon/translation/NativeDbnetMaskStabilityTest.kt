package mihon.translation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.TranslationManager
import li.joye.yakuyomi.engine.Detector
import li.joye.yakuyomi.engine.DetectorInput
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File

/** The ordinary detector path on neutral white and text controls, without changing settings. */
@RunWith(AndroidJUnit4::class)
class NativeDbnetMaskStabilityTest {
    @Test
    fun nonfiniteSegmentationCannotMarkPixelsForErasure() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit")
        check(InstrumentationRegistry.getArguments().getString("nativeDbnetMaskStability") == "true")

        val input = DetectorInput(FloatArray(0), ratio = 0.25f, w = 2, h = 2)
        val logits = FloatArray(8) { -10f }
        fun maskPixels(samples: FloatArray): IntArray {
            val mask = Detector.postprocess(logits, samples, 2, 2, input, 8, 8).textMask
            return try {
                IntArray(64).also { mask.getPixels(it, 0, 8, 0, 0, 8, 8) }
            } finally {
                mask.recycle()
            }
        }

        val expected = maskPixels(floatArrayOf(0f, 0f, 0f, 1f))
        assertEquals(Color.BLACK, expected.first())
        assertEquals(Color.WHITE, expected.last())
        val malformed = floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 1f)
        assertArrayEquals(expected, maskPixels(malformed))
    }

    @Test(timeout = 120_000)
    fun ordinaryDetectorRepeatsMasksOnIdenticalPages() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit")
        check(InstrumentationRegistry.getArguments().getString("nativeDbnetMaskStability") == "true")
        check(Process.is64Bit())
        check(Injekt.get<DownloadManager>().queueState.value.isEmpty())
        check(Injekt.get<TranslationManager>().queueState.value.isEmpty())
        check(TranslationBusy.active.value == 0)
        val model = File(context.filesDir, "models/dbnet_detect.ncnn.param")
        check(model.isFile && File(model.parentFile, "dbnet_detect.ncnn.bin").isFile)
        val evidence = JSONArray()
        Detector(model.path).use { detector ->
            for (hasText in listOf(false, true)) {
                val page = Bitmap.createBitmap(640, 640, Bitmap.Config.ARGB_8888)
                try {
                    Canvas(page).apply {
                        drawColor(Color.WHITE)
                        if (hasText) {
                            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                                color = Color.BLACK
                                textSize = 56f
                            }
                            drawText("\u3053\u308c\u306f\u7b2c\u4e00", 178f, 305f, paint)
                            drawText("\u3053\u308c\u306f\u7b2c\u4e8c", 110f, 360f, paint)
                        }
                    }

                    val samples = List(3) {
                        val result = detector.detect(page)
                        try {
                            val pixels = IntArray(page.width * page.height)
                            result.textMask.getPixels(pixels, 0, page.width, 0, 0, page.width, page.height)
                            result.lines.map { it.quad } to pixels
                        } finally {
                            result.textMask.recycle()
                        }
                    }
                    val foreground = samples.map { (_, pixels) -> pixels.count { it == Color.WHITE } }
                    val lines = samples.map { it.first.size }
                    evidence.put(
                        JSONObject().put("hasText", hasText)
                            .put("lines", JSONArray(lines))
                            .put("foreground", JSONArray(foreground))
                            .put("exactMask", samples.drop(1).all { it.second.contentEquals(samples.first().second) }),
                    )
                    instrumentation.sendStatus(
                        2,
                        Bundle().apply { putString("dbnetMaskStability", evidence.toString()) },
                    )
                    assertTrue(lines.all { it == if (hasText) 2 else 0 })
                    samples.drop(1).forEach { (geometry, pixels) ->
                        assertEquals(samples.first().first, geometry)
                        assertArrayEquals(
                            "Identical pages must produce identical masks",
                            samples.first().second,
                            pixels,
                        )
                    }
                    if (!hasText) assertTrue("Unexpected foreground on blank paper", foreground.first() <= 410)
                } finally {
                    page.recycle()
                }
            }
        }
    }
}
