package com.podlistener.metronome

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.podlistener.MainActivity
import com.podlistener.PodListenerApp
import com.podlistener.R
import com.podlistener.notifications.Notifications
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps the running metronome going with the screen off or the app closed, and shows its own
 * notification (pace, slower / faster, stop). It runs beside the playback service, never through
 * it, so the clicks go on whether or not a podcast is playing.
 */
class MetronomeService : Service() {
    private val scope = MainScope()
    private var wakeLock: PowerManager.WakeLock? = null
    /** Stopping because the metronome stopped, not because Android ended the service. */
    private var stoppedItself = false
    private val metronome get() = (application as PodListenerApp).container.metronome

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        if (!goForeground(metronome.current)) return
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PodListener:metronome")
            .apply {
                setReferenceCounted(false)
                acquire(MAX_WAKE_MS)
            }
        scope.launch {
            metronome.state.collect { state ->
                if (!state.running) {
                    stopItself()
                } else if (Notifications.canPost(this@MetronomeService)) {
                    @Suppress("MissingPermission") // checked by canPost
                    NotificationManagerCompat.from(this@MetronomeService).notify(NOTIFICATION_ID, notification(state))
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Each start must reach startForeground again, or Android stops the app.
        if (!goForeground(metronome.current)) return START_NOT_STICKY
        when (intent?.action) {
            ACTION_STOP -> metronome.stop()
            ACTION_SLOWER -> metronome.adjustBpm(-STEP)
            ACTION_FASTER -> metronome.adjustBpm(STEP)
        }
        if (!metronome.current.running) stopItself()
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away leaves a running pacer alone, like music.
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.takeIf { it.isHeld }?.release()
        // Ended by Android while clicking: stop the sound too, so it can't run unseen. Not when it
        // stopped itself: the metronome may have been started again since, by a new service.
        if (!stoppedItself) metronome.stop()
        super.onDestroy()
    }

    private fun stopItself() {
        stoppedItself = true
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** False if Android refused: the service then stops, and the clicks go on while the app lives. */
    private fun goForeground(state: MetronomeState): Boolean = try {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification(state),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
        true
    } catch (e: Exception) {
        Log.w(TAG, "Couldn't keep the metronome in the foreground", e)
        stoppedItself = true
        stopSelf()
        false
    }

    private fun notification(state: MetronomeState): Notification =
        NotificationCompat.Builder(this, Notifications.CHANNEL_METRONOME)
            .setSmallIcon(R.drawable.ic_notif_metronome_active)
            .setContentTitle("Running metronome")
            .setContentText("${state.bpm} steps/min")
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openApp())
            .addAction(0, "−$STEP", action(ACTION_SLOWER, 1))
            .addAction(0, "+$STEP", action(ACTION_FASTER, 2))
            .addAction(0, "Stop", action(ACTION_STOP, 3))
            .build()

    private fun action(name: String, requestCode: Int): PendingIntent = PendingIntent.getService(
        this,
        requestCode,
        Intent(this, MetronomeService::class.java).setAction(name),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(Notifications.EXTRA_DESTINATION, Notifications.DESTINATION_METRONOME),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    companion object {
        private const val TAG = "MetronomeService"
        const val NOTIFICATION_ID = 3
        const val STEP = 5
        private const val MAX_WAKE_MS = 6 * 60 * 60 * 1_000L
        const val ACTION_STOP = "com.podlistener.metronome.STOP"
        const val ACTION_SLOWER = "com.podlistener.metronome.SLOWER"
        const val ACTION_FASTER = "com.podlistener.metronome.FASTER"

        /** Keeps a just-started metronome alive in the background. The clicks have already started. */
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, MetronomeService::class.java))
            } catch (e: IllegalStateException) {
                // Android refused a foreground start from the background: it still clicks while the app lives.
                Log.w(TAG, "Couldn't start the metronome in the foreground", e)
            }
        }
    }
}
