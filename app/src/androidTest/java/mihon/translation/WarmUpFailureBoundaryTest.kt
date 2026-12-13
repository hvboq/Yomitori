package mihon.translation

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.crash.TraceLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.Detector
import li.joye.yakuyomi.engine.DetectorConfig
import li.joye.yakuyomi.engine.EngineTrace
import li.joye.yakuyomi.engine.Inpainter
import li.joye.yakuyomi.engine.InpainterConfig
import li.joye.yakuyomi.engine.InternalEngineApi
import li.joye.yakuyomi.engine.NcnnBackend
import li.joye.yakuyomi.engine.Ocr
import li.joye.yakuyomi.engine.OcrConfig
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.UUID

/** Tiny loaded Nets for native warm-up shape/error contracts, not OCR quality or page translation. */
@OptIn(InternalEngineApi::class)
@RunWith(AndroidJUnit4::class)
class WarmUpFailureBoundaryTest {
    @Test(timeout = 120_000)
    fun nativeWarmUpReportsInvalidModelIoInsteadOfReturningNormally(): Unit = runBlocking {
        var observations = emptyList<WarmUpObservation>()
        warmUpFailureAudit(
            "nativeWarmUpReportsInvalidModelIoInsteadOfReturningNormally",
            native = true,
            verify = {
                assertEquals("WARM_UP_THREE_NATIVE_COMPONENT_OBSERVATIONS", 3, observations.size)
                assertTrue(
                    "WARM_UP_NATIVE_FAILURE_MUST_NOT_RETURN_NORMALLY",
                    observations.all { it.warmUpThrewComponentIoFailure },
                )
            },
        ) { context, report ->
            observations = observeNativeWarmUps(context, report)
        }
    }

    @Test(timeout = 120_000)
    fun detectorWarmUpRunsOneBoundedNativeForwardWithoutResizingPages(): Unit = runBlocking {
        warmUpFailureAudit(
            "detectorWarmUpRunsOneBoundedNativeForwardWithoutResizingPages",
            native = true,
            verify = { report ->
                assertTrue("BOUNDED_WARM_UP_RAW_256_CONTROL", report.getBoolean("raw256ControlPassed"))
                assertTrue("BOUNDED_WARM_UP_RAW_1024_CONTROL", report.getBoolean("raw1024ControlPassed"))
                assertEquals(
                    "BOUNDED_WARM_UP_NATIVE_FORWARD_REQUIRED",
                    1,
                    report.getInt("observedWarmUpNativeForwardCount"),
                )
                assertTrue(
                    "BOUNDED_WARM_UP_PAGE_CONFIGURATION_UNCHANGED",
                    report.getBoolean("ordinaryDetectorControlPassed"),
                )
                assertEquals(
                    "BOUNDED_WARM_UP_ORDINARY_NATIVE_FORWARD_REQUIRED",
                    1,
                    report.getInt("observedOrdinaryNativeForwardCount"),
                )
                assertEquals("BOUNDED_WARM_UP_TWO_TRACE_SCOPES", 2, report.getInt("traceObserverInstallations"))
                assertTrue("BOUNDED_WARM_UP_TRACE_RESTORED", report.getBoolean("traceObserverRestored"))
            },
        ) { context, report ->
            observeBoundedDetectorWarmUp(context, report)
        }
    }

    private suspend fun observeBoundedDetectorWarmUp(context: Context, report: JSONObject) {
        report.put("tinySyntheticModel", true).put("realNcnnComponents", true)
            .put("fullOcrModelOrQualityValidated", false).put("actualPageTranslation", false)
            .put("actualActivity", false).put("externalNetworkRequests", 0).put("translationServerRequests", 0)
            .put("imageDownloads", 0).put("preferenceWrites", 0).put("nativeForwardTotalCounted", false)
            .put("nativeAllocatorReleaseMeasured", false).put("ownedNativeHandlesClosed", false)
            .put("ownedFilesRemoved", false).put("detectorConfigurationSize", 1024)
            .put("tinyModelLayers", 4).put("tinyModelBlobs", 5).put("tinyModelWeightBytes", 44)
            .put("traceObserverInstallations", 0).put("traceObserverRestored", true)
        val originalSink = EngineTrace.sink
        var root: File? = null
        var ownedDetector: Detector? = null
        var controlDetector: Detector? = null
        var failure: Throwable? = null
        try {
            check(originalSink == null && !TraceLog.isEnabled)
            val cache = context.cacheDir.canonicalFile
            val candidate = File(cache, "warmup-failure-${UUID.randomUUID()}")
            check(!candidate.exists() && candidate.mkdir())
            root = candidate
            requireOwnedRoot(candidate, cache)
            check(candidate.listFiles()?.isEmpty() == true)
            val param = File(candidate, "bounded.param")
            val bin = File(candidate, "bounded.bin")
            check(!param.exists() && !bin.exists())
            // Dynamic spatial input: the two zero 1x1 heads preserve either tested canvas.
            // Both raw controls must return the exact shape and overwrite every NaN output.
            param.writeText(
                "7767517\n4 5\n" +
                    "Input input 0 1 in0\n" +
                    "Split branches 1 2 in0 db_in mask_in\n" +
                    "Convolution db 1 1 db_in out0 0=2 1=1 5=0 6=6\n" +
                    "Convolution mask 1 1 mask_in out1 0=1 1=1 5=0 6=3\n",
            )
            bin.writeBytes(
                ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                    putInt(0) // float32 tag, followed by six detector-head weights
                    repeat(6) { putFloat(0f) }
                    putInt(0) // float32 tag, followed by three mask-head weights
                    repeat(3) { putFloat(0f) }
                }.array(),
            )
            val control = Detector(param.path, DetectorConfig(dbnetInputSize = 1024)).also { controlDetector = it }
            control.use { model ->
                val controlHandle = handle(model)
                assertTrue("BOUNDED_WARM_UP_CONTROL_HANDLE_LOADED", controlHandle != 0L)
                report.put("explicitRawBackendControls", 1)
                val raw256 = boundedRawDetectorControl(controlHandle, 256)
                report.put("raw256ControlPassed", true).put("raw256ControlCode", raw256)
                report.put("explicitRawBackendControls", 2)
                val raw1024 = boundedRawDetectorControl(controlHandle, 1024)
                report.put("raw1024ControlPassed", true).put("raw1024ControlCode", raw1024)
            }
            assertEquals("BOUNDED_WARM_UP_CONTROL_NET_CLOSED_BEFORE_FRESH_NET", 0L, handle(control))
            report.put("controlNetClosedBeforeWarmNetConstruction", true)
            val detector = Detector(param.path, DetectorConfig(dbnetInputSize = 1024)).also { ownedDetector = it }
            val initialHandle = handle(detector)
            assertTrue("BOUNDED_WARM_UP_FRESH_NATIVE_HANDLE_LOADED", initialHandle != 0L)
            report.put("constructedComponentCount", 2).put("warmNetHasNoEarlierExplicitForward", true)

            val warmProbe = BoundedDetectorForwardTrace(256)
            report.put("componentWarmUpCalls", 1)
            withBoundedDetectorTrace(warmProbe, report, "warmUp") { detector.warmUp() }
            warmProbe.verify(report, "warmUp", "observedWarmUpNativeForwardCount")
            assertEquals("BOUNDED_WARM_UP_MUST_KEEP_ITS_NET", initialHandle, handle(detector))
            report.put("sameHandleAfterWarmUp", true)
                .put("warmUpNativeInputWidth", 256).put("warmUpNativeInputHeight", 256)

            val blank = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { density = 177 }
            try {
                val before = IntArray(blank.width * blank.height).also {
                    blank.getPixels(it, 0, blank.width, 0, 0, blank.width, blank.height)
                }
                val originalDensity = blank.density
                verifyOrdinaryDetectorPreprocessing(blank)
                val pageProbe = BoundedDetectorForwardTrace(1024)
                report.put("publicDetectorControlCalls", 1)
                val detection = withBoundedDetectorTrace(pageProbe, report, "ordinaryDetector") {
                    detector.detect(blank)
                }
                try {
                    pageProbe.verify(report, "ordinaryDetector", "observedOrdinaryNativeForwardCount")
                    assertEquals("BOUNDED_WARM_UP_ORDINARY_MASK_WIDTH", blank.width, detection.textMask.width)
                    assertEquals("BOUNDED_WARM_UP_ORDINARY_MASK_HEIGHT", blank.height, detection.textMask.height)
                    assertTrue("BOUNDED_WARM_UP_ORDINARY_MASK_ALIVE", !detection.textMask.isRecycled)
                    assertEquals("BOUNDED_WARM_UP_ORDINARY_MUST_KEEP_ITS_NET", initialHandle, handle(detector))
                    val after = IntArray(before.size).also {
                        blank.getPixels(it, 0, blank.width, 0, 0, blank.width, blank.height)
                    }
                    assertTrue("BOUNDED_WARM_UP_BORROWED_BITMAP_PIXELS_UNCHANGED", before.contentEquals(after))
                    assertEquals("BOUNDED_WARM_UP_BORROWED_BITMAP_DENSITY_UNCHANGED", originalDensity, blank.density)
                    assertTrue("BOUNDED_WARM_UP_BORROWED_BITMAP_ALIVE", !blank.isRecycled)
                    report.put("ordinaryDetectorControlPassed", true).put("ordinaryPreprocessWidth", 1024)
                        .put("ordinaryPreprocessHeight", 1024).put("ordinaryMaskWidth", detection.textMask.width)
                        .put("ordinaryMaskHeight", detection.textMask.height).put("borrowedBitmapUnchanged", true)
                } finally {
                    detection.textMask.recycle()
                    report.put("ordinaryOwnedMaskRecycled", detection.textMask.isRecycled)
                }
            } finally {
                blank.recycle()
            }
        } catch (error: Throwable) {
            failure = error
        } finally {
            withContext(NonCancellable) {
                var cleanupFailure: Throwable? = null
                suspend fun cleanup(action: suspend () -> Unit) {
                    try {
                        action()
                    } catch (error: Throwable) {
                        cleanupFailure = warmUpCombineFailure(cleanupFailure, error)
                    }
                }
                cleanup {
                    val traceRestored = report.getBoolean("traceObserverRestored") &&
                        EngineTrace.sink === originalSink && !TraceLog.isEnabled
                    report.put("traceObserverRestored", traceRestored)
                    check(traceRestored) { "BOUNDED_WARM_UP_TRACE_NOT_RESTORED" }
                }
                cleanup {
                    ownedDetector?.let { detector ->
                        detector.close()
                        assertEquals("BOUNDED_WARM_UP_HANDLE_CLOSED", 0L, handle(detector))
                    }
                    controlDetector?.let { detector ->
                        detector.close()
                        assertEquals("BOUNDED_WARM_UP_CONTROL_HANDLE_CLOSED", 0L, handle(detector))
                    }
                    report.put("ownedNativeHandlesClosed", true)
                }
                cleanup {
                    check(report.getBoolean("ownedNativeHandlesClosed")) {
                        "BOUNDED_WARM_UP_CLOSED_HANDLES_REQUIRED_BEFORE_FILE_REMOVAL"
                    }
                    root?.let { directory ->
                        requireOwnedRoot(directory, context.cacheDir.canonicalFile)
                        val files = requireNotNull(directory.listFiles())
                        check(files.all { it.name in setOf("bounded.param", "bounded.bin") })
                        for (file in files) {
                            check(file.isFile && !Files.isSymbolicLink(file.toPath()))
                            check(file.canonicalFile.parentFile == directory.canonicalFile && file.delete())
                        }
                        check(directory.listFiles()?.isEmpty() == true && directory.delete())
                    }
                    report.put("ownedFilesRemoved", true)
                }
                cleanupFailure?.let { failure = warmUpCombineFailure(failure, it) }
                report.put("ownedResourcesReleased", cleanupFailure == null)
            }
        }
        failure?.let { throw it }
    }

    private fun boundedRawDetectorControl(handle: Long, side: Int): Int {
        val area = side * side
        val db = FloatArray(2 * area) { Float.NaN }
        val mask = FloatArray(area) { Float.NaN }
        val result = NcnnBackend.detectDbnet(handle, FloatArray(3 * area) { 1f }, side, side, db, mask)
        assertEquals("BOUNDED_WARM_UP_RAW_OUTPUT_SHAPE", side * 10000 + side, result)
        assertTrue("BOUNDED_WARM_UP_RAW_DB_OUTPUT_FILLED", db.all { it == 0f })
        assertTrue("BOUNDED_WARM_UP_RAW_MASK_OUTPUT_FILLED", mask.all { it == 0f })
        return result
    }

    private fun verifyOrdinaryDetectorPreprocessing(blank: Bitmap) {
        val input = Detector.preprocess(blank, size = 1024)
        assertEquals("BOUNDED_WARM_UP_PAGE_PREPROCESS_WIDTH", 1024, input.w)
        assertEquals("BOUNDED_WARM_UP_PAGE_PREPROCESS_HEIGHT", 1024, input.h)
        assertEquals("BOUNDED_WARM_UP_PAGE_PREPROCESS_VALUES", 3 * 1024 * 1024, input.chw.size)
        assertTrue(
            "BOUNDED_WARM_UP_FORMER_BLANK_IS_NORMALIZED_WHITE",
            input.chw.all {
                it.toRawBits() == 1f.toRawBits()
            },
        )
    }

    private fun <T> withBoundedDetectorTrace(
        probe: BoundedDetectorForwardTrace,
        report: JSONObject,
        prefix: String,
        action: () -> T,
    ): T {
        val previousSink = EngineTrace.sink
        check(previousSink == null && !TraceLog.isEnabled)
        EngineTrace.sink = probe.sink
        try {
            report.put("traceObserverInstallations", report.getInt("traceObserverInstallations") + 1)
            return action()
        } finally {
            val observerOwned = EngineTrace.sink === probe.sink
            // Never overwrite a different owner if unexpected code replaced this sink.
            if (observerOwned) EngineTrace.sink = previousSink
            val restored = observerOwned && EngineTrace.sink === previousSink
            report.put("${prefix}TraceObserverOwnedBeforeRestore", observerOwned)
                .put("${prefix}TraceObserverRestored", restored)
                .put("traceObserverRestored", report.getBoolean("traceObserverRestored") && restored)
        }
    }

    /** Bounded numeric observations only: the callback never throws or starts other work. */
    private class BoundedDetectorForwardTrace(private val side: Int) {
        private val events = mutableListOf<Int>()
        private var overflow = false
        val sink: (String) -> Unit = { message ->
            val event = when (message) {
                "ncnn.detectDbnet.enter ${side}x$side" -> 1
                "ncnn.detectDbnet.call ${side}x$side" -> 2
                "ncnn.detectDbnet.exit rc=${side * 10000 + side}" -> 3
                else -> 4
            }
            synchronized(events) {
                if (events.size < 4) events += event else overflow = true
            }
        }

        fun verify(report: JSONObject, prefix: String, nativeCountKey: String) {
            val (observed, overflowed) = synchronized(events) { events.toList() to overflow }
            report.put("${prefix}TraceEventCodes", JSONArray(observed)).put("${prefix}TraceOverflow", overflowed)
                .put(nativeCountKey, observed.count { it == 2 })
            assertTrue("BOUNDED_WARM_UP_TRACE_OWNERSHIP", report.getBoolean("${prefix}TraceObserverRestored"))
            assertTrue("BOUNDED_WARM_UP_TRACE_MUST_BE_BOUNDED", !overflowed)
            assertEquals("BOUNDED_WARM_UP_MUST_ENTER_CALL_AND_RETURN_ONCE", listOf(1, 2, 3), observed)
        }
    }

    private suspend fun observeNativeWarmUps(context: Context, report: JSONObject): List<WarmUpObservation> {
        report.put("tinySyntheticModel", true).put("realNcnnComponents", true)
            .put("fullOcrModelOrQualityValidated", false).put("actualPageTranslation", false)
            .put("actualActivity", false).put("externalNetworkRequests", 0).put("translationServerRequests", 0)
            .put("imageDownloads", 0).put("preferenceWrites", 0).put("nativeForwardTotalCounted", false)
            .put("internalWarmUpBitmapReleaseMeasured", false).put("nativeAllocatorReleaseMeasured", false)
            .put("ownedNativeHandlesClosed", false).put("ownedFilesRemoved", false)
        val owned = mutableListOf<AutoCloseable>()
        val observations = mutableListOf<WarmUpObservation>()
        var root: File? = null
        var failure: Throwable? = null
        var controls = 0
        var warmUps = 0
        try {
            val cache = context.cacheDir.canonicalFile
            val candidate = File(cache, "warmup-failure-${UUID.randomUUID()}")
            check(!candidate.exists() && candidate.mkdir())
            root = candidate
            requireOwnedRoot(candidate, cache)
            check(candidate.listFiles()?.isEmpty() == true)
            val param = File(candidate, "relu.param")
            val bin = File(candidate, "relu.bin")
            check(!param.exists() && !bin.exists())
            param.writeText("7767517\n2 2\nInput input 0 1 in0\nReLU relu 1 1 in0 out0 0=0\n")
            bin.writeBytes(byteArrayOf())

            val detector = Detector(param.path, DetectorConfig(dbnetInputSize = 64)).also(owned::add)
            val ocr = Ocr(
                param.path,
                listOf("", "a"),
                OcrConfig(ncnnMixed = false, ncnnFp16Storage = false, ncnnFp16Arith = false),
            ).also(owned::add)
            val inpainter = Inpainter(param.path, InpainterConfig(method = "aot", tileSize = 16)).also(owned::add)
            assertTrue("WARM_UP_TINY_NETS_LOADED_BEFORE_INFERENCE", owned.all { handle(it) != 0L })
            report.put("constructedComponentCount", owned.size).put("allNativeHandlesLoadedBeforeCalls", true)

            val cases = listOf(
                ComponentCase("detector", { detectorControl(detector) }, detector::warmUp),
                ComponentCase("ocr", { ocrControl(ocr) }, ocr::warmUp),
                ComponentCase("inpainter", { inpainterControl(inpainter) }, inpainter::warmUp),
            )
            for (case in cases) {
                controls++
                val controlFailure = observeFailure(case.control)
                preserveUnexpectedSignal(controlFailure)
                val controlIsNativeIoFailure = isComponentIoFailure(case.component, controlFailure)
                assertTrue("WARM_UP_NATIVE_CONTROL_MUST_FAIL_WITH_COMPONENT_IO_ERROR", controlIsNativeIoFailure)
                warmUps++
                val warmUpFailure = observeFailure(case.warmUp)
                preserveUnexpectedSignal(warmUpFailure)
                observations += WarmUpObservation(
                    case.component,
                    requireNotNull(controlFailure).javaClass.simpleName,
                    warmUpFailure?.javaClass?.simpleName,
                    isComponentIoFailure(case.component, warmUpFailure),
                )
            }
        } catch (error: Throwable) {
            failure = error
        } finally {
            withContext(NonCancellable) {
                var cleanupFailure: Throwable? = null
                suspend fun cleanup(action: suspend () -> Unit) {
                    try {
                        action()
                    } catch (error: Throwable) {
                        cleanupFailure = warmUpCombineFailure(cleanupFailure, error)
                    }
                }
                for (model in owned.asReversed()) {
                    cleanup {
                        model.close()
                        assertEquals("WARM_UP_OWNED_HANDLE_CLOSED", 0L, handle(model))
                    }
                }
                cleanup {
                    assertTrue("WARM_UP_ALL_OWNED_HANDLES_CLOSED", owned.all { handle(it) == 0L })
                    report.put("closedComponentCount", owned.size).put("ownedNativeHandlesClosed", true)
                }
                cleanup {
                    root?.let { directory ->
                        requireOwnedRoot(directory, context.cacheDir.canonicalFile)
                        val files = requireNotNull(directory.listFiles())
                        check(files.all { it.name in setOf("relu.param", "relu.bin") })
                        for (file in files) {
                            check(file.isFile && !Files.isSymbolicLink(file.toPath()))
                            check(file.canonicalFile.parentFile == directory.canonicalFile && file.delete())
                        }
                        check(directory.listFiles()?.isEmpty() == true && directory.delete())
                    }
                    report.put("ownedFilesRemoved", true)
                }
                cleanupFailure?.let { failure = warmUpCombineFailure(failure, it) }
                report.put("ownedResourcesReleased", cleanupFailure == null)
            }
        }
        report.put("componentInferenceControlCalls", controls).put("componentWarmUpCalls", warmUps)
            .put("observations", JSONArray(observations.map { it.json() }))
        failure?.let { throw it }
        return observations
    }

    private data class ComponentCase(val component: String, val control: () -> Unit, val warmUp: () -> Unit)

    private data class WarmUpObservation(
        val component: String,
        val controlFailureClass: String,
        val warmUpFailureClass: String?,
        val warmUpThrewComponentIoFailure: Boolean,
    ) {
        fun json() = JSONObject().put("component", component).put("controlFailureClass", controlFailureClass)
            .put("warmUpFailureClass", warmUpFailureClass ?: JSONObject.NULL)
            .put("warmUpThrew", warmUpFailureClass != null)
            .put("warmUpThrewComponentIoFailure", warmUpThrewComponentIoFailure)
    }

    private fun detectorControl(detector: Detector) {
        val blank = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        try {
            detector.detect(blank).textMask.recycle()
        } finally {
            blank.recycle()
        }
    }

    private fun ocrControl(ocr: Ocr) {
        val strip = Bitmap.createBitmap(160, 48, Bitmap.Config.ARGB_8888)
        try {
            val prepare = Ocr::class.java.getDeclaredMethod("stripToChw", Bitmap::class.java)
                .apply { isAccessible = true }
            val input = checkNotNull(invokeModelMethod { prepare.invoke(ocr, strip) })
            val infer = Ocr::class.java.getDeclaredMethod("infer", input.javaClass).apply { isAccessible = true }
            invokeModelMethod { infer.invoke(ocr, input) }
        } finally {
            strip.recycle()
        }
    }

    private fun inpainterControl(inpainter: Inpainter) {
        val page = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        try {
            val mask = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            try {
                val infer = Inpainter::class.java.getDeclaredMethod(
                    "runWholeAot",
                    Bitmap::class.java,
                    Bitmap::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                ).apply { isAccessible = true }
                (invokeModelMethod { infer.invoke(inpainter, page, mask, 64, 64) } as? Bitmap)?.recycle()
            } finally {
                mask.recycle()
            }
        } finally {
            page.recycle()
        }
    }

    private fun invokeModelMethod(block: () -> Any?): Any? = try {
        block()
    } catch (wrapped: InvocationTargetException) {
        throw checkNotNull(wrapped.targetException)
    }

    private fun observeFailure(block: () -> Unit): Throwable? = try {
        block()
        null
    } catch (error: Throwable) {
        error
    }

    private fun isComponentIoFailure(component: String, error: Throwable?): Boolean =
        error is IllegalStateException && when (component) {
            "detector" -> error.message?.startsWith("DBNet") == true ||
                error.message?.startsWith("NCNN DBNet") == true
            "ocr" -> error.message?.startsWith("NCNN OCR") == true
            "inpainter" -> error.message?.startsWith("NCNN AOT") == true
            else -> false
        }

    private fun preserveUnexpectedSignal(error: Throwable?) {
        if (error is CancellationException || (error != null && error !is Exception)) throw error
    }

    private fun handle(model: AutoCloseable): Long = model.javaClass.getDeclaredField("ncnnHandle")
        .apply { isAccessible = true }.getLong(model)

    private fun requireOwnedRoot(root: File, cache: File) {
        check(root.name.matches(Regex("warmup-failure-[0-9a-f-]{36}")))
        check(root.isDirectory && !Files.isSymbolicLink(root.toPath()) && root.canonicalFile.parentFile == cache)
    }
}

/** Shared scripted/native warm-up audit; never exports preference bytes or changes user settings. */
@OptIn(InternalEngineApi::class)
internal suspend fun warmUpFailureAudit(
    method: String,
    native: Boolean,
    verify: (JSONObject) -> Unit = {},
    block: suspend (Context, JSONObject) -> Unit,
) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context = instrumentation.targetContext
    check(context.packageName == "app.yomitori.yakuyomi.audit") { "WARM_UP_FAILURE_AUDIT_PACKAGE_REQUIRED" }
    check(InstrumentationRegistry.getArguments().getString("warmUpFailureAudit") == "true") {
        "WARM_UP_FAILURE_EXPLICIT_OPT_IN_REQUIRED"
    }
    if (native) {
        check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS) { "WARM_UP_FAILURE_ARM64_REQUIRED" }
        check(NcnnBackend.available) { "WARM_UP_FAILURE_NCNN_REQUIRED" }
    }
    NativeDiagnosticIdleGuard.requireIdle(context)
    check(!TraceLog.isEnabled && EngineTrace.sink == null) { "WARM_UP_FAILURE_GLOBAL_TRACE_MUST_BE_DISABLED" }
    val before = warmUpStablePreferences(context)
    val report = JSONObject().put("schemaVersion", 1).put("testMethod", method)
        .put("nativeSessionConstruction", native).put("rawPreferenceContentsExported", false)
        .put("existingPreferenceFileCount", before.size).put("existingRawPreferencesExact", false)
        .put("fixtureCleanupPassed", false).put("ownedResourcesReleased", false)
        .put("terminal", false).put("passed", false)
    var failure: Throwable? = null
    try {
        block(context, report)
    } catch (error: Throwable) {
        failure = error
    } finally {
        withContext(NonCancellable) {
            var cleanupFailure: Throwable? = null
            suspend fun cleanup(action: suspend () -> Unit) {
                try {
                    action()
                } catch (error: Throwable) {
                    cleanupFailure = warmUpCombineFailure(cleanupFailure, error)
                }
            }
            cleanup {
                val after = warmUpStablePreferences(context)
                try {
                    assertTrue("WARM_UP_ORIGINAL_PREF_INVENTORY", before.keys == after.keys)
                    before.forEach { (name, bytes) ->
                        assertTrue("WARM_UP_ORIGINAL_PREF_BYTES", bytes.contentEquals(after.getValue(name)))
                    }
                    report.put("existingRawPreferencesExact", true)
                } finally {
                    warmUpWipe(after)
                }
            }
            cleanup {
                NativeDiagnosticIdleGuard.requireIdle(context)
                report.put("nativeAndDefaultManagersIdleAfterCleanup", true)
                check(report.getBoolean("ownedResourcesReleased")) { "WARM_UP_OWNED_RESOURCES_MUST_BE_RELEASED" }
            }
            cleanupFailure?.let { failure = warmUpCombineFailure(failure, it) }
            report.put("fixtureCleanupPassed", cleanupFailure == null)
        }
        warmUpWipe(before)
    }
    if (failure == null) {
        try {
            verify(report)
        } catch (error: Throwable) {
            failure = error
        }
    }
    report.put("terminal", true).put("passed", failure == null)
    failure?.let { report.put("failureClass", it.javaClass.simpleName) }
    try {
        instrumentation.sendStatus(2, Bundle().apply { putString("warmUpFailureEvidence", report.toString()) })
    } catch (reporting: Throwable) {
        failure = warmUpCombineFailure(failure, reporting)
    }
    failure?.let { throw it }
}

private fun warmUpCombineFailure(original: Throwable?, next: Throwable): Throwable =
    original?.apply { if (next !== this) addSuppressed(next) } ?: next

private suspend fun warmUpStablePreferences(context: Context): Map<String, ByteArray> = withTimeout(10_000) {
    var previous = emptyMap<String, ByteArray>()
    var captured = false
    try {
        while (true) {
            val current = warmUpRawPreferences(context)
            if (captured && previous.keys == current.keys &&
                previous.all { (name, bytes) -> bytes.contentEquals(current[name]) }
            ) {
                warmUpWipe(previous)
                return@withTimeout current
            }
            warmUpWipe(previous)
            previous = current
            captured = true
            delay(100)
        }
        @Suppress("UNREACHABLE_CODE")
        error("Unreachable preference capture")
    } finally {
        warmUpWipe(previous)
    }
}

private fun warmUpRawPreferences(context: Context): Map<String, ByteArray> {
    val directory = File(context.applicationInfo.dataDir, "shared_prefs").canonicalFile
    check(directory.isDirectory && !Files.isSymbolicLink(directory.toPath()))
    val entries = requireNotNull(directory.listFiles()).sortedBy { it.name }
    check(entries.size <= 256)
    val result = linkedMapOf<String, ByteArray>()
    try {
        var total = 0
        for (file in entries) {
            check(file.isFile && !Files.isSymbolicLink(file.toPath()) && file.canonicalFile.parentFile == directory)
            val bytes = file.inputStream().use { input ->
                WarmUpPreferenceBytes().use { output ->
                    val buffer = ByteArray(8192)
                    try {
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            check(output.size() + count <= 4 * 1024 * 1024)
                            output.write(buffer, 0, count)
                        }
                        output.toByteArray()
                    } finally {
                        buffer.fill(0)
                        output.wipe()
                    }
                }
            }
            result[file.name] = bytes
            total += bytes.size
            check(total <= 32 * 1024 * 1024)
        }
        check(entries.map { it.name } == requireNotNull(directory.listFiles()).map { it.name }.sorted())
        return result
    } catch (error: Throwable) {
        warmUpWipe(result)
        throw error
    }
}

private fun warmUpWipe(values: Map<String, ByteArray>) = values.values.forEach { it.fill(0) }

private class WarmUpPreferenceBytes : ByteArrayOutputStream() {
    fun wipe() {
        buf.fill(0)
        reset()
    }
}
