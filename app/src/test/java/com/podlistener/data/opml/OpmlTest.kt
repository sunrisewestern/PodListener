package com.podlistener.data.opml

import com.podlistener.data.TagRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.kxml2.io.KXmlParser
import java.io.StringWriter
import java.time.Instant

class OpmlTest {

    private val opml = Opml { KXmlParser() }

    private fun parse(xml: String) = opml.parse(xml.trimIndent().byteInputStream())

    @Test
    fun `parses flat and nested outlines, folders become tags`() {
        val feeds = parse(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <opml version="1.0">
              <head><title>Export</title></head>
              <body>
                <outline text="Loose" type="rss" xmlUrl="https://a.example/feed" />
                <outline text="Tech">
                  <outline text="Kotlin Cast" title="Kotlin Cast" type="rss" xmlUrl="https://k.example/rss" htmlUrl="https://k.example" />
                  <outline text="Deep">
                    <outline text="Nested" type="rss" xmlurl="https://n.example/rss" />
                  </outline>
                </outline>
                <outline text="Not a feed" />
              </body>
            </opml>
            """,
        )
        assertEquals(
            listOf(
                OpmlFeed("https://a.example/feed", "Loose", emptyList()),
                OpmlFeed("https://k.example/rss", "Kotlin Cast", listOf("Tech")),
                OpmlFeed("https://n.example/rss", "Nested", listOf("Tech", "Deep")), // lower-case xmlurl accepted
            ),
            feeds,
        )
    }

    @Test
    fun `category attribute and duplicates merge tags`() {
        val feeds = parse(
            """
            <opml version="2.0"><body>
              <outline text="X" xmlUrl="https://x.example/rss" category="/News,/Daily" />
              <outline text="Music"><outline text="X again" xmlUrl="https://x.example/rss" /></outline>
            </body></opml>
            """,
        )
        assertEquals(1, feeds.size)
        assertEquals("X", feeds.single().title)
        assertEquals(listOf("News", "Daily", "Music"), feeds.single().tags)
    }

    @Test
    fun `rejects files that are not OPML`() {
        assertThrows(OpmlException::class.java) { parse("<rss><channel/></rss>") }
        assertThrows(OpmlException::class.java) { parse("<opml><body><outline") }
    }

    @Test
    fun `writes escaped OPML that reads back the same`() {
        val out = StringWriter()
        Opml.write(
            listOf(
                Opml.Companion.ExportFeed("https://a.example/feed?x=1&y=2", "Tom & Jerry's \"Show\"", "https://a.example", listOf("Kids", "Fun")),
                Opml.Companion.ExportFeed("https://b.example/rss", "<B>", null, emptyList()),
            ),
            out,
            now = Instant.parse("2026-11-17T10:00:00Z"),
        )
        val xml = out.toString()
        assertTrue(xml, xml.contains("xmlUrl=\"https://a.example/feed?x=1&amp;y=2\""))
        assertTrue(xml, xml.contains("text=\"Tom &amp; Jerry&apos;s &quot;Show&quot;\""))
        assertTrue(xml, xml.contains("category=\"/Kids,/Fun\""))
        assertTrue(xml, xml.contains("<dateCreated>Tue, 17 Nov 2026 10:00:00 GMT</dateCreated>"))

        val back = opml.parse(xml.byteInputStream())
        assertEquals(
            listOf(
                OpmlFeed("https://a.example/feed?x=1&y=2", "Tom & Jerry's \"Show\"", listOf("Kids", "Fun")),
                OpmlFeed("https://b.example/rss", "<B>", emptyList()),
            ),
            back,
        )
    }

    @Test
    fun `tag names are trimmed and deduplicated ignoring case`() {
        assertEquals(listOf("News", "Tech talk"), TagRepository.normalize(listOf(" News ", "news", "", "Tech   talk")))
    }
}
