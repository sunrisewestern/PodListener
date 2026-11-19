package com.podlistener.wear.data

import android.content.Context
import androidx.room.AutoMigration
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

/** The phone's latest [com.podlistener.sync.PhoneNowPlaying] (JSON) and when it arrived (watch clock). */
@Entity(tableName = "phone_now_playing")
data class PhoneNowPlayingEntity(
    @PrimaryKey val id: Long = 1,
    val json: String,
    val receivedAt: Long,
)

/** A watch edit not yet confirmed by the phone ([json] is a [com.podlistener.sync.WatchOp]). */
@Entity(tableName = "outbox")
data class OutboxEntity(
    @PrimaryKey val opId: String,
    val type: String,
    val episodeId: Long?,
    val at: Long,
    val json: String,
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

    @Query("SELECT * FROM episode WHERE id = :id")
    suspend fun get(id: Long): WatchEpisodeEntity?

    @Query("SELECT * FROM episode")
    suspend fun all(): List<WatchEpisodeEntity>

    @Query("UPDATE episode SET state = :state, position = :position, lastPlayed = :lastPlayed, stateUpdatedAt = :stateUpdatedAt WHERE id = :id")
    suspend fun setListenState(id: Long, state: String, position: Long, lastPlayed: Long, stateUpdatedAt: Long)

    @Query("UPDATE episode SET duration = :duration WHERE id = :id AND :duration > 0")
    suspend fun setDuration(id: Long, duration: Long)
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

    @Query("SELECT * FROM queue_item WHERE queueId = :queueId AND episodeId = :episodeId")
    suspend fun item(queueId: Long, episodeId: Long): WatchQueueItemEntity?

    @Query("DELETE FROM queue_item WHERE queueId = :queueId AND episodeId = :episodeId")
    suspend fun removeItem(queueId: Long, episodeId: Long)

    @Query("UPDATE queue_item SET position = (SELECT MIN(position) FROM queue_item WHERE queueId = :queueId) - 1 WHERE queueId = :queueId AND episodeId = :episodeId")
    suspend fun moveItemToTop(queueId: Long, episodeId: Long)

    @Query("SELECT * FROM queue WHERE id = :id")
    suspend fun get(id: Long): WatchQueueEntity?

    @Query("UPDATE queue SET reorderedAt = MAX(reorderedAt, :at) WHERE id = :id")
    suspend fun touchReordered(id: Long, at: Long)

    @Query("SELECT queueId FROM queue_item WHERE episodeId = :episodeId")
    suspend fun queuesContaining(episodeId: Long): List<Long>

    @Query("SELECT episodeId FROM queue_item WHERE queueId = :queueId ORDER BY position")
    suspend fun episodeIds(queueId: Long): List<Long>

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
interface OutboxDao {
    @Insert
    suspend fun insert(op: OutboxEntity)

    @Query("SELECT * FROM outbox ORDER BY at")
    suspend fun all(): List<OutboxEntity>

    @Query("SELECT COUNT(*) FROM outbox")
    fun observeCount(): Flow<Int>

    @Query("DELETE FROM outbox WHERE opId IN (:ids)")
    suspend fun delete(ids: List<String>)

    /** An older unsent position for the same episode is superseded by a new one. */
    @Query("DELETE FROM outbox WHERE type = 'SET_POSITION' AND episodeId = :episodeId")
    suspend fun deletePositions(episodeId: Long)

    @Query("DELETE FROM outbox")
    suspend fun clear()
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

    @Query("UPDATE meta SET phoneClockOffset = :offset WHERE id = 1")
    suspend fun setClockOffset(offset: Long)

    @Upsert
    suspend fun setPhoneNowPlaying(value: PhoneNowPlayingEntity)

    @Query("SELECT * FROM phone_now_playing WHERE id = 1")
    fun observePhoneNowPlaying(): Flow<PhoneNowPlayingEntity?>

    @Query("SELECT * FROM phone_now_playing WHERE id = 1")
    suspend fun getPhoneNowPlaying(): PhoneNowPlayingEntity?

    @Query("DELETE FROM phone_now_playing")
    suspend fun clearPhoneNowPlaying()
}

@Database(
    entities = [
        WatchEpisodeEntity::class, WatchQueueEntity::class, WatchQueueItemEntity::class, WatchMetaEntity::class,
        PhoneNowPlayingEntity::class, OutboxEntity::class,
    ],
    version = 3,
    exportSchema = true,
    autoMigrations = [
        AutoMigration(from = 1, to = 2), // phone_now_playing
        AutoMigration(from = 2, to = 3), // outbox
    ],
)
abstract class WatchDatabase : RoomDatabase() {
    abstract fun episodeDao(): WatchEpisodeDao
    abstract fun queueDao(): WatchQueueDao
    abstract fun metaDao(): WatchMetaDao
    abstract fun outboxDao(): OutboxDao

    companion object {
        fun create(context: Context): WatchDatabase =
            Room.databaseBuilder(context, WatchDatabase::class.java, "podlistener-watch.db").build()

        fun inMemory(context: Context): WatchDatabase =
            Room.inMemoryDatabaseBuilder(context, WatchDatabase::class.java).build()
    }
}
