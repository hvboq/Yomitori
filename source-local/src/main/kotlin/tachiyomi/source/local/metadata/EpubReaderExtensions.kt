package tachiyomi.source.local.metadata

import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import mihon.core.archive.EpubReader
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.time.DateTimeException
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId

/**
 * Fills manga and chapter metadata using this epub file's metadata.
 */
fun EpubReader.fillMetadata(manga: SManga, chapter: SChapter) {
    val metadata = getPackageMetadata() ?: return
    val namespace = metadata.tag().namespace()
    val fields = metadata.children().flatMap { field ->
        // Open eBook packages may group descriptive fields under dc-metadata.
        if (field.tag().localName().equals("dc-metadata", ignoreCase = true) && field.tag().namespace() == namespace) {
            field.children()
        } else {
            listOf(field)
        }
    }
    fun text(name: String) = fields.firstOrNull { it.isDublinCoreField(name, namespace) }?.text()

    val creator = text("creator")
    if (manga.author.isNullOrBlank()) {
        creator?.takeIf { it.isNotBlank() }?.let { manga.author = it }
    }
    if (manga.description.isNullOrBlank()) {
        text("description")?.takeIf { it.isNotBlank() }?.let { manga.description = it }
    }
    text("title")?.let { chapter.name = it }
    (text("publisher") ?: creator)?.let { chapter.scanlator = it }
    metadata.chapterDate(fields, namespace)?.let { chapter.date_upload = it }
}

private fun Element.isDublinCoreField(name: String, packageNamespace: String): Boolean {
    if (!tag().localName().equals(name, ignoreCase = true)) return false
    val namespace = tag().namespace()
    // Older documents sometimes use dc: without declaring it. Jsoup assigns the default namespace.
    val legacy = namespace == packageNamespace || namespace == Parser.NamespaceXml
    return namespace == DUBLIN_CORE || (legacy && tagName().equals("dc:$name", ignoreCase = true))
}

private fun Element.chapterDate(fields: List<Element>, packageNamespace: String): Long? {
    val dates = fields.filter { it.isDublinCoreField("date", packageNamespace) }
    // EPUB 2 can give the publication and other events separate dc:date entries.
    val byPublication = dates.sortedBy { date ->
        val event = date.attributes().firstOrNull { attr ->
            (attr.localName() == "event" && attr.namespace() == OPF) ||
                (attr.namespace().isEmpty() && attr.key.equals("opf:event", ignoreCase = true))
        }
        when (event?.value) {
            "publication" -> 0
            null, "" -> 1
            else -> 2
        }
    }
    return byPublication.firstNotNullOfOrNull { parseChapterDate(it.text()) }
        ?: select("> *|meta[property=dcterms:modified]:not([refines])")
            .asSequence()
            .filter { it.tag().namespace() == packageNamespace }
            .firstNotNullOfOrNull { parseChapterDate(it.text()) }
}

private const val DUBLIN_CORE = "http://purl.org/dc/elements/1.1/"
private const val OPF = "http://www.idpf.org/2007/opf"
private val compactOffset = Regex("([+-][0-9]{2})([0-9]{2})$")
private val dateTimeSeparator = Regex("^([0-9]{4}-[0-9]{2}-[0-9]{2})[tT ]([0-9]{2}:.*)$")

private fun parseChapterDate(text: String): Long? {
    val value = text.trim()
    if (value.isEmpty() || value[0] !in '0'..'9') return null
    return try {
        val dtMatch = dateTimeSeparator.matchEntire(value)
        val instant = if (dtMatch != null) {
            val iso = compactOffset.replace("${dtMatch.groupValues[1]}T${dtMatch.groupValues[2]}", "$1:$2")
                .let { if (it.endsWith('z')) it.dropLast(1) + "Z" else it }
            OffsetDateTime.parse(iso).toInstant()
        } else {
            val day = when (value.length) {
                4 -> "$value-01-01"
                7 -> "$value-01"
                else -> value
            }
            LocalDate.parse(day).atStartOfDay(ZoneId.systemDefault()).toInstant()
        }
        // Chapter sync uses zero for an unknown date and would replace it with today's date.
        instant.toEpochMilli().let { if (it == 0L) 1L else it }
    } catch (_: DateTimeException) {
        null
    }
}
