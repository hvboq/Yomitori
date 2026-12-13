package mihon.translation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.translation.ChapterTranslationResult
import eu.kanade.tachiyomi.data.translation.EngineConfigMapping
import eu.kanade.tachiyomi.data.translation.PageMaterials
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import li.joye.yakuyomi.engine.EngineTrace
import org.json.JSONArray
import org.json.JSONObject
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger

/** One public chapter call and one actual Reader request share the unchanged production service. */
internal class AotReaderOverlapHarness(
    context: Context,
    private val parent: File,
    private val service: TranslationEngineService,
    runId: String,
    encodedInput: ByteArray? = null,
    private val extension: String = "png",
    private val methodRaw: String = METHOD,
) {
    private val suppliedInput = encodedInput != null
    private val input = encodedInput?.also {
        check(it.size in 1..MAX_INPUT_BYTES) { "BOUNDED_ENCODED_INPUT_REQUIRED" }
    }?.copyOf() ?: fixturePng()
    val readerPng: ByteArray get() = input.copyOf()
    val readerSha: String = sha(input)
    private val inputIdentity = decodedInput()
    private val translator = PageTranslator(context)
    private val pipelineDepth = if (suppliedInput) {
        (
            PageTranslator::class.java.getDeclaredMethod("pipelineDepth", String::class.java)
                .apply { isAccessible = true }.invoke(translator, methodRaw) as Int
            )
            .also { check(it in setOf(2, 4) && PAGE_COUNT >= it) { "BOUNDED_PRODUCTION_PIPELINE_DEPTH_REQUIRED" } }
    } else {
        2
    }
    private val chapterDirectory = File(parent, "aot-chapter-$runId")
    private val chapterFiles = (1..PAGE_COUNT).map { File(chapterDirectory, "%05d.$extension".format(it)) }
    private val chapterUniFile: UniFile
    private val chapterRole = ThreadLocal<String?>()
    private val chapterOwner = SupervisorJob()
    private val chapterScope =
        CoroutineScope(chapterOwner + Dispatchers.Default + chapterRole.asContextElement(CHAPTER))
    private var chapterJob: Deferred<ChapterTranslationResult>? = null
    private val inFlight = serviceField("inFlight") as AtomicInteger
    private val engine = serviceField("engine")
    private val previousSink = EngineTrace.sink
    private val lock = Any()
    private data class Forward(val role: String, val size: Int, var called: Boolean = false)
    private val forwards = mutableMapOf<Long, Forward>()
    private val enters = mutableMapOf(CHAPTER to 0, READER to 0)
    private val calls = mutableMapOf(CHAPTER to 0, READER to 0)
    private val exits = mutableMapOf(CHAPTER to 0, READER to 0)
    private var nativeActive = 0
    private var nativeMaximum = 0
    private var wrapperMaximum = 0
    private var serviceMaximum = 0
    private var chapterOnlyMaximum = 0
    private var invalidTrace = false
    private var pipelineDepthBeforeHostInput = false
    private var readerArmed = false
    private var readerProcessing: () -> Boolean = { false }
    private var overlapObserved = false
    private var finished = false
    private var traceRestored = false
    private var chapterJoined = false
    private var chapterFilesRemoved = false
    private val pins = JSONArray()
    private val outputs = JSONArray()
    private val ownSink: (String) -> Unit = { message ->
        if (message.startsWith("ncnn.inpaint.")) {
            synchronized(lock) {
                sampleLocked()
                val thread = Thread.currentThread().id
                when {
                    message.startsWith("ncnn.inpaint.enter ") -> {
                        val role = chapterRole.get() ?: READER.takeIf { readerArmed }
                        val size = message.removePrefix("ncnn.inpaint.enter s=").toIntOrNull()
                        val validSize = size != null && size in 512..1024 &&
                            message == "ncnn.inpaint.enter s=$size" && (suppliedInput || size == 768)
                        if (role == null || forwards.containsKey(thread) || !validSize) {
                            invalidTrace = true
                        } else {
                            forwards[thread] = Forward(role, checkNotNull(size))
                            enters[role] = enters.getValue(role) + 1
                            wrapperMaximum = maxOf(wrapperMaximum, forwards.size)
                        }
                    }
                    message.startsWith("ncnn.inpaint.call ") -> {
                        val forward = forwards[thread]
                        if (forward == null || forward.called || message != "ncnn.inpaint.call s=${forward.size}") {
                            invalidTrace = true
                        } else {
                            forward.called = true
                            calls[forward.role] = calls.getValue(forward.role) + 1
                            nativeActive++
                            nativeMaximum = maxOf(nativeMaximum, nativeActive)
                        }
                    }
                    message.startsWith("ncnn.inpaint.exit ") -> {
                        val forward = forwards.remove(thread)
                        if (forward == null || !forward.called || message != "ncnn.inpaint.exit rc=0") {
                            invalidTrace = true
                        }
                        if (forward?.called == true) {
                            nativeActive--
                            if (message == "ncnn.inpaint.exit rc=0") {
                                exits[forward.role] = exits.getValue(forward.role) + 1
                            }
                        }
                    }
                    else -> invalidTrace = true
                }
            }
        }
    }

    init {
        if (encodedInput != null) {
            check(input !== encodedInput && input.contentEquals(encodedInput)) { "OWNED_ENCODED_INPUT_COPY_REQUIRED" }
        }
        check(if (suppliedInput) extension in setOf("avif", "webp") else extension == "png" && methodRaw == METHOD) {
            "BOUNDED_ACTUAL_OR_UNCHANGED_NEUTRAL_INPUT_REQUIRED"
        }
        check(previousSink == null && serviceField("warmedUp") == true) {
            "SUCCESSFUL_WARMUP_BEFORE_OBSERVER_REQUIRED"
        }
        check(service === Injekt.get<TranslationEngineService>() && inFlight.get() == 0)
        check(chapterDirectory.parentFile.canonicalFile == parent.canonicalFile)
        check(!chapterDirectory.exists() && chapterDirectory.mkdir()) { "FRESH_OWNED_AOT_CHAPTER_REQUIRED" }
        check(chapterDirectory.canonicalFile == chapterDirectory.absoluteFile)
        for (file in chapterFiles) {
            check(file.createNewFile())
            file.writeBytes(input)
            check(file.canonicalFile == file.absoluteFile && sha(file.readBytes()) == readerSha)
            pins.put(JSONObject().put("name", file.name).put("encodedSha256", readerSha).put("bytes", file.length()))
        }
        chapterUniFile = checkNotNull(UniFile.fromFile(chapterDirectory))
        EngineTrace.sink = ownSink
    }

    fun startChapter() {
        check(chapterJob == null && !readerArmed && inFlight.get() == 0)
        chapterJob = chapterScope.async {
            translator.translateChapterDetailed(chapterUniFile, method = methodRaw, nightMaterials = false)
        }
    }

    fun readyBeforeHostInput(): Boolean = synchronized(lock) {
        val job = checkNotNull(chapterJob)
        check(!job.isCompleted) { "CHAPTER_FINISHED_BEFORE_PHYSICAL_READER_INPUT" }
        sampleLocked()
        (inFlight.get() == pipelineDepth).also { if (it) pipelineDepthBeforeHostInput = true }
    }

    fun armReaderAttempt(processing: () -> Boolean) = synchronized(lock) {
        check(pipelineDepthBeforeHostInput && !checkNotNull(chapterJob).isCompleted && !readerArmed)
        readerProcessing = processing
        readerArmed = true
    }

    fun sample() = synchronized(lock) { sampleLocked() }

    private fun sampleLocked() {
        val count = inFlight.get()
        serviceMaximum = maxOf(serviceMaximum, count)
        if (!readerArmed) {
            chapterOnlyMaximum = maxOf(chapterOnlyMaximum, count)
            if (count > pipelineDepth) invalidTrace = true
        }
        if (count > pipelineDepth + 1) invalidTrace = true
        if (readerArmed && count == pipelineDepth + 1 && chapterJob?.isCompleted == false &&
            readerProcessing()
        ) {
            overlapObserved = true
        }
    }

    suspend fun finish(): JSONObject {
        val result = withTimeout(420_000) { checkNotNull(chapterJob).await() }
        check(result.translatedPages == PAGE_COUNT && result.failureCode == null) { "PUBLIC_AOT_CHAPTER_INCOMPLETE" }
        check(serviceField("engine") === engine && serviceField("warmedUp") == true) { "SAME_WARM_ENGINE_REQUIRED" }
        check(translator.isChapterTranslated(chapterUniFile)) { "DURABLE_AOT_CHAPTER_COMPLETION_REQUIRED" }
        check(sha(input) == readerSha && decodedInput().toString() == inputIdentity.toString())
        for (file in chapterFiles) {
            check(translator.isPageTranslated(chapterUniFile, file.name))
            val backup = checkNotNull(translator.originalForPreview(chapterUniFile, file.name))
            check(sha(backup.openInputStream().use { it.readBytes() }) == readerSha) { "AOT_CHAPTER_ORIGINAL_CHANGED" }
            val rendered = file.readBytes()
            check(sha(rendered) != readerSha) { "AOT_CHAPTER_OUTPUT_MUST_DIFFER" }
            val before = checkNotNull(BitmapFactory.decodeByteArray(input, 0, input.size))
            try {
                val after = checkNotNull(BitmapFactory.decodeByteArray(rendered, 0, rendered.size))
                try {
                    check(before.width == after.width && before.height == after.height && !before.sameAs(after))
                } finally {
                    after.recycle()
                }
            } finally {
                before.recycle()
            }
            val materials = Json { ignoreUnknownKeys = true }.decodeFromString<PageMaterials>(
                File(chapterDirectory, ".yakuyomi/" + file.nameWithoutExtension + ".json").readText(),
            )
            val regions = materials.regions.filterNot { it.preserveOriginal }
            check(
                regions.isNotEmpty() &&
                    regions.all { it.source.isNotBlank() && it.target.isNotBlank() } &&
                    (
                        if (suppliedInput) {
                            regions.any {
                                Regex("[ぁ-ゖァ-ヺ一-龯]").containsMatchIn(it.source) &&
                                    Regex("[가-힣]").containsMatchIn(it.target)
                            }
                        } else {
                            regions.all { Regex("[가-힣]").containsMatchIn(it.target) }
                        }
                        ),
            )
            outputs.put(
                JSONObject().put("name", file.name).put("encodedSha256", sha(rendered))
                    .put("originalBackupSha256", readerSha).put("translatableRegions", regions.size),
            )
        }
        synchronized(lock) {
            check(
                pipelineDepthBeforeHostInput && chapterOnlyMaximum == pipelineDepth &&
                    overlapObserved && serviceMaximum == pipelineDepth + 1,
            ) {
                if (suppliedInput) {
                    "ACTUAL_PRODUCTION_CHAPTER_AND_PROCESSING_READER_OVERLAP_REQUIRED"
                } else {
                    "ACTUAL_DEPTH_TWO_CHAPTER_AND_PROCESSING_READER_OVERLAP_REQUIRED"
                }
            }
            if (suppliedInput) {
                check(!invalidTrace && nativeMaximum <= 1 && nativeActive == 0 && forwards.isEmpty()) {
                    "BALANCED_SERIALIZED_OBSERVED_NATIVE_FORWARD_TRACE_REQUIRED"
                }
                check(enters == calls && calls == exits) { "ALL_OBSERVED_NATIVE_FORWARDS_MUST_COMPLETE" }
            } else {
                check(!invalidTrace && nativeMaximum == 1 && nativeActive == 0 && forwards.isEmpty()) {
                    "ACTUAL_AOT768_NATIVE_FORWARD_TRACE_REQUIRED"
                }
                check(enters[CHAPTER] == PAGE_COUNT && calls[CHAPTER] == PAGE_COUNT && exits[CHAPTER] == PAGE_COUNT)
                check(enters[READER] == 1 && calls[READER] == 1 && exits[READER] == 1)
            }
            readerArmed = false
            finished = true
        }
        return evidence()
    }

    suspend fun close() {
        chapterOwner.cancelAndJoin()
        chapterJoined = true
        check(EngineTrace.sink === ownSink) { "AOT_TRACE_OWNERSHIP_CHANGED" }
        EngineTrace.sink = previousSink
        traceRestored = true
        check(chapterDirectory.parentFile.canonicalFile == parent.canonicalFile)
        val entries = chapterDirectory.walkTopDown().toList()
        check(entries.size <= 100 && entries.all { it.canonicalFile == it.absoluteFile })
        check(chapterDirectory.deleteRecursively() && !chapterDirectory.exists())
        chapterFilesRemoved = true
    }

    fun evidence(): JSONObject = synchronized(lock) {
        JSONObject().put("schemaVersion", if (suppliedInput) 2 else 1).put("processingPassed", finished)
            .put("passed", finished && chapterJoined && chapterFilesRemoved && traceRestored)
            .put("chapterEntryPoint", "PageTranslator.translateChapterDetailed")
            .put("chapterQueueUiExercised", false)
            .put("method", if (suppliedInput) EngineConfigMapping.mapInpaintMethod(methodRaw) else METHOD)
            .put("productionPipelineDepth", pipelineDepth)
            .put("pageCount", PAGE_COUNT)
            .put(
                "inputDefinition",
                if (suppliedInput) {
                    "One actual downloaded Hitomi page repeated as four fresh chapter pages"
                } else {
                    "Sustained horizontal neutral gradient fixture, RGB210..250"
                },
            )
            .put("inputPins", pins).put("outputs", outputs).put("readerEncodedSha256", readerSha)
            .put("readerDecodedInput", inputIdentity)
            .put("warmupExcludedFromObservation", true).put("successfulWarmupRequired", true)
            .put(
                if (suppliedInput) "pipelineDepthBeforeHostInput" else "depthTwoBeforeHostInput",
                pipelineDepthBeforeHostInput,
            )
            .put("chapterOnlyServiceMaximum", chapterOnlyMaximum)
            .put(
                if (suppliedInput) {
                    "processingReaderAndUnfinishedChapterAtPipelineDepthPlusOne"
                } else {
                    "processingReaderAndUnfinishedChapterAtInFlightThree"
                },
                overlapObserved,
            )
            .put("serviceInFlightMaximum", serviceMaximum).put("aotEnterBeforeGlobalLock", true)
            .put("aotWrapperMaximum", wrapperMaximum).put("actualNativeForwardMaximum", nativeMaximum)
            .put(if (suppliedInput) "successfulAotByRole" else "successfulAot768ByRole", JSONObject(exits as Map<*, *>))
            .put("enterByRole", JSONObject(enters as Map<*, *>)).put("callByRole", JSONObject(calls as Map<*, *>))
            .put("invalidTrace", invalidTrace).put("chapterJobsJoined", chapterJoined)
            .put("chapterOriginalsCompletionAndOutputsRemoved", chapterFilesRemoved).put("traceRestored", traceRestored)
            .put("logicalRequestsMeasured", false).put("physicalHttpAttemptsMeasured", false)
            .put("speedOrColdLatencyClaimed", false).put("modelResidentBytesClaimed", false)
            .apply {
                if (suppliedInput) {
                    put("uniqueEncodedInputs", 1).put("repeatedChapterCopies", PAGE_COUNT)
                        .put("inputEncoding", extension).put("originalApplicationSingletonUsed", false)
                        .put("nativeAotObserved", calls.values.sum() > 0)
                        .put("nativeAotCoverage", if (calls.values.sum() > 0) "OBSERVED_CALLS_ONLY" else "NOT_OBSERVED")
                        .put("exactNativeCallsPerPageRequired", false)
                }
            }
    }

    private fun decodedInput(): JSONObject {
        check(input.size in 1..MAX_INPUT_BYTES) { "BOUNDED_ENCODED_INPUT_REQUIRED" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(input, 0, input.size, bounds)
        check(
            bounds.outWidth in 1..8192 && bounds.outHeight in 1..8192 &&
                bounds.outWidth.toLong() * bounds.outHeight <= 16_000_000L,
        ) { "BOUNDED_DECODED_INPUT_REQUIRED" }
        check(bounds.outMimeType == "image/$extension") { "ACTUAL_INPUT_ENCODING_MUST_MATCH_EXTENSION" }
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(input, 0, input.size))
        try {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            val hash = MessageDigest.getInstance("SHA-256")
            val word = ByteBuffer.allocate(4)
            for (pixel in pixels) {
                word.clear()
                hash.update(word.putInt(pixel).array())
            }
            return JSONObject().put("width", bitmap.width).put("height", bitmap.height).put("density", bitmap.density)
                .put("config", bitmap.config?.name).put("hasAlpha", bitmap.hasAlpha())
                .put("premultiplied", bitmap.isPremultiplied)
                .put("colorSpace", bitmap.colorSpace?.name)
                .put("argbSha256", hash.digest().joinToString("") { "%02x".format(it.toInt() and 255) })
                .put("argbHashLayout", "Row-major bytes A,R,G,B")
        } finally {
            bitmap.recycle()
        }
    }

    private fun serviceField(name: String): Any? = service.javaClass.getDeclaredField(name)
        .apply { isAccessible = true }.get(service)

    private companion object {
        const val METHOD = "auto_whole"
        const val MAX_INPUT_BYTES = 16 * 1024 * 1024
        const val PAGE_COUNT = 4
        const val CHAPTER = "chapter"
        const val READER = "reader"
        fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }

        // Matches the proven sustained horizontal fixture; a gradient prevents the flat-background bypass.
        fun fixturePng(): ByteArray {
            val bitmap = Bitmap.createBitmap(1200, 1600, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                canvas.drawColor(Color.LTGRAY)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                fun bubble(top: Float, bottom: Float) {
                    paint.color = Color.DKGRAY
                    canvas.drawRect(62f, top - 8f, 1138f, bottom + 8f, paint)
                    paint.shader = LinearGradient(
                        70f,
                        top,
                        1130f,
                        bottom,
                        Color.rgb(210, 210, 210),
                        Color.rgb(250, 250, 250),
                        Shader.TileMode.CLAMP,
                    )
                    canvas.drawRoundRect(RectF(70f, top, 1130f, bottom), 70f, 70f, paint)
                    paint.shader = null
                    paint.color = Color.BLACK
                }
                paint.textSize = 60f
                bubble(120f, 650f)
                canvas.drawText("こんにちは。", 200f, 340f, paint)
                canvas.drawText("今日もよろしくお願いします。", 150f, 470f, paint)
                bubble(850f, 1450f)
                canvas.drawText("明日の会議は午後三時です。", 180f, 1080f, paint)
                canvas.drawText("少し待ってください。", 240f, 1210f, paint)
                return ByteArrayOutputStream().use { output ->
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                    output.toByteArray()
                }
            } finally {
                bitmap.recycle()
            }
        }
    }
}
