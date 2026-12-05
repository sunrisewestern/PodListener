package com.podlistener.notifications

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.podlistener.MainActivity
import com.podlistener.R

/** Plain notifications: download progress and "new episodes". Media playback has its own (Media3). */
object Notifications {
    const val CHANNEL_DOWNLOADS = "downloads"
    const val CHANNEL_NEW_EPISODES = "new_episodes"
    const val CHANNEL_METRONOME = "metronome"
    const val DOWNLOAD_ID_BASE = 10_000
    private const val NEW_EPISODES_ID = 2

    const val EXTRA_DESTINATION = "destination"
    const val DESTINATION_INBOX = "inbox"
    const val DESTINATION_QUEUE = "queue"
    const val DESTINATION_METRONOME = "metronome"

    fun createChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL_DOWNLOADS, "Downloads", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Progress of episode downloads"
                },
                NotificationChannel(CHANNEL_NEW_EPISODES, "New episodes", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "New episodes found by the background refresh"
                },
                NotificationChannel(CHANNEL_METRONOME, "Running metronome", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shown while the running metronome clicks"
                    setShowBadge(false)
                },
            ),
        )
    }

    fun canPost(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    /** [percent] -1 shows an indeterminate bar. */
    fun downloadProgress(context: Context, title: String, percent: Int): Notification =
        NotificationCompat.Builder(context, CHANNEL_DOWNLOADS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Downloading")
            .setContentText(title)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(100, percent.coerceAtLeast(0), percent < 0)
            .setContentIntent(openApp(context, null))
            .build()

    fun showDownloadProgress(context: Context, id: Int, title: String, percent: Int) {
        if (!canPost(context)) return
        @Suppress("MissingPermission") // checked by canPost
        NotificationManagerCompat.from(context).notify(id, downloadProgress(context, title, percent))
    }

    fun cancel(context: Context, id: Int) = NotificationManagerCompat.from(context).cancel(id)

    fun showNewEpisodes(context: Context, titles: List<String>) {
        if (titles.isEmpty() || !canPost(context)) return
        val count = titles.size
        val heading = if (count == 1) "1 new episode" else "$count new episodes"
        val style = NotificationCompat.InboxStyle().setBigContentTitle(heading)
        titles.take(5).forEach(style::addLine)
        if (count > 5) style.setSummaryText("+${count - 5} more")
        val notification = NotificationCompat.Builder(context, CHANNEL_NEW_EPISODES)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(heading)
            .setContentText(titles.first())
            .setStyle(style)
            .setNumber(count)
            .setAutoCancel(true)
            .setContentIntent(openApp(context, DESTINATION_INBOX))
            .build()
        @Suppress("MissingPermission")
        NotificationManagerCompat.from(context).notify(NEW_EPISODES_ID, notification)
    }

    private fun openApp(context: Context, destination: String?): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .apply { destination?.let { putExtra(EXTRA_DESTINATION, it) } }
        return PendingIntent.getActivity(
            context,
            destination.hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
