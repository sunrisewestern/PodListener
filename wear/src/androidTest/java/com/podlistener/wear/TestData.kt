package com.podlistener.wear

import androidx.test.platform.app.InstrumentationRegistry
import com.podlistener.sync.SyncEpisode
import com.podlistener.sync.SyncQueue
import com.podlistener.sync.SyncQueueItem
import com.podlistener.sync.WearSnapshot
import com.podlistener.wear.data.WatchDatabase

/** Installs a container on an in-memory database with no Data Layer, so tests never see real data. */
fun installTestContainer(): WatchContainer {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val container = WatchContainer(WatchDatabase.inMemory(context), snapshots = null)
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
    generatedAt: Long = 1_000,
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
