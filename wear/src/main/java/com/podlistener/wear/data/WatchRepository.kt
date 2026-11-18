package com.podlistener.wear.data

import androidx.room.withTransaction
import com.podlistener.sync.SyncEpisode
import com.podlistener.sync.WearSnapshot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/** The watch's mirror of the phone's queues: applies snapshots and feeds the screens. */
class WatchRepository(
    private val db: WatchDatabase,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val episodes = db.episodeDao()
    private val queues = db.queueDao()
    private val meta = db.metaDao()

    fun observeMeta(): Flow<WatchMetaEntity?> = meta.observe()
    fun observeQueues(): Flow<List<WatchQueueWithCount>> = queues.observeQueues()
    fun observeEpisode(id: Long): Flow<WatchEpisodeEntity?> = episodes.observe(id)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeActiveQueue(): Flow<List<WatchQueueEpisode>> =
        meta.observe().map { it?.activeQueueId }.distinctUntilChanged().flatMapLatest { id ->
            if (id == null) flowOf(emptyList()) else queues.observeQueueEpisodes(id)
        }

    /**
     * Shows another queue on the watch, stamped in phone time so it compares fairly with the
     * phone's own switches. (Telling the phone about it comes with the outbox, milestone W3.)
     */
    suspend fun selectQueue(queueId: Long) {
        val offset = meta.get()?.phoneClockOffset ?: 0
        meta.setActiveQueue(queueId, now() + offset)
    }

    /**
     * Replaces the mirror with [snapshot]. Ignored (returns false) unless it is newer (higher
     * seq) than the one applied last. A snapshot from another library epoch (the phone's library was cleared or
     * replaced) first drops everything. Rows are updated in place, never deleted and re-inserted.
     */
    suspend fun apply(snapshot: WearSnapshot): Boolean = db.withTransaction {
        val current = meta.get()
        val sameLibrary = current?.libraryEpoch == snapshot.libraryEpoch
        if (sameLibrary && snapshot.seq <= current!!.snapshotSeq) return@withTransaction false
        if (!sameLibrary) {
            queues.deleteAll() // items cascade
            episodes.deleteAll()
        }

        episodes.upsert(snapshot.episodes.map { it.toEntity() })
        queues.upsert(snapshot.queues.map { WatchQueueEntity(it.id, it.name, it.sortIndex, it.reorderedAt) })
        val queueIds = snapshot.queues.map { it.id }.toSet()
        queues.ids().filter { it !in queueIds }.chunked(500).forEach { queues.delete(it) }
        val episodeIds = snapshot.episodes.map { it.id }.toSet()
        queues.clearItems()
        queues.insertItems(
            snapshot.queues.flatMap { q ->
                q.items.filter { it.episodeId in episodeIds }.distinctBy { it.episodeId }
                    .mapIndexed { i, item -> WatchQueueItemEntity(q.id, item.episodeId, i, item.addedAt) }
            },
        )
        episodes.ids().filter { it !in episodeIds }.chunked(500).forEach { episodes.delete(it) }

        // The newer queue switch wins; a queue that's gone falls back to the phone's.
        val phoneQueue = snapshot.activeQueueId.takeIf { it in queueIds } ?: DEFAULT_QUEUE_ID
        val keepLocal = sameLibrary && current!!.activeQueueUpdatedAt > snapshot.activeQueueUpdatedAt &&
            current.activeQueueId in queueIds
        val s = snapshot.settings
        meta.upsert(
            WatchMetaEntity(
                libraryEpoch = snapshot.libraryEpoch,
                snapshotSeq = snapshot.seq,
                phoneClockOffset = snapshot.generatedAt - now(),
                receivedAt = now(),
                activeQueueId = if (keepLocal) current!!.activeQueueId else phoneQueue,
                activeQueueUpdatedAt = if (keepLocal) current!!.activeQueueUpdatedAt else snapshot.activeQueueUpdatedAt,
                nowPlayingEpisodeId = snapshot.nowPlayingEpisodeId?.takeIf { it in episodeIds },
                defaultSpeed = s.defaultSpeed,
                removeFinishedFromQueue = s.removeFinishedFromQueue,
                nearEndSeconds = s.nearEndSeconds,
                deleteDownloadAfterPlayed = s.deleteDownloadAfterPlayed,
            ),
        )
        true
    }

    companion object {
        /** The phone's undeletable "Up next". */
        const val DEFAULT_QUEUE_ID = 1L
    }

    private fun SyncEpisode.toEntity() = WatchEpisodeEntity(
        id = id,
        title = title,
        podcastTitle = podcastTitle,
        artworkUrl = artworkUrl,
        mediaUrl = mediaUrl,
        mediaType = mediaType,
        duration = duration,
        pubDate = pubDate,
        position = position,
        lastPlayed = lastPlayed,
        state = state.name,
        stateUpdatedAt = stateUpdatedAt,
        speed = speed,
        skipIntroSeconds = skipIntroSeconds,
        skipEndingSeconds = skipEndingSeconds,
    )
}
