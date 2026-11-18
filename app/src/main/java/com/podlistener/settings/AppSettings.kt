package com.podlistener.settings

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class SettingsValues(
    val removeFinishedFromQueue: Boolean = true,
    val deleteDownloadAfterPlayed: Boolean = true,
    /** 0 = background refresh off. */
    val refreshIntervalHours: Int = 6,
    val downloadOnMobileData: Boolean = true,
    /** Index into EpisodeFiles.locations(): 0 = phone storage. */
    val downloadLocation: Int = 0,
    /** Leaving an episode with less than this left counts as finishing it. 0 = only when it really ends. */
    val nearEndSeconds: Int = 30,
    val swipes: Map<SwipeScreen, SwipeConfig> = SwipeScreen.entries.associateWith { it.default },
) {
    fun swipe(screen: SwipeScreen): SwipeConfig = swipes[screen] ?: screen.default
}

/** User settings, persisted in SharedPreferences and observable. The file name is injectable for tests. */
class AppSettings(context: Context, name: String = "settings") {
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    private val _values = MutableStateFlow(read())
    val values: StateFlow<SettingsValues> = _values.asStateFlow()
    val current: SettingsValues get() = _values.value

    fun update(change: (SettingsValues) -> SettingsValues) {
        val next = change(_values.value)
        val edit = prefs.edit()
            .putBoolean(KEY_REMOVE_FINISHED, next.removeFinishedFromQueue)
            .putBoolean(KEY_DELETE_DOWNLOAD, next.deleteDownloadAfterPlayed)
            .putInt(KEY_REFRESH_HOURS, next.refreshIntervalHours)
            .putBoolean(KEY_MOBILE_DATA, next.downloadOnMobileData)
            .putInt(KEY_LOCATION, next.downloadLocation)
            .putInt(KEY_NEAR_END, next.nearEndSeconds)
        SwipeScreen.entries.forEach { screen ->
            val config = next.swipe(screen)
            edit.putString(swipeKey(screen, right = true), config.right.name)
            edit.putString(swipeKey(screen, right = false), config.left.name)
        }
        edit.apply()
        _values.value = next
    }

    private fun read(): SettingsValues {
        val d = SettingsValues()
        return SettingsValues(
            removeFinishedFromQueue = prefs.getBoolean(KEY_REMOVE_FINISHED, d.removeFinishedFromQueue),
            deleteDownloadAfterPlayed = prefs.getBoolean(KEY_DELETE_DOWNLOAD, d.deleteDownloadAfterPlayed),
            refreshIntervalHours = prefs.getInt(KEY_REFRESH_HOURS, d.refreshIntervalHours),
            downloadOnMobileData = prefs.getBoolean(KEY_MOBILE_DATA, d.downloadOnMobileData),
            downloadLocation = prefs.getInt(KEY_LOCATION, d.downloadLocation),
            nearEndSeconds = prefs.getInt(KEY_NEAR_END, d.nearEndSeconds),
            swipes = SwipeScreen.entries.associateWith { screen ->
                SwipeConfig(
                    right = readSwipe(screen, right = true) ?: screen.default.right,
                    left = readSwipe(screen, right = false) ?: screen.default.left,
                )
            },
        )
    }

    /** Unknown or no-longer-offered values fall back to the screen's default. */
    private fun readSwipe(screen: SwipeScreen, right: Boolean): SwipeAction? =
        prefs.getString(swipeKey(screen, right), null)
            ?.let { name -> SwipeAction.entries.firstOrNull { it.name == name } }
            ?.takeIf { it in screen.allowed }

    private fun swipeKey(screen: SwipeScreen, right: Boolean) = "swipe_${screen.key}_${if (right) "right" else "left"}"

    companion object {
        private const val KEY_REMOVE_FINISHED = "remove_finished_from_queue"
        private const val KEY_DELETE_DOWNLOAD = "delete_download_after_played"
        private const val KEY_REFRESH_HOURS = "refresh_interval_hours"
        private const val KEY_MOBILE_DATA = "download_on_mobile_data"
        private const val KEY_LOCATION = "download_location"
        private const val KEY_NEAR_END = "near_end_seconds"
        val REFRESH_CHOICES = listOf(0, 1, 3, 6, 12, 24)
        val NEAR_END_CHOICES = listOf(0, 10, 30, 60, 120, 300)
    }
}
