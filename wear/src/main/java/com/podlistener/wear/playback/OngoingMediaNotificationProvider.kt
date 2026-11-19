package com.podlistener.wear.playback

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaNotification
import androidx.media3.session.MediaSession
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status
import com.google.common.collect.ImmutableList
import com.podlistener.wear.R
import com.podlistener.wear.ui.MainActivity

/**
 * Media3's media notification with an Ongoing Activity attached: that is what Wear OS (and the
 * Galaxy Watch Now Bar) shows for something going on, with the app's icon. Tapping it opens the
 * Player.
 */
@OptIn(UnstableApi::class)
class OngoingMediaNotificationProvider(private val context: Context) : DefaultMediaNotificationProvider(context) {
    init {
        setSmallIcon(R.drawable.ic_ongoing)
    }

    override fun addNotificationActions(
        mediaSession: MediaSession,
        mediaButtons: ImmutableList<CommandButton>,
        builder: NotificationCompat.Builder,
        actionFactory: MediaNotification.ActionFactory,
    ): IntArray {
        val compact = super.addNotificationActions(mediaSession, mediaButtons, builder, actionFactory)
        // Only while playing (or about to): a paused episode isn't something going on.
        if (mediaSession.player.playWhenReady) {
            val title = mediaSession.player.mediaMetadata.title?.toString().orEmpty()
            OngoingActivity.Builder(context, DEFAULT_NOTIFICATION_ID, builder)
                .setStaticIcon(R.drawable.ic_ongoing)
                .setTouchIntent(openPlayer(context))
                .setStatus(textStatus(title.ifEmpty { "Playing" }))
                .build()
                .apply(context)
        }
        return compact
    }

    companion object {
        /** The text as one part: a template would treat "#" in a title as a placeholder. */
        fun textStatus(text: String): Status =
            Status.Builder().addTemplate("#text#").addPart("text", Status.TextPart(text)).build()

        fun openPlayer(context: Context): PendingIntent = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
