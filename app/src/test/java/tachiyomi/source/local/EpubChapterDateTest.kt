package tachiyomi.source.local

import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import mihon.core.archive.ArchiveReader
import mihon.core.archive.EpubReader
import org.junit.jupiter.api.Test
import tachiyomi.source.local.metadata.fillMetadata
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class EpubChapterDateTest {
    @Test
    fun `calendar dates use local midnight at the first known day`() {
        for ((value, day) in mapOf("2016" to "2016-01-01", "2016-02" to "2016-02-01", "2016-02-29" to "2016-02-29")) {
            chapterDate("<dc:date>$value</dc:date>") shouldBe
                LocalDate.parse(day).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }
    }

    @Test
    fun `explicit offsets preserve the instant and fractional milliseconds`() {
        for ((value, utc) in mapOf(
            "2016-02-29T00:15:00Z" to "2016-02-29T00:15:00Z",
            "2016-02-29T00:15+09:00" to "2016-02-28T15:15:00Z",
            "2016-02-28T18:15:00.321987-0500" to "2016-02-28T23:15:00.321Z",
        )) {
            chapterDate("<dc:date>$value</dc:date>") shouldBe Instant.parse(utc).toEpochMilli()
        }
        chapterDate("<dc:date>1970-01-01T00:00:00Z</dc:date>") shouldBe 1L
    }

    @Test
    fun `publication event precedes creation and modified dates regardless of prefix`() {
        val metadata = """
            <dc:date o:event="creation">2001-01-01T00:00:00Z</dc:date>
            <book:date xmlns:book="http://purl.org/dc/elements/1.1/" o:event="publication">2018-06-12T12:30:00Z</book:date>
            <meta property="dcterms:modified">2021-11-24T07:00:00Z</meta>
        """.trimIndent()
        chapterDate(metadata) shouldBe Instant.parse("2018-06-12T12:30:00Z").toEpochMilli()
        val withoutEvent = metadata.replace(" o:event=\"publication\"", "")
        chapterDate(withoutEvent) shouldBe Instant.parse("2018-06-12T12:30:00Z").toEpochMilli()
    }

    @Test
    fun `invalid dates keep the file time or fall back to the package modification`() {
        val invalid = listOf(
            "2019-02-29",
            "2022-13",
            "2022-04-05T10:30",
            "2022-04-05T10:30:00+01:00garbage",
            "+999999999-01-01T00:00:00Z",
            "",
        )
        for (value in invalid) {
            chapterDate("<dc:date>$value</dc:date>") shouldBe FILE_TIME
        }
        chapterDate(
            """
            <dc:date>2019-02-29</dc:date>
            <foreign:meta xmlns:foreign="urn:other" property="dcterms:modified">2012-01-01T00:00:00Z</foreign:meta>
            <meta property="dcterms:modified" refines="#resource">2010-01-01T00:00:00Z</meta>
            <meta property="dcterms:modified">2020-12-31T21:00:00Z</meta>
            """.trimIndent(),
        ) shouldBe Instant.parse("2020-12-31T21:00:00Z").toEpochMilli()
        chapterDate("") shouldBe FILE_TIME
        chapterDate("<foreign:date xmlns:foreign=\"urn:other\">2016</foreign:date>") shouldBe FILE_TIME
        chapterDate("<dc:date>2020-01-01T00:00:00Z</dc:date>", declareDc = false) shouldBe
            Instant.parse("2020-01-01T00:00:00Z").toEpochMilli()
    }

    @Test
    fun `descriptive fields use the Dublin Core namespace in book metadata`() {
        val opf = """
            <p:package xmlns:p="http://www.idpf.org/2007/opf" xmlns:dc="urn:notes"
              xmlns:book="http://purl.org/dc/elements/1.1/">
              <dc:metadata><book:title>Unrelated</book:title></dc:metadata>
              <p:metadata>
                <dc:title>Other title</dc:title><book:title>Chapter one</book:title>
                <book:creator>Book author</book:creator><book:publisher>Book publisher</book:publisher>
                <book:description>Book description</book:description><book:date>2016-02-29</book:date>
              </p:metadata>
            </p:package>
        """.trimIndent()
        val (manga, chapter) = readMetadata(opf)
        chapter.name shouldBe "Chapter one"
        chapter.scanlator shouldBe "Book publisher"
        manga.author shouldBe "Book author"
        manga.description shouldBe "Book description"
        val expectedDay = LocalDate.of(2016, 2, 29).atStartOfDay(ZoneId.systemDefault())
        chapter.date_upload shouldBe expectedDay.toInstant().toEpochMilli()
    }

    @Test
    fun `unqualified legacy metadata retains its grouped title and creator credit`() {
        val opf = """
            <PACKAGE><METADATA><dc-metadata>
              <DC:TITLE>Legacy chapter</DC:TITLE><dc:creator>Legacy author</dc:creator>
            </dc-metadata></METADATA></PACKAGE>
        """.trimIndent()
        val (manga, chapter) = readMetadata(opf)
        chapter.name shouldBe "Legacy chapter"
        manga.author shouldBe "Legacy author"
        chapter.scanlator shouldBe "Legacy author"
        chapter.date_upload shouldBe FILE_TIME
    }

    @Test
    fun `dc-metadata dates lowercase t space offset dates unbound opf event and existing manga author are honored`() {
        val opf = """
            <PACKAGE><METADATA><dc-metadata>
              <dc:title>Grouped Date Chapter</dc:title>
              <dc:creator>Chapter Creator</dc:creator>
              <dc:description>Chapter Description</dc:description>
              <dc:date opf:event="creation">2020-01-01 00:00:00Z</dc:date>
              <dc:date opf:event="publication">2024-05-01t12:30:00z</dc:date>
            </dc-metadata></METADATA></PACKAGE>
        """.trimIndent()
        val archive = mockk<ArchiveReader>(relaxed = true)
        every { archive.getInputStream(any()) } answers {
            if (firstArg<String>() == "OEBPS/content.opf") opf.byteInputStream() else null
        }
        val chapter = SChapter.create().apply { date_upload = FILE_TIME }
        val manga = SManga.create().apply {
            author = "Series ComicInfo Author"
            description = "Series ComicInfo Description"
        }
        EpubReader(archive).use { it.fillMetadata(manga, chapter) }
        chapter.name shouldBe "Grouped Date Chapter"
        chapter.date_upload shouldBe Instant.parse("2024-05-01T12:30:00Z").toEpochMilli()
        manga.author shouldBe "Series ComicInfo Author"
        manga.description shouldBe "Series ComicInfo Description"
    }

    private fun chapterDate(metadata: String, declareDc: Boolean = true): Long {
        val dc = if (declareDc) "xmlns:dc=\"http://purl.org/dc/elements/1.1/\"" else ""
        val opf = """
            <package xmlns="http://www.idpf.org/2007/opf" xmlns:o="http://www.idpf.org/2007/opf">
              <metadata $dc>$metadata</metadata>
            </package>
        """.trimIndent()
        return readMetadata(opf).second.date_upload
    }

    private fun readMetadata(opf: String): Pair<SManga, SChapter> {
        val archive = mockk<ArchiveReader>(relaxed = true)
        every { archive.getInputStream(any()) } answers {
            if (firstArg<String>() == "OEBPS/content.opf") opf.byteInputStream() else null
        }
        val chapter = SChapter.create().apply { date_upload = FILE_TIME }
        val manga = SManga.create()
        EpubReader(archive).use { it.fillMetadata(manga, chapter) }
        return manga to chapter
    }

    private companion object {
        const val FILE_TIME = 1_620_000_000_000L
    }
}
