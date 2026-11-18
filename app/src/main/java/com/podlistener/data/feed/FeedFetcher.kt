package com.podlistener.data.feed

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/** A fetched feed plus the HTTP validators to send next time. */
data class FetchedFeed(val feed: ParsedFeed, val etag: String? = null, val lastModified: String? = null)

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

class FeedFetchException(message: String, cause: Throwable? = null) : Exception(message, cause)

class OkHttpFeedFetcher(
    private val client: OkHttpClient,
    private val parser: FeedParser,
) : FeedFetcher {

    override suspend fun fetch(url: String): ParsedFeed = fetchIfChanged(url, null, null)!!.feed

    override suspend fun fetchIfChanged(url: String, etag: String?, lastModified: String?): FetchedFeed? =
        withContext(Dispatchers.IO) {
        val request = try {
            Request.Builder().url(url).header("User-Agent", USER_AGENT)
                .apply {
                    etag?.let { header("If-None-Match", it) }
                    lastModified?.let { header("If-Modified-Since", it) }
                }
                .build()
        } catch (e: IllegalArgumentException) {
            throw FeedFetchException("That doesn't look like a web address")
        }
        try {
            client.newCall(request).execute().use { response ->
                if (response.code == 304) return@withContext null
                if (!response.isSuccessful) throw FeedFetchException("The server answered HTTP ${response.code}")
                val body = response.body ?: throw FeedFetchException("The server sent an empty response")
                // Let the XML prolog decide the encoding unless the server states one.
                val charset = body.contentType()?.charset()?.name()
                val parsed = body.byteStream().use { stream ->
                    parser.parse(stream, charset, baseUrl = response.request.url.toString())
                }
                FetchedFeed(parsed, response.header("ETag"), response.header("Last-Modified"))
            }
        } catch (e: IOException) {
            throw FeedFetchException("Couldn't reach the server: ${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    companion object {
        const val USER_AGENT = "PodListener/0.2 (Android podcast app)"
    }
}
