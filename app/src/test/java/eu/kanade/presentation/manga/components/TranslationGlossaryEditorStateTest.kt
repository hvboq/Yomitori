package eu.kanade.presentation.manga.components

import eu.kanade.tachiyomi.data.translation.GlossaryEditorSnapshot
import eu.kanade.tachiyomi.data.translation.GlossaryTextFormat
import eu.kanade.tachiyomi.data.translation.MangaGlossaryKey
import li.joye.yakuyomi.engine.GlossaryEntry
import li.joye.yakuyomi.engine.TranslationPromptOptions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class TranslationGlossaryEditorStateTest {
    private val defaults = TranslationPromptOptions(listOf(GlossaryEntry("A", "default")), "formal")
    private val empty = TranslationPromptOptions.EMPTY
    private val key = MangaGlossaryKey(1, "a".repeat(64))

    @Test fun conflictRetainsDraftAndOwnRevisionWhileInheritedPreviewRefreshes() {
        val editor = GlossaryEditorState(key)
        editor.loaded(GlossaryEditorSnapshot(empty, "one", defaults))
        editor.edit(0, defaults.glossary.single())
        editor.target = "own"
        editor.acceptRow()
        editor.loaded(GlossaryEditorSnapshot(defaults, "two", empty))
        assertEquals("one", editor.revision)
        assertEquals("own", editor.terms.single().target)
        assertTrue(editor.dirty)
        assertTrue(editor.snapshot!!.defaults.isEmpty())
        val second = GlossaryEditorState(MangaGlossaryKey(2, "b".repeat(64)))
        assertTrue(second.terms.isEmpty())
        assertNull(second.revision)
    }

    @Test fun cancelAndInvalidImportLeaveCommittedValuesUntouched() {
        val editor = GlossaryEditorState(null)
        editor.loaded(GlossaryEditorSnapshot(defaults, "rev", empty))
        editor.bulk = "a=b\ninvalid"
        editor.imported = GlossaryTextFormat.parse(editor.bulk!!)
        editor.applyImport()
        assertEquals(defaults.glossary, editor.terms)
        editor.imported = GlossaryTextFormat.parse("# empty")
        editor.applyImport()
        assertTrue(editor.terms.isEmpty())
        assertEquals(defaults.styleNote, editor.style)
        assertEquals(defaults, editor.snapshot!!.own)
    }

    @Test fun localDeletionRevealsDefaultAndStyleOnlyIsActive() {
        val editor = GlossaryEditorState(key)
        editor.loaded(GlossaryEditorSnapshot(TranslationPromptOptions(styleNote = "local"), null, defaults))
        assertTrue(editor.snapshot!!.preview().second.localStyle)
        editor.clearDraft()
        val (applied, summary) = editor.snapshot!!.preview(TranslationPromptOptions(editor.terms, editor.style))
        assertEquals(defaults, applied)
        assertTrue(summary.inheritedStyle)
    }

    @Test fun adoptCommittedUpdatesRevisionAndBaselineWhileClearingStaleValidation() {
        val editor = GlossaryEditorState(key)
        editor.loaded(GlossaryEditorSnapshot(empty, "rev-1", defaults))
        editor.edit(0)
        editor.validation = li.joye.yakuyomi.engine.GlossaryValidationException("source", "required")
        editor.error = tachiyomi.i18n.MR.strings.translation_glossary_required
        editor.source = "term"
        editor.target = "번역"
        editor.acceptRow()
        assertNull(editor.validation)
        assertNull(editor.error)
        assertTrue(editor.dirty)

        val committed = TranslationPromptOptions(listOf(GlossaryEntry("term", "번역")))
        editor.adoptAfterUnconfirmedSave(committed, GlossaryEditorSnapshot(committed, "rev-2", defaults))
        assertEquals("rev-2", editor.revision)
        assertEquals(committed, editor.snapshot!!.own)
        assertTrue(!editor.dirty)

        editor.edit(0, committed.glossary.single())
        editor.validation = li.joye.yakuyomi.engine.GlossaryValidationException("target", "required")
        editor.error = tachiyomi.i18n.MR.strings.translation_glossary_required
        editor.edit(0)
        assertNull(editor.validation)
        assertNull(editor.error)

        editor.validation = li.joye.yakuyomi.engine.GlossaryValidationException("source", "duplicate")
        editor.error = tachiyomi.i18n.MR.strings.translation_glossary_duplicate
        editor.imported = GlossaryTextFormat.parse("x = y")
        editor.applyImport()
        assertNull(editor.validation)
        assertNull(editor.error)

        editor.validation = li.joye.yakuyomi.engine.GlossaryValidationException("style", "limit")
        editor.error = tachiyomi.i18n.MR.strings.translation_glossary_limit
        editor.clearDraft()
        assertNull(editor.validation)
        assertNull(editor.error)
    }

    @Test fun unconfirmedSaveCannotAdoptAnotherEditorsRevision() {
        val editor = GlossaryEditorState(key)
        editor.loaded(GlossaryEditorSnapshot(empty, "original", defaults))
        editor.style = "my draft"
        val attempted = TranslationPromptOptions(styleNote = editor.style)
        val other = GlossaryEditorSnapshot(TranslationPromptOptions(styleNote = "another edit"), "latest", defaults)
        editor.loaded(other)
        editor.adoptAfterUnconfirmedSave(attempted, other)
        assertEquals(tachiyomi.i18n.MR.strings.translation_glossary_conflict, editor.error)
        assertEquals("original", editor.revision)
        assertEquals("my draft", editor.style)
        assertTrue(editor.dirty)
    }

    @Test fun englishKoreanResourceTypesAndAllPrivacyDisclosuresMatch() {
        val resources = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
            .map { File(it, "i18n/src/commonMain/moko-resources") }.first { it.isDirectory }
        fun table(locale: String): Map<String, String> {
            val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(File(resources, "$locale/strings.xml")).getElementsByTagName("string")
            return (0 until nodes.length).associate {
                val node = nodes.item(it) as Element
                node.getAttribute("name") to node.textContent
            }
        }
        fun glossary(table: Map<String, String>) = table.filterKeys {
            it.startsWith("translation_glossary_") || it == "translation_failure_glossary_context_unavailable"
        }
        val english = glossary(table("base"))
        val korean = glossary(table("ko"))
        assertEquals(49, english.size)
        assertEquals(english.keys, korean.keys)
        val format = Regex("""%[1-9][0-9]*\u0024[ds]""")
        for ((key, text) in english) {
            assertTrue(text.isNotBlank() && korean.getValue(key).isNotBlank(), key)
            assertEquals(
                format.findAll(text).map { it.value }.sorted().toList(),
                format.findAll(korean.getValue(key)).map { it.value }.sorted().toList(),
                key,
            )
        }
        for ((locale, words) in listOf(
            "base" to listOf("OCR text", "terms", "notes", "style guidance", "Images"),
            "ko" to listOf("OCR 텍스트", "용어", "메모", "말투 지침", "이미지"),
            "zh-rTW" to listOf("OCR 文字", "術語", "備註", "語氣指引", "圖片"),
        )) {
            val strings = table(locale)
            for (key in listOf(
                "onboarding_translation_description",
                "quickstart_what_body",
                "enhancements_guide_tr_ondevice_desc",
                "pref_translation_privacy_summary",
                "pref_translation_privacy_full",
            )) {
                assertTrue(words.all { it in strings.getValue(key) }, "$locale/$key")
            }
        }
    }
}
