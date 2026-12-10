package com.podlistener.settings

import android.content.Context
import com.podlistener.data.PodcastDefaults
import com.podlistener.data.db.AppDatabase
import com.podlistener.playback.PlaybackPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.LocalTime
import kotlin.math.roundToInt

/** Light or dark look: following the system, or always one. */
enum class ThemeMode(val label: String) {
    SYSTEM("Follow system"),
    LIGHT("Light"),
    DARK("Dark"),
}

/** How the subscriptions grid is ordered. */
enum class SubscriptionSort(val label: String) {
    TITLE("Title"),
    RECENT_UPDATE("Recently updated"),
}

enum class AutoSleepMode(val label: String) {
    OFF("Disabled"),
    ALWAYS("Always"),
    TIME_PERIOD("Selected time period"),
}

enum class PlayerControlButton(val label: String) {
    SLEEP_TIMER("Sleep timer"),
    SPEED("Playback speed"),
    REWIND("Rewind"),
    FAST_FORWARD("Fast-forward"),
    SKIP_EPISODE("Skip episode"),
    METRONOME("Running metronome"),
}

enum class OrderedControlSlot {
    SLEEP_TIMER,
    SPEED,
    REWIND,
    PLAY_PAUSE,
    FAST_FORWARD,
    SKIP_EPISODE,
}

fun orderedControlSlots(enabled: Set<PlayerControlButton>): List<OrderedControlSlot> = buildList {
    if (PlayerControlButton.SLEEP_TIMER in enabled) add(OrderedControlSlot.SLEEP_TIMER)
    if (PlayerControlButton.SPEED in enabled) add(OrderedControlSlot.SPEED)
    if (PlayerControlButton.REWIND in enabled) add(OrderedControlSlot.REWIND)
    add(OrderedControlSlot.PLAY_PAUSE)
    if (PlayerControlButton.FAST_FORWARD in enabled) add(OrderedControlSlot.FAST_FORWARD)
    if (PlayerControlButton.SKIP_EPISODE in enabled) add(OrderedControlSlot.SKIP_EPISODE)
}

fun notificationControlOrder(enabled: Set<PlayerControlButton>): List<PlayerControlButton> =
    notificationLayout(enabled).let { listOfNotNull(it.farLeft, it.left, it.right, it.farRight) }

/**
 * Where each notification / Now Bar control sits. The system media player has four places around
 * play/pause, left to right: [farLeft] [left] (play) [right] [farRight]. It fills them from what
 * the session sends: the back-slot button goes left, the forward-slot one right, then the others
 * far left and far right, in that order; so far right can only be used once far left is.
 *
 * Rewind sits left of play and fast-forward right of it, always next to play: Samsung's small
 * lock-screen Now Bar pill shows just those two places. Skip episode always goes rightmost: when
 * nothing else fills far left, [placeholderFarLeft] puts an app-icon button there so far right opens.
 */
data class NotificationLayout(
    val farLeft: PlayerControlButton? = null,
    val left: PlayerControlButton? = null,
    val right: PlayerControlButton? = null,
    val farRight: PlayerControlButton? = null,
    /** Far left holds a do-nothing app-icon button, only so [farRight] can be used. */
    val placeholderFarLeft: Boolean = false,
)

fun notificationLayout(enabled: Set<PlayerControlButton>): NotificationLayout {
    var left = PlayerControlButton.REWIND.takeIf { it in enabled }
    var right = PlayerControlButton.FAST_FORWARD.takeIf { it in enabled }
    val extras = listOf(PlayerControlButton.SLEEP_TIMER, PlayerControlButton.METRONOME, PlayerControlButton.SPEED)
        .filter { it in enabled }.toMutableList()
    var farLeft: PlayerControlButton? = null
    var farRight: PlayerControlButton? = null
    var placeholderFarLeft = false
    if (PlayerControlButton.SKIP_EPISODE in enabled) {
        when {
            // Nothing right of play: skip takes that place, and nothing may go further right.
            right == null -> right = PlayerControlButton.SKIP_EPISODE
            // Far right needs far left filled first: an extra, or else rewind moves out there.
            extras.isNotEmpty() -> {
                farLeft = extras.removeAt(0)
                farRight = PlayerControlButton.SKIP_EPISODE
            }
            // Rewind and fast-forward stay beside play (Samsung's lock-screen Now Bar pill shows
            // only those two places); an app-icon placeholder fills far left so skip can go far right.
            left != null -> {
                placeholderFarLeft = true
                farRight = PlayerControlButton.SKIP_EPISODE
            }
            // Only fast-forward and skip: fast-forward left of play, skip right of it.
            else -> {
                left = right
                right = PlayerControlButton.SKIP_EPISODE
            }
        }
        if (left == null && extras.isNotEmpty()) left = extras.removeAt(0)
        if (farLeft == null && !placeholderFarLeft && extras.isNotEmpty()) farLeft = extras.removeAt(0)
        // Anything left over would land right of skip; there's no room for it.
    } else {
        if (left == null && extras.isNotEmpty()) left = extras.removeAt(0)
        if (right == null && extras.isNotEmpty()) right = extras.removeAt(0)
        if (extras.isNotEmpty()) farLeft = extras.removeAt(0)
        if (extras.isNotEmpty()) farRight = extras.removeAt(0)
    }
    return NotificationLayout(farLeft, left, right, farRight, placeholderFarLeft)
}

/**
 * The player buttons while the phone is connected to a car (Android Auto). The car screen puts
 * the back-slot button where "previous" goes and the forward-slot one where "next" goes, then the
 * [extras] beside play and in its overflow, in order. So rewind and fast-forward get those slots,
 * and skip episode comes last, never in the "next" place where a tap would mark the episode played.
 * A missing rewind or fast-forward leaves its slot empty rather than moving something else in.
 */
data class CarLayout(
    val back: PlayerControlButton? = null,
    val forward: PlayerControlButton? = null,
    val extras: List<PlayerControlButton> = emptyList(),
)

fun carLayout(enabled: Set<PlayerControlButton>): CarLayout = CarLayout(
    back = PlayerControlButton.REWIND.takeIf { it in enabled },
    forward = PlayerControlButton.FAST_FORWARD.takeIf { it in enabled },
    extras = listOf(PlayerControlButton.SPEED, PlayerControlButton.SLEEP_TIMER, PlayerControlButton.METRONOME, PlayerControlButton.SKIP_EPISODE)
        .filter { it in enabled },
)

data class SettingsValues(
    val deleteDownloadAfterPlayed: Boolean = true,
    /** 0 = background refresh off. */
    val refreshIntervalHours: Int = 6,
    /**
     * Refresh every day at these minutes of the day (0..1439, sorted) instead of every few hours;
     * empty = use [refreshIntervalHours].
     */
    val refreshDailyTimes: List<Int> = emptyList(),
    val downloadOnMobileData: Boolean = true,
    /** Index into EpisodeFiles.locations(): 0 = phone storage. */
    val downloadLocation: Int = 0,
    /** Leaving an episode with less than this left counts as finishing it. 0 = only when it really ends. */
    val nearEndSeconds: Int = 30,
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
    val notificationControlButtons: Set<PlayerControlButton> = AppSettings.DEFAULT_NOTIFICATION_CONTROL_BUTTONS,
    /** Experimental: on-device captions page in the full player. */
    val liveCaptions: Boolean = false,
    /** Evens out loudness between and within episodes (see VolumeNormalizer). */
    val volumeNormalization: Boolean = false,
    /** Live captions engine: LiveCaptions.ENGINE_ANDROID, ENGINE_MLKIT_BASIC or ENGINE_MLKIT_ADVANCED. */
    val captionEngine: String = "android",
    /** Live captions language: LiveCaptions.LANGUAGE_AUTO (English or Chinese), _ENGLISH or _CHINESE. */
    val captionLanguage: String = "auto",
    val subscriptionSort: SubscriptionSort = SubscriptionSort.TITLE,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    /** What newly subscribed podcasts start with (Settings → Podcast settings). */
    val podcastDefaults: PodcastDefaults = PodcastDefaults(),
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
    val prefsName: String = "settings",
    private val onChanged: () -> Unit = {},
) {
    private val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    init {
        // Set-ups from before the running metronome get its notification button once, where it
        // fits without pushing out a button already shown.
        if (prefs.contains(KEY_NOTIFICATION_CONTROL_BUTTONS) && !prefs.getBoolean(KEY_METRONOME_BUTTON_OFFERED, false)) {
            val saved = prefs.getString(KEY_NOTIFICATION_CONTROL_BUTTONS, "").orEmpty()
                .split(',')
                .mapNotNull { name -> PlayerControlButton.entries.firstOrNull { it.name == name.trim() } }
                .toSet()
            val edit = prefs.edit().putBoolean(KEY_METRONOME_BUTTON_OFFERED, true)
            if (metronomeFits(saved)) {
                edit.putString(
                    KEY_NOTIFICATION_CONTROL_BUTTONS,
                    (saved + PlayerControlButton.METRONOME).joinToString(",") { it.name },
                )
            }
            edit.apply()
        }
    }

    private val _values = MutableStateFlow(read())
    val values: StateFlow<SettingsValues> = _values.asStateFlow()
    val current: SettingsValues get() = _values.value

    fun reload() {
        _values.value = read()
        onChanged()
    }

    fun update(change: (SettingsValues) -> SettingsValues) {
        val raw = change(_values.value)
        val next = raw.copy(
            rewindSeconds = raw.rewindSeconds.coerceAtLeast(1),
            fastForwardSeconds = raw.fastForwardSeconds.coerceAtLeast(1),
            availableSpeeds = raw.availableSpeeds
                .filter { it in MIN_CUSTOM_SPEED..MAX_CUSTOM_SPEED }
                .distinct()
                .sorted()
                .ifEmpty { PlaybackPrefs.SPEEDS },
            lastSleepTimerMinutes = raw.lastSleepTimerMinutes.coerceIn(1, 240),
            refreshDailyTimes = cleanDailyTimes(raw.refreshDailyTimes),
            autoSleepStartHour = raw.autoSleepStartHour.coerceIn(0, 23),
            autoSleepStartMinute = raw.autoSleepStartMinute.coerceIn(0, 59),
            autoSleepEndHour = raw.autoSleepEndHour.coerceIn(0, 23),
            autoSleepEndMinute = raw.autoSleepEndMinute.coerceIn(0, 59),
        )
        val edit = prefs.edit()
            .putBoolean(KEY_DELETE_DOWNLOAD, next.deleteDownloadAfterPlayed)
            .putInt(KEY_REFRESH_HOURS, next.refreshIntervalHours)
            .putString(KEY_REFRESH_DAILY_TIMES, next.refreshDailyTimes.joinToString(","))
            .remove(KEY_REFRESH_DAILY_AT)
            .putBoolean(KEY_MOBILE_DATA, next.downloadOnMobileData)
            .putInt(KEY_LOCATION, next.downloadLocation)
            .putInt(KEY_NEAR_END, next.nearEndSeconds)
            .putBoolean(KEY_AUTO_DOWNLOAD_ON_QUEUE, next.autoDownloadOnAddToQueue)
            .putBoolean(KEY_LIVE_CAPTIONS, next.liveCaptions)
            .putBoolean(KEY_VOLUME_NORMALIZATION, next.volumeNormalization)
            .putString(KEY_CAPTION_ENGINE, next.captionEngine)
            .putString(KEY_CAPTION_LANGUAGE, next.captionLanguage)
            .putString(KEY_SUBSCRIPTION_SORT, next.subscriptionSort.name)
            .putString(KEY_THEME_MODE, next.themeMode.name)
            .putInt(KEY_REWIND_SECONDS, next.rewindSeconds)
            .putInt(KEY_FAST_FORWARD_SECONDS, next.fastForwardSeconds)
            .putString(KEY_AVAILABLE_SPEEDS, next.availableSpeeds.joinToString(","))
            .putInt(KEY_LAST_SLEEP_MINUTES, next.lastSleepTimerMinutes)
            .putString(KEY_AUTO_SLEEP_MODE, next.autoSleepMode.name)
            .putInt(KEY_AUTO_SLEEP_START_HOUR, next.autoSleepStartHour)
            .putInt(KEY_AUTO_SLEEP_START_MINUTE, next.autoSleepStartMinute)
            .putInt(KEY_AUTO_SLEEP_END_HOUR, next.autoSleepEndHour)
            .putInt(KEY_AUTO_SLEEP_END_MINUTE, next.autoSleepEndMinute)
            .putString(KEY_NOTIFICATION_CONTROL_BUTTONS, next.notificationControlButtons.joinToString(",") { it.name })
            .putBoolean(KEY_METRONOME_BUTTON_OFFERED, true)
            .putFloat(KEY_PODCAST_SPEED, next.podcastDefaults.speed ?: -1f)
            .putInt(KEY_PODCAST_SKIP_INTRO, next.podcastDefaults.skipIntroSeconds.coerceAtLeast(0))
            .putInt(KEY_PODCAST_SKIP_ENDING, next.podcastDefaults.skipEndingSeconds.coerceAtLeast(0))
            .putBoolean(KEY_PODCAST_AUTO_DOWNLOAD, next.podcastDefaults.autoDownload)
            .putBoolean(KEY_PODCAST_KEEP_UPDATED, next.podcastDefaults.keepUpdated)
            .putBoolean(KEY_PODCAST_NOTIFY, next.podcastDefaults.notifyNewEpisodes)
            .putBoolean(KEY_PODCAST_AUTO_INBOX, next.podcastDefaults.autoAddToInbox)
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

    private fun readDailyTimes(): List<Int> {
        val list = prefs.getString(KEY_REFRESH_DAILY_TIMES, null)
        if (list != null) return cleanDailyTimes(list.split(',').mapNotNull { it.trim().toIntOrNull() })
        // Older versions kept a single daily time.
        return cleanDailyTimes(listOf(prefs.getInt(KEY_REFRESH_DAILY_AT, -1)))
    }

    private fun read(): SettingsValues {
        val d = SettingsValues()
        val parsedSpeeds = prefs.getString(KEY_AVAILABLE_SPEEDS, null)
            ?.split(',')
            ?.mapNotNull { it.trim().toFloatOrNull() }
            ?.filter { it in MIN_CUSTOM_SPEED..MAX_CUSTOM_SPEED }
            ?.distinct()
            ?.sorted()
            ?.takeIf { it.isNotEmpty() }
            ?: d.availableSpeeds
        val parsedNotificationButtons = if (!prefs.contains(KEY_NOTIFICATION_CONTROL_BUTTONS)) {
            d.notificationControlButtons
        } else {
            prefs.getString(KEY_NOTIFICATION_CONTROL_BUTTONS, "")
                .orEmpty()
                .split(',')
                .mapNotNull { name -> PlayerControlButton.entries.firstOrNull { it.name == name.trim() } }
                .toSet()
        }
        return SettingsValues(
            deleteDownloadAfterPlayed = prefs.getBoolean(KEY_DELETE_DOWNLOAD, d.deleteDownloadAfterPlayed),
            refreshIntervalHours = prefs.getInt(KEY_REFRESH_HOURS, d.refreshIntervalHours),
            refreshDailyTimes = readDailyTimes(),
            downloadOnMobileData = prefs.getBoolean(KEY_MOBILE_DATA, d.downloadOnMobileData),
            downloadLocation = prefs.getInt(KEY_LOCATION, d.downloadLocation),
            nearEndSeconds = prefs.getInt(KEY_NEAR_END, d.nearEndSeconds),
            autoDownloadOnAddToQueue = prefs.getBoolean(KEY_AUTO_DOWNLOAD_ON_QUEUE, d.autoDownloadOnAddToQueue),
            liveCaptions = prefs.getBoolean(KEY_LIVE_CAPTIONS, d.liveCaptions),
            volumeNormalization = prefs.getBoolean(KEY_VOLUME_NORMALIZATION, d.volumeNormalization),
            captionEngine = prefs.getString(KEY_CAPTION_ENGINE, null) ?: d.captionEngine,
            captionLanguage = prefs.getString(KEY_CAPTION_LANGUAGE, null) ?: d.captionLanguage,
            subscriptionSort = prefs.getString(KEY_SUBSCRIPTION_SORT, null)
                ?.let { name -> SubscriptionSort.entries.firstOrNull { it.name == name } }
                ?: d.subscriptionSort,
            themeMode = prefs.getString(KEY_THEME_MODE, null)
                ?.let { name -> ThemeMode.entries.firstOrNull { it.name == name } }
                ?: d.themeMode,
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
            notificationControlButtons = parsedNotificationButtons,
            podcastDefaults = d.podcastDefaults.let { pd ->
                PodcastDefaults(
                    speed = prefs.getFloat(KEY_PODCAST_SPEED, -1f).takeIf { it in MIN_CUSTOM_SPEED..MAX_CUSTOM_SPEED },
                    skipIntroSeconds = prefs.getInt(KEY_PODCAST_SKIP_INTRO, pd.skipIntroSeconds).coerceAtLeast(0),
                    skipEndingSeconds = prefs.getInt(KEY_PODCAST_SKIP_ENDING, pd.skipEndingSeconds).coerceAtLeast(0),
                    autoDownload = prefs.getBoolean(KEY_PODCAST_AUTO_DOWNLOAD, pd.autoDownload),
                    keepUpdated = prefs.getBoolean(KEY_PODCAST_KEEP_UPDATED, pd.keepUpdated),
                    notifyNewEpisodes = prefs.getBoolean(KEY_PODCAST_NOTIFY, pd.notifyNewEpisodes),
                    autoAddToInbox = prefs.getBoolean(KEY_PODCAST_AUTO_INBOX, pd.autoAddToInbox),
                )
            },
        )
    }

    /**
     * The add-to-queue location from before each queue had its own, removed as it's read; the
     * caller applies it to every queue. Null once taken (or if it was never set).
     */
    fun takeLegacyAddToQueueLocation(): QueueLocation? {
        if (!prefs.contains(KEY_ADD_TO_QUEUE_LOCATION) && !prefs.contains(KEY_ADD_TO_NON_PLAYING_QUEUE_LOCATION)) return null
        val legacy = prefs.getString(KEY_ADD_TO_QUEUE_LOCATION, null)?.let(QueueLocation::parse)
        prefs.edit().remove(KEY_ADD_TO_QUEUE_LOCATION).remove(KEY_ADD_TO_NON_PLAYING_QUEUE_LOCATION).apply()
        return legacy
    }

    /** Unknown or no-longer-offered values fall back to the screen's default. */
    private fun readSwipe(screen: SwipeScreen, right: Boolean): SwipeAction? =
        prefs.getString(swipeKey(screen, right), null)
            ?.let { name -> SwipeAction.entries.firstOrNull { it.name == name } }
            ?.takeIf { it in screen.allowed }

    private fun swipeKey(screen: SwipeScreen, right: Boolean) = "swipe_${screen.key}_${if (right) "right" else "left"}"
    private fun swipeQueueKey(screen: SwipeScreen, right: Boolean) = "swipe_${screen.key}_${if (right) "right" else "left"}_queue"

    companion object {
        private const val KEY_DELETE_DOWNLOAD = "delete_download_after_played"
        private const val KEY_REFRESH_HOURS = "refresh_interval_hours"
        /** Before several daily times: one minute of the day, -1 = off. Read once, then removed. */
        private const val KEY_REFRESH_DAILY_AT = "refresh_daily_at_minute"
        private const val KEY_REFRESH_DAILY_TIMES = "refresh_daily_times"

        /** Valid minutes of the day only, each once, earliest first. */
        fun cleanDailyTimes(times: List<Int>): List<Int> = times.filter { it in 0 until 24 * 60 }.distinct().sorted()
        private const val KEY_MOBILE_DATA = "download_on_mobile_data"
        private const val KEY_LOCATION = "download_location"
        private const val KEY_NEAR_END = "near_end_seconds"
        // Legacy app-wide add-to-queue settings, now per queue; see takeLegacyAddToQueueLocation.
        const val KEY_ADD_TO_QUEUE_LOCATION = "add_to_queue_location"
        private const val KEY_ADD_TO_NON_PLAYING_QUEUE_LOCATION = "add_to_non_playing_queue_location"
        private const val KEY_AUTO_DOWNLOAD_ON_QUEUE = "auto_download_on_add_to_queue"
        private const val KEY_LIVE_CAPTIONS = "live_captions"
        private const val KEY_CAPTION_ENGINE = "caption_engine"
        private const val KEY_CAPTION_LANGUAGE = "caption_language"
        private const val KEY_VOLUME_NORMALIZATION = "volume_normalization"
        private const val KEY_SUBSCRIPTION_SORT = "subscription_sort"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_REWIND_SECONDS = "rewind_seconds"
        private const val KEY_FAST_FORWARD_SECONDS = "fast_forward_seconds"
        private const val KEY_AVAILABLE_SPEEDS = "available_speeds"
        private const val KEY_LAST_SLEEP_MINUTES = "last_sleep_timer_minutes"
        private const val KEY_AUTO_SLEEP_MODE = "auto_sleep_mode"
        private const val KEY_AUTO_SLEEP_START_HOUR = "auto_sleep_start_hour"
        private const val KEY_AUTO_SLEEP_START_MINUTE = "auto_sleep_start_minute"
        private const val KEY_AUTO_SLEEP_END_HOUR = "auto_sleep_end_hour"
        private const val KEY_AUTO_SLEEP_END_MINUTE = "auto_sleep_end_minute"
        private const val KEY_NOTIFICATION_CONTROL_BUTTONS = "notification_control_buttons"
        private const val KEY_METRONOME_BUTTON_OFFERED = "metronome_button_offered"
        private const val KEY_PODCAST_SPEED = "podcast_default_speed"
        private const val KEY_PODCAST_SKIP_INTRO = "podcast_default_skip_intro"
        private const val KEY_PODCAST_SKIP_ENDING = "podcast_default_skip_ending"
        private const val KEY_PODCAST_AUTO_DOWNLOAD = "podcast_default_auto_download"
        private const val KEY_PODCAST_KEEP_UPDATED = "podcast_default_keep_updated"
        private const val KEY_PODCAST_NOTIFY = "podcast_default_notify"
        private const val KEY_PODCAST_AUTO_INBOX = "podcast_default_auto_add_to_inbox"

        const val MIN_CUSTOM_SPEED = 0.5f
        const val MAX_CUSTOM_SPEED = 5.0f

        private val CUSTOM_SPEED_REGEX = Regex("^\\d{0,2}(\\.\\d)?$")

        fun sanitizeSpeedInput(input: String): String {
            val out = StringBuilder()
            var seenDot = false
            var intDigits = 0
            var fracDigits = 0
            for (ch in input) {
                when {
                    ch.isDigit() -> {
                        if (!seenDot && intDigits < 2) {
                            out.append(ch)
                            intDigits++
                        } else if (seenDot && fracDigits < 1) {
                            out.append(ch)
                            fracDigits++
                        }
                    }
                    ch == '.' && !seenDot -> {
                        out.append('.')
                        seenDot = true
                    }
                }
            }
            return out.toString()
        }

        fun parseCustomSpeed(input: String): Float? {
            val trimmed = input.trim()
            if (trimmed.isEmpty() || trimmed == "." || !CUSTOM_SPEED_REGEX.matches(trimmed)) return null
            val parsed = trimmed.toFloatOrNull() ?: return null
            val rounded = (parsed * 10f).roundToInt() / 10f
            return rounded.takeIf { it in MIN_CUSTOM_SPEED..MAX_CUSTOM_SPEED }
        }

        /** Adding the metronome to [buttons] shows it and keeps every button shown now. */
        fun metronomeFits(buttons: Set<PlayerControlButton>): Boolean {
            val before = notificationControlOrder(buttons).toSet()
            val after = notificationControlOrder(buttons + PlayerControlButton.METRONOME).toSet()
            return PlayerControlButton.METRONOME in after && after.containsAll(before)
        }

        val REFRESH_CHOICES = listOf(0, 1, 3, 6, 12, 24)
        val NEAR_END_CHOICES = listOf(0, 10, 30, 60, 120, 300)
        val SKIP_CHOICES = listOf(5, 10, 15, 20, 30, 60)
        val ALL_SPEED_CHOICES = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)
        val WIDGET_OPACITY_CHOICES = listOf(20, 40, 60, 80, 100)
        val DEFAULT_NOTIFICATION_CONTROL_BUTTONS = setOf(
            PlayerControlButton.REWIND,
            PlayerControlButton.FAST_FORWARD,
            PlayerControlButton.METRONOME,
        )
    }
}
