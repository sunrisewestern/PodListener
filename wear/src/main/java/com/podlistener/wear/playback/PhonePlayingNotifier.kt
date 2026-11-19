package com.podlistener.wear.playback

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.wear.ongoing.OngoingActivity
import com.podlistener.sync.PhoneNowPlaying
import com.podlistener.wear.R
import com.podlistener.wear.data.WatchRepository
import com.podlistener.wear.sync.PhoneLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * While the phone plays and the watch is its remote, shows a quiet ongoing notification with an
 * Ongoing Activity ("Playing on phone: …"), so the app is in the watch's Now Bar with its icon
 * then too. It times out on its own if the phone goes quiet ([PhoneNowPlaying.STALE_MS]), so it
 * can't outlive a phone app that was killed or a watch app that was stopped.
 */
class PhonePlayingNotifier(
    private val context: Context,
    private val repository: WatchRepository,
    private val phone: PhoneLink,
    private val local: LocalPlayback,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val manager = NotificationManagerCompat.from(context)

    fun start(scope: CoroutineScope) {
        scope.launch {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Playing on phone", NotificationManager.IMPORTANCE_LOW),
            )
            combine(phone.connected, repository.observePhoneNowPlaying(), local.state, repository.observeMeta()) { connected, p, l, meta ->
                val playing = p?.first
                val offset = meta?.phoneClockOffset ?: 0
                val watchBusy = l != null && (l.isPlaying || l.playWhenReady)
                if (!connected || watchBusy || playing == null || !playing.isPlaying) return@combine null
                // Heard from recently (watch clock), and not a value read back from the Data Layer's cache (phone time).
                if (now() - p.second >= PhoneNowPlaying.STALE_MS) return@combine null
                if (now() + offset - playing.positionAt >= PhoneNowPlaying.STALE_MS) return@combine null
                playing.title to playing.positionAt
            }.distinctUntilChanged().collect { shown ->
                if (shown == null) manager.cancel(NOTIFICATION_ID) else post(shown.first)
            }
        }
    }

    private fun post(title: String) {
        if (!manager.areNotificationsEnabled()) return
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_ongoing)
            .setContentTitle("Playing on phone")
            .setContentText(title)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(OngoingMediaNotificationProvider.openPlayer(context))
            // Refreshed with every heartbeat from the phone; gone by itself if they stop.
            .setTimeoutAfter(PhoneNowPlaying.STALE_MS)
        OngoingActivity.Builder(context, NOTIFICATION_ID, builder)
            .setStaticIcon(R.drawable.ic_ongoing)
            .setTouchIntent(OngoingMediaNotificationProvider.openPlayer(context))
            .setStatus(OngoingMediaNotificationProvider.textStatus("On phone: $title"))
            .build()
            .apply(context)
        try {
            manager.notify(NOTIFICATION_ID, builder.build())
        } catch (e: SecurityException) {
            // Notification permission revoked meanwhile.
        }
    }

    private companion object {
        const val CHANNEL = "phone_playing"
        const val NOTIFICATION_ID = 3001
    }
}
