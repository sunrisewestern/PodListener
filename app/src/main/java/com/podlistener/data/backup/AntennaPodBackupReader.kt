package com.podlistener.data.backup

import android.database.sqlite.SQLiteException
import com.podlistener.data.db.EpisodeState
import java.io.File

/** Reads AntennaPod's "Export database" file (plain SQLite) without changing it. */
object AntennaPodBackupReader {
    private const val NOT_AN_EXPORT = "That isn't an AntennaPod database export"
    private val REQUIRED_TABLES = setOf("Feeds", "FeedItems", "FeedMedia", "Queue")

    /** AntennaPod feed states: 0 = subscribed, 1 = not subscribed (preview), 2 = archived. */
    private const val STATE_SUBSCRIBED = 0

    fun read(file: File): LibraryBackup = SqliteBackupFile.open(file, NOT_AN_EXPORT).use { f ->
        if (!f.tables.containsAll(REQUIRED_TABLES)) throw BackupException(NOT_AN_EXPORT)
        try {
            read(f)
        } catch (e: SQLiteException) {
            throw BackupException("Couldn't read the AntennaPod export: ${e.message}", e)
        }
    }

    private class Row(val feed: BackupFeed, val subscribed: Boolean)

    private fun read(f: SqliteBackupFile): LibraryBackup {
        val episodes = readEpisodes(f)
        val rows = f.query("SELECT * FROM Feeds") { c ->
            val id = c.long("id")
            val url = c.string("download_url").orEmpty()
            Row(
                BackupFeed(
                    key = id,
                    url = url,
                    title = c.string("title").orEmpty(),
                    customTitle = c.string("custom_title")?.trim()?.takeIf { it.isNotEmpty() },
                    playbackSpeed = BackupMapping.speed(c.double("feed_playback_speed")),
                    skipIntroSeconds = c.int("feed_skip_intro", 0).coerceAtLeast(0),
                    skipEndingSeconds = c.int("feed_skip_ending", 0).coerceAtLeast(0),
                    // AntennaPod's per-feed flag defaults on and is gated by a global setting
                    // we can't see, so it isn't copied.
                    autoDownload = null,
                    keepUpdated = c.int("keep_updated", 1) != 0,
                    notifyNewEpisodes = c.int("episode_notification", 0) != 0,
                    tags = BackupMapping.parseAntennaPodTags(c.string("tags")),
                    episodes = episodes[id].orEmpty(),
                ),
                subscribed = c.int("state", STATE_SUBSCRIBED) == STATE_SUBSCRIBED &&
                    url.isNotBlank() && !url.startsWith("antennapod_local:"),
            )
        }
        val subscriptions = rows.filter { it.subscribed }.map { it.feed }
        val queue = f.query("SELECT feeditem FROM Queue ORDER BY id") { it.getLong(0) }
        return LibraryBackup(
            BackupSource.ANTENNAPOD,
            subscriptions,
            skippedFeeds = rows.size - subscriptions.size,
            queues = listOf(BackupQueue("Queue", isDefault = true, episodeKeys = queue)),
        )
    }

    private fun readEpisodes(f: SqliteBackupFile): Map<Long, List<BackupEpisode>> {
        val items = f.select("i", "FeedItems", "id", "feed", "item_identifier", "title", "read")
        val media = f.select("m", "FeedMedia", "download_url", "position", "last_played_time", "playback_completion_date")
        val join = if ("feeditem" in f.columns("FeedMedia")) "m.feeditem = i.id" else "0"
        val rows = f.query("SELECT $items, $media FROM FeedItems i LEFT JOIN FeedMedia m ON $join") { c ->
            c.long("feed") to BackupEpisode(
                key = c.long("id"),
                guid = c.string("item_identifier"),
                title = c.string("title"),
                mediaUrl = c.string("download_url"),
                // AntennaPod: -1 = new (inbox), 0 = unplayed, 1 = played.
                state = when (c.int("read", 0)) {
                    -1 -> EpisodeState.NEW
                    1 -> EpisodeState.PLAYED
                    else -> EpisodeState.UNPLAYED
                },
                position = c.long("position").coerceAtLeast(0),
                lastPlayed = maxOf(c.long("last_played_time"), c.long("playback_completion_date")),
            )
        }
        return rows.groupBy({ it.first }, { it.second })
    }
}
