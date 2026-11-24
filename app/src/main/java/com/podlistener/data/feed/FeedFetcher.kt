package com.podlistener.data.feed

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.Charset

/** A fetched feed plus the HTTP validators to send next time. */
data class FetchedFeed(
    val feed: ParsedFeed,
    val etag: String? = null,
    val lastModified: String? = null,
    /** Set when fetching a webpage auto-discovered a different feed URL. */
    val resolvedUrl: String? = null,
)

/** Downloads and parses a feed. An interface so tests can serve canned XML. */
interface FeedFetcher {
    /** @throws FeedFetchException on network/HTTP errors, [FeedParseException] on bad content. */
    suspend fun fetch(url: String): ParsedFeed

    /**
     * Conditional fetch: sends If-None-Match / If-Modified-Since and returns null when the server
     * says the feed hasn't changed (HTTP 304), so nothing is downloaded or parsed.
     */
    suspend fun fetchIfChanged(url: String, etag: String?, lastModified: String?): FetchedFeed? =
        FetchedFeed(fetch(url))
}

open class FeedFetchException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The connection failed or dropped (not an HTTP error): worth trying again shortly. */
class TransientFeedFetchException(message: String, cause: Throwable? = null) : FeedFetchException(message, cause)

class OkHttpFeedFetcher(
    private val client: OkHttpClient,
    private val parser: FeedParser,
    /** Waits before each retry of a dropped connection (e.g. "Software caused connection abort"). */
    private val retryDelaysMs: List<Long> = listOf(2_000, 8_000),
) : FeedFetcher {

    override suspend fun fetch(url: String): ParsedFeed = fetchIfChanged(url, null, null)!!.feed

    override suspend fun fetchIfChanged(url: String, etag: String?, lastModified: String?): FetchedFeed? =
        withContext(Dispatchers.IO) {
            // Network blips are common right as a background job starts or the network changes.
            for (wait in retryDelaysMs) {
                try {
                    return@withContext fetchInternal(url, etag, lastModified, allowHtmlDiscovery = true)
                } catch (e: TransientFeedFetchException) {
                    delay(wait)
                }
            }
            fetchInternal(url, etag, lastModified, allowHtmlDiscovery = true)
        }

    private sealed interface FetchStep {
        data object NotModified : FetchStep
        data class Done(val feed: FetchedFeed) : FetchStep
        data class Discovered(val url: String) : FetchStep
    }

    private fun fetchInternal(
        url: String,
        etag: String?,
        lastModified: String?,
        allowHtmlDiscovery: Boolean,
    ): FetchedFeed? {
        val request = try {
            Request.Builder().url(url)
                .header("User-Agent", USER_AGENT)
                .header("Accept", ACCEPT_HEADER)
                .apply {
                    etag?.let { header("If-None-Match", it) }
                    lastModified?.let { header("If-Modified-Since", it) }
                }
                .build()
        } catch (e: IllegalArgumentException) {
            throw FeedFetchException("That doesn't look like a web address")
        }
        val step = try {
            client.newCall(request).execute().use { response ->
                if (response.code == 304) return@use FetchStep.NotModified
                if (!response.isSuccessful) throw FeedFetchException("The server answered HTTP ${response.code}")
                val body = response.body ?: throw FeedFetchException("The server sent an empty response")
                val mediaType = body.contentType()
                // Let the XML prolog decide the encoding unless the server states one.
                val charsetName = mediaType?.charset()?.name()
                val contentType = mediaType?.let { "${it.type}/${it.subtype}" }
                body.byteStream().use { rawStream ->
                    val buffered = BufferedInputStream(rawStream, 8192)
                    val peek = FeedHtmlDiscovery.peekBytes(buffered)
                    val prefixCharset = when {
                        mediaType?.charset() != null -> mediaType.charset()!!
                        FeedHtmlDiscovery.isUtf16(peek, null) -> Charsets.UTF_16
                        else -> Charsets.UTF_8
                    }
                    val skip = FeedHtmlDiscovery.leadingSkipCount(peek, charsetName)
                    val prefix = FeedHtmlDiscovery.decodePrefix(peek, skip, prefixCharset)
                    if (FeedHtmlDiscovery.looksLikeHtml(prefix, contentType)) {
                        val html = readUpTo(buffered, MAX_HTML_BYTES, prefixCharset)
                        // Before discovery: block notices often keep the site's own <link rel=alternate>,
                        // which would otherwise silently re-point an existing subscription.
                        FeedHtmlDiscovery.blockedPageTitle(html)?.let { title ->
                            throw FeedFetchException("The server blocked access to this feed (it showed a “$title” page)")
                        }
                        if (allowHtmlDiscovery) {
                            val candidate = FeedHtmlDiscovery.findFeedUrl(html, response.request.url)
                            if (candidate != null && candidate != url && candidate != response.request.url.toString()) {
                                return@use FetchStep.Discovered(candidate)
                            }
                        }
                        throw FeedParseException("Not a podcast feed (the URL returned an HTML web page)")
                    }
                    val parsed = parser.parse(buffered, charsetName, baseUrl = response.request.url.toString())
                    FetchStep.Done(FetchedFeed(parsed, response.header("ETag"), response.header("Last-Modified")))
                }
            }
        } catch (e: IOException) {
            throw TransientFeedFetchException("Couldn't reach the server: ${e.message ?: e.javaClass.simpleName}", e)
        } catch (e: FeedParseException) {
            // The connection dropped part-way through the download: a network problem, not a bad feed.
            val io = e.cause as? IOException ?: throw e
            throw TransientFeedFetchException("The connection dropped while loading the feed: ${io.message ?: io.javaClass.simpleName}", io)
        }
        return when (step) {
            FetchStep.NotModified -> null
            is FetchStep.Done -> step.feed
            is FetchStep.Discovered ->
                fetchInternal(step.url, etag = null, lastModified = null, allowHtmlDiscovery = false)
                    ?.copy(resolvedUrl = step.url)
        }
    }

    private fun readUpTo(stream: InputStream, maxBytes: Int, charset: Charset): String {
        val buffer = ByteArray(8192)
        val out = ByteArrayOutputStream()
        var remaining = maxBytes
        while (remaining > 0) {
            val n = stream.read(buffer, 0, minOf(buffer.size, remaining))
            if (n <= 0) break
            out.write(buffer, 0, n)
            remaining -= n
        }
        return out.toString(charset.name())
    }

    companion object {
        const val USER_AGENT = "PodListener/0.2 (Android podcast app)"
        private const val ACCEPT_HEADER =
            "application/rss+xml, application/atom+xml, application/xml;q=0.9, text/xml;q=0.8, */*;q=0.5"
        private const val MAX_HTML_BYTES = 256 * 1024
    }
}
