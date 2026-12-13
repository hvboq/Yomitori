package eu.kanade.tachiyomi.data.translation

import li.joye.yakuyomi.engine.GlossaryEntry
import li.joye.yakuyomi.engine.GlossaryValidationException
import li.joye.yakuyomi.engine.TranslationPromptOptions

internal object GlossaryTextFormat {
    data class Issue(val line: Int, val reason: String, val field: String = "")
    class Result(val terms: List<GlossaryEntry>?, val issues: List<Issue>, val additionalErrors: Int)

    fun parse(text: String): Result {
        if (text.length > MangaTranslationGlossaryStore.MAX_FILE ||
            text.toByteArray().size > MangaTranslationGlossaryStore.MAX_FILE
        ) {
            return Result(null, listOf(Issue(1, "limit")), 0)
        }
        val terms = ArrayList<GlossaryEntry>()
        val seen = mutableMapOf<String, GlossaryEntry>()
        val issues = mutableListOf<Issue>()
        var additional = 0
        fun issue(line: Int, reason: String, field: String = "") {
            if (issues.size < 20) issues.add(Issue(line, reason, field)) else additional++
        }
        var rows = 0
        var offset = 0
        var line = 0
        while (offset < text.length) {
            line++
            if (line > 512) {
                issue(line, "limit")
                break
            }
            val end = text.indexOf('\n', offset).let { if (it < 0) text.length else it }
            val raw = text.substring(offset, end).removeSuffix("\r")
            offset = end + 1
            if (!Charsets.UTF_8.newEncoder().canEncode(raw)) {
                issue(line, "encoding")
                continue
            }
            if (raw.isBlank() || raw.trimStart().startsWith('#')) continue
            if (++rows > TranslationPromptOptions.MAX_ENTRIES) {
                issue(line, "limit")
                break
            }
            try {
                val fields = arrayOf(StringBuilder(), StringBuilder(), StringBuilder())
                var field = 0
                var escaped = false
                fun invalid(): Nothing = throw GlossaryValidationException("row", "invalid_line")
                for (c in raw) {
                    when {
                        escaped -> {
                            if (c != '\\' && c != '#' && c != '=') invalid()
                            fields[field].append(c)
                            escaped = false
                        }
                        c == '\\' -> escaped = true
                        c == '=' && field == 0 -> field = 1
                        c == '#' && field == 1 -> field = 2
                        c == '#' || c == '=' || c == '\r' -> invalid()
                        else -> fields[field].append(c)
                    }
                }
                if (escaped || field == 0) invalid()
                val entry = GlossaryEntry(fields[0].toString(), fields[1].toString(), fields[2].toString())
                val prior = seen.putIfAbsent(entry.sourceKey, entry)
                if (prior != null && prior != entry) issue(line, "duplicate", "source")
                terms.add(entry)
            } catch (e: GlossaryValidationException) {
                issue(line, e.reason, e.field)
            }
        }
        if (issues.isNotEmpty()) return Result(null, issues, additional)
        return try {
            Result(TranslationPromptOptions(terms).glossary, emptyList(), 0)
        } catch (e: GlossaryValidationException) {
            Result(null, listOf(Issue(line, e.reason, e.field)), 0)
        }
    }

    fun format(terms: List<GlossaryEntry>): String {
        fun escaped(value: String) = buildString {
            for (c in value) {
                if (c == '\\' || c == '#' || c == '=') append('\\')
                append(c)
            }
        }
        return TranslationPromptOptions(terms).glossary.joinToString("\n") {
            escaped(it.source) + " = " + escaped(it.target) + if (it.note.isEmpty()) "" else " # " + escaped(it.note)
        }
    }
}
