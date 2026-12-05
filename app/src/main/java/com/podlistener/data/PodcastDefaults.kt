package com.podlistener.data

import com.podlistener.data.db.FeedEntity

/**
 * The per-podcast settings a newly subscribed podcast starts with, set in Settings → Podcast
 * settings (which also applies them to every podcast already subscribed).
 */
data class PodcastDefaults(
    /** Null = the global speed. */
    val speed: Float? = null,
    val skipIntroSeconds: Int = 0,
    val skipEndingSeconds: Int = 0,
    val autoDownload: Boolean = false,
    val keepUpdated: Boolean = true,
    val notifyNewEpisodes: Boolean = true,
    val autoAddToInbox: Boolean = true,
) {
    fun applyTo(feed: FeedEntity): FeedEntity = feed.copy(
        playbackSpeed = speed,
        skipIntroSeconds = skipIntroSeconds.coerceAtLeast(0),
        skipEndingSeconds = skipEndingSeconds.coerceAtLeast(0),
        autoDownload = autoDownload,
        keepUpdated = keepUpdated,
        notifyNewEpisodes = notifyNewEpisodes,
        autoAddToInbox = autoAddToInbox,
    )
}
