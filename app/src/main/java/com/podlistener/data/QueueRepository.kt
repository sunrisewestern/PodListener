package com.podlistener.data

import androidx.room.withTransaction
import com.podlistener.data.db.AppDatabase
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.data.db.EpisodeState
import com.podlistener.data.db.EpisodeWithFeed
import com.podlistener.data.db.QueueEntity
import com.podlistener.data.db.QueueItemEntity
import com.podlistener.data.db.QueueWithCount
import com.podlistener.settings.QueueLocation
import kotlinx.coroutines.flow.Flow

enum class QueueAddResult { ADDED, MOVED, ALREADY_IN_QUEUE }

/**
 * Named queues of episodes. Order is stored as contiguous positions; queues are short, so every
 * change simply rewrites the queue's whole order inside a transaction.
 */
class QueueRepository(
    private val db: AppDatabase,
    private val now: () -> Long = System::currentTimeMillis,
    private val defaultLocation: () -> QueueLocation = { QueueLocation.AFTER_CURRENT },
    private val currentEpisodeId: () -> Long? = { null },
    private val onEpisodeQueued: suspend (Long) -> Unit = {},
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

    suspend fun queueName(queueId: Long): String =
        queues.getQueue(queueId)?.name
            ?: queues.getQueue(DEFAULT_QUEUE_ID)?.name
            ?: AppDatabase.DEFAULT_QUEUE_NAME

    suspend fun deleteQueue(queueId: Long) {
        require(queueId != DEFAULT_QUEUE_ID) { "The default queue can't be deleted" }
        queues.deleteQueue(queueId)
    }

    suspend fun reorderQueues(orderedQueueIds: List<Long>) = db.withTransaction {
        orderedQueueIds.forEachIndexed { index, queueId ->
            queues.setSortIndex(queueId, index)
        }
    }

    suspend fun firstPlayableEpisodeId(preferredQueueId: Long): Long? {
        val preferred = queues.episodeIds(preferredQueueId)
            .firstOrNull { episodes.get(it)?.state != EpisodeState.PLAYED }
        if (preferred != null) return preferred
        return queues.episodeIds(DEFAULT_QUEUE_ID)
            .firstOrNull { episodes.get(it)?.state != EpisodeState.PLAYED }
    }

    /** The (non-default) queue with this name in any case, created if there's none (restoring backups). */
    suspend fun findOrCreate(name: String): Long = queues.findByName(name.trim())?.id ?: createQueue(name)

    /** Deletes every queue except the default one and empties that (starting over). */
    suspend fun resetQueues() = db.withTransaction {
        queues.deleteAllExcept(DEFAULT_QUEUE_ID)
        queues.clearItems(DEFAULT_QUEUE_ID)
    }

    suspend fun contains(queueId: Long, episodeId: Long): Boolean = queues.countMembership(queueId, episodeId) > 0
    suspend fun queuesContaining(episodeId: Long): List<Long> = queues.queuesContaining(episodeId)

    /** Appends to the end (no-op if already queued). Queuing takes an episode out of the inbox. */
    suspend fun add(queueId: Long, episodeId: Long) {
        val added = db.withTransaction {
            val ids = queues.episodeIds(queueId)
            val isNew = episodeId !in ids
            if (isNew) rewrite(queueId, ids + episodeId)
            episodes.leaveInbox(episodeId, now())
            isNew
        }
        if (added) onEpisodeQueued(episodeId)
    }

    /**
     * Adds [episodeId] to [queueId] (falling back to [DEFAULT_QUEUE_ID] if [queueId] was deleted)
     * at [location] (after [playingEpisodeId], top, or bottom), moving it out of any other queues
     * it was already in. Takes the episode out of the inbox and triggers [onEpisodeQueued] (for auto-download).
     */
    suspend fun addToQueue(
        queueId: Long = DEFAULT_QUEUE_ID,
        episodeId: Long,
        location: QueueLocation = defaultLocation(),
        playingEpisodeId: Long? = currentEpisodeId(),
    ): QueueAddResult {
        val result = db.withTransaction {
            val targetId = if (queueId == DEFAULT_QUEUE_ID || queues.getQueue(queueId) != null) queueId else DEFAULT_QUEUE_ID
            val existingQueues = queues.queuesContaining(episodeId)
            var movedFromOther = false
            for (qId in existingQueues) {
                if (qId != targetId) {
                    val ids = queues.episodeIds(qId)
                    if (episodeId in ids) {
                        rewrite(qId, ids - episodeId)
                        movedFromOther = true
                    }
                }
            }
            val addedToTarget = addToQueueInTransaction(targetId, episodeId, location, playingEpisodeId)
            when {
                movedFromOther -> QueueAddResult.MOVED
                addedToTarget -> QueueAddResult.ADDED
                else -> QueueAddResult.ALREADY_IN_QUEUE
            }
        }
        if (result != QueueAddResult.ALREADY_IN_QUEUE) onEpisodeQueued(episodeId)
        return result
    }

    private suspend fun addToQueueInTransaction(
        queueId: Long,
        episodeId: Long,
        location: QueueLocation,
        playingEpisodeId: Long?,
    ): Boolean {
        val targetId = if (queueId == DEFAULT_QUEUE_ID || queues.getQueue(queueId) != null) queueId else DEFAULT_QUEUE_ID
        val ids = queues.episodeIds(targetId)
        val isNew = episodeId !in ids
        if (isNew) {
            val index = when (location) {
                QueueLocation.TOP -> 0
                QueueLocation.BOTTOM -> ids.size
                QueueLocation.AFTER_CURRENT -> {
                    val currentIndex = if (playingEpisodeId != null) ids.indexOf(playingEpisodeId) else -1
                    if (currentIndex >= 0) currentIndex + 1 else 0
                }
            }
            val updated = ids.toMutableList().apply { add(index.coerceIn(0, size), episodeId) }
            rewrite(targetId, updated)
        }
        episodes.leaveInbox(episodeId, now())
        return isNew
    }

    /**
     * Appends several episodes in order, skipping ones already queued or since deleted (restoring
     * a queue). They leave the inbox without counting as played. Returns how many were added.
     */
    suspend fun appendAll(queueId: Long, episodeIds: List<Long>): Int = db.withTransaction {
        val ids = queues.episodeIds(queueId)
        val fresh = episodeIds.distinct().filter { it !in ids }.mapNotNull { episodes.get(it) }
        if (fresh.isNotEmpty()) rewrite(queueId, ids + fresh.map { it.id })
        fresh.filter { it.state == EpisodeState.NEW }.forEach { episodes.setState(it.id, EpisodeState.UNPLAYED) }
        fresh.size
    }

    /**
     * "Play next": right after [currentEpisodeId] if that one is in the queue (it's playing),
     * otherwise at the top. Moves the episode if it was already queued.
     */
    suspend fun addNext(queueId: Long, episodeId: Long, currentEpisodeId: Long?) {
        val wasNew = db.withTransaction {
            val rawIds = queues.episodeIds(queueId)
            val isNew = episodeId !in rawIds
            val ids = rawIds.filter { it != episodeId }.toMutableList()
            val currentIndex = if (currentEpisodeId != null && currentEpisodeId != episodeId) ids.indexOf(currentEpisodeId) else -1
            ids.add(if (currentIndex >= 0) currentIndex + 1 else 0, episodeId)
            rewrite(queueId, ids)
            episodes.leaveInbox(episodeId, now())
            isNew
        }
        if (wasNew) onEpisodeQueued(episodeId)
    }

    /**
     * When starting playback of an episode not in any queue, adds it to the top of the default
     * "Up next" queue. Returns true if it was added.
     */
    suspend fun ensureInQueueOnPlay(episodeId: Long): Boolean {
        val added = db.withTransaction {
            if (queues.queuesContaining(episodeId).isNotEmpty()) return@withTransaction false
            val ids = queues.episodeIds(DEFAULT_QUEUE_ID)
            rewrite(DEFAULT_QUEUE_ID, listOf(episodeId) + (ids - episodeId))
            episodes.leaveInbox(episodeId, now())
            true
        }
        if (added) onEpisodeQueued(episodeId)
        return added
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
        if (member) {
            val added = db.withTransaction {
                addToQueueInTransaction(queueId, episodeId, defaultLocation(), currentEpisodeId())
            }
            if (added) onEpisodeQueued(episodeId)
        } else {
            remove(queueId, episodeId)
        }
    }

    /** Applies a new order from drag-and-drop. Ignored if it isn't a permutation of the current queue. */
    suspend fun reorder(queueId: Long, orderedEpisodeIds: List<Long>) = db.withTransaction {
        val ids = queues.episodeIds(queueId)
        if (ids.size == orderedEpisodeIds.size && ids.toSet() == orderedEpisodeIds.toSet()) {
            rewrite(queueId, orderedEpisodeIds)
        }
    }

    /** [reorderedAt]: when the move was made, if not now (an edit from the watch). */
    suspend fun moveToTop(queueId: Long, episodeId: Long, reorderedAt: Long? = null) =
        move(queueId, episodeId, toEnd = false, reorderedAt)
    suspend fun moveToBottom(queueId: Long, episodeId: Long) = move(queueId, episodeId, toEnd = true)

    private suspend fun move(queueId: Long, episodeId: Long, toEnd: Boolean, reorderedAt: Long? = null) = db.withTransaction {
        val ids = queues.episodeIds(queueId)
        if (episodeId in ids) {
            val rest = ids - episodeId
            rewrite(queueId, if (toEnd) rest + episodeId else listOf(episodeId) + rest, reorderedAt)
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

    /**
     * Stores the queue's new order. Items that stay keep their `addedAt`; new ones get now. If the
     * items that were already there end up in a different order, the queue's `reorderedAt` is set
     * (the watch sync uses both to decide whose edit is newer).
     */
    private suspend fun rewrite(queueId: Long, orderedEpisodeIds: List<Long>, reorderedAt: Long? = null) {
        val before = queues.items(queueId)
        val addedAt = before.associate { it.episodeId to it.addedAt }
        val at = now()
        queues.clearItems(queueId)
        queues.insertItems(
            orderedEpisodeIds.mapIndexed { i, id -> QueueItemEntity(queueId, id, i, addedAt[id] ?: at) },
        )
        val kept = orderedEpisodeIds.filter { it in addedAt }
        if (kept != before.map { it.episodeId }.filter { it in kept.toSet() }) {
            // A watch edit keeps its own time, so later edits in the same batch still compare correctly.
            val stamp = reorderedAt?.let { maxOf(it, queues.getQueue(queueId)?.reorderedAt ?: 0) } ?: at
            queues.setReorderedAt(queueId, stamp)
        }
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
