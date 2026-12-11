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
import kotlinx.coroutines.flow.map

enum class QueueAddResult { ADDED, MOVED, ALREADY_IN_QUEUE }

data class NextQueuedEpisode(val queueId: Long, val episodeId: Long)

/** What [QueueRepository.undoPutBack] needs, and what to tell the user. */
data class PutBack(
    val episodeId: Long,
    val queueId: Long,
    /** False when it was already in that queue (it only moved up). */
    val addedToQueue: Boolean,
    /** When it went from played to unplayed, null if it wasn't played. */
    val unmarkedAt: Long?,
    /** Where it will resume. */
    val positionMs: Long,
    /** Its position before, restored by undo (a skipped episode keeps the position it was skipped at). */
    val previousPositionMs: Long = 0,
)

/**
 * Named queues of episodes. Order is stored as contiguous positions; queues are short, so every
 * change simply rewrites the queue's whole order inside a transaction.
 */
class QueueRepository(
    private val db: AppDatabase,
    private val now: () -> Long = System::currentTimeMillis,
    private val currentEpisodeId: () -> Long? = { null },
    private val lastPlayedEpisodeIds: (Long) -> List<Long> = { emptyList() },
    private val onEpisodeQueued: suspend (Long) -> Unit = {},
) {
    private val queues = db.queueDao()
    private val episodes = db.episodeDao()

    fun observeQueues(): Flow<List<QueueEntity>> = queues.observeQueues()
    fun observeQueuesWithCounts(): Flow<List<QueueWithCount>> = queues.observeQueuesWithCounts()
    fun observeQueue(queueId: Long): Flow<List<EpisodeWithFeed>> = queues.observeQueueEpisodes(queueId)
    fun observeMembership(episodeId: Long): Flow<List<Long>> = queues.observeQueuesContaining(episodeId)
    fun observeQueuedEpisodeIds(): Flow<Set<Long>> = queues.observeQueuedEpisodeIds().map { it.toSet() }
    fun observeQueuedEpisodeIdsForFeed(feedId: Long): Flow<Set<Long>> =
        queues.observeQueuedEpisodeIdsForFeed(feedId).map { it.toSet() }
    fun observeInbox(): Flow<List<EpisodeWithFeed>> = episodes.observeInbox()
    fun observeInboxCount(): Flow<Int> = episodes.observeInboxCount()

    suspend fun createQueue(name: String): Long =
        queues.insertQueue(QueueEntity(name = name.trim(), sortIndex = (queues.maxSortIndex() ?: 0) + 1))

    suspend fun renameQueue(queueId: Long, name: String) = queues.rename(queueId, name.trim())

    suspend fun setAddLocation(queueId: Long, location: QueueLocation) = queues.setAddLocation(queueId, location.name)

    /** Applies one location to every queue (carrying over the old app-wide setting). */
    suspend fun setAddLocationForAll(location: QueueLocation) = queues.setAddLocationForAll(location.name)

    suspend fun addLocation(queueId: Long): QueueLocation = QueueLocation.parse(queues.getQueue(queueId)?.addLocation)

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

    /** The first episode in [queueId] that isn't played yet; unlike [firstPlayableEpisodeId], no fallback. */
    suspend fun firstUnplayedEpisodeId(queueId: Long): Long? =
        queues.episodeIds(queueId).firstOrNull { episodes.get(it)?.state != EpisodeState.PLAYED }

    suspend fun firstPlayableEpisodeId(preferredQueueId: Long): Long? {
        val preferred = queues.episodeIds(preferredQueueId)
            .firstOrNull { episodes.get(it)?.state != EpisodeState.PLAYED }
        if (preferred != null) return preferred
        return queues.episodeIds(DEFAULT_QUEUE_ID)
            .firstOrNull { episodes.get(it)?.state != EpisodeState.PLAYED }
    }

    suspend fun allQueues(): List<QueueEntity> = queues.getQueues()

    suspend fun exists(queueId: Long): Boolean = queues.getQueue(queueId) != null

    /** The id of the (non-default) queue with this name in any case, or null. */
    suspend fun findByName(name: String): Long? = queues.findByName(name.trim())?.id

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
            episodes.leaveInboxOrUnmarkPlayed(episodeId, now())
            isNew
        }
        if (added) onEpisodeQueued(episodeId)
    }

    /**
     * Adds [episodeId] to [queueId] (falling back to [DEFAULT_QUEUE_ID] if [queueId] was deleted)
     * at [location] (by default the queue's own: after [playingEpisodeId], top, or bottom; "after
     * current" in a queue that isn't playing goes after the one last played from it, else the top),
     * moving it out of any other queues it was already in. Takes the episode out of the inbox and
     * triggers [onEpisodeQueued] (for auto-download).
     */
    suspend fun addToQueue(
        queueId: Long = DEFAULT_QUEUE_ID,
        episodeId: Long,
        location: QueueLocation? = null,
        playingEpisodeId: Long? = currentEpisodeId(),
        lastPlayingEpisodeId: Long? = null,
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
            val addedToTarget = addToQueueInTransaction(
                targetId, episodeId, location ?: addLocation(targetId), playingEpisodeId, lastPlayingEpisodeId,
            )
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
        lastPlayingEpisodeId: Long?,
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
                    if (currentIndex >= 0) {
                        currentIndex + 1
                    } else {
                        val lastIdx = findLastPlayingIndex(targetId, ids, lastPlayingEpisodeId)
                        if (lastIdx >= 0) lastIdx + 1 else 0
                    }
                }
            }
            val updated = ids.toMutableList().apply { add(index.coerceIn(0, size), episodeId) }
            rewrite(targetId, updated)
        }
        episodes.leaveInboxOrUnmarkPlayed(episodeId, now())
        return isNew
    }

    private suspend fun findLastPlayingIndex(
        queueId: Long,
        ids: List<Long>,
        explicitLastPlayingId: Long?,
    ): Int {
        if (ids.isEmpty()) return -1
        val candidates = buildList {
            if (explicitLastPlayingId != null) add(explicitLastPlayingId)
            addAll(lastPlayedEpisodeIds(queueId))
        }
        for (candidate in candidates) {
            val idx = ids.indexOf(candidate)
            if (idx >= 0) return idx
        }
        var bestIdx = -1
        var bestTime = Long.MIN_VALUE
        for ((idx, id) in ids.withIndex()) {
            val ep = episodes.get(id) ?: continue
            // Require position > 0: leaveInbox sets lastPlayed on unstarted episodes.
            if (ep.state != EpisodeState.PLAYED && ep.position > 0 && ep.lastPlayed > bestTime) {
                bestTime = ep.lastPlayed
                bestIdx = idx
            }
        }
        return bestIdx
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
            episodes.leaveInboxOrUnmarkPlayed(episodeId, now())
            isNew
        }
        if (wasNew) onEpisodeQueued(episodeId)
    }

    /**
     * "Put back" (History): an episode skipped or finished by mistake goes back into the queue it
     * left (or the first queue), next up: after [playingEpisodeId] if that one is in the queue,
     * otherwise at the top. A played episode becomes unplayed and resumes where it was, unless that
     * was within [nearEndMs] of the end and past halfway (it had finished): then from the start.
     * Null if the episode is gone.
     */
    suspend fun putBack(
        episodeId: Long,
        nearEndMs: Long,
        playingEpisodeId: Long? = currentEpisodeId(),
    ): PutBack? {
        val result = db.withTransaction {
            val episode = episodes.get(episodeId) ?: return@withTransaction null
            val queueId = episode.playedFromQueueId?.takeIf { queues.getQueue(it) != null }
                ?: queues.getQueues().firstOrNull()?.id
                ?: DEFAULT_QUEUE_ID
            val ids = queues.episodeIds(queueId)
            val addedToQueue = episodeId !in ids
            val rest = ids.filter { it != episodeId }.toMutableList()
            val playingIndex = if (playingEpisodeId != null && playingEpisodeId != episodeId) rest.indexOf(playingEpisodeId) else -1
            rest.add(if (playingIndex >= 0) playingIndex + 1 else 0, episodeId)
            rewrite(queueId, rest)
            var unmarkedAt: Long? = null
            var position = episode.position
            if (episode.state == EpisodeState.PLAYED) {
                val saved = episode.playedAtPosition
                // As when moving on: only the last stretch counts as finished, and never the first half.
                val finished = episode.duration > 0 && saved >= episode.duration - nearEndMs && saved >= episode.duration / 2
                position = if (finished) 0 else saved
                val at = now()
                if (episodes.unmarkPlayedAt(episodeId, position, at) > 0) unmarkedAt = at
            } else {
                episodes.leaveInboxOrUnmarkPlayed(episodeId, now())
            }
            PutBack(episodeId, queueId, addedToQueue, unmarkedAt, position, previousPositionMs = episode.position)
        }
        if (result?.addedToQueue == true) onEpisodeQueued(episodeId)
        return result
    }

    /**
     * Undo for [putBack]: played again and out of the queue again. Leaves it alone (returns false)
     * if it was listened to or marked since.
     */
    suspend fun undoPutBack(putBack: PutBack): Boolean = db.withTransaction {
        val at = putBack.unmarkedAt
        if (at != null) {
            if (episodes.undoUnmarkPlayed(putBack.episodeId, putBack.positionMs, putBack.previousPositionMs, at, now()) == 0) return@withTransaction false
        } else {
            val episode = episodes.get(putBack.episodeId) ?: return@withTransaction false
            if (episode.state == EpisodeState.PLAYED || episode.position != putBack.positionMs) return@withTransaction false
        }
        if (putBack.addedToQueue) {
            val ids = queues.episodeIds(putBack.queueId)
            if (putBack.episodeId in ids) rewrite(putBack.queueId, ids - putBack.episodeId)
        }
        true
    }

    /**
     * When starting playback of an episode:
     * - If it is already in a queue (and [moveToTopIfQueued] is true), moves it to the top of that queue.
     * - If it is not in any queue, adds it to the top of the first queue in display order.
     * Returns true if it was newly added to a queue.
     */
    suspend fun ensureInQueueOnPlay(episodeId: Long, moveToTopIfQueued: Boolean = true): Boolean {
        val added = db.withTransaction {
            val existingQueues = queues.queuesContaining(episodeId)
            if (existingQueues.isNotEmpty()) {
                if (moveToTopIfQueued) {
                    for (qId in existingQueues) {
                        val ids = queues.episodeIds(qId)
                        if (ids.firstOrNull() != episodeId) {
                            rewrite(qId, listOf(episodeId) + (ids - episodeId))
                        }
                    }
                }
                episodes.leaveInboxOrUnmarkPlayed(episodeId, now())
                return@withTransaction false
            }
            val firstQueueId = queues.getQueues().firstOrNull()?.id ?: DEFAULT_QUEUE_ID
            val ids = queues.episodeIds(firstQueueId)
            rewrite(firstQueueId, listOf(episodeId) + (ids - episodeId))
            episodes.leaveInboxOrUnmarkPlayed(episodeId, now())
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

    /** Removes [episodeId] from every queue that contains it, returning (queueId, previousIndex) pairs. */
    suspend fun removeFromAllQueues(episodeId: Long): List<Pair<Long, Int>> = db.withTransaction {
        removeFromAllQueuesInTransaction(episodeId)
    }

    private suspend fun removeFromAllQueuesInTransaction(episodeId: Long): List<Pair<Long, Int>> {
        val queueIds = queues.queuesContaining(episodeId)
        return buildList {
            for (qId in queueIds) {
                val ids = queues.episodeIds(qId)
                val index = ids.indexOf(episodeId)
                if (index >= 0) {
                    rewrite(qId, ids - episodeId)
                    add(qId to index)
                }
            }
        }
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
                addToQueueInTransaction(
                    queueId, episodeId, addLocation(queueId), currentEpisodeId(), null,
                )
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
     * Called when [finishedEpisodeId] finished while playing from [queueId]: removes it from all
     * queues (when [remove] is true) and returns the next episode in [queueId], or — once [queueId]
     * reaches its end — the first episode of the next non-empty queue in display order
     * (`sortIndex, id`), or null if no later queue has episodes.
     */
    suspend fun advanceAcrossQueues(
        queueId: Long,
        finishedEpisodeId: Long,
        remove: Boolean = true,
    ): NextQueuedEpisode? = db.withTransaction {
        val ids = queues.episodeIds(queueId)
        val index = ids.indexOf(finishedEpisodeId)
        val nextInSame = if (index >= 0) ids.getOrNull(index + 1) else ids.firstOrNull()
        if (remove) {
            removeFromAllQueuesInTransaction(finishedEpisodeId)
        }
        if (nextInSame != null) {
            return@withTransaction NextQueuedEpisode(queueId, nextInSame)
        }
        val allQueues = queues.getQueues()
        val currentIdx = allQueues.indexOfFirst { it.id == queueId }
        val following = if (currentIdx >= 0) allQueues.drop(currentIdx + 1) else allQueues
        for (q in following) {
            val first = queues.episodeIds(q.id).firstOrNull { it != finishedEpisodeId }
            if (first != null) return@withTransaction NextQueuedEpisode(q.id, first)
        }
        null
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
