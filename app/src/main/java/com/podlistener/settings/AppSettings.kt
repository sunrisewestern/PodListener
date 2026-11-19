package com.podlistener.settings

import android.content.Context
import com.podlistener.data.db.AppDatabase
import com.podlistener.playback.PlaybackPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.LocalTime

enum class AutoSleepMode(val label: String) {
    OFF("Disabled"),
    ALWAYS("Always"),
    TIME_PERIOD("Selected time period"),
}

enum class WidgetButton(val label: String) {
    REWIND("Rewind"),
    FAST_FORWARD("Fast-forward"),
    SKIP_EPISODE("Skip episode"),
    SPEED("Playback speed"),
    SLEEP_TIMER("Sleep timer"),
}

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
    val addToQueueLocation: QueueLocation = QueueLocation.AFTER_CURRENT,
    val autoDownloadOnAddToQueue: Boolean = false,
    val swipes: Map<SwipeScreen, SwipeConfig> = SwipeScreen.entries.associateWith { it.default },
    val rewindSeconds: Int = 10,
    val fastForwardSeconds: Int = 30,
    val availableSpeeds: List<Float> = PlaybackPrefs.SPEEDS,
    val lastSleepTimerMinutes: Int = 15,
    val autoSleepMode: AutoSleepMode = AutoSleepMode.OFF,
    val autoSleepStartHour: Int = 22,
    val autoSleepStartMinute: Int = 0,
    val autoSleepEndHour: Int = 6,
    val autoSleepEndMinute: Int = 0,
    val widgetButtons: List<WidgetButton> = AppSettings.DEFAULT_WIDGET_BUTTONS,
    val widgetOpacityPercent: Int = 80,
    val widgetUseCoverBackground: Boolean = false,
) {
    fun swipe(screen: SwipeScreen): SwipeConfig = swipes[screen] ?: screen.default

    fun shouldAutoStartSleepTimer(now: LocalTime = LocalTime.now()): Boolean = when (autoSleepMode) {
        AutoSleepMode.OFF -> false
        AutoSleepMode.ALWAYS -> true
        AutoSleepMode.TIME_PERIOD -> {
            val start = LocalTime.of(autoSleepStartHour.coerceIn(0, 23), autoSleepStartMinute.coerceIn(0, 59))
            val end = LocalTime.of(autoSleepEndHour.coerceIn(0, 23), autoSleepEndMinute.coerceIn(0, 59))
            if (start <= end) {
                !now.isBefore(start) && !now.isAfter(end)
            } else {
                !now.isBefore(start) || !now.isAfter(end)
            }
        }
    }
}

/** User settings, persisted in SharedPreferences and observable. The file name is injectable for tests. */
class AppSettings(
    context: Context,
    name: String = "settings",
    private val onChanged: () -> Unit = {},
) {
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    private val _values = MutableStateFlow(read())
    val values: StateFlow<SettingsValues> = _values.asStateFlow()
    val current: SettingsValues get() = _values.value

    fun update(change: (SettingsValues) -> SettingsValues) {
        val raw = change(_values.value)
        val next = raw.copy(
            rewindSeconds = raw.rewindSeconds.coerceAtLeast(1),
            fastForwardSeconds = raw.fastForwardSeconds.coerceAtLeast(1),
            availableSpeeds = raw.availableSpeeds.distinct().sorted().ifEmpty { PlaybackPrefs.SPEEDS },
            lastSleepTimerMinutes = raw.lastSleepTimerMinutes.coerceIn(1, 240),
            autoSleepStartHour = raw.autoSleepStartHour.coerceIn(0, 23),
            autoSleepStartMinute = raw.autoSleepStartMinute.coerceIn(0, 59),
            autoSleepEndHour = raw.autoSleepEndHour.coerceIn(0, 23),
            autoSleepEndMinute = raw.autoSleepEndMinute.coerceIn(0, 59),
            widgetButtons = normalizeWidgetButtons(raw.widgetButtons),
            widgetOpacityPercent = raw.widgetOpacityPercent.coerceIn(0, 100),
        )
        val edit = prefs.edit()
            .putBoolean(KEY_REMOVE_FINISHED, next.removeFinishedFromQueue)
            .putBoolean(KEY_DELETE_DOWNLOAD, next.deleteDownloadAfterPlayed)
            .putInt(KEY_REFRESH_HOURS, next.refreshIntervalHours)
            .putBoolean(KEY_MOBILE_DATA, next.downloadOnMobileData)
            .putInt(KEY_LOCATION, next.downloadLocation)
            .putInt(KEY_NEAR_END, next.nearEndSeconds)
            .putString(KEY_ADD_TO_QUEUE_LOCATION, next.addToQueueLocation.name)
            .putBoolean(KEY_AUTO_DOWNLOAD_ON_QUEUE, next.autoDownloadOnAddToQueue)
            .putInt(KEY_REWIND_SECONDS, next.rewindSeconds)
            .putInt(KEY_FAST_FORWARD_SECONDS, next.fastForwardSeconds)
            .putString(KEY_AVAILABLE_SPEEDS, next.availableSpeeds.joinToString(","))
            .putInt(KEY_LAST_SLEEP_MINUTES, next.lastSleepTimerMinutes)
            .putString(KEY_AUTO_SLEEP_MODE, next.autoSleepMode.name)
            .putInt(KEY_AUTO_SLEEP_START_HOUR, next.autoSleepStartHour)
            .putInt(KEY_AUTO_SLEEP_START_MINUTE, next.autoSleepStartMinute)
            .putInt(KEY_AUTO_SLEEP_END_HOUR, next.autoSleepEndHour)
            .putInt(KEY_AUTO_SLEEP_END_MINUTE, next.autoSleepEndMinute)
            .putString(KEY_WIDGET_BUTTONS, next.widgetButtons.joinToString(",") { it.name })
            .putInt(KEY_WIDGET_OPACITY, next.widgetOpacityPercent)
            .putBoolean(KEY_WIDGET_COVER_BG, next.widgetUseCoverBackground)
        SwipeScreen.entries.forEach { screen ->
            val config = next.swipe(screen)
            edit.putString(swipeKey(screen, right = true), config.right.name)
            edit.putString(swipeKey(screen, right = false), config.left.name)
            edit.putLong(swipeQueueKey(screen, right = true), config.rightQueueId)
            edit.putLong(swipeQueueKey(screen, right = false), config.leftQueueId)
        }
        edit.apply()
        _values.value = next
        onChanged()
    }

    private fun read(): SettingsValues {
        val d = SettingsValues()
        val parsedSpeeds = prefs.getString(KEY_AVAILABLE_SPEEDS, null)
            ?.split(',')
            ?.mapNotNull { it.trim().toFloatOrNull() }
            ?.distinct()
            ?.sorted()
            ?.takeIf { it.isNotEmpty() }
            ?: d.availableSpeeds
        val parsedWidgetButtons = prefs.getString(KEY_WIDGET_BUTTONS, null)
            ?.split(',')
            ?.mapNotNull { name -> WidgetButton.entries.firstOrNull { it.name == name.trim() } }
            ?.let(::normalizeWidgetButtons)
            ?: d.widgetButtons
        return SettingsValues(
            removeFinishedFromQueue = prefs.getBoolean(KEY_REMOVE_FINISHED, d.removeFinishedFromQueue),
            deleteDownloadAfterPlayed = prefs.getBoolean(KEY_DELETE_DOWNLOAD, d.deleteDownloadAfterPlayed),
            refreshIntervalHours = prefs.getInt(KEY_REFRESH_HOURS, d.refreshIntervalHours),
            downloadOnMobileData = prefs.getBoolean(KEY_MOBILE_DATA, d.downloadOnMobileData),
            downloadLocation = prefs.getInt(KEY_LOCATION, d.downloadLocation),
            nearEndSeconds = prefs.getInt(KEY_NEAR_END, d.nearEndSeconds),
            addToQueueLocation = prefs.getString(KEY_ADD_TO_QUEUE_LOCATION, null)
                ?.let { name -> QueueLocation.entries.firstOrNull { it.name == name } }
                ?: d.addToQueueLocation,
            autoDownloadOnAddToQueue = prefs.getBoolean(KEY_AUTO_DOWNLOAD_ON_QUEUE, d.autoDownloadOnAddToQueue),
            swipes = SwipeScreen.entries.associateWith { screen ->
                SwipeConfig(
                    right = readSwipe(screen, right = true) ?: screen.default.right,
                    left = readSwipe(screen, right = false) ?: screen.default.left,
                    rightQueueId = prefs.getLong(swipeQueueKey(screen, right = true), AppDatabase.DEFAULT_QUEUE_ID),
                    leftQueueId = prefs.getLong(swipeQueueKey(screen, right = false), AppDatabase.DEFAULT_QUEUE_ID),
                )
            },
            rewindSeconds = prefs.getInt(KEY_REWIND_SECONDS, d.rewindSeconds).coerceAtLeast(1),
            fastForwardSeconds = prefs.getInt(KEY_FAST_FORWARD_SECONDS, d.fastForwardSeconds).coerceAtLeast(1),
            availableSpeeds = parsedSpeeds,
            lastSleepTimerMinutes = prefs.getInt(KEY_LAST_SLEEP_MINUTES, d.lastSleepTimerMinutes).coerceIn(1, 240),
            autoSleepMode = prefs.getString(KEY_AUTO_SLEEP_MODE, null)
                ?.let { name -> AutoSleepMode.entries.firstOrNull { it.name == name } }
                ?: d.autoSleepMode,
            autoSleepStartHour = prefs.getInt(KEY_AUTO_SLEEP_START_HOUR, d.autoSleepStartHour).coerceIn(0, 23),
            autoSleepStartMinute = prefs.getInt(KEY_AUTO_SLEEP_START_MINUTE, d.autoSleepStartMinute).coerceIn(0, 59),
            autoSleepEndHour = prefs.getInt(KEY_AUTO_SLEEP_END_HOUR, d.autoSleepEndHour).coerceIn(0, 23),
            autoSleepEndMinute = prefs.getInt(KEY_AUTO_SLEEP_END_MINUTE, d.autoSleepEndMinute).coerceIn(0, 59),
            widgetButtons = parsedWidgetButtons,
            widgetOpacityPercent = prefs.getInt(KEY_WIDGET_OPACITY, d.widgetOpacityPercent).coerceIn(0, 100),
            widgetUseCoverBackground = prefs.getBoolean(KEY_WIDGET_COVER_BG, d.widgetUseCoverBackground),
        )
    }

    private fun normalizeWidgetButtons(buttons: List<WidgetButton>): List<WidgetButton> {
        if (buttons.size >= 4) return buttons.take(4)
        return buttons + DEFAULT_WIDGET_BUTTONS.drop(buttons.size)
    }

    /** Unknown or no-longer-offered values fall back to the screen's default. */
    private fun readSwipe(screen: SwipeScreen, right: Boolean): SwipeAction? =
        prefs.getString(swipeKey(screen, right), null)
            ?.let { name -> SwipeAction.entries.firstOrNull { it.name == name } }
            ?.takeIf { it in screen.allowed }

    private fun swipeKey(screen: SwipeScreen, right: Boolean) = "swipe_${screen.key}_${if (right) "right" else "left"}"
    private fun swipeQueueKey(screen: SwipeScreen, right: Boolean) = "swipe_${screen.key}_${if (right) "right" else "left"}_queue"

    companion object {
        private const val KEY_REMOVE_FINISHED = "remove_finished_from_queue"
        private const val KEY_DELETE_DOWNLOAD = "delete_download_after_played"
        private const val KEY_REFRESH_HOURS = "refresh_interval_hours"
        private const val KEY_MOBILE_DATA = "download_on_mobile_data"
        private const val KEY_LOCATION = "download_location"
        private const val KEY_NEAR_END = "near_end_seconds"
        private const val KEY_ADD_TO_QUEUE_LOCATION = "add_to_queue_location"
        private const val KEY_AUTO_DOWNLOAD_ON_QUEUE = "auto_download_on_add_to_queue"
        private const val KEY_REWIND_SECONDS = "rewind_seconds"
        private const val KEY_FAST_FORWARD_SECONDS = "fast_forward_seconds"
        private const val KEY_AVAILABLE_SPEEDS = "available_speeds"
        private const val KEY_LAST_SLEEP_MINUTES = "last_sleep_timer_minutes"
        private const val KEY_AUTO_SLEEP_MODE = "auto_sleep_mode"
        private const val KEY_AUTO_SLEEP_START_HOUR = "auto_sleep_start_hour"
        private const val KEY_AUTO_SLEEP_START_MINUTE = "auto_sleep_start_minute"
        private const val KEY_AUTO_SLEEP_END_HOUR = "auto_sleep_end_hour"
        private const val KEY_AUTO_SLEEP_END_MINUTE = "auto_sleep_end_minute"
        private const val KEY_WIDGET_BUTTONS = "widget_buttons"
        private const val KEY_WIDGET_OPACITY = "widget_opacity_percent"
        private const val KEY_WIDGET_COVER_BG = "widget_use_cover_background"

        val REFRESH_CHOICES = listOf(0, 1, 3, 6, 12, 24)
        val NEAR_END_CHOICES = listOf(0, 10, 30, 60, 120, 300)
        val SKIP_CHOICES = listOf(5, 10, 15, 30, 60)
        val ALL_SPEED_CHOICES = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)
        val WIDGET_OPACITY_CHOICES = listOf(20, 40, 60, 80, 100)
        val DEFAULT_WIDGET_BUTTONS = listOf(
            WidgetButton.REWIND,
            WidgetButton.FAST_FORWARD,
            WidgetButton.SKIP_EPISODE,
            WidgetButton.SLEEP_TIMER,
        )
    }
}
