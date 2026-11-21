package com.podlistener.data.backup

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.room.withTransaction
import com.podlistener.data.db.AppDatabase
import com.podlistener.data.db.EpisodeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream

/**
 * PodListener's own backup: a copy of the app's SQLite database (podcasts, settings, tags,
 * episodes with their state, queues, history). Downloaded files aren't included. Restoring goes
 * through [BackupImporter] like an AntennaPod export, so it can merge into the library or replace it.
 */
object PodListenerBackup {
    private const val NOT_A_BACKUP = "That isn't a PodListener backup"
    private val REQUIRED_TABLES = setOf("feed", "episode", "room_master_table")

    data class ExportStats(val podcasts: Int, val episodes: Int, val queues: Int, val tags: Int)

    /**
     * Writes a consistent snapshot to [out] (which the caller closes); returns the number of
     * podcasts in it.
     */
    suspend fun export(db: AppDatabase, cacheDir: File, out: OutputStream): Int =
        exportWithStats(db, cacheDir, out).podcasts

    suspend fun exportWithStats(db: AppDatabase, cacheDir: File, out: OutputStream): ExportStats = withContext(Dispatchers.IO) {
        val dir = File.createTempFile("backup-export", "", cacheDir).let { f -> f.delete(); f.mkdirs(); f }
        try {
            val copy = File(dir, "podlistener.db")
            // Copy the file and its write-ahead log while holding the write lock: together they
            // are exactly the committed state. (Brief: the database is a few MB without downloads.)
            db.withTransaction {
                val path = db.openHelper.writableDatabase.path
                if (path == null || path == ":memory:") throw BackupException("The library isn't stored in a file")
                File(path).copyTo(copy)
                File("$path-wal").takeIf { it.exists() }?.copyTo(File("${copy.path}-wal"))
            }
            try {
                // Opening the copy folds the log into it; then it's a single plain SQLite file.
                val stats = SQLiteDatabase.openDatabase(copy.path, null, SQLiteDatabase.OPEN_READWRITE).use { s ->
                    val mode = s.rawQuery("PRAGMA journal_mode = DELETE", null).use { if (it.moveToFirst()) it.getString(0) else null }
                    if (!mode.equals("delete", ignoreCase = true)) throw BackupException("Couldn't finish the backup file")
                    fun countTable(table: String): Int =
                        s.rawQuery("SELECT COUNT(*) FROM `$table`", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
                    ExportStats(
                        podcasts = countTable("feed"),
                        episodes = countTable("episode"),
                        queues = countTable("queue"),
                        tags = countTable("tag"),
                    )
                }
                copy.inputStream().use { it.copyTo(out) }
                out.flush()
                stats
            } catch (e: SQLiteException) {
                throw BackupException("Couldn't write the backup: ${e.message}", e)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    fun read(file: File): LibraryBackup = SqliteBackupFile.open(file, NOT_A_BACKUP).use { f ->
        if (!f.tables.containsAll(REQUIRED_TABLES)) throw BackupException(NOT_A_BACKUP)
        try {
            read(f)
        } catch (e: SQLiteException) {
            throw BackupException("Couldn't read the backup: ${e.message}", e)
        }
    }

    private fun read(f: SqliteBackupFile): LibraryBackup {
        val hasTagSort = "tag" in f.tables && "sortIndex" in f.columns("tag")
        val tags: Map<Long, List<String>> = if ("tag" in f.tables && "feed_tag" in f.tables) {
            val orderBy = if (hasTagSort) "t.sortIndex, t.name COLLATE NOCASE, t.id" else "t.name COLLATE NOCASE, t.id"
            f.query("SELECT ft.feedId, t.name FROM feed_tag ft JOIN tag t ON t.id = ft.tagId ORDER BY $orderBy") {
                it.getLong(0) to it.getString(1)
            }.groupBy({ it.first }, { it.second })
        } else {
            emptyMap()
        }
        val tagOrder: List<String> = if (hasTagSort) {
            val hasCustomOrder = f.query("SELECT 1 FROM tag WHERE sortIndex > 0 LIMIT 1") { true }.isNotEmpty()
            if (hasCustomOrder) {
                f.query("SELECT name FROM tag ORDER BY sortIndex, name COLLATE NOCASE, id") { it.getString(0) }
            } else {
                emptyList()
            }
        } else {
            emptyList()
        }
        val episodeCols = f.select(
            "e", "episode", "id", "feedId", "guid", "title", "description", "pubDate", "duration", "mediaUrl",
            "mediaType", "mediaSize", "imageUrl", "link", "state", "position", "lastPlayed",
        )
        val episodes = f.query("SELECT $episodeCols FROM episode e") { c ->
            c.long("feedId") to BackupEpisode(
                key = c.long("id"),
                guid = c.string("guid"),
                title = c.string("title"),
                mediaUrl = c.string("mediaUrl"),
                state = c.string("state")?.let { s -> EpisodeState.entries.firstOrNull { it.name == s } } ?: EpisodeState.UNPLAYED,
                position = c.long("position").coerceAtLeast(0),
                lastPlayed = c.long("lastPlayed"),
                details = EpisodeDetails(
                    description = c.string("description"),
                    pubDate = c.longOrNull("pubDate"),
                    duration = c.long("duration"),
                    mediaType = c.string("mediaType"),
                    mediaSize = c.long("mediaSize"),
                    imageUrl = c.string("imageUrl"),
                    link = c.string("link"),
                ),
            )
        }.groupBy({ it.first }, { it.second })
        val feedCols = f.select(
            "f", "feed", "id", "url", "title", "author", "description", "imageUrl", "link", "playbackSpeed",
            "skipIntroSeconds", "skipEndingSeconds", "autoDownload", "customTitle", "feedTitle", "keepUpdated",
            "notifyNewEpisodes", "autoAddToInbox", "episodeSort", "episodeFilter",
        )
        val feeds = f.query("SELECT $feedCols FROM feed f") { c ->
            val id = c.long("id")
            val custom = c.string("customTitle")?.trim()?.takeIf { it.isNotEmpty() }
            val shown = c.string("title").orEmpty()
            BackupFeed(
                key = id,
                url = c.string("url").orEmpty(),
                // While renamed, the feed's own title is kept in feedTitle.
                title = if (custom != null) c.string("feedTitle") ?: shown else shown,
                customTitle = custom,
                author = c.string("author"),
                description = c.string("description"),
                imageUrl = c.string("imageUrl"),
                link = c.string("link"),
                playbackSpeed = c.double("playbackSpeed")?.let(BackupMapping::speed),
                skipIntroSeconds = c.int("skipIntroSeconds", 0).coerceAtLeast(0),
                skipEndingSeconds = c.int("skipEndingSeconds", 0).coerceAtLeast(0),
                autoDownload = c.int("autoDownload", 0) != 0,
                keepUpdated = c.int("keepUpdated", 1) != 0,
                notifyNewEpisodes = c.int("notifyNewEpisodes", 1) != 0,
                autoAddToInbox = c.int("autoAddToInbox", 1) != 0,
                tags = tags[id].orEmpty(),
                episodes = episodes[id].orEmpty(),
                episodeSort = c.string("episodeSort")?.takeIf { it.isNotBlank() } ?: "DATE_DESC",
                episodeFilter = c.string("episodeFilter").orEmpty(),
            )
        }.filter { it.url.isNotBlank() }
        val queues = if ("queue" in f.tables && "queue_item" in f.tables) {
            val items = f.query("SELECT queueId, episodeId FROM queue_item ORDER BY queueId, position") {
                it.getLong(0) to it.getLong(1)
            }.groupBy({ it.first }, { it.second })
            f.query("SELECT id, name FROM queue ORDER BY sortIndex, id") { c ->
                val id = c.getLong(0)
                BackupQueue(c.getString(1), isDefault = id == AppDatabase.DEFAULT_QUEUE_ID, episodeKeys = items[id].orEmpty())
            }
        } else {
            emptyList()
        }
        return LibraryBackup(BackupSource.PODLISTENER, feeds, skippedFeeds = 0, queues = queues, tagOrder = tagOrder)
    }
}
