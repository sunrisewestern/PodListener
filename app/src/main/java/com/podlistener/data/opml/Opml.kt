package com.podlistener.data.opml

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.IOException
import java.io.InputStream
import java.io.Writer
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** One subscription in an OPML file. [tags] come from enclosing folders and the `category` attribute. */
data class OpmlFeed(val url: String, val title: String?, val tags: List<String> = emptyList())

class OpmlException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Reads and writes OPML 1.0/2.0 subscription lists, the format every podcast app exports. */
class Opml(private val newParser: () -> XmlPullParser) {

    fun parse(input: InputStream): List<OpmlFeed> {
        val result = linkedMapOf<String, OpmlFeed>()
        try {
            val p = newParser()
            p.setInput(input, null)
            var sawOpml = false
            val folders = ArrayDeque<String?>() // one entry per open <outline>; null for feed outlines
            while (true) {
                when (p.next()) {
                    XmlPullParser.START_TAG -> when (p.name.lowercase()) {
                        "opml" -> sawOpml = true
                        "outline" -> {
                            val url = attr(p, "xmlUrl") ?: attr(p, "url")?.takeIf { attr(p, "type") == "rss" }
                            val title = attr(p, "title") ?: attr(p, "text")
                            if (url != null) {
                                val tags = folders.filterNotNull() + categoryTags(attr(p, "category"))
                                val key = url.trim()
                                val existing = result[key]
                                result[key] = if (existing == null) {
                                    OpmlFeed(key, title, tags.distinct())
                                } else {
                                    existing.copy(tags = (existing.tags + tags).distinct())
                                }
                                folders.addLast(null)
                            } else {
                                folders.addLast(title?.trim()?.takeIf { it.isNotEmpty() })
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> if (p.name.equals("outline", ignoreCase = true)) folders.removeLastOrNull()
                    XmlPullParser.END_DOCUMENT -> break
                }
            }
            if (!sawOpml) throw OpmlException("This isn't an OPML file")
        } catch (e: XmlPullParserException) {
            throw OpmlException("The OPML file is not valid XML: ${e.message}", e)
        } catch (e: IOException) {
            throw OpmlException("Couldn't read the OPML file: ${e.message}", e)
        }
        return result.values.toList()
    }

    companion object {
        /** Attribute lookup that tolerates the "xmlurl" / "XMLURL" spellings seen in the wild. */
        private fun attr(p: XmlPullParser, name: String): String? {
            for (i in 0 until p.attributeCount) {
                if (p.getAttributeName(i).equals(name, ignoreCase = true)) {
                    return p.getAttributeValue(i)?.takeIf { it.isNotBlank() }
                }
            }
            return null
        }

        /** `category="/Tech,/News/Daily"` → ["Tech", "News/Daily"]. */
        private fun categoryTags(category: String?): List<String> =
            category?.split(',')?.map { it.trim().trim('/') }?.filter { it.isNotEmpty() } ?: emptyList()

        data class ExportFeed(val url: String, val title: String, val link: String?, val tags: List<String>)

        fun write(feeds: List<ExportFeed>, out: Writer, now: Instant = Instant.now()) {
            val date = DateTimeFormatter.RFC_1123_DATE_TIME.format(now.atOffset(ZoneOffset.UTC))
            out.write("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            out.write("<opml version=\"2.0\">\n")
            out.write("  <head>\n    <title>PodListener subscriptions</title>\n    <dateCreated>${escape(date)}</dateCreated>\n  </head>\n")
            out.write("  <body>\n")
            for (f in feeds) {
                out.write("    <outline type=\"rss\" text=\"${escape(f.title)}\" title=\"${escape(f.title)}\" xmlUrl=\"${escape(f.url)}\"")
                f.link?.let { out.write(" htmlUrl=\"${escape(it)}\"") }
                if (f.tags.isNotEmpty()) out.write(" category=\"${escape(f.tags.joinToString(",") { "/$it" })}\"")
                out.write(" />\n")
            }
            out.write("  </body>\n</opml>\n")
            out.flush()
        }

        private fun escape(s: String) = buildString {
            for (c in s) {
                when (c) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    '"' -> append("&quot;")
                    '\'' -> append("&apos;")
                    '\n' -> append("&#10;")
                    else -> if (c < ' ' && c != '\t') Unit else append(c)
                }
            }
        }
    }
}
