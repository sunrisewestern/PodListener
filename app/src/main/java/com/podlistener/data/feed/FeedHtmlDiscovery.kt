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

    /** The page's `<title>`, tags stripped, entities decoded, whitespace collapsed; null when none. */
    fun pageTitle(html: String): String? =
        TITLE_REGEX.find(COMMENT_REGEX.replace(html, ""))?.groupValues?.get(1)
            ?.replace(TAG_REGEX, "")
            ?.let(::decodeEntities)
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    /**
     * Some hosts answer a blocked request (wrong region, rate limit, bot check) with a redirect to an
     * ordinary 200 HTML page instead of an HTTP error. Returns the page title (shortened) when it
     * reads like such a notice. Deliberately narrow so a podcast's own homepage ("The 401(k) Show",
     * "Episode 403: …") isn't mistaken for one.
     */
    fun blockedPageTitle(html: String): String? {
        val title = pageTitle(html) ?: return null
        val blocked = STATUS_TITLE_REGEX.containsMatchIn(title) ||
            BLOCK_PHRASE_REGEX.containsMatchIn(title) ||
            WHOLE_TITLE_REGEX.matches(title)
        if (!blocked) return null
        return if (title.length <= MAX_TITLE_CHARS) title else title.take(MAX_TITLE_CHARS - 1).trimEnd() + "…"
    }

    private fun decodeEntities(text: String): String = ENTITY_REGEX.replace(text) { m ->
        val body = m.groupValues[1]
        when {
            body.startsWith("#x", ignoreCase = true) -> body.substring(2).toIntOrNull(16)
            body.startsWith("#") -> body.substring(1).toIntOrNull()
            else -> NAMED_ENTITIES[body.lowercase()]
        }?.takeIf { Character.isValidCodePoint(it) }?.let { String(Character.toChars(it)) } ?: m.value
    }

    private const val MAX_TITLE_CHARS = 80
    private val TITLE_REGEX = Regex("<title\\b[^>]*>(.*?)</title>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val TAG_REGEX = Regex("<[^>]*>")
    private val ENTITY_REGEX = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);")
    private val NAMED_ENTITIES = mapOf(
        "amp" to '&'.code, "lt" to '<'.code, "gt" to '>'.code, "quot" to '"'.code, "apos" to '\''.code,
        "nbsp" to ' '.code, "middot" to 0xB7, "ndash" to 0x2013, "mdash" to 0x2014, "hellip" to 0x2026,
    )
    /** A status code leading the title, followed by a separator, the end, or a status phrase. */
    private val STATUS_TITLE_REGEX = Regex(
        "^\\W*(?:HTTP\\s*(?:error\\s*)?)?(?:40[13]|429|451|50[0-4])\\s*(?:$|[·•:|\\-–—]|" +
            "(?:forbidden|unauthori[sz]ed|too many requests|unavailable|bad gateway|internal server error|" +
            "gateway time-?out|access denied|not allowed|error)\\b)",
        RegexOption.IGNORE_CASE,
    )
    private val BLOCK_PHRASE_REGEX = Regex(
        "access denied|access forbidden|request (?:was )?blocked|you have been blocked|" +
            "无法访问|拒绝访问|禁止访问|访问受限|访问被拒绝|无权访问|请求被拒绝",
        RegexOption.IGNORE_CASE,
    )
    private val WHOLE_TITLE_REGEX = Regex(
        "(?:forbidden|just a moment|attention required.*|too many requests|service unavailable|blocked)\\W*",
        RegexOption.IGNORE_CASE,
    )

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
