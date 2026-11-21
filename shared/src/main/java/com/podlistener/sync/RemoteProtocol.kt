package com.podlistener.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What the phone is playing, published as DataItem [SyncPaths.NOW_PLAYING] on every play, pause,
 * seek and episode change, and every [HEARTBEAT_MS] while playing. It carries its own metadata, so
 * the watch can show episodes that aren't in any queue (played from the inbox or search).
 */
@Serializable
data class PhoneNowPlaying(
    val libraryEpoch: String,
    /** Null: nothing loaded on the phone. */
    val episodeId: Long? = null,
    val title: String = "",
    val podcastTitle: String = "",
    val artworkUrl: String? = null,
    val mediaUrl: String? = null,
    val durationMs: Long = 0,
    /** The queue the episode is played from, or null. */
    val queueId: Long? = null,
    val isPlaying: Boolean = false,
    val positionMs: Long = 0,
    /** Phone wall clock when [positionMs] was true; while playing the watch extrapolates from it. */
    val positionAt: Long = 0,
    val speed: Float = 1f,
    /** Phone wall clock when the current stretch of playback started, 0 when paused. */
    val playbackStartedAt: Long = 0,
) {
    /** Where playback is at phone time [phoneNow], clamped to the duration. */
    fun positionAt(phoneNow: Long): Long {
        if (!isPlaying) return positionMs
        val moved = ((phoneNow - positionAt).coerceAtLeast(0) * speed).toLong()
        val p = positionMs + moved
        return if (durationMs > 0) p.coerceAtMost(durationMs) else p
    }

    companion object {
        const val HEARTBEAT_MS = 60_000L

        /** Without a heartbeat for this long, "playing" is treated as stale (phone app killed). */
        const val STALE_MS = 150_000L
    }
}

enum class RemoteCommandType { TOGGLE, PLAY, PAUSE, SKIP_BACK, SKIP_FORWARD, SEEK_TO, PLAY_EPISODE, VOLUME }

/** A watch → phone remote-control request, sent with MessageClient.sendRequest to [SyncPaths.COMMAND]. */
@Serializable
data class RemoteCommand(
    val type: RemoteCommandType,
    val libraryEpoch: String,
    val episodeId: Long? = null,
    val queueId: Long? = null,
    val positionMs: Long? = null,
    /** VOLUME: +1 louder, -1 quieter. */
    val direction: Int = 0,
)

enum class RemoteStatus {
    OK,

    /** Android didn't let the phone start playback from the background: open the app on the phone. */
    NEEDS_PHONE,

    /** The phone's library changed; the watch must wait for the new snapshot. */
    EPOCH_MISMATCH,

    /** Nothing to play (no such episode, nothing loaded and nothing queued). */
    NOTHING_TO_PLAY,
    ERROR,
}

@Serializable
data class RemoteResult(
    val status: RemoteStatus,
    val message: String? = null,
    /** Phone clock when it answered, for the watch's clock offset (0: unknown). */
    val phoneNow: Long = 0,
    val volume: Int? = null,
    val volumeMin: Int? = null,
    val volumeMax: Int? = null,
)

/** Plain JSON for the small remote-control payloads. */
object RemoteCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(value: PhoneNowPlaying): ByteArray = json.encodeToString(PhoneNowPlaying.serializer(), value).toByteArray()
    fun decodeNowPlaying(bytes: ByteArray): PhoneNowPlaying = json.decodeFromString(PhoneNowPlaying.serializer(), bytes.decodeToString())
    fun encode(value: RemoteCommand): ByteArray = json.encodeToString(RemoteCommand.serializer(), value).toByteArray()
    fun decodeCommand(bytes: ByteArray): RemoteCommand = json.decodeFromString(RemoteCommand.serializer(), bytes.decodeToString())
    fun encode(value: RemoteResult): ByteArray = json.encodeToString(RemoteResult.serializer(), value).toByteArray()
    fun decodeResult(bytes: ByteArray): RemoteResult = json.decodeFromString(RemoteResult.serializer(), bytes.decodeToString())
}
