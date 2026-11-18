package com.podlistener.data

import com.podlistener.data.FeedRepository.Companion.normalizeFeedUrl
import com.podlistener.ui.common.Format
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FeedUrlTest {
    @Test
    fun normalizesUserInput() {
        assertNull(normalizeFeedUrl("  "))
        assertEquals("https://example.com/feed", normalizeFeedUrl(" example.com/feed "))
        assertEquals("http://example.com/feed", normalizeFeedUrl("http://example.com/feed"))
        assertEquals("https://example.com/feed", normalizeFeedUrl("feed://example.com/feed"))
        assertEquals("https://example.com/feed", normalizeFeedUrl("itpc://example.com/feed"))
        assertEquals("https://example.com/feed", normalizeFeedUrl("pcast://example.com/feed"))
        assertEquals("https://example.com/feed", normalizeFeedUrl("feed:https://example.com/feed"))
    }

    @Test
    fun formatsDurations() {
        assertEquals("", Format.duration(0))
        assertEquals("0:59", Format.duration(59_000))
        assertEquals("45:07", Format.duration(2_707_000))
        assertEquals("1:02:03", Format.duration(3_723_000))
    }
}
