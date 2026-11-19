package com.podlistener.wear

import androidx.room.withTransaction
import com.podlistener.data.QueueRepository
import com.podlistener.data.db.AppDatabase
import com.podlistener.data.db.EpisodeState
import com.podlistener.data.db.ProcessedWearOpEntity
import com.podlistener.playback.PlaybackPrefs
import com.podlistener.settings.SettingsValues
import com.podlistener.sync.ListenState
import com.podlistener.sync.OpsBatch
import com.podlistener.sync.OpsResult
import com.podlistener.sync.OpsStatus
import com.podlistener.sync.SyncEpisodeState
import com.podlistener.sync.SyncMerge
import com.podlistener.sync.WatchOp
import com.podlistener.sync.WatchOpType

/**
 * Applies the watch's edits (its outbox) to the library with [SyncMerge]'s rules. Each op is
 * applied once: ids are remembered for [KEEP_PROCESSED_MS], so a batch re-sent after a lost reply
 * is acknowledged again without being applied twice.
 */
class WearOpApplier(
    private val database: AppDatabase,
    private val queueRepository: QueueRepository,
    private val playbackPrefs: PlaybackPrefs,
    private val settings: () -> SettingsValues,
    /** Deletes the phone's download of a finished episode (when that setting is on). */
    private val deleteDownload: suspend (Long) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val meta = database.syncMetaDao()
    private val episodes = database.episodeDao()
    private val queues = database.queueDao()

    suspend fun apply(batch: OpsBatch): OpsResult {
        val epoch = meta.get()?.libraryEpoch
        if (batch.ops.any { it.libraryEpoch != epoch }) return OpsResult(OpsStatus.EPOCH_MISMATCH, phoneNow = now())
        val done = mutableListOf<String>()
        val finished = mutableListOf<Long>()
        for (op in batch.ops.sortedBy { it.at }) {
            database.withTransaction {
                if (meta.countProcessed(op.opId) == 0) {
                    if (applyOne(op) && op.type == WatchOpType.MARK_PLAYED) finished += op.episodeId!!
                    meta.markProcessed(ProcessedWearOpEntity(op.opId, now()))
                }
            }
            done += op.opId
        }
        // Only those still played after the whole batch (a later op may have restarted one).
        if (settings().deleteDownloadAfterPlayed) {
            finished.distinct().filter { episodes.get(it)?.state == EpisodeState.PLAYED }.forEach { deleteDownload(it) }
        }
        meta.pruneProcessed(now() - KEEP_PROCESSED_MS)
        return OpsResult(OpsStatus.OK, done, phoneNow = now())
    }

    /** Returns whether the op changed anything (false: outdated, or the episode/queue is gone). */
    private suspend fun applyOne(op: WatchOp): Boolean = when (op.type) {
        WatchOpType.SET_POSITION -> updateListen(op) { SyncMerge.setPosition(it, op.positionMs ?: 0, op.at) }
        WatchOpType.MARK_PLAYED -> updateListen(op) { SyncMerge.markPlayed(it, op.at) }.also { applied ->
            // Finished there: out of the queue it played from, as when it finishes here.
            val queueId = op.queueId
            if (applied && queueId != null && settings().removeFinishedFromQueue) removeIfNotReAdded(queueId, op)
        }
        WatchOpType.REMOVE_FROM_QUEUE -> op.queueId?.let { removeIfNotReAdded(it, op) } ?: false
        WatchOpType.MOVE_TO_TOP -> {
            val queueId = op.queueId
            val episodeId = op.episodeId
            val queue = queueId?.let { queues.getQueue(it) }
            if (queue != null && episodeId != null &&
                SyncMerge.moveToTop(queues.countMembership(queueId, episodeId) > 0, queue.reorderedAt, op.at)
            ) {
                queueRepository.moveToTop(queueId, episodeId, reorderedAt = op.at)
                true
            } else {
                false
            }
        }
        WatchOpType.SET_ACTIVE_QUEUE -> {
            val queueId = op.queueId
            val exists = queueId != null && queues.getQueue(queueId) != null
            if (SyncMerge.setActiveQueue(exists, playbackPrefs.activeQueueUpdatedAt, op.at)) {
                playbackPrefs.setActiveQueue(queueId!!, op.at)
                true
            } else {
                false
            }
        }
    }

    private suspend fun removeIfNotReAdded(queueId: Long, op: WatchOp): Boolean {
        val episodeId = op.episodeId ?: return false
        val addedAt = queues.items(queueId).firstOrNull { it.episodeId == episodeId }?.addedAt
        if (!SyncMerge.removeFromQueue(addedAt, op.at)) return false
        queueRepository.remove(queueId, episodeId)
        return true
    }

    private suspend fun updateListen(op: WatchOp, merge: (ListenState) -> ListenState?): Boolean {
        val e = op.episodeId?.let { episodes.get(it) } ?: return false
        val current = ListenState(e.state.toSync(), e.position, e.lastPlayed, e.stateUpdatedAt)
        val next = merge(current) ?: return false
        episodes.setListenState(e.id, next.state.toEntity(), next.positionMs, next.lastPlayed, next.stateUpdatedAt)
        return true
    }

    private fun EpisodeState.toSync() = SyncEpisodeState.valueOf(name)
    private fun SyncEpisodeState.toEntity() = EpisodeState.valueOf(name)

    private companion object {
        const val KEEP_PROCESSED_MS = 30L * 24 * 3600 * 1000
    }
}
