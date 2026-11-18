package com.podlistener.ui.settings

import android.content.Context
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.TextButton
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.podlistener.data.opml.ImportState
import com.podlistener.data.opml.OpmlFeed
import com.podlistener.settings.SwipeAction
import com.podlistener.settings.SwipeConfig
import com.podlistener.settings.SwipeScreen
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
import kotlinx.coroutines.withContext
import java.io.IOException

class SettingsViewModel(
    private val appContext: Context,
    private val settings: AppSettings,
    private val opml: OpmlRepository,
    private val downloads: DownloadRepository,
) : ViewModel() {
    val values = settings.values
    val importState = opml.importState
    val usage = downloads.observeUsage()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DownloadRepository.Usage(0, 0))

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

    fun setRefreshInterval(hours: Int) {
        settings.update { it.copy(refreshIntervalHours = hours) }
        RefreshWorker.schedule(appContext, hours, replace = true)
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsRoute(
    viewModel: SettingsViewModel,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    onOpenDownloads: () -> Unit = {},
) {
    val values by viewModel.values.collectAsStateWithLifecycle()
    val usage by viewModel.usage.collectAsStateWithLifecycle()
    var confirmDeleteAll by remember { mutableStateOf(false) }
    val importState by viewModel.importState.collectAsStateWithLifecycle()
    LaunchedEffect(viewModel) { viewModel.messages.collect { snackbarHostState.showSnackbar(it) } }

    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(viewModel::importOpml)
    }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/x-opml")) { uri ->
        uri?.let(viewModel::exportOpml)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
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
            Section("Playback")
            SwitchRow(
                title = "Remove finished episodes from the queue",
                checked = values.removeFinishedFromQueue,
                tag = "setting_remove_finished",
            ) { on -> viewModel.update { it.copy(removeFinishedFromQueue = on) } }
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

            Section("Swipe actions")
            SwipeScreen.entries.forEach { screen ->
                SwipeRow(screen, values.swipe(screen)) { config ->
                    viewModel.update { it.copy(swipes = it.swipes + (screen to config)) }
                }
            }

            Section("Updates and downloads")
            RefreshIntervalRow(values.refreshIntervalHours, viewModel::setRefreshInterval)
            SwitchRow(
                title = "Download over mobile data",
                subtitle = "Off: downloads wait for Wi-Fi",
                checked = values.downloadOnMobileData,
                tag = "setting_mobile_data",
            ) { on -> viewModel.update { it.copy(downloadOnMobileData = on) } }

            Section("Downloads")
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

            Section("Subscriptions")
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

@Composable
private fun RefreshIntervalRow(hours: Int, onChange: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        Column(
            Modifier
                .fillMaxWidth()
                .clickable { open = true }
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .testTag("setting_refresh_interval"),
        ) {
            Text("Check for new episodes", style = MaterialTheme.typography.bodyLarge)
            Text(refreshLabel(hours), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            AppSettings.REFRESH_CHOICES.forEach { h ->
                DropdownMenuItem(
                    text = { Text(refreshLabel(h)) },
                    onClick = {
                        open = false
                        onChange(h)
                    },
                )
            }
        }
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

@Composable
private fun StatusText(text: String, onDismiss: () -> Unit) {
    Text(
        "$text  (tap to dismiss)",
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onDismiss)
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .testTag("import_status"),
    )
}

fun nearEndLabel(seconds: Int) = when {
    seconds == 0 -> "Only when the episode ends"
    seconds < 60 -> "Last $seconds seconds"
    seconds == 60 -> "Last minute"
    else -> "Last ${seconds / 60} minutes"
}

@Composable
private fun <T> ChoiceRow(
    title: String,
    choices: List<T>,
    selected: T,
    label: (T) -> String,
    tag: String,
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
            Text(label(selected), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
private fun SwipeRow(screen: SwipeScreen, config: SwipeConfig, onChange: (SwipeConfig) -> Unit) {
    ChoiceRow(
        title = "${screen.label}: swipe right",
        choices = screen.allowed,
        selected = config.right,
        label = SwipeAction::label,
        tag = "setting_swipe_${screen.key}_right",
    ) { onChange(config.copy(right = it)) }
    ChoiceRow(
        title = "${screen.label}: swipe left",
        choices = screen.allowed,
        selected = config.left,
        label = SwipeAction::label,
        tag = "setting_swipe_${screen.key}_left",
    ) { onChange(config.copy(left = it)) }
}
