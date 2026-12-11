package com.podlistener.wear.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.podlistener.sync.PhoneNowPlaying
import com.podlistener.sync.RemoteCommand
import com.podlistener.sync.RemoteCommandType
import com.podlistener.sync.RemoteStatus
import com.podlistener.wear.data.DownloadEntity
import com.podlistener.wear.data.DownloadStatus
import com.podlistener.wear.data.WatchEpisodeEntity
import com.podlistener.wear.download.WatchDownloads
import com.podlistener.wear.download.WatchSettings
import com.podlistener.wear.download.WatchSettingsValues
import com.podlistener.wear.data.WatchMetaEntity
import com.podlistener.wear.data.WatchQueueEpisode
import com.podlistener.wear.data.WatchQueueWithCount
import com.podlistener.wear.data.WatchRepository
import com.podlistener.wear.playback.LocalState
import com.podlistener.wear.playback.WatchPlayer
import com.podlistener.wear.sync.PhoneLink
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Which device the Player page controls. */
enum class PlaySource { PHONE, WATCH }

/** Media volume range and current step for the volume ring. */
data class VolumeLevel(val current: Int, val min: Int, val max: Int) {
    val range: Int get() = (max - min).coerceAtLeast(1)
    val fraction: Float get() = ((current - min).toFloat() / range).coerceIn(0f, 1f)
    val percent: Int get() = ((current - min) * 100 / range).coerceIn(0, 100)
}

/** What the Player page shows. Times are in phone time, so phone and watch episodes extrapolate alike. */
data class PlayerEpisode(
    val episodeId: Long?,
    val title: String,
    val podcastTitle: String,
    val durationMs: Long,
    val positionMs: Long,
    /** True only while it's really playing (on the phone: reachable and recently heard from). */
    val isPlaying: Boolean,
    val speed: Float,
    /** Phone time when [positionMs] was true (for extrapolating while playing). */
    val positionAt: Long,
) {
    fun positionAt(phoneNow: Long): Long {
        if (!isPlaying) return positionMs
        val p = positionMs + ((phoneNow - positionAt).coerceAtLeast(0) * speed).toLong()
        return if (durationMs > 0) p.coerceAtMost(durationMs) else p
    }
}

data class WatchUiState(
    /** False until the first read of the watch database. */
    val loaded: Boolean = false,
    /** False until the first snapshot from the phone has arrived. */
    val synced: Boolean = false,
    /** The phone is nearby. */
    val connected: Boolean = false,
    val source: PlaySource = PlaySource.WATCH,
    val queues: List<WatchQueueWithCount> = emptyList(),
    val activeQueue: WatchQueueWithCount? = null,
    val episodes: List<WatchQueueEpisode> = emptyList(),
    val player: PlayerEpisode? = null,
    /** The phone is playing (reachable and recently heard from), whatever the page shows. */
    val phonePlaying: Boolean = false,
    /** Playing on the watch is held until headphones are connected. */
    val needsHeadphones: Boolean = false,
    /** Phone clock minus watch clock. */
    val phoneClockOffset: Long = 0,
    /** A command is on its way to the phone. */
    val busy: Boolean = false,
    /** Why the last command didn't work, shown for a few seconds. */
    val message: String? = null,
    /** Downloads by episode URL. */
    val downloads: Map<String, DownloadEntity> = emptyMap(),
    val settings: WatchSettingsValues = WatchSettingsValues(),
    /** Bytes used by finished downloads. */
    val downloadedBytes: Long = 0,
    val phoneVolume: VolumeLevel? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
class WatchViewModel(
    private val repository: WatchRepository,
    private val phone: PhoneLink,
    private val local: StateFlow<LocalState?>,
    private val player: WatchPlayer,
    private val downloads: WatchDownloads,
    private val settings: WatchSettings,
    /** Changes the watch's own volume (+1 / -1 steps). */
    private val localVolume: (Int) -> Unit = {},
    /** The phone has a new library: fetch its snapshot again. */
    private val onEpochMismatch: () -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) : ViewModel() {
    private val meta = repository.observeMeta()
    /** Commands on their way to the phone. */
    private val inFlight = MutableStateFlow(0)
    private val message = MutableStateFlow<String?>(null)
    private var messageJob: Job? = null
    private val phoneVolume = MutableStateFlow<VolumeLevel?>(null)
    private var pendingVolume = 0
    private var volumeJob: Job? = null

    /**
     * The user last chose the watch (so a paused watch episode stays on the Player). Cleared when
     * the phone starts playing after that choice.
     */
    private val preferWatch = MutableStateFlow(false)
    private var preferWatchAt = 0L

    /** Re-evaluates "has the phone gone quiet?" even when nothing else changes. */
    private val ticks = flow {
        while (true) {
            emit(Unit)
            delay(10_000)
        }
    }

    // The phone's current episode (from the snapshot) can be outside the active queue.
    private val snapshotNowPlaying: Flow<WatchEpisodeEntity?> = meta.map { it?.nowPlayingEpisodeId }.distinctUntilChanged()
        .flatMapLatest { id -> if (id == null) flowOf(null) else repository.observeEpisode(id) }

    private val library = combine(meta, repository.observeQueues(), repository.observeActiveQueue(), snapshotNowPlaying) {
            meta, queues, episodes, nowPlaying ->
        Library(meta, queues, episodes, nowPlaying)
    }

    private data class Library(
        val meta: WatchMetaEntity?,
        val queues: List<WatchQueueWithCount>,
        val episodes: List<WatchQueueEpisode>,
        val nowPlaying: WatchEpisodeEntity?,
    )

    private data class Devices(
        val phoneNowPlaying: Pair<PhoneNowPlaying, Long>?,
        val connected: Boolean,
        val local: LocalState?,
        val preferWatch: Boolean,
    )

    private val devices = combine(repository.observePhoneNowPlaying(), phone.connected, local, preferWatch) { p, c, l, w ->
        Devices(p, c, l, w)
    }

    private data class UiStatus(val busy: Boolean, val message: String?, val phoneVolume: VolumeLevel?)

    private val ui = combine(inFlight, message, phoneVolume, ticks) { n, m, pv, _ -> UiStatus(n > 0, m, pv) }

    private data class Storage(val downloads: Map<String, DownloadEntity>, val settings: WatchSettingsValues, val used: Long)

    private val storage = combine(downloads.observeAll(), settings.values) { all, s ->
        Storage(all.associateBy { it.mediaUrl }, s, all.filter { it.status == DownloadStatus.DONE.name }.sumOf { it.bytes })
    }

    val state: StateFlow<WatchUiState> = combine(library, devices, ui, storage) { lib, dev, uiStatus, store ->
        val offset = lib.meta?.phoneClockOffset
            ?: dev.phoneNowPlaying?.let { (p, receivedAt) -> p.positionAt - receivedAt } ?: 0
        val phoneEpisode = phoneEpisode(lib, dev.phoneNowPlaying?.first, dev.connected, offset)
        val l = dev.local
        val source = when {
            l != null && (l.isPlaying || l.playWhenReady) -> PlaySource.WATCH
            !dev.connected -> PlaySource.WATCH
            l != null && dev.preferWatch && phoneEpisode?.isPlaying != true -> PlaySource.WATCH
            else -> PlaySource.PHONE
        }
        val shown = when {
            source == PlaySource.WATCH && l != null -> PlayerEpisode(
                l.episodeId, l.title, l.podcastTitle, l.durationMs, l.positionMs, l.isPlaying, l.speed, l.positionAt + offset,
            )
            else -> phoneEpisode ?: queueEpisode(lib)
        }
        WatchUiState(
            loaded = true,
            synced = lib.meta != null,
            connected = dev.connected,
            source = source,
            queues = lib.queues,
            activeQueue = lib.queues.firstOrNull { it.id == lib.meta?.activeQueueId },
            episodes = lib.episodes,
            player = shown,
            phonePlaying = phoneEpisode?.isPlaying == true,
            needsHeadphones = source == PlaySource.WATCH && l?.needsHeadphones == true,
            phoneClockOffset = offset,
            busy = uiStatus.busy,
            message = uiStatus.message ?: l?.error.takeIf { source == PlaySource.WATCH },
            downloads = store.downloads,
            settings = store.settings,
            downloadedBytes = store.used,
            phoneVolume = uiStatus.phoneVolume,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), WatchUiState())

    init {
        viewModelScope.launch {
            repository.observePhoneNowPlaying().collect { value ->
                val p = value?.first ?: return@collect
                val offset = repository.meta()?.phoneClockOffset ?: 0
                if (p.isPlaying && p.playbackStartedAt - offset > preferWatchAt) preferWatch.value = false
            }
        }
    }

    private fun chooseWatch() {
        preferWatch.value = true
        preferWatchAt = now()
    }

    /** The phone's episode, as it last reported it (null if it has nothing or another library). */
    private fun phoneEpisode(lib: Library, p: PhoneNowPlaying?, connected: Boolean, offset: Long): PlayerEpisode? {
        if (p?.episodeId == null || p.libraryEpoch != lib.meta?.libraryEpoch) return null
        // Judged in phone time: a value read back from the Data Layer's cache may be hours old.
        val fresh = now() + offset - p.positionAt < PhoneNowPlaying.STALE_MS
        val playing = p.isPlaying && fresh && connected
        // Out of reach but recently heard from: probably still playing there, so show where it has
        // got to by now, paused. Gone quiet (app killed): the last position it sent.
        val position = if (p.isPlaying && !playing && fresh) p.positionAt(now() + offset) else p.positionMs
        return PlayerEpisode(p.episodeId, p.title, p.podcastTitle, p.durationMs, position, playing, p.speed, p.positionAt)
    }

    private fun queueEpisode(lib: Library): PlayerEpisode? {
        val e = lib.nowPlaying ?: lib.episodes.firstOrNull()?.episode ?: return null
        return PlayerEpisode(e.id, e.title, e.podcastTitle, e.duration, e.position, false, 1f, 0)
    }

    fun episode(id: Long): Flow<WatchEpisodeEntity?> = repository.observeEpisode(id)

    fun selectQueue(queueId: Long) {
        viewModelScope.launch { repository.selectQueue(queueId) }
    }

    // ---- Player page: goes to whichever device the page shows ----

    fun togglePlay() {
        val s = state.value
        if (s.source == PlaySource.PHONE) return send(RemoteCommandType.TOGGLE)
        if (local.value != null) {
            chooseWatch()
            player.togglePlayPause()
        } else {
            s.player?.episodeId?.let { playOnWatch(it) }
        }
    }

    fun skipBack() = when {
        state.value.source == PlaySource.PHONE -> send(RemoteCommandType.SKIP_BACK)
        local.value != null -> player.skipBack()
        else -> Unit // nothing loaded on the watch
    }

    fun skipForward() = when {
        state.value.source == PlaySource.PHONE -> send(RemoteCommandType.SKIP_FORWARD)
        local.value != null -> player.skipForward()
        else -> Unit
    }

    /** Fetches the phone's current media volume without altering it. */
    fun refreshPhoneVolume() {
        val s = state.value
        if (s.source == PlaySource.PHONE && s.connected) {
            send(RemoteCommandType.VOLUME, direction = 0, quiet = true)
        }
    }

    /** Crown turns come many per second: send the net number of steps every 150 ms. */
    fun volume(direction: Int) {
        if (state.value.source == PlaySource.WATCH) return localVolume(direction)
        phoneVolume.update { level ->
            level?.copy(current = (level.current + direction).coerceIn(level.min, level.max))
        }
        pendingVolume += direction
        if (volumeJob?.isActive == true) return
        volumeJob = viewModelScope.launch {
            delay(150)
            val steps = pendingVolume
            pendingVolume = 0
            if (steps != 0) send(RemoteCommandType.VOLUME, direction = steps, quiet = true)
        }
    }

    /** Long-press Play: play the shown episode on the watch even with the phone around. */
    fun playShownOnWatch() {
        state.value.player?.episodeId?.let { playOnWatch(it) }
    }

    // ---- episode actions ----

    /** Plays on the watch. At most one device plays, so the phone is paused if it is playing. */
    fun playOnWatch(episodeId: Long) {
        chooseWatch()
        if (state.value.phonePlaying) send(RemoteCommandType.PAUSE, quiet = true)
        player.play(episodeId)
    }

    /** Plays [episodeId] on the phone, through the active queue if it's in it. */
    fun playOnPhone(episodeId: Long) {
        preferWatch.value = false
        if (local.value?.let { it.isPlaying || it.playWhenReady } == true) player.pause()
        val inActive = state.value.episodes.any { it.episode.id == episodeId }
        send(RemoteCommandType.PLAY_EPISODE, episodeId = episodeId, queueId = if (inActive) state.value.activeQueue?.id else null)
    }

    /** Played, keeping its position (the live one when it's loaded on the watch). */
    fun markPlayed(episodeId: Long) {
        val livePositionMs = local.value?.takeIf { it.episodeId == episodeId }?.let { playing ->
            val elapsed = if (playing.isPlaying) ((now() - playing.positionAt).coerceAtLeast(0) * playing.speed).toLong() else 0
            playing.positionMs + elapsed
        }
        viewModelScope.launch {
            repository.markPlayed(episodeId, state.value.activeQueue?.id, keepPosition = true, livePositionMs = livePositionMs)
        }
    }

    fun removeFromQueue(episodeId: Long) {
        val q = state.value.activeQueue?.id ?: return
        viewModelScope.launch { repository.removeFromQueue(q, episodeId) }
    }

    fun moveToTop(episodeId: Long) {
        val q = state.value.activeQueue?.id ?: return
        viewModelScope.launch { repository.moveToTop(q, episodeId) }
    }

    // ---- downloads and settings ----

    /** The queue row's download button: download, cancel, or retry. */
    fun toggleDownload(episodeId: Long) {
        viewModelScope.launch {
            val url = repository.episode(episodeId)?.mediaUrl ?: return@launch
            when (downloads.get(url)?.status) {
                null, DownloadStatus.FAILED.name -> {
                    downloads.delete(url) // a failed one starts afresh
                    downloads.request(url)
                    downloads.get(url)?.error?.let { show(it) }
                }
                DownloadStatus.DONE.name -> Unit
                else -> downloads.delete(url)
            }
        }
    }

    fun deleteDownload(episodeId: Long) {
        viewModelScope.launch { repository.episode(episodeId)?.mediaUrl?.let { downloads.delete(it) } }
    }

    fun deleteAllDownloads() {
        viewModelScope.launch { downloads.deleteAll(keepUrl = local.value?.mediaUrl) }
    }

    fun updateSettings(change: (WatchSettingsValues) -> WatchSettingsValues) = settings.update(change)

    private fun send(
        type: RemoteCommandType,
        episodeId: Long? = null,
        queueId: Long? = null,
        direction: Int = 0,
        quiet: Boolean = false,
    ) {
        viewModelScope.launch {
            val epoch = repository.libraryEpoch()
            if (epoch == null) {
                show("Not synced with the phone yet")
                return@launch
            }
            if (!quiet) inFlight.update { it + 1 }
            val sentAt = now()
            val result = try {
                phone.send(RemoteCommand(type, epoch, episodeId = episodeId, queueId = queueId, direction = direction))
            } finally {
                if (!quiet) inFlight.update { it - 1 }
            }
            // A quick round trip measures how far apart the clocks are.
            val receivedAt = now()
            if (result.phoneNow > 0 && receivedAt - sentAt < 2_000) {
                repository.setClockOffset(result.phoneNow - (sentAt + receivedAt) / 2)
            }
            when (result.status) {
                RemoteStatus.OK -> {
                    val v = result.volume
                    val min = result.volumeMin
                    val max = result.volumeMax
                    if (v != null && min != null && max != null) {
                        phoneVolume.value = VolumeLevel(v, min, max.coerceAtLeast(min + 1))
                    }
                }
                RemoteStatus.NEEDS_PHONE -> show(result.message ?: "Open PodListener on your phone")
                RemoteStatus.NOTHING_TO_PLAY -> show("Nothing to play")
                RemoteStatus.EPOCH_MISMATCH -> {
                    onEpochMismatch()
                    show("Syncing with the phone, try again")
                }
                RemoteStatus.ERROR -> show(result.message ?: "Something went wrong")
            }
        }
    }

    private fun show(text: String) {
        message.value = text
        messageJob?.cancel()
        messageJob = viewModelScope.launch {
            delay(4_000)
            message.value = null
        }
    }

    override fun onCleared() {
        player.release()
    }
}
