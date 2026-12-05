package com.podlistener.wear

import androidx.test.platform.app.InstrumentationRegistry
import com.podlistener.sync.OpsBatch
import com.podlistener.sync.OpsResult
import com.podlistener.sync.OpsStatus
import com.podlistener.sync.PhoneNowPlaying
import com.podlistener.sync.RemoteCommand
import com.podlistener.sync.RemoteResult
import com.podlistener.sync.RemoteStatus
import com.podlistener.sync.SyncEpisode
import com.podlistener.sync.SyncQueue
import com.podlistener.sync.SyncQueueItem
import com.podlistener.sync.WearSnapshot
import com.podlistener.wear.data.WatchDatabase
import com.podlistener.wear.sync.PhoneLink
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.Collections

/** A phone that records commands and answers with [reply]. */
class FakePhone(connected: Boolean = true) : PhoneLink {
    override val connected = MutableStateFlow(connected)
    override val reachable = MutableStateFlow(connected)
    val commands: MutableList<RemoteCommand> = Collections.synchronizedList(mutableListOf())
    val batches: MutableList<OpsBatch> = Collections.synchronizedList(mutableListOf())
    @Volatile var reply = RemoteResult(RemoteStatus.OK)
    /** Null = unreachable; default confirms every op. */
    @Volatile var opsReply: (OpsBatch) -> OpsResult? = { OpsResult(OpsStatus.OK, it.ops.map { op -> op.opId }, System.currentTimeMillis()) }

    override suspend fun sendOps(batch: OpsBatch): OpsResult? {
        batches += batch
        return opsReply(batch)
    }

    override suspend fun send(command: RemoteCommand): RemoteResult {
        commands += command
        return reply
    }
}

/** Installs a container on an in-memory database with no Data Layer, so tests never see real data. */
fun installTestContainer(phone: PhoneLink? = null, autoDownload: Boolean = false): WatchContainer {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val settingsName = "watch-settings-test"
    context.getSharedPreferences(settingsName, android.content.Context.MODE_PRIVATE).edit().clear().commit()
    context.getSharedPreferences("metronome-test", android.content.Context.MODE_PRIVATE).edit().clear().commit()
    val container = WatchContainer(
        context,
        WatchDatabase.inMemory(context),
        snapshots = null,
        phoneLink = phone?.let { p -> { p } },
        requireHeadphones = false, // the emulator has no Bluetooth headphones
        settings = com.podlistener.wear.download.WatchSettings(context, settingsName).apply {
            update { it.copy(autoDownload = autoDownload) }
        },
        downloadDir = java.io.File(context.cacheDir, "test-episodes").apply { deleteRecursively() },
        preferWifiForDownloads = false,
        askForNotificationPermission = false,
        metronome = com.podlistener.metronome.Metronome(context, "metronome-test"),
    )
    (context.applicationContext as WatchApp).container = container
    return container
}

fun episode(id: Long, title: String = "Episode $id", position: Long = 0, duration: Long = 3_600_000) = SyncEpisode(
    id = id, title = title, podcastTitle = "Show $id", mediaUrl = "https://example.com/$id.mp3",
    duration = duration, position = position, pubDate = 1_700_000_000_000,
)

fun snapshot(
    epoch: String = "epoch-1",
    seq: Long = 1,
    generatedAt: Long = System.currentTimeMillis(),
    activeQueueId: Long = 1,
    activeQueueUpdatedAt: Long = 0,
    queues: Map<Pair<Long, String>, List<Long>> = mapOf((1L to "Up next") to listOf(1L, 2L)),
    episodes: List<SyncEpisode> = queues.values.flatten().distinct().map { episode(it) },
    nowPlaying: Long? = null,
) = WearSnapshot(
    libraryEpoch = epoch,
    seq = seq,
    generatedAt = generatedAt,
    activeQueueId = activeQueueId,
    activeQueueUpdatedAt = activeQueueUpdatedAt,
    queues = queues.entries.mapIndexed { i, (key, ids) ->
        SyncQueue(key.first, key.second, sortIndex = i, items = ids.map { SyncQueueItem(it, addedAt = 10) })
    },
    episodes = episodes,
    nowPlayingEpisodeId = nowPlaying,
)

fun phonePlaying(
    episodeId: Long = 9,
    title: String = "From the inbox",
    isPlaying: Boolean = true,
    positionMs: Long = 60_000,
    epoch: String = "epoch-1",
    positionAt: Long = System.currentTimeMillis(),
) = PhoneNowPlaying(
    libraryEpoch = epoch, episodeId = episodeId, title = title, podcastTitle = "Phone show",
    durationMs = 3_600_000, isPlaying = isPlaying, positionMs = positionMs,
    positionAt = positionAt, speed = 1f, playbackStartedAt = positionAt,
)

/** 8 kHz 16-bit mono silence: plays offline in ExoPlayer. */
fun silentWav(name: String, seconds: Int): java.io.File {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val file = java.io.File(context.cacheDir, name)
    val rate = 8_000
    val size = rate * 2 * seconds
    val header = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()); putInt(36 + size); put("WAVE".toByteArray())
        put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1)
        putInt(rate); putInt(rate * 2); putShort(2); putShort(16)
        put("data".toByteArray()); putInt(size)
    }
    java.io.FileOutputStream(file).use {
        it.write(header.array())
        it.write(ByteArray(size))
    }
    return file
}
