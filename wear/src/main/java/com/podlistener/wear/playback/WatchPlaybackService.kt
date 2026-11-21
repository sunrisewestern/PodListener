package com.podlistener.wear.playback

import android.app.PendingIntent
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.ListenableFuture
import com.podlistener.wear.R
import com.podlistener.wear.WatchApp
import com.podlistener.wear.data.WatchRepository
import com.podlistener.wear.ui.MainActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Plays episodes on the watch (streamed; downloads come in W4), like the phone's service: resumes
 * where the episode was left, saves the position every [SAVE_INTERVAL_MS] and on pause, and when
 * an episode ends marks it played and goes on with the next one in the queue it was started from.
 * Plays through Bluetooth headphones when connected, or the watch speaker otherwise.
 */
@OptIn(UnstableApi::class) // unsuitable-output suppression, media button preferences, onSetMediaItems
class WatchPlaybackService : MediaSessionService() {
    private lateinit var player: ExoPlayer
    private var session: MediaSession? = null
    private val scope = MainScope()
    private var saveJob: Job? = null
    private var playingFromQueueId: Long? = null
    private var startedAt = 0L
    private var endJob: Job? = null
    @Volatile private var released = false

    /** Speed and queue resolved for an episode, applied when it actually becomes current. */
    private data class Pending(val speed: Float, val queueId: Long?)
    private val pending = mutableMapOf<Long, Pending>()
    private val mediaUrls = mutableMapOf<Long, String>()
    private val main = Handler(Looper.getMainLooper())

    private val container get() = (application as WatchApp).container
    private val repository get() = container.repository

    override fun onCreate() {
        super.onCreate()
        player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setSeekBackIncrementMs(SKIP_BACK_MS)
            .setSeekForwardIncrementMs(SKIP_FORWARD_MS)
            // Allow playback on the watch speaker unless requireHeadphones is enabled.
            .setSuppressPlaybackOnUnsuitableOutput(container.requireHeadphones)
            .build()
        player.addListener(Listener())
        setMediaNotificationProvider(
            DefaultMediaNotificationProvider(this).apply {
                setSmallIcon(R.drawable.ic_ongoing)
            },
        )
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        session = MediaSession.Builder(this, player)
            .setCallback(Callback())
            .setSessionActivity(openApp)
            .setMediaButtonPreferences(listOf(skipBackButton, skipForwardButton))
            .build()
        container.localPlayback.pauseHook = pauseHook
    }

    private val pauseHook: () -> Unit = { main.post { if (!released) player.pause() } }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!player.playWhenReady || player.mediaItemCount == 0) {
            saveNow()
            stopSelf()
        }
    }

    override fun onDestroy() {
        saveNow()
        released = true
        main.removeCallbacksAndMessages(null)
        endJob?.cancel()
        container.localPlayback.pauseHook = null
        container.localPlayback.publish(null)
        scope.cancel()
        session?.release()
        session = null
        player.release()
        super.onDestroy()
    }

    private fun currentEpisodeId(): Long? = player.currentMediaItem?.mediaId?.toLongOrNull()

    private fun saveNow() {
        val id = currentEpisodeId() ?: return
        if (player.playbackState == Player.STATE_ENDED) return
        val position = player.currentPosition.coerceAtLeast(0)
        val duration = player.duration.takeIf { it != C.TIME_UNSET } ?: 0
        container.appScope.launch { repository.savePosition(id, position, duration) }
    }

    private fun publish() {
        // The app's container can be replaced (tests): keep the hook on the current one.
        container.localPlayback.pauseHook = pauseHook
        val item = player.currentMediaItem
        val id = item?.mediaId?.toLongOrNull()
        if (id == null) {
            container.localPlayback.publish(null)
            return
        }
        val meta = item.mediaMetadata
        container.localPlayback.publish(
            LocalState(
                episodeId = id,
                mediaUrl = mediaUrls[id],
                title = meta.title?.toString().orEmpty(),
                podcastTitle = meta.artist?.toString().orEmpty(),
                durationMs = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: meta.durationMs ?: 0,
                positionMs = player.currentPosition.coerceAtLeast(0),
                positionAt = System.currentTimeMillis(),
                isPlaying = player.isPlaying,
                playWhenReady = player.playWhenReady,
                speed = player.playbackParameters.speed,
                needsHeadphones = player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_UNSUITABLE_AUDIO_OUTPUT,
                playbackStartedAt = if (player.playWhenReady) startedAt else 0,
                error = player.playerError?.let { "Couldn't play: ${it.errorCodeName}" },
            ),
        )
    }

    private inner class Listener : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) = publish()

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val id = mediaItem?.mediaId?.toLongOrNull() ?: return
            pending.remove(id)?.let {
                player.setPlaybackSpeed(it.speed)
                playingFromQueueId = it.queueId
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            // When this stretch of listening started (not reset by buffering), for "one device plays".
            startedAt = if (playWhenReady) startedAt.takeIf { it > 0 } ?: System.currentTimeMillis() else 0
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            saveJob?.cancel()
            if (isPlaying) {
                saveJob = scope.launch {
                    while (isActive) {
                        delay(SAVE_INTERVAL_MS)
                        saveNow()
                    }
                }
            } else {
                saveNow()
            }
            publish()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) onEnded()
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.w(TAG, "Playback error for episode ${currentEpisodeId()}: ${error.errorCodeName}", error)
        }
    }

    private fun onEnded() {
        val finished = currentEpisodeId() ?: return
        val queueId = playingFromQueueId
        startedAt = 0
        endJob?.cancel()
        endJob = scope.launch {
            val next = repository.markPlayed(finished, queueId) ?: return@launch
            val resolved = resolve(next.episodeId) ?: return@launch
            // Only if nothing else was started meanwhile.
            if (currentEpisodeId() == finished && player.playbackState == Player.STATE_ENDED) {
                playingFromQueueId = next.queueId
                player.setMediaItem(resolved.first, resolved.second)
                player.prepare()
                player.play()
            }
        }
    }

    /**
     * Leaving an episode (another one is started) close to its end counts as finishing it, as on
     * the phone. Otherwise its position is saved.
     */
    private suspend fun finishOrSave(nextId: Long) {
        // Read the player now, before suspending.
        val id = currentEpisodeId() ?: return
        if (id == nextId) return // restarting the same one isn't leaving it
        if (player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_ENDED) return
        val duration = player.duration.takeIf { it != C.TIME_UNSET } ?: 0
        val position = player.currentPosition.coerceAtLeast(0)
        val queueId = playingFromQueueId
        val nearEndMs = (repository.meta()?.nearEndSeconds ?: 30) * 1_000L
        if (nearEndMs > 0 && duration > 0 && duration - position < nearEndMs && position >= duration / 2) {
            repository.markPlayed(id, queueId)
        } else {
            repository.savePosition(id, position, duration)
        }
    }

    /** The queue an episode plays from: the active one if it's in it, else "Up next", else any. */
    private suspend fun queueFor(episodeId: Long): Long? {
        val queues = repository.queuesContaining(episodeId)
        val active = repository.meta()?.activeQueueId
        return when {
            active in queues -> active
            WatchRepository.DEFAULT_QUEUE_ID in queues -> WatchRepository.DEFAULT_QUEUE_ID
            else -> queues.firstOrNull()
        }
    }

    /** The media item for an episode (stream), and where to start. */
    private suspend fun resolve(episodeId: Long): Pair<MediaItem, Long>? {
        val e = repository.episode(episodeId) ?: return null
        val meta = repository.meta()
        val nearEnd = e.duration > RESTART_THRESHOLD_MS && e.position >= e.duration - RESTART_THRESHOLD_MS
        // Resume where it was left; from the start (after the intro) if it was finished or never started.
        val skipIntroMs = e.skipIntroSeconds * 1_000L
        val start = if (e.state != "PLAYED" && !nearEnd && e.position > 0) {
            e.position
        } else {
            skipIntroMs.takeIf { e.duration == 0L || it < e.duration } ?: 0
        }
        val item = MediaItem.Builder()
            .setMediaId(e.id.toString())
            // The downloaded file if there is one, else stream it.
            .setUri(container.downloads.playableFile(e.mediaUrl)?.let { android.net.Uri.fromFile(it) } ?: e.mediaUrl.toUri())
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(e.title)
                    .setArtist(e.podcastTitle)
                    .setArtworkUri(e.artworkUrl?.toUri())
                    .setMediaType(MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE)
                    .setDurationMs(e.duration.takeIf { it > 0 })
                    .setIsPlayable(true)
                    .setIsBrowsable(false)
                    .build(),
            )
            .build()
        pending[e.id] = Pending(e.speed ?: meta?.defaultSpeed ?: 1f, queueFor(episodeId))
        mediaUrls[e.id] = e.mediaUrl
        return item to start
    }

    private inner class Callback : MediaSession.Callback {
        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaItemsWithStartPosition> = scope.future {
            endJob?.cancel() // the user's choice wins over auto-advance
            val id = mediaItems.firstOrNull()?.mediaId?.toLongOrNull()
            val resolved = id?.let { resolve(it) } ?: throw IllegalArgumentException("Unknown episode $id")
            finishOrSave(id)
            val start = if (startPositionMs != C.TIME_UNSET && startPositionMs > 0) startPositionMs else resolved.second
            MediaItemsWithStartPosition(listOf(resolved.first), 0, start)
        }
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
        private const val TAG = "WatchPlayback"
        const val SKIP_BACK_MS = 10_000L
        const val SKIP_FORWARD_MS = 30_000L
        const val SAVE_INTERVAL_MS = 10_000L
        private const val RESTART_THRESHOLD_MS = 5_000L
    }
}
