package com.podlistener.wear

import android.util.Log
import com.podlistener.sync.PhoneNowPlaying
import com.podlistener.sync.RemoteCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/** The player's state as the playback service sees it, captured on the main thread. */
data class PlayerState(
    val episodeId: Long?,
    val title: String,
    val podcastTitle: String,
    val artworkUrl: String?,
    val durationMs: Long,
    val isPlaying: Boolean,
    val positionMs: Long,
    val speed: Float,
    val queueId: Long?,
)

/**
 * Publishes what the phone plays for the watch's remote mode. The service calls [update] on every
 * player event; updates are debounced, an update that only confirms the extrapolated position isn't
 * re-sent, and while playing a heartbeat goes out every [PhoneNowPlaying.HEARTBEAT_MS] so the watch
 * can tell a live phone from one whose app was killed. Runs on the app scope, so the final
 * "paused" from a dying service still goes out.
 */
class NowPlayingPublisher(
    scope: CoroutineScope,
    private val sink: suspend (ByteArray) -> Unit,
    private val libraryEpoch: suspend () -> String?,
    /** The episode's own URL (the player may be playing a downloaded file). */
    private val mediaUrl: suspend (Long) -> String?,
    private val now: () -> Long = System::currentTimeMillis,
    private val debounceMs: Long = 300,
    private val heartbeatMs: Long = PhoneNowPlaying.HEARTBEAT_MS,
) {
    private val updates = Channel<Pair<PlayerState, Long>>(Channel.CONFLATED)
    private var last: PhoneNowPlaying? = null
    private var lastSentAt = 0L

    init {
        scope.launch {
            updates.receiveAsFlow().collectLatest { (state, at) ->
                delay(debounceMs)
                publish(state, at, heartbeat = false)
                // Counted from the last publish actually sent, so events that change nothing
                // (and aren't re-sent) can't keep postponing it.
                while (state.isPlaying) {
                    delay((lastSentAt + heartbeatMs - now()).coerceAtLeast(0))
                    if (now() - lastSentAt >= heartbeatMs) publish(state, at, heartbeat = true)
                }
            }
        }
    }

    fun update(state: PlayerState) {
        updates.trySend(state to now())
    }

    private suspend fun publish(state: PlayerState, capturedAt: Long, heartbeat: Boolean) {
        val epoch = libraryEpoch() ?: return
        val t = now()
        val previous = last?.takeIf { it.libraryEpoch == epoch }
        val position = if (state.isPlaying) {
            (state.positionMs + ((t - capturedAt) * state.speed).toLong())
                .let { if (state.durationMs > 0) it.coerceAtMost(state.durationMs) else it }
        } else {
            state.positionMs
        }
        val startedAt = when {
            !state.isPlaying -> 0
            previous != null && previous.isPlaying && previous.episodeId == state.episodeId -> previous.playbackStartedAt
            else -> t
        }
        val url = state.episodeId?.let { id -> previous?.takeIf { it.episodeId == id }?.mediaUrl ?: mediaUrl(id) }
        val next = PhoneNowPlaying(
            libraryEpoch = epoch,
            episodeId = state.episodeId,
            title = state.title,
            podcastTitle = state.podcastTitle,
            artworkUrl = state.artworkUrl,
            mediaUrl = url,
            durationMs = state.durationMs,
            queueId = state.queueId,
            isPlaying = state.isPlaying,
            positionMs = position,
            positionAt = t,
            speed = state.speed,
            playbackStartedAt = startedAt,
        )
        if (!heartbeat && previous != null && sameAsExpected(previous, next)) return
        try {
            sink(RemoteCodec.encode(next))
            last = next
            lastSentAt = t
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d("WearSync", "Couldn't publish now-playing: ${e.message}")
        }
    }

    /** [next] says nothing the watch can't work out from [previous] (within 2 s of position). */
    private fun sameAsExpected(previous: PhoneNowPlaying, next: PhoneNowPlaying): Boolean =
        previous.copy(positionMs = 0, positionAt = 0) == next.copy(positionMs = 0, positionAt = 0) &&
            kotlin.math.abs(previous.positionAt(next.positionAt) - next.positionMs) < 2_000
}
