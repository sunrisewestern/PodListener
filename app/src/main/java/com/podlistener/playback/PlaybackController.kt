package com.podlistener.playback

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ExecutionException

/** What the UI shows about the current episode. */
data class NowPlaying(
    val episodeId: Long,
    val feedId: Long? = null,
    val title: String,
    val podcast: String,
    val artworkUri: String?,
    val isPlaying: Boolean,
    val isBuffering: Boolean,
    val ended: Boolean,
    val positionMs: Long,
    val durationMs: Long,
    val speed: Float,
    val sleep: SleepTimer = SleepTimer(),
)

/** Sleep timer as published by the service; [remainingMs] was true at [publishedAt] (elapsedRealtime). */
data class SleepTimer(
    val remainingMs: Long = 0,
    val running: Boolean = false,
    val publishedAt: Long = 0,
    val endOfEpisode: Boolean = false,
) {
    val active: Boolean get() = remainingMs > 0 || endOfEpisode

    fun remainingAt(elapsedRealtime: Long): Long =
        if (running) (remainingMs - (elapsedRealtime - publishedAt)).coerceAtLeast(0) else remainingMs
}

/**
 * The UI's handle on [PlaybackService]: a MediaController plus a [state] flow. All methods are
 * main-thread only. Commands issued before the controller has connected are queued.
 */
class PlaybackController(
    private val context: Context,
    private val onPlayEpisode: (Long) -> Unit = {},
    /** The episode to show in the mini player when the app opens with nothing loaded, or null. */
    private val restoreEpisode: suspend () -> Long? = { null },
    /** Fallback episode for explicit Resume actions (shortcut / widget) when nothing was played yet. */
    private val fallbackEpisode: suspend () -> Long? = { null },
) {

    private val _state = MutableStateFlow<NowPlaying?>(null)
    val state: StateFlow<NowPlaying?> = _state.asStateFlow()

    private val _mediaButtonPreferences = MutableStateFlow<List<CommandButton>>(emptyList())
    val mediaButtonPreferences: StateFlow<List<CommandButton>> = _mediaButtonPreferences.asStateFlow()

    private val scope = MainScope()
    private var future: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private val pending = mutableListOf<(MediaController) -> Unit>()
    /** Set by any command: the user (or a test) has taken over, so don't restore on top of it. */
    private var commanded = false
    private var ticker: Job? = null

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = publish()
    }

    @OptIn(UnstableApi::class)
    fun connect() {
        if (future != null) return
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val f = MediaController.Builder(context, token)
            .setListener(object : MediaController.Listener {
                override fun onExtrasChanged(controller: MediaController, extras: Bundle) = publish()

                override fun onMediaButtonPreferencesChanged(
                    controller: MediaController,
                    mediaButtonPreferences: List<CommandButton>,
                ) {
                    _mediaButtonPreferences.value = mediaButtonPreferences
                }
            })
            .buildAsync()
        future = f
        f.addListener({
            if (future !== f) return@addListener // disconnected meanwhile
            val c = try {
                f.get()
            } catch (e: ExecutionException) {
                Log.w(TAG, "Couldn't connect to the playback service", e)
                future = null
                return@addListener
            }
            controller = c
            c.addListener(listener)
            _mediaButtonPreferences.value = c.mediaButtonPreferences
            pending.forEach { it(c) }
            pending.clear()
            publish()
            if (!commanded) restoreLastEpisode(c)
        }, ContextCompat.getMainExecutor(context))
    }

    /**
     * Reopening the app after playback ended its session: load the last episode, paused and not
     * prepared (no buffering, no notification), so the mini player is there to resume it.
     */
    private fun restoreLastEpisode(c: MediaController) {
        if (c.mediaItemCount > 0) return
        scope.launch {
            val id = try {
                restoreEpisode()
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't look up the last episode", e)
                null
            } ?: return@launch
            // Only if nothing was started (or stopped) meanwhile.
            if (controller === c && !commanded && c.mediaItemCount == 0) {
                c.setMediaItem(MediaItem.Builder().setMediaId(id.toString()).build())
            }
        }
    }

    fun disconnect() {
        ticker?.cancel()
        ticker = null
        controller?.removeListener(listener)
        controller = null
        future?.let { MediaController.releaseFuture(it) }
        future = null
        pending.clear()
        _mediaButtonPreferences.value = emptyList()
        commanded = false // the next connection (app reopened) may restore again
    }

    private fun withController(action: (MediaController) -> Unit) {
        commanded = true
        val c = controller
        if (c != null) {
            action(c)
        } else {
            pending += action
            connect()
        }
    }

    /** Plays [episodeId], resuming where it was left; moves/adds it to the top of its queue. */
    fun play(episodeId: Long) {
        onPlayEpisode(episodeId)
        withController { c -> loadAndPlay(c, episodeId) }
    }

    /** Loads [episodeId] and starts playback without triggering [onPlayEpisode] queue placement. */
    private fun loadAndPlay(c: MediaController, episodeId: Long) {
        val current = c.currentMediaItem?.mediaId == episodeId.toString()
        // An ended episode is reloaded: its download may have been deleted, so the URI can differ.
        if (current && c.playbackState != Player.STATE_IDLE && c.playbackState != Player.STATE_ENDED) {
            c.play()
        } else {
            // The service resolves the id to the real URI, metadata and resume position.
            c.setMediaItem(MediaItem.Builder().setMediaId(episodeId.toString()).build())
            c.prepare()
            c.play()
        }
    }

    fun pause() = withController { it.pause() }

    data class Status(val loaded: Boolean, val playing: Boolean)

    /** Whether an episode is loaded and playing, once connected. */
    suspend fun status(): Status = kotlinx.coroutines.suspendCancellableCoroutine { cont ->
        withController { c ->
            if (cont.isActive) cont.resumeWith(Result.success(Status(c.currentMediaItem != null, c.isPlaying)))
        }
    }

    /** Plays [episodeId] from [positionMs] (a timestamp in the show notes). */
    fun playAt(episodeId: Long, positionMs: Long) {
        onPlayEpisode(episodeId)
        withController { c ->
            val current = c.currentMediaItem?.mediaId == episodeId.toString()
            if (current && c.playbackState != Player.STATE_IDLE && c.playbackState != Player.STATE_ENDED) {
                c.seekTo(positionMs)
            } else {
                c.setMediaItem(MediaItem.Builder().setMediaId(episodeId.toString()).build(), positionMs.coerceAtLeast(1))
                c.prepare()
            }
            c.play()
        }
    }

    fun togglePlayPause() = withController { c ->
        when {
            c.isPlaying -> c.pause()
            c.playbackState == Player.STATE_ENDED -> c.currentMediaItem?.mediaId?.toLongOrNull()?.let { loadAndPlay(c, it) }
            // Never prepared (restored on start) or failed: load it afresh so the file, position
            // and queue are current rather than what they were when it was loaded.
            c.playbackState == Player.STATE_IDLE && c.currentMediaItem?.mediaId?.toLongOrNull() != null ->
                loadAndPlay(c, c.currentMediaItem!!.mediaId.toLong())
            else -> c.play()
        }
    }

    /**
     * Resumes the current/last episode (without pausing if already playing), or falls back to
     * [restoreEpisode] / [fallbackEpisode] when nothing is loaded.
     */
    fun resume() = withController { c -> resumeWith(c) }

    /** Pauses if currently playing (or buffering to play); otherwise resumes via [resumeWith]. */
    fun toggleResumeStop() = withController { c ->
        if (c.isPlaying || (c.playWhenReady && c.playbackState == Player.STATE_BUFFERING)) {
            c.pause()
        } else {
            resumeWith(c)
        }
    }

    private fun resumeWith(c: MediaController) {
        val currentId = c.currentMediaItem?.mediaId?.toLongOrNull()
        if (currentId != null) {
            if (!c.isPlaying) {
                when (c.playbackState) {
                    Player.STATE_ENDED, Player.STATE_IDLE -> loadAndPlay(c, currentId)
                    else -> c.play()
                }
            }
        } else {
            scope.launch {
                val id = try {
                    restoreEpisode() ?: fallbackEpisode()
                } catch (e: Exception) {
                    Log.w(TAG, "Couldn't look up episode to resume", e)
                    null
                } ?: return@launch
                withController { active -> loadAndPlay(active, id) }
            }
        }
    }

    fun seekTo(positionMs: Long) = withController { it.seekTo(positionMs) }

    /** Seeks only when [episodeId] is the loaded episode, so a stored position change isn't overwritten by the player. */
    fun seekIfCurrent(episodeId: Long, positionMs: Long) {
        if (_state.value?.episodeId == episodeId) seekTo(positionMs)
    }
    fun skipBack() = withController { it.seekBack() }
    fun skipForward() = withController { it.seekForward() }
    fun skipEpisode() = withController { c ->
        c.sendCustomCommand(SessionCommand(PlaybackService.ACTION_SKIP_EPISODE, Bundle.EMPTY), Bundle.EMPTY)
    }
    fun cycleSpeed() = withController { c ->
        c.sendCustomCommand(SessionCommand(PlaybackService.ACTION_CYCLE_SPEED, Bundle.EMPTY), Bundle.EMPTY)
    }
    fun toggleSleepTimer() = withController { c ->
        c.sendCustomCommand(SessionCommand(PlaybackService.ACTION_TOGGLE_SLEEP_TIMER, Bundle.EMPTY), Bundle.EMPTY)
    }
    fun setSpeed(speed: Float) = withController { it.setPlaybackSpeed(speed) }

    /** Pauses after [durationMs] of playback (0 cancels). */
    fun setSleepTimer(durationMs: Long) = sendSleep(durationMs, endOfEpisode = false)

    /** Pauses when the current episode ends instead of continuing with the queue. */
    fun sleepAtEndOfEpisode() = sendSleep(0, endOfEpisode = true)

    fun cancelSleepTimer() = sendSleep(0, endOfEpisode = false)

    private fun sendSleep(durationMs: Long, endOfEpisode: Boolean) = withController { c ->
        c.sendCustomCommand(
            SessionCommand(PlaybackService.ACTION_SLEEP_TIMER, Bundle.EMPTY),
            Bundle().apply {
                putLong(PlaybackService.ARG_SLEEP_DURATION_MS, durationMs)
                putBoolean(PlaybackService.ARG_SLEEP_END_OF_EPISODE, endOfEpisode)
            },
        )
    }

    /** Stops and clears the player (used by tests to leave no session behind). */
    fun stop() = withController {
        it.stop()
        it.clearMediaItems()
    }

    private fun publish() {
        val c = controller ?: return
        val item = c.currentMediaItem
        val id = item?.mediaId?.toLongOrNull()
        if (item == null || id == null) {
            _state.value = null
            ticker?.cancel()
            return
        }
        val meta = item.mediaMetadata
        _state.value = NowPlaying(
            episodeId = id,
            feedId = meta.extras?.takeIf { it.containsKey(PlaybackService.EXTRA_FEED_ID) }?.getLong(PlaybackService.EXTRA_FEED_ID),
            title = meta.title?.toString().orEmpty(),
            podcast = meta.artist?.toString().orEmpty(),
            artworkUri = meta.artworkUri?.toString(),
            isPlaying = c.isPlaying,
            isBuffering = c.playbackState == Player.STATE_BUFFERING,
            ended = c.playbackState == Player.STATE_ENDED,
            positionMs = c.currentPosition.coerceAtLeast(0),
            // Before the player is prepared (a restored episode) only the metadata knows the duration.
            durationMs = c.duration.takeIf { it != C.TIME_UNSET } ?: meta.durationMs ?: 0,
            speed = c.playbackParameters.speed,
            sleep = c.sessionExtras.let { e ->
                SleepTimer(
                    remainingMs = e.getLong(PlaybackService.EXTRA_SLEEP_REMAINING_MS, 0),
                    running = e.getBoolean(PlaybackService.EXTRA_SLEEP_RUNNING, false),
                    publishedAt = e.getLong(PlaybackService.EXTRA_SLEEP_PUBLISHED_AT, 0),
                    endOfEpisode = e.getBoolean(PlaybackService.EXTRA_SLEEP_END_OF_EPISODE, false),
                )
            },
        )
        // Position isn't an event; poll it while playing.
        if (c.isPlaying && ticker?.isActive != true) {
            ticker = scope.launch {
                while (isActive) {
                    delay(500)
                    publish()
                }
            }
        } else if (!c.isPlaying) {
            ticker?.cancel()
            ticker = null
        }
    }

    private companion object {
        const val TAG = "PlaybackController"
    }
}
