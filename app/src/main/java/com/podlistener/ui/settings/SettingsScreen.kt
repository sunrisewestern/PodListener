package com.podlistener.ui.settings

import com.podlistener.update.AppUpdater
import androidx.compose.material.icons.filled.SystemUpdate
import android.content.Context
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayCircleOutline
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.Podcasts
import androidx.compose.ui.res.vectorResource
import com.podlistener.captions.LiveCaptions
import com.podlistener.R
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.FilterChip
import androidx.compose.material3.TextButton
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.podlistener.data.backup.BackupImporter
import com.podlistener.data.backup.BackupSource
import com.podlistener.data.backup.RestoreState
import com.podlistener.data.db.AppDatabase
import androidx.compose.material3.Checkbox
import com.podlistener.data.opml.ImportState
import com.podlistener.data.opml.OpmlFeed
import com.podlistener.data.db.QueueEntity
import com.podlistener.playback.PlaybackPrefs
import com.podlistener.settings.AutoSleepMode
import com.podlistener.settings.PlayerControlButton
import com.podlistener.settings.QueueLocation
import com.podlistener.settings.ThemeMode
import com.podlistener.settings.SwipeAction
import com.podlistener.settings.SwipeConfig
import com.podlistener.settings.SwipeScreen
import com.podlistener.ui.common.Format
import com.podlistener.ui.common.queueNameFor
import com.podlistener.data.opml.OpmlRepository
import com.podlistener.download.DownloadRepository
import com.podlistener.download.EpisodeFiles
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import com.podlistener.refresh.RefreshWorker
import com.podlistener.settings.AppSettings
import com.podlistener.settings.SettingsValues
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.IOException
import com.podlistener.data.FeedRepository
import com.podlistener.metronome.Metronome
import com.podlistener.ui.podcast.PodcastSettings
import com.podlistener.ui.podcast.PodcastSettingsDialog
import com.podlistener.ui.podcast.applyBulkSettings
import com.podlistener.data.PodcastDefaults
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map

data class AllPodcastSettings(val feedIds: List<Long>, val initial: PodcastSettings)

class SettingsViewModel(
    private val appContext: Context,
    private val settings: AppSettings,
    private val playbackPrefs: PlaybackPrefs,
    private val opml: OpmlRepository,
    private val downloads: DownloadRepository,
    private val restorer: BackupImporter,
    private val database: AppDatabase,
    private val feedRepository: FeedRepository,
    val metronome: Metronome,
) : ViewModel() {
    val values = settings.values
    val podcastCount = database.feedDao().observeWithCounts().map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0)

    /** The podcast-settings dialog for every podcast (and new ones), while open. */
    private val _allPodcastSettings = MutableStateFlow<AllPodcastSettings?>(null)
    val allPodcastSettings: StateFlow<AllPodcastSettings?> = _allPodcastSettings.asStateFlow()

    fun openAllPodcastSettings() {
        viewModelScope.launch {
            val feeds = database.feedDao().getAll()
            val defaults = PodcastSettings.of(settings.current.podcastDefaults)
            _allPodcastSettings.value = AllPodcastSettings(feeds.map { it.id }, PodcastSettings.common(feeds, defaults))
        }
    }

    fun dismissAllPodcastSettings() {
        _allPodcastSettings.value = null
    }

    /** Applies what was changed to every podcast now subscribed and to those subscribed later. */
    /**
     * New podcasts start with exactly what the dialog showed (a setting that differs between
     * podcasts shows the current default, so leaving it alone keeps that default); existing
     * podcasts only get the settings that were changed.
     */
    fun saveAllPodcastSettings(changes: PodcastSettings) {
        if (_allPodcastSettings.value == null) return
        _allPodcastSettings.value = null
        settings.update {
            it.copy(
                podcastDefaults = PodcastDefaults(
                    speed = changes.speed,
                    skipIntroSeconds = changes.skipIntroSeconds,
                    skipEndingSeconds = changes.skipEndingSeconds,
                    autoDownload = changes.autoDownload,
                    keepUpdated = changes.keepUpdated,
                    notifyNewEpisodes = changes.notifyNewEpisodes,
                    autoAddToInbox = changes.autoAddToInbox,
                ),
            )
        }
        viewModelScope.launch {
            // Finish even if the screen goes away mid-save, and include podcasts subscribed
            // while the dialog was open.
            val n = withContext(NonCancellable) {
                val ids = database.feedDao().getAll().map { it.id }
                if (changes.changedFields.isNotEmpty()) feedRepository.applyBulkSettings(ids, changes)
                ids.size
            }
            _messages.send(
                when (n) {
                    0 -> "Saved settings for new podcasts"
                    1 -> "Saved settings for 1 podcast and new ones"
                    else -> "Saved settings for $n podcasts and new ones"
                },
            )
        }
    }
    val globalSpeed = playbackPrefs.speedFlow
    val importState = opml.importState
    val restoreState = restorer.state
    val usage = downloads.observeUsage()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DownloadRepository.Usage(0, 0))
    val queues = database.queueDao().observeQueues()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun locations(): List<EpisodeFiles.Location> = downloads.files.locations()

    fun setLocation(index: Int) = settings.update { it.copy(downloadLocation = index) }

    fun deleteAllDownloads() {
        viewModelScope.launch {
            val n = downloads.deleteAll()
            _messages.send(if (n == 1) "Deleted 1 download" else "Deleted $n downloads")
        }
    }

    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    fun update(change: (SettingsValues) -> SettingsValues) = settings.update(change)

    fun setQueueAddLocation(queueId: Long, location: QueueLocation) = viewModelScope.launch {
        database.queueDao().setAddLocation(queueId, location.name)
    }

    fun setGlobalSpeed(speed: Float) {
        playbackPrefs.speed = speed
    }

    fun setRefreshInterval(hours: Int) {
        settings.update { it.copy(refreshIntervalHours = hours, refreshDailyTimes = emptyList()) }
        RefreshWorker.schedule(appContext, settings.current, replace = true)
    }

    /** Refresh every day at these minutes of the day instead of every few hours; empty goes back to the interval. */
    fun setRefreshDailyTimes(minutesOfDay: List<Int>) {
        settings.update { it.copy(refreshDailyTimes = minutesOfDay) }
        RefreshWorker.schedule(appContext, settings.current, replace = true)
    }

    fun importOpml(uri: Uri) {
        val input = try {
            appContext.contentResolver.openInputStream(uri)
        } catch (e: IOException) {
            null
        } catch (e: SecurityException) {
            null
        }
        if (input == null) {
            viewModelScope.launch { _messages.send("Couldn't open that file") }
            return
        }
        viewModelScope.launch { opml.startImport(input) }
    }

    fun loadBackup(uri: Uri, source: BackupSource) {
        val input = try {
            appContext.contentResolver.openInputStream(uri)
        } catch (e: IOException) {
            null
        } catch (e: SecurityException) {
            null
        }
        if (input == null) {
            viewModelScope.launch { _messages.send("Couldn't open that file") }
            return
        }
        viewModelScope.launch { restorer.load(input, source) }
    }

    fun restore(wipe: Boolean) {
        restorer.restoreLoaded(wipe)
    }

    fun dismissRestore() = restorer.clear()

    fun importSelected(feeds: List<OpmlFeed>) {
        opml.importSelected(feeds)
    }

    fun exportOpml(uri: Uri) {
        viewModelScope.launch {
            val message = try {
                val count = withContext(Dispatchers.IO) {
                    appContext.contentResolver.openOutputStream(uri)?.use { opml.export(it) }
                } ?: -1
                if (count < 0) "Couldn't write that file" else "Exported $count podcasts"
            } catch (e: IOException) {
                "Export failed: ${e.message}"
            }
            _messages.send(message)
        }
    }

    fun dismissImportResult() = opml.clearImportState()
}

enum class SettingsCategory(val routeKey: String, val title: String) {
    PLAYBACK("playback", "Playback"),
    INTERFACE("interface", "Interface & gestures"),
    DOWNLOADS("downloads", "Downloads & updates"),
    BACKUP("backup", "Import, export & backup");

    companion object {
        fun fromKey(key: String?): SettingsCategory? = entries.firstOrNull { it.routeKey == key }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsRoute(
    viewModel: SettingsViewModel,
    snackbarHostState: SnackbarHostState,
    onOpenCategory: (SettingsCategory) -> Unit,
    onOpenMetronome: () -> Unit = {},
    appUpdater: AppUpdater? = null,
) {
    val values by viewModel.values.collectAsStateWithLifecycle()
    val podcastCount by viewModel.podcastCount.collectAsStateWithLifecycle()
    val allPodcastSettings by viewModel.allPodcastSettings.collectAsStateWithLifecycle()
    val metronome by viewModel.metronome.state.collectAsStateWithLifecycle()
    val globalSpeed by viewModel.globalSpeed.collectAsStateWithLifecycle()
    val usage by viewModel.usage.collectAsStateWithLifecycle()
    val importState by viewModel.importState.collectAsStateWithLifecycle()
    val restoreState by viewModel.restoreState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LaunchedEffect(viewModel) { viewModel.messages.collect { snackbarHostState.showSnackbar(it) } }

    val downloadsCount = if (usage.count == 1) "1 download" else "${usage.count} downloads"
    val downloadsSize = Formatter.formatShortFileSize(context, usage.bytes)
    val backupSubtitle = when (val r = restoreState) {
        is RestoreState.Reading -> "Reading backup…"
        is RestoreState.Running -> "Restoring ${r.done + 1} of ${r.total}…"
        is RestoreState.Ready -> "Backup ready to restore"
        else -> when (val i = importState) {
            is ImportState.Running -> "Importing OPML ${i.done + 1} of ${i.total}…"
            is ImportState.Choosing -> "OPML ready to import"
            else -> "Local & WebDAV backup, settings, database, OPML"
        }
    }

    allPodcastSettings?.let {
        PodcastSettingsDialog(
            title = "All podcasts",
            note = when (it.feedIds.size) {
                0 -> "Applies to podcasts you subscribe to from now on."
                1 -> "Applies to your podcast and to podcasts you subscribe to later."
                else -> "Applies to all ${it.feedIds.size} podcasts and to podcasts you subscribe to later."
            },
            initial = it.initial,
            onSave = viewModel::saveAllPodcastSettings,
            onDismiss = viewModel::dismissAllPodcastSettings,
            availableSpeeds = values.availableSpeeds,
        )
    }
    Scaffold(
        topBar = { TopAppBar(title = { Text("Settings") }) },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState()),
        ) {
            SettingsCategoryRow(
                icon = Icons.Filled.PlayCircleOutline,
                title = SettingsCategory.PLAYBACK.title,
                subtitle = "Queue, skip times, speed (${Format.speed(globalSpeed)}), sleep timer",
                tag = "settings_category_playback",
                onClick = { onOpenCategory(SettingsCategory.PLAYBACK) },
            )
            HorizontalDivider()
            SettingsCategoryRow(
                icon = Icons.Filled.Podcasts,
                title = "Podcast settings",
                subtitle = "Speed, skips, downloads and updates for " + when (podcastCount) {
                    0 -> "podcasts you subscribe to"
                    1 -> "your podcast and new ones"
                    else -> "all $podcastCount podcasts and new ones"
                },
                tag = "settings_all_podcasts",
                onClick = viewModel::openAllPodcastSettings,
            )
            HorizontalDivider()
            SettingsCategoryRow(
                icon = ImageVector.vectorResource(R.drawable.ic_notif_metronome),
                title = "Running metronome",
                subtitle = "${metronome.bpm} steps/min · " + if (metronome.running) "On" else "Off",
                tag = "settings_metronome",
                onClick = onOpenMetronome,
            )
            HorizontalDivider()
            SettingsCategoryRow(
                icon = Icons.Filled.TouchApp,
                title = SettingsCategory.INTERFACE.title,
                subtitle = "Notification & Now Bar controls, swipe actions",
                tag = "settings_category_interface",
                onClick = { onOpenCategory(SettingsCategory.INTERFACE) },
            )
            HorizontalDivider()
            SettingsCategoryRow(
                icon = Icons.Filled.Download,
                title = SettingsCategory.DOWNLOADS.title,
                subtitle = "$downloadsCount · $downloadsSize · ${if (values.refreshDailyTimes.isNotEmpty()) refreshDailyLabel(values.refreshDailyTimes) else refreshLabel(values.refreshIntervalHours)}",
                tag = "settings_category_downloads",
                onClick = { onOpenCategory(SettingsCategory.DOWNLOADS) },
            )
            HorizontalDivider()
            SettingsCategoryRow(
                icon = Icons.Filled.Backup,
                title = SettingsCategory.BACKUP.title,
                subtitle = backupSubtitle,
                tag = "settings_category_backup",
                onClick = { onOpenCategory(SettingsCategory.BACKUP) },
            )
            if (appUpdater != null) {
                HorizontalDivider()
                val updateState by appUpdater.state.collectAsStateWithLifecycle()
                SettingsCategoryRow(
                    icon = Icons.Filled.SystemUpdate,
                    title = "App updates",
                    subtitle = appUpdateSubtitle(updateState, appUpdater.currentVersion),
                    tag = "settings_app_updates",
                    onClick = appUpdater::check,
                )
            }
        }
    }
}

@Composable
private fun SettingsCategoryRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    tag: String,
    onClick: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 16.dp)
            .testTag(tag),
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(2.dp))
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(8.dp))
        Icon(
            Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsCategoryRoute(
    category: SettingsCategory,
    viewModel: SettingsViewModel,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    onOpenDownloads: () -> Unit = {},
) {
    val values by viewModel.values.collectAsStateWithLifecycle()
    val globalSpeed by viewModel.globalSpeed.collectAsStateWithLifecycle()
    val usage by viewModel.usage.collectAsStateWithLifecycle()
    val queues by viewModel.queues.collectAsStateWithLifecycle()
    var confirmDeleteAll by remember { mutableStateOf(false) }
    var showSpeedSelection by remember { mutableStateOf(false) }
    var editingSleepEnd by remember { mutableStateOf<Boolean?>(null) }
    val importState by viewModel.importState.collectAsStateWithLifecycle()
    val restoreState by viewModel.restoreState.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel) { viewModel.messages.collect { snackbarHostState.showSnackbar(it) } }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(viewModel::importOpml)
    }
    val antennaPodLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { viewModel.loadBackup(it, BackupSource.ANTENNAPOD) }
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/x-opml")) { uri ->
        uri?.let(viewModel::exportOpml)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(category.title) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState()),
        ) {
            when (category) {
                SettingsCategory.PLAYBACK -> {
                    Section("Queue & completion")
                    SwitchRow(
                        title = "Delete downloads after playing",
                        checked = values.deleteDownloadAfterPlayed,
                        tag = "setting_delete_downloads",
                    ) { on -> viewModel.update { it.copy(deleteDownloadAfterPlayed = on) } }
                    ChoiceRow(
                        title = "Mark as played near the end",
                        choices = AppSettings.NEAR_END_CHOICES,
                        selected = values.nearEndSeconds,
                        label = ::nearEndLabel,
                        tag = "setting_near_end",
                    ) { s -> viewModel.update { it.copy(nearEndSeconds = s) } }
                    // Each queue has its own place for newly added episodes.
                    queues.forEach { queue ->
                        ChoiceRow(
                            title = "Add to \"${queue.name}\"",
                            choices = QueueLocation.entries,
                            selected = QueueLocation.parse(queue.addLocation),
                            label = QueueLocation::label,
                            tag = "setting_add_to_queue_location_${queue.id}",
                        ) { loc -> viewModel.setQueueAddLocation(queue.id, loc) }
                    }
                    SwitchRow(
                        title = "Auto-download when added to queue",
                        checked = values.autoDownloadOnAddToQueue,
                        tag = "setting_auto_download_on_queue",
                    ) { on -> viewModel.update { it.copy(autoDownloadOnAddToQueue = on) } }

                    Section("Player controls")
                    SwitchRow(
                        title = "Volume normalization",
                        checked = values.volumeNormalization,
                        tag = "setting_volume_normalization",
                        subtitle = "Even out loudness: quiet shows and voices get louder, loud ones quieter",
                    ) { on -> viewModel.update { it.copy(volumeNormalization = on) } }
                    SwitchRow(
                        title = "Live captions (experimental)",
                        checked = values.liveCaptions,
                        tag = "setting_live_captions",
                        subtitle = "Swipe left on the full player for on-device captions of what's playing",
                    ) { on -> viewModel.update { it.copy(liveCaptions = on) } }
                    if (values.liveCaptions) {
                        ChoiceRow(
                            title = "Caption engine",
                            choices = LiveCaptions.ENGINES,
                            selected = values.captionEngine,
                            label = ::captionEngineLabel,
                            tag = "setting_caption_engine",
                        ) { engine -> viewModel.update { it.copy(captionEngine = engine) } }
                        ChoiceRow(
                            title = "Caption language",
                            choices = LiveCaptions.LANGUAGES,
                            selected = values.captionLanguage,
                            label = { captionLanguageLabel(it, values.captionEngine) },
                            tag = "setting_caption_language",
                        ) { language -> viewModel.update { it.copy(captionLanguage = language) } }
                    }
                    ChoiceRow(
                        title = "Rewind time",
                        choices = AppSettings.SKIP_CHOICES,
                        selected = values.rewindSeconds,
                        label = { "$it seconds" },
                        tag = "setting_rewind_seconds",
                    ) { s -> viewModel.update { it.copy(rewindSeconds = s) } }
                    ChoiceRow(
                        title = "Fast-forward time",
                        choices = AppSettings.SKIP_CHOICES,
                        selected = values.fastForwardSeconds,
                        label = { "$it seconds" },
                        tag = "setting_fast_forward_seconds",
                    ) { s -> viewModel.update { it.copy(fastForwardSeconds = s) } }
                    ChoiceRow(
                        title = "Global playback speed",
                        choices = (values.availableSpeeds + globalSpeed).distinct().sorted(),
                        selected = globalSpeed,
                        label = Format::speed,
                        tag = "setting_playback_speed",
                    ) { s -> viewModel.setGlobalSpeed(s) }
                    ClickRow(
                        title = "Playback speed presets",
                        subtitle = values.availableSpeeds.joinToString(", ", transform = Format::speed),
                        tag = "setting_playback_speed_selection",
                    ) { showSpeedSelection = true }

                    Section("Sleep timer")
                    ChoiceRow(
                        title = "Auto-start sleep timer",
                        choices = AutoSleepMode.entries,
                        selected = values.autoSleepMode,
                        label = AutoSleepMode::label,
                        tag = "setting_auto_sleep_mode",
                    ) { mode -> viewModel.update { it.copy(autoSleepMode = mode) } }
                    if (values.autoSleepMode == AutoSleepMode.TIME_PERIOD) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                                .testTag("setting_auto_sleep_period"),
                        ) {
                            OutlinedButton(
                                onClick = { editingSleepEnd = false },
                                modifier = Modifier.weight(1f).testTag("setting_auto_sleep_start"),
                            ) {
                                Text("Start %02d:%02d".format(values.autoSleepStartHour, values.autoSleepStartMinute))
                            }
                            OutlinedButton(
                                onClick = { editingSleepEnd = true },
                                modifier = Modifier.weight(1f).testTag("setting_auto_sleep_end"),
                            ) {
                                Text("End %02d:%02d".format(values.autoSleepEndHour, values.autoSleepEndMinute))
                            }
                        }
                    }
                }
                SettingsCategory.INTERFACE -> {
                    Section("Appearance")
                    ChoiceRow(
                        title = "Theme",
                        choices = ThemeMode.entries,
                        selected = values.themeMode,
                        label = ThemeMode::label,
                        tag = "setting_theme",
                    ) { mode -> viewModel.update { it.copy(themeMode = mode) } }

                    Section("Notification & Now Bar controls")
                    Text(
                        "Play/pause is always shown. Selected buttons appear in the live notification, lock screen, and Samsung Now Bar.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    )
                    PlayerControlButton.entries.forEach { button ->
                        val checked = button in values.notificationControlButtons
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .toggleable(
                                    value = checked,
                                    role = Role.Checkbox,
                                    onValueChange = { on ->
                                        viewModel.update { current ->
                                            val next = if (on) current.notificationControlButtons + button else current.notificationControlButtons - button
                                            current.copy(notificationControlButtons = next)
                                        }
                                    },
                                )
                                .padding(horizontal = 16.dp, vertical = 8.dp)
                                .testTag("setting_notification_control_${button.name}"),
                        ) {
                            Checkbox(checked = checked, onCheckedChange = null)
                            Spacer(Modifier.width(12.dp))
                            Text(button.label, style = MaterialTheme.typography.bodyLarge)
                        }
                    }

                    Section("Swipe actions")
                    SwipeScreen.entries.forEach { screen ->
                        SwipeRow(screen, values.swipe(screen), queues) { config ->
                            viewModel.update { it.copy(swipes = it.swipes + (screen to config)) }
                        }
                    }
                }
                SettingsCategory.DOWNLOADS -> {
                    Section("Updates & network")
                    RefreshIntervalRow(
                        hours = values.refreshIntervalHours,
                        dailyTimes = values.refreshDailyTimes,
                        onChange = viewModel::setRefreshInterval,
                        onDailyTimes = viewModel::setRefreshDailyTimes,
                    )
                    SwitchRow(
                        title = "Download over mobile data",
                        subtitle = "Off: downloads wait for Wi-Fi",
                        checked = values.downloadOnMobileData,
                        tag = "setting_mobile_data",
                    ) { on -> viewModel.update { it.copy(downloadOnMobileData = on) } }

                    Section("Downloads & storage")
                    ClickRow(
                        title = "Downloads",
                        subtitle = if (usage.count == 1) "1 downloaded episode" else "${usage.count} downloaded episodes",
                        tag = "open_downloads",
                        onClick = onOpenDownloads,
                    )
                    Text(
                        "Downloads use ${Formatter.formatShortFileSize(LocalContext.current, usage.bytes)}" +
                            " (${if (usage.count == 1) "1 episode" else "${usage.count} episodes"})",
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp).testTag("storage_usage"),
                    )
                    LocationRow(viewModel.locations(), values.downloadLocation, viewModel::setLocation)
                    if (usage.count > 0) {
                        ClickRow(
                            title = "Delete all downloads",
                            subtitle = "Episodes stay in your subscriptions and can be streamed",
                            tag = "delete_all_downloads",
                        ) { confirmDeleteAll = true }
                    }
                }
                SettingsCategory.BACKUP -> {
                    val backupVm: BackupViewModel = viewModel()
                    val autoBackupVm: AutoBackupViewModel = viewModel()
                    Spacer(Modifier.height(12.dp))
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                    ) {
                        Column(Modifier.padding(14.dp)) {
                            BackupSection(vm = backupVm, autoVm = autoBackupVm)
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
                    ) {
                        Column(Modifier.padding(14.dp)) {
                            AutoBackupSection(vm = autoBackupVm)
                        }
                    }

                    Section("Import & export")
                    ClickRow(
                        title = "Import OPML",
                        subtitle = "Subscribe to a list exported from another podcast app",
                        tag = "import_opml",
                    ) { importLauncher.launch(arrayOf("text/xml", "application/xml", "text/x-opml", "application/octet-stream", "*/*")) }
                    ImportStatus(importState, onDismiss = viewModel::dismissImportResult)
                    (importState as? ImportState.Choosing)?.let { choosing ->
                        OpmlImportDialog(choosing, onImport = viewModel::importSelected, onDismiss = viewModel::dismissImportResult)
                    }
                    ClickRow(
                        title = "Export OPML",
                        subtitle = "Save your subscriptions and tags to a file",
                        tag = "export_opml",
                    ) { exportLauncher.launch("podlistener-subscriptions.opml") }
                    ClickRow(
                        title = "Restore from AntennaPod",
                        subtitle = "Subscriptions, tags, podcast settings, played episodes and the queue from an AntennaPod database export",
                        tag = "import_antennapod",
                    ) { antennaPodLauncher.launch(DB_MIME_TYPES) }
                    RestoreStatus(restoreState, onDismiss = viewModel::dismissRestore)
                    (restoreState as? RestoreState.Ready)?.let { ready ->
                        RestoreConfirmDialog(ready, onRestore = viewModel::restore, onDismiss = viewModel::dismissRestore)
                    }
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }
    if (confirmDeleteAll) {
        AlertDialog(
            onDismissRequest = { confirmDeleteAll = false },
            title = { Text("Delete all downloads?") },
            text = { Text("${usage.count} downloaded episodes will be removed from this device.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDeleteAll = false
                    viewModel.deleteAllDownloads()
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDeleteAll = false }) { Text("Cancel") } },
        )
    }
    if (showSpeedSelection) {
        SpeedSelectionDialog(
            selected = values.availableSpeeds,
            onSave = { speeds ->
                showSpeedSelection = false
                viewModel.update { it.copy(availableSpeeds = speeds) }
            },
            onDismiss = { showSpeedSelection = false },
        )
    }
    editingSleepEnd?.let { isEnd ->
        AutoSleepTimeDialog(
            title = if (isEnd) "Auto-sleep end time" else "Auto-sleep start time",
            initialHour = if (isEnd) values.autoSleepEndHour else values.autoSleepStartHour,
            initialMinute = if (isEnd) values.autoSleepEndMinute else values.autoSleepStartMinute,
            onSave = { hour, minute ->
                editingSleepEnd = null
                viewModel.update {
                    if (isEnd) it.copy(autoSleepEndHour = hour, autoSleepEndMinute = minute)
                    else it.copy(autoSleepStartHour = hour, autoSleepStartMinute = minute)
                }
            },
            onDismiss = { editingSleepEnd = null },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpeedSelectionDialog(
    selected: List<Float>,
    onSave: (List<Float>) -> Unit,
    onDismiss: () -> Unit,
) {
    var chosen by remember(selected) { mutableStateOf(selected.toSet()) }
    var options by remember(selected) { mutableStateOf((AppSettings.ALL_SPEED_CHOICES + selected).distinct().sorted()) }
    var customText by remember(selected) { mutableStateOf("") }
    val parsedCustom = AppSettings.parseCustomSpeed(customText)
    fun addCustomSpeed() {
        val value = AppSettings.parseCustomSpeed(customText) ?: return
        options = (options + value).distinct().sorted()
        chosen = chosen + value
        customText = ""
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Playback speed presets") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    options.forEach { speed ->
                        val isChecked = speed in chosen
                        FilterChip(
                            selected = isChecked,
                            onClick = {
                                if (isChecked) {
                                    if (chosen.size > 1) chosen = chosen - speed
                                } else {
                                    chosen = chosen + speed
                                }
                            },
                            label = { Text(Format.speed(speed)) },
                            modifier = Modifier.testTag("speed_option_$speed"),
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = customText,
                        onValueChange = { customText = AppSettings.sanitizeSpeedInput(it) },
                        label = { Text("Add speed") },
                        placeholder = { Text("e.g. 1.3") },
                        supportingText = { Text("0.5 – 5.0 (1 decimal place)") },
                        isError = customText.isNotEmpty() && customText != "." && !customText.endsWith(".") && parsedCustom == null,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { addCustomSpeed() }),
                        modifier = Modifier.weight(1f).testTag("custom_speed_field"),
                    )
                    Spacer(Modifier.width(8.dp))
                    TextButton(
                        onClick = { addCustomSpeed() },
                        enabled = parsedCustom != null,
                        modifier = Modifier.testTag("add_custom_speed"),
                    ) {
                        Text("Add")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(chosen.sorted()) }, enabled = chosen.isNotEmpty()) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun AutoSleepTimeDialog(
    title: String,
    initialHour: Int,
    initialMinute: Int,
    onSave: (Int, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var hourText by remember(initialHour) { mutableStateOf(initialHour.toString()) }
    var minuteText by remember(initialMinute) { mutableStateOf("%02d".format(initialMinute)) }
    val hour = hourText.toIntOrNull()?.takeIf { it in 0..23 }
    val minute = minuteText.toIntOrNull()?.takeIf { it in 0..59 }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = hourText,
                    onValueChange = { v -> hourText = v.filter(Char::isDigit).take(2) },
                    label = { Text("Hour (0-23)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f).testTag("auto_sleep_hour_field"),
                )
                OutlinedTextField(
                    value = minuteText,
                    onValueChange = { v -> minuteText = v.filter(Char::isDigit).take(2) },
                    label = { Text("Minute (0-59)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f).testTag("auto_sleep_minute_field"),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { if (hour != null && minute != null) onSave(hour, minute) },
                enabled = hour != null && minute != null,
                modifier = Modifier.testTag("auto_sleep_time_save"),
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun LocationRow(locations: List<EpisodeFiles.Location>, selected: Int, onSelect: (Int) -> Unit) {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    val current = locations.getOrNull(selected) ?: locations.firstOrNull() ?: return
    Box {
        Column(
            Modifier
                .fillMaxWidth()
                .clickable(enabled = locations.size > 1) { open = true }
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .testTag("setting_download_location"),
        ) {
            Text("Download location", style = MaterialTheme.typography.bodyLarge)
            Text(
                "${current.label} · ${Formatter.formatShortFileSize(context, current.freeBytes)} free" +
                    if (locations.size == 1) " (no SD card)" else "",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            locations.forEach { loc ->
                DropdownMenuItem(
                    text = { Text("${loc.label} (${Formatter.formatShortFileSize(context, loc.freeBytes)} free)") },
                    onClick = {
                        open = false
                        onSelect(loc.index)
                    },
                )
            }
        }
    }
}

@Composable
private fun Section(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp),
    )
}

@Composable
private fun SwitchRow(title: String, checked: Boolean, tag: String, subtitle: String? = null, onChange: (Boolean) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag(tag),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun ClickRow(title: String, subtitle: String, tag: String, onClick: () -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag(tag),
    ) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

fun refreshLabel(hours: Int) = when (hours) {
    0 -> "Off"
    1 -> "Every hour"
    24 -> "Once a day"
    else -> "Every $hours hours"
}

fun clockLabel(minuteOfDay: Int) = "%d:%02d".format(minuteOfDay / 60, minuteOfDay % 60)

fun refreshDailyLabel(minutesOfDay: List<Int>) = "Every day at " + minutesOfDay.joinToString(", ") { clockLabel(it) }

@Composable
private fun RefreshIntervalRow(
    hours: Int,
    dailyTimes: List<Int>,
    onChange: (Int) -> Unit,
    onDailyTimes: (List<Int>) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    var editTimes by remember { mutableStateOf(false) }
    Box {
        Column(
            Modifier
                .fillMaxWidth()
                .clickable { open = true }
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .testTag("setting_refresh_interval"),
        ) {
            Text("Check for new episodes", style = MaterialTheme.typography.bodyLarge)
            Text(
                if (dailyTimes.isNotEmpty()) refreshDailyLabel(dailyTimes) else refreshLabel(hours),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            AppSettings.REFRESH_CHOICES.forEach { h ->
                DropdownMenuItem(
                    text = { Text(refreshLabel(h)) },
                    onClick = {
                        open = false
                        onChange(h)
                    },
                    modifier = Modifier.testTag("setting_refresh_interval_$h"),
                )
            }
            DropdownMenuItem(
                text = { Text("Every day at set times…") },
                onClick = {
                    open = false
                    editTimes = true
                },
                modifier = Modifier.testTag("setting_refresh_daily"),
            )
        }
    }
    if (editTimes) {
        RefreshTimesDialog(
            initial = dailyTimes,
            onSave = { times ->
                editTimes = false
                if (times.isEmpty()) onChange(hours) else onDailyTimes(times)
            },
            onDismiss = { editTimes = false },
        )
    }
}

/** Lists the day's refresh times; each can be removed, and more added with the time picker. */
@Composable
private fun RefreshTimesDialog(initial: List<Int>, onSave: (List<Int>) -> Unit, onDismiss: () -> Unit) {
    var times by remember { mutableStateOf(initial) }
    var adding by remember { mutableStateOf(initial.isEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Check for new episodes at") },
        text = {
            Column {
                if (times.isEmpty()) {
                    Text(
                        "No times yet",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                times.forEach { minute ->
                    Row(
                        Modifier.fillMaxWidth().testTag("refresh_time_$minute"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(clockLabel(minute), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                        IconButton(
                            onClick = { times = times - minute },
                            modifier = Modifier.testTag("refresh_time_remove_$minute"),
                        ) { Icon(Icons.Filled.Close, contentDescription = "Remove ${clockLabel(minute)}") }
                    }
                }
                TextButton(onClick = { adding = true }, modifier = Modifier.testTag("refresh_time_add")) {
                    Icon(Icons.Filled.Add, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Add time")
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(times) }, modifier = Modifier.testTag("refresh_times_save")) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
    if (adding) {
        val suggested = times.lastOrNull()?.let { (it + 12 * 60) % (24 * 60) } ?: (7 * 60)
        AutoSleepTimeDialog(
            title = "Add a time",
            initialHour = suggested / 60,
            initialMinute = suggested % 60,
            onSave = { h, m ->
                adding = false
                times = AppSettings.cleanDailyTimes(times + (h * 60 + m))
            },
            onDismiss = { adding = false },
        )
    }
}

@Composable
private fun ImportStatus(state: ImportState?, onDismiss: () -> Unit) {
    when (state) {
        null, is ImportState.Choosing -> Unit
        is ImportState.Running -> Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("import_status")) {
            Text("Importing ${state.done + 1} of ${state.total}…", style = MaterialTheme.typography.bodySmall)
            LinearProgressIndicator(
                progress = { if (state.total > 0) state.done.toFloat() / state.total else 0f },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        is ImportState.Finished -> StatusText(
            buildString {
                append("Imported ${state.added}")
                if (state.alreadySubscribed > 0) append(", ${state.alreadySubscribed} already subscribed")
                if (state.failed.isNotEmpty()) append(", couldn't load ${state.failed.joinToString()}")
            },
            onDismiss,
        )
        is ImportState.Error -> StatusText(state.message, onDismiss)
    }
    if (state != null && state !is ImportState.Choosing) HorizontalDivider()
}

private val DB_MIME_TYPES = arrayOf("application/octet-stream", "application/x-sqlite3", "application/vnd.sqlite3", "*/*")

@Composable
private fun RestoreStatus(state: RestoreState?, onDismiss: () -> Unit) {
    when (state) {
        null, is RestoreState.Ready -> Unit
        RestoreState.Reading -> Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("restore_status")) {
            Text("Reading the backup…", style = MaterialTheme.typography.bodySmall)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        is RestoreState.Running -> Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("restore_status")) {
            Text("Restoring ${state.done + 1} of ${state.total}: ${state.current}", style = MaterialTheme.typography.bodySmall)
            LinearProgressIndicator(
                progress = { if (state.total > 0) state.done.toFloat() / state.total else 0f },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        is RestoreState.Finished -> StatusText(
            buildString {
                append("Restored ${state.added} podcasts")
                if (state.alreadySubscribed > 0) append(" (+${state.alreadySubscribed} already here)")
                append(", ${state.episodesRestored} episodes, ${state.queued} queued")
                if (state.episodesNotFound > 0) append(". ${state.episodesNotFound} played episodes are no longer in their feeds")
                if (state.failed.isNotEmpty()) append(". Couldn't load ${state.failed.joinToString()}")
            },
            onDismiss,
            tag = "restore_status",
        )
        is RestoreState.Error -> StatusText(state.message, onDismiss, tag = "restore_status")
    }
    if (state != null && state !is RestoreState.Ready) HorizontalDivider()
}

@Composable
private fun RestoreConfirmDialog(ready: RestoreState.Ready, onRestore: (wipe: Boolean) -> Unit, onDismiss: () -> Unit) {
    var wipe by remember(ready) { mutableStateOf(false) }
    val antennaPod = ready.source == BackupSource.ANTENNAPOD
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (antennaPod) "Restore from AntennaPod?" else "Restore backup?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    buildString {
                        append("${ready.podcasts} podcasts with their tags and settings, ")
                        append("${ready.played} played and ${ready.inProgress} started episodes, ")
                        append("and ${ready.queued} queued episodes")
                        append(if (antennaPod) " (added to Up next)." else ".")
                        if (ready.skipped > 0) append(" ${ready.skipped} archived or local podcasts are skipped.")
                        if (antennaPod) append(" Each feed is downloaded again, so this needs a connection and can take a while.")
                    },
                    modifier = Modifier.testTag("restore_summary"),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp)
                        .toggleable(value = wipe, role = Role.Checkbox, onValueChange = { wipe = it })
                        .testTag("restore_wipe"),
                ) {
                    Checkbox(checked = wipe, onCheckedChange = null)
                    Spacer(Modifier.width(8.dp))
                    Text("Delete the current library first")
                }
                Text(
                    if (wipe) {
                        "Your podcasts, episodes, downloads, queues, tags and history here are deleted, then the backup is restored. App settings stay."
                    } else {
                        "The backup is merged into your library: podcasts you have keep their episodes, and nothing you've played here is undone."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (wipe) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onRestore(wipe) }, modifier = Modifier.testTag("restore_confirm")) {
                Text(if (wipe) "Replace and restore" else "Restore")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun StatusText(text: String, onDismiss: () -> Unit, tag: String = "import_status") {
    Text(
        "$text  (tap to dismiss)",
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onDismiss)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag(tag),
    )
}

fun nearEndLabel(seconds: Int) = when {
    seconds == 0 -> "Only when the episode ends"
    seconds < 60 -> "Last $seconds seconds"
    seconds == 60 -> "Last minute"
    else -> "Last ${seconds / 60} minutes"
}

private fun captionEngineLabel(engine: String): String = when (engine) {
    LiveCaptions.ENGINE_MLKIT_BASIC -> "ML Kit basic"
    LiveCaptions.ENGINE_MLKIT_ADVANCED -> "ML Kit advanced (Gemini Nano)"
    else -> "Android speech recognizer"
}

private fun captionLanguageLabel(language: String, engine: String): String = when {
    language == LiveCaptions.LANGUAGE_ENGLISH -> "English"
    language == LiveCaptions.LANGUAGE_CHINESE -> "Chinese (Mandarin)"
    language == LiveCaptions.LANGUAGE_CANTONESE -> "Cantonese (online via Google)"
    // ML Kit can't switch languages mid-stream.
    engine != LiveCaptions.ENGINE_ANDROID -> "Auto (the phone's language)"
    else -> "Auto (English, Mandarin or Cantonese online)"
}

@Composable
private fun <T> ChoiceRow(
    title: String,
    choices: List<T>,
    selected: T,
    label: (T) -> String,
    tag: String,
    subtitle: String = label(selected),
    onChange: (T) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        Column(
            Modifier
                .fillMaxWidth()
                .clickable { open = true }
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .testTag(tag),
        ) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            choices.forEach { choice ->
                DropdownMenuItem(
                    text = { Text(label(choice)) },
                    onClick = {
                        open = false
                        onChange(choice)
                    },
                    modifier = Modifier.testTag("${tag}_$choice"),
                )
            }
        }
    }
}

/** One screen's two swipe directions. */
@Composable
private fun SwipeRow(
    screen: SwipeScreen,
    config: SwipeConfig,
    queues: List<QueueEntity>,
    onChange: (SwipeConfig) -> Unit,
) {
    SwipeDirectionRow(
        title = "${screen.label}: swipe right",
        choices = screen.allowed,
        selected = config.right,
        queueId = config.rightQueueId,
        queues = queues,
        tag = "setting_swipe_${screen.key}_right",
        onActionChange = { onChange(config.copy(right = it)) },
        onQueueChange = { onChange(config.copy(rightQueueId = it)) },
    )
    SwipeDirectionRow(
        title = "${screen.label}: swipe left",
        choices = screen.allowed,
        selected = config.left,
        queueId = config.leftQueueId,
        queues = queues,
        tag = "setting_swipe_${screen.key}_left",
        onActionChange = { onChange(config.copy(left = it)) },
        onQueueChange = { onChange(config.copy(leftQueueId = it)) },
    )
}

@Composable
private fun SwipeDirectionRow(
    title: String,
    choices: List<SwipeAction>,
    selected: SwipeAction,
    queueId: Long,
    queues: List<QueueEntity>,
    tag: String,
    onActionChange: (SwipeAction) -> Unit,
    onQueueChange: (Long) -> Unit,
) {
    val availableQueues = queues.ifEmpty {
        listOf(QueueEntity(id = AppDatabase.DEFAULT_QUEUE_ID, name = AppDatabase.DEFAULT_QUEUE_NAME))
    }
    val queueName = queueNameFor(availableQueues, queueId)
    var queueMenuOpen by remember { mutableStateOf(false) }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Box(Modifier.weight(1f)) {
            ChoiceRow(
                title = title,
                choices = choices,
                selected = selected,
                label = SwipeAction::label,
                subtitle = if (selected == SwipeAction.ADD_TO_QUEUE) "Add to $queueName" else selected.label,
                tag = tag,
                onChange = onActionChange,
            )
        }
        if (selected == SwipeAction.ADD_TO_QUEUE) {
            Box {
                Column(
                    horizontalAlignment = Alignment.End,
                    modifier = Modifier
                        .clickable { queueMenuOpen = true }
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .testTag("${tag}_queue"),
                ) {
                    Text("Queue", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(queueName, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                }
                DropdownMenu(expanded = queueMenuOpen, onDismissRequest = { queueMenuOpen = false }) {
                    availableQueues.forEach { q ->
                        DropdownMenuItem(
                            text = { Text(q.name) },
                            onClick = {
                                queueMenuOpen = false
                                onQueueChange(q.id)
                            },
                            modifier = Modifier.testTag("${tag}_queue_${q.id}"),
                        )
                    }
                }
            }
        }
    }
}
