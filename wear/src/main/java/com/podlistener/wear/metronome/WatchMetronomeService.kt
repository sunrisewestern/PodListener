package com.podlistener.wear.metronome

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.podlistener.metronome.Metronome
import com.podlistener.metronome.MetronomeState
import com.podlistener.wear.R
import com.podlistener.wear.WatchApp
import com.podlistener.wear.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Keeps the watch's running metronome going with the screen off: clicks (from the shared
 * engine) and/or a buzz on each beat. Shows an ongoing notification with a Stop action.
 */
class WatchMetronomeService : Service() {
    private val scope = MainScope()
    private val beats = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeLock: PowerManager.WakeLock? = null
    private val metronome get() = (application as WatchApp).container.metronome
    private val vibrator: Vibrator by lazy { getSystemService(VibratorManager::class.java).defaultVibrator }
    /** Stopping because the metronome stopped, not because Android ended the service. */
    private var stoppedItself = false
    private var buzzJob: Job? = null
    /** Pace the buzz runs at; null = not buzzing. */
    private var buzzingAt: Int? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Running metronome", NotificationManager.IMPORTANCE_LOW),
        )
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
                    buzz(null)
                    stopItself()
                    return@collect
                }
                buzz(if (state.vibrate) state.bpm else null)
                if (NotificationManagerCompat.from(this@WatchMetronomeService).areNotificationsEnabled()) {
                    @Suppress("MissingPermission") // checked just above
                    NotificationManagerCompat.from(this@WatchMetronomeService).notify(NOTIFICATION_ID, notification(state))
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!goForeground(metronome.current)) return START_NOT_STICKY
        if (intent?.action == ACTION_STOP) metronome.stop()
        if (!metronome.current.running) stopItself()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        buzz(null)
        beats.cancel()
        wakeLock?.takeIf { it.isHeld }?.release()
        // Ended by Android while running: stop it too. Not when it stopped itself: it may have
        // been started again since, by a new service.
        if (!stoppedItself) metronome.stop()
        super.onDestroy()
    }

    private fun stopItself() {
        stoppedItself = true
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * A short buzz on every beat at [bpm]; null stops it. Each beat is its own vibration, timed on
     * exact nanoseconds: a single repeating pattern would be cancelled when the screen goes off,
     * and whole-millisecond beats would drift away from the clicks.
     */
    private fun buzz(bpm: Int?) {
        if (bpm == buzzingAt) return
        buzzingAt = bpm
        buzzJob?.cancel()
        buzzJob = null
        if (bpm == null || !vibrator.hasVibrator()) return
        val beat = Metronome.beatNanos(bpm)
        val effect = VibrationEffect.createOneShot(BUZZ_MS, VibrationEffect.DEFAULT_AMPLITUDE)
        // A pacing cue the runner asked for: alarm usage so it goes on with the screen off.
        val attributes = VibrationAttributes.createForUsage(VibrationAttributes.USAGE_ALARM)
        buzzJob = beats.launch {
            val start = SystemClock.elapsedRealtimeNanos()
            var n = 0L
            while (isActive) {
                vibrator.vibrate(effect, attributes)
                n++
                val wait = start + n * beat - SystemClock.elapsedRealtimeNanos()
                if (wait > 0) delay(wait / 1_000_000)
            }
        }
    }

    /** False if Android refused: the service then stops. */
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
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notif_metronome_active)
            .setContentTitle("Metronome")
            .setContentText("${state.bpm} steps/min")
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_WORKOUT)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, MainActivity::class.java).putExtra(EXTRA_OPEN_METRONOME, true),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .addAction(
                0,
                "Stop",
                PendingIntent.getService(
                    this,
                    1,
                    Intent(this, WatchMetronomeService::class.java).setAction(ACTION_STOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                ),
            )
            .build()

    companion object {
        private const val TAG = "WatchMetronome"
        private const val CHANNEL = "metronome"
        private const val NOTIFICATION_ID = 7
        private const val BUZZ_MS = 40L
        private const val MAX_WAKE_MS = 6 * 60 * 60 * 1_000L
        const val ACTION_STOP = "com.podlistener.wear.metronome.STOP"
        const val EXTRA_OPEN_METRONOME = "open_metronome"

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, WatchMetronomeService::class.java))
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Couldn't start the metronome in the foreground", e)
            }
        }
    }
}
