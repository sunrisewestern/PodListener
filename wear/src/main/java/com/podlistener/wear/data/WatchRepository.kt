package com.podlistener.wear.data

import androidx.room.withTransaction
import com.podlistener.sync.ListenState
import com.podlistener.sync.OpsCodec
import com.podlistener.sync.PhoneNowPlaying
import com.podlistener.sync.SyncEpisodeState
import com.podlistener.sync.SyncMerge
import com.podlistener.sync.WatchOp
import com.podlistener.sync.WatchOpType
import com.podlistener.sync.RemoteCodec
import com.podlistener.sync.SyncEpisode
import com.podlistener.sync.WearSnapshot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import java.util.UUID

data class NextWatchEpisode(val queueId: Long, val episodeId: Long)

/** The watch's mirror of the phone's queues: applies snapshots and feeds the screens. */
class WatchRepository(
    private val db: WatchDatabase,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val episodes = db.episodeDao()
    private val queues = db.queueDao()
    private val meta = db.metaDao()
    private val outbox = db.outboxDao()

    fun observeMeta(): Flow<WatchMetaEntity?> = meta.observe()

    suspend fun libraryEpoch(): String? = meta.get()?.libraryEpoch

    /** The phone's latest now-playing, with when it arrived (watch clock). */
    fun observePhoneNowPlaying(): Flow<Pair<PhoneNowPlaying, Long>?> = meta.observePhoneNowPlaying().map { row ->
        row?.let { r -> runCatching { RemoteCodec.decodeNowPlaying(r.json.toByteArray()) }.getOrNull()?.let { it to r.receivedAt } }
    }

    /** Stores [value] unless the one stored is newer (same library, later phone time). */
    suspend fun setPhoneNowPlaying(value: PhoneNowPlaying) = db.withTransaction {
        val stored = meta.getPhoneNowPlaying()
            ?.let { runCatching { RemoteCodec.decodeNowPlaying(it.json.toByteArray()) }.getOrNull() }
        if (stored != null && stored.libraryEpoch == value.libraryEpoch && stored.positionAt > value.positionAt) {
            return@withTransaction
        }
        meta.setPhoneNowPlaying(PhoneNowPlayingEntity(json = RemoteCodec.encode(value).decodeToString(), receivedAt = now()))
    }
    fun observeQueues(): Flow<List<WatchQueueWithCount>> = queues.observeQueues()
    fun observeEpisode(id: Long): Flow<WatchEpisodeEntity?> = episodes.observe(id)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeActiveQueue(): Flow<List<WatchQueueEpisode>> =
        meta.observe().map { it?.activeQueueId }.distinctUntilChanged().flatMapLatest { id ->
            if (id == null) flowOf(emptyList()) else queues.observeQueueEpisodes(id)
        }

    // ---- edits made on the watch: applied here at once and queued for the phone (outbox) ----

    private var lastOpAt = 0L

    /**
     * Now in phone time (see [WatchMetaEntity.phoneClockOffset]), always later than the previous
     * edit's time, so edits made in quick succession (played, then started again) keep their order.
     */
    private suspend fun phoneNow(): Long {
        val t = maxOf(now() + (meta.get()?.phoneClockOffset ?: 0), lastOpAt + 1)
        lastOpAt = t
        return t
    }

    private fun WatchEpisodeEntity.listen() = ListenState(SyncEpisodeState.valueOf(state), position, lastPlayed, stateUpdatedAt)

    private suspend fun setListen(id: Long, l: ListenState) =
        episodes.setListenState(id, l.state.name, l.positionMs, l.lastPlayed, l.stateUpdatedAt)

    private suspend fun queueOp(type: WatchOpType, episodeId: Long? = null, queueId: Long? = null, positionMs: Long? = null) {
        val epoch = meta.get()?.libraryEpoch ?: return
        val op = WatchOp(UUID.randomUUID().toString(), type, epoch, phoneNow(), episodeId, queueId, positionMs)
        outbox.insert(OutboxEntity(op.opId, type.name, episodeId, op.at, OpsCodec.encode(op)))
    }

    /** Shows another queue and makes it the phone's active queue too. */
    suspend fun selectQueue(queueId: Long) = db.withTransaction {
        meta.setActiveQueue(queueId, phoneNow())
        queueOp(WatchOpType.SET_ACTIVE_QUEUE, queueId = queueId)
    }

    /** Playback on the watch got to [positionMs] (saved every few seconds and on pause). */
    suspend fun savePosition(episodeId: Long, positionMs: Long, durationMs: Long = 0) = db.withTransaction {
        val e = episodes.get(episodeId) ?: return@withTransaction
        val at = phoneNow()
        // The same rule the phone will apply (listening again after "played" makes it unplayed).
        SyncMerge.setPosition(e.listen(), positionMs, at)?.let { setListen(e.id, it) }
        episodes.setDuration(e.id, durationMs)
        outbox.deletePositions(episodeId)
        queueOp(WatchOpType.SET_POSITION, episodeId = episodeId, positionMs = positionMs)
    }

    /**
     * Finished (or marked played) on the watch: played, and removed from queues when enabled on the
     * phone. Returns the next episode to play (continuing across queues in display order when the
     * current queue reaches its end), or null. Finished, it starts over next time; with
     * [keepPosition] (marked played by hand) it keeps [livePositionMs], or else its saved position.
     */
    suspend fun markPlayed(
        episodeId: Long,
        fromQueueId: Long?,
        keepPosition: Boolean = false,
        livePositionMs: Long? = null,
    ): NextWatchEpisode? = db.withTransaction {
        val e = episodes.get(episodeId) ?: return@withTransaction null
        val at = phoneNow()
        val keptPositionMs = if (keepPosition) (livePositionMs ?: e.position).coerceAtLeast(0) else null
        val nextInSame = fromQueueId?.let { q ->
            val ids = queues.episodeIds(q)
            val i = ids.indexOf(episodeId)
            val nextId = if (i >= 0) ids.getOrNull(i + 1) else ids.firstOrNull()
            nextId?.let { NextWatchEpisode(q, it) }
        }
        SyncMerge.markPlayed(e.listen(), at, keptPositionMs)?.let { setListen(e.id, it) }
        if (meta.get()?.removeFinishedFromQueue != false) {
            for (qId in queues.queuesContaining(episodeId)) {
                queues.removeItem(qId, episodeId)
            }
        }
        val next = nextInSame ?: fromQueueId?.let { q ->
            val ordered = queues.orderedIds()
            val startIdx = ordered.indexOf(q)
            val following = if (startIdx >= 0) ordered.drop(startIdx + 1) else ordered
            following.firstNotNullOfOrNull { nextQueueId ->
                queues.episodeIds(nextQueueId).firstOrNull { it != episodeId }
                    ?.let { epId -> NextWatchEpisode(nextQueueId, epId) }
            }
        }
        outbox.deletePositions(episodeId)
        queueOp(WatchOpType.MARK_PLAYED, episodeId = episodeId, queueId = fromQueueId, positionMs = keptPositionMs)
        next
    }

    suspend fun removeFromQueue(queueId: Long, episodeId: Long) = db.withTransaction {
        if (queues.item(queueId, episodeId) == null) return@withTransaction
        queues.removeItem(queueId, episodeId)
        queueOp(WatchOpType.REMOVE_FROM_QUEUE, episodeId = episodeId, queueId = queueId)
    }

    suspend fun moveToTop(queueId: Long, episodeId: Long) = db.withTransaction {
        if (queues.item(queueId, episodeId) == null) return@withTransaction
        queues.moveItemToTop(queueId, episodeId)
        queueOp(WatchOpType.MOVE_TO_TOP, episodeId = episodeId, queueId = queueId)
        queues.touchReordered(queueId, lastOpAt)
    }

    suspend fun episode(id: Long): WatchEpisodeEntity? = episodes.get(id)
    suspend fun meta(): WatchMetaEntity? = meta.get()
    suspend fun queueEpisodeIds(queueId: Long): List<Long> = queues.episodeIds(queueId)
    suspend fun queuesContaining(episodeId: Long): List<Long> = queues.queuesContaining(episodeId)

    fun observeOutboxCount(): Flow<Int> = outbox.observeCount()
    suspend fun pendingOps(): List<WatchOp> = outbox.all().mapNotNull { runCatching { OpsCodec.decodeOp(it.json) }.getOrNull() }
    suspend fun ackOps(opIds: List<String>) = opIds.chunked(500).forEach { outbox.delete(it) }

    /** The phone has another library: these edits refer to ids that mean nothing there any more. */
    suspend fun dropOutbox() = outbox.clear()

    /** From a reply measured at the midpoint of the round trip. */
    suspend fun setClockOffset(offset: Long) = meta.setClockOffset(offset)

    /**
     * Replaces the mirror with [snapshot]. Ignored (returns false) unless it is newer (higher
     * seq) than the one applied last. [keep]: episodes to keep even if the phone dropped them. A snapshot from another library epoch (the phone's library was cleared or
     * replaced) first drops everything. Rows are updated in place, never deleted and re-inserted.
     */
    suspend fun apply(snapshot: WearSnapshot, keep: Set<Long> = emptySet()): Boolean = db.withTransaction {
        val current = meta.get()
        val sameLibrary = current?.libraryEpoch == snapshot.libraryEpoch
        if (sameLibrary && snapshot.seq <= current!!.snapshotSeq) return@withTransaction false
        if (!sameLibrary) {
            queues.deleteAll() // items cascade
            episodes.deleteAll()
            if (current != null) {
                meta.clearPhoneNowPlaying() // its ids belong to the old library
                outbox.clear() // and so do these edits
            }
        }

        // The episode playing on the watch keeps its own progress; edits not yet sent are laid on top below.
        val pending = if (sameLibrary) pendingOps() else emptyList()
        // A snapshot made before the phone applied the watch's (already confirmed) edits mustn't
        // undo them: of two listening states, the more recent one stays.
        val before = if (sameLibrary) episodes.all().associateBy { it.id } else emptyMap()
        episodes.upsert(
            snapshot.episodes.map { it.toEntity() }.map { fresh ->
                val old = before[fresh.id]
                if (old != null && maxOf(old.lastPlayed, old.stateUpdatedAt) > maxOf(fresh.lastPlayed, fresh.stateUpdatedAt)) {
                    fresh.copy(state = old.state, position = old.position, lastPlayed = old.lastPlayed, stateUpdatedAt = old.stateUpdatedAt)
                } else {
                    fresh
                }
            },
        )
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
        // Gone from the phone's queues: dropped, unless it's playing here or has unsent edits.
        val stay = keep + pending.mapNotNull { it.episodeId }
        episodes.ids().filter { it !in episodeIds && it !in stay }.chunked(500).forEach { episodes.delete(it) }
        pending.forEach { reapply(it, snapshot.settings.removeFinishedFromQueue) }

        // The newer queue switch wins; a queue that's gone falls back to the phone's.
        val phoneQueue = snapshot.activeQueueId.takeIf { it in queueIds } ?: DEFAULT_QUEUE_ID
        val keepLocal = sameLibrary && current!!.activeQueueUpdatedAt > snapshot.activeQueueUpdatedAt &&
            current.activeQueueId in queueIds
        val s = snapshot.settings
        meta.upsert(
            WatchMetaEntity(
                libraryEpoch = snapshot.libraryEpoch,
                snapshotSeq = snapshot.seq,
                // A first guess only: a snapshot may have waited in the Data Layer for hours. Quick
                // request/reply round trips (setClockOffset) measure it properly.
                phoneClockOffset = if (sameLibrary) current!!.phoneClockOffset else (current?.phoneClockOffset ?: (snapshot.generatedAt - now())),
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

    /** Lays an unsent watch edit over fresh phone data with the same rules the phone will use. */
    private suspend fun reapply(op: WatchOp, removeFinished: Boolean) {
        when (op.type) {
            WatchOpType.SET_POSITION, WatchOpType.MARK_PLAYED -> {
                val e = op.episodeId?.let { episodes.get(it) } ?: return
                val current = ListenState(SyncEpisodeState.valueOf(e.state), e.position, e.lastPlayed, e.stateUpdatedAt)
                val next = if (op.type == WatchOpType.SET_POSITION) {
                    SyncMerge.setPosition(current, op.positionMs ?: 0, op.at)
                } else {
                    SyncMerge.markPlayed(current, op.at, op.positionMs)
                } ?: return
                episodes.setListenState(e.id, next.state.name, next.positionMs, next.lastPlayed, next.stateUpdatedAt)
                val q = op.queueId
                if (op.type == WatchOpType.MARK_PLAYED && q != null && removeFinished) removeIfNotReAdded(q, op)
            }
            WatchOpType.REMOVE_FROM_QUEUE -> op.queueId?.let { removeIfNotReAdded(it, op) }
            WatchOpType.MOVE_TO_TOP -> {
                val q = op.queueId ?: return
                val id = op.episodeId ?: return
                val queue = queues.get(q) ?: return
                if (SyncMerge.moveToTop(queues.item(q, id) != null, queue.reorderedAt, op.at)) {
                    queues.moveItemToTop(q, id)
                    queues.touchReordered(q, op.at)
                }
            }
            WatchOpType.SET_ACTIVE_QUEUE -> Unit // the active queue's own timestamp already decides
        }
    }

    private suspend fun removeIfNotReAdded(queueId: Long, op: WatchOp) {
        val id = op.episodeId ?: return
        if (SyncMerge.removeFromQueue(queues.item(queueId, id)?.addedAt, op.at)) queues.removeItem(queueId, id)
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
