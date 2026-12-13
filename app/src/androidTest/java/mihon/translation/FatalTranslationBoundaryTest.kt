package mihon.translation

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.crash.TraceLog
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.Detector
import li.joye.yakuyomi.engine.EngineTrace
import li.joye.yakuyomi.engine.Inpainter
import li.joye.yakuyomi.engine.InpainterConfig
import li.joye.yakuyomi.engine.LlmTranslator
import li.joye.yakuyomi.engine.OcrLineProgress
import li.joye.yakuyomi.engine.OcrRecognizer
import li.joye.yakuyomi.engine.PageAnalysis
import li.joye.yakuyomi.engine.PageProgress
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.Pipeline
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.RegionProgress
import li.joye.yakuyomi.engine.RegionState
import li.joye.yakuyomi.engine.TextLine
import li.joye.yakuyomi.engine.TranslationEngine
import li.joye.yakuyomi.engine.Translator
import li.joye.yakuyomi.engine.TranslatorConfig
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.domain.translation.service.TranslationPreferences
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Public error boundaries only: synthetic throwables, tiny inputs and bounded loopback HTTP. */
@RunWith(AndroidJUnit4::class)
class FatalTranslationBoundaryTest {
    @Test(timeout = 120_000)
    fun llmPostprocessorPreservesFatalAndCancellationIdentityAndOrdinaryFailure(): Unit = runBlocking {
        audit("llmPostprocessorPreservesFatalAndCancellationIdentityAndOrdinaryFailure", native = false) { report ->
            val rows = JSONArray()
            val observations = mutableListOf<BoundaryObservation>()
            for (injected in injectedFailures()) {
                FailureLoopbackServer(200, validResponse = true).use { server ->
                    val calls = AtomicInteger()
                    val translator = LlmTranslator(
                        "",
                        TranslatorConfig(
                            provider = "custom",
                            apiBase = server.url,
                            model = "fatal-boundary-fixture",
                            sampleSource = "",
                            sampleTarget = "",
                        ),
                    ) {
                        calls.incrementAndGet()
                        throw injected
                    }
                    val client = LlmTranslator::class.java.getDeclaredField("client").apply {
                        isAccessible = true
                    }.get(translator) as OkHttpClient
                    try {
                        val observed = observe(injected) { translator.translateDetailed(FAILURE_QUERIES) }
                        observations += observed
                        server.assertRequests(FAILURE_QUERIES)
                        assertEquals("FATAL_LLM_REACHED_REAL_POSTPROCESSOR_ONCE", 1, calls.get())
                        rows.put(observed.json().put("postprocessorCalls", calls.get()).put("physicalPosts", 1))
                    } finally {
                        translator.close()
                        withTimeout(5_000) {
                            while (!client.dispatcher.executorService.isShutdown) delay(10)
                        }
                        assertEquals(0, client.dispatcher.runningCallsCount())
                        assertEquals(0, client.dispatcher.queuedCallsCount())
                        assertEquals(0, client.connectionPool.connectionCount())
                        assertTrue(client.dispatcher.executorService.awaitTermination(5, TimeUnit.SECONDS))
                    }
                }
            }
            report.put("observations", rows).put("httpPosts", observations.size)
                .put("ownedClientsClosedAndExecutorsTerminated", true).put("ownedResourcesReleased", true)
            assertBoundary(observations) { returned ->
                val result = returned as? LlmTranslator.TranslateResult
                result != null && result.error != null && result.translations == FAILURE_QUERIES &&
                    result.raw == null && result.usage == null
            }
        }
    }

    @Test(timeout = 120_000)
    fun pipelineResumePreservesFatalAndCancellationIdentityAndBorrowedInputs(): Unit = runBlocking {
        audit("pipelineResumePreservesFatalAndCancellationIdentityAndBorrowedInputs", native = true) { report ->
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val root = File(context.cacheDir.canonicalFile, "fatal-boundary-${UUID.randomUUID()}")
            check(!root.exists() && root.mkdir() && root.canonicalFile.parentFile == context.cacheDir.canonicalFile)
            val param = File(root, "relu.param")
            val bin = File(root, "relu.bin")
            try {
                param.writeText("7767517\n2 2\nInput input 0 1 in0\nReLU relu 1 1 in0 out0 0=0\n")
                bin.writeBytes(byteArrayOf())
                Detector(param.path).use { detector ->
                    Inpainter(param.path, InpainterConfig(method = "boxfill")).use { inpainter ->
                        val ocrCalls = AtomicInteger()
                        val translatorCalls = AtomicInteger()
                        val ocrClosed = AtomicInteger()
                        var injected: Throwable = AssertionError("Synthetic boundary signal")
                        val ocr = object : OcrRecognizer {
                            override suspend fun recognize(page: Bitmap, lines: List<TextLine>): Set<TextLine> {
                                assertEquals("FATAL_RESUME_REACHES_ONE_UNREAD_LINE", 1, lines.size)
                                ocrCalls.incrementAndGet()
                                throw injected
                            }
                            override fun warmUp() = error("FATAL_RESUME_MUST_NOT_WARM_UP")
                            override fun close() {
                                ocrClosed.incrementAndGet()
                            }
                        }
                        val translator = object : Translator {
                            override suspend fun translate(queries: List<String>): List<String> {
                                translatorCalls.incrementAndGet()
                                error("FATAL_RESUME_MUST_STOP_BEFORE_TRANSLATION")
                            }
                        }
                        val pipeline = Pipeline(detector, ocr, translator, inpainter)
                        val observations = mutableListOf<BoundaryObservation>()
                        try {
                            withInput { source, analysis ->
                                val sourcePixels = source.pixels()
                                val maskPixels = analysis.mask.pixels()
                                for (failure in injectedFailures()) {
                                    injected = failure
                                    val observed = observe(failure) { pipeline.resumePage(source, analysis) }
                                    observations += observed
                                    discardReturnedImage(observed.returned)
                                    assertBorrowedInputs(source, analysis, sourcePixels, maskPixels)
                                }
                            }
                            assertEquals(observations.size, ocrCalls.get())
                            assertEquals(0, translatorCalls.get())
                            report.put("observations", JSONArray(observations.map { it.json() }))
                                .put("ocrCallbacks", ocrCalls.get()).put("translationCalls", 0)
                                .put("borrowedInputsExactAndAlive", true)
                                .put("nativeSessionConstructionOnly", true).put("nativeForwardInvoked", false)
                            assertBoundary(observations) { it is PageResult.Failed }
                        } finally {
                            pipeline.close()
                            assertEquals("FATAL_PIPELINE_CLOSES_OWNED_OCR", 1, ocrClosed.get())
                        }
                    }
                }
            } finally {
                check(param.canonicalFile.parentFile == root && bin.canonicalFile.parentFile == root)
                if (param.exists()) check(param.delete())
                if (bin.exists()) check(bin.delete())
                check(root.listFiles()?.isEmpty() == true && root.delete())
                report.put("ownedTinyModelFilesRemoved", true).put("ownedResourcesReleased", true)
            }
        }
    }

    @Test(timeout = 120_000)
    fun servicePreservesFatalAndCancellationIdentityAndDrainsColdRegistration(): Unit = runBlocking {
        audit("servicePreservesFatalAndCancellationIdentityAndDrainsColdRegistration", native = false) { report ->
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val name = "fatal-boundary-${UUID.randomUUID()}"
            val backing = context.getSharedPreferences(name, Context.MODE_PRIVATE)
            val preferences = TranslationPreferences(AndroidPreferenceStore(context, backing)).apply {
                targetLangName.set("Korean")
            }
            val root = File(context.cacheDir.canonicalFile, "fatal-boundary-${UUID.randomUUID()}")
            check(!root.exists() && root.mkdir() && root.canonicalFile.parentFile == context.cacheDir.canonicalFile)
            val files = File(root, "files").apply { check(mkdir()) }
            val cache = File(root, "cache").apply { check(mkdir()) }
            val serviceContext = object : ContextWrapper(context) {
                override fun getFilesDir(): File = files
                override fun getCacheDir(): File = cache
            }
            val isolatedStorage = StoragePreferences(
                object : FolderProvider {
                    override fun directory(): File = files
                    override fun path(): String = ""
                },
                AndroidPreferenceStore(context, backing),
            )
            val originalStorage = TranslationEngineConfig.storagePreferencesOverride
            val observations = mutableListOf<BoundaryObservation>()
            val fatalFollowups = mutableListOf<Boolean>()
            val rows = JSONArray()
            try {
                TranslationEngineConfig.storagePreferencesOverride = isolatedStorage
                assertSame(isolatedStorage, TranslationEngineConfig.storagePreferences)
                assertEquals("", isolatedStorage.baseStorageDirectory.get())
                assertEquals(null, TranslationEngineConfig.modelsDir(serviceContext))
                assertFalse(TranslationEngineConfig.downloadedDir(serviceContext).exists())
                assertEquals(null, TranslationEngineConfig.resolveModelSet(serviceContext))
                report.put("isolatedModelResolutionUnavailableBeforeCalls", true)
                withInput { source, analysis ->
                    val sourcePixels = source.pixels()
                    val maskPixels = analysis.mask.pixels()
                    for (injected in injectedFailures()) {
                        val calls = AtomicInteger()
                        val closed = AtomicInteger()
                        val engine = object : TranslationEngine {
                            override suspend fun translatePage(page: Bitmap): PageResult {
                                assertSame("FATAL_SERVICE_BORROWS_EXACT_SOURCE", source, page)
                                calls.incrementAndGet()
                                throw injected
                            }
                            override fun warmUp() = error("FATAL_SERVICE_MUST_REUSE_INJECTED_ENGINE")
                            override fun close() {
                                closed.incrementAndGet()
                            }
                        }
                        val service = isolatedService(serviceContext, engine, preferences)
                        try {
                            val observed = observe(injected) { service.translatePage(source, "boxfill") }
                            observations += observed
                            assertEquals("FATAL_SERVICE_CALLS_REAL_ENGINE_ONCE", 1, calls.get())
                            assertEquals(
                                "FATAL_SERVICE_DRAINS_REGISTRATION",
                                0,
                                (field("inFlight").get(service) as AtomicInteger).get(),
                            )
                            assertFalse(
                                "FATAL_SERVICE_NEVER_MARKS_THROWING_COLD_CALL_WARM",
                                field("warmedUp").getBoolean(service),
                            )
                            assertFalse(service.loading.value)
                            assertBorrowedInputs(source, analysis, sourcePixels, maskPixels)
                            val row = observed.json().put("inFlightAfter", 0).put("coldFlagAfter", false)
                            if (injected !is Exception) {
                                val followup = observe(injected) { service.translatePage(source, "boxfill") }
                                val invalidated = followup.thrown == null && followup.returned is PageResult.Failed &&
                                    calls.get() == 1 && closed.get() == 1 && field("engine").get(service) == null &&
                                    (field("inFlight").get(service) as AtomicInteger).get() == 0
                                fatalFollowups += invalidated
                                row.put("fatalFollowupStoppedReusingOldEngine", invalidated)
                                    .put("oldEngineCallsAfterFollowup", calls.get())
                                    .put("oldEngineClosesBeforeShutdown", closed.get())
                                assertBorrowedInputs(source, analysis, sourcePixels, maskPixels)
                            }
                            rows.put(row)
                        } finally {
                            service.shutdown()
                            val scope = field("scope").get(service) as CoroutineScope
                            requireNotNull(scope.coroutineContext[Job]).cancelAndJoin()
                            assertEquals("FATAL_SERVICE_CLOSES_EXACT_ENGINE_ONCE", 1, closed.get())
                        }
                    }
                }
                report.put("observations", rows).put("ownServicesShutdownAndScopesDrained", true)
                    .put("borrowedInputsExactAndAlive", true).put("fatalFollowups", fatalFollowups.size)
                assertBoundary(observations) { it is PageResult.Failed }
                assertEquals("FATAL_SERVICE_RECHECKS_ALL_FATAL_SIGNALS", 4, fatalFollowups.size)
                assertTrue("FATAL_SERVICE_MUST_NOT_REUSE_FATAL_ENGINE", fatalFollowups.all { it })
            } finally {
                assertSame(isolatedStorage, TranslationEngineConfig.storagePreferences)
                TranslationEngineConfig.storagePreferencesOverride = originalStorage
                assertSame(originalStorage, TranslationEngineConfig.storagePreferencesOverride)
                report.put("cachedModelStorageIdentityRestored", true)
                check(backing.edit().clear().commit())
                check(context.deleteSharedPreferences(name))
                check(files.listFiles()?.isEmpty() == true && files.delete())
                check(cache.listFiles()?.isEmpty() == true && cache.delete())
                check(root.listFiles()?.isEmpty() == true && root.delete())
                report.put("ownedPreferenceRemoved", true).put("ownedServiceFilesRemoved", true)
                    .put("ownedResourcesReleased", true)
            }
        }
    }

    private fun injectedFailures(): List<Throwable> = listOf(
        AssertionError("Synthetic boundary signal"),
        LinkageError("Synthetic boundary signal"),
        OutOfMemoryError("Synthetic signal; no large allocation"),
        ThreadDeath(),
        CancellationException("Synthetic boundary cancellation"),
        IllegalStateException("Synthetic ordinary failure"),
    )

    private data class BoundaryObservation(val injected: Throwable, val thrown: Throwable?, val returned: Any?) {
        fun json(): JSONObject = JSONObject().put("kind", injected.javaClass.simpleName)
            .put("sameThrowable", thrown === injected).put("returnedNormally", thrown == null)
    }

    private suspend fun observe(injected: Throwable, block: suspend () -> Any?): BoundaryObservation = try {
        BoundaryObservation(injected, null, block())
    } catch (thrown: Throwable) {
        BoundaryObservation(injected, thrown, null)
    }

    private fun assertBoundary(observations: List<BoundaryObservation>, ordinaryFailure: (Any?) -> Boolean) {
        assertEquals("FATAL_BOUNDARY_ALL_SIX_SIGNALS_OBSERVED", 6, observations.size)
        val mismatches = observations.filter { observed ->
            if (observed.injected !is CancellationException && observed.injected is IllegalStateException) {
                observed.thrown != null || !ordinaryFailure(observed.returned)
            } else {
                observed.thrown !== observed.injected
            }
        }.map { it.injected.javaClass.simpleName }
        assertTrue("FATAL_BOUNDARY_IDENTITY_OR_ORDINARY_FAILURE_MISMATCH: $mismatches", mismatches.isEmpty())
    }

    private fun field(name: String) = TranslationEngineService::class.java.getDeclaredField(name).apply {
        isAccessible = true
    }

    private fun isolatedService(
        context: Context,
        engine: TranslationEngine,
        preferences: TranslationPreferences,
    ): TranslationEngineService {
        val service = TranslationEngineService(context)
        field("translationPreferences").set(service, preferences)
        val signature = TranslationEngineService::class.java.getDeclaredMethod(
            "configSignature",
            String::class.java,
            TranslationPreferences::class.java,
        ).apply { isAccessible = true }.invoke(service, "boxfill", preferences.snapshot()) as String
        field("engine").set(service, engine)
        field("builtSignature").set(service, signature)
        field("warmedUp").setBoolean(service, false)
        @Suppress("UNCHECKED_CAST")
        (field("_warm").get(service) as MutableStateFlow<Boolean>).value = true
        service.onForeground()
        return service
    }

    private suspend fun withInput(block: suspend (Bitmap, PageAnalysis) -> Unit) {
        val source = Bitmap.createBitmap(IntArray(64) { Color.rgb(it * 3, it * 2, it) }, 8, 8, Bitmap.Config.ARGB_8888)
            .apply { density = 320 }
        val mask = Bitmap.createBitmap(
            IntArray(64) {
                if (it % 3 ==
                    0
                ) {
                    Color.WHITE
                } else {
                    Color.BLACK
                }
            },
            8,
            8,
            Bitmap.Config.ARGB_8888,
        )
            .apply { density = 160 }
        val progress = PageProgress(
            8,
            8,
            listOf(
                RegionProgress(
                    0,
                    RegionState.OCR_PENDING,
                    listOf(OcrLineProgress(listOf(Pt(1f, 1f), Pt(6f, 1f), Pt(6f, 6f), Pt(1f, 6f)), 0.9f, "h", "")),
                    "h",
                ),
            ),
        )
        try {
            block(source, PageAnalysis(mask, emptyList(), progress))
        } finally {
            source.recycle()
            mask.recycle()
        }
    }

    private fun assertBorrowedInputs(
        source: Bitmap,
        analysis: PageAnalysis,
        sourcePixels: IntArray,
        maskPixels: IntArray,
    ) {
        assertFalse(source.isRecycled)
        assertFalse(analysis.mask.isRecycled)
        assertEquals(320, source.density)
        assertEquals(160, analysis.mask.density)
        assertArrayEquals(sourcePixels, source.pixels())
        assertArrayEquals(maskPixels, analysis.mask.pixels())
        assertEquals(listOf(0), requireNotNull(analysis.progress).pendingRegionIds)
    }

    private fun Bitmap.pixels() = IntArray(width * height).also { getPixels(it, 0, width, 0, 0, width, height) }

    private fun discardReturnedImage(returned: Any?) {
        when (returned) {
            is PageResult.Translated -> {
                returned.page.recycle()
                returned.analysis?.mask?.recycle()
            }
            is PageResult.Partial -> {
                returned.page.recycle()
                returned.analysis.mask.recycle()
            }
            is PageResult.Skipped -> returned.analysis?.mask?.recycle()
        }
    }

    private suspend fun audit(method: String, native: Boolean, block: suspend (JSONObject) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "FATAL_BOUNDARY_AUDIT_PACKAGE_REQUIRED" }
        check(InstrumentationRegistry.getArguments().getString("fatalTranslationBoundaryAudit") == "true") {
            "FATAL_BOUNDARY_EXPLICIT_OPT_IN_REQUIRED"
        }
        if (native) {
            check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS) {
                "FATAL_BOUNDARY_ARM64_REQUIRED"
            }
        }
        NativeDiagnosticIdleGuard.requireIdle(context)
        check(!TraceLog.isEnabled && EngineTrace.sink == null) { "FATAL_BOUNDARY_GLOBAL_TRACE_MUST_BE_DISABLED" }
        val before = stablePreferences(context)
        val report = JSONObject().put("schemaVersion", 1).put("testMethod", method)
            .put("publicApiInvoked", true).put("nativeSessionConstruction", native)
            .put("externalNetworkUsed", false).put("nativeForwardInvoked", false)
            .put("actualOcrOrTranslationServer", false).put("existingPreferenceFileCount", before.size)
            .put("existingRawPreferencesExact", false).put("fixtureCleanupPassed", false)
            .put("ownedResourcesReleased", false)
            .put("passed", false).put("terminal", false)
        var failure: Throwable? = null
        try {
            block(report)
        } catch (error: Throwable) {
            failure = error
        } finally {
            withContext(NonCancellable) {
                var after = emptyMap<String, ByteArray>()
                try {
                    after = stablePreferences(context)
                    assertEquals("FATAL_EXISTING_PREFERENCE_INVENTORY", before.keys, after.keys)
                    before.forEach { (name, bytes) ->
                        assertArrayEquals("FATAL_EXISTING_PREFERENCE_BYTES", bytes, after[name])
                    }
                    report.put("existingRawPreferencesExact", true)
                    NativeDiagnosticIdleGuard.requireIdle(context)
                    check(report.getBoolean("ownedResourcesReleased")) { "FATAL_OWNED_RESOURCES_MUST_BE_RELEASED" }
                    report.put("fixtureCleanupPassed", true)
                } catch (cleanup: Throwable) {
                    failure = failure?.apply { if (cleanup !== this) addSuppressed(cleanup) } ?: cleanup
                } finally {
                    wipe(before)
                    wipe(after)
                    report.put("terminal", true).put("passed", failure == null)
                    failure?.let { report.put("failureClass", it.javaClass.simpleName) }
                    instrumentation.sendStatus(
                        2,
                        Bundle().apply {
                            putString("fatalTranslationBoundaryEvidence", report.toString())
                        },
                    )
                }
            }
        }
        failure?.let { throw it }
    }

    private suspend fun stablePreferences(context: Context): Map<String, ByteArray> = withTimeout(10_000) {
        var previous = emptyMap<String, ByteArray>()
        var captured = false
        try {
            while (true) {
                val current = rawPreferences(context)
                if (captured && previous.keys == current.keys &&
                    previous.all { (name, bytes) -> bytes.contentEquals(current[name]) }
                ) {
                    wipe(previous)
                    return@withTimeout current
                }
                wipe(previous)
                previous = current
                captured = true
                delay(100)
            }
            @Suppress("UNREACHABLE_CODE")
            error("Unreachable preference capture")
        } finally {
            wipe(previous)
        }
    }

    private fun rawPreferences(context: Context): Map<String, ByteArray> {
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
                    PreferenceBytes().use { output ->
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
            wipe(result)
            throw error
        }
    }

    private fun wipe(values: Map<String, ByteArray>) = values.values.forEach { it.fill(0) }

    private class PreferenceBytes : ByteArrayOutputStream() {
        fun wipe() {
            buf.fill(0)
            reset()
        }
    }
}
