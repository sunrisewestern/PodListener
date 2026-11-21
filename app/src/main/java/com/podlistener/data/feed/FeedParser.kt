package com.podlistener.data.feed

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.charset.Charset

/**
 * Parses RSS 2.0 (with iTunes / content / media extensions), RSS 1.0 (RDF) and Atom feeds
 * into a [ParsedFeed]. Entries without a media enclosure are dropped: there is nothing to play.
 *
 * The pull parser is injected so JVM unit tests can use kxml2 while the app uses `Xml.newPullParser()`.
 */
class FeedParser(private val newParser: () -> XmlPullParser) {

    fun parse(input: InputStream, charset: String? = null, baseUrl: String? = null): ParsedFeed {
        try {
            val stream = BufferedInputStream(input, 8192)
            val peek = FeedHtmlDiscovery.peekBytes(stream)
            val skip = FeedHtmlDiscovery.leadingSkipCount(peek, charset)
            val prefixCharset = when {
                charset != null -> runCatching { Charset.forName(charset) }.getOrDefault(Charsets.UTF_8)
                FeedHtmlDiscovery.isUtf16(peek, null) -> Charsets.UTF_16
                else -> Charsets.UTF_8
            }
            val prefix = FeedHtmlDiscovery.decodePrefix(peek, skip, prefixCharset)
            if (FeedHtmlDiscovery.looksLikeHtml(prefix, contentType = null)) {
                throw FeedParseException("Not a podcast feed (the URL returned an HTML web page)")
            }
            if (skip > 0) FeedHtmlDiscovery.skipFully(stream, skip)

            val p = newParser()
            p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            p.setInput(stream, charset)
            var event = p.eventType
            while (event != XmlPullParser.START_TAG && event != XmlPullParser.END_DOCUMENT) event = p.next()
            if (event == XmlPullParser.END_DOCUMENT) throw FeedParseException("The document is empty")
            val builder = FeedBuilder(baseUrl)
            when {
                p.name == "rss" || (p.name == "RDF") -> parseRssRoot(p, builder)
                p.name == "feed" && p.namespace == ATOM -> parseAtomFeed(p, builder)
                else -> throw FeedParseException("Not a podcast feed (root element <${p.name}>)")
            }
            return builder.build()
        } catch (e: XmlPullParserException) {
            throw FeedParseException("The feed is not valid XML: ${e.message}", e)
        } catch (e: IOException) {
            throw FeedParseException("Could not read the feed: ${e.message}", e)
        }
    }

    // ---- RSS ----

    private fun parseRssRoot(p: XmlPullParser, b: FeedBuilder) {
        p.forEachChild {
            when {
                isRss(p) && p.name == "channel" -> parseChannel(p, b)
                // RSS 1.0 puts <item> next to <channel>, not inside it.
                isRss(p) && p.name == "item" -> parseItem(p, b)
            }
        }
    }

    private fun parseChannel(p: XmlPullParser, b: FeedBuilder) {
        p.forEachChild {
            val ns = p.namespace
            when {
                isRss(p) -> when (p.name) {
                    "title" -> b.title = p.readText()
                    "link" -> b.link = p.readText()
                    "description" -> b.description = p.readText()
                    "image" -> p.forEachChild { if (p.name == "url") b.rssImage = p.readText() }
                    "item" -> parseItem(p, b)
                }
                isItunes(ns) -> when (p.name) {
                    "author" -> b.author = p.readText()
                    "summary" -> b.summary = p.readText()
                    "image" -> b.itunesImage = p.getAttributeValue(null, "href")
                }
                ns == ATOM && p.name == "link" && b.link == null &&
                    p.getAttributeValue(null, "rel") == "alternate" -> b.link = p.getAttributeValue(null, "href")
            }
        }
    }

    private fun parseItem(p: XmlPullParser, b: FeedBuilder) {
        val e = EpisodeBuilder()
        p.forEachChild {
            val ns = p.namespace
            when {
                isRss(p) -> when (p.name) {
                    "title" -> e.title = p.readText()
                    "guid" -> e.guid = p.readText()
                    "link" -> e.link = p.readText()
                    "description" -> e.description = p.readText()
                    "pubDate" -> e.date = p.readText()
                    "enclosure" -> e.addEnclosure(
                        url = p.getAttributeValue(null, "url"),
                        type = p.getAttributeValue(null, "type"),
                        length = p.getAttributeValue(null, "length"),
                    )
                }
                ns == CONTENT && p.name == "encoded" -> e.contentEncoded = p.readText()
                ns == DC && p.name == "date" -> if (e.date == null) e.date = p.readText()
                ns == MEDIA && p.name == "content" -> e.addMediaContent(
                    url = p.getAttributeValue(null, "url"),
                    type = p.getAttributeValue(null, "type"),
                    length = p.getAttributeValue(null, "fileSize"),
                )
                isItunes(ns) -> when (p.name) {
                    "duration" -> e.duration = p.readText()
                    "summary" -> e.summary = p.readText()
                    "image" -> e.image = p.getAttributeValue(null, "href")
                }
            }
        }
        b.add(e)
    }

    // ---- Atom ----

    private fun parseAtomFeed(p: XmlPullParser, b: FeedBuilder) {
        p.forEachChild {
            val ns = p.namespace
            when {
                ns == ATOM -> when (p.name) {
                    "title" -> b.title = p.readText()
                    "subtitle" -> b.description = p.readText()
                    "author" -> p.forEachChild { if (p.name == "name" && b.author == null) b.author = p.readText() }
                    "logo" -> b.rssImage = p.readText()
                    "icon" -> if (b.rssImage == null) b.rssImage = p.readText()
                    "link" -> {
                        val rel = p.getAttributeValue(null, "rel")
                        if (rel == null || rel == "alternate") b.link = p.getAttributeValue(null, "href")
                    }
                    "entry" -> parseAtomEntry(p, b)
                }
                isItunes(ns) -> when (p.name) {
                    "author" -> b.author = p.readText()
                    "image" -> b.itunesImage = p.getAttributeValue(null, "href")
                }
            }
        }
    }

    private fun parseAtomEntry(p: XmlPullParser, b: FeedBuilder) {
        val e = EpisodeBuilder()
        var published: String? = null
        var updated: String? = null
        p.forEachChild {
            val ns = p.namespace
            when {
                ns == ATOM -> when (p.name) {
                    "id" -> e.guid = p.readText()
                    "title" -> e.title = p.readText()
                    "published" -> published = p.readText()
                    "updated" -> updated = p.readText()
                    "summary" -> e.description = p.readText()
                    "content" -> e.contentEncoded = p.readText()
                    "link" -> {
                        val href = p.getAttributeValue(null, "href")
                        when (p.getAttributeValue(null, "rel")) {
                            "enclosure" -> e.addEnclosure(
                                url = href,
                                type = p.getAttributeValue(null, "type"),
                                length = p.getAttributeValue(null, "length"),
                            )
                            null, "alternate" -> e.link = href
                        }
                    }
                }
                isItunes(ns) -> when (p.name) {
                    "duration" -> e.duration = p.readText()
                    "image" -> e.image = p.getAttributeValue(null, "href")
                }
            }
        }
        e.date = published ?: updated
        b.add(e)
    }

    // ---- builders ----

    private class FeedBuilder(val baseUrl: String?) {
        var title: String? = null
        var link: String? = null
        var description: String? = null
        var summary: String? = null
        var author: String? = null
        var itunesImage: String? = null
        var rssImage: String? = null
        private val episodes = mutableListOf<ParsedEpisode>()

        fun add(e: EpisodeBuilder) {
            e.build(baseUrl)?.let(episodes::add)
        }

        fun build(): ParsedFeed {
            // Duplicate guids happen in the wild; keep the first (usually newest) occurrence.
            val unique = episodes.distinctBy { it.guid }
            return ParsedFeed(
                title = title?.takeIf { it.isNotBlank() } ?: "Untitled podcast",
                author = author?.takeIf { it.isNotBlank() },
                description = (description?.takeIf { it.isNotBlank() } ?: summary)?.takeIf { it.isNotBlank() },
                imageUrl = resolve(baseUrl, itunesImage ?: rssImage),
                link = resolve(baseUrl, link),
                episodes = unique,
            )
        }
    }

    private class EpisodeBuilder {
        var guid: String? = null
        var title: String? = null
        var link: String? = null
        var description: String? = null
        var contentEncoded: String? = null
        var summary: String? = null
        var date: String? = null
        var duration: String? = null
        var image: String? = null
        private var media: Media? = null
        private var mediaFromMediaRss: Media? = null

        private data class Media(val url: String, val type: String?, val size: Long)

        fun addEnclosure(url: String?, type: String?, length: String?) {
            if (url.isNullOrBlank()) return
            val candidate = Media(url.trim(), type?.trim(), length?.trim()?.toLongOrNull() ?: 0)
            // Prefer the first audio/video enclosure if a feed lists several.
            val current = media
            if (current == null || (!isPlayable(current.type) && isPlayable(candidate.type))) media = candidate
        }

        fun addMediaContent(url: String?, type: String?, length: String?) {
            if (url.isNullOrBlank() || mediaFromMediaRss != null) return
            mediaFromMediaRss = Media(url.trim(), type?.trim(), length?.trim()?.toLongOrNull() ?: 0)
        }

        private fun isPlayable(type: String?) =
            type != null && (type.startsWith("audio/") || type.startsWith("video/"))

        fun build(baseUrl: String?): ParsedEpisode? {
            val m = media ?: mediaFromMediaRss ?: return null
            val mediaUrl = resolve(baseUrl, m.url) ?: return null
            val notes = listOf(contentEncoded, description, summary).firstOrNull { !it.isNullOrBlank() }
            return ParsedEpisode(
                guid = guid?.takeIf { it.isNotBlank() } ?: mediaUrl,
                title = title?.takeIf { it.isNotBlank() } ?: "Untitled episode",
                description = notes,
                pubDate = FeedDates.parse(date),
                durationMs = FeedDurations.parseMillis(duration),
                mediaUrl = mediaUrl,
                mediaType = m.type,
                mediaSize = m.size,
                imageUrl = resolve(baseUrl, image),
                link = resolve(baseUrl, link),
            )
        }
    }

    companion object {
        const val ATOM = "http://www.w3.org/2005/Atom"
        const val CONTENT = "http://purl.org/rss/1.0/modules/content/"
        const val MEDIA = "http://search.yahoo.com/mrss/"
        const val DC = "http://purl.org/dc/elements/1.1/"
        const val RSS10 = "http://purl.org/rss/1.0/"
        private const val ITUNES = "http://www.itunes.com/dtds/podcast-1.0.dtd"

        private fun isRss(p: XmlPullParser) = p.namespace.isNullOrEmpty() || p.namespace == RSS10

        // Some feeds capitalise the iTunes namespace URI ("DTDs/Podcast-1.0.dtd").
        private fun isItunes(ns: String?) = ns != null && ns.equals(ITUNES, ignoreCase = true)

        private fun resolve(baseUrl: String?, url: String?): String? {
            val u = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (baseUrl == null || u.startsWith("http://") || u.startsWith("https://")) return u
            return try {
                URI(baseUrl).resolve(u).toString()
            } catch (e: IllegalArgumentException) {
                u
            } catch (e: java.net.URISyntaxException) {
                u
            }
        }
    }
}

/**
 * Calls [block] once per direct child element, with the parser on that child's START_TAG.
 * [block] may read the child fully or leave it: deeper elements are ignored either way.
 * Returns with the parser on this element's END_TAG; a document that ends first is rejected.
 */
private inline fun XmlPullParser.forEachChild(block: () -> Unit) {
    val parentDepth = depth
    while (true) {
        when (next()) {
            XmlPullParser.END_DOCUMENT -> throw FeedParseException("The feed ended unexpectedly (truncated download?)")
            XmlPullParser.END_TAG -> if (depth == parentDepth) return
            XmlPullParser.START_TAG -> if (depth == parentDepth + 1) block()
        }
    }
}

/** Text content of the current element, including text inside nested markup; ends on its END_TAG. */
private fun XmlPullParser.readText(): String {
    val elementDepth = depth
    val sb = StringBuilder()
    while (true) {
        when (next()) {
            XmlPullParser.TEXT -> sb.append(text)
            XmlPullParser.END_TAG -> if (depth == elementDepth) break
            XmlPullParser.END_DOCUMENT -> throw FeedParseException("The feed ended unexpectedly (truncated download?)")
        }
    }
    return sb.toString().trim()
}
