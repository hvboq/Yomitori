package mihon.translation

import li.joye.yakuyomi.engine.InternalEngineApi
import li.joye.yakuyomi.engine.OcrSelectionDiagnostics
import li.joye.yakuyomi.engine.OcrSelectionDiagnostics.Event
import li.joye.yakuyomi.engine.OcrSelectionDiagnostics.EventType
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Pure synthetic event checks: no Context, Bitmap, native model, HTTP, Activity or stored settings. */
@OptIn(InternalEngineApi::class)
class NativeReaderOcrTraceCoverageTest {
    @Test
    fun completedJournalAbsenceIsEmptyButPartialMissingGeometryIsRejected() {
        val absent = JSONObject().put("schemaVersion", 1).put("geometryStatus", "ABSENT")
            .put("lineIndexScope", "REGION_LOCAL").put("pendingRegionCount", JSONObject.NULL)
            .put("lineCount", JSONObject.NULL).put("regions", JSONObject.NULL)
        assertEquals(0, nativeReaderPendingRegions(absent, "TRANSLATED").length())
        assertTrue(
            runCatching {
                nativeReaderPendingRegions(absent, "PARTIAL")
            }.exceptionOrNull() is IllegalStateException,
        )
        val stored = JSONObject().put("schemaVersion", 1).put("geometryStatus", "STORED_PROGRESS_VALIDATED")
            .put("lineIndexScope", "REGION_LOCAL").put("pendingRegionCount", 0).put("lineCount", 0)
            .put("regions", JSONArray())
        assertEquals(0, nativeReaderPendingRegions(stored, "TRANSLATED").length())
        val withPending = JSONObject(stored.toString()).put("pendingRegionCount", 1).put("lineCount", 1)
            .put("regions", JSONArray().put(JSONObject().put("lines", JSONArray().put(JSONObject()))))
        assertEquals(1, nativeReaderPendingRegions(withPending, "PARTIAL").length())
        assertTrue(
            runCatching {
                nativeReaderPendingRegions(withPending, "TRANSLATED")
            }.exceptionOrNull() is IllegalStateException,
        )
        val missing = JSONObject(absent.toString()).apply { remove("regions") }
        assertTrue(
            runCatching {
                nativeReaderPendingRegions(missing, "TRANSLATED")
            }.exceptionOrNull() is IllegalStateException,
        )
    }

    @Test fun ordinaryAcceptedIgnoredExhaustedAndPreexistingKeepTheirSemantics() {
        validate(
            finish(
                attempt(
                    0,
                    4,
                    true,
                    terminalText = "READ",
                    probability = 0.999f,
                    finishText = "READ",
                    finishReason = "accepted",
                    accepted = true,
                ),
                "accepted",
                "READ",
            ),
        )
        validate(finish(attempt(0, 4, true, intentionallyKept = true), "ignored", "", intentionallyKept = true))
        validate(
            finish(
                attempt(0, 4, true, intentionallyKept = true, direction = "v"),
                "ignored",
                "",
                direction = "v",
                intentionallyKept = true,
            ),
        )
        validate(finish(ordinary(), "exhausted", ""))
        validate(finish(emptyList(), "preexisting", "KNOWN"))
        validate(finish(emptyList(), "preexisting", "KNOWN", direction = "stored-direction"))
    }

    @Test fun ordinaryLowProbabilityNonblankTerminalStillHasAnEmptyRejectedFinish() {
        // Nonblank raw model output is not proof of ordinary acceptance.
        validate(finish(ordinary(), "exhausted", ""))
        val bad = ordinary().map {
            if (it.type == EventType.ATTEMPT_END && it.attemptIndex == 2) it.copy(text = "RAW") else it
        }
        rejects(finish(bad, "exhausted", ""))
    }

    @Test fun twoDeferredQualifiedCandidatesCanBecomeOneAcceptedLine() {
        validate(agreed())
    }

    @Test fun rejectedNonblankCandidateRemainsPendingAtLowOrConfiguredHigherThresholds() {
        validate(finish(ordinary() + candidate(3, 4, probability = 0.785f, qualified = false), "exhausted", ""))
        validate(
            finish(
                ordinary() + candidate(3, 4, probability = 1f) +
                    candidate(4, 8, probability = 0.999f, qualified = false),
                "exhausted",
                "",
            ),
        )
    }

    @Test fun qualifiedCandidatesWithDifferentTextDirectionOrIdenticalSourceCropStayPending() {
        for (second in listOf(
            candidate(4, 8, text = "OTHER"),
            candidate(4, 8, direction = "v"),
            candidate(4, 8, quadHash = hash(3)),
        )) {
            validate(finish(ordinary() + candidate(3, 4) + second, "exhausted", ""))
        }
    }

    @Test fun invertedWarpNullIsARejectedAttemptWithoutInventedInference() {
        validate(finish(ordinary() + attempt(3, 4, true, inverted = true, warpNull = true), "exhausted", ""))
        val nullOrdinary = attempt(0, 4, true, warpNull = true) +
            attempt(1, 8, false, warpNull = true) + attempt(2, 12, true, warpNull = true)
        validate(finish(nullOrdinary, "exhausted", ""))
        validate(finish(nullOrdinary + attempt(3, 4, true, inverted = true, warpNull = true), "exhausted", ""))
    }

    @Test fun saturatedOrdinaryPaddingRetainsTheExistingTwoAttemptBudget() {
        for (warpNull in listOf(false, true)) {
            val attempts = attempt(0, Int.MAX_VALUE, true, warpNull = warpNull) +
                attempt(1, Int.MAX_VALUE, false, warpNull = warpNull)
            validate(finish(attempts, "exhausted", ""))
            rejects(finish(attempts + candidate(2, Int.MAX_VALUE, qualified = false), "exhausted", ""))
        }
    }

    @Test fun candidateFinishMustStayDeferredAndMatchTheActualTerminalPrediction() {
        for (replacement in listOf<(Event) -> Event>(
            { it.copy(accepted = true) },
            { it.copy(text = "DIFFERENT") },
            { it.copy(probabilityBits = 0.9999f.toRawBits()) },
            { it.copy(intentionallyKept = true) },
        )) {
            rejects(
                agreed().map {
                    if (it.type == EventType.ATTEMPT_END && it.attemptIndex == 3) replacement(it) else it
                },
            )
        }
    }

    @Test fun lowNonfiniteOrBlankCandidatesCannotClaimQualifiedStatus() {
        for (events in listOf(
            candidate(3, 4, probability = 0.98f),
            candidate(3, 4, probability = Float.NaN),
            candidate(3, 4, probability = Float.POSITIVE_INFINITY),
            candidate(3, 4, text = " "),
        )) {
            rejects(finish(ordinary() + events + candidate(4, 8), "polarity-agreement", "READ"))
        }
    }

    @Test fun agreementCannotPublishRejectedOrUnmatchedCandidates() {
        val invalidPairs = listOf(
            candidate(3, 4, qualified = false) + candidate(4, 8),
            candidate(3, 4) + candidate(4, 8, qualified = false),
            candidate(3, 4) + candidate(4, 8, text = "OTHER"),
            candidate(3, 4) + candidate(4, 8, direction = "v"),
            candidate(3, 4) + candidate(4, 8, quadHash = hash(3)),
        )
        for (pair in invalidPairs) rejects(finish(ordinary() + pair, "polarity-agreement", "READ"))
        rejects(finish(ordinary() + candidate(3, 4), "polarity-agreement", "READ"))
        rejects(finish(ordinary() + candidate(3, 4) + candidate(4, 8), "exhausted", ""))
    }

    @Test fun candidateOrderAndCountRemainBoundedAfterOrdinaryExhaustion() {
        rejects(finish(ordinary() + candidate(3, 4), "exhausted", ""))
        rejects(finish(ordinary() + candidate(3, 4, qualified = false) + candidate(4, 8), "exhausted", ""))
        rejects(finish(ordinary() + candidate(3, 4) + candidate(4, 8) + candidate(5, 12), "polarity-agreement", "READ"))
        rejects(finish(attempt(0, 4, true) + candidate(1, 4) + candidate(2, 8), "polarity-agreement", "READ"))
        rejects(finish(candidate(0, 4) + candidate(1, 8), "polarity-agreement", "READ"))
        rejects(finish(ordinary() + candidate(3, 4, qualified = false) + attempt(4, 8, false), "exhausted", ""))
        rejects(finish(ordinary() + candidate(3, 8) + candidate(4, 12), "polarity-agreement", "READ"))
    }

    @Test fun successfulIgnoredAndErrorPathsCannotBeHiddenByTheCandidateException() {
        val successPrefix = attempt(
            0,
            4,
            true,
            terminalText = "READ",
            probability = 0.999f,
            finishText = "READ",
            finishReason = "accepted",
            accepted = true,
        ) +
            attempt(1, 8, false) + attempt(2, 12, true)
        rejects(finish(successPrefix + candidate(3, 4) + candidate(4, 8), "polarity-agreement", "READ"))
        val ignoredPrefix = attempt(0, 4, true, intentionallyKept = true) + attempt(1, 8, false) + attempt(2, 12, true)
        rejects(finish(ignoredPrefix + candidate(3, 4, qualified = false), "exhausted", ""))
        rejects(
            agreed().map {
                if (it.type == EventType.ATTEMPT_END && it.attemptIndex == 3) {
                    it.copy(errorClass = "SyntheticFailure")
                } else {
                    it
                }
            },
        )
        rejects(agreed().map { if (it.type == EventType.LINE_END) it.copy(errorClass = "SyntheticFailure") else it })
        rejects(finish(ordinary(), "accepted", ""))
        rejects(finish(ordinary().take(12), "exhausted", ""))
    }

    @Test fun candidateExceptionDoesNotRelaxContextTerminalCropOrLineOwnershipCoverage() {
        val good = agreed()
        rejects(good.filterNot { it.type == EventType.CONTEXT && it.attemptIndex == 3 })
        rejects(good.filterNot { it.type == EventType.TERMINAL && it.attemptIndex == 3 })
        rejects(good.map { if (it.type == EventType.CROP && it.attemptIndex == 3) it.copy(quadSha256 = null) else it })
        rejects(good.map { if (it.type == EventType.LINE_END) it.copy(attemptIndex = 2) else it })
        rejects(
            good.map {
                if (it.type == EventType.CONTEXT && it.attemptIndex == 3) it.copy(selectedMargin = 16) else it
            },
        )
        rejects(good.map { if (it.type == EventType.INFER && it.attemptIndex == 3) it.copy(lineIndex = 1) else it })
        rejects(
            good.map {
                if (it.type == EventType.ATTEMPT_START && it.attemptIndex == 3) it.copy(reason = "unknown") else it
            },
        )
    }

    @Test fun axisAwarePositiveRecoveryRejectionWarpNullAndInvertedFallbackAreValid() {
        validate(
            finish(
                ordinary() + axisAware(3, 14, accepted = true, direction = "v"),
                "axis-aware-recovery",
                "READ",
                direction = "v",
            ),
        )
        validate(finish(ordinary() + axisAware(3, 14, accepted = false), "exhausted", ""))
        validate(finish(ordinary() + axisAware(3, 14, warpNull = true), "exhausted", ""))
        validate(
            finish(
                ordinary() + axisAware(3, 14, accepted = false) + candidate(4, 4) + candidate(5, 8),
                "polarity-agreement",
                "READ",
            ),
        )
        validate(
            finish(
                ordinary() + axisAware(3, 14, accepted = false) + candidate(4, 4, qualified = false),
                "exhausted",
                "",
            ),
        )
        validate(
            finish(
                ordinary() + axisAware(3, 14, warpNull = true) + candidate(4, 4) + candidate(5, 8),
                "polarity-agreement",
                "READ",
            ),
        )
    }

    @Test fun malformedAxisAwareTracesAreRejected() {
        // Accepted axis-aware cannot be followed by inverted candidates.
        rejects(
            finish(
                ordinary() + axisAware(3, 14, accepted = true) + candidate(4, 4),
                "axis-aware-recovery",
                "READ",
            ),
        )
        // Confidence below 0.65, non-finite, or blank text cannot be axis-aware-accepted.
        for (bad in listOf(
            axisAware(3, 14, probability = 0.64f, accepted = true),
            axisAware(3, 14, probability = Float.NaN, accepted = true),
            axisAware(3, 14, text = " ", probability = 0.9f, accepted = true),
        )) {
            rejects(finish(ordinary() + bad, "axis-aware-recovery", "READ"))
        }
        // Wrong LINE_END reason or mismatched end text/direction.
        rejects(finish(ordinary() + axisAware(3, 14, accepted = true), "accepted", "READ"))
        rejects(finish(ordinary() + axisAware(3, 14, accepted = true), "exhausted", ""))
        rejects(
            finish(
                ordinary() + axisAware(3, 14, accepted = true, direction = "v"),
                "axis-aware-recovery",
                "READ",
                "h",
            ),
        )
        // Wrong pad (must be basePad + 10) or bicubic=false.
        rejects(finish(ordinary() + axisAware(3, 12, accepted = true), "axis-aware-recovery", "READ"))
        rejects(finish(ordinary() + axisAware(3, 14, bicubic = false, accepted = true), "axis-aware-recovery", "READ"))
        // Axis-aware quad matching an ordinary quad SHA must be rejected.
        rejects(
            finish(
                ordinary() + axisAware(3, 14, accepted = true, quadHash = hash(0)),
                "axis-aware-recovery",
                "READ",
            ),
        )
        // Two axis-aware attempts, or axis-aware before ordinary exhaustion, or after inverted.
        rejects(
            finish(
                ordinary() + axisAware(3, 14, accepted = false) + axisAware(4, 14, accepted = true),
                "axis-aware-recovery",
                "READ",
            ),
        )
        rejects(finish(attempt(0, 4, true) + axisAware(1, 14, accepted = true), "axis-aware-recovery", "READ"))
        rejects(
            finish(
                ordinary() + candidate(3, 4, qualified = false) + axisAware(4, 14, accepted = true),
                "axis-aware-recovery",
                "READ",
            ),
        )
        // Malformed axis-aware warp-null (non-empty text or non-null probabilityBits).
        rejects(
            finish(
                ordinary() + axisAware(3, 14, warpNull = true).map {
                    if (it.type == EventType.ATTEMPT_END) it.copy(text = "BAD") else it
                },
                "exhausted",
                "",
            ),
        )
        rejects(
            finish(
                ordinary() + axisAware(3, 14, warpNull = true).map {
                    if (it.type == EventType.ATTEMPT_END) it.copy(probabilityBits = 0.8f.toRawBits()) else it
                },
                "exhausted",
                "",
            ),
        )
        // Inverted pair after rejected axis-aware with identical inverted quad hashes cannot claim agreement.
        rejects(
            finish(
                ordinary() + axisAware(3, 14, accepted = false) +
                    candidate(4, 4, quadHash = hash(4)) + candidate(5, 8, quadHash = hash(4)),
                "polarity-agreement",
                "READ",
            ),
        )
    }

    @Test fun orthogonalPositiveRecoveryRejectionWarpNullAndInvertedFallbackAreValid() {
        validate(
            finish(
                ordinary() + orthogonal(3, 4, accepted = true, direction = "v"),
                "orthogonal-orientation-recovery",
                "えっ",
                direction = "v",
            ),
        )
        validate(finish(ordinary() + orthogonal(3, 4, accepted = false, direction = "v"), "exhausted", ""))
        validate(finish(ordinary() + orthogonal(3, 4, warpNull = true, direction = "v"), "exhausted", ""))
        validate(
            finish(
                ordinary() + orthogonal(3, 4, accepted = false, direction = "v") +
                    candidate(4, 4) + candidate(5, 8),
                "polarity-agreement",
                "READ",
            ),
        )
        validate(
            finish(
                ordinary() + orthogonal(3, 4, accepted = false, direction = "v") +
                    candidate(4, 4, qualified = false),
                "exhausted",
                "",
            ),
        )
        validate(
            finish(
                ordinary() + orthogonal(3, 4, warpNull = true, direction = "v") +
                    candidate(4, 4) + candidate(5, 8),
                "polarity-agreement",
                "READ",
            ),
        )
        validate(
            finish(
                ordinary() + axisAware(3, 14, accepted = false) +
                    orthogonal(4, 4, accepted = true, direction = "v"),
                "orthogonal-orientation-recovery",
                "えっ",
                direction = "v",
            ),
        )
        validate(
            finish(
                ordinary() + axisAware(3, 14, accepted = false) +
                    orthogonal(4, 4, accepted = false, direction = "v") +
                    candidate(5, 4) + candidate(6, 8),
                "polarity-agreement",
                "READ",
            ),
        )
    }

    @Test fun malformedOrthogonalTracesAreRejected() {
        // Orthogonal before ordinary exhaustion, after inverted, or duplicated.
        rejects(
            finish(
                attempt(0, 4, true) + orthogonal(1, 4, accepted = true, direction = "v"),
                "orthogonal-orientation-recovery",
                "えっ",
                direction = "v",
            ),
        )
        rejects(
            finish(
                ordinary() + candidate(3, 4, qualified = false) + orthogonal(4, 4, accepted = true, direction = "v"),
                "orthogonal-orientation-recovery",
                "えっ",
                direction = "v",
            ),
        )
        rejects(
            finish(
                ordinary() + orthogonal(3, 4, accepted = false, direction = "v") +
                    orthogonal(4, 4, accepted = true, direction = "v"),
                "orthogonal-orientation-recovery",
                "えっ",
                direction = "v",
            ),
        )
        // Accepted orthogonal cannot be followed by inverted; accepted axis-aware cannot be followed by orthogonal.
        rejects(
            finish(
                ordinary() + orthogonal(3, 4, accepted = true, direction = "v") + candidate(4, 4),
                "orthogonal-orientation-recovery",
                "えっ",
                direction = "v",
            ),
        )
        rejects(
            finish(
                ordinary() + axisAware(3, 14, accepted = true) +
                    orthogonal(4, 4, accepted = false, direction = "v"),
                "axis-aware-recovery",
                "READ",
            ),
        )
        // Wrong stripPad (!= basePad) or bicubic=false.
        rejects(
            finish(
                ordinary() + orthogonal(3, 8, accepted = true, direction = "v"),
                "orthogonal-orientation-recovery",
                "えっ",
                direction = "v",
            ),
        )
        rejects(
            finish(
                ordinary() + orthogonal(3, 4, bicubic = false, accepted = true, direction = "v"),
                "orthogonal-orientation-recovery",
                "えっ",
                direction = "v",
            ),
        )
        // Orthogonal crop direction must differ from ordinary attempt 0 direction.
        rejects(
            finish(
                ordinary() + orthogonal(3, 4, accepted = true, direction = "h"),
                "orthogonal-orientation-recovery",
                "えっ",
                direction = "h",
            ),
        )
        // Confidence below 0.72, non-finite, or blank text cannot be orthogonal-accepted.
        for (bad in listOf(
            orthogonal(3, 4, probability = 0.71f, accepted = true, direction = "v"),
            orthogonal(3, 4, probability = Float.NaN, accepted = true, direction = "v"),
            orthogonal(3, 4, probability = Float.POSITIVE_INFINITY, accepted = true, direction = "v"),
            orthogonal(3, 4, text = " ", probability = 0.9f, accepted = true, direction = "v"),
        )) {
            rejects(finish(ordinary() + bad, "orthogonal-orientation-recovery", "えっ", direction = "v"))
        }
        // Wrong LINE_END reason or mismatched end text/direction.
        rejects(
            finish(
                ordinary() + orthogonal(3, 4, accepted = true, direction = "v"),
                "accepted",
                "えっ",
                direction = "v",
            ),
        )
        rejects(
            finish(
                ordinary() + orthogonal(3, 4, accepted = true, direction = "v"),
                "exhausted",
                "",
            ),
        )
        rejects(
            finish(
                ordinary() + orthogonal(3, 4, accepted = true, direction = "v"),
                "orthogonal-orientation-recovery",
                "えっ",
                direction = "h",
            ),
        )
        // Malformed orthogonal warp-null (non-empty text or non-null probabilityBits).
        rejects(
            finish(
                ordinary() + orthogonal(3, 4, warpNull = true, direction = "v").map {
                    if (it.type == EventType.ATTEMPT_END) it.copy(text = "BAD") else it
                },
                "exhausted",
                "",
            ),
        )
        rejects(
            finish(
                ordinary() + orthogonal(3, 4, warpNull = true, direction = "v").map {
                    if (it.type == EventType.ATTEMPT_END) it.copy(probabilityBits = 0.8f.toRawBits()) else it
                },
                "exhausted",
                "",
            ),
        )
    }

    private fun orthogonal(
        index: Int,
        pad: Int,
        bicubic: Boolean = true,
        text: String = "えっ",
        probability: Float = 0.85f,
        accepted: Boolean = false,
        warpNull: Boolean = false,
        direction: String = "v",
        quadHash: String = hash(index + 200),
    ): List<Event> = attempt(
        index = index,
        pad = pad,
        bicubic = bicubic,
        orthogonal = true,
        terminalText = text,
        probability = probability,
        finishText = if (warpNull) "" else text,
        finishReason = if (accepted && !warpNull) "orthogonal-accepted" else "orthogonal-rejected",
        accepted = accepted && !warpNull,
        warpNull = warpNull,
        direction = direction,
        quadHash = quadHash,
    )

    private fun axisAware(
        index: Int,
        pad: Int,
        bicubic: Boolean = true,
        text: String = "READ",
        probability: Float = 0.85f,
        accepted: Boolean = false,
        warpNull: Boolean = false,
        direction: String = "h",
        quadHash: String = hash(index + 100),
    ): List<Event> = attempt(
        index = index,
        pad = pad,
        bicubic = bicubic,
        axisAware = true,
        terminalText = text,
        probability = probability,
        finishText = if (warpNull) "" else text,
        finishReason = if (accepted && !warpNull) "axis-aware-accepted" else "axis-aware-rejected",
        accepted = accepted && !warpNull,
        warpNull = warpNull,
        direction = direction,
        quadHash = quadHash,
    )

    private fun agreed(): List<Event> =
        finish(ordinary() + candidate(3, 4) + candidate(4, 8), "polarity-agreement", "READ")

    private fun ordinary(): List<Event> = attempt(0, 4, true) + attempt(1, 8, false) + attempt(2, 12, true)

    private fun candidate(
        index: Int,
        pad: Int,
        text: String = "READ",
        probability: Float = 0.999f,
        qualified: Boolean = true,
        direction: String = "h",
        quadHash: String = hash(index),
    ): List<Event> = attempt(
        index, pad, true, inverted = true, terminalText = text, probability = probability,
        finishText = text,
        finishReason = if (qualified) "polarity-qualified-awaiting-agreement" else "polarity-rejected",
        direction = direction, quadHash = quadHash,
    )

    private fun attempt(
        index: Int,
        pad: Int,
        bicubic: Boolean,
        inverted: Boolean = false,
        axisAware: Boolean = false,
        orthogonal: Boolean = false,
        terminalText: String = "RAW",
        probability: Float = 0.4f,
        finishText: String = "",
        finishReason: String = "blank",
        accepted: Boolean = false,
        intentionallyKept: Boolean = false,
        warpNull: Boolean = false,
        direction: String = "h",
        quadHash: String = hash(index),
    ): List<Event> {
        val start = event(index, EventType.ATTEMPT_START).copy(
            reason = when {
                axisAware -> "axis-aware-crop"
                orthogonal -> "orthogonal-orientation"
                inverted -> "inverted-source-rgb"
                else -> null
            },
            stripPad = pad,
            bicubic = bicubic,
        )
        val crop = event(index, EventType.CROP).copy(
            reason = if (warpNull) "warp-null" else "warped",
            stripPad = pad,
            bicubic = bicubic,
            direction = direction,
            stripWidth = if (warpNull) null else 80,
            stripHeight = if (warpNull) null else 48,
            quadSha256 = quadHash,
        )
        val finish = event(index, EventType.ATTEMPT_END).copy(
            reason = when {
                warpNull && axisAware -> "axis-aware-rejected"
                warpNull && orthogonal -> "orthogonal-rejected"
                warpNull && inverted -> "polarity-rejected"
                intentionallyKept -> "ignored"
                else -> finishReason
            },
            text = finishText,
            accepted = accepted,
            intentionallyKept = intentionallyKept,
            direction = direction,
            probabilityBits = if ((inverted || axisAware || orthogonal) && !warpNull) {
                probability.toRawBits()
            } else {
                null
            },
        )
        if (warpNull || intentionallyKept) return listOf(start, crop, finish)
        val infer = event(index, EventType.INFER).copy(
            role = OcrSelectionDiagnostics.InferRole.PRIMARY,
            reason = "completed",
            actualMargin = 32,
            text = terminalText,
            probabilityBits = probability.toRawBits(),
            inputWidth = 112,
            inputHeight = 48,
            chwSha256 = hash(10),
        )
        val context = event(index, EventType.CONTEXT).copy(
            requestedMargin = 32,
            actualMargin = 32,
            selectedMargin = 32,
            text = terminalText,
            probabilityBits = probability.toRawBits(),
            stemEvaluation = OcrSelectionDiagnostics.StemEvaluation.ABSENT,
        )
        val terminal = event(index, EventType.TERMINAL).copy(
            reason = "no-circle",
            text = terminalText,
            probabilityBits = probability.toRawBits(),
        )
        return listOf(start, crop, infer, context, terminal, finish)
    }

    private fun finish(
        attempts: List<Event>,
        reason: String,
        text: String,
        direction: String = "h",
        intentionallyKept: Boolean = false,
    ): List<Event> = attempts + event(attempts.lastOrNull()?.attemptIndex ?: -1, EventType.LINE_END).copy(
        reason = reason,
        text = text,
        direction = direction,
        accepted = text.isNotBlank(),
        intentionallyKept = intentionallyKept,
        nativeCallsStarted = attempts.count { it.type == EventType.INFER }.toLong(),
        nativeCallsCompleted = attempts.count { it.type == EventType.INFER }.toLong(),
    )

    private fun event(index: Int, type: EventType) =
        Event(callOrdinal = 1, lineIndex = 0, attemptIndex = index, type = type)
    private fun hash(value: Int): String = value.toString(16).padStart(64, '0')
    private fun validate(events: List<Event>) =
        validateNativeReaderOcrLineCoverage(events, events.single { it.type == EventType.LINE_END })

    private fun rejects(events: List<Event>) {
        try {
            validate(events)
        } catch (failure: RuntimeException) {
            assertTrue(
                failure is IllegalStateException || failure is IllegalArgumentException ||
                    failure is NoSuchElementException,
            )
            return
        }
        fail("Malformed coverage was accepted")
    }
}
