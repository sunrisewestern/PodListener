package com.podlistener.playback

import android.content.Context
import com.podlistener.data.db.AppDatabase

/** Small persisted playback settings. The file name is injectable so tests don't touch real prefs. */
class PlaybackPrefs(context: Context, name: String = "playback") {
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    var speed: Float
        get() = prefs.getFloat(KEY_SPEED, 1f)
        set(value) = prefs.edit().putFloat(KEY_SPEED, value).apply()

    /** The queue shown on the Queue tab; "Play next" targets it and playback continues through it. */
    var activeQueueId: Long
        get() = prefs.getLong(KEY_ACTIVE_QUEUE, AppDatabase.DEFAULT_QUEUE_ID)
        set(value) = prefs.edit().putLong(KEY_ACTIVE_QUEUE, value).apply()

    /** Last episode played, for resuming from the system media controls. */
    var lastEpisodeId: Long?
        get() = prefs.getLong(KEY_LAST_EPISODE, -1).takeIf { it >= 0 }
        set(value) = prefs.edit().putLong(KEY_LAST_EPISODE, value ?: -1).apply()

    /** Whether we've already asked for the notification permission (ask once, not on every start). */
    var askedNotificationPermission: Boolean
        get() = prefs.getBoolean(KEY_ASKED_NOTIFICATIONS, false)
        set(value) = prefs.edit().putBoolean(KEY_ASKED_NOTIFICATIONS, value).apply()

    companion object {
        private const val KEY_SPEED = "speed"
        private const val KEY_LAST_EPISODE = "last_episode"
        private const val KEY_ASKED_NOTIFICATIONS = "asked_notifications"
        private const val KEY_ACTIVE_QUEUE = "active_queue"
        val SPEEDS = listOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
    }
}
