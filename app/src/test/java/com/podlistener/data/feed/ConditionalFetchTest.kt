package com.podlistener.data.feed

import com.podlistener.ui.common.Timestamps
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.kxml2.io.KXmlParser

class ConditionalFetchTest {
    private val server = MockWebServer()
    private val fetcher = OkHttpFeedFetcher(OkHttpClient(), FeedParser { KXmlParser() })
    private val rss = """<rss version="2.0"><channel><title>Cached Cast</title>
        <item><title>A</title><enclosure url="https://x.example/a.mp3"/></item></channel></rss>"""

    @Before fun start() = server.start()
    @After fun stop() = server.shutdown()

    @Test
    fun storesValidatorsAndSendsThemBack() = runBlocking {
        server.enqueue(
            MockResponse().setBody(rss).setHeader("ETag", "\"v1\"").setHeader("Last-Modified", "Tue, 17 Nov 2026 10:00:00 GMT"),
        )
        val url = server.url("/feed.xml").toString()
        val first = fetcher.fetchIfChanged(url, null, null)!!
        assertEquals("Cached Cast", first.feed.title)
        assertEquals("\"v1\"", first.etag)
        assertEquals("Tue, 17 Nov 2026 10:00:00 GMT", first.lastModified)
        assertNull(server.takeRequest().getHeader("If-None-Match"))

        server.enqueue(MockResponse().setResponseCode(304))
        assertNull(fetcher.fetchIfChanged(url, first.etag, first.lastModified))
        val second = server.takeRequest()
        assertEquals("\"v1\"", second.getHeader("If-None-Match"))
        assertEquals("Tue, 17 Nov 2026 10:00:00 GMT", second.getHeader("If-Modified-Since"))
    }

    @Test
    fun serversWithoutValidatorsStillWork() = runBlocking {
        server.enqueue(MockResponse().setBody(rss))
        val fetched = fetcher.fetchIfChanged(server.url("/feed.xml").toString(), null, null)!!
        assertNull(fetched.etag)
        assertEquals(1, fetched.feed.episodes.size)
    }

    @Test
    fun findsTimestampsInShowNotes() {
        val text = "00:00 Intro · 5:30 Topic one · 1:02:03 Outro · 99:99 bad · 12:345 bad · at 10:00"
        val found = Timestamps.find(text, durationMs = 2 * 60 * 60 * 1000L)
        assertEquals(listOf(0L, 330_000L, 3_723_000L, 600_000L), found.map { it.positionMs })
        assertEquals("5:30", text.substring(found[1].range))
        // Beyond the episode's end: not a link.
        assertEquals(listOf(0L, 330_000L), Timestamps.find("0:00 and 5:30 and 59:00", durationMs = 10 * 60_000L).map { it.positionMs })
    }
}
