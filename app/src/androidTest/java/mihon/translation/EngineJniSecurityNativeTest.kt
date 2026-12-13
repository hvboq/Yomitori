package mihon.translation

import android.graphics.Bitmap
import android.graphics.Color
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import li.joye.yakuyomi.engine.CsegSegmenter
import li.joye.yakuyomi.engine.Detector
import li.joye.yakuyomi.engine.DetectorConfig
import li.joye.yakuyomi.engine.EngineRuntimeDiagnosticsApi
import li.joye.yakuyomi.engine.EngineTrace
import li.joye.yakuyomi.engine.Inpainter
import li.joye.yakuyomi.engine.InpainterConfig
import li.joye.yakuyomi.engine.InternalEngineApi
import li.joye.yakuyomi.engine.NcnnBackend
import li.joye.yakuyomi.engine.NcnnFlavor
import li.joye.yakuyomi.engine.NcnnLoadDiagnosticApi
import li.joye.yakuyomi.engine.NcnnLoadReport
import li.joye.yakuyomi.engine.NcnnLoadStage
import li.joye.yakuyomi.engine.Ocr
import li.joye.yakuyomi.engine.OcrConfig
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.RuntimeNetState
import li.joye.yakuyomi.engine.TextLine
import li.joye.yakuyomi.engine.TextRegion
import li.joye.yakuyomi.engine.YoloSegSegmenter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
@OptIn(EngineRuntimeDiagnosticsApi::class, InternalEngineApi::class, NcnnLoadDiagnosticApi::class)
class EngineJniSecurityNativeTest {

    @Test(timeout = 60_000)
    fun excessiveThreadCountIsClampedToCpuCountAndForwardsSafely(): Unit = runBlocking {
        check(NcnnBackend.available) { "NCNN native library must be loaded" }
        withTempDir { dir ->
            val (param, bin) = writeTinyReluModel(dir, "clamp")
            val maxCpus = Os.sysconf(OsConstants._SC_NPROCESSORS_CONF).toInt().coerceAtLeast(1)

            val handle = NcnnBackend.createNetEx(
                param.path,
                bin.path,
                numThreads = 100_000,
                fp16Storage = true,
                fp16Arith = true,
            )
            check(handle != 0L) { "createNetEx failed for synthetic tiny model" }
            try {
                val options = NcnnBackend.readNetOptionsDiagnostic(handle)
                assertTrue(
                    "Expected clamped numThreads in 1..$maxCpus, got ${options.numThreads}",
                    options.numThreads in 1..maxCpus,
                )
                assertEquals(maxCpus, options.numThreads)

                val input = FloatArray(24) { ((it % 9) - 4) / 4f }
                val output = FloatArray(input.size)
                val rc = NcnnBackend.extract(
                    handle,
                    input,
                    4,
                    3,
                    2,
                    arrayOf("out0"),
                    arrayOf(output),
                    NcnnFlavor.DEFAULT,
                )
                assertEquals(0, rc)
                for (i in input.indices) {
                    assertEquals(input[i].coerceAtLeast(0f), output[i], 0f)
                }
            } finally {
                NcnnBackend.releaseNet(handle)
            }

            NcnnBackend.createNetLoadDiagnostic(
                param.path,
                bin.path,
                numThreads = 4096,
                fp16Storage = true,
                fp16Arith = true,
                useEx = true,
                disableWinograd = false,
            ).use { diagnosticNet ->
                val configured = checkNotNull(diagnosticNet.loadReport.snapshots[2].options)
                assertEquals(minOf(4096, maxCpus), configured.numThreads)
            }
        }
    }

    @Test(timeout = 60_000)
    fun malformedAndFourDimensionalNativeOutputsReturnShapeErrorCode(): Unit = runBlocking {
        check(NcnnBackend.available) { "NCNN native library must be loaded" }
        withTempDir { dir ->
            // 1. inpaintAot with 1-channel out0 (expects 3 channels) -> -4.
            val badAotParam = File(dir, "bad_aot.param").apply {
                writeText(
                    "7767517\n3 3\n" +
                        "Input input0 0 1 in0\n" +
                        "Input input1 0 1 in1\n" +
                        "ReLU relu 1 1 in1 out0 0=0\n",
                )
            }
            val badAotBin = File(dir, "bad_aot.bin").apply { writeBytes(ByteArray(0)) }
            val aotHandle = NcnnBackend.createNet(badAotParam.path, badAotBin.path)
            check(aotHandle != 0L)
            try {
                val side = 4
                val img = FloatArray(3 * side * side)
                val mask = FloatArray(side * side)
                val out = FloatArray(3 * side * side)
                assertEquals(-4, NcnnBackend.inpaintAot(aotHandle, img, mask, side, out))
            } finally {
                NcnnBackend.releaseNet(aotHandle)
            }

            // 2. 4D output (dims=4, d=2) rejected by inpaintAot and extract -> -4.
            val fourDParam = File(dir, "four_d.param").apply {
                writeText(
                    "7767517\n3 3\n" +
                        "Input input0 0 1 in0\n" +
                        "Input input1 0 1 in1\n" +
                        "Reshape reshape 1 1 in0 out0 0=2 1=2 11=2 2=6\n",
                )
            }
            val fourDBin = File(dir, "four_d.bin").apply { writeBytes(ByteArray(0)) }
            val fourDHandle = NcnnBackend.createNet(fourDParam.path, fourDBin.path)
            check(fourDHandle != 0L)
            try {
                val side = 4
                val img = FloatArray(3 * side * side)
                val mask = FloatArray(side * side)
                val out = FloatArray(3 * side * side)
                assertEquals(-4, NcnnBackend.inpaintAot(fourDHandle, img, mask, side, out))
                assertEquals(
                    -4,
                    NcnnBackend.extract(
                        fourDHandle,
                        img,
                        side,
                        side,
                        3,
                        arrayOf("out0"),
                        arrayOf(FloatArray(2 * 2 * 6)),
                        NcnnFlavor.DEFAULT,
                    ),
                )
            } finally {
                NcnnBackend.releaseNet(fourDHandle)
            }

            // 3. detectDbnet with 4D out0 -> -4.
            val badDbParam = File(dir, "bad_db.param").apply {
                writeText(
                    "7767517\n4 5\n" +
                        "Input input 0 1 in0\n" +
                        "Split split 1 2 in0 a b\n" +
                        "Reshape bad_db 1 1 a out0 0=2 1=2 11=2 2=6\n" +
                        "ReLU mask_out 1 1 b out1 0=0\n",
                )
            }
            val badDbBin = File(dir, "bad_db.bin").apply { writeBytes(ByteArray(0)) }
            val dbHandle = NcnnBackend.createNet(badDbParam.path, badDbBin.path)
            check(dbHandle != 0L)
            try {
                val side = 4
                val area = side * side
                assertEquals(
                    -4,
                    NcnnBackend.detectDbnet(
                        dbHandle,
                        FloatArray(3 * area),
                        side,
                        side,
                        FloatArray(2 * area),
                        FloatArray(area),
                        NcnnFlavor.DEFAULT,
                    ),
                )
            } finally {
                NcnnBackend.releaseNet(dbHandle)
            }
        }
    }

    @Test(timeout = 60_000)
    fun concurrentCloseAndForwardRaceAcrossAllModelOwnersIsSafe(): Unit = runBlocking {
        check(NcnnBackend.available) { "NCNN native library must be loaded" }
        withTempDir { dir ->
            val (tinyParam, tinyBin) = writeTinyReluModel(dir, "owner_tiny")
            val (dbParam, _) = writeTinyDetectorModel(dir, "owner_db")

            val detector = Detector(dbParam.path, DetectorConfig(dbnetInputSize = 256))
            val ocr = Ocr(tinyParam.path, listOf("", "a"), OcrConfig(concurrent = true, ncnnMixed = false))
            val inpainter = Inpainter(tinyParam.path, InpainterConfig(method = "aot"))
            val cseg = CsegSegmenter(tinyParam.path, tinyBin.path)
            val yolo = YoloSegSegmenter(tinyParam.path, tinyBin.path)

            // 1. Concurrent close() from 8 threads on every native model owner never double-frees.
            val owners: List<AutoCloseable> = listOf(detector, ocr, inpainter, cseg, yolo)
            for (owner in owners) {
                concurrentClose(owner, threads = 8)
            }
            assertEquals(RuntimeNetState.CLOSED, detector.runtimeDiagnostics().net.state)
            assertEquals(RuntimeNetState.CLOSED, ocr.runtimeDiagnostics().net.state)
            assertEquals(RuntimeNetState.CLOSED, inpainter.runtimeDiagnostics().net.state)
            assertThrows(IllegalStateException::class.java) { detector.warmUp() }
            assertThrows(IllegalStateException::class.java) { ocr.warmUp() }
            assertThrows(IllegalStateException::class.java) { inpainter.warmUp() }
            val blank = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            try {
                assertThrows(IllegalStateException::class.java) { cseg.segment(blank) }
                assertThrows(IllegalStateException::class.java) { yolo.segment(blank) }
            } finally {
                blank.recycle()
            }

            // 2. Active Detector.warmUp() racing with concurrent close() completes cleanly or throws ISE.
            val pool = Executors.newFixedThreadPool(4)
            try {
                repeat(12) {
                    val racingDetector = Detector(dbParam.path, DetectorConfig(dbnetInputSize = 256))
                    val start = CountDownLatch(1)
                    val done = CountDownLatch(4)
                    val unexpected = AtomicReference<Throwable?>()
                    repeat(3) {
                        pool.execute {
                            try {
                                start.await(5, TimeUnit.SECONDS)
                                try {
                                    racingDetector.warmUp()
                                } catch (_: IllegalStateException) {
                                    // Expected once close() acquires the write lock and clears ncnnHandle.
                                }
                            } catch (t: Throwable) {
                                unexpected.compareAndSet(null, t)
                            } finally {
                                done.countDown()
                            }
                        }
                    }
                    pool.execute {
                        try {
                            start.await(5, TimeUnit.SECONDS)
                            racingDetector.close()
                        } catch (t: Throwable) {
                            unexpected.compareAndSet(null, t)
                        } finally {
                            done.countDown()
                        }
                    }
                    start.countDown()
                    assertTrue(done.await(30, TimeUnit.SECONDS))
                    unexpected.get()?.let { throw AssertionError("Unexpected failure in forward/close race", it) }
                    assertEquals(RuntimeNetState.CLOSED, racingDetector.runtimeDiagnostics().net.state)
                }
            } finally {
                pool.shutdownNow()
                assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
            }
        }
    }

    @Test(timeout = 30_000)
    fun inpainterAotArrToBitmapRejectsNonFiniteOutputsAndPreservesBoxfillDiagnostics() {
        val inpainter = Inpainter(null, InpainterConfig(method = "boxfill"))
        try {
            val snapshot = inpainter.runtimeDiagnostics()
            assertEquals(RuntimeNetState.CLOSED, snapshot.net.state)
            assertEquals(null, snapshot.net.options)

            val method = Inpainter::class.java.getDeclaredMethod(
                "aotArrToBitmap",
                FloatArray::class.java,
                Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }

            val finite = FloatArray(3 * 4 * 4) { 0f }
            val bmp = method.invoke(inpainter, finite, 4) as Bitmap
            try {
                assertEquals(4, bmp.width)
                assertEquals(4, bmp.height)
            } finally {
                bmp.recycle()
            }

            for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
                val corrupted = FloatArray(3 * 4 * 4) { 0f }
                corrupted[5] = bad
                val thrown = assertThrows(InvocationTargetException::class.java) {
                    method.invoke(inpainter, corrupted, 4)
                }
                assertTrue(
                    "Expected IllegalStateException for $bad, got ${thrown.cause}",
                    thrown.cause is IllegalStateException,
                )
            }
        } finally {
            inpainter.close()
        }
    }

    @Test(timeout = 60_000)
    fun inpainterWarmUpAndFullyMaskedAotProduceFiniteOutput(): Unit = runBlocking {
        check(NcnnBackend.available) { "NCNN native library must be loaded" }
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val modelParam = File(targetContext.filesDir, "models/aot_1024.ncnn.param")
        val modelBin = File(targetContext.filesDir, "models/aot_1024.ncnn.bin")
        check(modelParam.isFile && modelBin.isFile) {
            "Missing AOT model files under ${modelParam.parent}"
        }
        val aotCalls = AtomicInteger()
        val previousSink = EngineTrace.sink
        val w = 128
        val h = 128
        val page = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val mask = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        var cleaned: Bitmap? = null
        try {
            val pagePx = IntArray(w * h) { idx ->
                val x = idx % w
                val y = idx / w
                val r = (x * 2) and 0xFF
                val g = (y * 2) and 0xFF
                val b = (x + y) and 0xFF
                (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            page.setPixels(pagePx, 0, w, 0, 0, w, h)
            mask.eraseColor(Color.WHITE)
            val fullPageRegion = TextRegion(
                lines = listOf(
                    TextLine(
                        listOf(
                            Pt(0f, 0f),
                            Pt(w.toFloat(), 0f),
                            Pt(w.toFloat(), h.toFloat()),
                            Pt(0f, h.toFloat()),
                        ),
                        1f,
                    ).apply { direction = "h" },
                ),
                direction = "h",
            )
            EngineTrace.sink = { message ->
                if (message.startsWith("ncnn.inpaint.call ")) aotCalls.incrementAndGet()
                previousSink?.invoke(message)
            }
            Inpainter(modelParam.path, InpainterConfig(method = "aot")).use { inpainter ->
                inpainter.warmUp()
                assertEquals("warmUp() must invoke AOT once", 1, aotCalls.get())
                cleaned = inpainter.inpaint(page, listOf(fullPageRegion), mask)
                assertEquals("100%-masked inpaint() must invoke AOT once", 2, aotCalls.get())
                val out = requireNotNull(cleaned)
                assertEquals(w, out.width)
                assertEquals(h, out.height)
                assertTrue("100%-masked region must stay onArt=true", fullPageRegion.onArt)
                val outPx = IntArray(w * h).also { out.getPixels(it, 0, w, 0, 0, w, h) }
                assertTrue("AOT output pixels must be opaque", outPx.all { (it ushr 24) == 0xFF })
            }
        } finally {
            EngineTrace.sink = previousSink
            cleaned?.recycle()
            mask.recycle()
            page.recycle()
        }
    }

    @Test(timeout = 60_000)
    fun preValidationRejectsMalformedParamHeadersAndNulBytesWithoutCallingLoadModel(): Unit = runBlocking {
        check(NcnnBackend.available) { "NCNN native library must be loaded" }
        withTempDir { dir ->
            val dummyBin = File(dir, "dummy.bin").apply { writeBytes(ByteArray(0)) }

            fun assertRejectedBeforeLoadModel(label: String, paramFile: File) {
                assertEquals(
                    "createNet must reject $label",
                    0L,
                    NcnnBackend.createNet(paramFile.path, dummyBin.path),
                )
                NcnnBackend.createNetLoadDiagnostic(
                    paramFile.path,
                    dummyBin.path,
                    numThreads = 0,
                    fp16Storage = true,
                    fp16Arith = true,
                    useEx = false,
                    disableWinograd = false,
                ).use { diagnosticNet ->
                    val report = diagnosticNet.loadReport
                    assertFalse("$label must not load", report.loaded)
                    assertTrue("$label must fail param phase", report.paramResult != 0)
                    assertEquals(
                        "$label must skip load_model",
                        NcnnLoadReport.MODEL_RESULT_SKIPPED,
                        report.modelResult,
                    )
                    assertTrue(
                        "$label must not record AFTER_LOAD_MODEL",
                        report.snapshots.none { it.stage == NcnnLoadStage.AFTER_LOAD_MODEL },
                    )
                }
            }

            // 1. Binary NUL byte inside .param.
            val nulParam = File(dir, "nul.param").apply {
                writeBytes("7767517\n2 2\n\u0000".toByteArray(Charsets.UTF_8))
            }
            assertRejectedBeforeLoadModel("nul-byte param", nulParam)

            // 2. Extreme layer/blob dimensions.
            val extremeDimsParam = File(dir, "extreme_dims.param").apply {
                writeText("7767517\n2147483647 2147483647\nInput input 0 1 in0\n")
            }
            assertRejectedBeforeLoadModel("extreme-dimensions param", extremeDimsParam)

            // 3. Wrong magic number.
            val wrongMagicParam = File(dir, "wrong_magic.param").apply {
                writeText("9999999\n2 2\nInput input 0 1 in0\nReLU relu 1 1 in0 out0 0=0\n")
            }
            assertRejectedBeforeLoadModel("wrong-magic param", wrongMagicParam)

            // 4. Overlong single line (> 65536 bytes).
            val overlongLineParam = File(dir, "overlong_line.param").apply {
                writeText(
                    "7767517\n2 2\nInput input 0 1 in0\n" +
                        "ReLU " + "a".repeat(65_600) + " 1 1 in0 out0 0=0\n",
                )
            }
            assertRejectedBeforeLoadModel("overlong-line param", overlongLineParam)

            // 5. Symlinked .param pointing to a valid model.
            val (validParam, _) = writeTinyReluModel(dir, "symlink_target")
            val symlinkParam = File(dir, "symlink.param")
            Os.symlink(validParam.path, symlinkParam.path)
            assertRejectedBeforeLoadModel("symlinked param", symlinkParam)
        }
    }

    private fun concurrentClose(owner: AutoCloseable, threads: Int) {
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failure = AtomicReference<Throwable?>()
        try {
            repeat(threads) {
                pool.execute {
                    try {
                        start.await(5, TimeUnit.SECONDS)
                        owner.close()
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
            }
            start.countDown()
            assertTrue("Concurrent close timed out", done.await(15, TimeUnit.SECONDS))
            failure.get()?.let { throw AssertionError("Concurrent close failed", it) }
        } finally {
            pool.shutdownNow()
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    private fun writeTinyReluModel(dir: File, stem: String): Pair<File, File> {
        val param = File(dir, "$stem.param").apply {
            writeText("7767517\n2 2\nInput input 0 1 in0\nReLU relu 1 1 in0 out0 0=0\n")
        }
        val bin = File(dir, "$stem.bin").apply { writeBytes(ByteArray(0)) }
        return param to bin
    }

    private fun writeTinyDetectorModel(dir: File, stem: String): Pair<File, File> {
        val param = File(dir, "$stem.param").apply {
            writeText(
                "7767517\n4 5\n" +
                    "Input input 0 1 in0\n" +
                    "Split branches 1 2 in0 db_in mask_in\n" +
                    "Convolution db 1 1 db_in out0 0=2 1=1 5=0 6=6\n" +
                    "Convolution mask 1 1 mask_in out1 0=1 1=1 5=0 6=3\n",
            )
        }
        val bin = File(dir, "$stem.bin").apply {
            writeBytes(
                ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                    putInt(0)
                    repeat(6) { putFloat(0f) }
                    putInt(0)
                    repeat(3) { putFloat(0f) }
                }.array(),
            )
        }
        return param to bin
    }

    private fun withTempDir(block: (File) -> Unit) {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.canonicalFile
        val dir = File(cache, "engine-jni-security-${UUID.randomUUID()}")
        check(!dir.exists() && dir.mkdir()) { "Failed to create temporary fixture directory" }
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }
}
