package eu.kanade.tachiyomi.data.translation

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import li.joye.yakuyomi.engine.OcrLineProgress
import li.joye.yakuyomi.engine.PageProgress
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.RegionProgress
import li.joye.yakuyomi.engine.RegionState
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier

class PageDiagnosticSnapshotTest {
    private val json = Json { encodeDefaults = true }

    @Test
    fun `projection exposes only fixed structured observations and no text or authority objects`() {
        val state = journal()
        val snapshot = PageDiagnosticProjection.fromValidatedRecord(record(state), state)
        val encoded = json.encodeToString(snapshot)
        for (canary in listOf(PAGE_NAME, ORIGINAL_NAME, SOURCE_CANARY, TARGET_CANARY, CONTEXT_CANARY)) {
            withClue("A private canary escaped the diagnostic projection") { assertFalse(encoded.contains(canary)) }
        }
        val forbidden = setOf(
            "pageName", "name", "uri", "source", "target", "text", "translatedText", "progressPayload",
            "safeContextPayload", "processFence", "epoch", "original", "outputSnapshotName", "rawMaskSnapshotName",
        )
        fun checkKeys(element: JsonElement) {
            when (element) {
                is JsonObject -> {
                    assertTrue(element.keys.intersect(forbidden).isEmpty())
                    element.values.forEach(::checkKeys)
                }
                is JsonArray -> element.forEach(::checkKeys)
                else -> Unit
            }
        }
        checkKeys(json.parseToJsonElement(encoded))
        assertOnlySafeObjectGraph(snapshot)
        snapshot.binding shouldBe record(state).binding
        snapshot.outcome shouldBe record(state).outcome
        snapshot.recordedAtEpochMs shouldBe 1234L
    }

    @Test
    fun `raw bits preserve negative zero tiny values and finite values outside heuristic ranges`() {
        val state = journal()
        val snapshot = PageDiagnosticProjection.fromValidatedRecord(record(state), state)
        val region = snapshot.journal!!.regions.first()
        region.angleBits shouldBe (-0.0f).toRawBits()
        region.centerXBits shouldBe (-Float.MIN_VALUE).toRawBits()
        region.centerYBits shouldBe Float.MIN_VALUE.toRawBits()
        region.boxWidthBits shouldBe (-4.0f).toRawBits()
        region.boxHeightBits shouldBe 25.0f.toRawBits()
        region.lines.first().quad.first().xBits shouldBe (-0.0f).toRawBits()
        region.lines.first().quad.first().yBits shouldBe Float.MIN_VALUE.toRawBits()
        region.lines.first().scoreBits shouldBe (-1.25f).toRawBits()
        region.lines[1].scoreBits shouldBe Float.MIN_VALUE.toRawBits()
        json.encodeToString(snapshot).contains("NaN") shouldBe false
    }

    @Test
    fun `region states order directions and source preservation observations stay distinct`() {
        val state = journal()
        val regions = PageDiagnosticProjection.fromValidatedRecord(record(state), state).journal!!.regions
        regions.map { it.id } shouldBe listOf(0, 1, 2)
        regions.map { it.state } shouldBe listOf(
            PageDiagnosticRegionState.TRANSLATED,
            PageDiagnosticRegionState.OCR_PENDING,
            PageDiagnosticRegionState.INTENTIONALLY_KEPT,
        )
        regions.map { it.direction } shouldBe listOf(
            PageDiagnosticDirection.HORIZONTAL,
            PageDiagnosticDirection.VERTICAL,
            PageDiagnosticDirection.VERTICAL,
        )
        regions.map { it.lines.map { line -> line.lineIndex } } shouldBe listOf(listOf(0, 1), listOf(0, 1), listOf(0))
        regions.map { it.lines.map { line -> line.hasRecognizedText } } shouldBe
            listOf(listOf(true, true), listOf(false, true), listOf(true))
        regions.map { it.lines.map { line -> line.intentionallyKept } } shouldBe
            listOf(listOf(false, false), listOf(false, false), listOf(true))
        regions.last().onArt shouldBe true
        regions[1].lines.first().direction shouldBe PageDiagnosticDirection.VERTICAL
    }

    @Test
    fun `journal absence and a legacy unknown OCR breakdown are not guessed as zero geometry`() {
        val saved = record(null).let {
            it.copy(binding = it.binding.copy(sourceSha256 = null), outcome = it.outcome.copy(pendingOcr = null))
        }
        val snapshot = PageDiagnosticProjection.fromValidatedRecord(saved, null)
        snapshot.geometryStatus shouldBe PageDiagnosticGeometryStatus.ABSENT
        snapshot.journal shouldBe null
        snapshot.outcome.pendingOcr shouldBe null
        snapshot.binding.sourceSha256 shouldBe null
        snapshot.binding.contextSha256 shouldBe saved.binding.contextSha256
        json.parseToJsonElement(json.encodeToString(snapshot)).jsonObject["journal"] shouldBe JsonNull
    }

    @Test
    fun `strict progress decode rejects malformed schema geometry ids and oversized UTF8`() {
        val state = journal()
        val payload = json.parseToJsonElement(state.progressPayload).jsonObject
        val malformed = linkedMapOf(
            "schema" to JsonObject(payload + ("schemaVersion" to JsonPrimitive(99))).toString(),
            "dimensions" to JsonObject(payload + ("width" to JsonPrimitive(101))).toString(),
            "unknown line field" to
                replaceFirstLine(payload) { JsonObject(it + ("extra" to JsonPrimitive("rejected"))) },
            "short quad" to replaceFirstLine(payload) {
                JsonObject(it + ("quad" to JsonArray(it.getValue("quad").jsonArray.dropLast(1))))
            },
            "nonfinite score" to replaceFirstLine(payload) { JsonObject(it + ("score" to JsonPrimitive("NaN"))) },
            "id order" to replaceFirstRegion(payload) { JsonObject(it + ("id" to JsonPrimitive(7))) },
            "UTF8 bound" to replaceFirstLine(payload) {
                JsonObject(it + ("text" to JsonPrimitive("あ".repeat(OcrProgressCodec.MAX_PAYLOAD_BYTES / 2))))
            },
        )
        assertTrue(malformed.getValue("UTF8 bound").length <= OcrProgressCodec.MAX_PAYLOAD_BYTES)
        assertTrue(
            malformed.getValue("UTF8 bound").toByteArray(Charsets.UTF_8).size > OcrProgressCodec.MAX_PAYLOAD_BYTES,
        )
        for ((label, value) in malformed) {
            withClue(label) {
                shouldThrow<IllegalArgumentException> {
                    PageDiagnosticProjection.fromValidatedRecord(record(state), state.copy(progressPayload = value))
                }
            }
        }
    }

    @Test
    fun `region boundary is accepted and region or line overflow cannot escape the decoder`() {
        val base = sampleProgress().regions[1].let { it.copy(id = 0, lines = listOf(it.lines.first())) }
        val maximum = PageProgress(100, 100, List(MAX_SUMMARY_REGIONS) { base.copy(id = it) })
        val state = journal(maximum)
        val saved = record(state, PageProcessingOutcome.fromProgress(maximum, MAX_SUMMARY_REGIONS))
        PageDiagnosticProjection.fromValidatedRecord(saved, state).journal!!.regions.size shouldBe MAX_SUMMARY_REGIONS

        val one = json.parseToJsonElement(OcrProgressCodec.encode(PageProgress(100, 100, listOf(base)))).jsonObject
        val region = one.getValue("regions").jsonArray.first().jsonObject
        val tooManyRegions = JsonObject(
            one +
                (
                    "regions" to
                        JsonArray(List(MAX_SUMMARY_REGIONS + 1) { JsonObject(region + ("id" to JsonPrimitive(it))) })
                    ),
        ).toString()
        val tooManyLines = replaceFirstRegion(one) { firstRegion ->
            val line = firstRegion.getValue("lines").jsonArray.first()
            JsonObject(firstRegion + ("lines" to JsonArray(List(MAX_SUMMARY_LINES + 1) { line })))
        }
        // The payload byte cap may be reached before the count cap; neither case may be accepted.
        for (payload in listOf(tooManyRegions, tooManyLines)) {
            shouldThrow<IllegalArgumentException> {
                PageDiagnosticProjection.fromValidatedRecord(record(state), state.copy(progressPayload = payload))
            }
        }
    }

    @Test
    fun `recorded provenance completion and mask metadata remain descriptive without body reads`() {
        for (provenance in PartialPageStore.OriginalProvenance.entries) {
            val state = journal().let { it.copy(original = it.original.copy(provenance = provenance), complete = true) }
            val snapshot = PageDiagnosticProjection.fromValidatedRecord(record(state), state)
            val journal = snapshot.journal!!
            journal.originalProvenance.name shouldBe provenance.name
            journal.complete shouldBe true // Do not replace recorded completion with !progress.hasPending.
            journal.generation shouldBe 3L
            journal.baseRevision shouldBe BASE_REVISION
            journal.originalSha256 shouldBe state.original.sha256
            journal.originalLength shouldBe state.original.length
            journal.outputSha256 shouldBe state.outputSha256
            journal.outputLength shouldBe state.outputLength
            journal.rawMaskRecordedSha256 shouldBe state.rawMaskSha256
            journal.rawMaskRecordedLength shouldBe state.rawMaskLength
            journal.rawMaskExpectedEncoding shouldBe PageDiagnosticMaskEncoding.PNG
            journal.rawMaskValidation shouldBe PageDiagnosticMaskValidation.METADATA_ONLY
            journal.regions.any { it.state == PageDiagnosticRegionState.OCR_PENDING } shouldBe true
        }
    }

    @Test
    fun `unsafe metadata and changed bindings are rejected before they can become diagnostic strings`() {
        val state = journal()
        val saved = record(state)
        val altered = listOf(
            state.copy(rawMaskSha256 = "content://private-provider/not-a-digest"),
            state.copy(baseRevision = CONTEXT_CANARY),
            state.copy(generation = 0),
            state.copy(original = state.original.copy(length = 0)),
            state.copy(rawMaskLength = 32),
            state.copy(outputSha256 = "e".repeat(64)),
            state.copy(pageName = "changed-private-page-name.png"),
        )
        for (changed in altered) {
            shouldThrow<IllegalArgumentException> { PageDiagnosticProjection.fromValidatedRecord(saved, changed) }
        }
        shouldThrow<IllegalArgumentException> {
            PageDiagnosticProjection.fromValidatedRecord(
                saved.copy(binding = saved.binding.copy(sourceTokenSha256 = CONTEXT_CANARY)),
                state,
            )
        }
        shouldThrow<IllegalArgumentException> { PageDiagnosticProjection.fromValidatedRecord(saved, null) }
    }

    @Test
    fun `a stored final no text result is distinct from absent historical geometry`() {
        val progress = PageProgress(100, 100, emptyList(), noTextDetected = true)
        val state = journal(progress).copy(complete = true)
        val snapshot = PageDiagnosticProjection.fromValidatedRecord(
            record(state, PageProcessingOutcome.fromProgress(progress, 0, skipped = true)),
            state,
        )
        snapshot.geometryStatus shouldBe PageDiagnosticGeometryStatus.STORED_PROGRESS_VALIDATED
        snapshot.journal!!.noTextDetected shouldBe true
        snapshot.journal!!.regions shouldBe emptyList()
        snapshot.outcome.reason shouldBe PageProcessingReason.NO_TEXT
    }

    private fun sampleProgress(): PageProgress = PageProgress(
        100,
        100,
        listOf(
            RegionProgress(
                0, RegionState.TRANSLATED,
                listOf(line(SOURCE_CANARY, score = -1.25f), line("second line", score = Float.MIN_VALUE)),
                "h", angle = -0.0f, cx = -Float.MIN_VALUE, cy = Float.MIN_VALUE, boxW = -4f, boxH = 25f,
                translatedText = TARGET_CANARY,
            ),
            RegionProgress(
                1,
                RegionState.OCR_PENDING,
                listOf(line(" \t", direction = "v"), line("held recognized line", direction = "v")),
                "v",
            ),
            RegionProgress(
                2,
                RegionState.INTENTIONALLY_KEPT,
                listOf(line("policy-kept line", direction = "v").copy(intentionallyKept = true)),
                "v",
                onArt = true,
            ),
        ),
    )

    private fun line(text: String, score: Float = 0.75f, direction: String = "h") = OcrLineProgress(
        listOf(Pt(-0.0f, Float.MIN_VALUE), Pt(15f, 0f), Pt(15f, 20f), Pt(0f, 20f)),
        score,
        direction,
        text,
    )

    private fun journal(progress: PageProgress = sampleProgress()) = PartialPageStore.State(
        pageName = PAGE_NAME,
        revision = REVISION,
        baseRevision = BASE_REVISION,
        generation = 3,
        original = PartialPageStore.Original(ORIGINAL_NAME, "a".repeat(64), 100),
        previousOutputSha256 = "b".repeat(64),
        outputSha256 = "c".repeat(64),
        outputLength = 101,
        rawMaskSha256 = "d".repeat(64),
        rawMaskLength = 33,
        width = progress.width,
        height = progress.height,
        progressPayload = OcrProgressCodec.encode(progress),
        complete = false,
        safeContextPayload = "{\"privateCanary\":\"$CONTEXT_CANARY\"}",
    )

    private fun record(
        state: PartialPageStore.State?,
        outcome: PageProcessingOutcome = PageProcessingOutcome.fromProgress(sampleProgress(), 5),
    ) = PageProcessingRecord(
        PageProcessingBinding(
            pageNameSha256 = PartialPageStore.sha256(PAGE_NAME.toByteArray(Charsets.UTF_8)),
            sourceSha256 = state?.original?.sha256 ?: "a".repeat(64),
            displaySha256 = state?.outputSha256 ?: "c".repeat(64),
            sourceTokenSha256 = "f".repeat(64),
            journalRevision = state?.revision,
            contextSha256 = "e".repeat(64),
        ),
        outcome,
        1234,
    )

    private fun replaceFirstRegion(payload: JsonObject, transform: (JsonObject) -> JsonObject): String =
        JsonObject(
            payload + (
                "regions" to JsonArray(
                    payload.getValue("regions").jsonArray.mapIndexed { index, region ->
                        if (index == 0) transform(region.jsonObject) else region
                    },
                )
                ),
        ).toString()

    private fun replaceFirstLine(payload: JsonObject, transform: (JsonObject) -> JsonObject): String =
        replaceFirstRegion(payload) { region ->
            JsonObject(
                region + (
                    "lines" to JsonArray(
                        region.getValue("lines").jsonArray.mapIndexed { index, line ->
                            if (index == 0) transform(line.jsonObject) else line
                        },
                    )
                    ),
            )
        }

    private fun assertOnlySafeObjectGraph(value: Any?) {
        when (value) {
            null, is String, is Number, is Boolean, is Enum<*> -> Unit
            is List<*> -> value.forEach(::assertOnlySafeObjectGraph)
            else -> {
                assertFalse(
                    value is PartialPageStore.State || value is PageProgress || value is RegionProgress ||
                        value is OcrLineProgress || value is Pt,
                )
                assertTrue(value.javaClass.packageName == "eu.kanade.tachiyomi.data.translation")
                value.javaClass.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }.forEach {
                    it.isAccessible = true
                    assertOnlySafeObjectGraph(it.get(value))
                }
            }
        }
    }

    private companion object {
        const val PAGE_NAME = "private-page-name-canary.png"
        const val ORIGINAL_NAME = "private-original-name-canary.png"
        const val SOURCE_CANARY = "RECOGNIZED-CANARY-日本語"
        const val TARGET_CANARY = "TRANSLATED-CANARY-한국어"
        const val CONTEXT_CANARY = "context-canary-private-value"
        const val REVISION = "00000000-0000-4000-8000-000000000001"
        const val BASE_REVISION = "00000000-0000-4000-8000-000000000002"
    }
}
