package mihon.translation

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import li.joye.yakuyomi.engine.FailureKind
import li.joye.yakuyomi.engine.LlmTranslator
import li.joye.yakuyomi.engine.ProcessingFailure
import li.joye.yakuyomi.engine.ProcessingStage
import li.joye.yakuyomi.engine.TranslatorConfig
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/** Loopback regression tests for [LlmTranslator.translateDetailed] thinking fallback and retry budget. */
@RunWith(AndroidJUnit4::class)
class LlmThinkingFallbackTest {

    @Test(timeout = 30_000)
    fun customProviderWithoutThinkingFieldDoesNotRetryOnThinking400() = runBlocking(Dispatchers.IO) {
        withFixture("custom", "custom-no-thinking-fallback", { 400 }) { cfg, bodies ->
            val result = translate(cfg, QUERIES)

            assertEquals(1, bodies.size)
            assertNoThinking(bodies[0])
            assertQueries(bodies[0], QUERIES)
            assertHttpFailure(result, 400, FailureKind.HTTP_REQUEST)
        }
    }

    @Test(timeout = 30_000)
    fun failedStrippedRetryDoesNotPoisonNextClientThinkingAttempt() = runBlocking(Dispatchers.IO) {
        withFixture("deepseek", "deepseek-no-poison", { n -> if (n <= 2) 400 else 200 }) { cfg, bodies ->
            assertHttpFailure(translate(cfg, QUERIES), 400, FailureKind.HTTP_REQUEST)
            assertEquals(2, bodies.size)
            assertDeepSeekThinkingOff(bodies[0])
            assertNoThinking(bodies[1])
            assertQueries(bodies[0], QUERIES)
            assertEquals(nonThinkingFields(bodies[0]), nonThinkingFields(bodies[1]))

            assertSucceeded(translate(cfg, SECOND_QUERIES))
            assertEquals(3, bodies.size)
            assertDeepSeekThinkingOff(bodies[2])
            assertQueries(bodies[2], SECOND_QUERIES)
            assertEquals(nonThinkingFields(bodies[0]) - "messages", nonThinkingFields(bodies[2]) - "messages")
        }
    }

    @Test(timeout = 30_000)
    fun thinkingRejectionFollowedBy503RetriesWithoutThinkingAndRemembersFallback() = runBlocking(Dispatchers.IO) {
        val status = { n: Int ->
            when (n) {
                1 -> 400
                2 -> 503
                else -> 200
            }
        }
        withFixture("deepseek", "deepseek-503-stripped-remember", status) { cfg, bodies ->
            assertSucceeded(translate(cfg, QUERIES))
            assertEquals(3, bodies.size)
            assertDeepSeekThinkingOff(bodies[0])
            assertNoThinking(bodies[1])
            assertNoThinking(bodies[2])
            assertQueries(bodies[0], QUERIES)
            assertEquals(nonThinkingFields(bodies[0]), nonThinkingFields(bodies[1]))
            assertEquals(nonThinkingFields(bodies[0]), nonThinkingFields(bodies[2]))

            assertSucceeded(translate(cfg, SECOND_QUERIES))
            assertEquals(4, bodies.size)
            assertNoThinking(bodies[3])
            assertQueries(bodies[3], SECOND_QUERIES)
            assertEquals(nonThinkingFields(bodies[0]) - "messages", nonThinkingFields(bodies[3]) - "messages")
        }
    }

    @Test(timeout = 30_000)
    fun thinkingRejectionAndExhausted503BudgetFailsWithoutPoisoningCache() = runBlocking(Dispatchers.IO) {
        val status = { n: Int ->
            when (n) {
                1 -> 400
                2, 3 -> 503
                else -> 200
            }
        }
        withFixture("deepseek", "deepseek-503-budget-shared", status) { cfg, bodies ->
            assertHttpFailure(translate(cfg, QUERIES), 503, FailureKind.HTTP_SERVER)
            assertEquals(3, bodies.size)
            assertDeepSeekThinkingOff(bodies[0])
            assertNoThinking(bodies[1])
            assertNoThinking(bodies[2])
            assertQueries(bodies[0], QUERIES)
            assertEquals(nonThinkingFields(bodies[0]), nonThinkingFields(bodies[1]))
            assertEquals(nonThinkingFields(bodies[0]), nonThinkingFields(bodies[2]))

            assertSucceeded(translate(cfg, SECOND_QUERIES))
            assertEquals(4, bodies.size)
            assertDeepSeekThinkingOff(bodies[3])
            assertQueries(bodies[3], SECOND_QUERIES)
            assertEquals(nonThinkingFields(bodies[0]) - "messages", nonThinkingFields(bodies[3]) - "messages")
        }
    }

    private suspend fun withFixture(
        provider: String,
        model: String,
        status: (Int) -> Int,
        block: suspend (TranslatorConfig, List<JSONObject>) -> Unit,
    ) {
        val bodies = CopyOnWriteArrayList<JSONObject>()
        FixtureTranslationServer(model).use { server ->
            server.responseStatus = { n, body ->
                bodies += body
                status(n)
            }
            val cfg = TranslatorConfig(
                provider = provider,
                targetLang = "KOR",
                model = model,
                apiBase = "${server.base}/chat/completions",
                toLangName = "Korean",
                fromLangName = "Japanese",
                sampleSource = "",
                sampleTarget = "",
                temperature = 0.4,
                thinking = false,
            )
            block(cfg, bodies)
            assertNull(server.failure)
        }
    }

    private suspend fun translate(cfg: TranslatorConfig, queries: List<String>) =
        LlmTranslator("", cfg).use { it.translateDetailed(queries) }

    private fun assertSucceeded(result: LlmTranslator.TranslateResult) {
        assertNull(result.error)
        assertNull(result.failure)
        assertEquals(EXPECTED_KOREAN, result.translations)
    }

    private fun assertHttpFailure(result: LlmTranslator.TranslateResult, status: Int, kind: FailureKind) {
        assertEquals("HTTP $status", result.error)
        assertEquals(ProcessingFailure(ProcessingStage.TRANSLATE, kind), result.failure)
        assertEquals(QUERIES, result.translations)
    }

    private fun assertDeepSeekThinkingOff(body: JSONObject) {
        assertEquals("disabled", body.getJSONObject("thinking").getString("type"))
    }

    private fun assertNoThinking(body: JSONObject) {
        THINKING_KEYS.forEach { key -> assertFalse("Unexpected thinking key '$key'", body.has(key)) }
    }

    private fun assertQueries(body: JSONObject, expected: List<String>) {
        val messages = body.getJSONArray("messages")
        val regions = JSONArray(messages.getJSONObject(messages.length() - 1).getString("content"))
        assertEquals(expected.size, regions.length())
        expected.forEachIndexed { index, text ->
            val region = regions.getJSONObject(index)
            assertEquals(index + 1, region.getInt("id"))
            assertEquals(text, region.getString("text"))
        }
    }

    private fun nonThinkingFields(body: JSONObject): Map<String, String> = buildMap {
        val keys = body.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key !in THINKING_KEYS) put(key, body.get(key).toString())
        }
    }

    private companion object {
        val THINKING_KEYS = setOf("reasoning_effort", "reasoning", "thinking", "enable_thinking")
        val QUERIES = listOf("おはよう", "ありがとう")
        val SECOND_QUERIES = listOf("こんにちは", "また明日")
        val EXPECTED_KOREAN = listOf("안녕하세요. 오늘도 잘 부탁드립니다.", "안녕하세요. 오늘도 잘 부탁드립니다.")
    }
}
