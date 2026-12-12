package com.podlistener.shortcuts

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.podlistener.PodListenerApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Publishes the shortcuts after an app update. Resume / Stop used to be in shortcuts.xml, so updating
 * removes it; without this, it would be missing from launchers and routines until the app is next opened.
 */
class AppUpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val app = context.applicationContext as? PodListenerApp ?: return
        val pending = goAsync()
        app.container.appScope.launch(Dispatchers.IO) {
            try {
                QueueShortcuts.sync(app, app.container.queueRepository.observeQueues().first())
            } catch (e: Exception) {
                Log.w("AppUpdatedReceiver", "Couldn't publish shortcuts", e)
            } finally {
                pending.finish()
            }
        }
    }
}
