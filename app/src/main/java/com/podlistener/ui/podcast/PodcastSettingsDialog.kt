package com.podlistener.ui.podcast

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
    val speed: Float? = null,
    val skipIntroSeconds: Int = 0,
    val skipEndingSeconds: Int = 0,
    val autoDownload: Boolean = false,
    val keepUpdated: Boolean = true,
    val notifyNewEpisodes: Boolean = true,
    /** Only edited for a single podcast; null = the feed's own title. */
    val customTitle: String? = null,
) {
    companion object {
        fun of(feed: FeedEntity) = PodcastSettings(
            feed.playbackSpeed, feed.skipIntroSeconds, feed.skipEndingSeconds, feed.autoDownload,
            feed.keepUpdated, feed.notifyNewEpisodes, feed.customTitle,
        )

        /** For editing several podcasts: each value they all share, otherwise the default. */
        fun common(feeds: List<FeedEntity>): PodcastSettings {
            val all = feeds.map(::of)
            val d = PodcastSettings()
            fun <T> shared(get: (PodcastSettings) -> T, default: T): T = all.map(get).distinct().singleOrNull() ?: default
            return PodcastSettings(
                speed = shared({ it.speed }, d.speed),
                skipIntroSeconds = shared({ it.skipIntroSeconds }, d.skipIntroSeconds),
                skipEndingSeconds = shared({ it.skipEndingSeconds }, d.skipEndingSeconds),
                autoDownload = shared({ it.autoDownload }, d.autoDownload),
                keepUpdated = shared({ it.keepUpdated }, d.keepUpdated),
                notifyNewEpisodes = shared({ it.notifyNewEpisodes }, d.notifyNewEpisodes),
            )
        }
    }
}

@Composable
fun PodcastSettingsDialog(feed: FeedEntity, onSave: (PodcastSettings) -> Unit, onDismiss: () -> Unit) =
    PodcastSettingsDialog("Podcast settings", null, PodcastSettings.of(feed), onSave, onDismiss, namePlaceholder = feed.title)

/**
 * [note] explains a multi-podcast edit (e.g. "Applies to the 4 podcasts tagged News"); there,
 * only the settings the user changes are applied. A non-null [namePlaceholder] (single podcast)
 * shows the rename field.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PodcastSettingsDialog(
    title: String,
    note: String?,
    initial: PodcastSettings,
    onSave: (PodcastSettings) -> Unit,
    onDismiss: () -> Unit,
    namePlaceholder: String? = null,
) {
    var name by remember(initial) { mutableStateOf(initial.customTitle.orEmpty()) }
    var keepUpdated by remember(initial) { mutableStateOf(initial.keepUpdated) }
    var notify by remember(initial) { mutableStateOf(initial.notifyNewEpisodes) }
    var speed by remember(initial) { mutableStateOf(initial.speed) }
    var intro by remember(initial) { mutableStateOf(initial.skipIntroSeconds.takeIf { it > 0 }?.toString().orEmpty()) }
    var ending by remember(initial) { mutableStateOf(initial.skipEndingSeconds.takeIf { it > 0 }?.toString().orEmpty()) }
    var autoDownload by remember(initial) { mutableStateOf(initial.autoDownload) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (note != null) {
                    Text(
                        "$note Only the settings you change are applied; the rest stay as each podcast has them.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("bulk_settings_note"),
                    )
                    Spacer(Modifier.height(12.dp))
                }
                if (namePlaceholder != null) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Name") },
                        placeholder = { Text(if (initial.customTitle != null) "Feed's own title" else namePlaceholder) },
                        supportingText = { Text("Leave empty to use the feed's title") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("feed_name_field"),
                    )
                    Spacer(Modifier.height(12.dp))
                }
                Text("Playback speed", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = speed == null,
                        onClick = { speed = null },
                        label = { Text("Default") },
                        modifier = Modifier.testTag("feed_speed_default"),
                    )
                    // A speed set elsewhere (e.g. restored from AntennaPod) that isn't one of the presets.
                    val extra = initial.speed?.takeIf { it !in PlaybackPrefs.SPEEDS }
                    (PlaybackPrefs.SPEEDS + listOfNotNull(extra)).sorted().forEach { s ->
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
                SwitchLine(
                    "Keep updated",
                    "Include in refreshes; off leaves the episode list as it is",
                    keepUpdated,
                    "feed_keep_updated",
                ) { keepUpdated = it }
                SwitchLine(
                    "New-episode notifications",
                    "Notify when the background refresh finds new episodes",
                    notify,
                    "feed_notify",
                ) { notify = it }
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
                        keepUpdated = keepUpdated,
                        notifyNewEpisodes = notify,
                        customTitle = name.trim().takeIf { it.isNotEmpty() },
                    ),
                )
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun SwitchLine(title: String, subtitle: String, checked: Boolean, tag: String, onChange: (Boolean) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .testTag(tag),
    ) {
        Column(Modifier.weight(1f)) {
            Text(title)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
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
