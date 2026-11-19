package com.podlistener

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.podlistener.notifications.Notifications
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
        if (savedInstanceState == null) handleIntent(intent, container)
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
        }
    }

    companion object {
        const val ACTION_TOGGLE_PLAYBACK = "com.podlistener.action.TOGGLE_PLAYBACK"
        const val ACTION_RESUME = "com.podlistener.action.RESUME"
        const val ACTION_STOP = "com.podlistener.action.STOP"
        const val ACTION_OPEN_QUEUE = "com.podlistener.action.OPEN_QUEUE"
    }
}
