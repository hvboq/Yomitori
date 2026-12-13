package eu.kanade.tachiyomi.data.translation

import li.joye.yakuyomi.engine.GlossaryEntry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GlossaryTextFormatTest {
    @Test fun escapedSeparatorsBackslashesAndSupplementaryTextRoundTrip() {
        val rows = listOf(GlossaryEntry("#=\\😀", "가=#\\", "=#\\"), GlossaryEntry("名前", "이름"))
        val canonical = GlossaryTextFormat.format(rows)
        assertEquals(rows, GlossaryTextFormat.parse(" # comment\r\n\n" + canonical.replace("\n", "\r\n")).terms)
        assertTrue(GlossaryTextFormat.parse("\n# ignored\n").terms!!.isEmpty())
    }

    @Test fun badRowsDoNotReplaceAnyDraft() {
        for (bad in listOf("a", "=b", "a= ", "a=b=c", "a#=b", "a=b#c#d", "a=\\t", "a=b\\", "a=\ud800", "A=x")) {
            val result = GlossaryTextFormat.parse("# first\r\na=b\n$bad")
            assertNull(result.terms)
            assertEquals(3, result.issues.single().line)
        }
        val result = GlossaryTextFormat.parse(List(45) { "secret" }.joinToString("\n"))
        assertEquals(20, result.issues.size)
        assertEquals(25, result.additionalErrors)
        assertFalse(result.issues.toString().contains("secret"))
    }

    @Test fun sizeAndCountBoundsAreCheckedBeforeExpansion() {
        for (invalid in listOf("😀".repeat(65536), "\n".repeat(513), List(101) { "a=b" }.joinToString("\n"))) {
            assertNull(GlossaryTextFormat.parse(invalid).terms)
        }
        assertEquals(
            listOf(GlossaryEntry("a", "b")),
            GlossaryTextFormat.parse(
                List(100) {
                    "a=b"
                }.joinToString("\n"),
            ).terms,
        )
    }
}
