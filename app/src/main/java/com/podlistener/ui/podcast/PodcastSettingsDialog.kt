package com.podlistener.ui.podcast

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.podlistener.data.db.FeedEntity
import com.podlistener.playback.PlaybackPrefs
import com.podlistener.ui.common.Format

data class PodcastSettings(
    val speed: Float?,
    val skipIntroSeconds: Int,
    val skipEndingSeconds: Int,
    val autoDownload: Boolean,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PodcastSettingsDialog(feed: FeedEntity, onSave: (PodcastSettings) -> Unit, onDismiss: () -> Unit) {
    var speed by remember(feed.id) { mutableStateOf(feed.playbackSpeed) }
    var intro by remember(feed.id) { mutableStateOf(feed.skipIntroSeconds.takeIf { it > 0 }?.toString().orEmpty()) }
    var ending by remember(feed.id) { mutableStateOf(feed.skipEndingSeconds.takeIf { it > 0 }?.toString().orEmpty()) }
    var autoDownload by remember(feed.id) { mutableStateOf(feed.autoDownload) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Podcast settings") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("Playback speed", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = speed == null,
                        onClick = { speed = null },
                        label = { Text("Default") },
                        modifier = Modifier.testTag("feed_speed_default"),
                    )
                    PlaybackPrefs.SPEEDS.forEach { s ->
                        FilterChip(
                            selected = speed == s,
                            onClick = { speed = s },
                            label = { Text(Format.speed(s)) },
                            modifier = Modifier.testTag("feed_speed_$s"),
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row {
                    SecondsField("Skip intro (s)", intro, "skip_intro_field", Modifier.weight(1f)) { intro = it }
                    Spacer(Modifier.width(12.dp))
                    SecondsField("Skip ending (s)", ending, "skip_ending_field", Modifier.weight(1f)) { ending = it }
                }
                Spacer(Modifier.height(12.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .toggleable(value = autoDownload, role = Role.Switch, onValueChange = { autoDownload = it })
                        .testTag("feed_auto_download"),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Auto-download new episodes")
                        Text(
                            "Downloads follow the mobile-data setting",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = autoDownload, onCheckedChange = null)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(
                    PodcastSettings(
                        speed = speed,
                        skipIntroSeconds = intro.toIntOrNull() ?: 0,
                        skipEndingSeconds = ending.toIntOrNull() ?: 0,
                        autoDownload = autoDownload,
                    ),
                )
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun SecondsField(label: String, value: String, tag: String, modifier: Modifier, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { v -> onChange(v.filter(Char::isDigit).take(4)) },
        label = { Text(label) },
        placeholder = { Text("0") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = modifier.testTag(tag),
    )
}
