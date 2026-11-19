package com.podlistener.playback

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.podlistener.MainActivity
import com.podlistener.PodListenerApp
import com.podlistener.data.FeedRepository
import com.podlistener.data.db.FeedEntity
import com.podlistener.wear.PlayerState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns the ExoPlayer and the MediaSession. The session is what Android's media controls, the lock
 * screen, Bluetooth/headset buttons and Samsung's Now Bar talk to, so everything playback-related
 * (including saving the resume position) happens here rather than in the UI.
 *
 * Controllers send bare MediaItems carrying only the episode id as mediaId; [Callback] resolves them
 * from the database, which also supplies the resume position.
 */
class PlaybackService : MediaSessionService() {

    private lateinit var player: ExoPlayer
    private var session: MediaSession? = null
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

    private val container get() = (application as PodListenerApp).container
    private val repository: FeedRepository get() = container.feedRepository

    override fun onCreate() {
        super.onCreate()
        player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true) // pause when headphones are unplugged
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setSeekBackIncrementMs(SKIP_BACK_MS)
            .setSeekForwardIncrementMs(SKIP_FORWARD_MS)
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
        session = MediaSession.Builder(this, player)
            .setCallback(Callback())
            .setSessionActivity(openApp)
            // −10s / +30s in the notification, lock screen and Now Bar, in place of previous/next.
            .setMediaButtonPreferences(listOf(skipBackButton, skipForwardButton))
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away while paused ends the session; while playing, keep going.
        if (!player.playWhenReady || player.mediaItemCount == 0) {
            finishOrSaveProgress()
            publishNowPlaying(isPlaying = false)
            stopSelf()
        }
    }

    override fun onDestroy() {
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
                    container.enqueueWrite {
                        repository.onPlaybackStarted(id)
                        if (container.queueRepository.ensureInQueueOnPlay(id)) withContext(Dispatchers.Main) {
                            if (playingFromQueueId == null && currentEpisodeId() == id) {
                                playingFromQueueId = com.podlistener.data.db.AppDatabase.DEFAULT_QUEUE_ID
                                publishNowPlaying()
                            }
                        }
                    }
                }
                startProgressUpdates()
            } else {
                progressJob?.cancel()
                saveProgressNow()
            }
            restartSleepCountdown()
            restartSkipEndingWatch()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (playWhenReady) {
                currentEpisodeId()?.let { id ->
                    container.enqueueWrite {
                        if (container.queueRepository.ensureInQueueOnPlay(id)) withContext(Dispatchers.Main) {
                            if (playingFromQueueId == null && currentEpisodeId() == id) {
                                playingFromQueueId = com.podlistener.data.db.AppDatabase.DEFAULT_QUEUE_ID
                                publishNowPlaying()
                            }
                        }
                    }
                }
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) onEpisodeEnded()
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
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.w(TAG, "Playback error for episode ${currentEpisodeId()}: ${error.errorCodeName}", error)
        }
    }

    // ---- queue ----

    private fun onEpisodeEnded() {
        val finished = currentEpisodeId() ?: return
        val queueId = playingFromQueueId
        val settings = container.settings.current
        // "Sleep at end of episode": stop here instead of continuing with the queue.
        val stopHere = sleepAtEndOfEpisode
        if (stopHere) {
            sleepAtEndOfEpisode = false
            publishSleepTimer()
        }
        container.enqueueWrite {
            repository.setPlayed(finished, true)
            if (settings.deleteDownloadAfterPlayed) container.downloadRepository.deleteIfDownloaded(finished)
            val next = queueId?.let {
                container.queueRepository.advance(it, finished, remove = settings.removeFinishedFromQueue)
            }
            if (next == null || stopHere) return@enqueueWrite
            withContext(Dispatchers.Main) {
                // Only if nothing else was started meanwhile.
                if (currentEpisodeId() == finished && player.playbackState == Player.STATE_ENDED) playNext(next)
            }
        }
    }

    private suspend fun playNext(episodeId: Long) {
        val item = resolve(episodeId) ?: return
        val position = resumePosition(episodeId)
        applyFeedSettings(episodeId)
        player.setMediaItem(item, position)
        player.prepare()
        player.play()
    }

    /** Loads the episode's podcast settings and applies its speed (or the default speed). */
    private suspend fun applyFeedSettings(episodeId: Long) {
        val feed = repository.getEpisode(episodeId)?.let { repository.getFeed(it.feedId) }
        currentFeed = feed
        container.playbackPrefs.lastEpisodeId = episodeId
        player.setPlaybackSpeed(feed?.playbackSpeed ?: container.playbackPrefs.speed)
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
        val queueId = playingFromQueueId
        val settings = container.settings.current
        container.enqueueWrite {
            repository.setPlayed(id, true)
            if (settings.deleteDownloadAfterPlayed) container.downloadRepository.deleteIfDownloaded(id)
            if (queueId != null && settings.removeFinishedFromQueue) container.queueRepository.remove(queueId, id)
        }
        return true
    }

    /** Leaving the current episode: finished if nearly done, otherwise remember the position. */
    private fun finishOrSaveProgress() {
        if (!finishIfNearEnd()) saveProgressNow()
    }

    private suspend fun queueContextFor(episodeId: Long): Long? {
        val active = container.playbackPrefs.activeQueueId
        if (container.queueRepository.contains(active, episodeId)) return active
        if (container.queueRepository.contains(com.podlistener.data.db.AppDatabase.DEFAULT_QUEUE_ID, episodeId)) {
            return com.podlistener.data.db.AppDatabase.DEFAULT_QUEUE_ID
        }
        return container.queueRepository.queuesContaining(episodeId).firstOrNull()
    }

    // ---- sleep timer ----

    private fun setSleepTimer(durationMs: Long, endOfEpisode: Boolean) {
        sleepRemainingMs = durationMs.coerceAtLeast(0)
        sleepAtEndOfEpisode = endOfEpisode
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
    }

    // ---- session callback ----

    private inner class Callback : MediaSession.Callback {

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            // No previous/next: those slots go to the −10s/+30s buttons. Queues advance on their own.
            val playerCommands = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS.buildUpon()
                .removeAll(
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                )
                .build()
            val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                .add(SessionCommand(ACTION_SLEEP_TIMER, Bundle.EMPTY))
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailablePlayerCommands(playerCommands)
                .setAvailableSessionCommands(sessionCommands)
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (customCommand.customAction != ACTION_SLEEP_TIMER) {
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_NOT_SUPPORTED))
            }
            setSleepTimer(
                durationMs = args.getLong(ARG_SLEEP_DURATION_MS, 0),
                endOfEpisode = args.getBoolean(ARG_SLEEP_END_OF_EPISODE, false),
            )
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaItemsWithStartPosition> {
            // Remember where we were in the episode being replaced (or finish it if nearly done).
            finishOrSaveProgress()
            return scope.future {
                val ids = mediaItems.mapNotNull { it.mediaId.toLongOrNull() }
                val resolved = ids.mapNotNull { resolve(it) }
                require(resolved.isNotEmpty()) { "No playable episode for ${mediaItems.map { it.mediaId }}" }
                val index = if (startIndex in resolved.indices) startIndex else 0
                val episodeId = resolved[index].mediaId.toLong()
                playingFromQueueId = queueContextFor(episodeId)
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
            container.queueRepository.ensureInQueueOnPlay(episodeId)
            playingFromQueueId = queueContextFor(episodeId)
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
            .build()
        return MediaItem.Builder()
            .setMediaId(episode.id.toString())
            .setUri(container.downloadRepository.playbackUri(episode)) // local file once downloaded
            .setMediaMetadata(metadata)
            .build()
    }

    private val skipBackButton = CommandButton.Builder(CommandButton.ICON_SKIP_BACK_10)
        .setDisplayName("Rewind 10 seconds")
        .setPlayerCommand(Player.COMMAND_SEEK_BACK)
        .setSlots(CommandButton.SLOT_BACK)
        .build()

    private val skipForwardButton = CommandButton.Builder(CommandButton.ICON_SKIP_FORWARD_30)
        .setDisplayName("Skip forward 30 seconds")
        .setPlayerCommand(Player.COMMAND_SEEK_FORWARD)
        .setSlots(CommandButton.SLOT_FORWARD)
        .build()

    companion object {
        private const val TAG = "PlaybackService"
        const val SKIP_BACK_MS = 10_000L
        const val SKIP_FORWARD_MS = 30_000L
        private const val PROGRESS_SAVE_INTERVAL_MS = 10_000L
        private const val RESTART_THRESHOLD_MS = 5_000L

        const val ACTION_SLEEP_TIMER = "com.podlistener.SLEEP_TIMER"
        const val ARG_SLEEP_DURATION_MS = "durationMs"
        const val ARG_SLEEP_END_OF_EPISODE = "endOfEpisode"
        const val EXTRA_SLEEP_REMAINING_MS = "sleepRemainingMs"
        const val EXTRA_SLEEP_RUNNING = "sleepRunning"
        const val EXTRA_SLEEP_PUBLISHED_AT = "sleepPublishedAt"
        const val EXTRA_SLEEP_END_OF_EPISODE = "sleepEndOfEpisode"
    }
}
