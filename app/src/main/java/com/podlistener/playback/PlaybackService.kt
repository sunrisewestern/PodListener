// Media3's session APIs used here (library commands, media button preferences, ...) are marked unstable.
@file:OptIn(UnstableApi::class)

package com.podlistener.playback

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.annotation.OptIn
import androidx.car.app.connection.CarConnection
import androidx.core.content.IntentCompat
import androidx.core.net.toUri
import androidx.lifecycle.Observer
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.podlistener.MainActivity
import com.podlistener.PodListenerApp
import com.podlistener.R
import com.podlistener.captions.CaptionRenderersFactory
import com.podlistener.data.FeedRepository
import com.podlistener.data.db.AppDatabase
import com.podlistener.data.db.EpisodeState
import com.podlistener.data.db.EpisodeWithFeed
import com.podlistener.data.db.FeedEntity
import com.podlistener.settings.PlayerControlButton
import com.podlistener.settings.carLayout
import com.podlistener.settings.notificationLayout
import com.podlistener.ui.common.Format
import com.podlistener.wear.PlayerState
import com.podlistener.widget.PodListenerWidget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Owns the ExoPlayer and the MediaSession. The session is what Android's media controls, the lock
 * screen, Bluetooth/headset buttons and Samsung's Now Bar talk to, so everything playback-related
 * (including saving the resume position) happens here rather than in the UI.
 *
 * Controllers send bare MediaItems carrying only the episode id as mediaId; [Callback] resolves them
 * from the database, which also supplies the resume position.
 *
 * It is a library service so Android Auto can browse the queue, inbox, podcasts and downloads
 * ([AutoLibrary]) and search by voice.
 */
class PlaybackService : MediaLibraryService() {

    private lateinit var player: ExoPlayer
    private var session: MediaLibrarySession? = null
    private val library by lazy {
        AutoLibrary(container = { container }, artworkUri = { kind, id, url -> ArtworkProvider.uri(this, kind, id, url) })
    }
    private val scope = MainScope()
    private var progressJob: Job? = null

    /**
     * The queue the current episode is played from, or null. Set when an episode starts: the
     * active queue if the episode is in it. When the episode ends, playback continues there.
     */
    private var playingFromQueueId: Long? = null

    // Sleep timer: counts down only while playing. 0 = off.
    private var sleepRemainingMs = 0L
    private var sleepAtEndOfEpisode = false
    private var sleepJob: Job? = null

    /** The current episode's podcast, for its own speed and skip settings. */
    private var currentFeed: FeedEntity? = null
    private var skipEndingJob: Job? = null
    private var membershipJob: Job? = null
    /** Set first thing in onDestroy: the widget hooks may still be called once, and must not touch a released player. */
    @Volatile private var destroyed = false

    /** Whether the phone is connected to a car (Android Auto or a car running Android). */
    private var carConnected = false
    private val carConnection by lazy { CarConnection(this) }
    private val carConnectionObserver = Observer<Int> { type ->
        val connected = type == CarConnection.CONNECTION_TYPE_PROJECTION || type == CarConnection.CONNECTION_TYPE_NATIVE
        if (connected != carConnected) {
            carConnected = connected
            updateMediaButtonPreferences()
        }
    }
    private var watchedEpisodeId: Long? = null

    private val container get() = (application as PodListenerApp).container
    private val repository: FeedRepository get() = container.feedRepository

    @OptIn(UnstableApi::class)
    private inner class SessionPlayer(wrapped: Player) : ForwardingPlayer(wrapped) {
        override fun getSeekBackIncrement(): Long = container.settings.current.rewindSeconds * 1_000L
        override fun getSeekForwardIncrement(): Long = container.settings.current.fastForwardSeconds * 1_000L

        override fun seekBack() {
            val target = (currentPosition - seekBackIncrement).coerceAtLeast(0)
            seekTo(target)
        }

        override fun seekForward() {
            val d = duration
            val target = currentPosition + seekForwardIncrement
            seekTo(if (d != C.TIME_UNSET && d > 0) target.coerceAtMost(d) else target)
        }

        // Earbuds and other Bluetooth remotes send next/previous (e.g. a double or triple tap).
        // A podcast has no previous/next item, so they jump forward and back like the buttons.
        override fun seekToNext() = seekForward()
        override fun seekToNextMediaItem() = seekForward()
        override fun seekToPrevious() = seekBack()
        override fun seekToPreviousMediaItem() = seekBack()

        override fun getAvailableCommands(): Player.Commands {
            val commands = super.getAvailableCommands()
            return commands.buildUpon()
                .addIf(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_FORWARD in commands)
                .addIf(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_FORWARD in commands)
                .addIf(Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_BACK in commands)
                .addIf(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, Player.COMMAND_SEEK_BACK in commands)
                .build()
        }

        override fun isCommandAvailable(command: Int): Boolean = command in availableCommands
    }


    /** Shared with the player's audio chain; the setting switches it on and off while playing. */
    private val volumeNormalizer = VolumeNormalizer()

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        container.widgetPlaybackSnapshot = ::widgetSnapshot
        container.widgetActionHandler = ::handleWidgetAction
        val initialSettings = container.settings.current
        val captionTap = (application as PodListenerApp).liveCaptions.tap
        volumeNormalizer.enabled = initialSettings.volumeNormalization
        player = ExoPlayer.Builder(this, CaptionRenderersFactory(this, captionTap, volumeNormalizer))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true) // pause when headphones are unplugged
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setSeekBackIncrementMs(initialSettings.rewindSeconds * 1_000L)
            .setSeekForwardIncrementMs(initialSettings.fastForwardSeconds * 1_000L)
            .build()
        player.setPlaybackSpeed(container.playbackPrefs.speed)
        player.addListener(PlayerListener())
        // E.g. a "play" from the watch while the app is in the background: the watch is told to
        // ask for the phone (see RemoteCommandHandler).
        setListener(object : Listener {
            override fun onForegroundServiceStartNotAllowedException() {
                Log.w(TAG, "Not allowed to start playback in the foreground from the background")
                container.backgroundStartBlocked.update { it + 1 }
            }
        })

        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val initialSpeed = container.playbackPrefs.speed
        session = MediaLibrarySession.Builder(this, SessionPlayer(player), Callback())
            .setSessionActivity(openApp)
            .setMediaButtonPreferences(
                buildNotificationMediaButtons(
                    enabled = initialSettings.notificationControlButtons,
                    rewindSeconds = initialSettings.rewindSeconds,
                    fastForwardSeconds = initialSettings.fastForwardSeconds,
                    speed = initialSpeed,
                    sleepActive = false,
                    sleepMinutes = initialSettings.lastSleepTimerMinutes,
                ),
            )
            .build()

        // Global speed changes apply to podcasts using the default speed without overwriting per-podcast overrides.
        val app = application as PodListenerApp
        scope.launch {
            app.containerFlow.filterNotNull().collectLatest { active ->
                active.playbackPrefs.speedFlow.collect { globalSpeed ->
                    if (currentFeed?.playbackSpeed == null && player.playbackParameters.speed != globalSpeed) {
                        player.setPlaybackSpeed(globalSpeed)
                    }
                }
            }
        }
        scope.launch {
            app.containerFlow.filterNotNull().collectLatest { active ->
                active.settings.values.collect {
                    updateMediaButtonPreferences()
                }
            }
        }
        scope.launch {
            app.containerFlow.filterNotNull().collectLatest { active ->
                active.settings.values.map { it.volumeNormalization }.distinctUntilChanged().collect { on ->
                    volumeNormalizer.enabled = on
                }
            }
        }
        // The metronome button shows whether it's running.
        scope.launch {
            app.containerFlow.filterNotNull().collectLatest { active ->
                active.metronome.state.map { it.running }.distinctUntilChanged().collect {
                    updateMediaButtonPreferences()
                }
            }
        }
        carConnection.type.observeForever(carConnectionObserver)
        // Car screens cache the lists they show: tell them when one changes.
        scope.launch {
            app.containerFlow.filterNotNull().collectLatest { active ->
                watchLibraryChanges(active)
            }
        }
    }

    /**
     * Car screens cache the lists they show, so they are told when one changes. Only what a row
     * shows counts: the position saved every few seconds and download progress don't.
     */
    @OptIn(kotlinx.coroutines.FlowPreview::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun watchLibraryChanges(active: com.podlistener.AppContainer) {
        fun rows(list: List<EpisodeWithFeed>) =
            list.take(AutoLibrary.MAX_ITEMS).map { Triple(it.episode.id, it.episode.title, it.episode.state to (it.episode.position > 0)) }

        val activeQueueRows = active.playbackPrefs.activeQueue.flatMapLatest { active.queueRepository.observeQueue(it) }.map(::rows)
        val queues = active.queueRepository.observeQueuesWithCounts()
        val watches: List<Pair<Flow<Any>, (Any) -> Unit>> = listOf(
            combine(queues, activeQueueRows) { q, episodes -> q to episodes } to { value ->
                @Suppress("UNCHECKED_CAST")
                val (q, episodes) = value as Pair<List<com.podlistener.data.db.QueueWithCount>, List<*>>
                notifyChildren(AutoLibrary.QUEUE, episodes.size + q.size - 1)
                q.forEach { notifyChildren(AutoLibrary.QUEUE_PREFIX + it.id, it.size) }
            },
            active.queueRepository.observeInbox().map(::rows) to { value -> notifyChildren(AutoLibrary.INBOX, (value as List<*>).size) },
            active.downloadRepository.observeDownloads().map { list ->
                list.take(AutoLibrary.MAX_ITEMS).map { it.episode.id to it.episode.downloadState }
            } to { value -> notifyChildren(AutoLibrary.DOWNLOADS, (value as List<*>).size) },
        )
        kotlinx.coroutines.coroutineScope {
            for ((flow, onChange) in watches) {
                launch {
                    flow.distinctUntilChanged().drop(1).debounce(LIBRARY_DEBOUNCE_MS)
                        .catch { Log.w(TAG, "Library watch stopped", it) }
                        .collect { onChange(it) }
                }
            }
            // Podcasts: the list itself, and each podcast whose episodes changed (refresh, played).
            launch {
                var previous: Map<Long, List<Any?>>? = null
                active.feedRepository.observeSubscriptions()
                    .map { feeds -> feeds.associate { it.id to listOf<Any?>(it.title, it.unplayedCount, it.newCount) } }
                    .distinctUntilChanged()
                    .debounce(LIBRARY_DEBOUNCE_MS)
                    .catch { Log.w(TAG, "Library watch stopped", it) }
                    .collect { current ->
                        val before = previous
                        previous = current
                        if (before == null) return@collect
                        if (before.keys != current.keys || before.any { (id, v) -> current[id]?.first() != v.first() }) {
                            notifyChildren(AutoLibrary.PODCASTS, current.size)
                        }
                        current.filter { (id, v) -> before[id] != v }.keys.forEach { id ->
                            notifyChildren(AutoLibrary.PODCAST_PREFIX + id, 0)
                        }
                    }
            }
        }
    }

    private fun notifyChildren(parentId: String, count: Int) {
        session?.notifyChildrenChanged(parentId, count.coerceIn(0, AutoLibrary.MAX_ITEMS), null)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away while paused ends the session; while playing, keep going.
        if (!player.playWhenReady || player.mediaItemCount == 0) {
            finishOrSaveProgress()
            publishNowPlaying(isPlaying = false)
            stopSelf()
        }
    }

    /** Widget buttons, run straight on the player (main thread). Returns false to let the widget use a controller. */
    private fun handleWidgetAction(action: String): Boolean {
        if (destroyed || !::player.isInitialized || player.currentMediaItem == null) return false
        when (action) {
            PodListenerWidget.ACTION_PLAY_PAUSE -> when {
                player.isPlaying || player.playWhenReady && player.playbackState != Player.STATE_ENDED -> player.pause()
                // Ended or never prepared: the controller path restores and resumes properly.
                player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED -> return false
                else -> player.play()
            }
            // Through the session player, which applies the configured jump lengths.
            PodListenerWidget.ACTION_REWIND -> (session?.player ?: player).seekBack()
            PodListenerWidget.ACTION_FAST_FORWARD -> (session?.player ?: player).seekForward()
            PodListenerWidget.ACTION_SKIP_EPISODE -> skipCurrentEpisode()
            PodListenerWidget.ACTION_SPEED -> cyclePlaybackSpeed()
            PodListenerWidget.ACTION_SLEEP_TIMER -> toggleSleepTimer()
            else -> return false
        }
        return true
    }

    /** What the widget shows: read straight from the player, so it is right even with no UI connected. */
    private fun widgetSnapshot(): NowPlaying? {
        if (destroyed || !::player.isInitialized) return null
        val item = player.currentMediaItem ?: return null
        val id = item.mediaId.toLongOrNull() ?: return null
        val meta = item.mediaMetadata
        return NowPlaying(
            episodeId = id,
            feedId = currentFeed?.id,
            title = meta.title?.toString().orEmpty(),
            podcast = meta.artist?.toString().orEmpty(),
            artworkUri = meta.artworkUri?.toString(),
            isPlaying = player.isPlaying || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING),
            isBuffering = player.playbackState == Player.STATE_BUFFERING,
            ended = player.playbackState == Player.STATE_ENDED,
            positionMs = player.currentPosition.coerceAtLeast(0),
            durationMs = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: meta.durationMs ?: 0,
            speed = player.playbackParameters.speed,
            sleep = SleepTimer(
                remainingMs = sleepRemainingMs,
                running = sleepRemainingMs > 0 && player.isPlaying,
                publishedAt = SystemClock.elapsedRealtime(),
                endOfEpisode = sleepAtEndOfEpisode,
            ),
        )
    }

    override fun onDestroy() {
        destroyed = true
        container.widgetPlaybackSnapshot = null
        container.widgetActionHandler = null
        carConnection.type.removeObserver(carConnectionObserver)
        saveProgressNow()
        publishNowPlaying(isPlaying = false) // before release, while the item is still loaded
        clearListener()
        progressJob?.cancel()
        session?.release()
        session = null
        player.release()
        scope.cancel()
        super.onDestroy()
    }

    // ---- progress ----

    private fun currentEpisodeId(): Long? = player.currentMediaItem?.mediaId?.toLongOrNull()

    /** Persists the current position. Runs on the app scope so it survives the service dying. */
    private fun saveProgressNow() {
        val id = currentEpisodeId() ?: return
        if (player.playbackState == Player.STATE_ENDED) return // handled by onEpisodeEnded
        // Loaded but never prepared (restored into the mini player on app start): nothing was played.
        if (player.playbackState == Player.STATE_IDLE && !player.playWhenReady && player.playerError == null) return
        val position = player.currentPosition
        val duration = player.duration.takeIf { it != C.TIME_UNSET } ?: 0
        container.enqueueWrite { repository.savePosition(id, position, duration) }
    }

    private fun startProgressUpdates() {
        progressJob?.cancel()
        progressJob = scope.launch {
            while (isActive) {
                delay(PROGRESS_SAVE_INTERVAL_MS)
                saveProgressNow()
                PodListenerWidget.updateAll(this@PlaybackService)
            }
        }
    }

    /** Tells the watch what's playing (see NowPlayingPublisher). */
    private fun publishNowPlaying(isPlaying: Boolean = player.isPlaying) {
        val publisher = container.nowPlayingPublisher ?: return
        val item = player.currentMediaItem
        val meta = item?.mediaMetadata
        publisher.update(
            PlayerState(
                episodeId = item?.mediaId?.toLongOrNull(),
                title = meta?.title?.toString().orEmpty(),
                podcastTitle = meta?.artist?.toString().orEmpty(),
                artworkUrl = meta?.artworkUri?.toString(),
                durationMs = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: meta?.durationMs ?: 0,
                isPlaying = isPlaying,
                positionMs = player.currentPosition.coerceAtLeast(0),
                speed = player.playbackParameters.speed,
                queueId = playingFromQueueId,
            ),
        )
    }

    private inner class PlayerListener : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            if (player.playbackState == Player.STATE_IDLE && player.mediaItemCount == 0) {
                currentFeed = null
                playingFromQueueId = null
                if (sleepRemainingMs > 0L || sleepAtEndOfEpisode) {
                    setSleepTimer(0L, endOfEpisode = false, persistDuration = false)
                }
            }
            if (events.containsAny(
                    Player.EVENT_IS_PLAYING_CHANGED,
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_POSITION_DISCONTINUITY,
                    Player.EVENT_PLAYBACK_PARAMETERS_CHANGED,
                    Player.EVENT_MEDIA_METADATA_CHANGED,
                    Player.EVENT_TIMELINE_CHANGED,
                )
            ) {
                publishNowPlaying()
            }
            watchCurrentEpisodeQueue()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                // At most one device plays: the watch pauses its own playback.
                container.wearLink?.let { link ->
                    container.appScope.launch {
                        runCatching { link.pauseWatch() }.onFailure { Log.d(TAG, "Couldn't reach the watch: ${it.message}") }
                    }
                }
                currentEpisodeId()?.let { id ->
                    val explicit = playingFromQueueId
                    container.enqueueWrite {
                        repository.onPlaybackStarted(id)
                        container.queueRepository.ensureInQueueOnPlay(id, moveToTopIfQueued = false)
                        val resolvedQueueId = resolveQueueFor(id, explicit)
                        if (resolvedQueueId != null) {
                            container.playbackPrefs.setLastEpisodeIdForQueue(resolvedQueueId, id)
                            withContext(Dispatchers.Main) {
                                // Set it when unknown, or fix it when the episode was moved to another queue.
                                if (currentEpisodeId() == id && playingFromQueueId == explicit && resolvedQueueId != explicit) {
                                    playingFromQueueId = resolvedQueueId
                                    publishNowPlaying()
                                }
                            }
                        }
                    }
                }
                maybeAutoStartSleepTimer()
                startProgressUpdates()
            } else {
                progressJob?.cancel()
                saveProgressNow()
            }
            restartSleepCountdown()
            restartSkipEndingWatch()
            PodListenerWidget.updateAll(this@PlaybackService)
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (playWhenReady) {
                currentEpisodeId()?.let { id ->
                    val explicit = playingFromQueueId
                    container.enqueueWrite {
                        container.queueRepository.ensureInQueueOnPlay(id, moveToTopIfQueued = false)
                        val resolvedQueueId = resolveQueueFor(id, explicit)
                        if (resolvedQueueId != null) {
                            container.playbackPrefs.setLastEpisodeIdForQueue(resolvedQueueId, id)
                            withContext(Dispatchers.Main) {
                                // Set it when unknown, or fix it when the episode was moved to another queue.
                                if (currentEpisodeId() == id && playingFromQueueId == explicit && resolvedQueueId != explicit) {
                                    playingFromQueueId = resolvedQueueId
                                    publishNowPlaying()
                                }
                            }
                        }
                    }
                }
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) onEpisodeEnded()
            PodListenerWidget.updateAll(this@PlaybackService)
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int,
        ) {
            PodListenerWidget.updateAll(this@PlaybackService)
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
            val speed = playbackParameters.speed
            val feed = currentFeed
            if (feed?.playbackSpeed != null) {
                // This podcast has its own speed: changing it in the player changes that, not the default.
                if (feed.playbackSpeed != speed) {
                    currentFeed = feed.copy(playbackSpeed = speed)
                    container.enqueueWrite { repository.setFeedSpeed(feed.id, speed) }
                }
            } else {
                container.playbackPrefs.speed = speed
            }
            updateMediaButtonPreferences()
            PodListenerWidget.updateAll(this@PlaybackService)
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.w(TAG, "Playback error for episode ${currentEpisodeId()}: ${error.errorCodeName}", error)
        }
    }

    // ---- queue ----

    private fun onEpisodeEnded() {
        val finished = currentEpisodeId() ?: return
        val explicitQueueId = playingFromQueueId
        val settings = container.settings.current
        // "Sleep at end of episode": stop here instead of continuing with the queue.
        val stopHere = sleepAtEndOfEpisode
        if (stopHere) {
            sleepAtEndOfEpisode = false
            publishSleepTimer()
        }
        container.enqueueWrite {
            val queueId = resolveQueueFor(finished, explicitQueueId)
            repository.markPlayedByPlayer(finished, positionMs = 0, queueId)
            if (settings.deleteDownloadAfterPlayed) container.downloadRepository.deleteIfDownloaded(finished)
            val next = queueId?.let {
                container.queueRepository.advanceAcrossQueues(it, finished, remove = true)
            }
            if (queueId == null) container.queueRepository.removeFromAllQueues(finished)
            if (next == null || stopHere) return@enqueueWrite
            withContext(Dispatchers.Main) {
                // Only if nothing else was started meanwhile.
                if (currentEpisodeId() == finished && player.playbackState == Player.STATE_ENDED) {
                    playingFromQueueId = next.queueId
                    container.playbackPrefs.setLastEpisodeIdForQueue(next.queueId, next.episodeId)
                    if (next.queueId != queueId) {
                        container.playbackPrefs.activeQueueId = next.queueId
                    }
                    playNext(next.episodeId)
                }
            }
        }
    }

    /**
     * Marks the current episode played, keeping its playback position, and advances to the next item
     * in the queue (or stops).
     * Completes with what happened: [EXTRA_SKIP_STATUS] and, when another episode started, its titles.
     */
    private fun skipCurrentEpisode(): Deferred<Bundle> {
        val outcome = CompletableDeferred<Bundle>()
        val finished = currentEpisodeId() ?: return outcome.apply { complete(skipOutcome(SKIP_NOTHING_LOADED)) }
        val stopHere = sleepAtEndOfEpisode
        if (stopHere) {
            sleepAtEndOfEpisode = false
            publishSleepTimer()
        }
        val settings = container.settings.current
        val explicitQueueId = playingFromQueueId
        // The live position (the saved one can be seconds old, or from before a seek while paused).
        val skippedAtMs = player.currentPosition
        player.pause()
        container.enqueueWrite {
            try {
                val queueId = resolveQueueFor(finished, explicitQueueId)
                // Played, but the playback position stays where it was skipped.
                repository.markPlayedByPlayer(finished, skippedAtMs, queueId, keepPosition = true)
                if (settings.deleteDownloadAfterPlayed) container.downloadRepository.deleteIfDownloaded(finished)
                val next = queueId?.let {
                    container.queueRepository.advanceAcrossQueues(it, finished, remove = true)
                }
                if (queueId == null) container.queueRepository.removeFromAllQueues(finished)
                withContext(Dispatchers.Main) {
                    // Something else was loaded meanwhile: that's what plays now.
                    if (currentEpisodeId() != finished) return@withContext outcome.complete(skipOutcome(SKIP_SUPERSEDED))
                    if (next != null && !stopHere) {
                        playingFromQueueId = next.queueId
                        container.playbackPrefs.setLastEpisodeIdForQueue(next.queueId, next.episodeId)
                        if (next.queueId != queueId) {
                            container.playbackPrefs.activeQueueId = next.queueId
                        }
                        playNext(next.episodeId)
                        val metadata = player.currentMediaItem?.mediaMetadata
                        outcome.complete(
                            skipOutcome(SKIP_NEXT_STARTED).apply {
                                putString(EXTRA_EPISODE_TITLE, metadata?.title?.toString())
                                putString(EXTRA_PODCAST_TITLE, (metadata?.artist ?: metadata?.albumTitle)?.toString())
                            },
                        )
                    } else {
                        player.stop()
                        publishNowPlaying(isPlaying = false)
                        if (container.playbackPrefs.lastEpisodeId == finished) {
                            container.playbackPrefs.lastEpisodeId = null
                        }
                        PodListenerWidget.updateAll(this@PlaybackService)
                        outcome.complete(skipOutcome(if (stopHere) SKIP_SLEEP_TIMER else SKIP_END_OF_QUEUES))
                    }
                }
            } finally {
                // A failed write still answers (first completion wins).
                outcome.complete(skipOutcome(SKIP_SUPERSEDED))
            }
        }
        return outcome
    }

    private fun skipOutcome(status: String) = Bundle().apply { putString(EXTRA_SKIP_STATUS, status) }

    /**
     * "Play my queue" from a voice assistant (e.g. Gecko on the glasses): loads the queue [spokenName]
     * names (none: the active queue) where it was left, like the queue shortcut (that queue's last
     * episode if it's still there, else its first unplayed one), paused; the assistant presses play
     * once it has finished speaking. Playback then carries on through that queue. The result's extras
     * say what was loaded, or why nothing was.
     */
    private suspend fun loadQueue(spokenName: String?): SessionResult {
        // Read after earlier writes have landed (a pause's saved position, a skip's "played").
        val writesDone = CompletableDeferred<Unit>()
        container.enqueueWrite { writesDone.complete(Unit) }
        writesDone.await()

        val queues = container.queueRepository.allQueues()
        val activeId = container.playbackPrefs.activeQueueId.takeIf { id -> queues.any { it.id == id } }
            ?: queues.firstOrNull()?.id
            ?: AppDatabase.DEFAULT_QUEUE_ID
        val queueId = QueueVoiceMatch.pick(spokenName, queues.map { QueueVoiceMatch.NamedQueue(it.id, it.name) }, activeId)
            ?: return SessionResult(
                SessionError.ERROR_BAD_VALUE,
                Bundle().apply {
                    putString(EXTRA_LOAD_STATUS, STATUS_NO_QUEUE)
                    putStringArrayList(EXTRA_QUEUE_NAMES, ArrayList(queues.map { it.name }))
                },
            )
        val queueName = container.queueRepository.queueName(queueId)
        val last = container.playbackPrefs.lastEpisodeIdForQueue(queueId)?.takeIf { id ->
            container.queueRepository.contains(queueId, id) && repository.getEpisode(id)?.state != EpisodeState.PLAYED
        }
        val episodeId = last ?: container.queueRepository.firstUnplayedEpisodeId(queueId)
        val item = episodeId?.let { resolve(it) }
        if (episodeId == null || item == null) {
            return SessionResult(
                SessionError.ERROR_BAD_VALUE,
                Bundle().apply {
                    putString(EXTRA_LOAD_STATUS, STATUS_EMPTY_QUEUE)
                    putString(EXTRA_QUEUE_NAME, queueName)
                },
            )
        }
        val position = resumePosition(episodeId)

        // Nothing suspends from here until it's loaded, so no other request can slip in between.
        player.pause()
        container.playbackPrefs.activeQueueId = queueId
        container.playbackPrefs.setLastEpisodeIdForQueue(queueId, episodeId)
        playingFromQueueId = queueId
        // Already loaded and healthy (e.g. paused there): keep its place as it is.
        val keep = currentEpisodeId() == episodeId && player.playerError == null &&
            (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING)
        if (keep) {
            publishNowPlaying(isPlaying = false)
        } else {
            finishOrSaveProgress()
            player.setMediaItem(item, position)
            player.prepare()
            applyFeedSettings(episodeId)
        }
        return SessionResult(
            SessionResult.RESULT_SUCCESS,
            Bundle().apply {
                putString(EXTRA_LOAD_STATUS, STATUS_LOADED)
                putString(EXTRA_QUEUE_NAME, queueName)
                putString(EXTRA_EPISODE_TITLE, item.mediaMetadata.title?.toString())
                putString(EXTRA_PODCAST_TITLE, (item.mediaMetadata.artist ?: item.mediaMetadata.albumTitle)?.toString())
            },
        )
    }

    /**
     * "What's next?" from a voice assistant: the episode that plays when the current one ends (or is
     * skipped), found the same way as then, without changing anything. [EXTRA_PEEK_STATUS] says what
     * was found; with [PEEK_NEXT_UP] come its titles, its queue and whether the sleep timer stops first.
     */
    private suspend fun peekNext(): SessionResult {
        fun answer(status: String) = SessionResult(SessionResult.RESULT_SUCCESS, Bundle().apply { putString(EXTRA_PEEK_STATUS, status) })
        val current = currentEpisodeId() ?: return answer(PEEK_NOTHING_LOADED)
        val stopsFirst = sleepAtEndOfEpisode
        val queueId = resolveQueueFor(current, playingFromQueueId)
        val next = queueId?.let { container.queueRepository.advanceAcrossQueues(it, current, remove = false) }
        val item = next?.let { resolve(it.episodeId) } ?: return answer(PEEK_END_OF_QUEUES)
        return SessionResult(
            SessionResult.RESULT_SUCCESS,
            Bundle().apply {
                putString(EXTRA_PEEK_STATUS, PEEK_NEXT_UP)
                putString(EXTRA_EPISODE_TITLE, item.mediaMetadata.title?.toString())
                putString(EXTRA_PODCAST_TITLE, (item.mediaMetadata.artist ?: item.mediaMetadata.albumTitle)?.toString())
                putString(EXTRA_QUEUE_NAME, container.queueRepository.queueName(next.queueId))
                putBoolean(EXTRA_SLEEP_STOPS_FIRST, stopsFirst)
            },
        )
    }

    private suspend fun playNext(episodeId: Long) {
        val item = resolve(episodeId) ?: return
        val position = resumePosition(episodeId)
        applyFeedSettings(episodeId)
        player.setMediaItem(item, position)
        player.prepare()
        player.play()
        PodListenerWidget.updateAll(this@PlaybackService)
    }

    /** Loads the episode's podcast settings and applies its speed (or the default speed). */
    private suspend fun applyFeedSettings(episodeId: Long) {
        // A different episode has its own loudness; a seek within one keeps what was measured.
        if (episodeId != container.playbackPrefs.lastEpisodeId) volumeNormalizer.requestReset()
        val feed = repository.getEpisode(episodeId)?.let { repository.getFeed(it.feedId) }
        currentFeed = feed
        container.playbackPrefs.lastEpisodeId = episodeId
        player.setPlaybackSpeed(feed?.playbackSpeed ?: container.playbackPrefs.speed)
        updateMediaButtonPreferences()
        PodListenerWidget.updateAll(this@PlaybackService)
    }

    /** "Skip ending": jump to the end once the last N seconds start; the normal end handling follows. */
    private fun restartSkipEndingWatch() {
        skipEndingJob?.cancel()
        val skipMs = (currentFeed?.skipEndingSeconds ?: 0) * 1_000L
        if (skipMs <= 0 || !player.isPlaying) return
        skipEndingJob = scope.launch {
            while (isActive) {
                val duration = player.duration
                if (duration != C.TIME_UNSET && duration > skipMs && player.currentPosition >= duration - skipMs) {
                    player.seekTo(duration)
                    break
                }
                delay(500)
            }
        }
    }

    /**
     * Moving on from an episode with under the "near the end" setting left counts as finishing it (AntennaPod's
     * "smart mark as played"): played, out of the queue, download deleted, as the settings say.
     */
    private fun finishIfNearEnd(): Boolean {
        val id = currentEpisodeId() ?: return false
        if (player.playbackState == Player.STATE_ENDED || player.playbackState == Player.STATE_IDLE) return false
        val duration = player.duration
        if (duration == C.TIME_UNSET || duration <= 0) return false
        val nearEndMs = container.settings.current.nearEndSeconds * 1_000L
        if (nearEndMs <= 0 || duration - player.currentPosition >= nearEndMs) return false
        // An episode shorter than the threshold isn't "nearly done" just because it was opened.
        if (player.currentPosition < duration / 2) return false
        val explicitQueueId = playingFromQueueId
        val settings = container.settings.current
        container.enqueueWrite {
            repository.markPlayedByPlayer(id, positionMs = 0, resolveQueueFor(id, explicitQueueId))
            if (settings.deleteDownloadAfterPlayed) container.downloadRepository.deleteIfDownloaded(id)
            explicitQueueId?.let { container.queueRepository.remove(it, id) }
            container.queueRepository.removeFromAllQueues(id)
        }
        return true
    }

    /** Leaving the current episode: finished if nearly done, otherwise remember the position. */
    private fun finishOrSaveProgress() {
        if (!finishIfNearEnd()) saveProgressNow()
    }

    /**
     * The queue [episodeId] is playing from: [current] while the episode is still in it, otherwise
     * wherever it is now (it may have been moved to another queue while playing).
     */
    private suspend fun resolveQueueFor(episodeId: Long, current: Long?): Long? {
        if (current != null && container.queueRepository.contains(current, episodeId)) return current
        // In no queue any more (removed while playing): keep going with the queue it came from.
        return queueContextFor(episodeId) ?: current
    }

    /**
     * Follows the current episode's queue membership, so moving it to another queue while it plays
     * makes that queue the one playback continues in.
     */
    private fun watchCurrentEpisodeQueue() {
        val id = currentEpisodeId()
        if (id == watchedEpisodeId) return
        watchedEpisodeId = id
        membershipJob?.cancel()
        if (id == null) return
        membershipJob = scope.launch {
            container.queueRepository.observeMembership(id).distinctUntilChanged().collect { queueIds ->
                val playing = playingFromQueueId ?: return@collect
                if (currentEpisodeId() != id || queueIds.isEmpty() || playing in queueIds) return@collect
                val active = container.playbackPrefs.activeQueueId
                val moved = if (active in queueIds) active else queueContextFor(id) ?: queueIds.first()
                // queueContextFor suspended: only apply if nothing changed meanwhile.
                if (currentEpisodeId() != id || playingFromQueueId != playing) return@collect
                playingFromQueueId = moved
                container.playbackPrefs.setLastEpisodeIdForQueue(moved, id)
                publishNowPlaying()
            }
        }
    }

    private suspend fun queueContextFor(episodeId: Long): Long? {
        val active = container.playbackPrefs.activeQueueId
        if (container.queueRepository.contains(active, episodeId)) return active
        for (q in container.database.queueDao().getQueues()) {
            if (container.queueRepository.contains(q.id, episodeId)) return q.id
        }
        return null
    }

    // ---- sleep timer ----

    private fun maybeAutoStartSleepTimer() {
        if (sleepRemainingMs > 0L || sleepAtEndOfEpisode) return
        val settings = container.settings.current
        if (!settings.shouldAutoStartSleepTimer()) return
        val minutes = settings.lastSleepTimerMinutes.coerceAtLeast(1)
        sleepRemainingMs = minutes * 60_000L
        sleepAtEndOfEpisode = false
    }

    private fun setSleepTimer(durationMs: Long, endOfEpisode: Boolean, persistDuration: Boolean = true) {
        sleepRemainingMs = durationMs.coerceAtLeast(0)
        sleepAtEndOfEpisode = endOfEpisode
        if (persistDuration && !endOfEpisode && durationMs >= 60_000L) {
            val minutes = (durationMs / 60_000L).toInt().coerceAtLeast(1)
            if (container.settings.current.lastSleepTimerMinutes != minutes) {
                container.settings.update { it.copy(lastSleepTimerMinutes = minutes) }
            }
        }
        restartSleepCountdown()
    }

    private fun restartSleepCountdown() {
        sleepJob?.cancel()
        sleepJob = null
        if (sleepRemainingMs > 0 && player.isPlaying) {
            sleepJob = scope.launch {
                var last = SystemClock.elapsedRealtime()
                while (isActive && sleepRemainingMs > 0) {
                    delay(sleepRemainingMs.coerceAtMost(1_000))
                    val now = SystemClock.elapsedRealtime()
                    sleepRemainingMs -= now - last
                    last = now
                }
                if (sleepRemainingMs <= 0) {
                    sleepRemainingMs = 0
                    player.pause() // also republishes via onIsPlayingChanged
                }
            }
        }
        publishSleepTimer()
    }

    /** Controllers read the timer from the session extras (see [PlaybackController]). */
    private fun publishSleepTimer() {
        session?.setSessionExtras(
            Bundle().apply {
                putLong(EXTRA_SLEEP_REMAINING_MS, sleepRemainingMs)
                putBoolean(EXTRA_SLEEP_RUNNING, sleepRemainingMs > 0 && player.isPlaying)
                putLong(EXTRA_SLEEP_PUBLISHED_AT, SystemClock.elapsedRealtime())
                putBoolean(EXTRA_SLEEP_END_OF_EPISODE, sleepAtEndOfEpisode)
            },
        )
        updateMediaButtonPreferences()
        PodListenerWidget.updateAll(this)
    }

    private fun cyclePlaybackSpeed() {
        val speeds = container.settings.current.availableSpeeds
        if (speeds.isEmpty()) return
        val current = player.playbackParameters.speed
        val index = speeds.indexOfFirst { abs(it - current) < 0.01f }
        val next = speeds[(index + 1) % speeds.size]
        player.setPlaybackSpeed(next)
    }

    private fun toggleSleepTimer() {
        val active = sleepRemainingMs > 0L || sleepAtEndOfEpisode
        if (active) {
            setSleepTimer(0L, endOfEpisode = false, persistDuration = false)
        } else {
            val minutes = container.settings.current.lastSleepTimerMinutes.coerceAtLeast(1)
            setSleepTimer(minutes * 60_000L, endOfEpisode = false, persistDuration = false)
        }
    }

    @OptIn(UnstableApi::class)
    private fun updateMediaButtonPreferences() {
        val s = session ?: return
        val settings = container.settings.current
        // One button set reaches every system controller (notification, Now Bar, car), so the car
        // arrangement is used only while a car is connected.
        val build = if (carConnected) ::buildCarMediaButtons else ::buildNotificationMediaButtons
        val buttons = build(
            settings.notificationControlButtons,
            settings.rewindSeconds,
            settings.fastForwardSeconds,
            player.playbackParameters.speed,
            sleepRemainingMs > 0L || sleepAtEndOfEpisode,
            settings.lastSleepTimerMinutes,
            container.metronome.current.running,
        )
        s.setMediaButtonPreferences(buttons)
        s.mediaNotificationControllerInfo?.let { s.setMediaButtonPreferences(it, buttons) }
    }

    // ---- session callback ----

    private inner class Callback : MediaLibrarySession.Callback {

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            // No previous/next for controllers that show buttons (notification, Now Bar, car): those
            // slots go to the rewind/forward buttons. Others, like Bluetooth earbuds, keep them; the
            // session player turns them into rewind/fast-forward. Queues advance on their own.
            val showsButtons = session.isMediaNotificationController(controller) ||
                session.isAutoCompanionController(controller) ||
                session.isAutomotiveController(controller)
            val playerCommands = if (showsButtons) {
                MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                    .removeAll(
                        Player.COMMAND_SEEK_TO_PREVIOUS,
                        Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                        Player.COMMAND_SEEK_TO_NEXT,
                        Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    )
                    .build()
            } else {
                MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
            }
            // Browsing lists the library (subscriptions, queues, inbox): only for this app, the
            // system and known car/assistant browsers, not any app that connects.
            val base = if (mayBrowse(controller)) {
                MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS
            } else {
                MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
            }
            val sessionCommands = base.buildUpon()
                .add(SessionCommand(ACTION_SLEEP_TIMER, Bundle.EMPTY))
                .add(SessionCommand(ACTION_SKIP_EPISODE, Bundle.EMPTY))
                .apply {
                    // It names the queues and what's in them, so not for any app that connects.
                    if (mayBrowse(controller) || controller.packageName in VOICE_ASSISTANTS) {
                        add(SessionCommand(ACTION_LOAD_QUEUE, Bundle.EMPTY))
                        add(SessionCommand(ACTION_PEEK_NEXT, Bundle.EMPTY))
                    }
                }
                .add(SessionCommand(ACTION_CYCLE_SPEED, Bundle.EMPTY))
                .add(SessionCommand(ACTION_TOGGLE_SLEEP_TIMER, Bundle.EMPTY))
                .add(SessionCommand(ACTION_TOGGLE_METRONOME, Bundle.EMPTY))
                .add(SessionCommand(ACTION_PLACEHOLDER, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailablePlayerCommands(playerCommands)
                .setAvailableSessionCommands(sessionCommands)
                .build()
        }

        /**
         * Earbud next/previous keys (double / triple tap) reach Media3 as the notification
         * controller's skip commands, which it doesn't have, so they'd be dropped: jump instead.
         */
        @OptIn(UnstableApi::class)
        override fun onMediaButtonEvent(
            session: MediaSession,
            controllerInfo: MediaSession.ControllerInfo,
            intent: Intent,
        ): Boolean {
            val event = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                ?: return false
            val forward = when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD -> true
                KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD -> false
                else -> return false
            }
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                if (forward) session.player.seekForward() else session.player.seekBack()
            }
            return true
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            return when (customCommand.customAction) {
                ACTION_SLEEP_TIMER -> {
                    setSleepTimer(
                        durationMs = args.getLong(ARG_SLEEP_DURATION_MS, 0),
                        endOfEpisode = args.getBoolean(ARG_SLEEP_END_OF_EPISODE, false),
                    )
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                // Answers once it's done, saying what came next (for voice assistants).
                ACTION_SKIP_EPISODE -> scope.future {
                    SessionResult(SessionResult.RESULT_SUCCESS, skipCurrentEpisode().await())
                }
                ACTION_LOAD_QUEUE -> scope.future { loadQueue(args.getString(ARG_QUEUE_NAME)) }
                ACTION_PEEK_NEXT -> scope.future { peekNext() }
                ACTION_CYCLE_SPEED -> {
                    cyclePlaybackSpeed()
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                ACTION_TOGGLE_SLEEP_TIMER -> {
                    toggleSleepTimer()
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                ACTION_TOGGLE_METRONOME -> {
                    container.metronome.toggle()
                    Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                }
                ACTION_PLACEHOLDER -> Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                else -> Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
            }
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaItemsWithStartPosition> {
            // Remember where we were in the episode being replaced (or finish it if nearly done).
            // (Done once the request is known to be playable, while the old episode is still loaded.)
            val external = controller.packageName != packageName
            return scope.future {
                val ids = mediaItems.mapNotNull { it.mediaId.toLongOrNull() }
                    .ifEmpty { listOfNotNull(voiceRequestEpisode(mediaItems)) }
                val resolved = ids.mapNotNull { resolve(it) }
                require(resolved.isNotEmpty()) { "No playable episode for ${mediaItems.map { it.mediaId }}" }
                finishOrSaveProgress()
                val index = if (startIndex in resolved.indices) startIndex else 0
                val episodeId = resolved[index].mediaId.toLong()
                // The app places episodes in a queue itself (PlaybackController.play); a car
                // screen or voice request gets the same: moved or added to the top of its queue.
                if (external) container.queueRepository.ensureInQueueOnPlay(episodeId)
                playingFromQueueId = queueContextFor(episodeId)
                playingFromQueueId?.let { container.playbackPrefs.setLastEpisodeIdForQueue(it, episodeId) }
                val position = if (startPositionMs != C.TIME_UNSET && startPositionMs > 0) {
                    startPositionMs
                } else {
                    resumePosition(episodeId)
                }
                applyFeedSettings(episodeId)
                MediaItemsWithStartPosition(resolved.map { it }, index, position)
            }
        }

        /**
         * System media controls (the resume card after a reboot, a headset/Bluetooth play button
         * with nothing loaded) ask the app what to play: the last episode, where it was left.
         */
        @Suppress("OVERRIDE_DEPRECATION")
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): ListenableFuture<MediaItemsWithStartPosition> = scope.future {
            val episodeId = container.playbackPrefs.lastEpisodeId
            val item = episodeId?.let { resolve(it) } ?: throw UnsupportedOperationException("Nothing played yet")
            container.queueRepository.ensureInQueueOnPlay(episodeId, moveToTopIfQueued = false)
            playingFromQueueId = queueContextFor(episodeId)
            playingFromQueueId?.let { container.playbackPrefs.setLastEpisodeIdForQueue(it, episodeId) }
            val position = resumePosition(episodeId)
            applyFeedSettings(episodeId)
            MediaItemsWithStartPosition(listOf(item), 0, position)
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> = scope.future {
            mediaItems.mapNotNull { item -> item.mediaId.toLongOrNull()?.let { resolve(it) } }.toMutableList()
        }

        // ---- library (Android Auto) ----

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(
                LibraryResult.ofItem(
                    library.root(recent = params?.isRecent == true),
                    // Legacy browsers (Android Auto) read the style hints from the root's params.
                    LibraryParams.Builder()
                        .setRecent(params?.isRecent == true)
                        .setOffline(params?.isOffline == true)
                        .setSuggested(params?.isSuggested == true)
                        .setExtras(AutoLibrary.rootStyleExtras())
                        .build(),
                ),
            )

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> = scope.future {
            val item = library.item(mediaId)
            if (item == null) {
                LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
            } else {
                grantArtwork(browser, listOf(item))
                LibraryResult.ofItem(item, null)
            }
        }

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            val children = library.children(parentId)
            if (children == null) {
                LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
            } else {
                val pageItems = page(children, page, pageSize)
                grantArtwork(browser, pageItems)
                LibraryResult.ofItemList(pageItems, params)
            }
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> = scope.future {
            session.notifySearchResultChanged(browser, query, library.search(query).size, params)
            LibraryResult.ofVoid()
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            val pageItems = page(library.search(query), page, pageSize)
            grantArtwork(browser, pageItems)
            LibraryResult.ofItemList(pageItems, params)
        }
    }

    private fun page(items: List<MediaItem>, page: Int, pageSize: Int): List<MediaItem> {
        if (pageSize <= 0 || pageSize == Int.MAX_VALUE) return items
        val from = page.toLong() * pageSize
        if (page < 0 || from >= items.size) return emptyList()
        return items.subList(from.toInt(), minOf(items.size, from.toInt() + pageSize))
    }

    private val artworkGrantedTo = mutableSetOf<String>()

    /**
     * Browse icons are content URIs of [ArtworkProvider]; the browsing app needs read access.
     * One prefix grant per app covers all artwork, so this is a binder call per app, not per row.
     */
    private fun grantArtwork(browser: MediaSession.ControllerInfo, items: List<MediaItem>) {
        if (items.none { it.mediaMetadata.artworkUri != null }) return
        // Android Auto renders in its own package, whatever name the connection reports.
        for (pkg in listOf(browser.packageName, ANDROID_AUTO_PACKAGE)) {
            if (pkg == packageName || !artworkGrantedTo.add(pkg)) continue
            if (!ArtworkProvider.grantAll(this, pkg)) artworkGrantedTo.remove(pkg)
        }
    }

    @OptIn(UnstableApi::class)
    private fun mayBrowse(controller: MediaSession.ControllerInfo): Boolean =
        controller.packageName == packageName ||
            controller.packageName in TRUSTED_BROWSERS ||
            controller.isTrusted

    /**
     * A voice request ("play <podcast> on PodListener") arrives as one item with no media id and
     * the spoken words as its search query. No words: carry on with the last episode.
     */
    private suspend fun voiceRequestEpisode(mediaItems: List<MediaItem>): Long? {
        val request = mediaItems.singleOrNull()?.takeIf { it.mediaId.isEmpty() } ?: return null
        // No search query at all is not a voice request (e.g. a legacy "play this URI").
        val query = request.requestMetadata.searchQuery ?: return null
        return if (query.isBlank()) container.playbackPrefs.lastEpisodeId else library.episodeForVoiceQuery(query)
    }

    private suspend fun resumePosition(episodeId: Long): Long {
        val episode = repository.getEpisode(episodeId) ?: return 0
        // Starting from the very end would end immediately; start over instead.
        val nearEnd = episode.duration > 0 && episode.position >= episode.duration - RESTART_THRESHOLD_MS
        val position = if (nearEnd) 0 else episode.position
        if (position > 0) return position
        // "Skip intro" only applies when starting from the beginning.
        val skipIntroMs = (repository.getFeed(episode.feedId)?.skipIntroSeconds ?: 0) * 1_000L
        return if (episode.duration == 0L || skipIntroMs < episode.duration) skipIntroMs else 0
    }

    private suspend fun resolve(episodeId: Long): MediaItem? {
        val episode = repository.getEpisode(episodeId) ?: return null
        val feed = repository.getFeed(episode.feedId)
        val artwork = episode.imageUrl ?: feed?.imageUrl
        val metadata = MediaMetadata.Builder()
            .setTitle(episode.title)
            .setArtist(feed?.title)
            .setAlbumTitle(feed?.title)
            .setArtworkUri(artwork?.toUri())
            .setMediaType(MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE)
            .setDurationMs(episode.duration.takeIf { it > 0 })
            .setIsPlayable(true)
            .setIsBrowsable(false)
            .setExtras(Bundle().apply { putLong(EXTRA_FEED_ID, episode.feedId) })
            .build()
        return MediaItem.Builder()
            .setMediaId(episode.id.toString())
            .setUri(container.downloadRepository.playbackUri(episode)) // local file once downloaded
            .setMediaMetadata(metadata)
            .build()
    }

    companion object {
        private const val TAG = "PlaybackService"
        private const val ANDROID_AUTO_PACKAGE = "com.google.android.projection.gearhead"
        private const val LIBRARY_DEBOUNCE_MS = 1_000L

        /** Media browsers allowed to list the library besides this app and trusted system controllers. */
        private val TRUSTED_BROWSERS = setOf(
            ANDROID_AUTO_PACKAGE,
            "com.android.car.media", // Android Automotive OS media center
            "com.google.android.carassistant",
            "com.google.android.googlequicksearchbox", // Google Assistant
            "com.android.systemui",
        )
        const val SKIP_BACK_MS = 10_000L
        const val SKIP_FORWARD_MS = 30_000L
        private const val PROGRESS_SAVE_INTERVAL_MS = 10_000L
        private const val RESTART_THRESHOLD_MS = 5_000L

        const val ACTION_SLEEP_TIMER = "com.podlistener.SLEEP_TIMER"
        const val ACTION_SKIP_EPISODE = "com.podlistener.SKIP_EPISODE"

        /** Loads a queue where it was left, without playing it; see [loadQueue]. Arg: [ARG_QUEUE_NAME] (optional). */
        const val ACTION_LOAD_QUEUE = "com.podlistener.LOAD_QUEUE"
        const val ARG_QUEUE_NAME = "queueName"
        const val EXTRA_LOAD_STATUS = "status"
        const val STATUS_LOADED = "loaded"
        const val STATUS_NO_QUEUE = "noQueue"
        const val STATUS_EMPTY_QUEUE = "emptyQueue"
        const val EXTRA_QUEUE_NAME = "queueName"
        const val EXTRA_QUEUE_NAMES = "queueNames"
        const val EXTRA_EPISODE_TITLE = "episodeTitle"
        const val EXTRA_PODCAST_TITLE = "podcastTitle"

        /** What [ACTION_SKIP_EPISODE] did; the result also carries the titles when [SKIP_NEXT_STARTED]. */
        const val EXTRA_SKIP_STATUS = "skipStatus"
        const val SKIP_NEXT_STARTED = "nextStarted"
        const val SKIP_END_OF_QUEUES = "endOfQueues"
        const val SKIP_SLEEP_TIMER = "sleepTimer"
        const val SKIP_NOTHING_LOADED = "nothingLoaded"
        const val SKIP_SUPERSEDED = "superseded"

        /** What plays after the current episode, read-only; see [peekNext]. */
        const val ACTION_PEEK_NEXT = "com.podlistener.PEEK_NEXT"
        const val EXTRA_PEEK_STATUS = "peekStatus"
        const val PEEK_NEXT_UP = "nextUp"
        const val PEEK_END_OF_QUEUES = "endOfQueues"
        const val PEEK_NOTHING_LOADED = "nothingLoaded"
        const val EXTRA_SLEEP_STOPS_FIRST = "sleepStopsFirst"

        /** Voice assistants that may load queues by name and ask what's next (they can't browse the library). */
        private val VOICE_ASSISTANTS = setOf("com.glassescompanion.app")
        const val ACTION_CYCLE_SPEED = "com.podlistener.CYCLE_SPEED"
        const val ACTION_TOGGLE_SLEEP_TIMER = "com.podlistener.TOGGLE_SLEEP_TIMER"
        const val ACTION_PLACEHOLDER = "com.podlistener.PLACEHOLDER"
        const val ACTION_TOGGLE_METRONOME = "com.podlistener.TOGGLE_METRONOME"
        const val ARG_SLEEP_DURATION_MS = "durationMs"
        const val ARG_SLEEP_END_OF_EPISODE = "endOfEpisode"
        const val EXTRA_SLEEP_REMAINING_MS = "sleepRemainingMs"
        const val EXTRA_SLEEP_RUNNING = "sleepRunning"
        const val EXTRA_SLEEP_PUBLISHED_AT = "sleepPublishedAt"
        const val EXTRA_SLEEP_END_OF_EPISODE = "sleepEndOfEpisode"
        const val EXTRA_FEED_ID = "feedId"

        fun buildNotificationMediaButtons(
            enabled: Set<PlayerControlButton>,
            rewindSeconds: Int,
            fastForwardSeconds: Int,
            speed: Float,
            sleepActive: Boolean,
            sleepMinutes: Int,
            metronomeOn: Boolean = false,
        ): List<CommandButton> {
            // Each button gets exactly the slot of its place (see NotificationLayout): Media3 sends
            // the back one, the forward one, then the overflow ones in list order.
            val layout = notificationLayout(enabled)
            fun build(button: PlayerControlButton, slot: Int) =
                commandButton(button, slot, rewindSeconds, fastForwardSeconds, speed, sleepActive, sleepMinutes, metronomeOn)
            return listOfNotNull(
                layout.left?.let { build(it, CommandButton.SLOT_BACK) },
                layout.right?.let { build(it, CommandButton.SLOT_FORWARD) },
                layout.farLeft?.let { build(it, CommandButton.SLOT_OVERFLOW) },
                placeholderButton().takeIf { layout.placeholderFarLeft },
                layout.farRight?.let { build(it, CommandButton.SLOT_OVERFLOW) },
            )
        }

        /** The same buttons arranged for a car screen (see [carLayout]). */
        fun buildCarMediaButtons(
            enabled: Set<PlayerControlButton>,
            rewindSeconds: Int,
            fastForwardSeconds: Int,
            speed: Float,
            sleepActive: Boolean,
            sleepMinutes: Int,
            metronomeOn: Boolean = false,
        ): List<CommandButton> {
            val layout = carLayout(enabled)
            fun build(button: PlayerControlButton, slot: Int) =
                commandButton(button, slot, rewindSeconds, fastForwardSeconds, speed, sleepActive, sleepMinutes, metronomeOn)
            return listOfNotNull(
                layout.back?.let { build(it, CommandButton.SLOT_BACK) },
                layout.forward?.let { build(it, CommandButton.SLOT_FORWARD) },
            ) + layout.extras.map { build(it, CommandButton.SLOT_OVERFLOW) }
        }

        /** Do-nothing app-icon button that fills far left so skip episode can sit far right. */
        @OptIn(UnstableApi::class)
        private fun placeholderButton(): CommandButton = CommandButton.Builder(CommandButton.ICON_UNDEFINED)
            .setCustomIconResId(R.drawable.ic_notification)
            .setDisplayName("PodListener")
            .setSessionCommand(SessionCommand(ACTION_PLACEHOLDER, Bundle.EMPTY))
            .setSlots(CommandButton.SLOT_OVERFLOW)
            .build()

        private fun commandButton(
            button: PlayerControlButton,
            slot: Int,
            rewindSeconds: Int,
            fastForwardSeconds: Int,
            speed: Float,
            sleepActive: Boolean,
            sleepMinutes: Int,
            metronomeOn: Boolean,
        ): CommandButton = when (button) {
            PlayerControlButton.REWIND -> makeSkipBackButton(rewindSeconds, slot)
            PlayerControlButton.FAST_FORWARD -> makeSkipForwardButton(fastForwardSeconds, slot)
            PlayerControlButton.SKIP_EPISODE -> CommandButton.Builder(CommandButton.ICON_NEXT)
                .setDisplayName("Skip episode")
                .setSessionCommand(SessionCommand(ACTION_SKIP_EPISODE, Bundle.EMPTY))
                .setSlots(slot)
                .build()
            PlayerControlButton.SPEED -> CommandButton.Builder(speedCommandIcon(speed))
                .setDisplayName("Speed ${Format.speed(speed)}")
                .setSessionCommand(SessionCommand(ACTION_CYCLE_SPEED, Bundle.EMPTY))
                .setSlots(slot)
                .build()
            PlayerControlButton.SLEEP_TIMER -> CommandButton.Builder(CommandButton.ICON_UNDEFINED)
                .setCustomIconResId(if (sleepActive) R.drawable.ic_notif_sleep_active else R.drawable.ic_notif_sleep)
                .setDisplayName(if (sleepActive) "Cancel sleep timer" else "Sleep timer ${sleepMinutes}m")
                .setSessionCommand(SessionCommand(ACTION_TOGGLE_SLEEP_TIMER, Bundle.EMPTY))
                .setSlots(slot)
                .build()
            PlayerControlButton.METRONOME -> CommandButton.Builder(CommandButton.ICON_UNDEFINED)
                .setCustomIconResId(if (metronomeOn) R.drawable.ic_notif_metronome_active else R.drawable.ic_notif_metronome)
                .setDisplayName(if (metronomeOn) "Stop metronome" else "Start metronome")
                .setSessionCommand(SessionCommand(ACTION_TOGGLE_METRONOME, Bundle.EMPTY))
                .setSlots(slot)
                .build()
        }

        internal fun speedCommandIcon(speed: Float): Int = when {
            abs(speed - 0.5f) < 0.05f -> CommandButton.ICON_PLAYBACK_SPEED_0_5
            abs(speed - 0.8f) < 0.05f -> CommandButton.ICON_PLAYBACK_SPEED_0_8
            abs(speed - 1.0f) < 0.05f -> CommandButton.ICON_PLAYBACK_SPEED_1_0
            abs(speed - 1.2f) < 0.05f -> CommandButton.ICON_PLAYBACK_SPEED_1_2
            abs(speed - 1.5f) < 0.05f -> CommandButton.ICON_PLAYBACK_SPEED_1_5
            abs(speed - 1.8f) < 0.05f -> CommandButton.ICON_PLAYBACK_SPEED_1_8
            abs(speed - 2.0f) < 0.05f -> CommandButton.ICON_PLAYBACK_SPEED_2_0
            else -> CommandButton.ICON_PLAYBACK_SPEED
        }

        /** Media3 icon constant for a jump of [seconds]; the generic one when Media3 has no numbered icon. */
        internal fun skipIconConstant(seconds: Int, forward: Boolean): Int = if (forward) {
            when (seconds) {
                5 -> CommandButton.ICON_SKIP_FORWARD_5
                10 -> CommandButton.ICON_SKIP_FORWARD_10
                15 -> CommandButton.ICON_SKIP_FORWARD_15
                30 -> CommandButton.ICON_SKIP_FORWARD_30
                else -> CommandButton.ICON_SKIP_FORWARD
            }
        } else {
            when (seconds) {
                5 -> CommandButton.ICON_SKIP_BACK_5
                10 -> CommandButton.ICON_SKIP_BACK_10
                15 -> CommandButton.ICON_SKIP_BACK_15
                30 -> CommandButton.ICON_SKIP_BACK_30
                else -> CommandButton.ICON_SKIP_BACK
            }
        }

        /** Our own numbered icon for jump lengths Media3 has none for, or null. */
        internal fun customSkipIconRes(seconds: Int, forward: Boolean): Int? = when (seconds) {
            20 -> if (forward) R.drawable.ic_skip_forward_20 else R.drawable.ic_skip_back_20
            60 -> if (forward) R.drawable.ic_skip_forward_60 else R.drawable.ic_skip_back_60
            else -> null
        }

        /** Drawable for a jump of [seconds], used by the widget. */
        @OptIn(UnstableApi::class)
        internal fun skipIconRes(seconds: Int, forward: Boolean): Int =
            customSkipIconRes(seconds, forward)
                ?: CommandButton.getIconResIdForIconConstant(skipIconConstant(seconds, forward))

        @OptIn(UnstableApi::class)
        private fun makeSkipBackButton(seconds: Int, slot: Int): CommandButton =
            CommandButton.Builder(skipIconConstant(seconds, forward = false))
                .apply { customSkipIconRes(seconds, forward = false)?.let(::setCustomIconResId) }
                .setDisplayName("Rewind $seconds seconds")
                .setPlayerCommand(Player.COMMAND_SEEK_BACK)
                .setSlots(slot)
                .build()

        @OptIn(UnstableApi::class)
        private fun makeSkipForwardButton(seconds: Int, slot: Int): CommandButton =
            CommandButton.Builder(skipIconConstant(seconds, forward = true))
                .apply { customSkipIconRes(seconds, forward = true)?.let(::setCustomIconResId) }
                .setDisplayName("Skip forward $seconds seconds")
                .setPlayerCommand(Player.COMMAND_SEEK_FORWARD)
                .setSlots(slot)
                .build()
    }
}
