package com.podlistener.wear

import android.content.Context
import android.media.AudioManager
import com.podlistener.data.db.AppDatabase
import com.podlistener.data.db.EpisodeState
import com.podlistener.playback.PlaybackController
import com.podlistener.playback.PlaybackPrefs
import com.podlistener.sync.RemoteCommand
import com.podlistener.sync.RemoteCommandType
import com.podlistener.sync.RemoteResult
import com.podlistener.sync.RemoteStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Carries out the watch's remote-control commands on the phone's player, one at a time. It has its
 * own [PlaybackController] (the UI's one is disconnected whenever the app is in the background) and
 * lets go of it [idleMs] after the last command, so the playback service can stop as usual.
 *
 * Android may refuse to start the playback service from the background. The service counts that in
 * [backgroundStartBlocked]; playback is then paused again and the watch is told
 * [RemoteStatus.NEEDS_PHONE] ("open PodListener on your phone").
 */
class RemoteCommandHandler(
    private val context: Context,
    private val database: AppDatabase,
    private val playbackPrefs: PlaybackPrefs,
    private val controller: PlaybackController,
    private val backgroundStartBlocked: StateFlow<Long>,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
    private val idleMs: Long = 15_000,
    /** How long to wait for playback to start (or be refused) before answering. */
    private val startCheckMs: Long = 4_000,
    /** After playback starts, how long a refusal may still arrive. */
    private val refusalGraceMs: Long = 700,
    private val commandTimeoutMs: Long = 9_000,
) {
    private val mutex = Mutex()
    private var idleJob: Job? = null

    suspend fun handle(command: RemoteCommand): RemoteResult = handleLocked(command).copy(phoneNow = now())

    private suspend fun handleLocked(command: RemoteCommand): RemoteResult = mutex.withLock {
        withContext(Dispatchers.Main) {
            idleJob?.cancel()
            try {
                val epoch = database.syncMetaDao().get()?.libraryEpoch
                if (epoch != command.libraryEpoch) {
                    RemoteResult(RemoteStatus.EPOCH_MISMATCH)
                } else {
                    // The controller may never connect (service crashed): don't leave the watch waiting.
                    withTimeoutOrNull(commandTimeoutMs) { run(command) }
                        ?: RemoteResult(RemoteStatus.ERROR, "The phone's player didn't respond")
                }
            } finally {
                idleJob = scope.launch(Dispatchers.Main) {
                    delay(idleMs)
                    controller.disconnect()
                }
            }
        }
    }

    private suspend fun run(command: RemoteCommand): RemoteResult = when (command.type) {
        RemoteCommandType.PAUSE -> ok { controller.pause() }
        RemoteCommandType.SKIP_BACK -> ok { controller.skipBack() }
        RemoteCommandType.SKIP_FORWARD -> ok { controller.skipForward() }
        RemoteCommandType.SEEK_TO -> ok { command.positionMs?.let { controller.seekTo(it) } }
        RemoteCommandType.VOLUME -> {
            val audio = context.getSystemService(AudioManager::class.java)
            val steps = command.direction.coerceIn(-MAX_VOLUME_STEPS, MAX_VOLUME_STEPS)
            val direction = if (steps > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
            repeat(kotlin.math.abs(steps)) { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0) }
            val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            val min = audio.getStreamMinVolume(AudioManager.STREAM_MUSIC)
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(min + 1)
            RemoteResult(RemoteStatus.OK, volume = current, volumeMin = min, volumeMax = max)
        }
        RemoteCommandType.TOGGLE -> {
            val status = controller.status()
            when {
                status.playing -> ok { controller.pause() }
                status.loaded -> start { controller.resume() }
                else -> playFallback()
            }
        }
        RemoteCommandType.PLAY -> if (controller.status().loaded) start { controller.resume() } else playFallback()
        RemoteCommandType.PLAY_EPISODE -> {
            val id = command.episodeId
            if (id == null || database.episodeDao().get(id) == null) {
                RemoteResult(RemoteStatus.NOTHING_TO_PLAY)
            } else {
                // Playback continues through the queue it was started from, as on the phone.
                command.queueId?.takeIf { database.queueDao().getQueue(it) != null }
                    ?.let { playbackPrefs.setActiveQueue(it, now()) }
                start { controller.play(id) }
            }
        }
    }

    /** Nothing loaded: the last unfinished episode, or the top of the active queue. */
    private suspend fun playFallback(): RemoteResult {
        val id = fallbackEpisode() ?: return RemoteResult(RemoteStatus.NOTHING_TO_PLAY)
        return start { controller.play(id) }
    }

    private suspend fun fallbackEpisode(): Long? {
        playbackPrefs.lastEpisodeId?.let { id ->
            val e = database.episodeDao().get(id)
            if (e != null && e.state != EpisodeState.PLAYED) return id
        }
        return database.queueDao().episodeIds(playbackPrefs.activeQueueId).firstOrNull()
            ?: database.queueDao().episodeIds(AppDatabase.DEFAULT_QUEUE_ID).firstOrNull()
    }

    /**
     * Starts playback and answers as soon as it plays (allowing [refusalGraceMs] for a late
     * refusal) or Android refuses to start the service in the foreground.
     */
    private suspend fun start(action: () -> Unit): RemoteResult = coroutineScope {
        val before = backgroundStartBlocked.value
        val refused = async { backgroundStartBlocked.first { it != before } }
        val playing = async { controller.state.first { it?.isPlaying == true } }
        action()
        val outcome = select {
            refused.onAwait { false }
            playing.onAwait { true }
            onTimeout(startCheckMs) { null }
        }
        val blocked = when (outcome) {
            false -> true
            true -> withTimeoutOrNull(refusalGraceMs) { refused.await() } != null
            null -> refused.isCompleted
        }
        refused.cancel()
        playing.cancel()
        if (blocked) {
            controller.pause() // no notification, so it could be killed at any moment: don't pretend
            RemoteResult(RemoteStatus.NEEDS_PHONE, "Open PodListener on your phone to start playback")
        } else {
            RemoteResult(RemoteStatus.OK)
        }
    }

    private inline fun ok(action: () -> Unit): RemoteResult {
        action()
        return RemoteResult(RemoteStatus.OK)
    }

    private companion object {
        const val MAX_VOLUME_STEPS = 10
    }
}
