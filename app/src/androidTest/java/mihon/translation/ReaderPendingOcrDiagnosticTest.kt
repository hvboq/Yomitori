package mihon.translation

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.crash.TraceLog
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationStatsStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import li.joye.yakuyomi.engine.AnalysisRgb
import li.joye.yakuyomi.engine.EngineRuntimeDiagnosticsApi
import li.joye.yakuyomi.engine.EngineTrace
import li.joye.yakuyomi.engine.HorizontalOcrContextPolicy
import li.joye.yakuyomi.engine.HorizontalOcrCropPolicy
import li.joye.yakuyomi.engine.InternalEngineApi
import li.joye.yakuyomi.engine.Ocr
import li.joye.yakuyomi.engine.OcrConfig
import li.joye.yakuyomi.engine.OcrRuntimeSnapshot
import li.joye.yakuyomi.engine.OcrSelectionDiagnostics
import li.joye.yakuyomi.engine.PageAnalysis
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.TextLine
import li.joye.yakuyomi.engine.TranslationContext
import li.joye.yakuyomi.engine.TranslationEngine
import li.joye.yakuyomi.engine.TranslatorConfig
import li.joye.yakuyomi.engine.configurationDiagnostics
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.translation.service.TranslationPreferences
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Explicit offline research of one host-bound pending line, not a saved-progress resume or a product
 * polarity fallback. The public PageTranslator decoder lends its actual bitmap to a suspend scripted
 * engine; only a private Ocr runs, once per polarity. A fixed Failed result prevents image replacement
 * or completion. No detector, Pipeline, translator, network client or Activity is constructed here.
 *
 * Host input: cache/reader-pending-ocr-input-<readerPendingOcrRunId>/{spec.json,page.avif}, both mode0600.
 * Required arguments: readerPendingOcrDiagnostic=true, readerPendingOcrRunId=canonical UUID,
 * pendingSpecBytes/Sha256, expectedSdk and expectedDeviceModel. Raw text/geometry/trace is retained
 * only in the bounded0600 private report; instrumentation packets contain counts, hashes and flags.
 * The host verifies the private semantic oracle. Collection success is not OCR-quality success.
 */
@RunWith(AndroidJUnit4::class)
@OptIn(InternalEngineApi::class, EngineRuntimeDiagnosticsApi::class)
class ReaderPendingOcrDiagnosticTest {
    @Test(timeout = 300_000)
    fun comparePendingLineOriginalAndInvertedWithoutTranslation(): Unit = runBlocking(Dispatchers.Default) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = instrumentation.targetContext
        val arguments = InstrumentationRegistry.getArguments()
        check(arguments.getString("readerPendingOcrDiagnostic") == "true") { "EXPLICIT_PENDING_OCR_OPT_IN_REQUIRED" }
        check(target.packageName == AUDIT_PACKAGE && Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS)
        check(arguments.getString("expectedSdk") == Build.VERSION.SDK_INT.toString())
        check(arguments.getString("expectedDeviceModel") == Build.MODEL)
        val runId = checkNotNull(arguments.getString("readerPendingOcrRunId"))
        check(UUID_PATTERN.matches(runId) && UUID.fromString(runId).toString() == runId)
        val specPin = argumentPin(arguments, "pendingSpec", "spec.json", MAX_SPEC_BYTES)
        val report = JSONObject().put("schemaVersion", 1).put("runId", runId)
            .put("collectionComplete", false).put("passed", false)
            .put("scope", "PUBLIC_PAGE_TRANSLATOR_BORROWED_BITMAP_ONE_PENDING_LINE_TWO_POLARITIES")
            .put("pastReaderDecodedPixelsProven", false).put("pastPageConfigurationProven", false)
            .put("pastLoadedModelIdentityProven", false).put("semanticOracleVerifiedByTest", false)
            .put("qualityOrPromotionProven", false).put("productionPolarityPolicyChanged", false)
            .put("lineIndexScope", "RECOGNIZE_CALL_LOCAL_ZERO_NOT_GLOBAL_DETECTOR_INDEX")
            .put("savedProgressResumeExecuted", false).put("readerActivityOrFullWorkflowTested", false)
            .put("inputOriginAuthenticatedByTest", false)
            .put("detectorCallsByTest", 0).put("llmCallsByTest", 0).put("httpCallsByTest", 0)
            .put("globalAppTrafficMeasured", false).put("sharedModelWritesByTest", 0)
            .put("sharedPreferenceWritesByTest", 0).put("successfulRegionsReprocessed", 0)
            .put("inputCleanupOwnedByHost", true).put("reportCleanupOwnedByHost", true)
        val cleanup = JSONObject().put("serviceClosed", false).put("privateOcrClosed", false)
            .put("workRemoved", false).put("inputManifestUnchanged", false).put("modelsUnchanged", false)
            .put("borrowedBitmapMutatedOrRecycled", false).put("sharedIdleAfter", false)
        report.put("cleanup", cleanup)
        var failure: Throwable? = null
        var input: InputSet? = null
        var inputBefore: JSONObject? = null
        var modelBefore: JSONObject? = null
        var work: WorkArea? = null
        var fixture: Fixture? = null
        var owner: Ocr? = null
        var encoded: ByteArray? = null
        var dictionaryBytes: ByteArray? = null
        var dictionary: MutableList<String>? = null
        var diagnostics: OcrSelectionDiagnostics? = null
        try {
            idle(target)
            val imported = InputSet(target, runId, specPin).also { input = it }
            val specBytes = imported.readSpec()
            val spec = try {
                Spec(JSONObject(specBytes.toString(Charsets.UTF_8)), runId)
            } finally {
                specBytes.fill(0)
            }
            imported.bindImage(spec.image)
            inputBefore = imported.verify().also { report.put("inputManifestBefore", it) }
            val bytes = imported.readImage().also { encoded = it }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            check(bounds.outWidth == spec.width && bounds.outHeight == spec.height)
            report.put("platformBoundsMimeType", bounds.outMimeType ?: JSONObject.NULL)
            boundedDimensions(bounds.outWidth, bounds.outHeight)
            val models = modelDirectory(target)
            modelBefore = fingerprintModels(models, spec.modelPins).also { report.put("modelsBefore", it) }
            val alphabet = target.assets.open("models/alphabet-all-v5.txt").use { it.readBytes() }
                .also { dictionaryBytes = it }
            check(alphabet.size.toLong() == spec.alphabet.bytes && sha(alphabet) == spec.alphabet.sha256)
            check(alphabet.size in 1..MAX_ALPHABET_BYTES)
            val words = alphabet.inputStream().bufferedReader().use { it.readLines().toMutableList() }
                .also { dictionary = it }
            check(words.size == 19_264)
            val collector = OcrSelectionDiagnostics(2, 256, captureInputGeometry = true).also { diagnostics = it }
            val ocr = Ocr(File(models, MODEL_NAMES.getValue("baseParam")).path, words, spec.config, collector)
                .also { owner = it }
            val actualRuntime = runtimeJson(ocr.runtimeDiagnostics())
            report.put("actualRuntimeBefore", actualRuntime).put("referenceOcr", spec.reference)
            val runtimeMatch = sameRuntime(spec.reference, actualRuntime)
            report.put("runtimeMatchesReference", runtimeMatch)
            check(runtimeMatch) { "CURRENT_OCR_RUNTIME_REFERENCE_MISMATCH" }
            idle(target)
            ocr.warmUp()
            report.put("privateOcrWarmUpCalls", 1).put("warmUpBeforePublicBusyScope", true)
            val area = WorkArea.create(target, runId).also { work = it }
            val owned = Fixture(target, area).also { fixture = it }
            owned.initialize()
            val pageFile = area.source(spec.image, bytes)
            val polarities = JSONArray()
            report.put("polarities", polarities)
            owned.observe(pageFile) { borrowed ->
                check(borrowed.width == spec.width && borrowed.height == spec.height)
                val before = evidence(borrowed)
                report.put("borrowedBitmapBefore", before)
                recognize(ocr, borrowed, spec, "ORIGINAL", polarities)
                check(sameValue(before, evidence(borrowed))) { "BORROWED_BITMAP_CHANGED_BY_ORIGINAL_OCR" }
                AnalysisRgb.acquire(borrowed).use { analysis ->
                    val analysisBefore = evidence(analysis.bitmap)
                    val inverted = checkNotNull(analysis.bitmap.copy(Bitmap.Config.ARGB_8888, true))
                    try {
                        check(sameValue(metadata(analysis.bitmap), metadata(inverted))) {
                            "INVERTED_COPY_METADATA_MISMATCH"
                        }
                        check(pixelSha(analysis.bitmap, false) == pixelSha(inverted, false)) {
                            "INVERTED_COPY_PIXEL_MISMATCH"
                        }
                        report.put("invertedCopyMetadataAndArgbExact", true)
                        invertOpaque(inverted)
                        report.put("invertedRgbXorReadbackExact", true)
                        report.put("invertedOwnedBitmap", evidence(inverted))
                        recognize(ocr, inverted, spec, "INVERTED", polarities)
                    } finally {
                        inverted.recycle()
                    }
                    check(sameValue(analysisBefore, evidence(analysis.bitmap))) {
                        "BORROWED_ANALYSIS_VIEW_CHANGED_BY_INVERSION"
                    }
                }
                val after = evidence(borrowed)
                report.put("borrowedBitmapAfter", after).put("borrowedInputUnchanged", sameValue(before, after))
                check(sameValue(before, after)) { "BORROWED_BITMAP_CHANGED_DURING_PENDING_DIAGNOSTIC" }
            }
            report.put("publicEntry", owned.observation())
                .put("actualRuntimeAfter", runtimeJson(ocr.runtimeDiagnostics()))
            check(sameValue(actualRuntime, runtimeJson(ocr.runtimeDiagnostics()))) { "PRIVATE_OCR_RUNTIME_CHANGED" }
            val trace = collector.snapshot()
            report.put("traceSummary", snapshotJson(trace)).put("trace", JSONArray(trace.events.map(::eventJson)))
            check(trace.callCount == 2L && trace.lineCount == 2L && trace.recordedLines == 2L)
            check(!trace.truncated && trace.droppedLines == 0L && trace.droppedEvents == 0L)
            check(trace.recordingFailureCount == 0L && trace.events.all { it.errorClass == null })
            check(trace.events.count { it.type == OcrSelectionDiagnostics.EventType.CALL_START } == 2)
            check(trace.events.count { it.type == OcrSelectionDiagnostics.EventType.CALL_END } == 2)
            check(trace.events.count { it.type == OcrSelectionDiagnostics.EventType.LINE_END } == 2)
            check(trace.events.all { it.callOrdinal in 1L..2L && it.lineIndex in -1..0 })
            report.put("collectionComplete", true)
        } catch (caught: Throwable) {
            failure = caught
            report.put("failureClass", caught.javaClass.name)
        } finally {
            withContext(NonCancellable) {
                try {
                    diagnostics?.snapshot()?.let { trace ->
                        report.put("traceSummary", snapshotJson(trace))
                            .put("trace", JSONArray(trace.events.map(::eventJson)))
                    }
                } catch (caught: Throwable) {
                    failure = preserve(failure, caught)
                    cleanup.put("traceSnapshotFailureClass", caught.javaClass.name)
                }
                try {
                    fixture?.close()
                    cleanup.put("serviceClosed", fixture?.closed == true)
                } catch (caught: Throwable) {
                    failure = preserve(failure, caught)
                    cleanup.put("serviceCleanupFailureClass", caught.javaClass.name)
                }
                try {
                    owner?.close()
                    cleanup.put("privateOcrClosed", owner?.let { nativeHandle(it) == 0L } == true)
                } catch (caught: Throwable) {
                    failure = preserve(failure, caught)
                    cleanup.put("ocrCleanupFailureClass", caught.javaClass.name)
                }
                try {
                    input?.let { cleanup.put("inputManifestUnchanged", sameValue(inputBefore, it.verify())) }
                } catch (caught: Throwable) {
                    failure = preserve(failure, caught)
                    cleanup.put("inputCleanupFailureClass", caught.javaClass.name)
                }
                try {
                    modelBefore?.let {
                        val spec = checkNotNull(input).specification()
                        cleanup.put(
                            "modelsUnchanged",
                            sameValue(it, fingerprintModels(modelDirectory(target), spec.modelPins)),
                        )
                    }
                } catch (caught: Throwable) {
                    failure = preserve(failure, caught)
                    cleanup.put("modelCleanupFailureClass", caught.javaClass.name)
                }
                try {
                    work?.cleanup()
                    cleanup.put("workRemoved", work?.absent() == true)
                } catch (caught: Throwable) {
                    failure = preserve(failure, caught)
                    cleanup.put("workCleanupFailureClass", caught.javaClass.name)
                }
                try {
                    idle(target)
                    cleanup.put("sharedIdleAfter", true)
                } catch (caught: Throwable) {
                    failure = preserve(failure, caught)
                    cleanup.put("idleCleanupFailureClass", caught.javaClass.name)
                }
                encoded?.fill(0)
                dictionaryBytes?.fill(0)
                dictionary?.clear()
                report.put("temporaryImportArraysCleared", true)
                val cleaned = listOf(
                    "serviceClosed",
                    "privateOcrClosed",
                    "workRemoved",
                    "inputManifestUnchanged",
                    "modelsUnchanged",
                    "sharedIdleAfter",
                ).all { cleanup.optBoolean(it) }
                report.put("passed", failure == null && report.optBoolean("collectionComplete") && cleaned)
                try {
                    val payload = report.toString().toByteArray(Charsets.UTF_8)
                    try {
                        check(payload.size in 1..MAX_REPORT_BYTES) { "BOUNDED_PENDING_OCR_REPORT_REQUIRED" }
                        val output = File(target.cacheDir.canonicalFile, "reader-pending-ocr-$runId.json")
                        writeExclusive(output, payload)
                        instrumentation.sendStatus(
                            2,
                            Bundle().apply {
                                putString(
                                    "readerPendingOcrEvidence",
                                    JSONObject().put("schemaVersion", 1).put("runId", runId)
                                        .put("passed", report.getBoolean("passed"))
                                        .put("collectionComplete", report.getBoolean("collectionComplete"))
                                        .put("reportBytes", payload.size).put("reportSha256", sha(payload))
                                        .put(
                                            "recognizeCalls",
                                            report.optJSONObject("traceSummary")?.optLong("callCount") ?: 0L,
                                        )
                                        .put("modelOwnersClosed", cleanup.optBoolean("privateOcrClosed"))
                                        .put("ownWorkRemoved", cleanup.optBoolean("workRemoved"))
                                        .put("oracleVerificationOwnedByHost", true).toString(),
                                )
                            },
                        )
                    } finally {
                        payload.fill(0)
                    }
                } catch (caught: Throwable) {
                    failure = preserve(failure, caught)
                }
            }
        }
        failure?.let {
            // Ordinary parser/native messages can contain private input or paths. Keep the
            // original identity through cleanup, then redact only the external JUnit boundary.
            when (it) {
                is CancellationException -> throw it
                is Error -> throw it
                else -> throw AssertionError("PENDING_OCR_DIAGNOSTIC_FAILED_CLASS_${it.javaClass.name}")
            }
        }
        check(report.getBoolean("passed")) { "PENDING_OCR_COLLECTION_OR_CLEANUP_FAILED" }
    }

    private suspend fun recognize(ocr: Ocr, bitmap: Bitmap, spec: Spec, polarity: String, rows: JSONArray) {
        currentCoroutineContext().ensureActive()
        val line = spec.freshLine()
        val before = geometry(line)
        val kept = ocr.recognize(bitmap, listOf(line))
        check(geometry(line) == before && line.score.toRawBits() == spec.scoreBits)
        check(line.direction == spec.direction) { "PENDING_LINE_OCR_DIRECTION_MISMATCH" }
        rows.put(
            JSONObject().put("polarity", polarity).put("text", line.text).put("direction", line.direction)
                .put("intentionallyKept", line in kept).put("geometryAndScoreUnchanged", true),
        )
    }

    private class Spec(json: JSONObject, runId: String) {
        val image: Pin
        val width: Int
        val height: Int
        val reference: JSONObject
        val config: OcrConfig
        val modelPins: Map<String, Pin>
        val alphabet: Pin
        val scoreBits: Int
        val direction: String
        private val quadBits: List<Int>

        init {
            check(
                json.keys().asSequence().toSet() == setOf(
                    "schemaVersion",
                    "runId",
                    "input",
                    "line",
                    "referenceOcr",
                    "modelPins",
                    "alphabetFile",
                ),
            )
            check(json.getInt("schemaVersion") == 1 && json.getString("runId") == runId)
            val source = json.getJSONObject("input")
            check(source.keys().asSequence().toSet() == setOf("file", "bytes", "sha256", "width", "height"))
            check(source.getString("file") == "page.avif")
            image = pinJson(source, "page.avif", MAX_INPUT_BYTES)
            width = source.getInt("width")
            height = source.getInt("height")
            boundedDimensions(width, height)
            val line = json.getJSONObject("line")
            check(line.keys().asSequence().toSet() == setOf("quad", "scoreBits", "direction"))
            check(line.getString("direction") in setOf("HORIZONTAL", "VERTICAL"))
            direction = if (line.getString("direction") == "HORIZONTAL") "h" else "v"
            val quad = line.getJSONArray("quad")
            check(quad.length() == 4)
            quadBits = (0 until 4).flatMap { index ->
                val point = quad.getJSONObject(index)
                check(point.keys().asSequence().toSet() == setOf("xBits", "yBits"))
                listOf(point.getInt("xBits"), point.getInt("yBits"))
            }
            scoreBits = line.getInt("scoreBits")
            check(Float.fromBits(scoreBits).isFinite() && Float.fromBits(scoreBits) in 0f..1f)
            val points = freshLine().quad
            check(points.all { it.x.isFinite() && it.y.isFinite() && it.x in 0f..width.toFloat() })
            check(points.all { it.y in 0f..height.toFloat() })
            check(points.maxOf { it.x } > points.minOf { it.x } && points.maxOf { it.y } > points.minOf { it.y })
            reference = json.getJSONObject("referenceOcr")
            check(
                reference.keys().asSequence().toSet() == setOf(
                    "configuration",
                    "variant",
                    "requestedThreads",
                    "alphabet",
                    "net",
                ),
            )
            config = restoreConfig(reference.getJSONObject("configuration"))
            val models = json.getJSONObject("modelPins")
            check(models.keys().asSequence().toSet() == MODEL_NAMES.keys)
            modelPins = MODEL_NAMES.mapValues { (key, name) ->
                val pin = models.getJSONObject(key)
                check(pin.keys().asSequence().toSet() == setOf("bytes", "sha256"))
                pinJson(pin, name, MAX_MODEL_BYTES)
            }
            val alphabetPin = json.getJSONObject("alphabetFile")
            check(alphabetPin.keys().asSequence().toSet() == setOf("bytes", "sha256"))
            alphabet = pinJson(alphabetPin, "alphabet-all-v5.txt", MAX_ALPHABET_BYTES.toLong())
        }

        fun freshLine(): TextLine = TextLine(
            (0 until 4).map { Pt(Float.fromBits(quadBits[it * 2]), Float.fromBits(quadBits[it * 2 + 1])) },
            Float.fromBits(scoreBits),
        ).also { check(it.text.isEmpty()) }
    }

    // The following fixture owns every service, placeholder and error file it can write. It uses
    // immutable provider prerequisites solely to pass the public entry's configuration checks.
    private class Fixture(target: Context, private val area: WorkArea) {
        private val engine = ObservingEngine()
        private val rawProviderValues = mapOf(
            "translation_provider" to "custom",
            "translation_api_base" to "https://pending-ocr.invalid/v1/",
            "translation_model" to "pending-ocr-observer-only",
        )
        private val store = object : PreferenceStore by InMemoryPreferenceStore(
            rawProviderValues.asSequence().map { (key, value) ->
                InMemoryPreferenceStore.InMemoryPreference(key, value, value)
            },
        ) {
            override fun getAll(): Map<String, *> = rawProviderValues.toMap()
        }
        private val preferences = TranslationPreferences(store)
        private val empty = ReadOnlyEmptyPreferences()
        private val context = object : ContextWrapper(target) {
            override fun getFilesDir(): File = area.files
            override fun getCacheDir(): File = area.root
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = empty
        }
        private var service: TranslationEngineService? = null
        private var translator: PageTranslator? = null
        private var publicObservation: JSONObject? = null
        var closed = false
            private set

        private fun capturedPreferences(): TranslationPreferences {
            check(store.getAll() == rawProviderValues)
            val captured = preferences.snapshot()
            val direct = listOf(preferences.provider, preferences.apiBase, preferences.model)
            val copy = listOf(captured.provider, captured.apiBase, captured.model)
            check(direct.map { it.key() }.toSet() == rawProviderValues.keys)
            for (index in direct.indices) {
                check(direct[index].key() == copy[index].key() && direct[index].isSet() && copy[index].isSet())
                check(direct[index].get() == rawProviderValues[direct[index].key()])
                check(copy[index].get() == direct[index].get())
            }
            check(!TranslationEngineConfig.isProviderBaseMissing(captured) && captured.hasCredentials())
            check(captured.activeApiKey().isBlank())
            return captured
        }

        fun initialize() {
            area.prepare()
            val captured = capturedPreferences()
            check(TranslationEngineConfig.modelsResolvable(context))
            val owned = TranslationEngineService(context).also { service = it }
            serviceField("translationPreferences").set(owned, preferences)
            val signature = TranslationEngineService::class.java.getDeclaredMethod(
                "configSignature",
                String::class.java,
                TranslationPreferences::class.java,
            ).apply { isAccessible = true }
            val value = signature.invoke(owned, METHOD, captured)
            check(value == signature.invoke(owned, METHOD, capturedPreferences()))
            serviceField("builtSignature").set(owned, value)
            serviceField("warmedUp").setBoolean(owned, true)
            serviceField("engine").set(owned, engine)
            translator = PageTranslator(context).also {
                pageField("translationPreferences").set(it, preferences)
                pageField("engineService").set(it, owned)
                pageField("statsStore").set(it, TranslationStatsStore(context))
            }
        }

        suspend fun observe(file: File, callback: suspend (Bitmap) -> Unit) {
            val owned = checkNotNull(service)
            check(serviceField("engine").get(owned) === engine)
            check((serviceField("inFlight").get(owned) as AtomicInteger).get() == 0 && engine.calls == 0)
            var callbackFailure: Throwable? = null
            engine.observer = { bitmap ->
                try {
                    callback(bitmap)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (fatal: Error) {
                    throw fatal
                } catch (caught: Throwable) {
                    callbackFailure = caught
                }
            }
            try {
                val result = checkNotNull(translator).translateSinglePageDetailed(
                    checkNotNull(UniFile.fromFile(file.parentFile)),
                    file.name,
                    METHOD,
                )
                publicObservation = JSONObject().put("entry", "PageTranslator.translateSinglePageDetailed")
                    .put("result", result.result.name).put("displayChanged", result.displayChanged)
                    .put("scriptedPageCalls", engine.calls).put("scriptedResumeCalls", engine.resumeCalls)
                    .put("scriptedWarmUpCalls", engine.warmUpCalls)
                check(result.result == PageTranslator.SinglePageResult.NOT_TRANSLATED && !result.displayChanged)
                check(engine.calls == 1 && engine.resumeCalls == 0 && engine.warmUpCalls == 0)
                callbackFailure?.let { throw it }
            } finally {
                engine.observer = null
            }
        }

        fun observation(): JSONObject = checkNotNull(publicObservation)

        suspend fun close() {
            val owned = service ?: return
            try {
                owned.shutdown()
                check(engine.closeCalls == 1 && empty.editAttempts == 0)
                check((serviceField("inFlight").get(owned) as AtomicInteger).get() == 0)
                closed = true
            } finally {
                val scope = serviceField("scope").get(owned) as CoroutineScope
                checkNotNull(scope.coroutineContext[Job]).cancelAndJoin()
            }
        }
    }

    private class ObservingEngine : TranslationEngine {
        override val translationContext = TranslationContext.fromTranslator(TranslatorConfig(toLangName = "Korean"))
        var observer: (suspend (Bitmap) -> Unit)? = null
        var calls = 0
        var resumeCalls = 0
        var warmUpCalls = 0
        var closeCalls = 0
        override suspend fun translatePage(page: Bitmap): PageResult {
            check(closeCalls == 0)
            calls++
            checkNotNull(observer).invoke(page)
            return PageResult.Failed("Owned pending OCR observation stops before translation")
        }
        override suspend fun resumePage(original: Bitmap, analysis: PageAnalysis): PageResult {
            resumeCalls++
            error("PENDING_DIAGNOSTIC_MUST_NOT_RESUME")
        }
        override fun warmUp() {
            warmUpCalls++
            error("SCRIPTED_ENGINE_MUST_NOT_WARM_UP")
        }
        override fun close() {
            closeCalls++
            check(closeCalls == 1)
            observer = null
        }
    }

    private class ReadOnlyEmptyPreferences : SharedPreferences {
        var editAttempts = 0
        override fun getAll(): MutableMap<String, *> = mutableMapOf<String, Any>()
        override fun getString(key: String?, defValue: String?): String? = defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            defValues?.toMutableSet()
        override fun getInt(key: String?, defValue: Int): Int = defValue
        override fun getLong(key: String?, defValue: Long): Long = defValue
        override fun getFloat(key: String?, defValue: Float): Float = defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = defValue
        override fun contains(key: String?): Boolean = false
        override fun edit(): SharedPreferences.Editor {
            editAttempts++
            error("PENDING_DIAGNOSTIC_PERSISTENT_PREFERENCE_EDIT_FORBIDDEN")
        }
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
    }

    private data class Pin(val name: String, val bytes: Long, val sha256: String)

    private class InputSet(context: Context, private val runId: String, private val spec: Pin) {
        private val cache = context.cacheDir.canonicalFile
        private val cacheIdentity = Os.lstat(cache.path)
        private val directory = File(cache, "reader-pending-ocr-input-$runId")
        private val directoryIdentity = directoryStat(directory)
        private val specification = PinnedFile(File(directory, spec.name), spec)
        private var image: PinnedFile? = null
        private fun boundary() {
            check(cache.isDirectory && cache.canonicalFile == cache && cacheIdentity.st_uid == Process.myUid())
            check(sameIdentity(cacheIdentity, Os.lstat(cache.path)))
            check(directory.parentFile == cache && sameIdentity(directoryIdentity, directoryStat(directory)))
            check(checkNotNull(directory.list()).toSet() == setOf("spec.json", "page.avif"))
        }
        fun readSpec(): ByteArray {
            boundary()
            return readWithinBoundary(specification)
        }
        fun specification(): Spec {
            val bytes = readSpec()
            return try {
                Spec(JSONObject(bytes.toString(Charsets.UTF_8)), runId)
            } finally {
                bytes.fill(0)
            }
        }
        fun bindImage(pin: Pin) {
            check(image == null && pin.name == "page.avif")
            boundary()
            image = PinnedFile(File(directory, pin.name), pin)
        }
        fun readImage(): ByteArray {
            boundary()
            return readWithinBoundary(checkNotNull(image))
        }
        private fun readWithinBoundary(file: PinnedFile): ByteArray {
            val bytes = file.read()
            var complete = false
            try {
                boundary()
                complete = true
                return bytes
            } finally {
                if (!complete) bytes.fill(0)
            }
        }
        fun verify(): JSONObject {
            boundary()
            val source = checkNotNull(image)
            specification.read().fill(0)
            source.read().fill(0)
            return JSONObject().put("directory", identityJson(directoryIdentity))
                .put("files", JSONArray(listOf(specification.json(), source.json())))
        }
    }

    private class PinnedFile(val file: File, val pin: Pin) {
        val identity = regularStat(file, pin.bytes)
        fun read(): ByteArray {
            check(sameIdentity(identity, regularStat(file, pin.bytes)))
            val bytes = ByteArray(pin.bytes.toInt())
            val extra = ByteArray(1)
            val fd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
            var complete = false
            try {
                check(sameIdentity(identity, Os.fstat(fd)))
                var offset = 0
                while (offset < bytes.size) {
                    val count = Os.read(fd, bytes, offset, minOf(IO_BYTES, bytes.size - offset))
                    check(count > 0)
                    offset += count
                }
                check(Os.read(fd, extra, 0, 1) == 0 && sha(bytes) == pin.sha256)
                check(sameIdentity(identity, Os.fstat(fd)) && sameIdentity(identity, regularStat(file, pin.bytes)))
                complete = true
                return bytes
            } finally {
                extra.fill(0)
                try {
                    Os.close(fd)
                } catch (caught: Throwable) {
                    bytes.fill(0)
                    throw caught
                } finally {
                    if (!complete) bytes.fill(0)
                }
            }
        }
        fun json(): JSONObject = identityJson(identity).put("name", pin.name)
            .put("bytes", pin.bytes).put("sha256", pin.sha256)
    }

    private class WorkArea private constructor(val root: File, private val cache: File) {
        private val rootIdentity = directoryStat(root)
        private val directories = linkedMapOf(root to rootIdentity)
        private val written = linkedMapOf<File, PinnedFile>()
        val files = File(root, "files")
        private val chapter = File(root, "chapter")
        fun prepare() {
            directory(files)
            val models = directory(File(files, "models"))
            for (base in listOf("dbnet_detect.ncnn", "ocr_48px_ctc.ncnn", "aot")) {
                for (extension in listOf("param", "bin")) write(File(models, "$base.$extension"), byteArrayOf(0))
            }
            directory(chapter)
        }
        fun source(pin: Pin, bytes: ByteArray): File {
            check(bytes.size.toLong() == pin.bytes && sha(bytes) == pin.sha256)
            return File(chapter, pin.name).also { write(it, bytes) }
        }
        private fun directory(file: File): File {
            boundary()
            check(file.parentFile in directories && !Files.exists(file.toPath(), NOFOLLOW_LINKS))
            Os.mkdir(file.path, OWNER_DIRECTORY)
            directories[file] = directoryStat(file).also { check(it.st_dev == rootIdentity.st_dev) }
            return file
        }
        private fun write(file: File, bytes: ByteArray) {
            boundary()
            check(file.parentFile in directories && file !in written)
            writeExclusive(file, bytes)
            written[file] = PinnedFile(file, Pin(file.name, bytes.size.toLong(), sha(bytes)))
        }
        private fun boundary() {
            check(root.parentFile == cache && root.canonicalFile == root.absoluteFile)
            check(sameIdentity(rootIdentity, directoryStat(root)))
            directories.forEach { (file, stat) -> check(sameIdentity(stat, directoryStat(file))) }
        }
        fun cleanup() {
            boundary()
            val children = linkedMapOf<File, StructStat>()
            for (directory in directories.keys) {
                for (file in checkNotNull(directory.listFiles())) {
                    if (file in directories) continue
                    val fixedError = file.parentFile == chapter && file.name == ".yakuyomi_errors.txt"
                    check(file in written || fixedError)
                    check(file.canonicalFile == file.absoluteFile)
                    val stat = Os.lstat(file.path)
                    check(
                        OsConstants.S_ISREG(stat.st_mode) &&
                            stat.st_uid == Process.myUid() && stat.st_nlink == 1L,
                    )
                    check(stat.st_size <= MAX_INPUT_BYTES && (!fixedError || stat.st_size <= 4096))
                    children[file] = stat
                }
            }
            check(written.keys.all { it in children })
            written.values.forEach { it.read().fill(0) }
            for ((file, stat) in children) {
                boundary()
                val current = Os.lstat(file.path)
                check(file.canonicalFile == file.absoluteFile && sameIdentity(stat, current))
                check(current.st_size == stat.st_size && current.st_nlink == 1L)
                Files.delete(file.toPath())
            }
            for ((directory, stat) in directories.entries.toList().asReversed()) {
                check(sameIdentity(stat, directoryStat(directory)) && checkNotNull(directory.list()).isEmpty())
                Files.delete(directory.toPath())
            }
            check(absent())
        }
        fun absent(): Boolean = !Files.exists(root.toPath(), NOFOLLOW_LINKS)
        companion object {
            fun create(context: Context, runId: String): WorkArea {
                val cache = context.cacheDir.canonicalFile
                val root = File(cache, "reader-pending-ocr-work-$runId")
                check(root.parentFile == cache && root.canonicalFile == root.absoluteFile)
                check(!Files.exists(root.toPath(), NOFOLLOW_LINKS))
                Os.mkdir(root.path, OWNER_DIRECTORY)
                return WorkArea(root, cache)
            }
        }
    }

    private companion object {
        const val AUDIT_PACKAGE = "app.yomitori.yakuyomi.audit"
        const val METHOD = "boxfill"
        const val MAX_INPUT_BYTES = 32L * 1024 * 1024
        const val MAX_SPEC_BYTES = 64L * 1024
        const val MAX_REPORT_BYTES = 1024 * 1024
        const val MAX_MODEL_BYTES = 1024L * 1024 * 1024
        const val MAX_ALPHABET_BYTES = 2 * 1024 * 1024
        const val IO_BYTES = 64 * 1024
        const val OWNER_DIRECTORY = 0x1C0
        const val OWNER_FILE = 0x180
        const val PERMISSION_BITS = 0xFFF
        const val DIRECTORY_SGID = 0x400
        val UUID_PATTERN = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
        val SHA_PATTERN = Regex("[a-f0-9]{64}")
        val MODEL_NAMES = linkedMapOf(
            "baseParam" to "ocr_48px_ctc.ncnn.param",
            "mixedParam" to "ocr_48px_ctc_mixed.ncnn.param",
            "bin" to "ocr_48px_ctc.ncnn.bin",
        )
        val CONFIG_KEYS = listOf(
            "textHeight", "minTextLength", "ignoreBubble", "minProbBits", "stripPad", "concurrent", "concurrency",
            "useBicubic", "ocrUnsharp", "ncnnFp16Storage", "ncnnFp16Arith", "ncnnMixed",
            "horizontalContextPolicy", "horizontalCropPolicy",
        )
        val NET_KEYS = listOf(
            "numThreads", "openmpBlocktime", "lightmode", "useWinogradConvolution", "useWinograd23Convolution",
            "useWinograd43Convolution", "useWinograd63Convolution", "useSgemmConvolution", "usePackingLayout",
            "useFp16Packed", "useFp16Storage", "useFp16Arithmetic", "useBf16Storage", "useBf16Packed",
            "useInt8Inference", "useInt8Packed", "useInt8Storage", "useInt8Arithmetic", "useLocalPoolAllocator",
            "useMappedModelLoading", "useA53A55OptimizedKernel", "useVulkanCompute",
        )
        fun pinJson(json: JSONObject, name: String, limit: Long): Pin {
            check(json.get("bytes") is Int || json.get("bytes") is Long)
            val bytes = json.getLong("bytes")
            val hash = json.getString("sha256")
            check(bytes in 1..limit && SHA_PATTERN.matches(hash))
            return Pin(name, bytes, hash)
        }
        fun argumentPin(args: Bundle, key: String, name: String, limit: Long): Pin {
            val raw = checkNotNull(args.getString(key + "Bytes"))
            check(raw.matches(Regex("[1-9][0-9]{0,8}")))
            val hash = checkNotNull(args.getString(key + "Sha256"))
            return pinJson(JSONObject().put("bytes", raw.toLong()).put("sha256", hash), name, limit)
        }
        fun restoreConfig(json: JSONObject): OcrConfig {
            check(json.keys().asSequence().toSet() == CONFIG_KEYS.toSet())
            val context = json.getString("horizontalContextPolicy")
            val crop = json.getString("horizontalCropPolicy")
            check(context in HorizontalOcrContextPolicy.entries.map { it.name })
            check(crop in HorizontalOcrCropPolicy.entries.map { it.name })
            val config = OcrConfig(
                textHeight = json.getInt("textHeight"), minTextLength = json.getInt("minTextLength"),
                ignoreBubble = json.getInt("ignoreBubble"), minProb = Float.fromBits(json.getInt("minProbBits")),
                stripPad = json.getInt("stripPad"), concurrent = json.getBoolean("concurrent"),
                concurrency = json.getInt("concurrency"), useBicubic = json.getBoolean("useBicubic"),
                ocrUnsharp = json.getBoolean("ocrUnsharp"), ncnnFp16Storage = json.getBoolean("ncnnFp16Storage"),
                ncnnFp16Arith = json.getBoolean("ncnnFp16Arith"), ncnnMixed = json.getBoolean("ncnnMixed"),
                horizontalContextPolicy = HorizontalOcrContextPolicy.valueOf(context),
                horizontalCropPolicy = HorizontalOcrCropPolicy.valueOf(crop),
            )
            check(config.textHeight == 48 && config.minTextLength in 0..1024 && config.ignoreBubble in 0..50)
            check(config.minProb.isFinite() && config.minProb in 0f..1f && config.stripPad in 0..64)
            check(config.concurrency in 1..32)
            check(sameValue(json, project(config.configurationDiagnostics(), CONFIG_KEYS)))
            return config
        }
        fun project(value: Any, keys: List<String>): JSONObject = JSONObject().also { json ->
            for (key in keys) {
                val getter = "get" + key.replaceFirstChar { it.uppercaseChar() }
                val method = value.javaClass.methods.single { it.name == getter && it.parameterCount == 0 }
                val item = method.invoke(value)
                json.put(key, if (item is Enum<*>) item.name else item ?: JSONObject.NULL)
            }
        }
        fun runtimeJson(snapshot: OcrRuntimeSnapshot): JSONObject = JSONObject()
            .put("configuration", project(snapshot.configuration, CONFIG_KEYS)).put("variant", snapshot.variant.name)
            .put("requestedThreads", snapshot.requestedThreads)
            .put(
                "alphabet",
                JSONObject().put("state", snapshot.alphabet.state.name).put("entryCount", snapshot.alphabet.entryCount)
                    .put("utf8Bytes", snapshot.alphabet.utf8Bytes ?: JSONObject.NULL)
                    .put("sha256", snapshot.alphabet.sha256 ?: JSONObject.NULL),
            )
            .put(
                "net",
                JSONObject().put("state", snapshot.net.state.name)
                    .put("options", snapshot.net.options?.let { project(it, NET_KEYS) } ?: JSONObject.NULL),
            )
        fun sameRuntime(expected: JSONObject, actual: JSONObject): Boolean = sameValue(expected, actual)
        fun snapshotJson(snapshot: OcrSelectionDiagnostics.Snapshot): JSONObject = JSONObject()
            .put("callCount", snapshot.callCount).put("lineCount", snapshot.lineCount)
            .put("recordedLines", snapshot.recordedLines).put("droppedLines", snapshot.droppedLines)
            .put("droppedEvents", snapshot.droppedEvents).put("recordingFailureCount", snapshot.recordingFailureCount)
            .put("truncated", snapshot.truncated).put("eventCount", snapshot.events.size)
        fun eventJson(event: OcrSelectionDiagnostics.Event): JSONObject = JSONObject()
            .put("callOrdinal", event.callOrdinal).put("lineIndex", event.lineIndex)
            .put("attemptIndex", event.attemptIndex)
            .put("type", event.type.name).put("role", event.role?.name ?: JSONObject.NULL)
            .put("reason", event.reason ?: JSONObject.NULL).put("stripPad", event.stripPad ?: JSONObject.NULL)
            .put("bicubic", event.bicubic ?: JSONObject.NULL).put("direction", event.direction ?: JSONObject.NULL)
            .put("stripWidth", event.stripWidth ?: JSONObject.NULL)
            .put("stripHeight", event.stripHeight ?: JSONObject.NULL)
            .put("requestedMargin", event.requestedMargin ?: JSONObject.NULL)
            .put("actualMargin", event.actualMargin ?: JSONObject.NULL)
            .put("selectedMargin", event.selectedMargin ?: JSONObject.NULL)
            .put("stemEvaluation", event.stemEvaluation?.name ?: JSONObject.NULL)
            .put("text", event.text ?: JSONObject.NULL).put("probabilityBits", event.probabilityBits ?: JSONObject.NULL)
            .put("inputWidth", event.inputWidth ?: JSONObject.NULL)
            .put("inputHeight", event.inputHeight ?: JSONObject.NULL)
            .put("chwSha256", event.chwSha256 ?: JSONObject.NULL).put("quadSha256", event.quadSha256 ?: JSONObject.NULL)
            .put("bodyMode", event.bodyMode ?: JSONObject.NULL).put("bodyEnd", event.bodyEnd ?: JSONObject.NULL)
            .put("originalText", event.originalText ?: JSONObject.NULL)
            .put("bodyText", event.bodyText ?: JSONObject.NULL)
            .put("correctedText", event.correctedText ?: JSONObject.NULL)
            .put("accepted", event.accepted ?: JSONObject.NULL)
            .put("intentionallyKept", event.intentionallyKept ?: JSONObject.NULL)
            .put("nativeCallsStarted", event.nativeCallsStarted ?: JSONObject.NULL)
            .put("nativeCallsCompleted", event.nativeCallsCompleted ?: JSONObject.NULL)
            .put("errorClass", event.errorClass ?: JSONObject.NULL)
            .put(
                "inputGeometry",
                event.inputGeometry?.let {
                    JSONObject().put("orderedQuadFloatBits", JSONArray(it.orderedQuadFloatBits))
                        .put("detectorScoreBits", it.detectorScoreBits)
                } ?: JSONObject.NULL,
            )
        fun geometry(line: TextLine): List<Int> = line.quad.flatMap { listOf(it.x.toRawBits(), it.y.toRawBits()) }
        fun modelDirectory(context: Context): File {
            val files = context.filesDir.canonicalFile
            val data = File(context.applicationInfo.dataDir).canonicalFile
            check(files.isDirectory && files.name == "files" && files.parentFile == data)
            return File(files, "models").also {
                check(it.isDirectory && it.canonicalFile == it.absoluteFile && it.parentFile == files)
            }
        }
        fun fingerprintModels(directory: File, pins: Map<String, Pin>): JSONObject = JSONObject().put(
            "files",
            JSONArray(
                pins.values.map { pin ->
                    val file = File(directory, pin.name)
                    check(file.parentFile == directory && file.canonicalFile == file.absoluteFile)
                    val before = Os.lstat(file.path)
                    check(
                        OsConstants.S_ISREG(before.st_mode) &&
                            before.st_uid == Process.myUid() && before.st_nlink == 1L,
                    )
                    check(before.st_size == pin.bytes && before.st_size in 1..MAX_MODEL_BYTES)
                    check(diagnosticSha(file) == pin.sha256)
                    val after = Os.lstat(file.path)
                    check(sameIdentity(before, after) && after.st_size == before.st_size && after.st_nlink == 1L)
                    identityJson(before).put("name", pin.name).put("bytes", pin.bytes).put("sha256", pin.sha256)
                },
            ),
        )
        fun boundedDimensions(width: Int, height: Int) {
            check(width in 1..8192 && height in 1..8192 && width.toLong() * height <= 16_000_000L)
        }
        fun evidence(bitmap: Bitmap): JSONObject {
            val before = metadata(bitmap)
            val logical = pixelSha(bitmap, false)
            val result = AnalysisRgb.acquire(bitmap).use { analysis ->
                JSONObject().put("metadata", before).put("logicalArgb32LeSha256", logical)
                    .put("whiteAnalysisMetadata", metadata(analysis.bitmap))
                    .put("whiteAnalysisRgb8Sha256", pixelSha(analysis.bitmap, true))
            }
            check(sameValue(before, metadata(bitmap)) && logical == pixelSha(bitmap, false))
            return result
        }
        fun metadata(bitmap: Bitmap): JSONObject {
            check(!bitmap.isRecycled && bitmap.config != Bitmap.Config.HARDWARE)
            boundedDimensions(bitmap.width, bitmap.height)
            val space = bitmap.colorSpace
            return JSONObject().put("width", bitmap.width).put("height", bitmap.height)
                .put("config", bitmap.config?.name ?: JSONObject.NULL).put("density", bitmap.density)
                .put("hasAlpha", bitmap.hasAlpha()).put("premultiplied", bitmap.isPremultiplied)
                .put("colorSpaceName", space?.name ?: JSONObject.NULL).put("colorSpaceId", space?.id ?: JSONObject.NULL)
                .put("colorSpaceModel", space?.model?.name ?: JSONObject.NULL)
                .put("colorSpaceIsSrgb", space?.isSrgb ?: JSONObject.NULL)
                .put("colorSpaceIsWideGamut", space?.isWideGamut ?: JSONObject.NULL)
        }
        fun pixelSha(bitmap: Bitmap, rgb: Boolean): String {
            val row = IntArray(bitmap.width)
            val bytes = ByteArray(bitmap.width * if (rgb) 3 else 4)
            val digest = MessageDigest.getInstance("SHA-256")
            try {
                for (y in 0 until bitmap.height) {
                    bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
                    for (index in row.indices) {
                        val pixel = row[index]
                        val offset = index * if (rgb) 3 else 4
                        if (rgb) {
                            check(pixel ushr 24 == 255)
                            bytes[offset] = (pixel ushr 16).toByte()
                            bytes[offset + 1] = (pixel ushr 8).toByte()
                            bytes[offset + 2] = pixel.toByte()
                        } else {
                            bytes[offset] = pixel.toByte()
                            bytes[offset + 1] = (pixel ushr 8).toByte()
                            bytes[offset + 2] = (pixel ushr 16).toByte()
                            bytes[offset + 3] = (pixel ushr 24).toByte()
                        }
                    }
                    digest.update(bytes)
                }
                return hex(digest.digest())
            } finally {
                row.fill(0)
                bytes.fill(0)
            }
        }
        fun invertOpaque(bitmap: Bitmap) {
            check(bitmap.isMutable && bitmap.config == Bitmap.Config.ARGB_8888)
            val row = IntArray(bitmap.width)
            val expectedBytes = ByteArray(bitmap.width * 4)
            val expected = MessageDigest.getInstance("SHA-256")
            try {
                for (y in 0 until bitmap.height) {
                    bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
                    for (index in row.indices) {
                        check(row[index] ushr 24 == 255)
                        row[index] = row[index] xor 0x00FFFFFF
                        val pixel = row[index]
                        val offset = index * 4
                        expectedBytes[offset] = pixel.toByte()
                        expectedBytes[offset + 1] = (pixel ushr 8).toByte()
                        expectedBytes[offset + 2] = (pixel ushr 16).toByte()
                        expectedBytes[offset + 3] = (pixel ushr 24).toByte()
                    }
                    expected.update(expectedBytes)
                    bitmap.setPixels(row, 0, row.size, 0, y, row.size, 1)
                }
                bitmap.setHasAlpha(false)
                check(pixelSha(bitmap, false) == hex(expected.digest())) { "INVERTED_RGB_XOR_READBACK_MISMATCH" }
            } finally {
                row.fill(0)
                expectedBytes.fill(0)
            }
        }
        fun idle(context: Context) {
            check(!TraceLog.isEnabled && EngineTrace.sink == null)
            NativeDiagnosticIdleGuard.requireIdle(context)
        }
        fun nativeHandle(ocr: Ocr): Long = Ocr::class.java.getDeclaredField("ncnnHandle").apply {
            isAccessible = true
        }.getLong(ocr)
        fun preserve(original: Throwable?, cleanup: Throwable): Throwable = original?.also {
            if (it !== cleanup) it.addSuppressed(cleanup)
        } ?: cleanup
        fun directoryStat(file: File): StructStat {
            check(file.canonicalFile == file.absoluteFile)
            return Os.lstat(file.path).also {
                check(OsConstants.S_ISDIR(it.st_mode) && it.st_uid == Process.myUid())
                val mode = it.st_mode and PERMISSION_BITS
                check(mode == OWNER_DIRECTORY || mode == (OWNER_DIRECTORY or DIRECTORY_SGID))
            }
        }
        fun regularStat(file: File, size: Long): StructStat {
            check(file.canonicalFile == file.absoluteFile)
            return Os.lstat(file.path).also {
                check(OsConstants.S_ISREG(it.st_mode) && it.st_uid == Process.myUid() && it.st_nlink == 1L)
                check(it.st_size == size && (it.st_mode and PERMISSION_BITS) == OWNER_FILE)
            }
        }
        fun sameIdentity(a: StructStat, b: StructStat): Boolean = a.st_dev == b.st_dev && a.st_ino == b.st_ino &&
            a.st_uid == b.st_uid && (a.st_mode and PERMISSION_BITS) == (b.st_mode and PERMISSION_BITS)
        fun identityJson(stat: StructStat): JSONObject = JSONObject().put("device", stat.st_dev)
            .put("inode", stat.st_ino).put("uid", stat.st_uid).put("mode", stat.st_mode and PERMISSION_BITS)
        fun writeExclusive(file: File, bytes: ByteArray) {
            check(file.canonicalFile == file.absoluteFile && !Files.exists(file.toPath(), NOFOLLOW_LINKS))
            val fd = Os.open(
                file.path,
                OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW,
                OWNER_FILE,
            )
            var failure: Throwable? = null
            try {
                val original = Os.fstat(fd)
                check(sameIdentity(original, regularStat(file, 0)))
                var offset = 0
                while (offset < bytes.size) {
                    val count = Os.write(fd, bytes, offset, minOf(IO_BYTES, bytes.size - offset))
                    check(count > 0)
                    offset += count
                }
                Os.fsync(fd)
                check(
                    sameIdentity(original, Os.fstat(fd)) &&
                        sameIdentity(original, regularStat(file, bytes.size.toLong())),
                )
            } catch (caught: Throwable) {
                failure = caught
                throw caught
            } finally {
                try {
                    Os.close(fd)
                } catch (caught: Throwable) {
                    if (failure == null) {
                        throw caught
                    } else if (failure !== caught) {
                        failure.addSuppressed(caught)
                    }
                }
            }
            val readback = file.readBytes()
            try {
                check(sha(readback) == sha(bytes))
            } finally {
                readback.fill(0)
            }
        }
        fun canonical(value: Any?): String = when (value) {
            null, JSONObject.NULL -> "null"
            is JSONObject -> value.keys().asSequence().toList().sorted().joinToString("", "{", "}") {
                JSONObject.quote(it) + ":" + canonical(value.get(it)) + ","
            }
            is JSONArray -> (0 until value.length()).joinToString("", "[", "]") { canonical(value.get(it)) + "," }
            is String -> JSONObject.quote(value)
            is Number, is Boolean -> value.toString()
            else -> error("UNSUPPORTED_PENDING_DIAGNOSTIC_JSON")
        }
        fun sameValue(expected: Any?, actual: Any?): Boolean = canonical(expected) == canonical(actual)
        fun sha(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
        fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        fun serviceField(name: String) = TranslationEngineService::class.java.getDeclaredField(name).apply {
            isAccessible = true
        }
        fun pageField(name: String) = PageTranslator::class.java.getDeclaredField(name).apply { isAccessible = true }
    }
}
