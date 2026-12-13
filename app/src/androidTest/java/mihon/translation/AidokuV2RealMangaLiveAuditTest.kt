package mihon.translation

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.translation.EngineConfigMapping
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.Detector
import li.joye.yakuyomi.engine.Inpainter
import li.joye.yakuyomi.engine.LlmModels
import li.joye.yakuyomi.engine.LlmProviders
import li.joye.yakuyomi.engine.LlmTranslator
import li.joye.yakuyomi.engine.ModelSource
import li.joye.yakuyomi.engine.Ocr
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.Pipeline
import li.joye.yakuyomi.engine.TextRegion
import li.joye.yakuyomi.engine.Yakuyomi
import mihon.source.hitomi.HitomiSource
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.decoder.ImageDecoder
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.translation.service.TranslationPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Opt-in ARM64 live real-manga + live-LLM end-to-end debugging and before/after audit harness.
 * Captures real Japanese manga interior pages via [HitomiSource] (plus the bundled CC0 vertical fixture),
 * runs the 5-model Aidoku V2 pipeline against the explicitly supplied live OpenAI-compatible server,
 * verifies single logical text-only LLM requests, and exports per-stage visual artifacts (`orig.png`,
 * `overlay.png`, `mask_s6.png`, `cleaned.png`, `rendered.png`) + `report.json` under external test storage
 * for visual inspection and git-ignored archival in `artifacts/`.
 */
@RunWith(AndroidJUnit4::class)
class AidokuV2RealMangaLiveAuditTest {

    private data class InputPage(
        val stem: String,
        val file: File,
        val sourceKind: String,
    )

    private data class InterceptedPost(
        val attempt: Int,
        val httpStatus: Int,
        val wallMs: Double,
        val requestBytes: Int,
        val suppliedRegionCount: Int,
        val noImageContent: Boolean,
        val modelMatches: Boolean,
    )

    @Test
    fun realMangaAndLiveLlmEndToEndAudit(): Unit = runBlocking(Dispatchers.IO) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(
            "Explicit -e aidokuRealMangaLive=true required",
            args.getString("aidokuRealMangaLive") == "true",
        )
        val base = args.getString("liveTranslationBase").orEmpty().trim()
        val model = args.getString("liveTranslationModel").orEmpty().trim()
        check(base.isNotBlank() && model.isNotBlank()) {
            "Explicit liveTranslationBase and liveTranslationModel are required"
        }
        val context = instrumentation.targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit") {
            "Isolated audit package app.yomitori.yakuyomi.audit required, got ${context.packageName}"
        }
        check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS) {
            "64-bit ARM64 process required"
        }

        val targetRealCount = (args.getString("aidokuRealMangaPages")?.toIntOrNull() ?: 5).coerceIn(1, 8)
        val runTag = args.getString("aidokuRealMangaRunTag")?.takeIf { it.matches(Regex("[a-zA-Z0-9_-]{1,32}")) }
            ?: "run"
        val replayRelDir = args.getString("aidokuRealMangaInputDir").orEmpty().trim()

        val extRoot = checkNotNull(context.getExternalFilesDir(null))
        val outDir = File(extRoot, "aidoku-v2-real-manga-$runTag-${System.currentTimeMillis()}")
        check(outDir.mkdirs()) { "Cannot create output dir $outDir" }
        val inputsOutDir = File(outDir, "inputs").apply { check(mkdirs()) }
        val pagesOutDir = File(outDir, "pages").apply { check(mkdirs()) }
        val reportFile = File(outDir, "report.json")
        println("AIDOKU_REAL_MANGA_OUT_DIR=${outDir.absolutePath}")

        val bundle = checkNotNull(TranslationEngineConfig.resolveModelSet(context)) {
            "Aidoku V2 5-model files missing in isolated app"
        }
        check(bundle.models.layoutNcnn != null && bundle.models.maskUnetNcnn != null) {
            "Both koharu RF-DETR layout and S6 mask U-Net are required"
        }

        val preset = LlmProviders.byId("custom")
        val listedModels = withTimeout(45_000) {
            LlmModels.list(LlmProviders.modelsUrlOf(preset, base), ModelSource.OPENAI, "")
        }
        check(listedModels.any { it.id == model }) {
            "Model $model not found at server; error=${LlmModels.lastError}"
        }

        val prefs = TranslationPreferences(InMemoryPreferenceStore()).apply {
            provider.set("custom")
            apiBase.set(base)
            this.model.set(model)
            sourceLangName.set("Japanese")
            targetLangName.set("Korean")
            orientation.set("auto")
            temperature.set("0.0")
            thinking.set(false)
        }
        val cfg = EngineConfigMapping.buildEngineConfig(prefs, "auto_whole")

        // 1. Collect input pages (either replay saved inputs or capture fresh CC0 + Hitomi pages).
        val inputs: List<InputPage> = if (replayRelDir.isNotBlank()) {
            val replayDir = File(extRoot, replayRelDir)
            check(replayDir.isDirectory) { "Replay input directory does not exist: ${replayDir.absolutePath}" }
            replayDir.listFiles { f ->
                f.isFile &&
                    f.extension.lowercase(Locale.ROOT) in setOf("png", "jpg", "jpeg", "webp")
            }
                .orEmpty()
                .sortedBy { it.name }
                .map { src ->
                    val copied = File(inputsOutDir, src.name)
                    src.copyTo(copied, overwrite = true)
                    InputPage(
                        stem = src.nameWithoutExtension,
                        file = copied,
                        sourceKind = if (src.name.startsWith("00_")) "cc0-fixture" else "hitomi-replay",
                    )
                }
        } else {
            captureInputs(
                instrumentation = instrumentation,
                detectorPath = checkNotNull(bundle.models.detectorNcnn),
                inputsOutDir = inputsOutDir,
                targetRealCount = targetRealCount,
            )
        }
        check(inputs.isNotEmpty()) { "No input pages available for real-manga audit" }

        val activePosts = CopyOnWriteArrayList<InterceptedPost>()
        val pageReports = JSONArray()
        val rootReport = JSONObject()
            .put("runTag", runTag)
            .put("model", model)
            .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("sdk", Build.VERSION.SDK_INT)
            .put("tileSize", cfg.inpainter.tileSize)
            .put("maskDilate", cfg.inpainter.maskDilate.toDouble())
            .put("bboxPad", cfg.inpainter.bboxPad)
            .put("minProb", cfg.ocr.minProb.toDouble())
            .put("orientation", cfg.render.orientation.name)
            .put("inputCount", inputs.size)
            .put("outDir", outDir.absolutePath)

        fun writeReport() {
            val tmp = File(outDir, "report.json.tmp")
            tmp.writeText(rootReport.toString(2), Charsets.UTF_8)
            check(tmp.renameTo(reportFile)) { "Failed to update ${reportFile.absolutePath}" }
        }

        val totalStartNs = SystemClock.elapsedRealtimeNanos()
        var translatedPages = 0
        var partialPages = 0
        var skippedPages = 0
        var failedPages = 0

        Yakuyomi.create(bundle.models, bundle.alphabet, apiKey = "", config = cfg).use { engine ->
            val pipeline = engine as Pipeline
            val ocrObj = Pipeline::class.java.getDeclaredField("ocr").apply { isAccessible = true }.get(pipeline) as Ocr
            val llmObj = Pipeline::class.java.getDeclaredField("translator").apply {
                isAccessible = true
            }.get(pipeline) as LlmTranslator
            val clientField = LlmTranslator::class.java.getDeclaredField("client").apply { isAccessible = true }
            val originalClient = clientField.get(llmObj) as OkHttpClient
            val observingClient = originalClient.newBuilder().addInterceptor(
                Interceptor { chain ->
                    val request = chain.request()
                    val body = checkNotNull(request.body) { "Expected JSON body" }
                    check(request.method == "POST" && request.header("Authorization") == null)
                    val bytes = body.translationBytesForObservation()
                    val payload = JSONObject(String(bytes, Charsets.UTF_8))
                    val messages = payload.getJSONArray("messages")
                    val user = messages.getJSONObject(messages.length() - 1)
                    val regionsArray = JSONArray(user.getString("content"))
                    val noImage = (0 until messages.length()).all { idx ->
                        messages.getJSONObject(idx).opt("content") is String
                    }
                    val tReq0 = SystemClock.elapsedRealtimeNanos()
                    val response = chain.proceed(request)
                    activePosts += InterceptedPost(
                        attempt = activePosts.size + 1,
                        httpStatus = response.code,
                        wallMs = (SystemClock.elapsedRealtimeNanos() - tReq0) / 1_000_000.0,
                        requestBytes = bytes.size,
                        suppliedRegionCount = regionsArray.length(),
                        noImageContent = noImage,
                        modelMatches = payload.optString("model") == model,
                    )
                    response
                },
            ).build()
            clientField.set(llmObj, observingClient)

            rootReport.put("ocrBackend", ocrObj.backend)

            val tWarm0 = SystemClock.elapsedRealtimeNanos()
            engine.warmUp()
            val warmUpMs = (SystemClock.elapsedRealtimeNanos() - tWarm0) / 1_000_000.0
            rootReport.put("warmUpMs", warmUpMs)
            rootReport.put("pages", pageReports)
            writeReport()

            Inpainter(bundle.models.aotInpainterNcnn, cfg.inpainter).use { diagInpainter ->
                for (entry in inputs) {
                    val pageDir = File(pagesOutDir, entry.stem).apply { check(mkdirs()) }
                    val orig = checkNotNull(
                        BitmapFactory.decodeFile(
                            entry.file.path,
                            BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 },
                        ),
                    ) { "Failed to decode ${entry.file}" }
                    try {
                        savePng(orig, File(pageDir, "orig.png"))
                        activePosts.clear()
                        val t0 = SystemClock.elapsedRealtimeNanos()
                        val res = withTimeout(240_000) { engine.translatePage(orig) }
                        val pageWallMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000.0

                        val row = JSONObject()
                            .put("stem", entry.stem)
                            .put("sourceKind", entry.sourceKind)
                            .put("width", orig.width)
                            .put("height", orig.height)
                            .put("inputSha256", sha256(entry.file))
                            .put("resultType", res.javaClass.simpleName)
                            .put("harnessWallMs", pageWallMs)

                        when (res) {
                            is PageResult.Translated, is PageResult.Partial -> {
                                val outBmp = when (res) {
                                    is PageResult.Translated -> res.page
                                    is PageResult.Partial -> res.page
                                }
                                val stats = when (res) {
                                    is PageResult.Translated -> res.stats
                                    is PageResult.Partial -> res.stats
                                }
                                val analysis = checkNotNull(
                                    when (res) {
                                        is PageResult.Translated -> res.analysis
                                        is PageResult.Partial -> res.analysis
                                    },
                                )
                                try {
                                    assertEquals(orig.width, outBmp.width)
                                    assertEquals(orig.height, outBmp.height)
                                    assertFalse(orig.isRecycled)

                                    if (res is PageResult.Translated) translatedPages++ else partialPages++

                                    savePng(outBmp, File(pageDir, "rendered.png"))
                                    savePng(analysis.mask, File(pageDir, "mask_s6.png"))
                                    val cleaned = diagInpainter.inpaint(orig, analysis.regions, analysis.mask)
                                    try {
                                        savePng(cleaned, File(pageDir, "cleaned.png"))
                                    } finally {
                                        if (cleaned !== orig) cleaned.recycle()
                                    }
                                    val overlay = renderOverlay(orig, analysis.regions)
                                    try {
                                        savePng(overlay, File(pageDir, "overlay.png"))
                                    } finally {
                                        overlay.recycle()
                                    }

                                    val maskPixels = IntArray(analysis.mask.width * analysis.mask.height)
                                    analysis.mask.getPixels(
                                        maskPixels,
                                        0,
                                        analysis.mask.width,
                                        0,
                                        0,
                                        analysis.mask.width,
                                        analysis.mask.height,
                                    )
                                    val s6MaskPixels = maskPixels.count { (it and 0xFF) > 0 }
                                    val translatableCount = analysis.regions.count { !it.preserveOriginal }
                                    if (translatableCount > 0) {
                                        assertTrue(
                                            "Expected >= 1 LLM POST for $translatableCount active regions on ${entry.stem}",
                                            activePosts.isNotEmpty(),
                                        )
                                        assertTrue(
                                            "LLM request contained image content or wrong model on ${entry.stem}",
                                            activePosts.all {
                                                it.noImageContent && it.modelMatches &&
                                                    it.httpStatus in 200..299
                                            },
                                        )
                                    }

                                    row.put("lines", stats.lines)
                                        .put("regions", stats.regions)
                                        .put("translatedRegions", stats.kept)
                                        .put("keptOriginalRegions", analysis.regions.count { it.preserveOriginal })
                                        .put("detectMs", stats.detectMs)
                                        .put("ocrMs", stats.ocrMs)
                                        .put("translateMs", stats.translateMs)
                                        .put("inpaintMs", stats.inpaintMs)
                                        .put("renderMs", stats.renderMs)
                                        .put("pipelineWallMs", stats.wallMs)
                                        .put("promptTokens", stats.promptTokens)
                                        .put("completionTokens", stats.completionTokens)
                                        .put("s6MaskNonzeroPixels", s6MaskPixels)
                                        .put(
                                            "s6MaskCoverageRatio",
                                            s6MaskPixels.toDouble() / (orig.width.toDouble() * orig.height.toDouble()),
                                        )
                                        .put("llmPostAttempts", activePosts.size)
                                        .put("llmPostTotalMs", activePosts.sumOf { it.wallMs })
                                        .put("noImageContent", activePosts.all { it.noImageContent })
                                        .put(
                                            "regionsDetail",
                                            JSONArray().apply {
                                                analysis.regions.forEachIndexed { idx, reg ->
                                                    put(
                                                        JSONObject()
                                                            .put("id", idx)
                                                            .put("direction", reg.direction)
                                                            .put("angle", reg.angle.toDouble())
                                                            .put("onArt", reg.onArt)
                                                            .put("preserveOriginal", reg.preserveOriginal)
                                                            .put("dbgStd", reg.dbgStd.toDouble())
                                                            .put("dbgWhite", reg.dbgWhite.toDouble())
                                                            .put("lineCount", reg.lines.size)
                                                            .put(
                                                                "bbox",
                                                                JSONArray(listOf(reg.x0, reg.y0, reg.x1, reg.y1)),
                                                            )
                                                            .put("sourceText", reg.sourceText)
                                                            .put("translatedText", reg.translatedText),
                                                    )
                                                }
                                            },
                                        )
                                } finally {
                                    outBmp.recycle()
                                    analysis.mask.recycle()
                                }
                            }
                            is PageResult.Skipped -> {
                                skippedPages++
                                row.put("reason", res.reason)
                                    .put("detectMs", res.stats.detectMs)
                                    .put("ocrMs", res.stats.ocrMs)
                                res.analysis?.mask?.recycle()
                            }
                            is PageResult.Failed -> {
                                failedPages++
                                row.put("reason", res.reason)
                            }
                        }
                        row.put("memory", captureMemory())
                        pageReports.put(row)
                        writeReport()
                    } finally {
                        if (!orig.isRecycled) orig.recycle()
                    }
                }
            }
        }

        rootReport
            .put("translatedPages", translatedPages)
            .put("partialPages", partialPages)
            .put("skippedPages", skippedPages)
            .put("failedPages", failedPages)
            .put("totalWallMs", (SystemClock.elapsedRealtimeNanos() - totalStartNs) / 1_000_000.0)
            .put("finalMemory", captureMemory())
        writeReport()

        instrumentation.sendStatus(
            2,
            Bundle().apply {
                putString(
                    "stream",
                    "AIDOKU_REAL_MANGA_AUDIT_SUMMARY=${
                        JSONObject()
                            .put("runTag", runTag)
                            .put("outDir", outDir.absolutePath)
                            .put("inputs", inputs.size)
                            .put("translated", translatedPages)
                            .put("partial", partialPages)
                            .put("skipped", skippedPages)
                            .put("failed", failedPages)
                    }\n",
                )
            },
        )

        assertEquals("No page may fail during live real-manga audit", 0, failedPages)
        assertTrue("Expected at least 2 translated pages", translatedPages >= 2)
    }

    private suspend fun captureInputs(
        instrumentation: android.app.Instrumentation,
        detectorPath: String,
        inputsOutDir: File,
        targetRealCount: Int,
    ): List<InputPage> {
        val collected = ArrayList<InputPage>(targetRealCount + 1)

        // 0. Always include the bundled CC0 fixed vertical punctuation fixture first.
        val cc0Bytes = instrumentation.context.assets.open("native-quality/vertical-punctuation.png").use {
            it.readBytes()
        }
        val cc0File = File(inputsOutDir, "00_cc0_vertical_punct.png").apply { writeBytes(cc0Bytes) }
        collected += InputPage("00_cc0_vertical_punct", cc0File, "cc0-fixture")

        // 1. Fetch diverse interior manga pages from HitomiSource (temporary DPI bypass, restored in finally).
        val manager = Injekt.get<SourceManager>()
        manager.isInitialized.first { it }
        val source = manager.get(HitomiSource.ID) as HitomiSource
        val prefs = source.getSourcePreferences()
        val wasSet = prefs.contains(HitomiSource.PREF_DPI_BYPASS)
        val previousDpi = source.dpiBypassEnabled
        prefs.edit().putBoolean(HitomiSource.PREF_DPI_BYPASS, true).commit()

        try {
            source.client.connectionPool.evictAll()
            val search = withTimeout(60_000) {
                source.getSearchManga(1, "type:manga language:japanese", source.getFilterList())
            }
            check(search.mangas.isNotEmpty()) { "Hitomi search returned 0 Japanese manga galleries" }

            Detector(detectorPath).use { screenDetector ->
                screenDetector.warmUp()
                var realIdx = 0
                for (manga in search.mangas.take(8)) {
                    if (realIdx >= targetRealCount) break
                    val details = runCatching {
                        withTimeout(60_000) { source.getMangaUpdate(manga, emptyList(), true, true) }
                    }.getOrNull() ?: continue
                    val chapter = details.chapters.firstOrNull() ?: continue
                    val pages = runCatching {
                        withTimeout(60_000) { source.getPageList(chapter) }
                    }.getOrNull().orEmpty()
                    if (pages.size < 4) continue

                    // Pick interior candidates avoiding page 0 (cover) and trailing credits.
                    val candidateIndices = linkedSetOf(
                        (pages.size * 0.20).toInt(),
                        (pages.size * 0.35).toInt(),
                        (pages.size * 0.50).toInt(),
                        (pages.size * 0.65).toInt(),
                        (pages.size * 0.80).toInt(),
                    ).filter { it in 1 until (pages.size - 1) }

                    var pickedFromGallery = 0
                    for (pIdx in candidateIndices) {
                        if (realIdx >= targetRealCount || pickedFromGallery >= 2) break
                        val page = pages[pIdx]
                        val bmp = runCatching {
                            withTimeout(60_000) {
                                page.imageUrl = source.getImageUrl(page)
                                source.getImage(page).use { resp ->
                                    check(resp.isSuccessful) { "HTTP ${resp.code}" }
                                    resp.body.byteStream().use { stream ->
                                        val dec = requireNotNull(ImageDecoder.newInstance(stream, false, null))
                                        try {
                                            requireNotNull(dec.decode(sampleSize = 1))
                                        } finally {
                                            dec.recycle()
                                        }
                                    }
                                }
                            }
                        }.getOrNull() ?: continue

                        try {
                            if (bmp.width !in 500..2600 || bmp.height !in 600..3200) continue
                            val det = screenDetector.detect(bmp)
                            val detectedCount = det.lines.size
                            det.textMask.recycle()
                            if (detectedCount < 4) continue

                            realIdx++
                            pickedFromGallery++
                            val stem = String.format(Locale.ROOT, "%02d_real_hitomi", realIdx)
                            val outFile = File(inputsOutDir, "$stem.png")
                            savePng(bmp, outFile)
                            collected += InputPage(stem, outFile, "hitomi-live")
                        } finally {
                            bmp.recycle()
                        }
                    }
                }
            }
        } finally {
            prefs.edit().apply {
                if (wasSet) {
                    putBoolean(
                        HitomiSource.PREF_DPI_BYPASS,
                        previousDpi,
                    )
                } else {
                    remove(HitomiSource.PREF_DPI_BYPASS)
                }
            }.commit()
        }

        check(collected.size >= 2) { "Expected at least 1 real Hitomi manga page in addition to CC0 fixture" }
        return collected
    }

    private fun renderOverlay(orig: Bitmap, regions: List<TextRegion>): Bitmap {
        val out = orig.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.argb(200, 40, 120, 255)
        }
        val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4f
            color = Color.argb(230, 0, 180, 60)
        }
        val keptPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4f
            color = Color.argb(230, 220, 40, 40)
        }
        val artPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4f
            color = Color.argb(230, 255, 165, 0)
        }
        val labelBg = Paint().apply {
            style = Paint.Style.FILL
            color = Color.argb(190, 0, 0, 0)
        }
        val labelFg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 22f
            isFakeBoldText = true
        }
        regions.forEachIndexed { idx, reg ->
            for (ln in reg.lines) {
                val q = ln.quad
                if (q.size >= 4) {
                    val path = android.graphics.Path().apply {
                        moveTo(q[0].x, q[0].y)
                        for (k in 1 until q.size) lineTo(q[k].x, q[k].y)
                        close()
                    }
                    canvas.drawPath(path, linePaint)
                }
            }
            val paint = when {
                reg.preserveOriginal -> keptPaint
                reg.onArt -> artPaint
                else -> activePaint
            }
            canvas.drawRect(reg.x0, reg.y0, reg.x1, reg.y1, paint)
            val tag = "#$idx:${reg.direction}" + if (reg.preserveOriginal) {
                "[K]"
            } else if (reg.onArt) {
                "[A]"
            } else {
                ""
            }
            val tw = labelFg.measureText(tag)
            val tx = reg.x0.coerceIn(0f, (out.width - tw - 8f).coerceAtLeast(0f))
            val ty = (reg.y0 - 4f).coerceIn(24f, out.height.toFloat())
            canvas.drawRect(RectF(tx, ty - 22f, tx + tw + 8f, ty + 4f), labelBg)
            canvas.drawText(tag, tx + 4f, ty - 2f, labelFg)
        }
        return out
    }

    private fun savePng(bitmap: Bitmap, dst: File) {
        dst.outputStream().use { out ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) { "PNG write failed: $dst" }
        }
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun captureMemory(): JSONObject {
        val info = Debug.MemoryInfo().also(Debug::getMemoryInfo)
        val rt = Runtime.getRuntime()
        return JSONObject()
            .put("pssKiB", info.totalPss)
            .put("nativeHeapAllocatedBytes", Debug.getNativeHeapAllocatedSize())
            .put("javaHeapUsedBytes", rt.totalMemory() - rt.freeMemory())
    }
}
