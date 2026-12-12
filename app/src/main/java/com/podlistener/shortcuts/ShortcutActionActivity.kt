package com.podlistener.shortcuts

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.podlistener.MainActivity
import com.podlistener.PodListenerApp

/**
 * Invisible target of the "Resume / Stop" and "Play <queue>" launcher shortcuts: acts, then closes
 * at once so the home screen or app in front stays there. Launchers can only start activities, not broadcasts.
 */
class ShortcutActionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val fromHistory = (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        if (savedInstanceState == null && !fromHistory) handle(intent)
        // Theme.NoDisplay requires finishing before onResume.
        finish()
    }

    private fun handle(intent: Intent) {
        val container = (application as PodListenerApp).container
        when (intent.action) {
            MainActivity.ACTION_TOGGLE_PLAYBACK -> ShortcutActions.toggle(this, container)
            MainActivity.ACTION_PLAY_QUEUE -> {
                val queueId = intent.getLongExtra(MainActivity.EXTRA_QUEUE_ID, -1L)
                if (queueId >= 0) ShortcutActions.playQueue(this, container, queueId)
            }
        }
    }
}
