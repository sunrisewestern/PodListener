package com.podlistener.sync

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Wearable Data Layer names shared by the phone and watch apps. */
object SyncPaths {
    /** DataItem with the phone's library snapshot, as an Asset under [SNAPSHOT_ASSET]. */
    const val SNAPSHOT = "/podlistener/snapshot"
    const val SNAPSHOT_ASSET = "snapshot"

    /** DataItem with the phone's [PhoneNowPlaying] as JSON bytes under [NOW_PLAYING_KEY]. */
    const val NOW_PLAYING = "/podlistener/now-playing"
    const val NOW_PLAYING_KEY = "json"

    /** MessageClient request path for [RemoteCommand]s; the response is a [RemoteResult]. */
    const val COMMAND = "/podlistener/command"

    /** MessageClient request path for the watch's [OpsBatch]es; the response is an [OpsResult]. */
    const val OPS = "/podlistener/ops"

    /** Message (no reply) from the phone: it started playing, so the watch pauses. */
    const val PAUSE_WATCH = "/podlistener/pause-watch"

    /** Declared by the phone app (res/values/wear.xml). */
    const val CAPABILITY_PHONE = "podlistener_phone"

    /** Declared by the watch app (res/values/wear.xml). */
    const val CAPABILITY_WATCH = "podlistener_watch"
}

enum class SyncEpisodeState { NEW, UNPLAYED, PLAYED }

@Serializable
data class SyncSettings(
    val defaultSpeed: Float = 1f,
    val removeFinishedFromQueue: Boolean = true,
    val nearEndSeconds: Int = 30,
    val deleteDownloadAfterPlayed: Boolean = true,
)

@Serializable
data class SyncQueueItem(val episodeId: Long, val addedAt: Long = 0)

@Serializable
data class SyncQueue(
    val id: Long,
    val name: String,
    val sortIndex: Int = 0,
    val reorderedAt: Long = 0,
    /** In queue order. */
    val items: List<SyncQueueItem> = emptyList(),
)

@Serializable
data class SyncEpisode(
    val id: Long,
    val title: String,
    val podcastTitle: String,
    val artworkUrl: String? = null,
    val mediaUrl: String,
    val mediaType: String? = null,
    /** Milliseconds, 0 when unknown. */
    val duration: Long = 0,
    val pubDate: Long? = null,
    val position: Long = 0,
    val lastPlayed: Long = 0,
    val state: SyncEpisodeState = SyncEpisodeState.UNPLAYED,
    val stateUpdatedAt: Long = 0,
    /** The podcast's own speed, null = [SyncSettings.defaultSpeed]. */
    val speed: Float? = null,
    val skipIntroSeconds: Int = 0,
    val skipEndingSeconds: Int = 0,
)

/**
 * Everything the watch mirrors: the phone's queues and the episodes in them (plus the one the
 * phone last played, even if it is in no queue). Ids are the phone's ids within [libraryEpoch].
 */
@Serializable
data class WearSnapshot(
    val version: Int = VERSION,
    val libraryEpoch: String,
    /** Increases with every snapshot the phone publishes; the watch ignores lower numbers. */
    val seq: Long = 0,
    /** Phone clock, epoch millis (also tells the watch how far its clock is from the phone's). */
    val generatedAt: Long,
    val activeQueueId: Long,
    val activeQueueUpdatedAt: Long = 0,
    val settings: SyncSettings = SyncSettings(),
    val queues: List<SyncQueue> = emptyList(),
    val episodes: List<SyncEpisode> = emptyList(),
    val nowPlayingEpisodeId: Long? = null,
) {
    /**
     * The snapshot without what changes every few seconds while something plays (positions) or on
     * every publish ([generatedAt]): equal values mean only progress moved.
     */
    fun withoutProgress(): WearSnapshot = copy(
        seq = 0,
        generatedAt = 0,
        episodes = episodes.map { it.copy(position = 0, lastPlayed = 0) },
    )

    /** The content alone, without [seq] and [generatedAt], for "has anything changed?". */
    fun content(): WearSnapshot = copy(seq = 0, generatedAt = 0)

    companion object {
        const val VERSION = 1
    }
}

/** Gzipped JSON; unknown fields are ignored so either side can be updated first. */
object SnapshotCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun encode(snapshot: WearSnapshot): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(json.encodeToString(WearSnapshot.serializer(), snapshot).toByteArray()) }
        return out.toByteArray()
    }

    fun decode(bytes: ByteArray): WearSnapshot {
        val text = GZIPInputStream(ByteArrayInputStream(bytes)).use { it.readBytes().decodeToString() }
        return json.decodeFromString(WearSnapshot.serializer(), text)
    }
}
