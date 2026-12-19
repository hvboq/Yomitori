package mihon.source.aidoku

import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField
import java.util.Locale
import java.util.TimeZone

internal object AidokuDateParser {
    private const val INVALID_STRING_ERROR = -4.0
    private const val INVALID_DATE_ERROR = -5.0

    fun currentDateEpochSeconds(): Double {
        return Instant.now().epochSecond.toDouble()
    }

    fun utcOffsetSeconds(): Long {
        val offset = ZonedDateTime.now(ZoneId.systemDefault()).offset.totalSeconds.toLong()
        // Matches AidokuRunner Std.swift: -Int64(TimeZone.current.secondsFromGMT())
        return -offset
    }

    /**
     * Parses a date string using a Swift/UTS-35 format pattern, optional locale, and timezone.
     * Matches aidoku-rs `std::parse_date`: returns Unix seconds on success or `-4.0`/`-5.0` on error.
     */
    fun parseDate(
        dateStr: String,
        formatStr: String,
        localeStr: String?,
        timezoneStr: String?,
    ): Double {
        val trimmedDate = dateStr.trim()
        if (trimmedDate.isEmpty() || formatStr.isEmpty()) return INVALID_STRING_ERROR

        val zone = resolveZone(timezoneStr) ?: ZoneOffset.UTC
        val locale = resolveLocale(localeStr)

        // Try java.time first for ISO/UTS-35 precision, then fallback to SimpleDateFormat
        // because Swift DateFormatter supports localized ordinals and lenient patterns.
        parseWithJavaTime(trimmedDate, formatStr, locale, zone)?.let { return it.toDouble() }
        parseWithSimpleDateFormat(trimmedDate, formatStr, locale, zone)?.let { return it.toDouble() }
        if ('T' in trimmedDate) {
            parseIso8601Fallback(trimmedDate)?.let { return it.toDouble() }
        }
        return INVALID_DATE_ERROR
    }

    private fun parseIso8601Fallback(dateStr: String): Long? {
        runCatching { Instant.parse(dateStr).epochSecond }.getOrNull()?.let { return it }
        runCatching { OffsetDateTime.parse(dateStr).toEpochSecond() }.getOrNull()?.let { return it }
        return null
    }

    private fun resolveZone(timezoneStr: String?): ZoneId? {
        val tz = timezoneStr?.trim().orEmpty()
        if (tz.isEmpty() || tz.equals("UTC", ignoreCase = true) || tz.equals("GMT", ignoreCase = true)) {
            return ZoneOffset.UTC
        }
        if (tz.equals("current", ignoreCase = true) || tz.equals("local", ignoreCase = true)) {
            return ZoneId.systemDefault()
        }
        return runCatching { ZoneId.of(tz) }.getOrNull()
    }

    private fun resolveLocale(localeStr: String?): Locale {
        val raw = localeStr?.trim().orEmpty()
        if (raw.isEmpty()) return Locale.US
        val tag = raw.replace('_', '-')
        val loc = Locale.forLanguageTag(tag)
        return if (loc.language.isNullOrEmpty()) Locale.US else loc
    }

    private fun parseWithJavaTime(
        dateStr: String,
        pattern: String,
        locale: Locale,
        zone: ZoneId,
    ): Long? {
        val normalizedPattern = normalizeSwiftPattern(pattern)
        val formatters = listOfNotNull(
            runCatching {
                DateTimeFormatterBuilder()
                    .parseCaseInsensitive()
                    .appendPattern(normalizedPattern)
                    .parseDefaulting(ChronoField.HOUR_OF_DAY, 0)
                    .parseDefaulting(ChronoField.MINUTE_OF_HOUR, 0)
                    .parseDefaulting(ChronoField.SECOND_OF_MINUTE, 0)
                    .toFormatter(locale)
            }.getOrNull(),
        )
        for (formatter in formatters) {
            val parsed =
                runCatching {
                    formatter.parseBest(
                        dateStr,
                        ZonedDateTime::from,
                        OffsetDateTime::from,
                        LocalDateTime::from,
                        LocalDate::from,
                    )
                }.getOrNull()
                    ?: continue
            return when (parsed) {
                is ZonedDateTime -> parsed.toEpochSecond()
                is OffsetDateTime -> parsed.toEpochSecond()
                is LocalDateTime -> parsed.atZone(zone).toEpochSecond()
                is LocalDate -> parsed.atStartOfDay(zone).toEpochSecond()
                else -> null
            }
        }
        return null
    }

    private fun parseWithSimpleDateFormat(
        dateStr: String,
        pattern: String,
        locale: Locale,
        zone: ZoneId,
    ): Long? {
        val normalizedPattern = normalizeSwiftPattern(pattern)
        return runCatching {
            val sdf = SimpleDateFormat(normalizedPattern, locale).apply {
                isLenient = true
                timeZone = TimeZone.getTimeZone(zone)
            }
            val pos = ParsePosition(0)
            val date = sdf.parse(dateStr, pos) ?: return null
            if (pos.index == 0) return null
            date.time / 1000L
        }.getOrNull()
    }

    private fun normalizeSwiftPattern(pattern: String): String {
        // Swift uses ISO 8601 `yyyy-MM-dd'T'HH:mm:ssZ` or `xxxxx`; SimpleDateFormat/DateTimeFormatter
        // handles quoted literals cleanly, but `A` (millisecond of day) / `yyyy` quirks rarely conflict.
        return pattern
    }
}
