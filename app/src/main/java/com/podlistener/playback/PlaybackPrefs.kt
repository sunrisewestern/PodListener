package com.podlistener.playback

import android.content.Context
import com.podlistener.data.db.AppDatabase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Small persisted playback settings. The file name is injectable so tests don't touch real prefs. */
class PlaybackPrefs(context: Context, name: String = "playback") {
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    private val _speed = MutableStateFlow(prefs.getFloat(KEY_SPEED, 1f))
    private val _lastEpisode = MutableStateFlow(prefs.getLong(KEY_LAST_EPISODE, -1).takeIf { it >= 0 })

    /** [speed] and [lastEpisodeId] as flows, for the watch sync. */
    val speedFlow: StateFlow<Float> = _speed.asStateFlow()
    val lastEpisode: StateFlow<Long?> = _lastEpisode.asStateFlow()

    var speed: Float
        get() = _speed.value
        set(value) {
            prefs.edit().putFloat(KEY_SPEED, value).apply()
            _speed.value = value
        }

    private val _activeQueue = MutableStateFlow(prefs.getLong(KEY_ACTIVE_QUEUE, AppDatabase.DEFAULT_QUEUE_ID))

    /** [activeQueueId] as a flow, so the watch sync sees queue switches. */
    val activeQueue: StateFlow<Long> = _activeQueue.asStateFlow()

    /** The queue shown on the Queue tab; "Play next" targets it and playback continues through it. */
    var activeQueueId: Long
        get() = _activeQueue.value
        set(value) = setActiveQueue(value, System.currentTimeMillis())

    /** When the active queue was last switched (epoch millis, 0 = never), for merging with the watch. */
    val activeQueueUpdatedAt: Long get() = prefs.getLong(KEY_ACTIVE_QUEUE_AT, 0)

    fun setActiveQueue(queueId: Long, at: Long) {
        prefs.edit().putLong(KEY_ACTIVE_QUEUE, queueId).putLong(KEY_ACTIVE_QUEUE_AT, at).apply()
        _activeQueue.value = queueId
    }

    /** Last episode played, for resuming from the system media controls. */
    var lastEpisodeId: Long?
        get() = _lastEpisode.value
        set(value) {
            prefs.edit().putLong(KEY_LAST_EPISODE, value ?: -1).apply()
            _lastEpisode.value = value
        }

    /** Whether we've already asked for the notification permission (ask once, not on every start). */
    var askedNotificationPermission: Boolean
        get() = prefs.getBoolean(KEY_ASKED_NOTIFICATIONS, false)
        set(value) = prefs.edit().putBoolean(KEY_ASKED_NOTIFICATIONS, value).apply()

    companion object {
        private const val KEY_SPEED = "speed"
        private const val KEY_LAST_EPISODE = "last_episode"
        private const val KEY_ASKED_NOTIFICATIONS = "asked_notifications"
        private const val KEY_ACTIVE_QUEUE = "active_queue"
        private const val KEY_ACTIVE_QUEUE_AT = "active_queue_at"
        val SPEEDS = listOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
    }
}
