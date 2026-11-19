package com.podlistener.wear.playback

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture

/** Main-thread handle on [WatchPlaybackService] for the UI; commands before connecting are queued. */
interface WatchPlayer {
    fun play(episodeId: Long)
    fun togglePlayPause()
    fun skipBack()
    fun skipForward()
    fun pause()
    fun release()
}

class MediaControllerWatchPlayer(private val context: Context) : WatchPlayer {
    private var future: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null
    private val pending = mutableListOf<(MediaController) -> Unit>()

    private val main = Handler(Looper.getMainLooper())

    private fun withController(action: (MediaController) -> Unit) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { withController(action) }
            return
        }
        controller?.takeIf { it.isConnected }?.let { return action(it) }
        controller = null
        pending += action
        if (future != null) return
        val f = MediaController.Builder(context, SessionToken(context, ComponentName(context, WatchPlaybackService::class.java)))
            .setListener(object : MediaController.Listener {
                // The service stopped: connect again (it restarts) on the next command.
                override fun onDisconnected(controller: MediaController) {
                    if (this@MediaControllerWatchPlayer.controller === controller) {
                        this@MediaControllerWatchPlayer.controller = null
                        future = null
                    }
                }
            })
            .buildAsync()
        future = f
        f.addListener({
            if (future !== f) return@addListener
            try {
                val c = f.get()
                controller = c
                pending.forEach { it(c) }
            } catch (e: Exception) {
                Log.w("WatchPlayback", "Couldn't connect to the playback service", e)
                future = null
            }
            pending.clear()
        }, ContextCompat.getMainExecutor(context))
    }

    /** Plays [episodeId] where it was left; just resumes if it's the one loaded and not finished. */
    override fun play(episodeId: Long) = withController { c ->
        val loaded = c.currentMediaItem?.mediaId == episodeId.toString() &&
            c.playbackState != Player.STATE_IDLE && c.playbackState != Player.STATE_ENDED
        if (!loaded) {
            c.setMediaItem(MediaItem.Builder().setMediaId(episodeId.toString()).build())
            c.prepare()
        }
        c.play()
    }

    override fun togglePlayPause() = withController { c ->
        val id = c.currentMediaItem?.mediaId?.toLongOrNull()
        when {
            // Wanting to play (also buffering, or waiting for headphones) counts as playing.
            c.playWhenReady && c.playbackState != Player.STATE_IDLE && c.playbackState != Player.STATE_ENDED -> c.pause()
            id != null && (c.playbackState == Player.STATE_IDLE || c.playbackState == Player.STATE_ENDED) -> play(id)
            else -> c.play()
        }
    }

    override fun skipBack() = withController { it.seekBack() }
    override fun skipForward() = withController { it.seekForward() }
    override fun pause() = withController { it.pause() }

    override fun release() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { release() }
            return
        }
        future?.let { MediaController.releaseFuture(it) }
        future = null
        controller = null
        pending.clear()
    }
}
