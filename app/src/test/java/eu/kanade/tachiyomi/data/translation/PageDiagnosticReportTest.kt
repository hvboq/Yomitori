package eu.kanade.tachiyomi.data.translation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import li.joye.yakuyomi.engine.GlossaryEntry
import li.joye.yakuyomi.engine.TranslationContext
import li.joye.yakuyomi.engine.TranslationPromptOptions
import li.joye.yakuyomi.engine.TranslatorConfig
import li.joye.yakuyomi.engine.promptoptions.fromTranslator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException

class PageDiagnosticReportTest {
    @Test
    fun diagnosticJsonHasNoGlossaryOrStyleCanaries() {
        val options =
            TranslationPromptOptions(
                listOf(GlossaryEntry("name-canary", "target-canary", "note-canary")),
                "style-canary",
            )
        val context = TranslationContext.fromTranslator(TranslatorConfig(), options)
        val saved = snapshot()
        val bytes = report(saved.copy(binding = saved.binding.copy(contextSha256 = context.semanticFingerprint)))
        assertTrue(context.semanticFingerprint in bytes.decodeToString())
        assertFalse("canary" in bytes.decodeToString())
    }

    @Test
    fun `reader location is a current independent observation included in the frozen document bound`() {
        val location = ReaderLocationDiagnostic(ReaderLoaderKind.ONLINE_CACHE, true, unavailable())
        val bytes = report(readerLocation = location)
        val json = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        assertEquals(2, json.getValue("schemaVersion").jsonPrimitive.int)
        val current = json.getValue("readerLocation").jsonObject
        assertEquals("ONLINE_CACHE", current.getValue("actualLoaderKind").jsonPrimitive.content)
        assertEquals(
            "UNAVAILABLE",
            current.getValue("downloadLookup").jsonObject.getValue("state").jsonPrimitive.content,
        )
        assertEquals(bytes.size, report(maximumBytes = bytes.size, readerLocation = location).size)
        assertThrows<IllegalArgumentException> {
            report(maximumBytes = bytes.size - 1, readerLocation = location)
        }
    }

    @Test
    fun `separate observation times and unavailable historical facts cannot become current settings claims`() {
        val json = Json.parseToJsonElement(report().decodeToString()).jsonObject
        assertEquals(2, json.getValue("schemaVersion").jsonPrimitive.int)
        assertEquals(JsonNull, json.getValue("readerLocation"))
        assertFalse(json.getValue("observationsAreAtomic").jsonPrimitive.boolean)
        assertEquals("NOT_RECORDED", json.getValue("historicalEngineConfiguration").jsonPrimitive.content)
        assertEquals("NOT_RECORDED", json.getValue("loadedModelByteIdentity").jsonPrimitive.content)
        assertEquals(2, json.getValue("selection").jsonObject.getValue("pageIndexZeroBased").jsonPrimitive.int)
        val saved = json.getValue("savedPage").jsonObject
        assertEquals(101, saved.getValue("startedAtEpochMs").jsonPrimitive.int)
        assertEquals(109, saved.getValue("finishedAtEpochMs").jsonPrimitive.int)
        assertEquals(JsonNull, saved.getValue("value").jsonObject.getValue("journal"))
        assertEquals("ABSENT", saved.getValue("value").jsonObject.getValue("geometryStatus").jsonPrimitive.content)
        val engine = json.getValue("currentOwnedEngine").jsonObject
        assertEquals(301, engine.getValue("startedAtEpochMs").jsonPrimitive.int)
        assertEquals("BUSY", engine.getValue("value").jsonObject.getValue("availability").jsonPrimitive.content)
        assertEquals(JsonNull, engine.getValue("value").jsonObject.getValue("snapshot"))
        for (field in listOf(
            "recognizedTextIncluded",
            "translatedTextIncluded",
            "imagesIncluded",
            "credentialsIncluded",
        )) {
            assertFalse(json.getValue(field).jsonPrimitive.boolean)
        }
    }

    @Test
    fun `current file candidate identity and nullable OCR breakdown remain explicitly scoped`() {
        val json = Json.parseToJsonElement(report().decodeToString()).jsonObject
        val saved = json.getValue("savedPage").jsonObject.getValue("value").jsonObject
        assertEquals(JsonNull, saved.getValue("outcome").jsonObject.getValue("pendingOcr"))
        assertEquals(JsonNull, saved.getValue("binding").jsonObject.getValue("sourceSha256"))
        val model = json.getValue("currentDiskModelCandidates").jsonObject.getValue("value").jsonObject
        assertEquals("CURRENT_DISK_CANDIDATES_ONLY", model.getValue("scope").jsonPrimitive.content)
        assertEquals("ENCODED_BYTES_SHA256", model.getValue("digestEncoding").jsonPrimitive.content)
        assertEquals("PER_FILE_METADATA_CHECKS_NOT_ATOMIC", model.getValue("consistency").jsonPrimitive.content)
    }

    @Test
    fun `only strict digest and revision strings may cross the saved page allowlist`() {
        for (privateValue in listOf(
            "private-key-CANARY",
            "https://private.invalid/path",
            "私の原文CANARY",
            "/private/model.bin",
        )) {
            val failure = assertThrows<IllegalArgumentException> {
                report(saved = snapshot().copy(binding = snapshot().binding.copy(pageNameSha256 = privateValue)))
            }
            assertFalse(failure.message.orEmpty().contains(privateValue))
        }
        val encoded = report().decodeToString()
        for (forbidden in listOf(
            "apiBase",
            "apiKey",
            "configSignature",
            "pageName\"",
            "uri\"",
            "progressPayload",
            "safeContextPayload",
        )) {
            assertFalse(encoded.contains(forbidden), forbidden)
        }
    }

    @Test
    fun `report size and invalid build observations fail before any document is prepared`() {
        val bytes = report()
        assertEquals(bytes.size, report(maximumBytes = bytes.size).size)
        assertThrows<IllegalArgumentException> { report(maximumBytes = bytes.size - 1) }
        assertThrows<IllegalArgumentException> { report(build = BUILD.copy(commit = "private-canary")) }
        assertThrows<IllegalArgumentException> { report(build = BUILD.copy(versionName = "https://private.invalid")) }
        assertThrows<IllegalArgumentException> { report(pageIndex = -1) }
    }

    @Test
    fun `unavailable and failed observations retain no exception values`(): Unit = runBlocking {
        var now = 10L
        val absent = PageDiagnosticReport.observe<String>(clock = { now++ }) { null }
        assertEquals(DiagnosticObservationState.UNAVAILABLE, absent.state)
        assertEquals(10L, absent.startedAtEpochMs)
        assertEquals(11L, absent.finishedAtEpochMs)
        val failed = PageDiagnosticReport.observe<String>(clock = {
            now++
        }) { throw IOException("private-error-CANARY") }
        assertEquals(DiagnosticObservationState.ERROR, failed.state)
        assertEquals(null, failed.value)
        val encoded = PageDiagnosticReport.encode(
            BUILD,
            0,
            null,
            absentPage(),
            unavailable(),
            unavailable(),
            unavailable(),
        ).decodeToString()
        assertFalse(encoded.contains("private-error-CANARY"))
    }

    @Test
    fun `cancellation and fatal errors are never converted into a successful unavailable report`(): Unit = runBlocking {
        for (failure in listOf(CancellationException("cancel canary"), AssertionError("fatal canary"))) {
            val actual = try {
                PageDiagnosticReport.observe<String> { throw failure }
                error("Expected original failure")
            } catch (actual: Throwable) {
                actual
            }
            assertSame(failure, actual)
        }
    }

    @Test
    fun `inconsistent availability is rejected rather than silently hiding a value`() {
        assertThrows<IllegalArgumentException> {
            PageDiagnosticReport.encode(
                BUILD,
                0,
                null,
                absentPage(),
                unavailable(),
                available(EngineDiagnosticObservation(EngineDiagnosticAvailability.AVAILABLE), 3),
                unavailable(),
            )
        }
        assertThrows<IllegalArgumentException> {
            PageDiagnosticReport.encode(
                BUILD,
                0,
                null,
                DiagnosticObservation(1, 2, DiagnosticObservationState.ERROR, snapshot()),
                unavailable(),
                unavailable(),
                unavailable(),
            )
        }
    }

    private fun report(
        saved: PageDiagnosticSnapshot = snapshot(),
        maximumBytes: Int = DiagnosticExportSession.MAX_BYTES,
        build: DiagnosticBuildIdentity = BUILD,
        pageIndex: Int = 2,
        readerLocation: ReaderLocationDiagnostic? = null,
    ) = PageDiagnosticReport.encode(
        build,
        pageIndex,
        7,
        available(saved, 101),
        unavailable(),
        available(EngineDiagnosticObservation(EngineDiagnosticAvailability.BUSY), 301),
        available(
            CurrentModelObservations(
                selectionState = CurrentModelSelectionState.COMPLETE,
                candidateOrderNotGuaranteed = false,
                files = emptyList(),
            ),
            401,
        ),
        maximumBytes,
        readerLocation,
    )

    private fun snapshot() = PageDiagnosticSnapshot(
        binding = PageProcessingBinding("a".repeat(64), null, "b".repeat(64), "c".repeat(64), null, "d".repeat(64)),
        outcome = PageProcessingOutcome(PageProcessingReason.UNKNOWN),
        recordedAtEpochMs = 5,
        geometryStatus = PageDiagnosticGeometryStatus.ABSENT,
        journal = null,
    )

    private fun <T> available(value: T, started: Long) = DiagnosticObservation(
        started,
        started + 8,
        DiagnosticObservationState.AVAILABLE,
        value,
    )
    private fun <T> unavailable(): DiagnosticObservation<T> = DiagnosticObservation(
        201,
        209,
        DiagnosticObservationState.UNAVAILABLE,
        null,
    )
    private fun absentPage(): DiagnosticObservation<PageDiagnosticSnapshot> = unavailable()

    companion object {
        private val BUILD = DiagnosticBuildIdentity(120, "0.23.0-yomitori.54", "77bf89a1")
    }
}
