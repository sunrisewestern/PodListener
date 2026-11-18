package com.podlistener.wear

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.Asset
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import com.podlistener.data.db.AppDatabase
import com.podlistener.data.db.EpisodeState
import com.podlistener.data.db.QueueEntity
import com.podlistener.data.db.QueueItemEntity
import com.podlistener.data.db.SyncEpisodeRow
import com.podlistener.playback.PlaybackPrefs
import com.podlistener.settings.SettingsValues
import com.podlistener.sync.SnapshotCodec
import com.podlistener.sync.SyncEpisode
import com.podlistener.sync.SyncEpisodeState
import com.podlistener.sync.SyncPaths
import com.podlistener.sync.SyncQueue
import com.podlistener.sync.SyncQueueItem
import com.podlistener.sync.SyncSettings
import com.podlistener.sync.WearSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

/**
 * Keeps the watch's copy of the library current: watches the queues, the queued episodes, the
 * active queue and the settings, and publishes a [WearSnapshot] whenever they change.
 *
 * Changes are debounced by [debounceMs]. While something plays, the 10 s position saves change the
 * queued episodes all the time; if only positions moved, a publish waits until [progressIntervalMs]
 * after the previous one (a newer change replaces the waiting one, so the last position always goes out).
 */
@OptIn(FlowPreview::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WearSyncPublisher(
    private val database: AppDatabase,
    private val playbackPrefs: PlaybackPrefs,
    private val settings: Flow<SettingsValues>,
    private val sink: suspend (ByteArray) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val debounceMs: Long = 2_000,
    private val progressIntervalMs: Long = 30_000,
) {
    private var lastPublished: WearSnapshot? = null
    private var lastPublishedAt = 0L

    fun start(scope: CoroutineScope) {
        scope.launch {
            // collectLatest: a newer snapshot cancels one still waiting out the progress interval.
            snapshots().collectLatest { publishThrottled(it) }
        }
    }

    /**
     * Publishes [snapshot] unless its content is what was last published (also across restarts:
     * the hash is kept in sync_meta). If only positions moved, waits for the progress interval.
     */
    suspend fun publishThrottled(snapshot: WearSnapshot) {
        val meta = database.syncMetaDao().get() ?: return
        val content = SnapshotCodec.encode(snapshot.content())
        val hash = sha256(content)
        if (hash == meta.lastPublishedHash) return
        val previous = lastPublished
        if (previous != null && previous.withoutProgress() == snapshot.withoutProgress()) {
            val wait = lastPublishedAt + progressIntervalMs - now()
            if (wait > 0) delay(wait)
        }
        val numbered = snapshot.copy(seq = meta.snapshotSeq + 1, generatedAt = now())
        try {
            sink(SnapshotCodec.encode(numbered))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // No watch, no Wear OS app or Play services: nothing to sync to. The next change retries.
            Log.d(TAG, "Couldn't publish the watch snapshot: ${e.message}")
            return
        }
        database.syncMetaDao().setPublished(numbered.seq, hash)
        lastPublished = numbered
        lastPublishedAt = now()
    }

    /**
     * The current snapshot (without [WearSnapshot.seq]) every time the synced data changes. Only
     * the synced values are compared, so writes to other columns (download progress every half
     * second, show notes on refresh) don't reset the debounce.
     */
    fun snapshots(): Flow<WearSnapshot> {
        val queueDao = database.queueDao()
        val library = combine(
            queueDao.observeQueues(),
            queueDao.observeAllItems(),
            queueDao.observeQueuedForSync(),
        ) { queues, items, episodes -> Library(queues, items, episodes.map { it.toSync() }) }
        val prefs = combine(
            playbackPrefs.activeQueue,
            playbackPrefs.lastEpisode,
            playbackPrefs.speedFlow,
        ) { queue, last, speed -> Prefs(queue, last, speed) }
        return combine(
            library,
            database.syncMetaDao().observe().filterNotNull().map { it.libraryEpoch },
            prefs,
            settings.map { SyncSettings(1f, it.removeFinishedFromQueue, it.nearEndSeconds, it.deleteDownloadAfterPlayed) },
        ) { lib, epoch, p, s -> Inputs(lib, epoch, p, s.copy(defaultSpeed = p.speed)) }
            .distinctUntilChanged()
            .debounce(debounceMs)
            .mapLatest { build(it) }
    }

    private data class Library(
        val queues: List<QueueEntity>,
        val items: List<QueueItemEntity>,
        val episodes: List<SyncEpisode>,
    )

    private data class Prefs(val activeQueueId: Long, val lastEpisodeId: Long?, val speed: Float)

    private data class Inputs(val library: Library, val epoch: String, val prefs: Prefs, val settings: SyncSettings)

    private suspend fun build(inputs: Inputs): WearSnapshot {
        val (lib, epoch, prefs, settings) = inputs
        val itemsByQueue = lib.items.groupBy { it.queueId }
        val episodes = lib.episodes.toMutableList()
        val nowPlaying = prefs.lastEpisodeId?.let { id ->
            episodes.firstOrNull { it.id == id }
                ?: database.queueDao().syncEpisode(id)?.toSync()?.also { episodes += it }
        }
        return WearSnapshot(
            libraryEpoch = epoch,
            generatedAt = now(),
            activeQueueId = prefs.activeQueueId,
            activeQueueUpdatedAt = playbackPrefs.activeQueueUpdatedAt,
            settings = settings,
            queues = lib.queues.map { q ->
                SyncQueue(
                    id = q.id,
                    name = q.name,
                    sortIndex = q.sortIndex,
                    reorderedAt = q.reorderedAt,
                    items = itemsByQueue[q.id].orEmpty().sortedBy { it.position }
                        .map { SyncQueueItem(it.episodeId, it.addedAt) },
                )
            },
            episodes = episodes.sortedBy { it.id },
            nowPlayingEpisodeId = nowPlaying?.id,
        )
    }

    private fun SyncEpisodeRow.toSync() = SyncEpisode(
        id = episode.id,
        title = episode.title,
        podcastTitle = feedTitle,
        artworkUrl = episode.imageUrl ?: feedImageUrl,
        mediaUrl = episode.mediaUrl,
        mediaType = episode.mediaType,
        duration = episode.duration,
        pubDate = episode.pubDate,
        position = episode.position,
        lastPlayed = episode.lastPlayed,
        state = when (episode.state) {
            EpisodeState.NEW -> SyncEpisodeState.NEW
            EpisodeState.UNPLAYED -> SyncEpisodeState.UNPLAYED
            EpisodeState.PLAYED -> SyncEpisodeState.PLAYED
        },
        stateUpdatedAt = episode.stateUpdatedAt,
        speed = feedSpeed,
        skipIntroSeconds = skipIntroSeconds,
        skipEndingSeconds = skipEndingSeconds,
    )

    companion object {
        private const val TAG = "WearSync"

        private fun sha256(bytes: ByteArray): String =
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        /** Publishes to the Wearable Data Layer; it delivers to the watch whenever one is connected. */
        fun dataLayerSink(context: Context): suspend (ByteArray) -> Unit {
            val client = Wearable.getDataClient(context.applicationContext)
            return { bytes ->
                val request = PutDataMapRequest.create(SyncPaths.SNAPSHOT).apply {
                    dataMap.putAsset(SyncPaths.SNAPSHOT_ASSET, Asset.createFromBytes(bytes))
                }.asPutDataRequest().setUrgent()
                client.putDataItem(request).await()
            }
        }
    }
}
