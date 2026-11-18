package com.podlistener.data.feed

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/** Downloads and parses a feed. An interface so tests can serve canned XML. */
interface FeedFetcher {
    /** @throws FeedFetchException on network/HTTP errors, [FeedParseException] on bad content. */
    suspend fun fetch(url: String): ParsedFeed
}

class FeedFetchException(message: String, cause: Throwable? = null) : Exception(message, cause)

class OkHttpFeedFetcher(
    private val client: OkHttpClient,
    private val parser: FeedParser,
) : FeedFetcher {

    override suspend fun fetch(url: String): ParsedFeed = withContext(Dispatchers.IO) {
        val request = try {
            Request.Builder().url(url).header("User-Agent", USER_AGENT).build()
        } catch (e: IllegalArgumentException) {
            throw FeedFetchException("That doesn't look like a web address")
        }
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw FeedFetchException("The server answered HTTP ${response.code}")
                val body = response.body ?: throw FeedFetchException("The server sent an empty response")
                // Let the XML prolog decide the encoding unless the server states one.
                val charset = body.contentType()?.charset()?.name()
                body.byteStream().use { stream ->
                    parser.parse(stream, charset, baseUrl = response.request.url.toString())
                }
            }
        } catch (e: IOException) {
            throw FeedFetchException("Couldn't reach the server: ${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    companion object {
        const val USER_AGENT = "PodListener/0.1 (Android podcast app)"
    }
}
