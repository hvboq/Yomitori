package mihon.translation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.Detector
import li.joye.yakuyomi.engine.EngineConfig
import li.joye.yakuyomi.engine.FailureKind
import li.joye.yakuyomi.engine.Inpainter
import li.joye.yakuyomi.engine.InpainterConfig
import li.joye.yakuyomi.engine.LlmModels
import li.joye.yakuyomi.engine.LlmProviders
import li.joye.yakuyomi.engine.LlmTranslator
import li.joye.yakuyomi.engine.ModelSource
import li.joye.yakuyomi.engine.Ocr
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.Pipeline
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.RenderConfig
import li.joye.yakuyomi.engine.Renderer
import li.joye.yakuyomi.engine.TextLine
import li.joye.yakuyomi.engine.TextOrientation
import li.joye.yakuyomi.engine.TextRegion
import li.joye.yakuyomi.engine.Translator
import li.joye.yakuyomi.engine.TranslatorConfig
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class TranslationReliabilityTest {
    private fun response(content: String, finish: String = "stop", refusal: String? = null): String = JSONObject().put(
        "choices",
        JSONArray().put(
            JSONObject().put("finish_reason", finish).put(
                "message",
                JSONObject().put("content", content).put("refusal", refusal ?: JSONObject.NULL),
            ),
        ),
    ).toString()

    private fun translator(server: OneResponseServer, endpoint: String = server.url) = LlmTranslator(
        "",
        TranslatorConfig(
            provider = "custom",
            apiBase = endpoint,
            model = "fixture",
            sampleSource = "",
            sampleTarget = "",
        ),
    )

    @Test
    fun rejectsMissingWrongDuplicateTruncatedAndRefusedResponses() = runBlocking<Unit> {
        val bad = listOf(
            response("<|1|>하나"),
            response("<|1|>하나\n<|99|>둘"),
            response("<|1|>하나\n<|1|>둘"),
            response("<|1|>하나\n<|2|>둘", "length"),
            response("<|1|>하나\n<|2|>둘", refusal = "refused"),
        )
        for (body in bad) {
            OneResponseServer { it.reply(body) }.use { server ->
                val result = translator(server).translateDetailed(listOf("一", "二"))
                assertNotNull(body, result.error)
                assertEquals(listOf("一", "二"), result.translations)
            }
        }
    }

    @Test
    fun preservesMultilineAndSameLineTranslationsOverHttp() = runBlocking<Unit> {
        OneResponseServer { it.reply(response("<|2|>둘 <|1|>하나\n계속")) }.use { server ->
            val result = translator(server).translateDetailed(listOf("一", "二"))
            assertNull(result.error)
            assertEquals(listOf("하나\n계속", "둘"), result.translations)
        }
    }

    @Test
    fun limitsDeclaredAndUnknownLengthResponseBodies() = runBlocking<Unit> {
        for (declared in listOf(true, false)) {
            OneResponseServer { socket -> socket.reply("x".repeat(1024 * 1024 + 1), declared) }.use { server ->
                val result = translator(server).translateDetailed(listOf("一"))
                assertTrue(result.error.orEmpty(), result.error.orEmpty().contains("exceeds 1 MiB"))
            }
        }
    }

    @Test
    fun oversizedRateLimitBodyKeepsItsStatusAndTheSourcePage() = runBlocking<Unit> {
        val queries = listOf("一", "二")
        for (declared in listOf(true, false)) {
            OneResponseServer { it.reply("x".repeat(1024 * 1024 + 1), declared, status = 429) }.use { server ->
                val result = translator(server).use { it.translateDetailed(queries) }
                assertEquals("HTTP 429", result.error)
                assertEquals(FailureKind.RATE_LIMIT, result.failure?.kind)
                assertEquals(queries, result.translations)
            }
        }
    }

    @Test
    fun discoveryKeepsAuthStatusForAnOversizedErrorWithoutAContentLength() = runBlocking<Unit> {
        OneResponseServer("GET") { socket ->
            socket.reply("x".repeat(1024 * 1024 + 1), declared = false, status = 401)
        }.use { server ->
            assertTrue(LlmModels.list(server.url, ModelSource.OPENAI, "").isEmpty())
            assertEquals("HTTP 401", LlmModels.lastError)
        }
    }

    @Test
    fun interruptedErrorDetailStillReportsBadRequest() = runBlocking<Unit> {
        OneResponseServer { socket ->
            // Terminate the connection after the headers, before the promised detail arrives.
            val headers = "HTTP/1.1 400 Bad Request\r\nContent-Length: 20\r\nConnection: close\r\n\r\n"
            socket.getOutputStream().write(headers.toByteArray())
        }.use { server ->
            val result = translator(server).use { it.translateDetailed(listOf("一")) }
            assertEquals("HTTP 400", result.error)
            assertEquals(FailureKind.HTTP_REQUEST, result.failure?.kind)
        }
    }

    @Test
    fun cancellationClosesSocketBeforeHeadersAndDuringBodyRead() = runBlocking<Unit> {
        for (bodyStarted in listOf(false, true)) {
            val disconnected = CountDownLatch(1)
            OneResponseServer { socket ->
                if (bodyStarted) {
                    socket.getOutputStream().write(
                        "HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n{\"choices\":".toByteArray(),
                    )
                    socket.getOutputStream().flush()
                }
                if (socket.getInputStream().read() == -1) disconnected.countDown()
            }.use { server ->
                val work = async { translator(server).translateDetailed(listOf("一")) }
                withTimeout(5000) { while (server.received.count != 0L) delay(10) }
                // Allow the callback to start reading the deliberately incomplete body.
                delay(100)
                withTimeout(2000) { work.cancelAndJoin() }
                assertTrue("Cancelled HTTP socket remained open", disconnected.await(2, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun modelDiscoverySupportsEmptyKeysAndKeepsGeminiKeysOutOfUrls() = runBlocking<Unit> {
        OneResponseServer("GET") { it.reply("{\"data\":[{\"id\":\"local-model\"}]}") }.use { server ->
            assertEquals(listOf("local-model"), LlmModels.list(server.url, ModelSource.OPENAI, "").map { it.id })
            assertFalse(server.requestHeaders.containsKey("authorization"))
        }
        OneResponseServer("GET") {
            val model = "{\"name\":\"models/test-model\",\"supportedGenerationMethods\":[\"generateContent\"]}"
            it.reply("{\"models\":[$model]}")
        }.use { server ->
            val models = LlmModels.list(server.url, ModelSource.GEMINI, "test-only-secret")
            assertEquals(listOf("test-model"), models.map { it.id })
            assertEquals("test-only-secret", server.requestHeaders["x-goog-api-key"])
            assertFalse(server.requestLine.contains("test-only-secret"))
            assertFalse(server.requestLine.contains("key="))
        }
    }

    @Test
    fun baseOptionsReachTheModelListWithoutChangingItsPath() = runBlocking<Unit> {
        OneResponseServer("GET") { it.reply("""{"data":[{"id":"fixture"}]}""") }.use { server ->
            val base =
                server.url.substringBefore("/v1/") + "/team/chat/completions-gateway/v1/?view=a%2Fb&view=c#mobile"
            val endpoint = LlmProviders.modelsUrlOf(LlmProviders.byId("custom"), base)
            assertEquals(listOf("fixture"), LlmModels.list(endpoint, ModelSource.OPENAI, "").map { it.id })
            assertEquals("GET /team/chat/completions-gateway/v1/models?view=a%2Fb&view=c HTTP/1.1", server.requestLine)
        }
    }

    @Test
    fun baseOptionsReachTheChatRouteWithoutChangingItsPath() = runBlocking<Unit> {
        OneResponseServer { it.reply(response("<|1|>하나")) }.use { server ->
            val base =
                server.url.substringBefore("/v1/") + "/team/chat/completions-gateway/v1/?view=a%2Fb&view=c#mobile"
            val endpoint = LlmProviders.chatUrlOf(LlmProviders.byId("custom"), base)
            val result = translator(server, endpoint).translateDetailed(listOf("一"))
            assertEquals(
                "POST /team/chat/completions-gateway/v1/chat/completions?view=a%2Fb&view=c HTTP/1.1",
                server.requestLine,
            )
            assertEquals(listOf("하나"), result.translations)
            assertEquals(null, result.error)
        }
    }

    @Test
    fun aModelListAddressPostsTranslationsToItsSiblingChatRoute() = runBlocking<Unit> {
        OneResponseServer { it.reply(response("<|1|>하나")) }.use { server ->
            val address = server.url.substringBefore("/v1/") + "/team/v1/models?view=short"
            val endpoint = LlmProviders.chatUrlOf(LlmProviders.byId("custom"), address)
            val result = translator(server, endpoint).translateDetailed(listOf("一"))
            assertEquals("POST /team/v1/chat/completions HTTP/1.1", server.requestLine)
            assertEquals(listOf("하나"), result.translations)
            assertEquals(null, result.error)
        }
    }

    @Test
    fun anExplicitModelListAddressKeepsItsDiscoveryQuery() = runBlocking<Unit> {
        OneResponseServer("GET") { it.reply("""{"data":[{"id":"fixture"}]}""") }.use { server ->
            val address = server.url.substringBefore("/v1/") + "/team/v1/models?view=short"
            val endpoint = LlmProviders.modelsUrlOf(LlmProviders.byId("custom"), address)
            assertEquals(listOf("fixture"), LlmModels.list(endpoint, ModelSource.OPENAI, "").map { it.id })
            assertEquals("GET /team/v1/models?view=short HTTP/1.1", server.requestLine)
        }
    }

    @Test
    fun invalidUtf8InATranslationKeepsTheSource() = runBlocking<Unit> {
        val body = response("<|1|>안~녕").encodeToByteArray()
        body[body.indexOf('~'.code.toByte())] = 0xff.toByte()
        OneResponseServer { it.reply(body) }.use { server ->
            translator(server).use { client ->
                val result = client.translateDetailed(listOf("こんにちは"))
                assertEquals(FailureKind.INVALID_RESPONSE, result.failure?.kind)
                assertEquals(listOf("こんにちは"), result.translations)
            }
        }
    }

    @Test
    fun invalidUtf8InAModelIdIsAnInvalidResponse() = runBlocking<Unit> {
        val body = """{"data":[{"id":"model-~"}]}""".encodeToByteArray()
        body[body.indexOf('~'.code.toByte())] = 0xff.toByte()
        OneResponseServer("GET") { it.reply(body) }.use { server ->
            val result = LlmModels.listDetailed(server.url, ModelSource.OPENAI, "")
            assertEquals(FailureKind.INVALID_RESPONSE, result.failure)
            assertTrue(result.models.isEmpty())
        }
    }

    @Test
    fun validReplacementCharactersAndDeclaredCharsetsSurviveDecoding() = runBlocking<Unit> {
        val target = "안�녕"
        for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16LE)) {
            val body = response("<|1|>$target").toByteArray(charset)
            OneResponseServer {
                it.reply(body, contentType = "application/json; charset=${charset.name()}")
            }.use { server ->
                translator(server).use { client ->
                    val result = client.translateDetailed(listOf("こんにちは"))
                    assertNull(result.error)
                    assertEquals(listOf(target), result.translations)
                }
            }
        }
    }

    @Test
    fun openAiDiscoveryKeepsUsableIdsFromAMixedList() = runBlocking<Unit> {
        val body = """{"data":[{},null,{"id":7},{"id":null},{"id":" "},{"id":"z"},{"id":"a"},{"id":"a"}]}"""
        OneResponseServer("GET") { it.reply(body) }.use { server ->
            val result = LlmModels.listDetailed(server.url, ModelSource.OPENAI, "")
            assertEquals(null, result.failure)
            assertEquals(listOf("a", "z"), result.models.map { it.id })
        }
    }

    @Test
    fun geminiDiscoveryKeepsOnlyUsableChatModelIds() = runBlocking<Unit> {
        val body = """{"models":[null,{"supportedGenerationMethods":["generateContent"]},
            {"name":"models/","supportedGenerationMethods":["generateContent"]},
            {"name":"models/embed","supportedGenerationMethods":["embedContent"]},
            {"name":"models/chat","supportedGenerationMethods":["generateContent"]},
            {"name":"models/chat","supportedGenerationMethods":["generateContent"]}]}"""
        OneResponseServer("GET") { it.reply(body) }.use { server ->
            val result = LlmModels.listDetailed(server.url, ModelSource.GEMINI, "")
            assertEquals(null, result.failure)
            assertEquals(listOf("chat"), result.models.map { it.id })
        }
    }

    @Test
    fun discoveryDistinguishesMalformedRowsFromAnEmptyCompatibleList() = runBlocking<Unit> {
        for ((source, body) in listOf(
            ModelSource.OPENAI to """{"data":[{"id":null}]}""",
            ModelSource.GEMINI to """{"models":[{"name":7,"supportedGenerationMethods":["generateContent"]}]}""",
        )) {
            OneResponseServer("GET") { it.reply(body) }.use { server ->
                val result = LlmModels.listDetailed(server.url, source, "")
                assertEquals(FailureKind.INVALID_RESPONSE, result.failure)
                assertTrue(result.models.isEmpty())
            }
        }
        val embeddings = """{"models":[{"name":"models/embed","supportedGenerationMethods":["embedContent"]}]}"""
        OneResponseServer("GET") { it.reply(embeddings) }.use { server ->
            val result = LlmModels.listDetailed(server.url, ModelSource.GEMINI, "")
            assertEquals(null, result.failure)
            assertTrue(result.models.isEmpty())
        }
    }

    @Test
    fun modelDiscoveryKeepsFailuresWithTheirOwnRequest() = runBlocking<Unit> {
        val release = CountDownLatch(1)
        OneResponseServer("GET") {
            check(release.await(10, TimeUnit.SECONDS))
            it.reply("{}", status = 401)
        }.use { denied ->
            val pending = async { LlmModels.listDetailed(denied.url, ModelSource.OPENAI, "") }
            try {
                withTimeout(5_000) { while (denied.received.count != 0L) delay(10) }
                val empty = OneResponseServer("GET") { it.reply("{\"data\":[]}") }.use { server ->
                    LlmModels.listDetailed(server.url, ModelSource.OPENAI, "")
                }
                release.countDown()
                val failed = pending.await()
                assertEquals(FailureKind.AUTH, failed.failure)
                assertTrue(failed.models.isEmpty())
                assertEquals(null, empty.failure)
                assertTrue(empty.models.isEmpty())
                assertEquals("HTTP 401", LlmModels.lastError)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun modelDiscoveryDoesNotFollowRedirectsOrExposeReflectedCredentials() = runBlocking<Unit> {
        OneResponseServer("GET") { it.reply("{\"data\":[]}") }.use { destination ->
            OneResponseServer("GET") { socket ->
                socket.getOutputStream().apply {
                    val headers = "HTTP/1.1 302 Found\r\nLocation: ${destination.url}\r\n" +
                        "Content-Length: 0\r\nConnection: close\r\n\r\n"
                    write(headers.toByteArray())
                    flush()
                }
            }.use { origin ->
                assertTrue(LlmModels.list(origin.url, ModelSource.OPENAI, "test-only-secret").isEmpty())
                assertEquals("HTTP 302", LlmModels.lastError)
                assertEquals(1L, destination.received.count)
            }
        }
        OneResponseServer("GET") { socket ->
            socket.getOutputStream().apply {
                val body = "credential reflected: test-only-secret".toByteArray()
                val headers = "HTTP/1.1 401 Unauthorized\r\nContent-Length: ${body.size}\r\n" +
                    "Connection: close\r\n\r\n"
                write(headers.toByteArray())
                write(body)
                flush()
            }
        }.use { server ->
            assertTrue(LlmModels.list(server.url, ModelSource.OPENAI, "test-only-secret").isEmpty())
            assertEquals("HTTP 401", LlmModels.lastError)
        }
    }

    @Test
    fun openAiNullFinishReasonSucceedsAndNullContentIsInvalid() = runBlocking<Unit> {
        val nullFinish = JSONObject().put(
            "choices",
            JSONArray().put(
                JSONObject()
                    .put("finish_reason", JSONObject.NULL)
                    .put("message", JSONObject().put("content", "<|1|>안녕하세요").put("refusal", JSONObject.NULL)),
            ),
        ).toString()
        OneResponseServer("POST") { it.reply(nullFinish) }.use { server ->
            val translator = LlmTranslator(
                apiKey = "",
                cfg = TranslatorConfig(
                    provider = "custom",
                    apiBase = server.url,
                    model = "neutral-model",
                ),
            )
            try {
                val result = translator.translateDetailed(listOf("こんにちは"))
                assertNull(result.error)
                assertNull(result.failure)
                assertEquals(listOf("안녕하세요"), result.translations)
            } finally {
                translator.close()
            }
        }
        val nullContent = JSONObject().put(
            "choices",
            JSONArray().put(
                JSONObject()
                    .put("finish_reason", "stop")
                    .put("message", JSONObject().put("content", JSONObject.NULL).put("refusal", JSONObject.NULL)),
            ),
        ).toString()
        OneResponseServer("POST") { it.reply(nullContent) }.use { server ->
            val translator = LlmTranslator(
                apiKey = "",
                cfg = TranslatorConfig(
                    provider = "custom",
                    apiBase = server.url,
                    model = "neutral-model",
                ),
            )
            try {
                val result = translator.translateDetailed(listOf("こんにちは"))
                assertNotNull(result.error)
                assertEquals(FailureKind.INVALID_RESPONSE, result.failure?.kind)
            } finally {
                translator.close()
            }
        }
    }

    @Test
    fun structuredContentArrayAndLeadingBomSucceedWhileRefusalAndMalformedPartsFail(): Unit = runBlocking {
        fun arrayResponse(parts: JSONArray): String = JSONObject().put(
            "choices",
            JSONArray().put(
                JSONObject()
                    .put("finish_reason", "stop")
                    .put("message", JSONObject().put("content", parts).put("refusal", JSONObject.NULL)),
            ),
        ).toString()

        // 1. Plain text content part array succeeds.
        val textArray = arrayResponse(
            JSONArray().put(JSONObject().put("type", "text").put("text", "<|1|>하나")),
        )
        OneResponseServer("POST") { it.reply(textArray) }.use { server ->
            val result = translator(server).use { it.translateDetailed(listOf("一")) }
            assertNull(result.error)
            assertEquals(listOf("하나"), result.translations)
        }

        // 2. Leading thinking/reasoning parts followed by text/output_text parts succeed.
        val reasoningThenText = arrayResponse(
            JSONArray()
                .put(JSONObject().put("type", "thinking").put("thinking", "draft"))
                .put(JSONObject().put("type", "reasoning").put("reasoning", "step"))
                .put(JSONObject().put("type", "text").put("text", "<|1|>하"))
                .put(JSONObject().put("type", "output_text").put("text", "나")),
        )
        OneResponseServer("POST") { it.reply(reasoningThenText) }.use { server ->
            val result = translator(server).use { it.translateDetailed(listOf("一")) }
            assertNull(result.error)
            assertEquals(listOf("하나"), result.translations)
        }

        // 3. Single leading UTF-8 BOM before JSON body succeeds for both LlmTranslator and LlmModels.
        OneResponseServer("POST") { it.reply("\uFEFF" + response("<|1|>하나")) }.use { server ->
            val result = translator(server).use { it.translateDetailed(listOf("一")) }
            assertNull(result.error)
            assertEquals(listOf("하나"), result.translations)
        }
        OneResponseServer("GET") { it.reply("\uFEFF{\"data\":[{\"id\":\"bom-openai\"}]}") }.use { server ->
            val result = LlmModels.listDetailed(server.url, ModelSource.OPENAI, "")
            assertNull(result.failure)
            assertEquals(listOf("bom-openai"), result.models.map { it.id })
        }
        val geminiBom = "\uFEFF{\"models\":[{\"name\":\"models/bom-gemini\"," +
            "\"supportedGenerationMethods\":[\"generateContent\"]}]}"
        OneResponseServer("GET") { it.reply(geminiBom) }.use { server ->
            val result = LlmModels.listDetailed(server.url, ModelSource.GEMINI, "")
            assertNull(result.failure)
            assertEquals(listOf("bom-gemini"), result.models.map { it.id })
        }

        // 4. Refusal parts, trailing reasoning, missing/non-string fields, and non-string/non-array content fail.
        val invalidBodies = listOf(
            arrayResponse(JSONArray()),
            arrayResponse(JSONArray().put(JSONObject().put("type", "thinking").put("thinking", "only"))),
            arrayResponse(
                JSONArray()
                    .put(JSONObject().put("type", "text").put("text", "<|1|>하나"))
                    .put(JSONObject().put("type", "reasoning").put("reasoning", "after")),
            ),
            arrayResponse(JSONArray().put(JSONObject().put("type", "refusal").put("refusal", "no"))),
            arrayResponse(JSONArray().put(JSONObject().put("type", "image_url").put("url", "x"))),
            arrayResponse(JSONArray().put(JSONObject().put("type", "text").put("text", 123))),
            arrayResponse(JSONArray().put(JSONObject().put("type", "text"))),
            arrayResponse(JSONArray().put("raw-string")),
            JSONObject().put(
                "choices",
                JSONArray().put(
                    JSONObject().put("finish_reason", "stop")
                        .put("message", JSONObject().put("content", 42)),
                ),
            ).toString(),
            JSONObject().put(
                "choices",
                JSONArray().put(
                    JSONObject().put("finish_reason", "stop")
                        .put("message", JSONObject().put("content", JSONObject())),
                ),
            ).toString(),
        )
        for (body in invalidBodies) {
            OneResponseServer("POST") { it.reply(body) }.use { server ->
                val result = translator(server).use { it.translateDetailed(listOf("一")) }
                assertNotNull(body, result.error)
                assertEquals(body, FailureKind.INVALID_RESPONSE, result.failure?.kind)
                assertEquals(listOf("一"), result.translations)
            }
        }
    }

    @Test
    fun narrowReflowBubbleWithLargeFontMaxFitsSmallerFontWithoutThrowing() {
        val page = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888).apply {
            Canvas(this).apply {
                drawColor(Color.BLACK)
                drawRect(60f, 30f, 100f, 170f, Paint().apply { color = Color.WHITE })
            }
        }
        try {
            val line = TextLine(
                listOf(Pt(74f, 40f), Pt(86f, 40f), Pt(86f, 160f), Pt(74f, 160f)),
                0.95f,
            ).apply {
                text = "あ"
                direction = "v"
            }
            val region = TextRegion(
                lines = listOf(line),
                direction = "v",
                angle = 0f,
                cx = 80f,
                cy = 100f,
                boxW = 12f,
                boxH = 120f,
            ).apply { translatedText = "가" }
            val rendered = Renderer.render(
                page,
                listOf(region),
                RenderConfig(
                    fontSizeMin = 9,
                    fontSizeMax = 120,
                    fontBorder = true,
                    orientation = TextOrientation.HORIZONTAL,
                ),
            )
            try {
                assertEquals(200, rendered.width)
                assertEquals(200, rendered.height)
            } finally {
                rendered.recycle()
            }
        } finally {
            page.recycle()
        }
    }

    @Test
    fun nativePipelineRejectsIncompleteResultsKeepsExcludedPixelsAndReportsAotFailure() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        Injekt.get<TranslationEngineService>().shutdown() // Avoid retaining a second set of native models.
        val models = File(context.filesDir, "models")
        val alphabet = context.assets.open("models/alphabet-all-v5.txt").bufferedReader().use { it.readLines() }
        val page = Bitmap.createBitmap(1200, 1200, Bitmap.Config.ARGB_8888).apply {
            Canvas(this).apply {
                drawColor(Color.WHITE)
                // A neutral gradient remains easy to OCR but is deliberately not a verified flat
                // background. The released-AOT test below must actually reach native inference.
                drawRect(
                    0f,
                    0f,
                    1200f,
                    1200f,
                    Paint().apply {
                        shader = LinearGradient(
                            0f,
                            0f,
                            1200f,
                            0f,
                            Color.WHITE,
                            Color.rgb(215, 215, 215),
                            Shader.TileMode.CLAMP,
                        )
                    },
                )
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 72f
                }
                drawText("こんにちは。", 150f, 250f, paint)
                drawText("よろしくお願いします。", 150f, 950f, paint)
            }
        }
        val original = IntArray(page.width * page.height).also {
            page.getPixels(it, 0, page.width, 0, 0, page.width, page.height)
        }
        var mode = "missing"
        var regionCount = 0
        val fake = object : Translator {
            override suspend fun translate(queries: List<String>): List<String> {
                regionCount = queries.size
                return when (mode) {
                    "missing" -> queries.dropLast(1)
                    "mixed" -> queries.mapIndexed { i, text -> if (i == 0) "안녕하세요." else text }
                    else -> queries.map { "안녕하세요." }
                }
            }
        }
        val detector = Detector(File(models, "dbnet_detect.ncnn.param").path)
        val ocr = Ocr(File(models, "ocr_48px_ctc.ncnn.param").path, alphabet)
        val inpainter = Inpainter(File(models, "mit_aot_fixed512.ncnn.param").path, InpainterConfig(tileSize = 512))
        Pipeline(
            detector,
            ocr,
            fake,
            inpainter,
            EngineConfig(render = RenderConfig(orientation = TextOrientation.HORIZONTAL)),
        ).use { pipeline ->
            try {
                val missing = pipeline.translatePage(page)
                assertTrue(missing.toString(), missing is PageResult.Failed)
                assertTrue("Fixture must contain distinct regions", regionCount >= 2)
                mode = "mixed"
                val mixed = pipeline.translatePage(page)
                assertTrue(mixed.toString(), mixed is PageResult.Translated)
                mixed as PageResult.Translated
                try {
                    assertFalse(requireNotNull(mixed.analysis?.progress).hasPending)
                    assertEquals(1, mixed.analysis!!.regions.count { !it.preserveOriginal })
                    assertTrue(mixed.analysis!!.regions.any { it.preserveOriginal })
                    val kept = mixed.analysis!!.regions.single { !it.preserveOriginal }
                    // Compare the opposite half of the image, containing the excluded original text.
                    val y = if (kept.y0 < 600) 600 else 0
                    val before = IntArray(1200 * 600)
                    val after = IntArray(before.size)
                    page.getPixels(before, 0, 1200, 0, y, 1200, 600)
                    mixed.page.getPixels(after, 0, 1200, 0, y, 1200, 600)
                    assertArrayEquals("Excluded lettering pixels changed", before, after)
                    assertFalse(page.sameAs(mixed.page))
                } finally {
                    mixed.page.recycle()
                    mixed.analysis?.mask?.recycle()
                }
                // JNI explicitly returns -1 for a released (zero) handle; this exercises a real native error.
                inpainter.close()
                mode = "all"
                val failed = pipeline.translatePage(page)
                assertTrue(failed.toString(), failed is PageResult.Failed)
                assertTrue((failed as PageResult.Failed).reason, failed.reason.contains("rc=-1"))
                // A native OCR failure must not become OCR-empty/Skipped (which would mark the page done).
                ocr.close()
                val ocrFailed = pipeline.translatePage(page)
                assertTrue(ocrFailed.toString(), ocrFailed is PageResult.Failed)
                assertTrue((ocrFailed as PageResult.Failed).reason, ocrFailed.reason.startsWith("ocr:"))
                val after = IntArray(original.size).also {
                    page.getPixels(it, 0, page.width, 0, 0, page.width, page.height)
                }
                assertArrayEquals(original, after)
            } finally {
                page.recycle()
            }
        }
    }
}

/** One local HTTP request; no external endpoint or API key is used. */
private class OneResponseServer(expectedMethod: String = "POST", respond: (Socket) -> Unit) : AutoCloseable {
    private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
    val received = CountDownLatch(1)
    val url = "http://127.0.0.1:${server.localPort}/v1/chat/completions"

    @Volatile var requestLine = ""

    @Volatile var requestHeaders: Map<String, String> = emptyMap()
    private val worker = thread(isDaemon = true, name = "translation-reliability-http") {
        try {
            server.accept().use { socket ->
                socket.soTimeout = 5000
                val input = socket.getInputStream()
                fun line(): String {
                    val bytes = java.io.ByteArrayOutputStream()
                    while (true) {
                        val byte = input.read()
                        check(byte >= 0)
                        if (byte == 10) return bytes.toString("UTF-8").trimEnd('\r')
                        bytes.write(byte)
                    }
                }
                requestLine = line()
                check(requestLine.startsWith("$expectedMethod "))
                var length = 0
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val header = line()
                    if (header.isEmpty()) break
                    headers[header.substringBefore(':').lowercase()] = header.substringAfter(':').trim()
                    if (header.startsWith("Content-Length:", ignoreCase = true)) {
                        length =
                            header.substringAfter(':').trim().toInt()
                    }
                }
                requestHeaders = headers
                java.io.DataInputStream(input).readFully(ByteArray(length))
                received.countDown()
                respond(socket)
            }
        } catch (_: java.io.IOException) {
            // Expected when the bounded reader or cancellation closes the socket early.
        }
    }

    override fun close() {
        server.close()
        worker.join(6000)
    }
}

private fun Socket.reply(body: String, declared: Boolean = true, status: Int = 200) =
    reply(body.encodeToByteArray(), declared, status)

private fun Socket.reply(
    bytes: ByteArray,
    declared: Boolean = true,
    status: Int = 200,
    contentType: String = "application/json",
) {
    val length = if (declared) "Content-Length: ${bytes.size}\r\n" else ""
    getOutputStream().apply {
        val headers = "HTTP/1.1 $status Fixture\r\nContent-Type: $contentType\r\n${length}Connection: close\r\n\r\n"
        write(headers.toByteArray())
        write(bytes)
        flush()
    }
}
