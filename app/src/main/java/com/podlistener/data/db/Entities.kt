package com.podlistener.data.db

import androidx.room.ColumnInfo
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "feed", indices = [Index(value = ["url"], unique = true)])
data class FeedEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val url: String,
    val title: String,
    val author: String? = null,
    val description: String? = null,
    val imageUrl: String? = null,
    val link: String? = null,
    /** Epoch millis of the last successful refresh. */
    val lastRefreshed: Long = 0,
    // Per-podcast settings.
    /** Null = use the global speed. */
    val playbackSpeed: Float? = null,
    @ColumnInfo(defaultValue = "0") val skipIntroSeconds: Int = 0,
    @ColumnInfo(defaultValue = "0") val skipEndingSeconds: Int = 0,
    @ColumnInfo(defaultValue = "0") val autoDownload: Boolean = false,
    /** The user's name for the podcast; while set, refreshes keep [title] equal to it. */
    val customTitle: String? = null,
    /** The feed's own title while [customTitle] is set, so a rename can be undone offline. */
    val feedTitle: String? = null,
    /** False leaves the podcast out of "refresh all" and the background refresh. */
    @ColumnInfo(defaultValue = "1") val keepUpdated: Boolean = true,
    /** Notify about new episodes found by the background refresh. */
    @ColumnInfo(defaultValue = "1") val notifyNewEpisodes: Boolean = true,
    /** Automatically place newly discovered episodes into the inbox (EpisodeState.NEW). */
    @ColumnInfo(defaultValue = "1") val autoAddToInbox: Boolean = true,
    // HTTP validators from the last fetch, for conditional refreshes.
    val etag: String? = null,
    val lastModified: String? = null,
    /** Persisted episode list sort order (EpisodeSort.name). */
    @ColumnInfo(defaultValue = "DATE_DESC") val episodeSort: String = "DATE_DESC",
    /** Persisted episode list filter tokens (EpisodeFilter.encode). */
    @ColumnInfo(defaultValue = "") val episodeFilter: String = "",
    /** Why the most recent refresh failed; null after a successful one. */
    val lastRefreshError: String? = null,
)

/** Where an episode is in the listen lifecycle. NEW means "in the inbox". */
enum class EpisodeState { NEW, UNPLAYED, PLAYED }

enum class DownloadState { NONE, QUEUED, DOWNLOADING, DOWNLOADED, FAILED }

@Entity(
    tableName = "episode",
    foreignKeys = [
        ForeignKey(
            entity = FeedEntity::class,
            parentColumns = ["id"],
            childColumns = ["feedId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["feedId", "guid"], unique = true), Index("pubDate")],
)
data class EpisodeEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val feedId: Long,
    val guid: String,
    val title: String,
    val description: String? = null,
    /** Epoch millis, null when the feed had no parseable date. */
    val pubDate: Long? = null,
    /** Milliseconds, 0 when unknown. */
    val duration: Long = 0,
    val mediaUrl: String,
    val mediaType: String? = null,
    val mediaSize: Long = 0,
    val imageUrl: String? = null,
    val link: String? = null,
    val state: EpisodeState = EpisodeState.UNPLAYED,
    /** Resume position in milliseconds. */
    val position: Long = 0,
    val lastPlayed: Long = 0,
    @ColumnInfo(defaultValue = "NONE") val downloadState: DownloadState = DownloadState.NONE,
    /** Absolute path of the downloaded file, set when [downloadState] is DOWNLOADED. */
    val downloadPath: String? = null,
    /** 0–100, or -1 when the server didn't say how big the file is. */
    @ColumnInfo(defaultValue = "0") val downloadProgress: Int = 0,
    @ColumnInfo(defaultValue = "0") val downloadedAt: Long = 0,
    /** When [state] last changed to or from PLAYED (epoch millis), for merging with the watch. */
    @ColumnInfo(defaultValue = "0") val stateUpdatedAt: Long = 0,
    /** Resume position it had when it was last marked played, so "Put back" can resume there. */
    @ColumnInfo(defaultValue = "0") val playedAtPosition: Long = 0,
    /** Queue it was in when it was last marked played, so "Put back" returns it there; null if none. */
    val playedFromQueueId: Long? = null,
)

/** Subscription row for the grid: feed plus episode counts. */
data class FeedWithCounts(
    val id: Long,
    val title: String,
    val imageUrl: String?,
    @ColumnInfo(name = "unplayedCount") val unplayedCount: Int,
    @ColumnInfo(name = "newCount") val newCount: Int,
    val lastRefreshError: String? = null,
    /** False when the podcast is left out of refreshes. */
    val keepUpdated: Boolean = true,
    /** Publication time of the newest episode, null when there's none with a date. */
    val latestEpisodeAt: Long? = null,
)

@Entity(tableName = "queue")
data class QueueEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val sortIndex: Int = 0,
    /** When items already in the queue were last put in a different order, for merging with the watch. */
    @ColumnInfo(defaultValue = "0") val reorderedAt: Long = 0,
    /** Where adding an episode puts it: a [com.podlistener.settings.QueueLocation] name. */
    @ColumnInfo(defaultValue = "AFTER_CURRENT") val addLocation: String = "AFTER_CURRENT",
)

/** Membership of an episode in a queue; an episode can be in several queues. */
@Entity(
    tableName = "queue_item",
    primaryKeys = ["queueId", "episodeId"],
    foreignKeys = [
        ForeignKey(entity = QueueEntity::class, parentColumns = ["id"], childColumns = ["queueId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = EpisodeEntity::class, parentColumns = ["id"], childColumns = ["episodeId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("episodeId")],
)
data class QueueItemEntity(
    val queueId: Long,
    val episodeId: Long,
    val position: Int,
    /** When the episode was put in this queue (kept across reorders), for merging with the watch. */
    @ColumnInfo(defaultValue = "0") val addedAt: Long = 0,
)

@Entity(tableName = "tag", indices = [Index(value = ["name"], unique = true)])
data class TagEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    @ColumnInfo(defaultValue = "0") val sortIndex: Int = 0,
)

/** Tags label subscriptions (feeds), like AntennaPod. */
@Entity(
    tableName = "feed_tag",
    primaryKeys = ["feedId", "tagId"],
    foreignKeys = [
        ForeignKey(entity = FeedEntity::class, parentColumns = ["id"], childColumns = ["feedId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = TagEntity::class, parentColumns = ["id"], childColumns = ["tagId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("tagId")],
)
data class FeedTagEntity(val feedId: Long, val tagId: Long)

data class QueueWithCount(
    val id: Long,
    val name: String,
    val size: Int,
    val addLocation: String = "AFTER_CURRENT",
)

/** An episode plus the bits of its feed that lists across podcasts (inbox, queues) need. */
data class EpisodeWithFeed(
    @Embedded val episode: EpisodeEntity,
    val feedTitle: String,
    val feedImageUrl: String?,
)

/**
 * One row (id 1) of sync bookkeeping. [libraryEpoch] names this library's id space: the watch
 * mirrors episodes by id and throws its mirror away when the epoch changes. It lives in the
 * database so a restored database brings its own epoch with it.
 */
@Entity(tableName = "sync_meta")
data class SyncMetaEntity(
    @PrimaryKey val id: Long = 1,
    val libraryEpoch: String,
    /** Number of the last snapshot published to the watch; the watch ignores lower numbers. */
    @ColumnInfo(defaultValue = "0") val snapshotSeq: Long = 0,
    /** Hash of the last published snapshot's content, so an unchanged library isn't re-sent. */
    val lastPublishedHash: String? = null,
)

/** A queued episode with the podcast-level bits the watch needs. */
data class SyncEpisodeRow(
    @Embedded val episode: EpisodeEntity,
    val feedTitle: String,
    val feedImageUrl: String?,
    val feedSpeed: Float?,
    val skipIntroSeconds: Int,
    val skipEndingSeconds: Int,
)

/** A watch edit (WatchOp) already applied, so a re-sent one isn't applied twice. */
@Entity(tableName = "processed_wear_op")
data class ProcessedWearOpEntity(
    @PrimaryKey val opId: String,
    val appliedAt: Long,
)
