package com.podlistener.wear.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButton
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import com.podlistener.wear.download.WatchSettings
import com.podlistener.wear.download.WatchSettingsValues

class SettingsActions(
    val update: ((WatchSettingsValues) -> WatchSettingsValues) -> Unit = {},
    val deleteAllDownloads: () -> Unit = {},
    /** Null when notifications are allowed (or can't be asked for). */
    val askNotifications: (() -> Unit)? = null,
)

/** The watch's own settings: auto-download, storage, notifications. */
@Composable
fun SettingsScreen(state: WatchUiState, actions: SettingsActions) {
    val s = state.settings
    val listState = rememberTransformingLazyColumnState()
    ScreenScaffold(scrollState = listState) { contentPadding ->
        TransformingLazyColumn(state = listState, contentPadding = contentPadding, modifier = Modifier.testTag("settings")) {
            item { ListHeader { Text("Settings") } }
            item {
                SwitchButton(
                    checked = s.autoDownload,
                    onCheckedChange = { on -> actions.update { it.copy(autoDownload = on) } },
                    label = { Text("Auto-download") },
                    secondaryLabel = { Text("Top ${s.autoDownloadCount} of the queue, while charging on Wi-Fi") },
                    modifier = Modifier.fillMaxWidth().testTag("settings_auto"),
                )
            }
            if (s.autoDownload) {
                item {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        IconButton(
                            onClick = { actions.update { it.copy(autoDownloadCount = it.autoDownloadCount - 1) } },
                            enabled = s.autoDownloadCount > 1,
                            modifier = Modifier.testTag("settings_count_down"),
                        ) { Icon(Icons.Filled.Remove, contentDescription = "Fewer") }
                        Text(
                            "${s.autoDownloadCount} episodes",
                            textAlign = TextAlign.Center,
                            modifier = Modifier.testTag("settings_count"),
                        )
                        IconButton(
                            onClick = { actions.update { it.copy(autoDownloadCount = it.autoDownloadCount + 1) } },
                            enabled = s.autoDownloadCount < 10,
                            modifier = Modifier.testTag("settings_count_up"),
                        ) { Icon(Icons.Filled.Add, contentDescription = "More") }
                    }
                }
            }
            item {
                val caps = WatchSettings.CAP_CHOICES_MB
                FilledTonalButton(
                    onClick = {
                        val next = caps[(caps.indexOf(s.storageCapMb) + 1).mod(caps.size)]
                        actions.update { it.copy(storageCapMb = next) }
                    },
                    label = { Text("Storage limit: ${formatSize(s.storageCapMb * 1024L * 1024L)}") },
                    secondaryLabel = { Text("${formatSize(state.downloadedBytes)} used") },
                    modifier = Modifier.fillMaxWidth().testTag("settings_cap"),
                )
            }
            item {
                Button(
                    onClick = actions.deleteAllDownloads,
                    enabled = state.downloads.isNotEmpty(),
                    label = { Text("Delete all downloads") },
                    colors = ButtonDefaults.filledTonalButtonColors(),
                    modifier = Modifier.fillMaxWidth().testTag("settings_delete_all"),
                )
            }
            actions.askNotifications?.let { ask ->
                item {
                    FilledTonalButton(
                        onClick = ask,
                        label = { Text("Allow notifications") },
                        secondaryLabel = { Text("Needed to show playback in the Now Bar") },
                        modifier = Modifier.fillMaxWidth().testTag("settings_notifications"),
                    )
                }
            }
            item {
                Text(
                    "Downloads are deleted when the episode leaves the queue.",
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

/** "1.2 GB", "340 MB". */
fun formatSize(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> "%.1f GB".format(bytes / (1024.0 * 1024 * 1024))
    else -> "${bytes / (1024 * 1024)} MB"
}
