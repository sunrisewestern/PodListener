package com.podlistener.data.backup

import androidx.room.withTransaction
import com.podlistener.data.FeedRepository
import com.podlistener.data.QueueRepository
import com.podlistener.data.SubscribeResult
import com.podlistener.data.TagRepository
import com.podlistener.data.db.AppDatabase
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.data.db.EpisodeState
import com.podlistener.data.db.FeedEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream

sealed interface RestoreState {
    data object Reading : RestoreState

    /** The backup was read; waiting for the user to confirm (and choose whether to wipe first). */
    data class Ready(
        val source: BackupSource,
        val podcasts: Int,
        /** Feeds in the file that aren't restored (AntennaPod: archived, previews, local folders). */
        val skipped: Int,
        val played: Int,
        val inProgress: Int,
        val queued: Int,
    ) : RestoreState

    data class Running(val done: Int, val total: Int, val current: String) : RestoreState

    data class Finished(
        val added: Int,
        val alreadySubscribed: Int,
        val failed: List<String>,
        val episodesRestored: Int,
        /** Played or started episodes the podcast's feed no longer lists (AntennaPod restores). */
        val episodesNotFound: Int,
        val queued: Int,
    ) : RestoreState

    data class Error(val message: String) : RestoreState
}

/**
 * Restores a [LibraryBackup] (an AntennaPod export or a PodListener backup): podcasts with their
 * tags and settings, each episode's state, position and last-played time, and the queues.
 * By default it merges into the library, never undoing listening done here; with `wipe` the
 * library is emptied first so the backup replaces it.
 *
 * AntennaPod podcasts are subscribed from the network and episodes matched to the fresh feed;
 * PodListener backups carry full episodes, so they restore offline.
 */
class BackupImporter(
    private val db: AppDatabase,
    private val feeds: FeedRepository,
    private val tags: TagRepository,
    private val queues: QueueRepository,
    private val cacheDir: File,
    private val scope: CoroutineScope,
    /** Empties the library (podcasts, episodes, downloads, queues, tags); used when wiping first. */
    private val clearLibrary: suspend () -> Unit = {},
    /**
     * Called after a wiping restore with old queue id → new queue id (matched by name; the
     * default queue keeps its id), so settings that point at queues can follow them.
     */
    private val onQueuesRemapped: suspend (Map<Long, Long>) -> Unit = {},
) {
    private val _state = MutableStateFlow<RestoreState?>(null)
    val state: StateFlow<RestoreState?> = _state.asStateFlow()
    private var loaded: LibraryBackup? = null
    private var job: Job? = null

    /** Reads the backup file (copied to a temporary file first, as SQLite needs a path). */
    suspend fun load(input: InputStream, source: BackupSource): Boolean {
        val busy = job?.isActive == true || _state.value == RestoreState.Reading
        if (busy) {
            withContext(Dispatchers.IO) { input.close() }
            return false
        }
        _state.value = RestoreState.Reading
        loaded = null
        try {
            return read(input, source)
        } finally {
            // Cancelled (e.g. the screen went away) before finishing: don't stay "reading".
            if (_state.value == RestoreState.Reading) _state.value = null
        }
    }

    private suspend fun read(input: InputStream, source: BackupSource): Boolean {
        val backup = try {
            withContext(Dispatchers.IO) {
                val temp = File.createTempFile("restore", ".db", cacheDir)
                try {
                    input.use { inp -> temp.outputStream().use { inp.copyTo(it) } }
                    when (source) {
                        BackupSource.ANTENNAPOD -> AntennaPodBackupReader.read(temp)
                        BackupSource.PODLISTENER -> PodListenerBackup.read(temp)
                    }
                } finally {
                    temp.delete()
                    File(temp.path + "-journal").delete()
                }
            }
        } catch (e: BackupException) {
            _state.value = RestoreState.Error(e.message ?: "Couldn't read the file")
            return false
        } catch (e: android.database.sqlite.SQLiteException) {
            _state.value = RestoreState.Error("Couldn't read the file: ${e.message}")
            return false
        } catch (e: IOException) {
            _state.value = RestoreState.Error("Couldn't read the file")
            return false
        }
        if (backup.feeds.isEmpty()) {
            _state.value = RestoreState.Error("No podcasts in that file")
            return false
        }
        loaded = backup
        _state.value = preview(backup)
        return true
    }

    private fun preview(backup: LibraryBackup): RestoreState.Ready {
        val episodes = backup.feeds.flatMap { it.episodes }
        val keys = episodes.map { it.key }.toSet()
        return RestoreState.Ready(
            source = backup.source,
            podcasts = backup.feeds.size,
            skipped = backup.skippedFeeds,
            played = episodes.count { it.state == EpisodeState.PLAYED },
            inProgress = episodes.count { it.state != EpisodeState.PLAYED && it.position > 0 },
            queued = backup.queues.sumOf { q -> q.episodeKeys.count { it in keys } },
        )
    }

    /**
     * Restores the loaded backup on the app scope (leaving Settings doesn't stop it). [wipe] empties
     * the library first.
     */
    fun restoreLoaded(wipe: Boolean): Job? {
        val backup = loaded ?: return null
        if (job?.isActive == true) return null
        loaded = null
        return scope.launch {
            try {
                restore(backup, wipe)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = RestoreState.Error("Restore stopped: ${e.message ?: e.javaClass.simpleName}")
            }
        }.also { job = it }
    }

    suspend fun restore(
        backup: LibraryBackup,
        wipe: Boolean,
        publishState: Boolean = true,
        onProgress: ((String) -> Unit)? = null,
    ): RestoreState.Finished {
        val total = backup.feeds.size
        // Wiping recreates the queues with new ids: remember the names to match them afterwards.
        val queuesBefore = if (wipe) queues.allQueues() else emptyList()
        if (wipe) {
            if (publishState) _state.value = RestoreState.Running(0, total, "Clearing the current library")
            onProgress?.invoke("Clearing the current library…")
            clearLibrary()
        }
        var added = 0
        var existing = 0
        var restored = 0
        var notFound = 0
        val failed = mutableListOf<String>()
        /** Backup episode key → our episode id, for the queues. */
        val episodeIds = mutableMapOf<Long, Long>()
        backup.feeds.forEachIndexed { i, feed ->
            if (publishState) _state.value = RestoreState.Running(i, total, feed.displayTitle)
            onProgress?.invoke("Restoring ${i + 1} of $total: ${feed.displayTitle}")
            val url = FeedRepository.normalizeFeedUrl(feed.url) ?: feed.url
            val here = db.feedDao().findByUrl(url)
            var justAdded = false
            val feedId = when {
                here != null -> {
                    existing++
                    // Pick up episodes published since the last refresh, so they can be matched.
                    if (!backup.selfContained) refreshQuietly(here.id)
                    here.id
                }
                backup.selfContained -> {
                    // Podcast, settings and episodes in one go, so a refresh running meanwhile
                    // never sees the podcast without its episodes.
                    val ids = db.withTransaction {
                        val id = db.feedDao().insert(feed.toEntity(url))
                        id to restoreEpisodes(id, feed, selfContained = true, justAdded = true)
                    }
                    added++
                    restoreSettings(ids.first, feed)
                    episodeIds += ids.second
                    restored += ids.second.size
                    return@forEachIndexed
                }
                else -> when (val result = feeds.subscribe(url)) {
                    is SubscribeResult.Subscribed -> result.feedId.also { added++; justAdded = true }
                    is SubscribeResult.AlreadySubscribed -> result.feedId.also { existing++ }
                    is SubscribeResult.Failed -> {
                        failed += feed.displayTitle
                        return@forEachIndexed
                    }
                }
            }
            restoreSettings(feedId, feed)
            val ids = restoreEpisodes(feedId, feed, backup.selfContained, justAdded)
            episodeIds += ids
            restored += ids.size
            if (!backup.selfContained) {
                notFound += feed.episodes.count { it.key !in ids && (it.state == EpisodeState.PLAYED || it.position > 0) }
            }
        }
        if (backup.tagOrder.isNotEmpty()) {
            tags.reorderTagNames(backup.tagOrder)
        }
        var queued = 0
        for (q in backup.queues) {
            val ids = q.episodeKeys.mapNotNull { episodeIds[it] }
            // Empty named queues are recreated too; the default one always exists.
            val queueId = if (q.isDefault) DEFAULT_QUEUE_ID else queues.findOrCreate(q.name)
            // A PodListener backup carries the default queue's own name (AntennaPod's is generic).
            if (q.isDefault && backup.source == BackupSource.PODLISTENER && q.name.isNotBlank()) {
                queues.renameQueue(DEFAULT_QUEUE_ID, q.name)
            }
            if (ids.isNotEmpty()) queued += queues.appendAll(queueId, ids)
        }
        if (wipe) {
            val remapped = queuesBefore.associate { old ->
                old.id to if (old.id == DEFAULT_QUEUE_ID) DEFAULT_QUEUE_ID else (queues.findByName(old.name) ?: DEFAULT_QUEUE_ID)
            }
            onQueuesRemapped(remapped)
        }
        return RestoreState.Finished(added, existing, failed, restored, notFound, queued).also {
            if (publishState) _state.value = it
        }
    }

    /** Applies the backup's episode states; a self-contained backup also adds the episodes missing here. */
    private suspend fun restoreEpisodes(feedId: Long, feed: BackupFeed, selfContained: Boolean, justAdded: Boolean): Map<Long, Long> =
        db.withTransaction {
            val dao = db.episodeDao()
            val ours = dao.getForFeed(feedId)
            val matches = BackupMapping.match(ours, feed.episodes)
            dao.updateAll(matches.map { (b, episode) -> b.applyTo(episode, justAdded) })
            val ids = matches.entries.associate { (b, episode) -> b.key to episode.id }.toMutableMap()
            if (selfContained) {
                val taken = ours.map { it.guid }.toMutableSet()
                val fresh = feed.episodes.filter { it !in matches }
                    .mapNotNull { b -> b.toEntity(feedId)?.takeIf { taken.add(it.guid) }?.let { b to it } }
                dao.insertAll(fresh.map { it.second })
                val byGuid = dao.getForFeed(feedId).associateBy { it.guid }
                fresh.forEach { (b, e) -> byGuid[e.guid]?.let { ids[b.key] = it.id } }
            }
            ids
        }

    private suspend fun restoreSettings(feedId: Long, b: BackupFeed) {
        val feed = feeds.getFeed(feedId) ?: return
        feeds.updateFeedSettings(feedId, b.playbackSpeed, b.skipIntroSeconds, b.skipEndingSeconds, b.autoDownload ?: feed.autoDownload)
        feeds.setUpdatePrefs(feedId, b.keepUpdated, b.notifyNewEpisodes, b.autoAddToInbox)
        feeds.updateListPreferences(feedId, b.episodeSort, b.episodeFilter)
        // Only a rename is copied; a backup without one leaves a name given here alone.
        b.customTitle?.let { feeds.rename(feedId, it) }
        tags.addTags(feedId, b.tags)
    }

    private suspend fun refreshQuietly(feedId: Long) {
        try {
            feeds.refresh(feedId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Offline or a bad feed: restore onto what's already here.
        }
    }

    fun clear() {
        val s = _state.value
        if (s !is RestoreState.Running && s !is RestoreState.Reading) {
            _state.value = null
            loaded = null
        }
    }
}

/**
 * A podcast row for a self-contained backup, with its settings; never refreshed yet, so the next
 * refresh fetches it fully. A rename is applied afterwards by [FeedRepository.rename].
 */
private fun BackupFeed.toEntity(url: String) = FeedEntity(
    url = url,
    title = title,
    author = author,
    description = description,
    imageUrl = imageUrl,
    link = link,
    playbackSpeed = playbackSpeed,
    skipIntroSeconds = skipIntroSeconds,
    skipEndingSeconds = skipEndingSeconds,
    autoDownload = autoDownload ?: false,
    keepUpdated = keepUpdated,
    notifyNewEpisodes = notifyNewEpisodes,
    autoAddToInbox = autoAddToInbox,
    episodeSort = episodeSort,
    episodeFilter = episodeFilter,
)
