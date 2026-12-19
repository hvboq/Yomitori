package mihon.source.aidoku

import io.kotest.matchers.doubles.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class AidokuDateParserTest {

    @Test
    fun `parses ISO-8601 UTC and quoted Z formats accurately`() {
        AidokuDateParser.parseDate(
            dateStr = "2025-07-01T13:00:00Z",
            formatStr = "yyyy-MM-dd'T'HH:mm:ss'Z'",
            localeStr = null,
            timezoneStr = "UTC",
        ) shouldBe 1751374800.0

        AidokuDateParser.parseDate(
            dateStr = "2025-07-01T22:00:00+09:00",
            formatStr = "yyyy-MM-dd'T'HH:mm:ssZ",
            localeStr = null,
            timezoneStr = null,
        ) shouldBe 1751374800.0
    }

    @Test
    fun `parses localized date patterns and handles errors with documented sentinel codes`() {
        AidokuDateParser.parseDate(
            dateStr = "07-01-2025 13:00",
            formatStr = "MM-dd-yyyy HH:mm",
            localeStr = "en_US",
            timezoneStr = "UTC",
        ) shouldBe 1751374800.0

        AidokuDateParser.parseDate(
            dateStr = "Jul 1, 2025",
            formatStr = "MMM d, yyyy",
            localeStr = "en_US",
            timezoneStr = "UTC",
        ) shouldBe 1751328000.0

        AidokuDateParser.parseDate("", "yyyy-MM-dd", null, null) shouldBe -4.0
        AidokuDateParser.parseDate("not-a-date", "yyyy-MM-dd", null, null) shouldBe -5.0
        AidokuDateParser.currentDateEpochSeconds() shouldBeGreaterThan 1700000000.0
        AidokuDateParser.utcOffsetSeconds() shouldBe
            -ZonedDateTime.now(ZoneId.systemDefault()).offset.totalSeconds.toLong()
    }
}
