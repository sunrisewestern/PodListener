package com.podlistener

import android.app.SearchManager
import android.content.Intent
import android.provider.MediaStore
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.widget.Toast
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.lifecycle.lifecycleScope
import com.podlistener.data.db.EpisodeState
import com.podlistener.notifications.Notifications
import com.podlistener.playback.ArtworkProvider
import com.podlistener.playback.AutoLibrary
import com.podlistener.shortcuts.QueueShortcuts
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.podlistener.refresh.RefreshWorker
import com.podlistener.ui.PodListenerRoot

class MainActivity : ComponentActivity() {
    /** Where a notification asked us to go; consumed by the UI. */
    private var destination by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as PodListenerApp).container
        RefreshWorker.schedule(this, container.settings.current.refreshIntervalHours)
        // Reopened from Recents: the launch intent is replayed, and must not act again.
        val fromHistory = (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        if (savedInstanceState == null && !fromHistory) handleIntent(intent, container)
        // Keep the launcher's "Play <queue>" shortcuts in step with the queues.
        lifecycleScope.launch {
            container.queueRepository.observeQueues()
                .map { queues -> queues.map { it.copy(reorderedAt = 0) } }
                .distinctUntilChanged()
                .collect { withContext(Dispatchers.IO) { QueueShortcuts.sync(applicationContext, it) } }
        }
        setContent {
            PodListenerRoot(container, destination = destination, onDestinationHandled = { destination = null })
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val container = (application as PodListenerApp).container
        handleIntent(intent, container)
    }

    private fun handleIntent(intent: Intent, container: AppContainer) {
        intent.getStringExtra(Notifications.EXTRA_DESTINATION)?.let { destination = it }
        when (intent.action) {
            ACTION_TOGGLE_PLAYBACK -> container.playback.toggleResumeStop()
            ACTION_RESUME -> container.playback.resume()
            ACTION_STOP -> container.playback.stop()
            ACTION_OPEN_QUEUE -> destination = Notifications.DESTINATION_QUEUE
            // Assistant: "play <podcast> on PodListener".
            MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH -> playFromSearch(container, intent.getStringExtra(SearchManager.QUERY))
            ACTION_PLAY_QUEUE -> {
                val queueId = intent.getLongExtra(EXTRA_QUEUE_ID, -1L)
                if (queueId >= 0) playQueue(container, queueId)
            }
        }
    }

    private var playQueueJob: Job? = null

    /** No words: carry on listening. Otherwise the same match as a voice request from the car. */
    private fun playFromSearch(container: AppContainer, query: String?) {
        if (query.isNullOrBlank()) {
            container.playback.resume()
            return
        }
        val appContext = applicationContext
        val library = AutoLibrary(container = { container }, artworkUri = { kind, id, url -> ArtworkProvider.uri(appContext, kind, id, url) })
        container.appScope.launch {
            val episodeId = library.episodeForVoiceQuery(query)
            withContext(Dispatchers.Main) {
                if (episodeId == null) {
                    Toast.makeText(appContext, "Nothing found for \"$query\"", Toast.LENGTH_SHORT).show()
                } else {
                    container.playback.play(episodeId)
                }
            }
        }
    }

    /** "Play <queue>" shortcut: show that queue and play from where it was left, else its first unplayed episode. */
    private fun playQueue(container: AppContainer, queueId: Long) {
        destination = Notifications.DESTINATION_QUEUE
        val appContext = applicationContext
        playQueueJob?.cancel()
        // On the app scope, so a configuration change mid-lookup doesn't drop it.
        playQueueJob = container.appScope.launch {
            val queues = container.queueRepository
            if (queues.observeQueues().first().none { it.id == queueId }) {
                withContext(Dispatchers.Main) { Toast.makeText(appContext, "That queue no longer exists", Toast.LENGTH_SHORT).show() }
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
                    Toast.makeText(appContext, "Nothing to play in this queue", Toast.LENGTH_SHORT).show()
                } else {
                    container.playback.play(episodeId)
                }
            }
        }
    }

    companion object {
        const val ACTION_TOGGLE_PLAYBACK = "com.podlistener.action.TOGGLE_PLAYBACK"
        const val ACTION_RESUME = "com.podlistener.action.RESUME"
        const val ACTION_STOP = "com.podlistener.action.STOP"
        const val ACTION_OPEN_QUEUE = "com.podlistener.action.OPEN_QUEUE"
        const val ACTION_PLAY_QUEUE = "com.podlistener.action.PLAY_QUEUE"
        const val EXTRA_QUEUE_ID = "queueId"
    }
}
