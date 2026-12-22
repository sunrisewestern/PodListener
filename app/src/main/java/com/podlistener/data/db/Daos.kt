package com.podlistener.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface FeedDao {
    @Query(
        """
        SELECT f.id, f.title, f.imageUrl, f.lastRefreshError, f.keepUpdated,
            (SELECT COUNT(*) FROM episode e WHERE e.feedId = f.id AND e.state != 'PLAYED') AS unplayedCount,
            (SELECT COUNT(*) FROM episode e WHERE e.feedId = f.id AND e.state = 'NEW') AS newCount,
            (SELECT MAX(e.pubDate) FROM episode e WHERE e.feedId = f.id) AS latestEpisodeAt
        FROM feed f
        ORDER BY f.title COLLATE NOCASE
        """,
    )
    fun observeWithCounts(): Flow<List<FeedWithCounts>>

    @Query(
        """
        SELECT f.id, f.title, f.imageUrl, f.lastRefreshError, f.keepUpdated,
            (SELECT COUNT(*) FROM episode e WHERE e.feedId = f.id AND e.state != 'PLAYED') AS unplayedCount,
            (SELECT COUNT(*) FROM episode e WHERE e.feedId = f.id AND e.state = 'NEW') AS newCount,
            (SELECT MAX(e.pubDate) FROM episode e WHERE e.feedId = f.id) AS latestEpisodeAt
        FROM feed f
        WHERE f.id IN (SELECT feedId FROM feed_tag WHERE tagId = :tagId)
        ORDER BY f.title COLLATE NOCASE
        """,
    )
    fun observeWithCountsForTag(tagId: Long): Flow<List<FeedWithCounts>>

    @Query(
        """
        SELECT f.id, f.title, f.imageUrl, f.lastRefreshError, f.keepUpdated,
            (SELECT COUNT(*) FROM episode e WHERE e.feedId = f.id AND e.state != 'PLAYED') AS unplayedCount,
            (SELECT COUNT(*) FROM episode e WHERE e.feedId = f.id AND e.state = 'NEW') AS newCount,
            (SELECT MAX(e.pubDate) FROM episode e WHERE e.feedId = f.id) AS latestEpisodeAt
        FROM feed f
        WHERE f.id NOT IN (SELECT feedId FROM feed_tag)
        ORDER BY f.title COLLATE NOCASE
        """,
    )
    fun observeUntaggedWithCounts(): Flow<List<FeedWithCounts>>

    @Query("SELECT * FROM feed WHERE id = :id")
    fun observe(id: Long): Flow<FeedEntity?>

    @Query("SELECT * FROM feed WHERE id = :id")
    suspend fun get(id: Long): FeedEntity?

    @Query("SELECT * FROM feed WHERE url = :url")
    suspend fun findByUrl(url: String): FeedEntity?

    @Query("SELECT * FROM feed")
    suspend fun getAll(): List<FeedEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(feed: FeedEntity): Long

    @Update
    suspend fun update(feed: FeedEntity)

    @Query("DELETE FROM feed WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("UPDATE feed SET lastRefreshed = :now, lastRefreshError = NULL WHERE id = :id")
    suspend fun touch(id: Long, now: Long)

    @Query("UPDATE feed SET lastRefreshError = :error WHERE id = :id")
    suspend fun setRefreshError(id: Long, error: String?)

    @Query(
        """
        UPDATE feed SET playbackSpeed = :speed, skipIntroSeconds = :skipIntro, skipEndingSeconds = :skipEnding,
            autoDownload = :autoDownload WHERE id = :id
        """,
    )
    suspend fun updateSettings(id: Long, speed: Float?, skipIntro: Int, skipEnding: Int, autoDownload: Boolean)

    @Query("UPDATE feed SET keepUpdated = :keepUpdated, notifyNewEpisodes = :notify, autoAddToInbox = :autoAddToInbox WHERE id = :id")
    suspend fun updateUpdatePrefs(id: Long, keepUpdated: Boolean, notify: Boolean, autoAddToInbox: Boolean = true)

    @Query("UPDATE feed SET customTitle = :customTitle, feedTitle = :feedTitle, title = :title WHERE id = :id")
    suspend fun setTitle(id: Long, customTitle: String?, feedTitle: String?, title: String)

    @Query("UPDATE feed SET playbackSpeed = :speed WHERE id = :id")
    suspend fun setSpeed(id: Long, speed: Float?)

    @Query("UPDATE feed SET episodeSort = :sort, episodeFilter = :filter WHERE id = :id")
    suspend fun updateListPreferences(id: Long, sort: String, filter: String)

    @Query("UPDATE feed SET url = :url, etag = NULL, lastModified = NULL, lastRefreshError = NULL WHERE id = :id")
    suspend fun updateUrl(id: Long, url: String)

    @Query(
        """
        SELECT * FROM feed WHERE title LIKE '%' || :q || '%' OR author LIKE '%' || :q || '%'
        ORDER BY title COLLATE NOCASE LIMIT 20
        """,
    )
    fun search(q: String): Flow<List<FeedEntity>>
}

@Dao
interface EpisodeDao {
    @Query("SELECT * FROM episode WHERE feedId = :feedId ORDER BY pubDate IS NULL, pubDate DESC, id DESC")
    fun observeForFeed(feedId: Long): Flow<List<EpisodeEntity>>

    @Query("SELECT * FROM episode WHERE feedId = :feedId")
    suspend fun getForFeed(feedId: Long): List<EpisodeEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAll(episodes: List<EpisodeEntity>)

    @Update
    suspend fun updateAll(episodes: List<EpisodeEntity>)

    @Query("UPDATE episode SET state = :state WHERE id = :id")
    suspend fun setState(id: Long, state: EpisodeState)

    @Query("SELECT * FROM episode WHERE id = :id")
    suspend fun get(id: Long): EpisodeEntity?

    @Query("SELECT * FROM episode WHERE id = :id")
    fun observe(id: Long): Flow<EpisodeEntity?>

    /** The player knows the real duration; keep the feed's value only when the player has none. */
    @Query(
        """
        UPDATE episode SET position = :position, lastPlayed = :now,
            duration = CASE WHEN :duration > 0 THEN :duration ELSE duration END
        WHERE id = :id
        """,
    )
    suspend fun savePosition(id: Long, position: Long, duration: Long, now: Long)

    /** Starting playback takes an episode out of the inbox. */
    @Query("UPDATE episode SET state = 'UNPLAYED', lastPlayed = :now WHERE id = :id AND state = 'NEW'")
    suspend fun leaveInbox(id: Long, now: Long)

    /**
     * Playing or queueing an episode takes it out of the inbox, and a played one is unplayed again
     * (it would otherwise sit greyed out in the queue, and the queue would pass over it).
     */
    @Query(
        """
        UPDATE episode SET
            lastPlayed = CASE WHEN state = 'NEW' THEN :now ELSE lastPlayed END,
            stateUpdatedAt = CASE WHEN state = 'PLAYED' THEN :now ELSE stateUpdatedAt END,
            state = 'UNPLAYED'
        WHERE id = :id AND state != 'UNPLAYED'
        """,
    )
    suspend fun leaveInboxOrUnmarkPlayed(id: Long, now: Long)

    @Query(
        """
        SELECT e.*, f.title AS feedTitle, f.imageUrl AS feedImageUrl FROM episode e
        JOIN feed f ON f.id = e.feedId
        WHERE e.state = 'NEW'
        ORDER BY e.pubDate IS NULL, e.pubDate DESC, e.id DESC
        """,
    )
    fun observeInbox(): Flow<List<EpisodeWithFeed>>

    @Query("SELECT COUNT(*) FROM episode WHERE state = 'NEW'")
    fun observeInboxCount(): Flow<Int>

    @Query("UPDATE episode SET state = 'UNPLAYED' WHERE state = 'NEW'")
    suspend fun clearInbox()

    /**
     * Undo for "remove from inbox": back to NEW with the history timestamp it had before, but only
     * if nothing touched it since it left at [removedAt] (playing it updates lastPlayed).
     */
    @Query(
        """
        UPDATE episode SET state = 'NEW', lastPlayed = :lastPlayed
        WHERE id = :id AND state = 'UNPLAYED' AND lastPlayed = :removedAt
        """,
    )
    suspend fun returnToInbox(id: Long, lastPlayed: Long, removedAt: Long)

    @Query(
        """
        SELECT e.*, f.title AS feedTitle, f.imageUrl AS feedImageUrl FROM episode e
        JOIN feed f ON f.id = e.feedId
        WHERE e.downloadState != 'NONE'
        ORDER BY CASE e.downloadState WHEN 'DOWNLOADING' THEN 0 WHEN 'QUEUED' THEN 1 WHEN 'FAILED' THEN 2 ELSE 3 END,
            e.downloadedAt DESC, e.id DESC
        """,
    )
    fun observeDownloads(): Flow<List<EpisodeWithFeed>>

    @Query("UPDATE episode SET downloadState = :state, downloadProgress = :progress WHERE id = :id")
    suspend fun setDownloadState(id: Long, state: DownloadState, progress: Int)

    /** [setDownloadState] for the worker: a download the user cancelled meanwhile stays cancelled. */
    @Query(
        "UPDATE episode SET downloadState = :state, downloadProgress = :progress WHERE id = :id AND downloadState != 'NONE'",
    )
    suspend fun updateDownload(id: Long, state: DownloadState, progress: Int)

    /** A running download was paused by the system: it waits again. Leaves a cancelled one alone. */
    @Query("UPDATE episode SET downloadState = 'QUEUED', downloadProgress = 0 WHERE id = :id AND downloadState = 'DOWNLOADING'")
    suspend fun requeueDownload(id: Long)

    @Query(
        """
        UPDATE episode SET downloadState = 'DOWNLOADED', downloadPath = :path, downloadProgress = 100,
            downloadedAt = :now WHERE id = :id
        """,
    )
    suspend fun markDownloaded(id: Long, path: String, now: Long)

    @Query("UPDATE episode SET downloadState = 'NONE', downloadPath = NULL, downloadProgress = 0 WHERE id = :id")
    suspend fun clearDownload(id: Long)

    @Query("SELECT downloadPath FROM episode WHERE feedId = :feedId AND downloadPath IS NOT NULL")
    suspend fun downloadPathsForFeed(feedId: Long): List<String>

    @Query(
        """
        SELECT e.*, f.title AS feedTitle, f.imageUrl AS feedImageUrl FROM episode e
        JOIN feed f ON f.id = e.feedId
        WHERE e.lastPlayed > 0
        ORDER BY e.lastPlayed DESC LIMIT 100
        """,
    )
    fun observeHistory(): Flow<List<EpisodeWithFeed>>

    @Query("UPDATE episode SET lastPlayed = 0")
    suspend fun clearHistory()

    @Query(
        """
        SELECT e.*, f.title AS feedTitle, f.imageUrl AS feedImageUrl FROM episode e
        JOIN feed f ON f.id = e.feedId
        WHERE e.title LIKE '%' || :q || '%' OR e.description LIKE '%' || :q || '%'
        ORDER BY e.title LIKE '%' || :q || '%' DESC, e.pubDate DESC LIMIT 100
        """,
    )
    fun search(q: String): Flow<List<EpisodeWithFeed>>

    @Query("SELECT downloadPath FROM episode WHERE downloadState = 'DOWNLOADED' AND downloadPath IS NOT NULL")
    fun observeDownloadedPaths(): Flow<List<String>>

    @Query("SELECT id FROM episode WHERE downloadState = 'DOWNLOADED'")
    suspend fun downloadedIds(): List<Long>

    /**
     * Writes a listening state merged from a watch edit. Played with a kept position: that is where
     * "Put back" resumes (the phone's own position can be older).
     */
    @Query(
        """
        UPDATE episode SET
            playedAtPosition = CASE WHEN :state = 'PLAYED' AND state != 'PLAYED'
                THEN (CASE WHEN :position > 0 THEN :position ELSE position END) ELSE playedAtPosition END,
            playedFromQueueId = CASE WHEN :state = 'PLAYED' AND state != 'PLAYED' THEN (
                SELECT qi.queueId FROM queue_item qi JOIN queue q ON q.id = qi.queueId
                WHERE qi.episodeId = :id ORDER BY q.sortIndex, q.id LIMIT 1
            ) ELSE playedFromQueueId END,
            state = :state, position = :position, lastPlayed = :lastPlayed,
            stateUpdatedAt = :stateUpdatedAt WHERE id = :id
        """,
    )
    suspend fun setListenState(id: Long, state: EpisodeState, position: Long, lastPlayed: Long, stateUpdatedAt: Long)

    /**
     * Marking played keeps the resume position; marking unplayed resets it to 0. Marking played also
     * keeps the old position and queue in playedAtPosition/playedFromQueueId for "Put back".
     */
    @Query(
        """
        UPDATE episode SET
            playedAtPosition = CASE WHEN :state = 'PLAYED' AND state != 'PLAYED' THEN position ELSE playedAtPosition END,
            playedFromQueueId = CASE WHEN :state = 'PLAYED' AND state != 'PLAYED' THEN (
                SELECT qi.queueId FROM queue_item qi JOIN queue q ON q.id = qi.queueId
                WHERE qi.episodeId = :id ORDER BY q.sortIndex, q.id LIMIT 1
            ) ELSE playedFromQueueId END,
            state = :state, position = CASE WHEN :state = 'PLAYED' THEN position ELSE 0 END,
            lastPlayed = CASE WHEN :state = 'PLAYED' THEN :now ELSE lastPlayed END,
            stateUpdatedAt = :now
        WHERE id = :id
        """,
    )
    suspend fun setPlayedState(id: Long, state: EpisodeState, now: Long)

    /** Rewinds to the start; a played episode becomes unplayed again (new/unplayed keep their state). */
    @Query(
        """
        UPDATE episode SET position = 0,
            state = CASE WHEN state = 'PLAYED' THEN 'UNPLAYED' ELSE state END,
            stateUpdatedAt = :now
        WHERE id = :id
        """,
    )
    suspend fun resetPosition(id: Long, now: Long)

    /** Undo for "reset playback position": restores state and position unless modified since. */
    @Query(
        """
        UPDATE episode SET state = :state, position = :position, stateUpdatedAt = :now
        WHERE id = :id AND position = 0 AND stateUpdatedAt = :changedAt
        """,
    )
    suspend fun undoResetPosition(id: Long, state: EpisodeState, position: Long, changedAt: Long, now: Long)

    /**
     * Played by the player: like [setPlayedState], with the position and queue it knows.
     * With [keepPosition] (a skip) the playback position stays at [playedAtPosition] instead of 0.
     */
    @Query(
        """
        UPDATE episode SET
            playedAtPosition = CASE WHEN state != 'PLAYED' THEN :playedAtPosition ELSE playedAtPosition END,
            playedFromQueueId = CASE WHEN state != 'PLAYED' THEN COALESCE(:fromQueueId, (
                SELECT qi.queueId FROM queue_item qi JOIN queue q ON q.id = qi.queueId
                WHERE qi.episodeId = :id ORDER BY q.sortIndex, q.id LIMIT 1
            )) ELSE playedFromQueueId END,
            state = 'PLAYED', position = CASE WHEN :keepPosition THEN :playedAtPosition ELSE 0 END,
            lastPlayed = :now, stateUpdatedAt = :now
        WHERE id = :id
        """,
    )
    suspend fun markPlayedFrom(id: Long, now: Long, playedAtPosition: Long, fromQueueId: Long?, keepPosition: Boolean)

    /** "Put back": a played episode is unplayed again at [position]. Returns 1 if it was played. */
    @Query(
        """
        UPDATE episode SET state = 'UNPLAYED', position = :position, stateUpdatedAt = :now
        WHERE id = :id AND state = 'PLAYED'
        """,
    )
    suspend fun unmarkPlayedAt(id: Long, position: Long, now: Long): Int

    /** Undo for "Put back": played again at [restorePosition], unless it was listened to or changed since. */
    @Query(
        """
        UPDATE episode SET state = 'PLAYED', position = :restorePosition, stateUpdatedAt = :now
        WHERE id = :id AND state = 'UNPLAYED' AND position = :position AND stateUpdatedAt = :changedAt
        """,
    )
    suspend fun undoUnmarkPlayed(id: Long, position: Long, restorePosition: Long, changedAt: Long, now: Long): Int

    /**
     * Undo for "mark as played": restores state and history timestamp unless modified since (marking
     * played kept the position, so it must still be [position]).
     */
    @Query(
        """
        UPDATE episode SET state = :state, position = :position, lastPlayed = :lastPlayed,
            stateUpdatedAt = :now
        WHERE id = :id AND state = 'PLAYED' AND position = :position
            AND lastPlayed = :changedAt AND stateUpdatedAt = :changedAt
        """,
    )
    suspend fun undoStateChange(
        id: Long,
        state: EpisodeState,
        position: Long,
        lastPlayed: Long,
        changedAt: Long,
        now: Long,
    )
}

@Dao
interface QueueDao {
    @Query("SELECT * FROM queue ORDER BY sortIndex, id")
    fun observeQueues(): Flow<List<QueueEntity>>

    @Query("SELECT * FROM queue ORDER BY sortIndex, id")
    suspend fun getQueues(): List<QueueEntity>

    @Query(
        """
        SELECT q.id, q.name, (SELECT COUNT(*) FROM queue_item qi WHERE qi.queueId = q.id) AS size, q.addLocation
        FROM queue q ORDER BY q.sortIndex, q.id
        """,
    )
    fun observeQueuesWithCounts(): Flow<List<QueueWithCount>>

    @Query("SELECT * FROM queue WHERE id = :id")
    suspend fun getQueue(id: Long): QueueEntity?

    @Query("SELECT MAX(sortIndex) FROM queue")
    suspend fun maxSortIndex(): Int?

    @Insert
    suspend fun insertQueue(queue: QueueEntity): Long

    @Query("UPDATE queue SET name = :name WHERE id = :id")
    suspend fun rename(id: Long, name: String)

    @Query("UPDATE queue SET addLocation = :location WHERE id = :id")
    suspend fun setAddLocation(id: Long, location: String)

    @Query("UPDATE queue SET addLocation = :location")
    suspend fun setAddLocationForAll(location: String)

    @Query("UPDATE queue SET sortIndex = :sortIndex WHERE id = :id")
    suspend fun setSortIndex(id: Long, sortIndex: Int)

    @Query("DELETE FROM queue WHERE id = :id")
    suspend fun deleteQueue(id: Long)

    /** A named queue other than the default one. */
    @Query("SELECT * FROM queue WHERE name = :name COLLATE NOCASE AND id != 1 ORDER BY id LIMIT 1")
    suspend fun findByName(name: String): QueueEntity?

    @Query("DELETE FROM queue WHERE id != :keepId")
    suspend fun deleteAllExcept(keepId: Long)

    @Query(
        """
        SELECT e.*, f.title AS feedTitle, f.imageUrl AS feedImageUrl FROM queue_item qi
        JOIN episode e ON e.id = qi.episodeId
        JOIN feed f ON f.id = e.feedId
        WHERE qi.queueId = :queueId
        ORDER BY qi.position
        """,
    )
    fun observeQueueEpisodes(queueId: Long): Flow<List<EpisodeWithFeed>>

    @Query("SELECT episodeId FROM queue_item WHERE queueId = :queueId ORDER BY position")
    suspend fun episodeIds(queueId: Long): List<Long>

    @Query("SELECT DISTINCT qi.episodeId FROM queue_item qi JOIN episode e ON e.id = qi.episodeId WHERE e.feedId = :feedId")
    fun observeQueuedEpisodeIdsForFeed(feedId: Long): Flow<List<Long>>

    @Query("SELECT queueId FROM queue_item WHERE episodeId = :episodeId")
    fun observeQueuesContaining(episodeId: Long): Flow<List<Long>>

    @Query("SELECT DISTINCT episodeId FROM queue_item")
    fun observeQueuedEpisodeIds(): Flow<List<Long>>

    @Query("SELECT queueId FROM queue_item WHERE episodeId = :episodeId ORDER BY queueId")
    suspend fun queuesContaining(episodeId: Long): List<Long>

    @Query("SELECT COUNT(*) FROM queue_item WHERE queueId = :queueId AND episodeId = :episodeId")
    suspend fun countMembership(queueId: Long, episodeId: Long): Int

    @Query("DELETE FROM queue_item WHERE queueId = :queueId")
    suspend fun clearItems(queueId: Long)

    @Insert
    suspend fun insertItems(items: List<QueueItemEntity>)

    @Query("SELECT * FROM queue_item WHERE queueId = :queueId ORDER BY position")
    suspend fun items(queueId: Long): List<QueueItemEntity>

    @Query("UPDATE queue SET reorderedAt = :at WHERE id = :id")
    suspend fun setReorderedAt(id: Long, at: Long)

    @Query("SELECT * FROM queue_item ORDER BY queueId, position")
    fun observeAllItems(): Flow<List<QueueItemEntity>>

    /** Every episode that is in at least one queue, for the watch. */
    @Query(
        """
        SELECT e.*, f.title AS feedTitle, f.imageUrl AS feedImageUrl, f.playbackSpeed AS feedSpeed,
            f.skipIntroSeconds, f.skipEndingSeconds
        FROM episode e JOIN feed f ON f.id = e.feedId
        WHERE e.id IN (SELECT episodeId FROM queue_item)
        """,
    )
    fun observeQueuedForSync(): Flow<List<SyncEpisodeRow>>

    @Query(
        """
        SELECT e.*, f.title AS feedTitle, f.imageUrl AS feedImageUrl, f.playbackSpeed AS feedSpeed,
            f.skipIntroSeconds, f.skipEndingSeconds
        FROM episode e JOIN feed f ON f.id = e.feedId WHERE e.id = :id
        """,
    )
    suspend fun syncEpisode(id: Long): SyncEpisodeRow?
}

@Dao
interface SyncMetaDao {
    @Query("SELECT * FROM sync_meta WHERE id = 1")
    fun observe(): Flow<SyncMetaEntity?>

    @Query("SELECT * FROM sync_meta WHERE id = 1")
    suspend fun get(): SyncMetaEntity?

    @Query("UPDATE sync_meta SET libraryEpoch = :epoch WHERE id = 1")
    suspend fun setEpoch(epoch: String)

    @Query("UPDATE sync_meta SET snapshotSeq = :seq, lastPublishedHash = :hash WHERE id = 1")
    suspend fun setPublished(seq: Long, hash: String)

    @Query("SELECT COUNT(*) FROM processed_wear_op WHERE opId = :opId")
    suspend fun countProcessed(opId: String): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun markProcessed(op: ProcessedWearOpEntity)

    @Query("DELETE FROM processed_wear_op WHERE appliedAt < :before")
    suspend fun pruneProcessed(before: Long)
}

@Dao
interface TagDao {
    @Query("SELECT * FROM tag ORDER BY sortIndex, name COLLATE NOCASE, id")
    fun observeTags(): Flow<List<TagEntity>>

    @Query("SELECT * FROM tag ORDER BY sortIndex, name COLLATE NOCASE, id")
    suspend fun getTags(): List<TagEntity>

    @Query("SELECT t.name FROM tag t JOIN feed_tag ft ON ft.tagId = t.id WHERE ft.feedId = :feedId ORDER BY t.sortIndex, t.name COLLATE NOCASE, t.id")
    fun observeTagNamesForFeed(feedId: Long): Flow<List<String>>

    @Query("SELECT t.name FROM tag t JOIN feed_tag ft ON ft.tagId = t.id WHERE ft.feedId = :feedId ORDER BY t.sortIndex, t.name COLLATE NOCASE, t.id")
    suspend fun tagNamesForFeed(feedId: Long): List<String>

    @Query("SELECT MAX(sortIndex) FROM tag")
    suspend fun maxSortIndex(): Int?

    @Query("UPDATE tag SET sortIndex = :sortIndex WHERE id = :id")
    suspend fun setSortIndex(id: Long, sortIndex: Int)

    @Query("SELECT * FROM tag WHERE name = :name COLLATE NOCASE LIMIT 1")
    suspend fun findByName(name: String): TagEntity?

    @Insert
    suspend fun insertTag(tag: TagEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertFeedTags(items: List<FeedTagEntity>)

    @Query("DELETE FROM feed_tag WHERE feedId = :feedId")
    suspend fun clearFeedTags(feedId: Long)

    /** Tags nobody uses any more disappear (they only exist as labels on feeds). */
    @Query("DELETE FROM tag WHERE id NOT IN (SELECT tagId FROM feed_tag)")
    suspend fun deleteUnusedTags()
}
