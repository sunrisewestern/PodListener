package com.podlistener.wear.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * The watch's copy of the phone's queued episodes. [id] is the phone's episode id (see
 * [WatchMetaEntity.libraryEpoch]); [state] is a [com.podlistener.sync.SyncEpisodeState] name.
 */
@Entity(tableName = "episode")
data class WatchEpisodeEntity(
    @PrimaryKey val id: Long,
    val title: String,
    val podcastTitle: String,
    val artworkUrl: String?,
    val mediaUrl: String,
    val mediaType: String?,
    val duration: Long,
    val pubDate: Long?,
    val position: Long,
    val lastPlayed: Long,
    val state: String,
    val stateUpdatedAt: Long,
    val speed: Float?,
    val skipIntroSeconds: Int,
    val skipEndingSeconds: Int,
)

@Entity(tableName = "queue")
data class WatchQueueEntity(
    @PrimaryKey val id: Long,
    val name: String,
    val sortIndex: Int,
    val reorderedAt: Long,
)

@Entity(
    tableName = "queue_item",
    primaryKeys = ["queueId", "episodeId"],
    foreignKeys = [
        ForeignKey(entity = WatchQueueEntity::class, parentColumns = ["id"], childColumns = ["queueId"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = WatchEpisodeEntity::class, parentColumns = ["id"], childColumns = ["episodeId"], onDelete = ForeignKey.CASCADE),
    ],
    indices = [Index("episodeId")],
)
data class WatchQueueItemEntity(
    val queueId: Long,
    val episodeId: Long,
    val position: Int,
    val addedAt: Long,
)

/** One row (id 1): which library this is a copy of, the watch's active queue and the phone's settings. */
@Entity(tableName = "meta")
data class WatchMetaEntity(
    @PrimaryKey val id: Long = 1,
    val libraryEpoch: String,
    /** [com.podlistener.sync.WearSnapshot.seq] of the snapshot applied last; lower ones are ignored. */
    val snapshotSeq: Long,
    /** Phone clock minus watch clock when that snapshot arrived (ms), to stamp watch edits in phone time. */
    val phoneClockOffset: Long,
    /** Watch clock time the last snapshot arrived. */
    val receivedAt: Long,
    val activeQueueId: Long,
    val activeQueueUpdatedAt: Long,
    val nowPlayingEpisodeId: Long?,
    val defaultSpeed: Float,
    val removeFinishedFromQueue: Boolean,
    val nearEndSeconds: Int,
    val deleteDownloadAfterPlayed: Boolean,
)

data class WatchQueueWithCount(val id: Long, val name: String, val size: Int)

data class WatchQueueEpisode(
    @Embedded val episode: WatchEpisodeEntity,
    val queuePosition: Int,
)

@Dao
interface WatchEpisodeDao {
    @Upsert
    suspend fun upsert(episodes: List<WatchEpisodeEntity>)

    @Query("SELECT id FROM episode")
    suspend fun ids(): List<Long>

    @Query("DELETE FROM episode WHERE id IN (:ids)")
    suspend fun delete(ids: List<Long>)

    @Query("DELETE FROM episode")
    suspend fun deleteAll()

    @Query("SELECT * FROM episode WHERE id = :id")
    fun observe(id: Long): Flow<WatchEpisodeEntity?>
}

@Dao
interface WatchQueueDao {
    @Upsert
    suspend fun upsert(queues: List<WatchQueueEntity>)

    @Query("SELECT id FROM queue")
    suspend fun ids(): List<Long>


    @Query("DELETE FROM queue WHERE id IN (:ids)")
    suspend fun delete(ids: List<Long>)

    @Query("DELETE FROM queue")
    suspend fun deleteAll()

    @Query("DELETE FROM queue_item")
    suspend fun clearItems()

    @Insert
    suspend fun insertItems(items: List<WatchQueueItemEntity>)

    @Query(
        """
        SELECT q.id, q.name, (SELECT COUNT(*) FROM queue_item qi WHERE qi.queueId = q.id) AS size
        FROM queue q ORDER BY q.sortIndex, q.id
        """,
    )
    fun observeQueues(): Flow<List<WatchQueueWithCount>>

    @Query(
        """
        SELECT e.*, qi.position AS queuePosition FROM queue_item qi JOIN episode e ON e.id = qi.episodeId
        WHERE qi.queueId = :queueId ORDER BY qi.position
        """,
    )
    fun observeQueueEpisodes(queueId: Long): Flow<List<WatchQueueEpisode>>
}

@Dao
interface WatchMetaDao {
    @Query("SELECT * FROM meta WHERE id = 1")
    suspend fun get(): WatchMetaEntity?

    @Query("SELECT * FROM meta WHERE id = 1")
    fun observe(): Flow<WatchMetaEntity?>

    @Upsert
    suspend fun upsert(meta: WatchMetaEntity)

    @Query("UPDATE meta SET activeQueueId = :queueId, activeQueueUpdatedAt = :at WHERE id = 1")
    suspend fun setActiveQueue(queueId: Long, at: Long)
}

@Database(
    entities = [WatchEpisodeEntity::class, WatchQueueEntity::class, WatchQueueItemEntity::class, WatchMetaEntity::class],
    version = 1,
    exportSchema = true,
)
abstract class WatchDatabase : RoomDatabase() {
    abstract fun episodeDao(): WatchEpisodeDao
    abstract fun queueDao(): WatchQueueDao
    abstract fun metaDao(): WatchMetaDao

    companion object {
        fun create(context: Context): WatchDatabase =
            Room.databaseBuilder(context, WatchDatabase::class.java, "podlistener-watch.db").build()

        fun inMemory(context: Context): WatchDatabase =
            Room.inMemoryDatabaseBuilder(context, WatchDatabase::class.java).build()
    }
}
