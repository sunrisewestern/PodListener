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
import kotlinx.coroutines.CancellationException
import com.podlistener.data.feed.ParsedEpisode
import com.podlistener.data.feed.ParsedFeed
import kotlinx.coroutines.flow.Flow
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

sealed class SubscribeResult {
    data class Subscribed(val feedId: Long) : SubscribeResult()
    data class AlreadySubscribed(val feedId: Long) : SubscribeResult()
    data class Failed(val message: String) : SubscribeResult()
}

sealed interface FeedUrlUpdateResult {
    data class Updated(val url: String) : FeedUrlUpdateResult
    data object Unchanged : FeedUrlUpdateResult
    data object Invalid : FeedUrlUpdateResult
    data class Duplicate(val existingTitle: String) : FeedUrlUpdateResult
}

data class RefreshSummary(
    val newEpisodeTitles: List<String>,
    val failedFeeds: List<String>,
    /** The new episodes of podcasts with new-episode notifications on. */
    val notifyEpisodeTitles: List<String> = newEpisodeTitles,
) {
    val newEpisodes: Int get() = newEpisodeTitles.size

    fun message(): String = buildString {
        append(
            when (newEpisodes) {
                0 -> "No new episodes"
                1 -> "1 new episode"
                else -> "$newEpisodes new episodes"
            },
        )
        if (failedFeeds.isNotEmpty()) {
            append(" · couldn't refresh ${failedFeeds.joinToString()}")
        }
    }
}

class FeedRepository(
    private val db: AppDatabase,
    private val fetcher: FeedFetcher,
    /** Downloaded files to delete when unsubscribing; null in tests that don't care. */
    private val files: EpisodeFiles? = null,
    private val now: () -> Long = System::currentTimeMillis,
    /** Told about new episodes found by a refresh (auto-download hooks in here). */
    private val onNewEpisodes: suspend (feed: FeedEntity, episodeIds: List<Long>) -> Unit = { _, _ -> },
    /** The settings a newly subscribed podcast starts with. */
    private val newFeedDefaults: () -> PodcastDefaults = { PodcastDefaults() },
) {
    private val feeds = db.feedDao()
    private val episodes = db.episodeDao()

    fun observeSubscriptions(): Flow<List<FeedWithCounts>> = feeds.observeWithCounts()
    fun observeFeed(id: Long): Flow<FeedEntity?> = feeds.observe(id)
    fun observeEpisodes(feedId: Long): Flow<List<EpisodeEntity>> = episodes.observeForFeed(feedId)
    fun observeEpisode(id: Long): Flow<EpisodeEntity?> = episodes.observe(id)

    suspend fun subscribe(input: String): SubscribeResult {
        val url = normalizeFeedUrl(input) ?: return SubscribeResult.Failed("Enter a feed URL")
        feeds.findByUrl(url)?.let { return SubscribeResult.AlreadySubscribed(it.id) }
        val fetched = try {
            fetcher.fetchIfChanged(url, null, null) ?: return SubscribeResult.Failed("The server sent no feed")
        } catch (e: FeedFetchException) {
            return SubscribeResult.Failed(e.message ?: "Couldn't load the feed")
        } catch (e: FeedParseException) {
            return SubscribeResult.Failed(e.message ?: "That isn't a podcast feed")
        }
        val finalUrl = fetched.resolvedUrl ?: url
        if (finalUrl != url) {
            feeds.findByUrl(finalUrl)?.let { return SubscribeResult.AlreadySubscribed(it.id) }
        }
        val parsed = fetched.feed
        val feedId = db.withTransaction {
            val defaults = newFeedDefaults()
            val id = feeds.insert(
                defaults.applyTo(parsed.toEntity(finalUrl, now()))
                    .copy(etag = fetched.etag, lastModified = fetched.lastModified),
            )
            // First subscribe: only the newest episode goes to the inbox (AntennaPod behaviour),
            // and none when new podcasts start with auto-add to inbox off.
            val newestGuid = parsed.episodes.maxByOrNull { it.pubDate ?: Long.MIN_VALUE }?.guid
                ?.takeIf { defaults.autoAddToInbox }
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

    /** Returns the titles of the new episodes. Records (or clears) the podcast's refresh error. */
    private suspend fun refreshFeed(feedId: Long): List<String> {
        val feed = feeds.get(feedId) ?: return emptyList()
        val fetched = try {
            fetcher.fetchIfChanged(feed.url, feed.etag, feed.lastModified)
        } catch (e: FeedFetchException) {
            feeds.setRefreshError(feedId, e.message ?: "Couldn't load the feed")
            throw e
        } catch (e: FeedParseException) {
            feeds.setRefreshError(feedId, e.message ?: "That isn't a podcast feed")
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: RuntimeException) {
            feeds.setRefreshError(feedId, "Couldn't read the feed")
            throw FeedParseException("Couldn't read the feed", e)
        }
        if (fetched == null) {
            feeds.touch(feedId, now()) // 304 Not Modified: nothing to parse
            return emptyList()
        }
        val parsed = fetched.feed
        val newIds = mutableListOf<Long>()
        val titles = db.withTransaction {
            // Re-read: settings or a rename may have been saved while the fetch ran.
            val current = feeds.get(feedId) ?: return@withTransaction emptyList()
            val nextUrl = fetched.resolvedUrl?.takeIf { candidate ->
                candidate != current.url && feeds.findByUrl(candidate) == null
            } ?: current.url
            // Keep per-podcast settings; take the feed's new metadata and validators.
            feeds.update(
                current.copy(
                    url = nextUrl,
                    title = current.customTitle ?: parsed.title,
                    feedTitle = if (current.customTitle != null) parsed.title else null,
                    author = parsed.author,
                    description = parsed.description,
                    imageUrl = parsed.imageUrl,
                    link = parsed.link,
                    lastRefreshed = now(),
                    lastRefreshError = null,
                    etag = fetched.etag,
                    lastModified = fetched.lastModified,
                ),
            )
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
                        stateUpdatedAt = old.stateUpdatedAt,
                        playedAtPosition = old.playedAtPosition,
                        playedFromQueueId = old.playedFromQueueId,
                        downloadState = old.downloadState,
                        downloadPath = old.downloadPath,
                        downloadProgress = old.downloadProgress,
                        downloadedAt = old.downloadedAt,
                        // Feeds often omit durations the player has since measured.
                        duration = if (p.durationMs > 0) p.durationMs else old.duration,
                    )
                },
            )
            val freshState = if (current.autoAddToInbox) EpisodeState.NEW else EpisodeState.UNPLAYED
            episodes.insertAll(fresh.map { it.toEntity(feedId, freshState) })
            val freshGuids = fresh.map { it.guid }.toSet()
            episodes.getForFeed(feedId).filter { it.guid in freshGuids }.mapTo(newIds) { it.id }
            fresh.map { it.title }
        }
        if (newIds.isNotEmpty()) onNewEpisodes(feeds.get(feedId) ?: feed, newIds)
        return titles
    }

    suspend fun updateFeedSettings(feedId: Long, speed: Float?, skipIntro: Int, skipEnding: Int, autoDownload: Boolean) =
        feeds.updateSettings(feedId, speed, skipIntro.coerceAtLeast(0), skipEnding.coerceAtLeast(0), autoDownload)

    suspend fun setUpdatePrefs(
        feedId: Long,
        keepUpdated: Boolean,
        notifyNewEpisodes: Boolean,
        autoAddToInbox: Boolean = true,
    ) = feeds.updateUpdatePrefs(feedId, keepUpdated, notifyNewEpisodes, autoAddToInbox)

    /** Renames the podcast; a blank [name] goes back to the feed's own title. */
    suspend fun rename(feedId: Long, name: String?) = db.withTransaction {
        val feed = feeds.get(feedId) ?: return@withTransaction
        val custom = name?.trim()?.takeIf { it.isNotEmpty() }
        if (custom == feed.customTitle) return@withTransaction
        val own = if (feed.customTitle != null) feed.feedTitle ?: feed.title else feed.title
        if (custom != null) feeds.setTitle(feedId, custom, own, custom) else feeds.setTitle(feedId, null, null, own)
    }

    /** Runs [block] as one database transaction. */
    suspend fun <T> inTransaction(block: suspend () -> T): T = db.withTransaction { block() }

    suspend fun setFeedSpeed(feedId: Long, speed: Float?) = feeds.setSpeed(feedId, speed)

    suspend fun updateListPreferences(feedId: Long, sort: String, filter: String) =
        feeds.updateListPreferences(feedId, sort, filter)

    suspend fun updateFeedUrl(feedId: Long, input: String): FeedUrlUpdateResult = db.withTransaction {
        val normalized = normalizeFeedUrl(input)?.takeIf { it.toHttpUrlOrNull() != null }
            ?: return@withTransaction FeedUrlUpdateResult.Invalid
        val current = feeds.get(feedId) ?: return@withTransaction FeedUrlUpdateResult.Unchanged
        if (normalized == current.url) return@withTransaction FeedUrlUpdateResult.Unchanged
        val existing = feeds.findByUrl(normalized)
        if (existing != null && existing.id != feedId) {
            return@withTransaction FeedUrlUpdateResult.Duplicate(existing.title)
        }
        feeds.updateUrl(feedId, normalized)
        FeedUrlUpdateResult.Updated(normalized)
    }

    suspend fun getFeeds(ids: Collection<Long>): List<FeedEntity> = ids.mapNotNull { feeds.get(it) }

    /** Unsubscribes from several podcasts (multi-select). */
    suspend fun unsubscribeAll(feedIds: Collection<Long>) = feedIds.forEach { unsubscribe(it) }

    fun observeHistory() = episodes.observeHistory()
    suspend fun clearHistory() = episodes.clearHistory()
    fun searchFeeds(query: String) = feeds.search(query)
    fun searchEpisodes(query: String) = episodes.search(query)

    suspend fun refreshAll(): RefreshSummary {
        val added = mutableListOf<String>()
        val notify = mutableListOf<String>()
        val failed = mutableListOf<String>()
        for (feed in feeds.getAll().filter { it.keepUpdated }) {
            try {
                val titles = refreshFeed(feed.id)
                added += titles
                if (feed.notifyNewEpisodes) notify += titles
            } catch (e: FeedFetchException) {
                failed += feed.title
            } catch (e: FeedParseException) {
                failed += feed.title
            }
        }
        return RefreshSummary(added, failed, notify)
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

    /** Playing takes an episode out of the inbox; a played one (skipped by mistake, say) is unplayed again. */
    suspend fun onPlaybackStarted(episodeId: Long) = episodes.leaveInboxOrUnmarkPlayed(episodeId, now())

    suspend fun setPlayed(episodeId: Long, played: Boolean) =
        episodes.setPlayedState(episodeId, if (played) EpisodeState.PLAYED else EpisodeState.UNPLAYED, now())

    /**
     * The player moved on from an episode (finished, nearly finished or skipped): played, and for
     * "Put back" the position it was at ([positionMs], 0 when it finished) and the queue it played
     * from ([queueId], or the queue it is in when null). With [keepPosition] (a skip) the episode
     * keeps [positionMs] as its playback position; otherwise the position goes back to 0.
     */
    suspend fun markPlayedByPlayer(episodeId: Long, positionMs: Long, queueId: Long?, keepPosition: Boolean = false) =
        episodes.markPlayedFrom(episodeId, now(), positionMs.coerceAtLeast(0), queueId, keepPosition)

    /** What [undoPlayed] needs to restore an episode marked as played. */
    data class PlayedChange(
        val episodeId: Long,
        val previousState: EpisodeState,
        val previousPosition: Long,
        val previousLastPlayed: Long,
        val changedAt: Long,
    )

    suspend fun markPlayed(episodeId: Long): PlayedChange? = db.withTransaction {
        val before = episodes.get(episodeId)?.takeIf { it.state != EpisodeState.PLAYED }
            ?: return@withTransaction null
        val at = now()
        episodes.setPlayedState(episodeId, EpisodeState.PLAYED, at)
        PlayedChange(episodeId, before.state, before.position, before.lastPlayed, at)
    }

    /**
     * Rewinds [episodeId] to the start, marking it unplayed if it was played.
     * Returns what [undoResetPosition] needs, or null when there was nothing to reset.
     */
    suspend fun resetPosition(episodeId: Long): PlayedChange? = db.withTransaction {
        val before = episodes.get(episodeId)
            ?.takeIf { it.position > 0 || it.state == EpisodeState.PLAYED }
            ?: return@withTransaction null
        val at = now()
        episodes.resetPosition(episodeId, at)
        PlayedChange(episodeId, before.state, before.position, before.lastPlayed, at)
    }

    suspend fun undoResetPosition(change: PlayedChange) = episodes.undoResetPosition(
        id = change.episodeId,
        state = change.previousState,
        position = change.previousPosition,
        changedAt = change.changedAt,
        now = now(),
    )

    suspend fun undoPlayed(change: PlayedChange) = episodes.undoStateChange(
        id = change.episodeId,
        state = change.previousState,
        position = change.previousPosition,
        lastPlayed = change.previousLastPlayed,
        changedAt = change.changedAt,
        now = now(),
    )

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
