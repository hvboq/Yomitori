package mihon.translation

import android.os.Bundle
import android.os.SystemClock
import android.util.AtomicFile
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.LlmProviders
import li.joye.yakuyomi.engine.LlmTranslator
import li.joye.yakuyomi.engine.TranslatorConfig
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.util.UUID

/** Opt-in synthetic text only; spot checks and review samples, not a general translation quality score. */
@RunWith(AndroidJUnit4::class)
class TranslationQualityLiveTest {
    @Test
    fun preservesNegationNamesAndRegionMeaningInOnePage() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val args = InstrumentationRegistry.getArguments()
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "Isolated audit package required" }
        check(args.getString("liveTranslationQuality") == "true") { "Explicit live quality opt-in required" }
        val runId = args.getString("liveTranslationQualityRunId").orEmpty()
        check(runId.matches(Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")))
        check(UUID.fromString(runId).toString() == runId) { "Canonical live quality run UUID required" }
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
        val fixture = when (args.getString("liveTranslationQualityCase")) {
            null, "baseline" -> baselineFixture()
            "kinship_qualifiers" -> kinshipQualifiersFixture()
            else -> error("Unsupported live quality fixture case")
        }
        val sources = fixture.sources
        val reviewNotes = fixture.reviewNotes
        val files = context.filesDir.canonicalFile
        check(files.isDirectory && files.name == "files")
        check(files.parentFile == File(context.applicationInfo.dataDir).canonicalFile)
        val output = File(files, "translation-quality-$runId")
        check(output.canonicalFile == output.absoluteFile && output.parentFile == files && output.mkdir())
        val reportFile = File(output, "result.json")
        val start = SystemClock.elapsedRealtime()
        var stage = "READY"
        var failure: Throwable? = null
        val report = JSONObject().put("schema", 1).put("runId", runId).put("passed", false).put("finalized", false)
            .put("apiKeyUsed", false).put("requiresHumanSemanticReview", true)
            .put("automatedSpotCheckCount", fixture.expectedCheckCount)
            .put("nativeApiCallsByTest", 0).put("nativeEnginesCreatedByTest", 0).put("modelWeightFilesReadByTest", 0)
            .put("preferencesAccessedByTest", false).put("credentialApisAccessedByTest", false)
            .put("logicalTranslationBatchesAttempted", 0).put("actualHttpAttemptsMeasured", false)
            .put("timeoutMs", 180_000)
            .put(
                "regions",
                JSONArray().apply {
                    sources.indices.forEach { index ->
                        put(
                            JSONObject().put("id", index + 1).put("source", sources[index])
                                .put("reviewNote", reviewNotes[index]),
                        )
                    }
                },
            )
        if (fixture.name != "baseline") report.put("fixtureCase", fixture.name)
        fun checkpoint() {
            check(output.canonicalFile == output.absoluteFile && reportFile.canonicalFile.parentFile == output)
            report.put("stage", stage).put("elapsedMs", SystemClock.elapsedRealtime() - start)
            val bytes = report.toString(2).toByteArray(Charsets.UTF_8)
            if (bytes.size > 65_536) {
                report.remove("regions")
                report.put("reviewRegionsOmittedBecauseOversize", true)
                error("Private translation review report exceeded bound")
            }
            val atomic = AtomicFile(reportFile)
            val stream = atomic.startWrite()
            try {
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
            try {
                instrumentation.sendStatus(
                    2,
                    Bundle().apply {
                        putString(
                            "translationQualityLiveEvidence",
                            JSONObject().put("stage", stage).put("passed", report.getBoolean("passed"))
                                .put("finalized", report.getBoolean("finalized")).put("report", reportFile.path)
                                .toString(),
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
            stage = "TRANSLATION"
            report.put("logicalTranslationBatchesAttempted", 1)
            checkpoint()
            val translationStart = SystemClock.elapsedRealtime()
            val result = withTimeout(180_000) {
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
                ).use { it.translateDetailed(sources) }
            }
            report.put("translationElapsedMs", SystemClock.elapsedRealtime() - translationStart)
                .put("targetCount", result.translations.size)
            result.failure?.let { report.put("failureStage", it.stage.name).put("failureKind", it.kind.name) }
            assertTrue("Live translation request or exact-ID validation failed", result.error == null)
            assertEquals(sources.size, result.translations.size)
            val translated = result.translations
            val regions = report.getJSONArray("regions")
            translated.forEachIndexed { index, target -> regions.getJSONObject(index).put("target", target) }
            stage = "SEMANTIC_SPOT_CHECKS"
            val checks = fixture.evaluate(translated)
            assertEquals(fixture.expectedCheckCount, checks.size)
            report.put("semanticSpotChecks", JSONObject(checks))
            checkpoint()
            checks.forEach { (name, passed) ->
                assertTrue("Semantic spot check failed: $name; review synthetic report", passed)
            }
        } catch (error: Throwable) {
            failure = error
            report.put("firstFailureStage", stage).put("failureClass", error.javaClass.simpleName)
        } finally {
            try {
                check(output.list()?.toSet() == setOf("result.json")) { "Unexpected owned report inventory" }
            } catch (error: Throwable) {
                val previous = failure
                failure = preserveFailure(previous, error)
                if (previous == null) {
                    report.put("firstFailureStage", "REPORT_INVENTORY").put("failureClass", error.javaClass.simpleName)
                }
            }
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
    fun cleanupFailuresKeepCancellationAndPromoteFatalErrors() {
        val first = IOException("Neutral first failure")
        val cleanup = IOException("Neutral cleanup failure")
        assertSame(first, preserveFailure(first, cleanup))
        assertSame(cleanup, first.suppressed.single())
        assertSame(first, preserveFailure(first, first))
        assertEquals(1, first.suppressed.size)

        val cancelled = CancellationException("Neutral cancellation")
        val ordinaryCleanup = IOException("Neutral cleanup after cancellation")
        assertSame(cancelled, preserveFailure(cancelled, ordinaryCleanup))
        assertSame(ordinaryCleanup, cancelled.suppressed.single())

        for (fatal in listOf(OutOfMemoryError("Neutral VM cleanup"), ThreadDeath(), LinkageError("Neutral linkage"))) {
            val previous = CancellationException("Neutral previous cancellation")
            assertSame(fatal, preserveFailure(previous, fatal))
            assertSame(previous, fatal.suppressed.single())
            assertSame(fatal, preserveFailure(fatal, fatal))
            assertEquals(1, fatal.suppressed.size)
        }
        val standalone = IOException("Neutral standalone cleanup")
        assertSame(standalone, preserveFailure(null, standalone))
        assertTrue(standalone.suppressed.isEmpty())
    }

    @Test
    fun kinshipQualifiersSpotChecksDistinguishDeadlineAndNeutralSibling() {
        val fixture = kinshipQualifiersFixture()
        val acceptable = listOf(
            "여동생인 나한테도 오빠는 그 약속을 숨기고 있었어.",
            "남동생인 나도 형의 결정을 끝까지 믿어.",
            "손위 남자 형제는 오늘 아침 벌써 역으로 향했습니다.",
            "음료는 녹차/커피 중에서 골라 주세요.",
            "이 할인권(오늘 하루만)은 계산대에서 보여 주세요.",
        )
        val acceptableChecks = fixture.evaluate(acceptable)
        assertEquals(fixture.expectedCheckCount, acceptableChecks.size)
        assertTrue(acceptableChecks.values.all { it })

        for (validCoupon in listOf(
            "이 할인권(오늘 한정)은 계산대에서 보여 주세요.",
            "이 할인권(금일에 한해 사용 가능)은 계산대에 제시해 주세요.",
            "이 할인권(오늘까지)은 계산대에서 보여 주세요.",
        )) {
            val checks = fixture.evaluate(acceptable.take(4) + validCoupon)
            assertTrue(checks.getValue("parenthesizedQualifierPreserved"))
        }

        val wrongStartChecks = fixture.evaluate(
            acceptable.take(4) + "오늘부터 유효한 할인권을 계산대에 제시해 주세요.",
        )
        assertFalse(wrongStartChecks.getValue("parenthesizedQualifierPreserved"))

        val descriptiveChecks = fixture.evaluate(
            acceptable.take(2) + "나보다 나이가 많은 남자 형제는 오늘 아침 역으로 갔습니다." + acceptable.drop(3),
        )
        assertTrue(descriptiveChecks.getValue("unspecifiedSpeakerRetainsBrotherAndStationMeaning"))
        assertTrue(descriptiveChecks.getValue("unspecifiedSpeakerAvoidsDualBrotherGloss"))

        for (lossySibling in listOf(
            "형제는 오늘 아침 벌써 역으로 향했습니다.",
            "남자 형제는 오늘 아침 벌써 역으로 향했습니다.",
            "손위 형제는 오늘 아침 벌써 역으로 향했습니다.",
        )) {
            val checks = fixture.evaluate(acceptable.take(2) + lossySibling + acceptable.drop(3))
            assertFalse(checks.getValue("unspecifiedSpeakerRetainsBrotherAndStationMeaning"))
        }
    }

    private data class QualityFixture(
        val name: String,
        val sources: List<String>,
        val reviewNotes: List<String>,
        val expectedCheckCount: Int,
        val evaluate: (List<String>) -> LinkedHashMap<String, Boolean>,
    )

    private fun baselineFixture(): QualityFixture = QualityFixture(
        name = "baseline",
        sources = listOf(
            "田中さん、明日の会議は午後3時です。",
            "私は行きません。田中さんにそう伝えてください。",
            "えっ？",
            "この鍵は兄のものです。私のではありません。",
            "田中さんには鍵を渡さないでください。",
            "分かりました。渡しません。",
        ),
        reviewNotes = listOf(
            "Tanaka is addressed politely; tomorrow's meeting is at 3 pm.",
            "The speaker will NOT go; asks someone to tell Tanaka. Keep both sentences in this region.",
            "A short surprised reaction, without borrowing dialogue from other regions.",
            "The key belongs to an older brother, NOT the speaker. Speaker gender is unknown.",
            "A polite request NOT to hand the key to Tanaka.",
            "Acknowledges the request and says they will NOT hand it over; supplied page text gives context.",
        ),
        expectedCheckCount = 8,
        evaluate = { translated ->
            val korean = Regex("[가-힣]")
            val tanaka = Regex("[다타]나카")
            val negative = Regex("안|않|아니|아닙|아닌|아냐|말[아고]|마(?:세요|십시오)")
            val nameForms = listOf(0, 1, 4).map { tanaka.find(translated[it])?.value }
            linkedMapOf(
                "koreanInEveryRegion" to translated.all { korean.containsMatchIn(it) },
                "meetingTimeRetainedInFirstRegion" to Regex("3|세\\s*시").containsMatchIn(translated[0]),
                "nameRetainedAndConsistent" to (nameForms.none { it == null } && nameForms.distinct().size == 1),
                "refusalToAttendRetained" to negative.containsMatchIn(translated[1]),
                "shortReactionNotExpandedIntoDialogue" to (translated[2].length <= 24),
                "ownershipNegationRetained" to negative.containsMatchIn(translated[3]),
                "negativeRequestRetained" to negative.containsMatchIn(translated[4]),
                "negativeAcknowledgementRetained" to negative.containsMatchIn(translated[5]),
            )
        },
    )

    private fun kinshipQualifiersFixture(): QualityFixture = QualityFixture(
        name = "kinship_qualifiers",
        sources = listOf(
            "妹の私にも、お兄ちゃんはその約束を隠していたの。",
            "弟の俺だって、兄貴の決断を最後まで信じるよ。",
            "兄は今朝もう駅へ向かいました。",
            "飲み物は緑茶/コーヒーのどちらかを選んでください。",
            "この割引券（本日限り）はレジで見せてください。",
        ),
        reviewNotes = listOf(
            "Explicit female speaker (younger sister) referring to an older brother who hid a promise; " +
                "use 오빠, not 형 or a dual gloss.",
            "Explicit male speaker (younger brother) referring to an older brother's decision; " +
                "use 형/형님, not 오빠 or a dual gloss.",
            "Gender-unspecified speaker referring to an older brother heading to the station; " +
                "a neutral age-and-sex-preserving phrase is valid, while standalone 형 or 오빠 may imply " +
                "an unsupported speaker gender (leave nuance to manual review; avoid dual glosses).",
            "Source explicitly lists two drink candidates (green tea / coffee); " +
                "preserve both legitimate alternatives.",
            "Source includes a meaningful parenthesized qualifier (today only) on the discount coupon; " +
                "preserve the qualifier meaning.",
        ),
        expectedCheckCount = 9,
        evaluate = { translated ->
            val korean = Regex("[가-힣]")
            val femaleBrother = Regex("오빠")
            val maleBrother = Regex(
                "(?<![가-힣])형(?:님|아|께서|에게|한테|이랑|이나|하고|[은이을의도만과랑께]?(?![가-힣]))",
            )
            val femaleHasMale = maleBrother.containsMatchIn(translated[0])
            val maleHasFemale = femaleBrother.containsMatchIn(translated[1])
            val unspecifiedHasMale = maleBrother.containsMatchIn(translated[2])
            val unspecifiedHasFemale = femaleBrother.containsMatchIn(translated[2])
            val neutralOlderBrother = Regex("남자|남성").containsMatchIn(translated[2]) &&
                Regex("형제").containsMatchIn(translated[2]) &&
                Regex("손위|연상|나이(?:가)?\\s*(?:(?:더\\s*)?많|위)|(?:나보다|더)\\s*위")
                    .containsMatchIn(translated[2])
            val femaleUsesOppa = femaleBrother.containsMatchIn(translated[0]) && !femaleHasMale
            val femaleKeepsPromise = Regex("약속").containsMatchIn(translated[0]) &&
                Regex("숨|감[추췄춘춰]|비밀|말하지\\s*않|알려\\s*주지\\s*않").containsMatchIn(translated[0])
            val maleUsesHyeong = maleBrother.containsMatchIn(translated[1]) && !maleHasFemale
            val maleKeepsDecision = Regex("결정|결단|선택").containsMatchIn(translated[1]) &&
                Regex("믿").containsMatchIn(translated[1])
            val unspecifiedKeepsMeaning = (unspecifiedHasMale || unspecifiedHasFemale || neutralOlderBrother) &&
                Regex("역").containsMatchIn(translated[2])
            val candidatesPreserved = Regex("녹차|그린티").containsMatchIn(translated[3]) &&
                Regex("커피").containsMatchIn(translated[3]) &&
                Regex("선택|골라|고르|중|하나|또는|/").containsMatchIn(translated[3])
            val todayOnlyQualifier = Regex(
                "(?:오늘|당일|금일)(?:\\s*(?:하루(?:\\s*(?:만|한정|까지|동안))?|한정|까지|만|뿐|에\\s*한(?:해|하|함)))",
            )
            val wrongStartDate = Regex("(?:오늘|당일|금일)\\s*(?:부터|이후)")
            val qualifierPreserved = Regex("할인|쿠폰").containsMatchIn(translated[4]) &&
                todayOnlyQualifier.containsMatchIn(translated[4]) &&
                !wrongStartDate.containsMatchIn(translated[4]) &&
                Regex("계산대|레지|카운터|결제").containsMatchIn(translated[4]) &&
                Regex("보여|보이|제시|내밀|꺼내|내\\s*주|내세|제출").containsMatchIn(translated[4])
            linkedMapOf(
                "koreanInEveryRegion" to translated.all { korean.containsMatchIn(it) },
                "femaleSpeakerUsesOppaWithoutMaleBrotherTerm" to femaleUsesOppa,
                "femaleSpeakerRetainsPromiseAndHidingMeaning" to femaleKeepsPromise,
                "maleSpeakerUsesHyeongWithoutOppa" to maleUsesHyeong,
                "maleSpeakerRetainsDecisionAndTrustMeaning" to maleKeepsDecision,
                "unspecifiedSpeakerRetainsBrotherAndStationMeaning" to unspecifiedKeepsMeaning,
                "unspecifiedSpeakerAvoidsDualBrotherGloss" to !(unspecifiedHasMale && unspecifiedHasFemale),
                "explicitSourceCandidatesPreserved" to candidatesPreserved,
                "parenthesizedQualifierPreserved" to qualifierPreserved,
            )
        },
    )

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
