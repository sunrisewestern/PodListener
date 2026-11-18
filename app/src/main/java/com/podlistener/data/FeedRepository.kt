package com.podlistener.data

import androidx.room.withTransaction
import com.podlistener.data.db.AppDatabase
import com.podlistener.data.db.EpisodeEntity
import com.podlistener.data.db.EpisodeState
import com.podlistener.data.db.FeedEntity
import com.podlistener.data.db.FeedWithCounts
import com.podlistener.data.feed.FeedFetchException
import com.podlistener.data.feed.FeedFetcher
import com.podlistener.download.EpisodeFiles
import com.podlistener.data.feed.FeedParseException
import com.podlistener.data.feed.ParsedEpisode
import com.podlistener.data.feed.ParsedFeed
import kotlinx.coroutines.flow.Flow

sealed class SubscribeResult {
    data class Subscribed(val feedId: Long) : SubscribeResult()
    data class AlreadySubscribed(val feedId: Long) : SubscribeResult()
    data class Failed(val message: String) : SubscribeResult()
}

data class RefreshSummary(val newEpisodeTitles: List<String>, val failedFeeds: List<String>) {
    val newEpisodes: Int get() = newEpisodeTitles.size
}

class FeedRepository(
    private val db: AppDatabase,
    private val fetcher: FeedFetcher,
    /** Downloaded files to delete when unsubscribing; null in tests that don't care. */
    private val files: EpisodeFiles? = null,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val feeds = db.feedDao()
    private val episodes = db.episodeDao()

    fun observeSubscriptions(): Flow<List<FeedWithCounts>> = feeds.observeWithCounts()
    fun observeFeed(id: Long): Flow<FeedEntity?> = feeds.observe(id)
    fun observeEpisodes(feedId: Long): Flow<List<EpisodeEntity>> = episodes.observeForFeed(feedId)

    suspend fun subscribe(input: String): SubscribeResult {
        val url = normalizeFeedUrl(input) ?: return SubscribeResult.Failed("Enter a feed URL")
        feeds.findByUrl(url)?.let { return SubscribeResult.AlreadySubscribed(it.id) }
        val parsed = try {
            fetcher.fetch(url)
        } catch (e: FeedFetchException) {
            return SubscribeResult.Failed(e.message ?: "Couldn't load the feed")
        } catch (e: FeedParseException) {
            return SubscribeResult.Failed(e.message ?: "That isn't a podcast feed")
        }
        val feedId = db.withTransaction {
            val id = feeds.insert(parsed.toEntity(url, now()))
            // First subscribe: only the newest episode goes to the inbox (AntennaPod behaviour).
            val newestGuid = parsed.episodes.maxByOrNull { it.pubDate ?: Long.MIN_VALUE }?.guid
            episodes.insertAll(
                parsed.episodes.map { e ->
                    e.toEntity(id, if (e.guid == newestGuid) EpisodeState.NEW else EpisodeState.UNPLAYED)
                },
            )
            id
        }
        return SubscribeResult.Subscribed(feedId)
    }

    /** Re-fetches one feed. Returns the number of new episodes; throws on failure. */
    suspend fun refresh(feedId: Long): Int = refreshFeed(feedId).size

    /** Returns the titles of the new episodes. */
    private suspend fun refreshFeed(feedId: Long): List<String> {
        val feed = feeds.get(feedId) ?: return emptyList()
        val parsed = fetcher.fetch(feed.url)
        return db.withTransaction {
            feeds.update(parsed.toEntity(feed.url, now()).copy(id = feed.id))
            val existing = episodes.getForFeed(feedId).associateBy { it.guid }
            val (known, fresh) = parsed.episodes.partition { it.guid in existing }
            // Keep listening state, refresh the metadata.
            episodes.updateAll(
                known.map { p ->
                    val old = existing.getValue(p.guid)
                    p.toEntity(feedId, old.state).copy(
                        id = old.id,
                        position = old.position,
                        lastPlayed = old.lastPlayed,
                        downloadState = old.downloadState,
                        downloadPath = old.downloadPath,
                        downloadProgress = old.downloadProgress,
                        downloadedAt = old.downloadedAt,
                        // Feeds often omit durations the player has since measured.
                        duration = if (p.durationMs > 0) p.durationMs else old.duration,
                    )
                },
            )
            episodes.insertAll(fresh.map { it.toEntity(feedId, EpisodeState.NEW) })
            fresh.map { it.title }
        }
    }

    suspend fun refreshAll(): RefreshSummary {
        val added = mutableListOf<String>()
        val failed = mutableListOf<String>()
        for (feed in feeds.getAll()) {
            try {
                added += refreshFeed(feed.id)
            } catch (e: FeedFetchException) {
                failed += feed.title
            } catch (e: FeedParseException) {
                failed += feed.title
            }
        }
        return RefreshSummary(added, failed)
    }

    suspend fun unsubscribe(feedId: Long) {
        val paths = episodes.downloadPathsForFeed(feedId)
        feeds.delete(feedId) // episodes and queue entries cascade
        files?.let { f -> paths.forEach(f::delete) }
    }

    suspend fun getEpisode(id: Long): EpisodeEntity? = episodes.get(id)
    suspend fun getFeed(id: Long): FeedEntity? = feeds.get(id)

    suspend fun savePosition(episodeId: Long, positionMs: Long, durationMs: Long) =
        episodes.savePosition(episodeId, positionMs.coerceAtLeast(0), durationMs, now())

    suspend fun onPlaybackStarted(episodeId: Long) = episodes.leaveInbox(episodeId, now())

    suspend fun setPlayed(episodeId: Long, played: Boolean) =
        episodes.setStateAndResetPosition(episodeId, if (played) EpisodeState.PLAYED else EpisodeState.UNPLAYED)

    companion object {
        /** Accepts "example.com/feed", "feed://…", "itpc://…", "pcast://…"; returns an http(s) URL or null. */
        fun normalizeFeedUrl(input: String): String? {
            var s = input.trim()
            if (s.isEmpty()) return null
            for (scheme in listOf("feed://", "itpc://", "pcast://")) {
                if (s.startsWith(scheme, ignoreCase = true)) s = "https://" + s.substring(scheme.length)
            }
            if (s.startsWith("feed:", ignoreCase = true)) s = s.substring(5) // feed:https://…
            if (!s.startsWith("http://", ignoreCase = true) && !s.startsWith("https://", ignoreCase = true)) {
                s = "https://$s"
            }
            return s
        }
    }
}

private fun ParsedFeed.toEntity(url: String, refreshedAt: Long) = FeedEntity(
    url = url,
    title = title,
    author = author,
    description = description,
    imageUrl = imageUrl,
    link = link,
    lastRefreshed = refreshedAt,
)

private fun ParsedEpisode.toEntity(feedId: Long, state: EpisodeState) = EpisodeEntity(
    feedId = feedId,
    guid = guid,
    title = title,
    description = description,
    pubDate = pubDate,
    duration = durationMs,
    mediaUrl = mediaUrl,
    mediaType = mediaType,
    mediaSize = mediaSize,
    imageUrl = imageUrl,
    link = link,
    state = state,
)
