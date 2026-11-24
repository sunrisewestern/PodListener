package com.podlistener.data.feed

import com.podlistener.ui.common.Timestamps
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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
    fun droppedConnectionIsRetriedThenReportedAsNetworkError() = runBlocking {
        // No OkHttp-level silent retry, so every drop reaches the fetcher.
        val client = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
        val quick = OkHttpFeedFetcher(client, FeedParser { KXmlParser() }, retryDelaysMs = listOf(0, 0))
        // IPv4 explicitly: without OkHttp's fallback, "localhost" may try ::1, where the server isn't listening.
        val url = server.url("/feed.xml").newBuilder().host("127.0.0.1").build().toString()
        fun dropped() = MockResponse().setBody(rss).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
        // Drops mid-body (the "Software caused connection abort" case) twice, then succeeds.
        server.enqueue(dropped())
        server.enqueue(dropped())
        server.enqueue(MockResponse().setBody(rss))
        assertEquals("Cached Cast", quick.fetchIfChanged(url, null, null)!!.feed.title)
        assertEquals(3, server.requestCount)

        repeat(3) { server.enqueue(dropped()) }
        assertThrows(TransientFeedFetchException::class.java) { runBlocking { quick.fetchIfChanged(url, null, null) } }
        assertEquals(6, server.requestCount)
    }

    @Test
    fun httpErrorsAreNotRetried() = runBlocking {
        val quick = OkHttpFeedFetcher(OkHttpClient(), FeedParser { KXmlParser() }, retryDelaysMs = listOf(0, 0))
        server.enqueue(MockResponse().setResponseCode(404))
        assertThrows(FeedFetchException::class.java) { runBlocking { quick.fetchIfChanged(server.url("/f.xml").toString(), null, null) } }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun serversWithoutValidatorsStillWork() = runBlocking {
        server.enqueue(MockResponse().setBody(rss))
        val fetched = fetcher.fetchIfChanged(server.url("/feed.xml").toString(), null, null)!!
        assertNull(fetched.etag)
        assertEquals(1, fetched.feed.episodes.size)
    }

    @Test
    fun sendsAcceptHeaderAndAutoDiscoversFeedFromHtml5Page() = runBlocking {
        val html = """
            <!doctype html>
            <html><head>
              <link rel="alternate" type="application/atom+xml" href="/atom.xml">
              <link rel="alternate" type="application/rss+xml" href="/feed.xml?fmt=rss&amp;v=1">
            </head><body>Website</body></html>
        """.trimIndent()
        server.enqueue(MockResponse().setBody(html).setHeader("Content-Type", "text/html; charset=utf-8"))
        server.enqueue(MockResponse().setBody(rss).setHeader("Content-Type", "application/rss+xml; charset=utf-8"))

        val pageUrl = server.url("/").toString()
        val fetched = fetcher.fetchIfChanged(pageUrl, null, null)!!
        assertEquals("Cached Cast", fetched.feed.title)
        val expectedFeedUrl = server.url("/feed.xml?fmt=rss&v=1").toString()
        assertEquals(expectedFeedUrl, fetched.resolvedUrl)

        val firstReq = server.takeRequest()
        assertTrue(firstReq.getHeader("Accept")!!.contains("application/rss+xml"))
        val secondReq = server.takeRequest()
        assertEquals("/feed.xml?fmt=rss&v=1", secondReq.path)
    }

    @Test
    fun rejectsHtml5PageWithoutFeedLinkCleanly() {
        server.enqueue(
            MockResponse()
                .setBody("<!doctype html><html><body>Just a webpage</body></html>")
                .setHeader("Content-Type", "text/html; charset=utf-8"),
        )
        val ex = assertThrows(FeedParseException::class.java) {
            runBlocking { fetcher.fetchIfChanged(server.url("/page").toString(), null, null) }
        }
        assertTrue(ex.message!!.contains("Not a podcast feed"))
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

    @Test
    fun redirectToAccessDeniedPageReportsABlock() = runBlocking {
        // feed.xyzfm.space answers a blocked request with 302 → a 200 HTML "403" notice.
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/blocked.html"))
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/html")
                .setBody("<!doctype html><html lang=\"zh-CN\"><head><title>403 · 无法访问</title></head><body>你的请求未被允许。</body></html>"),
        )
        val e = assertThrows(FeedFetchException::class.java) {
            runBlocking { fetcher.fetchIfChanged(server.url("/cv4bkgpuglwp").toString(), null, null) }
        }
        assertEquals("The server blocked access to this feed (it showed a “403 · 无法访问” page)", e.message)
    }

    @Test
    fun blockCheckIgnoresShowTitlesThatMerelyContainCodesOrWords() {
        for (title in listOf(
            "The 401(k) Show", "Fortune 500 Stories", "Episode 403: Mailbag", "Route 502", "Blocked Party",
            "Just a Moment | A podcast", "Unauthorized Biography", "My Podcast Website",
        )) {
            assertNull(title, FeedHtmlDiscovery.blockedPageTitle("<html><head><title>$title</title></head></html>"))
        }
        for (title in listOf("403 · 无法访问", "403 Forbidden", "HTTP 429", "Just a moment...", "Access denied | example.com", "Forbidden")) {
            assertEquals(title, FeedHtmlDiscovery.blockedPageTitle("<html><head><title>$title</title></head></html>"))
        }
        assertEquals("403 · 无法访问", FeedHtmlDiscovery.blockedPageTitle("<title>403&nbsp;&#183; 无法访问</title>"))
        assertEquals(80, FeedHtmlDiscovery.blockedPageTitle("<title>403 Forbidden ${"x".repeat(200)}</title>")!!.length)
    }

    @Test
    fun blockPageWinsOverItsSiteFeedLink() = runBlocking {
        // Re-pointing the subscription to the site's blog feed would silently swap the podcast.
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/html").setBody(
                "<!doctype html><html><head><title>Access denied</title>" +
                    "<link rel=\"alternate\" type=\"application/rss+xml\" href=\"/comments.xml\"></head></html>",
            ),
        )
        assertThrows(FeedFetchException::class.java) {
            runBlocking { fetcher.fetchIfChanged(server.url("/feed").toString(), null, null) }
        }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun ordinaryWebPageIsStillNotAFeed() = runBlocking {
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/html")
                .setBody("<!doctype html><html><head><title>My Podcast Website</title></head></html>"),
        )
        val e = assertThrows(FeedParseException::class.java) {
            runBlocking { fetcher.fetchIfChanged(server.url("/").toString(), null, null) }
        }
        assertEquals("Not a podcast feed (the URL returned an HTML web page)", e.message)
    }

    @Test
    fun feedLinkWinsOnAShowPageWithACodeInItsTitle() = runBlocking {
        server.enqueue(
            MockResponse().setHeader("Content-Type", "text/html").setBody(
                "<!doctype html><html><head><title>Episode 403: Mailbag</title>" +
                    "<link rel=\"alternate\" type=\"application/rss+xml\" href=\"/feed.xml\"></head></html>",
            ),
        )
        server.enqueue(MockResponse().setBody(rss))
        val fetched = fetcher.fetchIfChanged(server.url("/ep404").toString(), null, null)!!
        assertEquals("Cached Cast", fetched.feed.title)
    }
}
