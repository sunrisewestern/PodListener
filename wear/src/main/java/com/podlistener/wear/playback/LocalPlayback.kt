package com.podlistener.wear.playback

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the watch's own player is doing, as published by [WatchPlaybackService]. */
data class LocalState(
    val episodeId: Long,
    /** The episode's own URL (also when playing its download): its file must stay while it plays. */
    val mediaUrl: String? = null,
    val title: String,
    val podcastTitle: String,
    val durationMs: Long,
    val positionMs: Long,
    /** Watch clock when [positionMs] was true. */
    val positionAt: Long,
    val isPlaying: Boolean,
    /** Wants to play but is waiting (buffering, or for headphones). */
    val playWhenReady: Boolean,
    val speed: Float,
    /** No headphones connected: Media3 holds playback and shows the system's Bluetooth picker. */
    val needsHeadphones: Boolean,
    /** Watch clock when the current stretch of playback started, 0 while paused. */
    val playbackStartedAt: Long,
    val error: String? = null,
) {
    fun positionAt(watchNow: Long): Long {
        if (!isPlaying) return positionMs
        val p = positionMs + ((watchNow - positionAt).coerceAtLeast(0) * speed).toLong()
        return if (durationMs > 0) p.coerceAtMost(durationMs) else p
    }
}

/**
 * The bridge between the playback service and the rest of the app: the service publishes its
 * [state] and registers a pause hook, so the phone's "pause the watch" can stop it.
 */
class LocalPlayback {
    private val _state = MutableStateFlow<LocalState?>(null)
    val state: StateFlow<LocalState?> = _state.asStateFlow()

    @Volatile var pauseHook: (() -> Unit)? = null

    fun publish(value: LocalState?) {
        _state.value = value
    }

    /** Pauses watch playback if the service is running (posted to the main thread by the hook). */
    fun pause() {
        pauseHook?.invoke()
    }
}
