package eu.kanade.tachiyomi.data.translation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ReaderLocationDiagnosticTest {
    @Test
    fun `existing online loader stays distinct from a fresh readable download lookup`() {
        val json = ReaderLocationDiagnostic(ReaderLoaderKind.ONLINE_CACHE, true, available(lookup()))
            .toDiagnosticJson()
        assertEquals(setOf("actualLoaderKind", "actualSourceIsBuiltinHitomi", "downloadLookup"), json.keys)
        assertEquals("ONLINE_CACHE", json.getValue("actualLoaderKind").jsonPrimitive.content)
        assertTrue(json.getValue("actualSourceIsBuiltinHitomi").jsonPrimitive.boolean)
        val fresh = json.getValue("downloadLookup").jsonObject
        assertEquals(setOf("startedAtEpochMs", "finishedAtEpochMs", "state", "value"), fresh.keys)
        val value = fresh.getValue("value").jsonObject
        assertTrue(value.getValue("readable").jsonPrimitive.boolean)
        assertEquals(2, value.getValue("firstReadableCandidateOrdinal").jsonPrimitive.int)
        assertEquals(
            setOf(
                "rootState", "rootUriSha256", "sourceFolderNameSha256", "mangaFolderNameSha256",
                "chapterNameSha256", "chapterUrlSha256", "scanlatorState", "scanlatorSha256",
                "disallowNonAscii", "orderedCandidateNameSha256", "found", "readable",
                "firstReadableCandidateOrdinal",
            ),
            value.keys,
        )
        assertEquals(10, value.getValue("orderedCandidateNameSha256").jsonArray.size)
        assertEquals(
            value.getValue("orderedCandidateNameSha256").jsonArray[0],
            value.getValue("orderedCandidateNameSha256").jsonArray[1],
        )
    }

    @Test
    fun `a local loader can have no lookup and errors do not mean a negative lookup`() {
        for (state in listOf(DiagnosticObservationState.UNAVAILABLE, DiagnosticObservationState.ERROR)) {
            val json = ReaderLocationDiagnostic(
                ReaderLoaderKind.LOCAL_DIRECTORY,
                false,
                DiagnosticObservation(3, 5, state, null),
            ).toDiagnosticJson()
            assertEquals("LOCAL_DIRECTORY", json.getValue("actualLoaderKind").jsonPrimitive.content)
            val fresh = json.getValue("downloadLookup").jsonObject
            assertEquals(state.name, fresh.getValue("state").jsonPrimitive.content)
            assertEquals(JsonNull, fresh.getValue("value"))
        }
    }

    @Test
    fun `metadata digest means exact UTF8 string bytes rather than normalized URI or image content`() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            diagnosticLookupStringSha256(""),
        )
        assertNotEquals(diagnosticLookupStringSha256("\u00e9"), diagnosticLookupStringSha256("e\u0301"))
        assertNotEquals(
            diagnosticLookupStringSha256("content://neutral/A%2FB"),
            diagnosticLookupStringSha256("content://neutral/A/B"),
        )
        assertNotEquals(
            diagnosticLookupStringSha256("content://neutral/A"),
            diagnosticLookupStringSha256("content://neutral/a"),
        )
        val canary = "private-title-url-or-path-CANARY"
        val data = lookup().copy(chapterNameSha256 = diagnosticLookupStringSha256(canary))
        val encoded = ReaderLocationDiagnostic(ReaderLoaderKind.DOWNLOADED, false, available(data))
            .toDiagnosticJson().toString()
        assertFalse(encoded.contains(canary))
    }

    @Test
    fun `raw strings and invalid cross field observations cannot enter the static report`() {
        val bad = "private-error-CANARY"
        val valid = lookup()
        for (data in listOf(
            valid.copy(rootUriSha256 = bad),
            valid.copy(sourceFolderNameSha256 = bad),
            valid.copy(mangaFolderNameSha256 = bad),
            valid.copy(chapterNameSha256 = bad),
            valid.copy(chapterUrlSha256 = bad),
            valid.copy(orderedCandidateNameSha256 = List(10) { bad }),
            valid.copy(scanlatorState = DownloadLookupScanlatorState.VALUE, scanlatorSha256 = bad),
            valid.copy(rootState = DownloadLookupRootState.ABSENT),
            valid.copy(found = false),
            valid.copy(readable = false),
            valid.copy(firstReadableCandidateOrdinal = 10),
            valid.copy(orderedCandidateNameSha256 = emptyList()),
            valid.copy(scanlatorSha256 = "a".repeat(64)),
        )) {
            val error = assertThrows<IllegalArgumentException> {
                ReaderLocationDiagnostic(ReaderLoaderKind.ONLINE_CACHE, true, available(data)).toDiagnosticJson()
            }
            assertFalse(error.message.orEmpty().contains(bad))
        }
        assertThrows<IllegalArgumentException> {
            ReaderLocationDiagnostic(
                ReaderLoaderKind.OTHER,
                null,
                DiagnosticObservation(1, 2, DiagnosticObservationState.ERROR, valid),
            ).toDiagnosticJson()
        }
    }

    @Test
    fun `null and blank scanlator and absent root remain separate observations`() {
        val absent = lookup().copy(
            rootState = DownloadLookupRootState.ABSENT,
            rootUriSha256 = null,
            found = false,
            readable = false,
            firstReadableCandidateOrdinal = null,
        )
        val blank = absent.copy(
            scanlatorState = DownloadLookupScanlatorState.BLANK,
            scanlatorSha256 = diagnosticLookupStringSha256(""),
        )
        for (data in listOf(absent, blank)) {
            val encoded = ReaderLocationDiagnostic(ReaderLoaderKind.DOWNLOADED, false, available(data))
                .toDiagnosticJson().toString()
            val value = Json.parseToJsonElement(encoded).jsonObject.getValue("downloadLookup").jsonObject
                .getValue("value").jsonObject
            assertEquals("ABSENT", value.getValue("rootState").jsonPrimitive.content)
            assertFalse(value.getValue("found").jsonPrimitive.boolean)
            assertFalse(value.getValue("readable").jsonPrimitive.boolean)
            assertEquals(data.scanlatorState.name, value.getValue("scanlatorState").jsonPrimitive.content)
        }
    }

    private fun lookup() = DownloadLookupDiagnostic(
        rootState = DownloadLookupRootState.PRESENT,
        rootUriSha256 = "a".repeat(64),
        sourceFolderNameSha256 = "b".repeat(64),
        mangaFolderNameSha256 = "c".repeat(64),
        chapterNameSha256 = "d".repeat(64),
        chapterUrlSha256 = "e".repeat(64),
        scanlatorState = DownloadLookupScanlatorState.NULL,
        scanlatorSha256 = null,
        disallowNonAscii = false,
        orderedCandidateNameSha256 = listOf("f".repeat(64), "f".repeat(64)) + List(8) { "a".repeat(64) },
        found = true,
        readable = true,
        firstReadableCandidateOrdinal = 2,
    )

    private fun <T> available(value: T): DiagnosticObservation<T> =
        DiagnosticObservation(1, 2, DiagnosticObservationState.AVAILABLE, value)
}
