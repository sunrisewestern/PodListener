package com.podlistener.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

enum class WatchOpType { SET_POSITION, MARK_PLAYED, REMOVE_FROM_QUEUE, MOVE_TO_TOP, SET_ACTIVE_QUEUE }

/**
 * An edit made on the watch, kept in the watch's outbox until the phone has applied it. [at] is in
 * phone time (watch clock + the measured offset), so it compares fairly with the phone's own edits.
 */
@Serializable
data class WatchOp(
    val opId: String,
    val type: WatchOpType,
    val libraryEpoch: String,
    val at: Long,
    val episodeId: Long? = null,
    val queueId: Long? = null,
    /**
     * SET_POSITION: the new position. MARK_PLAYED: the position it keeps (marked played by hand);
     * null when it finished, which starts it over.
     */
    val positionMs: Long? = null,
)

/** Sent with MessageClient.sendRequest to [SyncPaths.OPS]; the reply is an [OpsResult]. */
@Serializable
data class OpsBatch(val ops: List<WatchOp>)

enum class OpsStatus { OK, EPOCH_MISMATCH }

@Serializable
data class OpsResult(
    val status: OpsStatus,
    /** Ops the phone is done with: applied, already applied before, or dropped as outdated. */
    val done: List<String> = emptyList(),
    /** Phone clock when it answered, for the watch's clock offset. */
    val phoneNow: Long = 0,
)

object OpsCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(value: WatchOp): String = json.encodeToString(WatchOp.serializer(), value)
    fun decodeOp(text: String): WatchOp = json.decodeFromString(WatchOp.serializer(), text)
    fun encode(value: OpsBatch): ByteArray = json.encodeToString(OpsBatch.serializer(), value).toByteArray()
    fun decodeBatch(bytes: ByteArray): OpsBatch = json.decodeFromString(OpsBatch.serializer(), bytes.decodeToString())
    fun encode(value: OpsResult): ByteArray = json.encodeToString(OpsResult.serializer(), value).toByteArray()
    fun decodeResult(bytes: ByteArray): OpsResult = json.decodeFromString(OpsResult.serializer(), bytes.decodeToString())
}

/** An episode's listening state as both sides store it. */
data class ListenState(
    val state: SyncEpisodeState,
    val positionMs: Long,
    val lastPlayed: Long,
    val stateUpdatedAt: Long,
)

/**
 * The merge rules for watch edits, used by the phone when it applies them and by the watch when it
 * lays its unsent edits over a fresh snapshot, so both reach the same result. An edit loses to a
 * newer change made on the phone.
 */
object SyncMerge {
    /** A position from the watch, or null if the phone's state is newer. */
    fun setPosition(current: ListenState, positionMs: Long, at: Long): ListenState? {
        if (at <= maxOf(current.lastPlayed, current.stateUpdatedAt)) return null
        return when (current.state) {
            // Listening again after it was marked played (later than that) makes it unplayed.
            SyncEpisodeState.PLAYED -> current.copy(
                state = SyncEpisodeState.UNPLAYED, positionMs = positionMs, lastPlayed = at, stateUpdatedAt = at,
            )
            // Playing takes an episode out of the inbox.
            SyncEpisodeState.NEW -> current.copy(state = SyncEpisodeState.UNPLAYED, positionMs = positionMs, lastPlayed = at)
            SyncEpisodeState.UNPLAYED -> current.copy(positionMs = positionMs, lastPlayed = at)
        }
    }

    /**
     * Played on the watch, or null if the phone's state is newer (listened to or changed since).
     * Finished ([keptPositionMs] null): back to the start. Marked played by hand: at [keptPositionMs].
     */
    fun markPlayed(current: ListenState, at: Long, keptPositionMs: Long? = null): ListenState? {
        if (at <= maxOf(current.lastPlayed, current.stateUpdatedAt)) return null
        return current.copy(
            state = SyncEpisodeState.PLAYED,
            positionMs = keptPositionMs?.coerceAtLeast(0) ?: 0,
            lastPlayed = at,
            stateUpdatedAt = at,
        )
    }

    /** Removing applies unless the episode was (re-)added to the queue after the watch removed it. */
    fun removeFromQueue(addedAt: Long?, at: Long): Boolean = addedAt != null && addedAt <= at

    /** Moving to the top applies unless the queue was reordered on the phone since. */
    fun moveToTop(inQueue: Boolean, reorderedAt: Long, at: Long): Boolean = inQueue && reorderedAt <= at

    /** The newer queue switch wins. */
    fun setActiveQueue(queueExists: Boolean, currentUpdatedAt: Long, at: Long): Boolean =
        queueExists && at > currentUpdatedAt
}
