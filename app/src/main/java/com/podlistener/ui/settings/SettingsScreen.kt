package com.podlistener.ui.settings

import android.content.Context
import android.net.Uri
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
import androidx.compose.material3.DropdownMenu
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.podlistener.data.opml.ImportState
import com.podlistener.data.opml.OpmlRepository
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
) : ViewModel() {
    val values = settings.values
    val importState = opml.importState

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
        opml.startImport(input)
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
fun SettingsRoute(viewModel: SettingsViewModel, snackbarHostState: SnackbarHostState, onBack: () -> Unit) {
    val values by viewModel.values.collectAsStateWithLifecycle()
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

            Section("Updates and downloads")
            RefreshIntervalRow(values.refreshIntervalHours, viewModel::setRefreshInterval)
            SwitchRow(
                title = "Download over mobile data",
                subtitle = "Off: downloads wait for Wi-Fi",
                checked = values.downloadOnMobileData,
                tag = "setting_mobile_data",
            ) { on -> viewModel.update { it.copy(downloadOnMobileData = on) } }

            Section("Subscriptions")
            ClickRow(
                title = "Import OPML",
                subtitle = "Subscribe to a list exported from another podcast app",
                tag = "import_opml",
            ) { importLauncher.launch(arrayOf("text/xml", "application/xml", "text/x-opml", "application/octet-stream", "*/*")) }
            ImportStatus(importState, onDismiss = viewModel::dismissImportResult)
            ClickRow(
                title = "Export OPML",
                subtitle = "Save your subscriptions and tags to a file",
                tag = "export_opml",
            ) { exportLauncher.launch("podlistener-subscriptions.opml") }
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
        null -> Unit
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
    if (state != null) HorizontalDivider()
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
