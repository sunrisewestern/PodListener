package com.podlistener.data

import androidx.room.withTransaction
import com.podlistener.data.db.AppDatabase
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.data.db.EpisodeState
import com.podlistener.data.db.EpisodeWithFeed
import com.podlistener.data.db.QueueEntity
import com.podlistener.data.db.QueueItemEntity
import com.podlistener.data.db.QueueWithCount
import kotlinx.coroutines.flow.Flow

/**
 * Named queues of episodes. Order is stored as contiguous positions; queues are short, so every
 * change simply rewrites the queue's whole order inside a transaction.
 */
class QueueRepository(
    private val db: AppDatabase,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val queues = db.queueDao()
    private val episodes = db.episodeDao()

    fun observeQueues(): Flow<List<QueueEntity>> = queues.observeQueues()
    fun observeQueuesWithCounts(): Flow<List<QueueWithCount>> = queues.observeQueuesWithCounts()
    fun observeQueue(queueId: Long): Flow<List<EpisodeWithFeed>> = queues.observeQueueEpisodes(queueId)
    fun observeMembership(episodeId: Long): Flow<List<Long>> = queues.observeQueuesContaining(episodeId)
    fun observeInbox(): Flow<List<EpisodeWithFeed>> = episodes.observeInbox()
    fun observeInboxCount(): Flow<Int> = episodes.observeInboxCount()

    suspend fun createQueue(name: String): Long =
        queues.insertQueue(QueueEntity(name = name.trim(), sortIndex = (queues.maxSortIndex() ?: 0) + 1))

    suspend fun renameQueue(queueId: Long, name: String) = queues.rename(queueId, name.trim())

    suspend fun deleteQueue(queueId: Long) {
        require(queueId != DEFAULT_QUEUE_ID) { "The default queue can't be deleted" }
        queues.deleteQueue(queueId)
    }

    suspend fun contains(queueId: Long, episodeId: Long): Boolean = queues.countMembership(queueId, episodeId) > 0

    /** Appends to the end (no-op if already queued). Queuing takes an episode out of the inbox. */
    suspend fun add(queueId: Long, episodeId: Long) = db.withTransaction {
        val ids = queues.episodeIds(queueId)
        if (episodeId !in ids) rewrite(queueId, ids + episodeId)
        episodes.leaveInbox(episodeId, now())
    }

    /**
     * "Play next": right after [currentEpisodeId] if that one is in the queue (it's playing),
     * otherwise at the top. Moves the episode if it was already queued.
     */
    suspend fun addNext(queueId: Long, episodeId: Long, currentEpisodeId: Long?) = db.withTransaction {
        val ids = queues.episodeIds(queueId).filter { it != episodeId }.toMutableList()
        val currentIndex = if (currentEpisodeId != null && currentEpisodeId != episodeId) ids.indexOf(currentEpisodeId) else -1
        ids.add(if (currentIndex >= 0) currentIndex + 1 else 0, episodeId)
        rewrite(queueId, ids)
        episodes.leaveInbox(episodeId, now())
    }

    /** Returns the position the episode had, or -1 if it wasn't queued (for undo via [insertAt]). */
    suspend fun remove(queueId: Long, episodeId: Long): Int = db.withTransaction {
        val ids = queues.episodeIds(queueId)
        val index = ids.indexOf(episodeId)
        if (index >= 0) rewrite(queueId, ids - episodeId)
        index
    }

    /**
     * Puts an episode back at [index] (clamped), e.g. to undo a removal. No-op if it's already
     * queued, or if the queue or the episode has been deleted meanwhile.
     */
    suspend fun insertAt(queueId: Long, episodeId: Long, index: Int) = db.withTransaction {
        if (queues.getQueue(queueId) == null || episodes.get(episodeId) == null) return@withTransaction
        val ids = queues.episodeIds(queueId)
        if (episodeId !in ids) {
            rewrite(queueId, ids.toMutableList().apply { add(index.coerceIn(0, size), episodeId) })
        }
    }

    suspend fun setMembership(queueId: Long, episodeId: Long, member: Boolean) {
        if (member) add(queueId, episodeId) else remove(queueId, episodeId)
    }

    /** Applies a new order from drag-and-drop. Ignored if it isn't a permutation of the current queue. */
    suspend fun reorder(queueId: Long, orderedEpisodeIds: List<Long>) = db.withTransaction {
        val ids = queues.episodeIds(queueId)
        if (ids.size == orderedEpisodeIds.size && ids.toSet() == orderedEpisodeIds.toSet()) {
            rewrite(queueId, orderedEpisodeIds)
        }
    }

    suspend fun moveToTop(queueId: Long, episodeId: Long) = move(queueId, episodeId, toEnd = false)
    suspend fun moveToBottom(queueId: Long, episodeId: Long) = move(queueId, episodeId, toEnd = true)

    private suspend fun move(queueId: Long, episodeId: Long, toEnd: Boolean) = db.withTransaction {
        val ids = queues.episodeIds(queueId)
        if (episodeId in ids) {
            val rest = ids - episodeId
            rewrite(queueId, if (toEnd) rest + episodeId else listOf(episodeId) + rest)
        }
    }

    /**
     * Called when [finishedEpisodeId] finished while playing from [queueId]: removes it (unless
     * [remove] is false) and returns the episode to play next (the one after it, or the queue's
     * first if it had been removed), or null.
     */
    suspend fun advance(queueId: Long, finishedEpisodeId: Long, remove: Boolean = true): Long? = db.withTransaction {
        val ids = queues.episodeIds(queueId)
        val index = ids.indexOf(finishedEpisodeId)
        if (index >= 0) {
            if (remove) rewrite(queueId, ids - finishedEpisodeId)
            ids.getOrNull(index + 1)
        } else {
            ids.firstOrNull()
        }
    }

    private suspend fun rewrite(queueId: Long, orderedEpisodeIds: List<Long>) {
        queues.clearItems(queueId)
        queues.insertItems(orderedEpisodeIds.mapIndexed { i, id -> QueueItemEntity(queueId, id, i) })
    }

    suspend fun clearInbox() = episodes.clearInbox()
    /** What [returnToInbox] needs to undo a removal. */
    data class InboxRemoval(val episodeId: Long, val previousLastPlayed: Long, val removedAt: Long)

    /** Takes the episode out of the inbox. Returns what's needed to undo it, or null if it wasn't in the inbox. */
    suspend fun removeFromInbox(episodeId: Long): InboxRemoval? = db.withTransaction {
        val before = episodes.get(episodeId)?.takeIf { it.state == EpisodeState.NEW } ?: return@withTransaction null
        val at = now()
        episodes.leaveInbox(episodeId, at)
        InboxRemoval(episodeId, before.lastPlayed, at)
    }

    /** Undo: back to the inbox, unless the episode has been played, queued from playback or marked since. */
    suspend fun returnToInbox(removal: InboxRemoval) =
        episodes.returnToInbox(removal.episodeId, removal.previousLastPlayed, removal.removedAt)
}
