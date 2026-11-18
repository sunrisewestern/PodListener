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
    // HTTP validators from the last fetch, for conditional refreshes.
    val etag: String? = null,
    val lastModified: String? = null,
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
)

/** Subscription row for the grid: feed plus episode counts. */
data class FeedWithCounts(
    val id: Long,
    val title: String,
    val imageUrl: String?,
    @ColumnInfo(name = "unplayedCount") val unplayedCount: Int,
    @ColumnInfo(name = "newCount") val newCount: Int,
)

@Entity(tableName = "queue")
data class QueueEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val sortIndex: Int = 0,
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
)

@Entity(tableName = "tag", indices = [Index(value = ["name"], unique = true)])
data class TagEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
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

data class QueueWithCount(val id: Long, val name: String, val size: Int)

/** An episode plus the bits of its feed that lists across podcasts (inbox, queues) need. */
data class EpisodeWithFeed(
    @Embedded val episode: EpisodeEntity,
    val feedTitle: String,
    val feedImageUrl: String?,
)
