package com.podlistener.data.feed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.OffsetDateTime

class FeedDatesTest {

    private fun millis(iso: String) = OffsetDateTime.parse(iso).toInstant().toEpochMilli()

    @Test
    fun rfc822Variants() {
        val expected = millis("2024-11-05T10:00:00Z")
        assertEquals(expected, FeedDates.parse("Tue, 05 Nov 2024 10:00:00 +0000"))
        assertEquals(expected, FeedDates.parse("Tue, 05 Nov 2024 10:00:00 GMT"))
        assertEquals(expected, FeedDates.parse("Tue, 5 Nov 2024 10:00:00 UTC"))
        assertEquals(expected, FeedDates.parse("05 Nov 2024 10:00:00 +0000")) // no weekday
        assertEquals(expected, FeedDates.parse("Tue, 05 Nov 2024 10:00 +0000")) // no seconds
        assertEquals(expected, FeedDates.parse("Tue,  05 Nov 2024  10:00:00 +00:00")) // odd spacing, colon offset
        assertEquals(expected, FeedDates.parse("Tue, 05 Nov 2024 05:00:00 EST"))
        assertEquals(expected, FeedDates.parse("tue, 05 nov 2024 02:00:00 PST")) // lower case
        assertEquals(expected, FeedDates.parse("Sun, 05 Nov 2024 10:00:00 +0000")) // wrong weekday is ignored
        assertEquals(expected, FeedDates.parse("Tue, 05 Nov 2024 10:00:00")) // no zone → UTC
        assertEquals(millis("2024-11-05T10:00:00+02:00"), FeedDates.parse("Tue, 05 Nov 2024 10:00:00 +0200"))
    }

    @Test
    fun isoVariants() {
        assertEquals(millis("2024-01-02T03:04:05Z"), FeedDates.parse("2024-01-02T03:04:05Z"))
        assertEquals(millis("2024-01-02T03:04:05+01:00"), FeedDates.parse("2024-01-02T03:04:05+01:00"))
        assertEquals(millis("2024-01-02T03:04:05.123Z"), FeedDates.parse("2024-01-02T03:04:05.123Z"))
        assertEquals(millis("2024-01-02T03:04:05Z"), FeedDates.parse("2024-01-02T03:04:05"))
        assertEquals(millis("2024-01-02T00:00:00Z"), FeedDates.parse("2024-01-02"))
    }

    @Test
    fun garbageIsNull() {
        assertNull(FeedDates.parse(null))
        assertNull(FeedDates.parse(""))
        assertNull(FeedDates.parse("   "))
        assertNull(FeedDates.parse("yesterday"))
    }

    @Test
    fun durations() {
        assertEquals(3_723_000L, FeedDurations.parseMillis("1:02:03"))
        assertEquals(3_723_000L, FeedDurations.parseMillis("62:03"))
        assertEquals(3_723_000L, FeedDurations.parseMillis("3723"))
        assertEquals(3_723_500L, FeedDurations.parseMillis("3723.5"))
        assertEquals(0L, FeedDurations.parseMillis(""))
        assertEquals(0L, FeedDurations.parseMillis(null))
        assertEquals(0L, FeedDurations.parseMillis("about an hour"))
        assertEquals(0L, FeedDurations.parseMillis("1:2:3:4"))
    }
}
