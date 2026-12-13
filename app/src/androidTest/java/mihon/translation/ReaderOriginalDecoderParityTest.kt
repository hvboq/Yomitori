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
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import li.joye.yakuyomi.engine.AnalysisRgb
import li.joye.yakuyomi.engine.EngineTrace
import li.joye.yakuyomi.engine.InternalEngineApi
import li.joye.yakuyomi.engine.PageAnalysis
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.TranslationContext
import li.joye.yakuyomi.engine.TranslationEngine
import li.joye.yakuyomi.engine.TranslatorConfig
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.decoder.ImageDecoder
import tachiyomi.domain.translation.service.TranslationPreferences
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Offline, explicit A33 or API37 virtual-device audit diagnostic. Exactly two pinned encoded inputs in
 * cache/reader-original-decoder-input-<diagnosticRunId>/{page2,page3}.avif are host-staged with mode0600.
 * Required arguments: readerOriginalDecoderParity=true, diagnosticRunId, decoderExpectedDeviceModel,
 * decoderInput2Bytes/Sha256 and decoderInput3Bytes/Sha256. No source hash or user path is compiled in.
 * The separate virtual-device method instead requires readerOriginalDecoderVmParity=true,
 * decoderExpectedSdk=37 and decoderExpectedHardware (ranchu or goldfish), alongside the same model,
 * run UUID and input pins. Its decoderVmParityEvidence is not the physical A33 evidence.
 *
 * The public PageTranslator entry supplies its actual borrowed platform-decoded Bitmap to an owned
 * scripted engine. A fixed Failed result prevents replacement/completion; only a fixed diagnostic
 * error may be written inside the owned work chapter. ImageDecoder uses native image decoding, but
 * neither path invokes a detector/OCR model, translator, HTTP client or server. All output is bounded
 * metadata/hashes. Both pages are collected before strict equivalence is asserted.
 */
@RunWith(AndroidJUnit4::class)
@OptIn(InternalEngineApi::class)
class ReaderOriginalDecoderParityTest {
    @Test(timeout = 120_000)
    fun readerOriginalPlatformAndImageDecoderInputsAreExactlyEquivalent(): Unit = runBlocking {
        runDecoderParity(virtualDevice = false)
    }

    @Test(timeout = 120_000)
    fun virtualReaderOriginalPlatformAndImageDecoderInputsAreExactlyEquivalent(): Unit = runBlocking {
        runDecoderParity(virtualDevice = true)
    }

    private suspend fun runDecoderParity(virtualDevice: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = instrumentation.targetContext
        val arguments = InstrumentationRegistry.getArguments()
        val pages = JSONArray()
        val cleanupErrors = JSONArray()
        val report = JSONObject().put("schemaVersion", 1).put("terminal", false).put("passed", false)
            .put("collectionPassed", false).put("collectionComplete", false)
            .put("fullInputEquivalencePassed", false).put("inputManifestUnchanged", false)
            .put("pages", pages).put("cleanupErrorClasses", cleanupErrors)
            .put("imageDecoderUsesNativeImageDecoding", true)
            .put("detectorModelCalls", 0).put("ocrModelCalls", 0).put("llmCalls", 0).put("httpCalls", 0)
            .put("zeroCallCountScope", "owned-scripted-decoder-path-only-not-global-app-traffic")
            .put("globalAppNetworkTrafficMeasured", false)
            .put("normalSignedInferenceEqualityClaimed", false).put("ocrQualityValidated", false)
            .put("inputOriginAuthenticatedByTest", false).put("inputCleanupOwnedByHost", true)
            .put("sharedPreferenceWritesByTest", 0).put("sharedModelWritesByTest", 0)
            .put("sharedQueueMutationsByTest", 0).put("sharedEngineShutdownCalls", 0)
            .put("bitmapFilesWrittenByTest", 0).put("borrowedBitmapRecycledByTest", false)
        if (virtualDevice) {
            report.put("environmentScope", "API37_VIRTUAL_DEVICE_SCRIPTED_DECODER_ONLY")
                .put("pastA33InputEquivalenceAssertedByTest", false)
                .put("nativeReaderInferenceInputObserved", false).put("actualOcrChwObserved", false)
                .put("ownedInMemoryProviderConfigurationOnly", true)
                .put("ownedInMemoryProviderPrerequisitesValidated", false)
        }
        var phase = 0
        var failure: Throwable? = null
        var inputs: InputSet? = null
        var work: WorkArea? = null
        var fixture: Fixture? = null
        var idleBefore = false
        var collected = false
        var equivalent = false
        var cleaned = false
        var idleAfter = false
        try {
            phase = 1
            if (virtualDevice) {
                check(arguments.getString("readerOriginalDecoderVmParity") == "true")
            } else {
                check(arguments.getString("readerOriginalDecoderParity") == "true")
            }
            check(target.packageName == AUDIT_PACKAGE)
            check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS)
            if (virtualDevice) {
                check(Build.VERSION.SDK_INT == 37)
                check(arguments.getString("decoderExpectedSdk") == "37")
                val expectedHardware = checkNotNull(arguments.getString("decoderExpectedHardware"))
                check(expectedHardware in setOf("ranchu", "goldfish") && expectedHardware == Build.HARDWARE)
            } else {
                check(Build.MANUFACTURER.equals("samsung", ignoreCase = true))
                check(Build.DEVICE.lowercase().startsWith("a33"))
            }
            val expectedDeviceModel = checkNotNull(arguments.getString("decoderExpectedDeviceModel"))
            check(expectedDeviceModel.length in 1..128 && expectedDeviceModel == Build.MODEL)
            val runId = checkNotNull(arguments.getString("diagnosticRunId"))
            check(UUID_PATTERN.matches(runId) && UUID.fromString(runId).toString() == runId)
            val pins = listOf(2, 3).map { page ->
                val rawLength = checkNotNull(arguments.getString("decoderInput${page}Bytes"))
                check(rawLength.matches(Regex("[1-9][0-9]{0,7}")))
                val length = checkNotNull(rawLength.toLongOrNull())
                check(length in 1..MAX_INPUT_BYTES)
                val hash = checkNotNull(arguments.getString("decoderInput${page}Sha256"))
                check(SHA_PATTERN.matches(hash))
                Pin(page, length, hash)
            }
            check(pins.sumOf { it.bytes } <= MAX_TOTAL_INPUT_BYTES)
            report.put("diagnosticRunId", runId).put("sdk", Build.VERSION.SDK_INT)
            if (virtualDevice) {
                report.put("virtualHardwareAndExpectedModelMatched", true)
                    .put("arm64Supported", true).put("process64Bit", true)
                    .put(
                        "virtualIdentity",
                        JSONObject().put("manufacturer", Build.MANUFACTURER).put("device", Build.DEVICE)
                            .put("model", Build.MODEL).put("hardware", Build.HARDWARE)
                            .put(
                                "sdk",
                                Build.VERSION.SDK_INT,
                            ).put("supportedAbis", JSONArray(Build.SUPPORTED_ABIS.toList()))
                            .put("process64Bit", Process.is64Bit()),
                    )
            } else {
                report.put("a33FamilyAndExpectedModelMatched", true).put("arm64Process", true)
            }
            report.put("idleBefore", idle(target))
            idleBefore = true
            phase = 2
            val source = InputSet(target, runId, pins).also { inputs = it }
            val inputManifest = source.verify()
            report.put("inputDirectoryName", source.directory.name)
                .put("inputDirectory", inputManifest.getJSONObject("directory"))
                .put("inputFiles", inputManifest.getJSONArray("files"))
            phase = 3
            val area = WorkArea.create(target, runId).also { work = it }
            val owned = Fixture(target, area).also { fixture = it }
            owned.initialize()
            if (virtualDevice) report.put("ownedInMemoryProviderPrerequisitesValidated", true)
            report.put("sharedStorageReferenceChanged", false).put("ownedModelPresenceFiles", 6)
            phase = 4
            for (pin in pins) {
                val row = JSONObject().put("pageOneBased", pin.page).put("encodedBytes", pin.bytes)
                    .put("encodedSha256", pin.sha256).put("collectionPassed", false)
                pages.put(row)
                if (virtualDevice) row.put("step", "IDLE")
                try {
                    idle(target)
                    if (virtualDevice) row.put("step", "SOURCE_READ")
                    val bytes = source.read(pin.page)
                    try {
                        if (virtualDevice) row.put("step", "BOUNDS")
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                        boundedDimensions(bounds.outWidth, bounds.outHeight)
                        val pageFile = area.source(pin, bytes)
                        val observation = if (virtualDevice) {
                            JSONObject().put("publicCallReturned", false).put("result", JSONObject.NULL)
                                .put("failureCode", JSONObject.NULL).put("displayChanged", JSONObject.NULL)
                                .put("scriptedPageCallsBefore", JSONObject.NULL)
                                .put("scriptedPageCallsAfter", JSONObject.NULL).put("callbackObserved", false)
                                .also { row.put("readerObservation", it).put("step", "PRODUCT_OBSERVE") }
                        } else {
                            null
                        }
                        val product = owned.observe(pageFile, observation)
                        row.put("product", product.json())
                        area.verifySources()
                        if (virtualDevice) row.put("step", "DIAGNOSTIC_DECODE")
                        val diagnostic = bytes.inputStream().use { input ->
                            val decoder = checkNotNull(ImageDecoder.newInstance(input, false, null))
                            try {
                                boundedDimensions(decoder.width, decoder.height)
                                val bitmap = checkNotNull(decoder.decode(sampleSize = 1))
                                try {
                                    check(bitmap.width == decoder.width && bitmap.height == decoder.height)
                                    evidence(bitmap)
                                } finally {
                                    bitmap.recycle()
                                }
                            } finally {
                                decoder.recycle()
                            }
                        }
                        row.put("diagnostic", diagnostic.json())
                        if (virtualDevice) row.put("step", "COMPARE")
                        val decodedMetadataExact = product.metadata == diagnostic.metadata
                        val analysisMetadataExact = product.analysisMetadata == diagnostic.analysisMetadata
                        val metadataExact = decodedMetadataExact && analysisMetadataExact
                        val pixelsExact = product.logicalSha256 == diagnostic.logicalSha256
                        val rgbExact = product.analysisRgb8Sha256 == diagnostic.analysisRgb8Sha256
                        row.put("decodedMetadataExact", decodedMetadataExact)
                            .put("analysisMetadataExact", analysisMetadataExact).put("metadataExact", metadataExact)
                            .put("logicalArgb32LeExact", pixelsExact).put("whiteAnalysisRgb8Exact", rgbExact)
                            .put("fullInputEquivalent", metadataExact && pixelsExact && rgbExact)
                            .put("productEncodedCopyUnchanged", true).put("collectionPassed", true)
                        if (virtualDevice) row.put("step", "DONE")
                    } finally {
                        bytes.fill(0)
                    }
                } catch (error: Throwable) {
                    row.put("errorClass", error.javaClass.name)
                    if (failure == null) failure = error
                    if (error is VirtualMachineError || error is ThreadDeath || error is CancellationException) {
                        throw error
                    }
                }
            }
            collected = pages.length() == 2 && (0 until pages.length()).all {
                pages.getJSONObject(it).optBoolean("collectionPassed")
            }
            equivalent = collected && (0 until pages.length()).all {
                pages.getJSONObject(it).optBoolean("fullInputEquivalent")
            }
            report.put("scriptedPageCalls", owned.engine.calls).put("scriptedResumeCalls", owned.engine.resumeCalls)
                .put("scriptedWarmUpCalls", owned.engine.warmUpCalls)
            check(owned.engine.calls == 2 && owned.engine.resumeCalls == 0 && owned.engine.warmUpCalls == 0)
        } catch (error: Throwable) {
            report.put("failurePhase", phase)
            if (failure == null) failure = error
        } finally {
            phase = 5
            withContext(NonCancellable) {
                suspend fun cleanup(action: suspend () -> Unit) {
                    try {
                        action()
                    } catch (error: Throwable) {
                        cleanupErrors.put(error.javaClass.name)
                        if (failure == null) failure = error
                    }
                }
                cleanup { fixture?.close() }
                cleanup {
                    work?.cleanup()
                    cleaned = work != null
                }
                cleanup {
                    inputs?.let { source ->
                        val after = source.verify()
                        check(
                            after.getJSONObject("directory").toString() ==
                                report.getJSONObject("inputDirectory").toString(),
                        )
                        check(after.getJSONArray("files").toString() == report.getJSONArray("inputFiles").toString())
                        report.put("inputManifestUnchanged", true)
                    }
                }
                if (idleBefore) {
                    cleanup {
                        report.put("idleAfter", idle(target))
                        idleAfter = true
                    }
                }
            }
            val complete = collected && cleaned && idleAfter && cleanupErrors.length() == 0 &&
                report.optBoolean("inputManifestUnchanged")
            report.put("phase", phase).put("terminal", true).put("collectionPassed", collected)
                .put("collectionComplete", complete).put("fullInputEquivalencePassed", equivalent)
                .put("ownedFixtureCleaned", cleaned).put("cleanupFailures", cleanupErrors.length())
                .put("passed", complete && equivalent && failure == null)
            failure?.let { report.put("errorClass", it.javaClass.name) }
            val encoded = report.toString()
            check(encoded.toByteArray(Charsets.UTF_8).size <= MAX_REPORT_BYTES)
            val result = Bundle().apply {
                putString(if (virtualDevice) "decoderVmParityEvidence" else "decoderParityEvidence", encoded)
            }
            instrumentation.addResults(result)
            instrumentation.sendStatus(2, result)
        }
        failure?.let { error ->
            when (error) {
                is CancellationException -> throw CancellationException("Reader decoder diagnostic cancelled")
                is VirtualMachineError -> throw error
                is ThreadDeath -> throw error
                else -> throw AssertionError(
                    "Reader decoder diagnostic failed (${error.javaClass.simpleName}); private details omitted",
                )
            }
        }
        check(report.getBoolean("collectionComplete")) { "Reader decoder evidence collection incomplete" }
        check(equivalent) { "Reader decoder full-input equivalence failed; metadata and pixel gates remain separate" }
    }

    private class Fixture(target: Context, private val area: WorkArea) {
        val engine = ObservingEngine()

        // Fixture-only, non-network placeholders, immutable after this owned store is constructed.
        // They are not a user endpoint/model and never replace persistent or global preferences.
        private val rawProviderValues = mapOf(
            "translation_provider" to "custom",
            "translation_api_base" to "https://reader-decoder.invalid/v1/",
            "translation_model" to "decoder-observer-only",
        )
        private val preferenceStore = object : PreferenceStore by InMemoryPreferenceStore(
            rawProviderValues.asSequence().map { (key, value) ->
                InMemoryPreferenceStore.InMemoryPreference(key, value, value)
            },
        ) {
            // The stock in-memory store exposes Preference objects here. This fixture supplies the
            // raw immutable values required by snapshot(), without modifying the production store.
            override fun getAll(): Map<String, *> = rawProviderValues.toMap()
        }
        private val preferences = TranslationPreferences(preferenceStore)
        private val emptyPreferences = ReadOnlyEmptyPreferences()
        private val context = object : ContextWrapper(target) {
            override fun getFilesDir(): File = area.files
            override fun getCacheDir(): File = area.root
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = emptyPreferences
        }
        private var service: TranslationEngineService? = null
        private var translator: PageTranslator? = null

        private fun checkedPreferenceSnapshot(): TranslationPreferences {
            check(preferenceStore.getAll() == rawProviderValues) { "OWNED_RAW_PROVIDER_VALUES_REQUIRED" }
            val captured = preferences.snapshot()
            val direct = listOf(preferences.provider, preferences.apiBase, preferences.model)
            val snapshot = listOf(captured.provider, captured.apiBase, captured.model)
            check(direct.map { it.key() }.toSet() == rawProviderValues.keys)
            for (index in direct.indices) {
                val current = direct[index]
                val saved = snapshot[index]
                val expected = checkNotNull(rawProviderValues[current.key()])
                check(current.key() == saved.key() && current.isSet() && saved.isSet()) {
                    "OWNED_PROVIDER_SNAPSHOT_SET_STATE_REQUIRED"
                }
                check(current.get() == expected && saved.get() == expected) {
                    "OWNED_PROVIDER_SNAPSHOT_VALUES_REQUIRED"
                }
            }
            check(
                !TranslationEngineConfig.isProviderBaseMissing(preferences) &&
                    !TranslationEngineConfig.isProviderBaseMissing(captured),
            ) { "OWNED_IN_MEMORY_PROVIDER_CONFIGURATION_REQUIRED" }
            check(
                preferences.activeApiKey().isBlank() && captured.activeApiKey().isBlank() &&
                    preferences.hasCredentials() && captured.hasCredentials(),
            ) { "OWNED_KEYLESS_CUSTOM_CREDENTIALS_REQUIRED" }
            return captured
        }

        fun initialize() {
            area.prepare()
            // Both entries and the service registration must use the same valid snapshot contract.
            val captured = checkedPreferenceSnapshot()
            // Downloaded-role lookup finds only these private presence sentinels. No global storage
            // reference, actual model, singleton engine or persistent preference is replaced.
            check(TranslationEngineConfig.modelsResolvable(context))
            val owned = TranslationEngineService(context).also { service = it }
            serviceField("translationPreferences").set(owned, preferences)
            val signatureMethod = TranslationEngineService::class.java.getDeclaredMethod(
                "configSignature",
                String::class.java,
                TranslationPreferences::class.java,
            ).apply { isAccessible = true }
            val signature = signatureMethod.invoke(owned, METHOD, captured)
            check(signature == signatureMethod.invoke(owned, METHOD, checkedPreferenceSnapshot())) {
                "OWNED_REQUERIED_PROVIDER_SIGNATURE_REQUIRED"
            }
            serviceField("builtSignature").set(owned, signature)
            serviceField("warmedUp").setBoolean(owned, true)
            serviceField("engine").set(owned, engine)
            translator = PageTranslator(context).also {
                pageField("translationPreferences").set(it, preferences)
                pageField("engineService").set(it, owned)
                pageField("statsStore").set(it, TranslationStatsStore(context))
            }
        }

        suspend fun observe(file: File, diagnostics: JSONObject? = null): BitmapEvidence {
            val owned = checkNotNull(service)
            check(serviceField("engine").get(owned) === engine)
            check((serviceField("inFlight").get(owned) as AtomicInteger).get() == 0)
            var result: BitmapEvidence? = null
            var error: Throwable? = null
            val before = engine.calls
            diagnostics?.put("scriptedPageCallsBefore", before)
            engine.observer = { page ->
                // Keep only value metadata/hashes. The PageTranslator retains Bitmap ownership.
                try {
                    diagnostics?.put("callbackObserved", true)
                    check(result == null)
                    result = evidence(page)
                } catch (failure: Throwable) {
                    error = failure
                }
            }
            try {
                val chapter = checkNotNull(UniFile.fromFile(file.parentFile))
                val outcome = if (diagnostics == null) {
                    checkNotNull(translator).translateSinglePage(chapter, file.name, METHOD)
                } else {
                    val detailed = checkNotNull(translator).translateSinglePageDetailed(chapter, file.name, METHOD)
                    diagnostics.put("publicCallReturned", true).put("result", detailed.result.name)
                        .put("failureCode", detailed.failureCode?.name ?: JSONObject.NULL)
                        .put("displayChanged", detailed.displayChanged)
                    detailed.result
                }
                check(outcome == PageTranslator.SinglePageResult.NOT_TRANSLATED)
                check(engine.calls == before + 1 && engine.resumeCalls == 0 && engine.warmUpCalls == 0)
                error?.let { throw it }
                return checkNotNull(result)
            } finally {
                engine.observer = null
                diagnostics?.put("scriptedPageCallsAfter", engine.calls)
            }
        }

        suspend fun close() {
            val owned = service ?: return
            try {
                owned.shutdown()
                check(engine.closeCalls == 1)
                check((serviceField("inFlight").get(owned) as AtomicInteger).get() == 0)
                check(emptyPreferences.editAttempts == 0)
            } finally {
                val scope = serviceField("scope").get(owned) as CoroutineScope
                checkNotNull(scope.coroutineContext[Job]).cancelAndJoin()
            }
        }
    }

    private class ObservingEngine : TranslationEngine {
        override val translationContext = TranslationContext.fromTranslator(TranslatorConfig(toLangName = "Korean"))
        var observer: ((Bitmap) -> Unit)? = null
        var calls = 0
        var resumeCalls = 0
        var warmUpCalls = 0
        var closeCalls = 0
        override suspend fun translatePage(page: Bitmap): PageResult {
            check(closeCalls == 0)
            calls++
            checkNotNull(observer).invoke(page)
            return PageResult.Failed("Owned decoder observation deliberately stops before processing")
        }
        override suspend fun resumePage(original: Bitmap, analysis: PageAnalysis): PageResult {
            resumeCalls++
            error("Owned decoder observation must not resume")
        }
        override fun warmUp() {
            warmUpCalls++
            error("Owned decoder observation must not warm up")
        }
        override fun close() {
            closeCalls++
            check(closeCalls == 1)
            observer = null
        }
    }

    /** Even an unexpected stats write is rejected rather than touching SharedPreferences XML. */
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
            error("Decoder fixture persistent preference edits are forbidden")
        }
        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?,
        ) = Unit
    }

    private data class Pin(val page: Int, val bytes: Long, val sha256: String) {
        val name get() = "page$page.avif"
    }

    private class InputSet(context: Context, runId: String, pins: List<Pin>) {
        private val cache = context.cacheDir.canonicalFile
        private val cacheIdentity = Os.lstat(cache.path)
        val directory = File(cache, "reader-original-decoder-input-$runId")
        private val directoryIdentity = directoryStat(directory)
        private val files = pins.associate { pin ->
            val file = File(directory, pin.name)
            val identity = regularStat(file, pin.bytes)
            check(identity.st_dev == directoryIdentity.st_dev)
            pin.page to PinnedFile(file, pin.bytes, pin.sha256, identity)
        }

        private fun boundary() {
            check(cache.isDirectory && cache.canonicalFile == cache)
            check(sameIdentity(cacheIdentity, Os.lstat(cache.path)) && cacheIdentity.st_uid == Process.myUid())
            check(directory.parentFile == cache && directory.canonicalFile == directory.absoluteFile)
            check(sameIdentity(directoryIdentity, directoryStat(directory)))
            check(checkNotNull(directory.list()).toSet() == files.values.map { it.file.name }.toSet())
        }

        fun read(page: Int): ByteArray {
            boundary()
            val bytes = checkNotNull(files[page]).read()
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
            val rows = JSONArray()
            for ((_, file) in files.toSortedMap()) {
                file.read().fill(0)
                rows.put(file.json())
            }
            boundary()
            return JSONObject().put("directory", identityJson(directoryIdentity)).put("files", rows)
        }
    }

    private class WorkArea private constructor(val root: File, private val cache: File) {
        private val rootIdentity = directoryStat(root)
        private val directories = linkedMapOf(root to rootIdentity)
        private val filesByPath = linkedMapOf<File, PinnedFile>()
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
            val file = File(chapter, pin.name)
            write(file, bytes)
            return file
        }

        fun verifySources() {
            boundary()
            filesByPath.values.forEach { it.read().fill(0) }
            boundary()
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
            check(file.parentFile in directories && file !in filesByPath)
            check(!Files.exists(file.toPath(), NOFOLLOW_LINKS))
            val fd = Os.open(
                file.path,
                OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW,
                OWNER_FILE,
            )
            var created: StructStat? = null
            var failure: Throwable? = null
            try {
                created = Os.fstat(fd)
                check(sameIdentity(created, regularStat(file, 0)))
                check(created.st_dev == rootIdentity.st_dev)
                var offset = 0
                while (offset < bytes.size) {
                    val count = Os.write(fd, bytes, offset, minOf(bytes.size - offset, IO_BYTES))
                    check(count > 0)
                    offset += count
                }
                Os.fsync(fd)
                val stat = Os.fstat(fd)
                check(sameIdentity(stat, regularStat(file, bytes.size.toLong())))
                filesByPath[file] = PinnedFile(file, bytes.size.toLong(), sha(bytes), stat)
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                try {
                    Os.close(fd)
                } catch (error: Throwable) {
                    if (failure == null) {
                        throw error
                    } else if (failure !== error) {
                        failure.addSuppressed(error)
                    }
                } finally {
                    if (file !in filesByPath) {
                        try {
                            boundary()
                            val current = Os.lstat(file.path)
                            check(sameIdentity(checkNotNull(created), current))
                            check(OsConstants.S_ISREG(current.st_mode) && current.st_nlink == 1L)
                            Files.delete(file.toPath())
                        } catch (error: Throwable) {
                            if (failure == null) {
                                throw error
                            } else if (failure !== error) {
                                failure.addSuppressed(error)
                            }
                        }
                    }
                }
            }
            boundary()
        }

        private fun boundary() {
            check(root.parentFile == cache && root.canonicalFile == root.absoluteFile)
            check(sameIdentity(rootIdentity, directoryStat(root)))
            for ((file, identity) in directories) {
                check(file == root || file.parentFile in directories)
                check(sameIdentity(identity, directoryStat(file)))
            }
        }

        fun cleanup() {
            boundary()
            // Validate the whole finite tree before deleting anything. Unknown children are retained
            // for the host, never recursively removed. The only product-created file is a fixed error.
            val collected = linkedMapOf<File, StructStat>()
            for (directory in directories.keys) {
                for (child in checkNotNull(directory.listFiles())) {
                    if (child in directories) continue
                    val generatedError = child.parentFile == chapter && child.name == ".yakuyomi_errors.txt"
                    check(child in filesByPath || generatedError)
                    check(child.canonicalFile == child.absoluteFile)
                    val stat = Os.lstat(child.path)
                    check(OsConstants.S_ISREG(stat.st_mode) && stat.st_uid == Process.myUid() && stat.st_nlink == 1L)
                    check(stat.st_size in 0..MAX_TOTAL_INPUT_BYTES)
                    if (generatedError) check(stat.st_size <= 4096)
                    collected[child] = stat
                }
            }
            check(filesByPath.keys.all { it in collected })
            verifySources()
            for ((file, stat) in collected) {
                boundary()
                val current = Os.lstat(file.path)
                check(sameIdentity(current, stat) && current.st_nlink == 1L && current.st_uid == Process.myUid())
                Files.delete(file.toPath())
            }
            for ((directory, stat) in directories.entries.toList().asReversed()) {
                check(sameIdentity(stat, directoryStat(directory)))
                check(checkNotNull(directory.list()).isEmpty())
                Files.delete(directory.toPath())
            }
            check(!Files.exists(root.toPath(), NOFOLLOW_LINKS))
        }

        companion object {
            fun create(context: Context, runId: String): WorkArea {
                val cache = context.cacheDir.canonicalFile
                val root = File(cache, "reader-original-decoder-work-$runId")
                check(root.parentFile == cache && root.canonicalFile == root.absoluteFile)
                check(!Files.exists(root.toPath(), NOFOLLOW_LINKS))
                Os.mkdir(root.path, OWNER_DIRECTORY)
                return WorkArea(root, cache)
            }
        }
    }

    private data class PinnedFile(val file: File, val bytes: Long, val sha256: String, val identity: StructStat) {
        fun read(): ByteArray {
            check(file.canonicalFile == file.absoluteFile)
            check(sameIdentity(identity, regularStat(file, bytes)))
            val buffer = ByteArray(bytes.toInt())
            val eof = ByteArray(1)
            val fd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
            var complete = false
            try {
                check(sameIdentity(identity, Os.fstat(fd)))
                var offset = 0
                while (offset < buffer.size) {
                    val count = Os.read(fd, buffer, offset, minOf(buffer.size - offset, IO_BYTES))
                    check(count > 0)
                    offset += count
                }
                check(Os.read(fd, eof, 0, 1) == 0 && sha(buffer) == sha256)
                check(sameIdentity(identity, Os.fstat(fd)))
                check(sameIdentity(identity, regularStat(file, bytes)))
                complete = true
                return buffer
            } finally {
                eof.fill(0)
                try {
                    Os.close(fd)
                } catch (error: Throwable) {
                    buffer.fill(0)
                    throw error
                } finally {
                    if (!complete) buffer.fill(0)
                }
            }
        }
        fun json(): JSONObject = identityJson(identity).put("name", file.name).put("bytes", bytes)
            .put("sha256", sha256).put("nlink", identity.st_nlink)
    }

    private data class BitmapMetadata(
        val width: Int,
        val height: Int,
        val config: String?,
        val density: Int,
        val hasAlpha: Boolean,
        val premultiplied: Boolean,
        val colorSpaceName: String?,
        val colorSpaceId: Int?,
        val colorSpaceModel: String?,
        val srgb: Boolean?,
        val wideGamut: Boolean?,
    ) {
        fun json(): JSONObject = JSONObject().put("width", width).put("height", height)
            .put("config", config ?: JSONObject.NULL).put("density", density).put("hasAlpha", hasAlpha)
            .put("isPremultiplied", premultiplied).put("colorSpaceName", colorSpaceName ?: JSONObject.NULL)
            .put("colorSpaceId", colorSpaceId ?: JSONObject.NULL)
            .put("colorSpaceModel", colorSpaceModel ?: JSONObject.NULL)
            .put("isSrgb", srgb ?: JSONObject.NULL).put("isWideGamut", wideGamut ?: JSONObject.NULL)
    }

    private data class BitmapEvidence(
        val metadata: BitmapMetadata,
        val logicalSha256: String,
        val analysisMetadata: BitmapMetadata,
        val analysisRgb8Sha256: String,
    ) {
        fun json(): JSONObject = JSONObject().put("decodedMetadata", metadata.json())
            .put("logicalArgb32LeSha256", logicalSha256)
            .put("logicalRepresentation", "getPixels-ARGB32-LE-BGRA-not-native-buffer")
            .put("analysisMetadata", analysisMetadata.json()).put("analysisPolicy", AnalysisRgb.POLICY_ID)
            .put("whiteAnalysisRgb8Sha256", analysisRgb8Sha256).put("analysisRepresentation", "opaque-row-major-RGB8")
            .put("sourcePixelsAndMetadataUnchanged", true)
    }

    private companion object {
        const val AUDIT_PACKAGE = "app.yomitori.yakuyomi.audit"
        const val METHOD = "boxfill"
        const val MAX_INPUT_BYTES = 8L * 1024 * 1024
        const val MAX_TOTAL_INPUT_BYTES = 16L * 1024 * 1024
        const val MAX_PIXELS = 16_777_216L
        const val MAX_SIDE = 8192
        const val MAX_REPORT_BYTES = 64 * 1024
        const val IO_BYTES = 64 * 1024
        const val OWNER_DIRECTORY = 0x1C0 // 0700; an inherited directory SGID bit is accepted separately.
        const val OWNER_FILE = 0x180 // 0600
        const val PERMISSION_BITS = 0xFFF // 07777, including all special bits.
        const val DIRECTORY_SGID = 0x400 // 02000
        val UUID_PATTERN = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
        val SHA_PATTERN = Regex("[a-f0-9]{64}")

        fun idle(context: Context): JSONObject {
            check(!TraceLog.isEnabled && EngineTrace.sink == null)
            return NativeDiagnosticIdleGuard.requireIdle(context)
        }
        fun boundedDimensions(width: Int, height: Int) {
            check(width in 1..MAX_SIDE && height in 1..MAX_SIDE && width.toLong() * height <= MAX_PIXELS)
        }
        fun metadata(bitmap: Bitmap): BitmapMetadata {
            check(!bitmap.isRecycled && bitmap.config != Bitmap.Config.HARDWARE)
            boundedDimensions(bitmap.width, bitmap.height)
            val colorSpace = bitmap.colorSpace
            return BitmapMetadata(
                bitmap.width, bitmap.height, bitmap.config?.name, bitmap.density, bitmap.hasAlpha(),
                bitmap.isPremultiplied,
                colorSpace?.name, colorSpace?.id, colorSpace?.model?.name, colorSpace?.isSrgb, colorSpace?.isWideGamut,
            )
        }
        fun evidence(bitmap: Bitmap): BitmapEvidence {
            val before = metadata(bitmap)
            val logical = pixelSha(bitmap, rgb = false)
            val result = AnalysisRgb.acquire(bitmap).use { input ->
                BitmapEvidence(before, logical, metadata(input.bitmap), pixelSha(input.bitmap, rgb = true))
            }
            check(metadata(bitmap) == before && pixelSha(bitmap, rgb = false) == logical)
            return result
        }
        fun pixelSha(bitmap: Bitmap, rgb: Boolean): String {
            val row = IntArray(bitmap.width)
            val encoded = ByteArray(bitmap.width * if (rgb) 3 else 4)
            val digest = MessageDigest.getInstance("SHA-256")
            try {
                for (y in 0 until bitmap.height) {
                    bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
                    for (index in row.indices) {
                        val pixel = row[index]
                        val offset = index * if (rgb) 3 else 4
                        if (rgb) {
                            check(pixel ushr 24 == 255)
                            encoded[offset] = (pixel ushr 16).toByte()
                            encoded[offset + 1] = (pixel ushr 8).toByte()
                            encoded[offset + 2] = pixel.toByte()
                        } else {
                            encoded[offset] = pixel.toByte()
                            encoded[offset + 1] = (pixel ushr 8).toByte()
                            encoded[offset + 2] = (pixel ushr 16).toByte()
                            encoded[offset + 3] = (pixel ushr 24).toByte()
                        }
                    }
                    digest.update(encoded)
                }
                return hex(digest.digest())
            } finally {
                row.fill(0)
                encoded.fill(0)
            }
        }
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
        fun sameIdentity(first: StructStat, second: StructStat): Boolean =
            first.st_dev == second.st_dev && first.st_ino == second.st_ino && first.st_uid == second.st_uid &&
                (first.st_mode and PERMISSION_BITS) == (second.st_mode and PERMISSION_BITS)
        fun identityJson(stat: StructStat): JSONObject = JSONObject().put("device", stat.st_dev)
            .put("inode", stat.st_ino).put("uid", stat.st_uid).put("mode", stat.st_mode and PERMISSION_BITS)
        fun sha(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))
        fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        fun serviceField(name: String) = TranslationEngineService::class.java.getDeclaredField(name).apply {
            isAccessible = true
        }
        fun pageField(name: String) = PageTranslator::class.java.getDeclaredField(name).apply { isAccessible = true }
    }
}
