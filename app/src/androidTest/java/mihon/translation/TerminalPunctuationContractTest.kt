package mihon.translation

import android.os.Build
import android.os.Bundle
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

/** ART String-helper regression only; no OCR owner, bitmap, model, Reader or network request. */
@RunWith(AndroidJUnit4::class)
class TerminalPunctuationContractTest {
    @Test
    fun reconcilePreservesBodyTextBoundariesWithoutInference() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        check(args.getString("terminalPunctuationContract") == "true")
        check(args.getString("configureTranslation") != "true")
        val runId = checkNotNull(args.getString("terminalPunctuationContractRunId"))
        check(UUID_PATTERN.matches(runId) && UUID.fromString(runId).toString() == runId)
        val context = instrumentation.targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit")
        check(Process.is64Bit() && "arm64-v8a" in Build.SUPPORTED_ABIS)
        val cases = literalCases()
        check(cases.size in 1..32 && cases.map { it.id }.toSet().size == cases.size)
        check(cases.all { CASE_ID.matches(it.id) && it.original.length <= 16 && it.body.length <= 16 })
        val rows = JSONArray()
        var attempted = 0
        var completed = 0
        var passed = 0
        var failed = 0
        var resolved = false
        var complete = false
        var failure: Throwable? = null
        val details = JSONObject()
        fun counts() = JSONObject().put("caseCount", cases.size)
            .put("negativeCases", cases.count { it.expected == null })
            .put("positiveCases", cases.count { it.expected != null }).put("reflectionCallsStarted", attempted)
            .put("reflectionCallsCompleted", completed).put("caseMatches", passed).put("caseMismatches", failed)
        fun progress(phase: String) = instrumentation.sendStatus(
            2,
            Bundle().apply {
                putString(
                    "terminalPunctuationContractProgress",
                    JSONObject().put("schemaVersion", 1).put("scope", SCOPE).put("runId", runId)
                        .put("phase", phase).put("reflectionResolved", resolved).put("counts", counts()).toString(),
                )
            },
        )
        try {
            progress("PREPARE_REFLECTION")
            val requestedLoader = context.classLoader
            val type = Class.forName(OWNER, true, requestedLoader)
            check(type.name == OWNER)
            val owner = checkNotNull(type.getDeclaredField("INSTANCE").apply { isAccessible = true }.get(null))
            check(type.isInstance(owner))
            val method = type.getDeclaredMethod("reconcile", String::class.java, String::class.java).apply {
                isAccessible = true
            }
            check(method.returnType == String::class.java)
            check(method.parameterTypes.contentEquals(arrayOf(String::class.java, String::class.java)))
            details.put("ownerClass", type.name).put("method", method.name).put("returnType", method.returnType.name)
                .put("requestedClassLoader", requestedLoader.javaClass.name)
                .put("resolvedClassLoader", type.classLoader?.javaClass?.name ?: "BOOTSTRAP")
                .put("sdkInt", Build.VERSION.SDK_INT).put("vmName", System.getProperty("java.vm.name"))
            resolved = true
            for ((index, case) in cases.withIndex()) {
                progress("CASE_$index")
                attempted++
                val actual = method.invoke(owner, case.original, case.body) as String?
                completed++
                val matches = actual == case.expected
                if (matches) passed++ else failed++
                // IDs, nullness and lengths keep even malformed-UTF16 failure results out of transport text.
                rows.put(
                    JSONObject().put("id", case.id).put("expectedNull", case.expected == null)
                        .put("actualNull", actual == null)
                        .put("expectedUtf16Length", case.expected?.length ?: JSONObject.NULL)
                        .put("actualUtf16Length", actual?.length ?: JSONObject.NULL).put("exactMatch", matches),
                )
            }
            complete = completed == cases.size
            check(attempted == completed && passed + failed == completed)
            if (failed != 0) throw AssertionError("TERMINAL_PUNCTUATION_LITERAL_BOUNDARY_MISMATCH")
        } catch (error: Throwable) {
            failure = error
        } finally {
            val evidence = JSONObject().put("schemaVersion", 1).put("scope", SCOPE).put("runId", runId)
                .put("phase", "TERMINAL").put("collectionComplete", complete)
                .put("passed", failure == null && complete && failed == 0).put("reflectionResolved", resolved)
                .put("failureClass", failure?.javaClass?.name ?: JSONObject.NULL).put("counts", counts())
                .put("runtime", details).put("cases", rows).put("literalMatrixVersion", 1)
                .put("exactUtf16Comparison", true).put("normalizationOrTrimmingRequested", false)
                .put("reportFileWritesRequestedByTest", 0).put("userDataFileReadsRequestedByTest", 0)
                .put("modelFileReadsRequestedByTest", 0).put("bitmapOperationsRequestedByTest", 0)
                .put("ocrOwnersRequestedByTest", 0).put("detectorOwnersRequestedByTest", 0)
                .put("modelInferenceCallsRequestedByTest", 0).put("ortSessionsRequestedByTest", 0)
                .put("readerCallsRequestedByTest", 0).put("networkRequestsRequestedByTest", 0)
                .put("settingsWritesRequestedByTest", 0).put("databaseCallsRequestedByTest", 0)
                .put("zeroCountersScope", "DIRECT_TEST_REQUESTS_ONLY_NOT_PROCESS_STARTUP_PROOF")
                .put("wholeProcessNativeCallsMeasured", false).put("corpusQualityEvaluated", false)
                .put("actualReaderPathEvaluated", false).put("baselineArtRunPerformed", false)
            val raw = evidence.toString()
            check(raw.toByteArray(Charsets.UTF_8).size <= 32768)
            instrumentation.sendStatus(
                2,
                Bundle().apply { putString("terminalPunctuationContractEvidence", raw) },
            )
        }
        failure?.let { throw it }
        check(complete)
    }

    private data class LiteralCase(val id: String, val original: String, val body: String, val expected: String?)

    private fun literalCases(): List<LiteralCase> {
        val losses = listOf(
            LiteralCase("COMBINING_DAKUTEN_CUT", "\u304B\u3099", "\u304B", null),
            LiteralCase("COMBINING_HANDAKUTEN_CUT", "\u306F\u309A", "\u306F", null),
            LiteralCase("HALFWIDTH_DAKUTEN_CUT", "\uFF76\uFF9E", "\uFF76", null),
            LiteralCase("HALFWIDTH_HANDAKUTEN_CUT", "\uFF8A\uFF9F", "\uFF8A", null),
            LiteralCase("VARIATION_SELECTOR_CUT", "\u4E00\uFE00", "\u4E00", null),
            LiteralCase("EMOJI_MODIFIER_CUT", "\uD83D\uDC4D\uD83C\uDFFB", "\uD83D\uDC4D", null),
        )
        val bodies = listOf(
            "COMBINING_DAKUTEN" to "\u304B\u3099",
            "COMBINING_HANDAKUTEN" to "\u306F\u309A",
            "HALFWIDTH_DAKUTEN" to "\uFF76\uFF9E",
            "HALFWIDTH_HANDAKUTEN" to "\uFF8A\uFF9F",
            "VARIATION_SELECTOR" to "\u4E00\uFE00",
            "EMOJI_MODIFIER" to "\uD83D\uDC4D\uD83C\uDFFB",
        )
        return losses + bodies.flatMap { (label, body) ->
            listOf(
                LiteralCase("${label}_FULL_BODY", body, body, "$body\u3002"),
                LiteralCase("${label}_WITH_FULL_STOP", "$body\u3002", body, "$body\u3002"),
                LiteralCase("${label}_WITH_EXISTING_TAIL", "$body\u3070", body, "$body\u3002"),
            )
        }
    }

    companion object {
        private const val SCOPE = "TERMINAL_PUNCTUATION_STRING_BOUNDARY_ONLY"
        private const val OWNER = "li.joye.yakuyomi.engine.OcrTerminalPunctuation"
        private val UUID_PATTERN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val CASE_ID = Regex("[A-Z0-9_]{1,64}")
    }
}
