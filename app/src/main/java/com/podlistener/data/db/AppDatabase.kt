package com.podlistener.data.db

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.sqlite.db.SupportSQLiteDatabase

class Converters {
    @TypeConverter fun stateToString(state: EpisodeState): String = state.name
    @TypeConverter fun stringToState(value: String): EpisodeState = EpisodeState.valueOf(value)
    @TypeConverter fun downloadStateToString(state: DownloadState): String = state.name
    @TypeConverter fun stringToDownloadState(value: String): DownloadState = DownloadState.valueOf(value)
}

@Database(
    entities = [
        FeedEntity::class, EpisodeEntity::class, QueueEntity::class, QueueItemEntity::class,
        TagEntity::class, FeedTagEntity::class, SyncMetaEntity::class,
        ProcessedWearOpEntity::class,
    ],
    version = 14,
    exportSchema = true,
    autoMigrations = [
        AutoMigration(from = 1, to = 2), // queue tables
        AutoMigration(from = 2, to = 3), // download columns
        AutoMigration(from = 3, to = 4), // tags
        AutoMigration(from = 4, to = 5), // per-podcast settings, HTTP validators
        AutoMigration(from = 5, to = 6), // rename, keep updated, new-episode notifications
        AutoMigration(from = 6, to = 7), // watch sync: sync_meta, merge timestamps
        AutoMigration(from = 7, to = 8), // watch edits: processed_wear_op
        AutoMigration(from = 8, to = 9), // per-podcast episode sort and filter
        AutoMigration(from = 9, to = 10), // per-podcast auto-add new episodes to inbox
        AutoMigration(from = 10, to = 11), // tag sort order
        AutoMigration(from = 11, to = 12), // last refresh error per podcast
        AutoMigration(from = 12, to = 13), // per-queue add-to-queue location
        AutoMigration(from = 13, to = 14), // "Put back": position and queue when marked played
    ],
)
@TypeConverters(Converters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun feedDao(): FeedDao
    abstract fun episodeDao(): EpisodeDao
    abstract fun queueDao(): QueueDao
    abstract fun tagDao(): TagDao
    abstract fun syncMetaDao(): SyncMetaDao

    companion object {
        const val DEFAULT_QUEUE_ID = 1L
        const val DEFAULT_QUEUE_NAME = "Up next"

        /**
         * Makes sure the undeletable default queue and the sync_meta row (with a random library
         * epoch) exist, on fresh installs and after migrating.
         */
        private val ensureDefaultQueue = object : RoomDatabase.Callback() {
            override fun onOpen(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "INSERT OR IGNORE INTO queue (id, name, sortIndex) VALUES (?, ?, 0)",
                    arrayOf<Any>(DEFAULT_QUEUE_ID, DEFAULT_QUEUE_NAME),
                )
                db.execSQL("INSERT OR IGNORE INTO sync_meta (id, libraryEpoch) VALUES (1, lower(hex(randomblob(16))))")
            }
        }

        fun create(context: Context, name: String = "podlistener.db"): AppDatabase =
            Room.databaseBuilder(context, AppDatabase::class.java, name)
                .addCallback(ensureDefaultQueue)
                // Only for schema versions without a migration path.
                .fallbackToDestructiveMigration(dropAllTables = true)
                .build()

        fun inMemory(context: Context): AppDatabase =
            Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).addCallback(ensureDefaultQueue).build()
    }
}
