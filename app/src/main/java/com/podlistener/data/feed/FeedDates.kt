package com.podlistener.data.feed

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.util.Locale

/** Lenient parsing of the date formats found in podcast feeds (RFC 822 and ISO 8601 variants). */
object FeedDates {

    private val zoneNames = mapOf(
        "UT" to "+0000", "UTC" to "+0000", "Z" to "+0000",
        "EST" to "-0500", "EDT" to "-0400",
        "CST" to "-0600", "CDT" to "-0500",
        "MST" to "-0700", "MDT" to "-0600",
        "PST" to "-0800", "PDT" to "-0700",
        "BST" to "+0100", "CET" to "+0100", "CEST" to "+0200",
    )

    /** "2 Oct 2002 13:00[:00] [+0000|GMT]" once the day name has been stripped. */
    private val rfc822 = DateTimeFormatterBuilder()
        .parseCaseInsensitive()
        .appendPattern("d MMM yyyy H:mm[:ss]")
        .optionalStart().appendLiteral(' ').appendOffset("+HHMM", "GMT").optionalEnd()
        .parseDefaulting(java.time.temporal.ChronoField.OFFSET_SECONDS, 0)
        .toFormatter(Locale.ENGLISH)

    fun parse(raw: String?): Long? {
        val s = raw?.trim()?.replace(Regex("\\s+"), " ")?.takeIf { it.isNotEmpty() } ?: return null
        return parseRfc822(s) ?: parseIso(s)
    }

    private fun parseRfc822(input: String): Long? {
        // Drop the weekday: feeds often get it wrong, which strict parsers reject.
        var s = input.substringAfter(", ", input)
        val parts = s.split(' ').toMutableList()
        val last = parts.last()
        zoneNames[last.uppercase(Locale.ROOT)]?.let { parts[parts.lastIndex] = it }
        // "+00:00" → "+0000"
        if (Regex("[+-]\\d{2}:\\d{2}").matches(parts.last())) parts[parts.lastIndex] = parts.last().replace(":", "")
        s = parts.joinToString(" ")
        return try {
            OffsetDateTime.parse(s, rfc822).toInstant().toEpochMilli()
        } catch (e: DateTimeParseException) {
            null
        }
    }

    private fun parseIso(s: String): Long? {
        val attempts: List<(String) -> Long> = listOf(
            { OffsetDateTime.parse(it).toInstant().toEpochMilli() },
            { Instant.parse(it).toEpochMilli() },
            { ZonedDateTime.parse(it, DateTimeFormatter.ISO_ZONED_DATE_TIME).toInstant().toEpochMilli() },
            { LocalDateTime.parse(it).toInstant(ZoneOffset.UTC).toEpochMilli() },
            { LocalDate.parse(it).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli() },
        )
        for (attempt in attempts) {
            try {
                return attempt(s)
            } catch (e: DateTimeParseException) {
                // try the next format
            }
        }
        return null
    }
}

object FeedDurations {
    /** Parses itunes:duration ("1:02:03", "62:03", "3723", "3723.5") to milliseconds; 0 if unknown. */
    fun parseMillis(raw: String?): Long {
        val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return 0
        val parts = s.split(':')
        if (parts.size > 3) return 0
        var seconds = 0.0
        for (part in parts) {
            val value = part.trim().toDoubleOrNull() ?: return 0
            if (value < 0) return 0
            seconds = seconds * 60 + value
        }
        return (seconds * 1000).toLong()
    }
}
