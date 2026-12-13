package mihon.translation

import android.os.Bundle
import android.os.SystemClock
import android.system.Os
import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.LlmProviders
import li.joye.yakuyomi.engine.LlmTranslator
import li.joye.yakuyomi.engine.TranslatorConfig
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.URI
import java.net.URISyntaxException
import java.security.MessageDigest
import java.text.Normalizer
import java.util.UUID

/** Synthetic dense pages through the production translator; structural checks still need semantic review. */
@RunWith(AndroidJUnit4::class)
class DenseTranslationLiveTest {
    @Test
    fun translatesThreeDensePagesWithoutMovingTheirNumberedRegions() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val args = InstrumentationRegistry.getArguments()
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "Isolated audit package required" }
        check(args.getString("liveDenseTranslation") == "true") { "Explicit dense translation opt-in required" }
        val runId = args.getString("liveDenseTranslationRunId").orEmpty()
        check(runId.matches(Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")))
        check(UUID.fromString(runId).toString() == runId) { "Canonical dense translation run UUID required" }
        val base = args.getString("liveTranslationBase").orEmpty()
        val model = args.getString("liveTranslationModel").orEmpty()
        val uri = try {
            URI(base).parseServerAuthority()
        } catch (_: URISyntaxException) {
            null
        }
        check(
            base.isNotBlank() && base.length <= 2048 && base.none { it.isISOControl() || it.isWhitespace() } &&
                uri != null && uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() &&
                uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
                (uri.port == -1 || uri.port in 1..65535),
        ) { "Clean HTTP server base required" }
        check(model.isNotBlank() && model.length <= 256 && model.none(Char::isISOControl)) { "Bounded model required" }
        val phrases = listOf(
            "今日は朝から雨が降っています。駅まで歩く予定なので、出発する前に傘を忘れずに持っていきます。",
            "明日の会議は午後三時に始まります。資料を二部用意して、開始の十分前には会議室に集まってください。",
            "図書館で借りた本はまだ読み終わっていません。返却日を確認して、必要なら今日のうちに延長を申し込みます。",
            "この鍵は私の机の引き出しを開けるものです。玄関の鍵とは違いますから、間違えて持ち帰らないでください。",
            "来週の予定が少し変わりました。水曜日の訪問は中止になりましたが、金曜日の打ち合わせは予定どおりです。",
            "買い物の前に冷蔵庫の中を確認しましょう。牛乳と卵は残っていますが、夕食に使う野菜はもうありません。",
            "公園の入口で待っています。工事中の道は通れないので、池の向こう側にある橋を渡って来てください。",
            "郵便局は駅の北側にあります。荷物を送ったあとで切手も買いたいので、窓口が閉まる前に出かけます。",
            "お茶はまだ熱いので、急いで飲まないでください。少し冷めるまで、机の上に置いておいて大丈夫です。",
            "外の風が強くなってきました。窓を閉める前に、窓際に置いてある紙が飛ばされないように片づけましょう。",
            "携帯電話の電池がほとんど残っていません。帰り道で連絡できなくなると困るので、今のうちに充電します。",
            "先ほど送ったメールには地図を添付し忘れました。正しい集合場所が分かるように、もう一度送ります。",
            "玄関に置いてある鉢植えには、今朝すでに水をあげました。土が乾いていなければ、今日は追加しないでください。",
            "受付では予約した名前を伝えてください。担当者が別の部屋にいる場合は、待合室の椅子に座ってお待ちください。",
            "次のバスは十分ほど遅れるそうです。急いでいるわけではないので、別の路線には乗らずにここで待ちます。",
            "隣の部屋では録音をしています。出入りするときは静かに扉を閉めて、大きな声で話さないようにしましょう。",
            "この書類はまだ確認が終わっていません。修正するところがあるかもしれないので、印刷は明日まで待ってください。",
            "スープの味を見てから塩を加えましょう。先に全部入れてしまうと、味が濃くなりすぎても戻せなくなります。",
            "夕方に川沿いを散歩するつもりです。途中で暗くなるかもしれないので、足元が見える道を選んで歩きます。",
            "忘れ物の傘を受付に預けておきました。持ち主から問い合わせがあったら、色と形を確認してから渡してください。",
            "注文した荷物は明日の午前中に届く予定です。受け取ったら箱を開ける前に、伝票の名前が合っているか確かめます。",
            "切符は片道分だけ購入しました。帰る時間はまだ決めていないので、帰りの切符は駅に着いてから買うつもりです。",
            "週末は家でゆっくり過ごす予定です。天気がよければ洗濯をして、そのあとで読みかけの本を最後まで読みます。",
        )
        check(phrases.size == 23)
        val files = context.filesDir.canonicalFile
        check(files.isDirectory && files.name == "files")
        check(files.parentFile == File(context.applicationInfo.dataDir).canonicalFile)
        val output = File(files, "dense-translation-$runId")
        check(output.canonicalFile == output.absoluteFile && output.parentFile == files && output.mkdir())
        val reportFile = File(output, "result.json")
        val expectedFiles = mutableSetOf(reportFile.name)
        val responseObserver = if (args.getString("liveDenseObserveResponse") ==
            "true"
        ) {
            DenseResponseObserver()
        } else {
            null
        }
        val started = SystemClock.elapsedRealtimeNanos()
        var stage = "READY"
        var activePage = 0
        var attemptedPages = 0
        var completedPages = 0
        var validatedTargets = 0
        var failure: Throwable? = null
        val pages = JSONArray()
        val report = JSONObject().put("schema", 1).put("runId", runId).put("passed", false).put("finalized", false)
            .put("pages", pages).put("pageCount", 3).put("regionsPerPage", 23)
            .put("apiKeyUsed", false).put("requiresHumanSemanticReview", true)
            .put("nativeApiCallsByTest", 0).put("nativeEnginesCreatedByTest", 0).put("modelWeightFilesReadByTest", 0)
            .put("preferencesAccessedByTest", false).put("credentialApisAccessedByTest", false)
            .put("actualHttpAttemptsMeasured", false).put("overallTimeoutMs", 180_000)
            .put("productionHttpCallTimeoutMs", 150_000).put("pageTimingIncludesClientConstructionOrClose", false)
            .put("totalTimingIncludesClientConstructionAndClose", true).put("clock", "elapsedRealtimeNanos")
        if (responseObserver != null) {
            report.put("httpResponseScope", "Last application-interceptor response per page; decoded message content")
                .put("httpObservationEnvelopeByteLimit", DENSE_RESPONSE_BYTE_LIMIT)
        }
        fun checkpoint() {
            check(output.canonicalFile == output.absoluteFile && reportFile.canonicalFile.parentFile == output)
            report.put("stage", stage).put("activePage", activePage).put("elapsedMs", elapsed(started))
                .put("logicalPageBatchesAttempted", attemptedPages).put("pagesCompleted", completedPages)
                .put("validatedTargetCount", validatedTargets)
            val bytes = report.toString(2).toByteArray(Charsets.UTF_8)
            if (bytes.size > 65_536) {
                for (index in 0 until pages.length()) pages.getJSONObject(index).remove("regions")
                report.put("reviewRegionsOmittedBecauseOversize", true)
                error("Private dense translation review report exceeded bound")
            }
            writePrivateFile(reportFile, bytes)
            try {
                instrumentation.sendStatus(
                    2,
                    Bundle().apply {
                        putString(
                            "denseTranslationLiveEvidence",
                            JSONObject().put("stage", stage).put("activePage", activePage)
                                .put("pagesCompleted", completedPages).put("validatedTargetCount", validatedTargets)
                                .put(
                                    "passed",
                                    report.getBoolean("passed"),
                                ).put("finalized", report.getBoolean("finalized"))
                                .put("report", reportFile.path).toString(),
                        )
                    },
                )
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                // The private atomic report and JUnit result remain authoritative if status delivery fails.
            }
        }
        try {
            checkpoint()
            withTimeout(180_000) {
                LlmTranslator(
                    apiKey = "",
                    cfg = TranslatorConfig(
                        provider = "custom",
                        model = model,
                        apiBase = LlmProviders.chatUrlOf(LlmProviders.byId("custom"), base),
                        fromLangName = "Japanese",
                        toLangName = "Korean",
                        sampleSource = "",
                        sampleTarget = "",
                        temperature = 0.0,
                        thinking = false,
                    ),
                ).use { translator ->
                    responseObserver?.attach(translator)
                    for (pageIndex in 0 until 3) {
                        activePage = pageIndex + 1
                        val ordered = when (pageIndex) {
                            1 -> phrases.reversed()
                            2 -> phrases.drop(7) + phrases.take(7)
                            else -> phrases
                        }
                        val markers = ordered.indices.map { activePage * 1000 + it + 1 }
                        val sources = ordered.mapIndexed { index, phrase -> "管理番号${markers[index]}。$phrase" }
                        check(sources.sumOf { it.length } in 1_000..2_000) { "Bounded dense page text required" }
                        val regions = JSONArray().apply {
                            sources.forEachIndexed { index, source ->
                                put(
                                    JSONObject().put(
                                        "id",
                                        index + 1,
                                    ).put("marker", markers[index]).put("source", source),
                                )
                            }
                        }
                        val page = JSONObject().put("page", activePage).put("completed", false).put("regions", regions)
                            .put("sourceCharacterCount", sources.sumOf { it.length })
                        pages.put(page)
                        stage = "PAGE_TRANSLATION"
                        attemptedPages++
                        checkpoint()
                        responseObserver?.reset()
                        val pageStarted = SystemClock.elapsedRealtimeNanos()
                        val result = try {
                            translator.translateDetailed(sources)
                        } finally {
                            page.put("translationElapsedMs", elapsed(pageStarted))
                        }
                        responseObserver?.let { observer ->
                            val capture = observer.capture
                            page.put("httpResponseObservation", capture.state)
                            capture.text?.let { content ->
                                val file = File(output, "message-$activePage.txt")
                                val bytes = content.toByteArray(Charsets.UTF_8)
                                check(!file.exists() && file.canonicalFile.parentFile == output)
                                writePrivateFile(file, bytes)
                                expectedFiles += file.name
                                check(file.readBytes().contentEquals(bytes))
                                page.put("httpMessageFile", file.name).put("httpMessageBytes", bytes.size)
                                    .put(
                                        "httpMessageSha256",
                                        MessageDigest.getInstance("SHA-256").digest(bytes)
                                            .joinToString("") { "%02x".format(it) },
                                    )
                            }
                        }
                        page.put("targetCount", result.translations.size)
                        page.put("apiMessageContentPrefix", result.raw ?: JSONObject.NULL)
                        result.failure?.let {
                            page.put("failureStage", it.stage.name).put("failureKind", it.kind.name)
                            report.put("failureStage", it.stage.name).put("failureKind", it.kind.name)
                        }
                        if (result.error == null) {
                            result.translations.take(sources.size).forEachIndexed { index, target ->
                                regions.getJSONObject(index).put("target", target)
                            }
                        }
                        assertTrue("Dense page request or exact-ID validation failed", result.error == null)
                        assertEquals(
                            "Dense page must return exactly 23 targets",
                            sources.size,
                            result.translations.size,
                        )
                        stage = "PAGE_VALIDATION"
                        val nonblank = result.translations.map { it.isNotBlank() }
                        val hangul = result.translations.map { Regex("[가-힣]").containsMatchIn(it) }
                        val markerMatches = result.translations.mapIndexed { index, target ->
                            retainsOwnMarker(target, markers[index])
                        }
                        page.put("targetsNonblank", JSONArray(nonblank)).put("targetsContainHangul", JSONArray(hangul))
                            .put("targetsRetainOwnMarker", JSONArray(markerMatches))
                        checkpoint()
                        assertTrue("Every dense target must be nonblank", nonblank.all { it })
                        assertTrue("Every dense target must contain Korean", hangul.all { it })
                        assertTrue("Dense target markers were missing, duplicated, or moved", markerMatches.all { it })
                        if (responseObserver != null) {
                            check(page.has("httpMessageFile")) {
                                "Complete successful HTTP response observation required"
                            }
                        }
                        page.put("completed", true)
                        completedPages++
                        validatedTargets += result.translations.size
                        checkpoint()
                    }
                }
            }
            assertEquals(3, completedPages)
            assertEquals(69, validatedTargets)
            check(elapsed(started) <= 180_000.0) { "Overall dense translation deadline exceeded" }
        } catch (error: Throwable) {
            failure = error
            report.put("firstFailureStage", stage).put("firstFailurePage", activePage)
                .put("failureClass", error.javaClass.simpleName)
        } finally {
            try {
                check(output.list()?.toSet() == expectedFiles) { "Unexpected owned report inventory" }
            } catch (error: Throwable) {
                val previous = failure
                failure = preserveFailure(previous, error)
                if (previous == null) report.put("firstFailureStage", "REPORT_INVENTORY")
            }
            failure?.let { report.put("failureClass", it.javaClass.simpleName) }
            stage = if (failure == null) "COMPLETED" else "FAILED"
            report.put("passed", failure == null).put("finalized", true)
            try {
                checkpoint()
            } catch (error: Throwable) {
                failure = preserveFailure(failure, error)
            }
        }
        failure?.let { throw it }
    }

    @Test
    fun markerCheckAcceptsFullwidthDigitsAndRejectsMissingDuplicatedOrBorrowedNumbers() {
        assertTrue(retainsOwnMarker("관리번호１００１. 안녕하세요.", 1001))
        assertFalse(retainsOwnMarker("안녕하세요.", 1001))
        assertFalse(retainsOwnMarker("관리번호1001, 다시1001. 안녕하세요.", 1001))
        assertFalse(retainsOwnMarker("관리번호2001. 안녕하세요.", 1001))
        assertFalse(retainsOwnMarker("관리번호1001과1002. 안녕하세요.", 1001))
        assertFalse(retainsOwnMarker("관리번호10012. 안녕하세요.", 1001))
        assertTrue(retainsOwnMarker("관리번호1001. 오후 3시입니다.", 1001))
        assertFalse(retainsOwnMarker("관리번호1001과4001. 안녕하세요.", 1001))
        assertFalse(retainsOwnMarker("관리번호1001과００００. 안녕하세요.", 1001))
    }

    @Test
    fun observationKeepsLateMarkersAndLeavesTheResponseReadable() {
        fun checkCapture(body: String, state: String, content: String? = null) {
            val response = Response.Builder().protocol(Protocol.HTTP_1_1)
                .request(Request.Builder().url("http://localhost/").build()).code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
            response.use {
                val captured = DenseResponseObserver().observe(it)
                assertEquals(state, captured.state)
                assertEquals(content, captured.text)
                assertEquals(body, it.body.string())
            }
        }
        val content = "<|1|>" + "중립 ".repeat(100) + "\n<|2|>관리번호 2222"
        val envelope = JSONObject().put(
            "choices",
            JSONArray().put(
                JSONObject().put(
                    "message",
                    JSONObject().put("content", content),
                ),
            ),
        ).toString()
        checkCapture(envelope, "COMPLETE", content)
        checkCapture("x".repeat(65_537), "ENVELOPE_TOO_LARGE")
        checkCapture("{}", "UNREADABLE_ENVELOPE")
    }

    private fun retainsOwnMarker(target: String, marker: Int): Boolean {
        val normalized = Normalizer.normalize(target, Normalizer.Form.NFKC)
        // These pages contain one four-digit identifier per region and may contain shorter quantities.
        return Regex("""\p{Nd}{4,}""").findAll(normalized).singleOrNull()?.value == marker.toString()
    }

    private fun writePrivateFile(file: File, bytes: ByteArray) {
        val atomic = AtomicFile(file)
        val stream = atomic.startWrite()
        try {
            Os.fchmod(stream.fd, 0x180) // 0600
            stream.write(bytes)
            atomic.finishWrite(stream)
        } catch (error: Throwable) {
            try {
                atomic.failWrite(stream)
            } catch (cleanup: Throwable) {
                throw preserveFailure(error, cleanup)
            }
            throw error
        }
    }

    private fun elapsed(started: Long) = (SystemClock.elapsedRealtimeNanos() - started) / 1_000_000.0

    private fun preserveFailure(previous: Throwable?, cleanup: Throwable): Throwable {
        if (previous === cleanup) return cleanup
        if (previous == null || cleanup is VirtualMachineError || cleanup is ThreadDeath || cleanup is LinkageError) {
            previous?.let(cleanup::addSuppressed)
            return cleanup
        }
        previous.addSuppressed(cleanup)
        return previous
    }
}

private const val DENSE_RESPONSE_BYTE_LIMIT = 65_536

/** Only attached to the opt-in synthetic fixture. The production translator still consumes its original response. */
private class DenseResponseObserver : Interceptor {
    data class Capture(val state: String, val text: String? = null)

    @Volatile
    var capture = Capture("NO_RESPONSE")
        private set

    fun reset() {
        capture = Capture("NO_RESPONSE")
    }

    fun attach(translator: LlmTranslator) {
        val field = LlmTranslator::class.java.getDeclaredField("client").apply { isAccessible = true }
        val original = field.get(translator) as OkHttpClient
        field.set(translator, original.newBuilder().addInterceptor(this).build())
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        try {
            capture = observe(response)
            return response
        } catch (error: Throwable) {
            response.close()
            throw error
        }
    }

    fun observe(response: Response): Capture {
        if (!response.isSuccessful) return Capture("HTTP_${response.code}")
        return try {
            response.peekBody(DENSE_RESPONSE_BYTE_LIMIT + 1L).use { copy ->
                if (copy.contentLength() > DENSE_RESPONSE_BYTE_LIMIT) return Capture("ENVELOPE_TOO_LARGE")
                val json = copy.source().readString(copy.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8)
                val message = JSONObject(json).getJSONArray("choices").getJSONObject(0).getJSONObject("message")
                val content = message.opt("content") as? String ?: return Capture("NO_TEXT_CONTENT")
                if (content.toByteArray(Charsets.UTF_8).size > DENSE_RESPONSE_BYTE_LIMIT) {
                    return Capture("CONTENT_TOO_LARGE")
                }
                Capture("COMPLETE", content)
            }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            Capture("UNREADABLE_ENVELOPE")
        }
    }
}
