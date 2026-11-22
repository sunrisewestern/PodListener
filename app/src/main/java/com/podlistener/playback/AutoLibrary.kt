@file:OptIn(UnstableApi::class)

package com.podlistener.playback

import android.net.Uri
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaConstants
import com.podlistener.AppContainer
import com.podlistener.data.db.EpisodeEntity
import com.podlistener.data.db.EpisodeState
import com.podlistener.data.db.EpisodeWithFeed
import kotlinx.coroutines.flow.first

/**
 * The browse tree Android Auto (and other media browsers) show: four tabs (Queue, Inbox, Podcasts,
 * Downloads), each podcast's episodes, and search.
 *
 * Playable items use the bare episode id as mediaId, the same ids the app's own controller sends,
 * so [PlaybackService] resolves them the usual way. Folders use `node:` ids, which can't be
 * mistaken for an episode id.
 *
 * Artwork goes through [ArtworkProvider]: car screens load browse icons only from content URIs.
 */
class AutoLibrary(
    private val container: () -> AppContainer,
    /** Feed or episode id plus its image's web address; null when there is nothing to show. */
    private val artworkUri: (ArtworkProvider.Kind, Long, String?) -> Uri?,
) {

    fun root(recent: Boolean): MediaItem = folder(id = if (recent) RECENT else ROOT, title = "PodListener")

    /** The children of [parentId], or null when there is no such folder. */
    suspend fun children(parentId: String): List<MediaItem>? {
        val c = container()
        return when {
            parentId == ROOT -> listOf(
                folder(QUEUE, "Queue"),
                folder(INBOX, "Inbox"),
                folder(PODCASTS, "Podcasts"),
                folder(DOWNLOADS, "Downloads"),
            )
            // The system's resume card: the last episode, where it was left.
            parentId == RECENT -> listOfNotNull(c.playbackPrefs.lastEpisodeId?.let { episodeItem(it) })
            parentId == QUEUE -> queueTab()
            parentId.startsWith(QUEUE_PREFIX) -> {
                val queueId = parentId.removePrefix(QUEUE_PREFIX).toLongOrNull() ?: return null
                c.queueRepository.observeQueue(queueId).first().take(MAX_ITEMS).map { episodeItem(it) }
            }
            parentId == INBOX -> c.queueRepository.observeInbox().first().take(MAX_ITEMS).map { episodeItem(it) }
            parentId == DOWNLOADS -> c.downloadRepository.observeDownloads().first().take(MAX_ITEMS).map { episodeItem(it) }
            parentId == PODCASTS -> c.feedRepository.observeSubscriptions().first().take(MAX_ITEMS).map { feed ->
                folder(
                    id = PODCAST_PREFIX + feed.id,
                    title = feed.title,
                    subtitle = if (feed.unplayedCount > 0) "${feed.unplayedCount} unplayed" else null,
                    artwork = artworkUri(ArtworkProvider.Kind.FEED, feed.id, feed.imageUrl),
                    mediaType = MediaMetadata.MEDIA_TYPE_PODCAST,
                )
            }
            parentId.startsWith(PODCAST_PREFIX) -> {
                val feedId = parentId.removePrefix(PODCAST_PREFIX).toLongOrNull() ?: return null
                val feed = c.feedRepository.getFeed(feedId) ?: return null
                c.feedRepository.observeEpisodes(feedId).first().take(MAX_ITEMS).map {
                    episodeItem(it, feed.title, feed.imageUrl, groupTitle = null)
                }
            }
            else -> null
        }
    }

    /** One queue: its episodes straight away. Several: the active one's episodes, then the others as folders. */
    private suspend fun queueTab(): List<MediaItem> {
        val c = container()
        val queues = c.queueRepository.observeQueuesWithCounts().first()
        val activeId = c.playbackPrefs.activeQueueId.takeIf { id -> queues.any { it.id == id } }
            ?: queues.firstOrNull()?.id
            ?: return emptyList()
        val episodes = c.queueRepository.observeQueue(activeId).first().take(MAX_ITEMS).map { episodeItem(it) }
        val others = queues.filter { it.id != activeId }.map { q ->
            folder(QUEUE_PREFIX + q.id, q.name, subtitle = "${q.size} episodes")
        }
        return episodes + others
    }

    suspend fun item(mediaId: String): MediaItem? {
        mediaId.toLongOrNull()?.let { return episodeItem(it) }
        if (mediaId == ROOT || mediaId == RECENT) return root(mediaId == RECENT)
        val c = container()
        return when {
            mediaId == QUEUE -> folder(QUEUE, "Queue")
            mediaId == INBOX -> folder(INBOX, "Inbox")
            mediaId == PODCASTS -> folder(PODCASTS, "Podcasts")
            mediaId == DOWNLOADS -> folder(DOWNLOADS, "Downloads")
            mediaId.startsWith(PODCAST_PREFIX) -> {
                val feed = mediaId.removePrefix(PODCAST_PREFIX).toLongOrNull()?.let { c.feedRepository.getFeed(it) }
                feed?.let {
                    folder(mediaId, it.title, artwork = artworkUri(ArtworkProvider.Kind.FEED, it.id, it.imageUrl), mediaType = MediaMetadata.MEDIA_TYPE_PODCAST)
                }
            }
            mediaId.startsWith(QUEUE_PREFIX) -> {
                val id = mediaId.removePrefix(QUEUE_PREFIX).toLongOrNull() ?: return null
                c.queueRepository.observeQueuesWithCounts().first().firstOrNull { it.id == id }?.let { folder(mediaId, it.name) }
            }
            else -> null
        }
    }

    /** Matching podcasts (as folders) first, then matching episodes. */
    suspend fun search(query: String): List<MediaItem> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val c = container()
        val feeds = c.feedRepository.searchFeeds(q).first().take(MAX_ITEMS).map { feed ->
            folder(
                PODCAST_PREFIX + feed.id,
                feed.title,
                artwork = artworkUri(ArtworkProvider.Kind.FEED, feed.id, feed.imageUrl),
                mediaType = MediaMetadata.MEDIA_TYPE_PODCAST,
                groupTitle = "Podcasts",
            )
        }
        val episodes = c.feedRepository.searchEpisodes(q).first().take(MAX_ITEMS).map {
            episodeItem(it.episode, it.feedTitle, it.feedImageUrl, groupTitle = "Episodes")
        }
        return feeds + episodes
    }

    /**
     * What a voice request ("play <query> on PodListener") should play: the newest episode of a
     * matching podcast, else the best matching episode. Null when nothing matches.
     */
    suspend fun episodeForVoiceQuery(query: String): Long? {
        // "the latest episode of highway talk podcast" -> "highway talk"
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        val trimmed = words.filterNot { it in FILLER_WORDS }.joinToString(" ")
        val c = container()
        for (q in listOf(query.trim(), trimmed).filter { it.isNotEmpty() }.distinct()) {
            c.feedRepository.searchFeeds(q).first().firstOrNull()?.let { feed ->
                val episodes = c.feedRepository.observeEpisodes(feed.id).first()
                (episodes.firstOrNull { it.state != EpisodeState.PLAYED } ?: episodes.firstOrNull())?.let { return it.id }
            }
            c.feedRepository.searchEpisodes(q).first().firstOrNull()?.let { return it.episode.id }
        }
        return null
    }

    private suspend fun episodeItem(episodeId: Long): MediaItem? {
        val c = container()
        val episode = c.feedRepository.getEpisode(episodeId) ?: return null
        val feed = c.feedRepository.getFeed(episode.feedId)
        return episodeItem(episode, feed?.title, feed?.imageUrl, groupTitle = null)
    }

    private fun episodeItem(row: EpisodeWithFeed): MediaItem = episodeItem(row.episode, row.feedTitle, row.feedImageUrl, groupTitle = null)

    private fun episodeItem(episode: EpisodeEntity, feedTitle: String?, feedImageUrl: String?, groupTitle: String?): MediaItem {
        val extras = Bundle().apply {
            val status = when {
                episode.state == EpisodeState.PLAYED -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_FULLY_PLAYED
                episode.position > 0 -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_PARTIALLY_PLAYED
                else -> MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_NOT_PLAYED
            }
            putInt(MediaConstants.EXTRAS_KEY_COMPLETION_STATUS, status)
            if (status == MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_PARTIALLY_PLAYED && episode.duration > 0) {
                putDouble(
                    MediaConstants.EXTRAS_KEY_COMPLETION_PERCENTAGE,
                    (episode.position.toDouble() / episode.duration).coerceIn(0.0, 1.0),
                )
            }
            groupTitle?.let { putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, it) }
        }
        val metadata = MediaMetadata.Builder()
            .setTitle(episode.title)
            .setArtist(feedTitle)
            .setAlbumTitle(feedTitle)
            .setArtworkUri(artworkUri(ArtworkProvider.Kind.EPISODE, episode.id, episode.imageUrl ?: feedImageUrl))
            .setMediaType(MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE)
            .setDurationMs(episode.duration.takeIf { it > 0 })
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .setExtras(extras)
            .build()
        return MediaItem.Builder().setMediaId(episode.id.toString()).setMediaMetadata(metadata).build()
    }

    private fun folder(
        id: String,
        title: String,
        subtitle: String? = null,
        artwork: Uri? = null,
        mediaType: Int = MediaMetadata.MEDIA_TYPE_FOLDER_MIXED,
        groupTitle: String? = null,
        extras: Bundle? = null,
    ): MediaItem {
        val allExtras = (extras ?: Bundle()).apply {
            groupTitle?.let { putString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE, it) }
        }
        val metadata = MediaMetadata.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setArtworkUri(artwork)
            .setMediaType(mediaType)
            .setIsPlayable(false)
            .setIsBrowsable(true)
            .setExtras(allExtras)
            .build()
        return MediaItem.Builder().setMediaId(id).setMediaMetadata(metadata).build()
    }

    companion object {
        const val ROOT = "node:root"
        const val RECENT = "node:recent"
        const val QUEUE = "node:queue"
        const val INBOX = "node:inbox"
        const val PODCASTS = "node:podcasts"
        const val DOWNLOADS = "node:downloads"
        const val QUEUE_PREFIX = "node:queue/"
        const val PODCAST_PREFIX = "node:podcast/"

        /** Long lists are cut off: nobody scrolls 2,000 episodes on a car screen. */
        const val MAX_ITEMS = 200

        private val FILLER_WORDS = setOf(
            "play", "the", "a", "an", "latest", "newest", "last", "new", "episode", "episodes", "of", "from",
            "podcast", "podcasts", "show", "on", "in", "podlistener",
        )

        /** Root hints for car browsers: podcasts as a grid, episodes as a list. */
        fun rootStyleExtras(): Bundle = Bundle().apply {
            putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM)
            putInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_PLAYABLE, MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_LIST_ITEM)
        }
    }
}
