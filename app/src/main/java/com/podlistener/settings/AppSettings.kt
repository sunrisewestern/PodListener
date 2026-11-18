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
)

/** User settings, persisted in SharedPreferences and observable. The file name is injectable for tests. */
class AppSettings(context: Context, name: String = "settings") {
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    private val _values = MutableStateFlow(read())
    val values: StateFlow<SettingsValues> = _values.asStateFlow()
    val current: SettingsValues get() = _values.value

    fun update(change: (SettingsValues) -> SettingsValues) {
        val next = change(_values.value)
        prefs.edit()
            .putBoolean(KEY_REMOVE_FINISHED, next.removeFinishedFromQueue)
            .putBoolean(KEY_DELETE_DOWNLOAD, next.deleteDownloadAfterPlayed)
            .putInt(KEY_REFRESH_HOURS, next.refreshIntervalHours)
            .putBoolean(KEY_MOBILE_DATA, next.downloadOnMobileData)
            .putInt(KEY_LOCATION, next.downloadLocation)
            .apply()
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
        )
    }

    companion object {
        private const val KEY_REMOVE_FINISHED = "remove_finished_from_queue"
        private const val KEY_DELETE_DOWNLOAD = "delete_download_after_played"
        private const val KEY_REFRESH_HOURS = "refresh_interval_hours"
        private const val KEY_MOBILE_DATA = "download_on_mobile_data"
        private const val KEY_LOCATION = "download_location"
        val REFRESH_CHOICES = listOf(0, 1, 3, 6, 12, 24)
    }
}
