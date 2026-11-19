package com.podlistener.wear.download

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class WatchSettingsValues(
    /** Download the top [autoDownloadCount] of the active queue while charging on Wi-Fi. */
    val autoDownload: Boolean = false,
    val autoDownloadCount: Int = 3,
    val storageCapMb: Int = 2048,
    val askedNotifications: Boolean = false,
)

/** The watch's own settings (the rest come from the phone). File name injectable for tests. */
class WatchSettings(context: Context, name: String = "watch_settings") {
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val _values = MutableStateFlow(read())
    val values: StateFlow<WatchSettingsValues> = _values.asStateFlow()
    val current: WatchSettingsValues get() = _values.value

    fun update(change: (WatchSettingsValues) -> WatchSettingsValues) {
        val next = change(_values.value).let {
            it.copy(autoDownloadCount = it.autoDownloadCount.coerceIn(1, 10), storageCapMb = it.storageCapMb.coerceAtLeast(256))
        }
        prefs.edit()
            .putBoolean(KEY_AUTO, next.autoDownload)
            .putInt(KEY_COUNT, next.autoDownloadCount)
            .putInt(KEY_CAP, next.storageCapMb)
            .putBoolean(KEY_ASKED, next.askedNotifications)
            .apply()
        _values.value = next
    }

    private fun read(): WatchSettingsValues {
        val d = WatchSettingsValues()
        return WatchSettingsValues(
            autoDownload = prefs.getBoolean(KEY_AUTO, d.autoDownload),
            autoDownloadCount = prefs.getInt(KEY_COUNT, d.autoDownloadCount),
            storageCapMb = prefs.getInt(KEY_CAP, d.storageCapMb),
            askedNotifications = prefs.getBoolean(KEY_ASKED, d.askedNotifications),
        )
    }

    companion object {
        private const val KEY_AUTO = "auto_download_enabled"
        private const val KEY_COUNT = "auto_download_count"
        private const val KEY_CAP = "storage_cap_mb"
        private const val KEY_ASKED = "asked_notifications"
        val CAP_CHOICES_MB = listOf(512, 1024, 2048, 4096)
    }
}
