package com.podlistener.data.feed

import okhttp3.HttpUrl
import java.io.BufferedInputStream
import java.io.InputStream
import java.nio.charset.Charset

internal object FeedHtmlDiscovery {
    const val PEEK_BYTES = 4096

    private val LEADING_COMMENT_REGEX = Regex("^<!--.*?-->\\s*", setOf(RegexOption.DOT_MATCHES_ALL))
    private val HTML_START_REGEX = Regex("^(?:<!doctype\\s+html(?:\\s|>|$)|<html(?:\\s|>|/|$))", RegexOption.IGNORE_CASE)
    private val XML_FEED_START_REGEX = Regex("^(?:<\\?xml|<rss\\b|<feed\\b|<rdf:)", RegexOption.IGNORE_CASE)

    private val COMMENT_REGEX = Regex("<!--.*?-->", setOf(RegexOption.DOT_MATCHES_ALL))
    private val LINK_TAG_REGEX = Regex("<link\\b([^>]*)>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val ATTR_REGEX = Regex("""([a-zA-Z_:][a-zA-Z0-9_.:-]*)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))""")

    /** Reads up to [PEEK_BYTES] without advancing [stream]. */
    fun peekBytes(stream: BufferedInputStream, maxBytes: Int = PEEK_BYTES): ByteArray {
        stream.mark(maxBytes)
        val buf = ByteArray(maxBytes)
        var count = 0
        while (count < buf.size) {
            val n = stream.read(buf, count, buf.size - count)
            if (n <= 0) break
            count += n
        }
        stream.reset()
        return if (count == buf.size) buf else buf.copyOf(count)
    }

    fun isUtf16(bytes: ByteArray, charset: String?): Boolean {
        if (charset?.startsWith("UTF-16", ignoreCase = true) == true) return true
        if (bytes.size < 2) return false
        val b0 = bytes[0]
        val b1 = bytes[1]
        return (b0 == 0xFF.toByte() && b1 == 0xFE.toByte()) ||
            (b0 == 0xFE.toByte() && b1 == 0xFF.toByte())
    }

    /** Number of leading UTF-8 BOM + ASCII whitespace bytes to skip before XML content starts. */
    fun leadingSkipCount(bytes: ByteArray, charset: String?): Int {
        if (isUtf16(bytes, charset)) return 0
        var idx = 0
        val utf8Compatible = charset == null ||
            charset.equals("UTF-8", ignoreCase = true) ||
            charset.equals("UTF8", ignoreCase = true)
        if (utf8Compatible && bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        ) {
            idx = 3
        }
        while (idx < bytes.size && isAsciiWhitespace(bytes[idx])) {
            idx++
        }
        return idx
    }

    fun skipFully(stream: InputStream, count: Int) {
        var remaining = count
        while (remaining > 0) {
            if (stream.read() < 0) break
            remaining--
        }
    }

    fun decodePrefix(bytes: ByteArray, offset: Int = 0, charset: Charset = Charsets.UTF_8): String {
        if (offset >= bytes.size) return ""
        return String(bytes, offset, bytes.size - offset, charset)
    }

    fun looksLikeHtml(prefix: String, contentType: String?): Boolean {
        val cleaned = stripLeadingCommentsAndWhitespace(prefix)
        if (cleaned.isEmpty()) return false
        if (HTML_START_REGEX.containsMatchIn(cleaned)) return true
        val mime = contentType?.substringBefore(';')?.trim()?.lowercase()
        if (mime == "text/html" || mime == "application/xhtml+xml") {
            return !XML_FEED_START_REGEX.containsMatchIn(cleaned)
        }
        return false
    }

    fun findFeedUrl(html: String, baseUrl: HttpUrl): String? {
        val withoutComments = COMMENT_REGEX.replace(html, "")
        var bestPriority = Int.MAX_VALUE
        var bestUrl: String? = null
        for (tag in LINK_TAG_REGEX.findAll(withoutComments)) {
            val attrs = parseAttributes(tag.groupValues[1])
            val relTokens = attrs["rel"]?.trim()?.lowercase()?.split(Regex("\\s+")).orEmpty()
            if ("alternate" !in relTokens) continue
            val mime = attrs["type"]?.substringBefore(';')?.trim()?.lowercase() ?: continue
            val priority = when (mime) {
                "application/rss+xml" -> 1
                "application/atom+xml" -> 2
                "application/rdf+xml", "application/xml", "text/xml" -> 3
                else -> continue
            }
            val rawHref = attrs["href"]
                ?.replace("&amp;", "&", ignoreCase = true)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: continue
            val resolved = baseUrl.resolve(rawHref) ?: continue
            if (resolved.scheme != "http" && resolved.scheme != "https") continue
            if (priority < bestPriority) {
                bestPriority = priority
                bestUrl = resolved.toString()
                if (bestPriority == 1) break
            }
        }
        return bestUrl
    }

    private fun parseAttributes(raw: String): Map<String, String> = buildMap {
        for (m in ATTR_REGEX.findAll(raw)) {
            val name = m.groupValues[1].lowercase()
            val value = m.groups[2]?.value ?: m.groups[3]?.value ?: m.groups[4]?.value.orEmpty()
            put(name, value)
        }
    }

    private fun stripLeadingCommentsAndWhitespace(text: String): String {
        var s = text.trimStart { it == '\uFEFF' || it.isWhitespace() }
        while (true) {
            val m = LEADING_COMMENT_REGEX.find(s) ?: break
            s = s.substring(m.range.last + 1).trimStart()
        }
        return s
    }

    private fun isAsciiWhitespace(b: Byte): Boolean =
        b == ' '.code.toByte() || b == '\t'.code.toByte() || b == '\r'.code.toByte() || b == '\n'.code.toByte()
}
