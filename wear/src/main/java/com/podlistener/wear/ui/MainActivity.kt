package com.podlistener.wear.ui

import android.content.Intent
import com.podlistener.wear.metronome.WatchMetronomeService
import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.podlistener.wear.WatchApp

class MainActivity : ComponentActivity() {
    /** Notifications carry the media controls and the Now Bar entry; without them those are hidden. */
    private var notificationsAllowed by mutableStateOf(true)

    /** Opened from the metronome's notification: show its page. */
    private var showMetronome by mutableStateOf(false)

    private fun askPermission() = requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATIONS) {
            notificationsAllowed = hasNotificationPermission()
            // Only once answered: if the prompt was dismissed by leaving the app, it comes again next time.
            if (grantResults.isNotEmpty()) (application as WatchApp).container.settings.update { it.copy(askedNotifications = true) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as WatchApp).container
        notificationsAllowed = hasNotificationPermission()
        // Ask once on first launch; after that, from Settings.
        if (!notificationsAllowed && container.askForNotificationPermission && !container.settings.current.askedNotifications) {
            askPermission()
        }
        // Only on a fresh launch: after a configuration change the page is already where it was.
        if (savedInstanceState == null) {
            showMetronome = intent?.getBooleanExtra(WatchMetronomeService.EXTRA_OPEN_METRONOME, false) == true
        }
        setContent {
            WatchNav(
                container,
                askNotifications = if (notificationsAllowed) null else { { askPermission() } },
                showMetronome = showMetronome,
                onMetronomeShown = { showMetronome = false },
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(WatchMetronomeService.EXTRA_OPEN_METRONOME, false)) showMetronome = true
    }

    override fun onStart() {
        super.onStart()
        notificationsAllowed = hasNotificationPermission()
        (application as WatchApp).container.refreshFromPhone()
    }

    private fun hasNotificationPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val REQUEST_NOTIFICATIONS = 1
    }
}
