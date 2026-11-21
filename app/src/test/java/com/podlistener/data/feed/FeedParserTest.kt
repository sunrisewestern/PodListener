package com.podlistener.data.feed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.kxml2.io.KXmlParser
import java.time.OffsetDateTime

class FeedParserTest {

    private val parser = FeedParser { KXmlParser() }

    private fun parse(xml: String, baseUrl: String? = null) =
        parser.parse(xml.byteInputStream(), "UTF-8", baseUrl)

    private fun millis(iso: String) = OffsetDateTime.parse(iso).toInstant().toEpochMilli()

    @Test
    fun `parses an RSS 2_0 podcast with iTunes tags`() {
        val feed = parse(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"
                 xmlns:content="http://purl.org/rss/1.0/modules/content/"
                 xmlns:atom="http://www.w3.org/2005/Atom">
              <channel>
                <title>Test Cast</title>
                <link>https://example.com</link>
                <atom:link rel="self" href="https://example.com/feed.xml" />
                <description><![CDATA[A <b>show</b> about tests]]></description>
                <itunes:author>Jane Doe</itunes:author>
                <itunes:image href="https://example.com/cover.jpg" />
                <image><url>https://example.com/small.jpg</url></image>
                <item>
                  <title>Episode 2</title>
                  <guid isPermaLink="false">ep-2</guid>
                  <pubDate>Tue, 05 Nov 2024 10:00:00 +0000</pubDate>
                  <description>Short</description>
                  <content:encoded><![CDATA[<p>Long notes</p>]]></content:encoded>
                  <enclosure url="https://example.com/ep2.mp3" length="12345" type="audio/mpeg" />
                  <itunes:duration>1:02:03</itunes:duration>
                  <itunes:image href="https://example.com/ep2.jpg" />
                </item>
                <item>
                  <title>Episode 1</title>
                  <guid>ep-1</guid>
                  <pubDate>Mon, 04 Nov 2024 10:00:00 GMT</pubDate>
                  <enclosure url="https://example.com/ep1.mp3" type="audio/mpeg" />
                  <itunes:duration>3600</itunes:duration>
                </item>
              </channel>
            </rss>
            """.trimIndent(),
        )

        assertEquals("Test Cast", feed.title)
        assertEquals("Jane Doe", feed.author)
        assertEquals("A <b>show</b> about tests", feed.description)
        assertEquals("https://example.com/cover.jpg", feed.imageUrl) // itunes:image wins over <image>
        assertEquals("https://example.com", feed.link)
        assertEquals(2, feed.episodes.size)

        val ep2 = feed.episodes[0]
        assertEquals("ep-2", ep2.guid)
        assertEquals("Episode 2", ep2.title)
        assertEquals("<p>Long notes</p>", ep2.description) // content:encoded preferred
        assertEquals(millis("2024-11-05T10:00:00Z"), ep2.pubDate)
        assertEquals(3723_000L, ep2.durationMs)
        assertEquals("https://example.com/ep2.mp3", ep2.mediaUrl)
        assertEquals("audio/mpeg", ep2.mediaType)
        assertEquals(12345L, ep2.mediaSize)
        assertEquals("https://example.com/ep2.jpg", ep2.imageUrl)

        val ep1 = feed.episodes[1]
        assertEquals(3_600_000L, ep1.durationMs)
        assertEquals(0L, ep1.mediaSize)
        assertNull(ep1.description)
    }

    @Test
    fun `skips items without media and falls back to media url as guid`() {
        val feed = parse(
            """
            <rss version="2.0"><channel><title>T</title>
              <item><title>Blog post</title><guid>post</guid></item>
              <item><title>No guid</title><enclosure url="https://x.org/a.mp3" type="audio/mpeg"/></item>
            </channel></rss>
            """.trimIndent(),
        )
        assertEquals(1, feed.episodes.size)
        assertEquals("https://x.org/a.mp3", feed.episodes[0].guid)
    }

    @Test
    fun `drops duplicate guids keeping the first`() {
        val feed = parse(
            """
            <rss version="2.0"><channel><title>T</title>
              <item><title>First</title><guid>same</guid><enclosure url="https://x.org/1.mp3"/></item>
              <item><title>Second</title><guid>same</guid><enclosure url="https://x.org/2.mp3"/></item>
            </channel></rss>
            """.trimIndent(),
        )
        assertEquals(listOf("First"), feed.episodes.map { it.title })
    }

    @Test
    fun `prefers an audio enclosure and falls back to media content`() {
        val feed = parse(
            """
            <rss version="2.0" xmlns:media="http://search.yahoo.com/mrss/"><channel><title>T</title>
              <item><title>A</title>
                <enclosure url="https://x.org/a.pdf" type="application/pdf"/>
                <enclosure url="https://x.org/a.m4a" type="audio/mp4"/>
              </item>
              <item><title>B</title>
                <media:content url="https://x.org/b.mp3" type="audio/mpeg" fileSize="99"/>
              </item>
            </channel></rss>
            """.trimIndent(),
        )
        assertEquals("https://x.org/a.m4a", feed.episodes[0].mediaUrl)
        assertEquals("https://x.org/b.mp3", feed.episodes[1].mediaUrl)
        assertEquals(99L, feed.episodes[1].mediaSize)
    }

    @Test
    fun `resolves relative urls against the feed url`() {
        val feed = parse(
            """
            <rss version="2.0"><channel><title>T</title>
              <image><url>/art.png</url></image>
              <item><title>A</title><enclosure url="media/a.mp3" type="audio/mpeg"/></item>
            </channel></rss>
            """.trimIndent(),
            baseUrl = "https://host.example/pod/feed.xml",
        )
        assertEquals("https://host.example/art.png", feed.imageUrl)
        assertEquals("https://host.example/pod/media/a.mp3", feed.episodes[0].mediaUrl)
    }

    @Test
    fun `accepts a capitalised itunes namespace`() {
        val feed = parse(
            """
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/DTDs/Podcast-1.0.dtd"><channel>
              <title>T</title><itunes:author>Caps</itunes:author>
              <item><title>A</title><enclosure url="https://x.org/a.mp3"/><itunes:duration>45:30</itunes:duration></item>
            </channel></rss>
            """.trimIndent(),
        )
        assertEquals("Caps", feed.author)
        assertEquals(2_730_000L, feed.episodes[0].durationMs)
    }

    @Test
    fun `parses an Atom feed with enclosure links`() {
        val feed = parse(
            """
            <?xml version="1.0" encoding="utf-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>Atom Cast</title>
              <subtitle>Subtitle here</subtitle>
              <author><name>Atom Author</name></author>
              <logo>https://example.org/logo.png</logo>
              <link rel="self" href="https://example.org/atom.xml"/>
              <link rel="alternate" href="https://example.org/"/>
              <entry>
                <id>urn:uuid:1</id>
                <title>Atom Ep</title>
                <updated>2024-03-01T12:00:00Z</updated>
                <published>2024-02-29T08:30:00+01:00</published>
                <summary>Entry summary</summary>
                <link rel="alternate" href="https://example.org/ep1"/>
                <link rel="enclosure" href="https://example.org/ep1.ogg" type="audio/ogg" length="500"/>
              </entry>
            </feed>
            """.trimIndent(),
        )
        assertEquals("Atom Cast", feed.title)
        assertEquals("Subtitle here", feed.description)
        assertEquals("Atom Author", feed.author)
        assertEquals("https://example.org/logo.png", feed.imageUrl)
        assertEquals("https://example.org/", feed.link)
        val ep = feed.episodes.single()
        assertEquals("urn:uuid:1", ep.guid)
        assertEquals(millis("2024-02-29T08:30:00+01:00"), ep.pubDate) // published wins over updated
        assertEquals("https://example.org/ep1.ogg", ep.mediaUrl)
        assertEquals(500L, ep.mediaSize)
        assertEquals("https://example.org/ep1", ep.link)
    }

    @Test
    fun `parses an RSS 1_0 RDF feed`() {
        val feed = parse(
            """
            <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#" xmlns="http://purl.org/rss/1.0/"
                     xmlns:dc="http://purl.org/dc/elements/1.1/">
              <channel><title>RDF Cast</title></channel>
              <item><title>R1</title><dc:date>2024-01-02T03:04:05Z</dc:date>
                <enclosure url="https://x.org/r1.mp3" type="audio/mpeg"/></item>
            </rdf:RDF>
            """.trimIndent(),
        )
        assertEquals("RDF Cast", feed.title)
        assertEquals(millis("2024-01-02T03:04:05Z"), feed.episodes.single().pubDate)
    }

    @Test
    fun `rejects html and broken xml`() {
        val html = assertThrows(FeedParseException::class.java) { parse("<html><body>hi</body></html>") }
        assertTrue(html.message!!.contains("Not a podcast feed"))
        val html5 = assertThrows(FeedParseException::class.java) { parse("<!doctype html><html><body>hi</body></html>") }
        assertTrue(html5.message!!.contains("Not a podcast feed"))
        assertThrows(FeedParseException::class.java) { parse("<rss><channel><title>oops") }
        assertThrows(FeedParseException::class.java) { parse("") }
    }

    @Test
    fun `handles utf8 bom and leading blank lines before xml declaration`() {
        val xml = "\n  <?xml version=\"1.0\" encoding=\"UTF-8\"?><rss version=\"2.0\"><channel><title>BOM Cast</title>" +
            "<item><title>Ep</title><enclosure url=\"https://x.org/a.mp3\"/></item></channel></rss>"
        val withBomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + xml.toByteArray(Charsets.UTF_8)
        val feed = parser.parse(withBomBytes.inputStream(), "UTF-8")
        assertEquals("BOM Cast", feed.title)
        assertEquals(1, feed.episodes.size)
    }

    @Test
    fun `fills defaults for missing titles`() {
        val feed = parse("""<rss><channel><item><enclosure url="https://x.org/a.mp3"/></item></channel></rss>""")
        assertEquals("Untitled podcast", feed.title)
        assertEquals("Untitled episode", feed.episodes.single().title)
    }
}
