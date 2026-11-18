package com.podlistener.data.feed

data class ParsedFeed(
    val title: String,
    val author: String?,
    val description: String?,
    val imageUrl: String?,
    val link: String?,
    val episodes: List<ParsedEpisode>,
)

data class ParsedEpisode(
    /** Stable identity within the feed: guid/id, falling back to the media URL. */
    val guid: String,
    val title: String,
    val description: String?,
    val pubDate: Long?,
    val durationMs: Long,
    val mediaUrl: String,
    val mediaType: String?,
    val mediaSize: Long,
    val imageUrl: String?,
    val link: String?,
)

class FeedParseException(message: String, cause: Throwable? = null) : Exception(message, cause)
