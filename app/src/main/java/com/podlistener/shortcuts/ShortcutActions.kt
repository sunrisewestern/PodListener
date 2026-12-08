package com.podlistener.shortcuts

import android.content.Context
import android.widget.Toast
import androidx.core.content.pm.ShortcutManagerCompat
import com.podlistener.AppContainer
import com.podlistener.data.db.EpisodeState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What the launcher shortcuts do, with a toast saying what happened (they don't open the app). */
object ShortcutActions {
    /** How long a resume may take to start before the toast says there was nothing to play. */
    private const val RESUME_WAIT_MS = 8_000L

    private var playQueueJob: Job? = null

    /** "Resume / Stop": stops if playing, else resumes the last episode. Call on the main thread. */
    fun toggle(context: Context, container: AppContainer) {
        val appContext = context.applicationContext
        val playback = container.playback
        val wasPlaying = playback.state.value?.let { it.isPlaying || it.isBuffering } == true
        playback.toggleResumeStop()
        if (wasPlaying) {
            toast(appContext, "Stopped")
            return
        }
        container.appScope.launch {
            val started = withTimeoutOrNull(RESUME_WAIT_MS) {
                playback.state.first { it != null && (it.isPlaying || it.isBuffering) }
            }
            val message = started?.title?.takeIf { it.isNotBlank() }?.let { "Playing “$it”" }
                ?: if (started != null) "Playing" else "Nothing to resume"
            withContext(Dispatchers.Main) { toast(appContext, message) }
        }
    }

    /** "Play <queue>": plays that queue from where it was left, else its first unplayed episode. */
    fun playQueue(context: Context, container: AppContainer, queueId: Long) {
        val appContext = context.applicationContext
        playQueueJob?.cancel()
        // On the app scope, so the shortcut's short-lived activity closing doesn't drop it.
        playQueueJob = container.appScope.launch {
            val queues = container.queueRepository
            val queue = queues.observeQueues().first().firstOrNull { it.id == queueId }
            if (queue == null) {
                withContext(Dispatchers.Main) { toast(appContext, "That queue no longer exists") }
                return@launch
            }
            ShortcutManagerCompat.reportShortcutUsed(appContext, QueueShortcuts.shortcutId(queueId))
            val last = container.playbackPrefs.lastEpisodeIdForQueue(queueId)?.takeIf { id ->
                queues.contains(queueId, id) && container.feedRepository.getEpisode(id)?.state != EpisodeState.PLAYED
            }
            val episodeId = last ?: queues.firstUnplayedEpisodeId(queueId)
            withContext(Dispatchers.Main) {
                container.playbackPrefs.activeQueueId = queueId
                if (episodeId == null) {
                    toast(appContext, "Nothing to play in “${queue.name}”")
                } else {
                    container.playback.play(episodeId)
                    toast(appContext, "Playing “${queue.name}”")
                }
            }
        }
    }

    private fun toast(context: Context, message: String) =
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}
