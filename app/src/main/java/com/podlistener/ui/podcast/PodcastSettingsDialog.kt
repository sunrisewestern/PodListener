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

enum class PodcastSettingField {
    SPEED,
    SKIP_INTRO,
    SKIP_ENDING,
    AUTO_DOWNLOAD,
    KEEP_UPDATED,
    NOTIFY,
    CUSTOM_TITLE,
}

data class PodcastSettings(
    val speed: Float? = null,
    val skipIntroSeconds: Int = 0,
    val skipEndingSeconds: Int = 0,
    val autoDownload: Boolean = false,
    val keepUpdated: Boolean = true,
    val notifyNewEpisodes: Boolean = true,
    /** Only edited for a single podcast; null = the feed's own title. */
    val customTitle: String? = null,
    /** Fields whose values differ across feeds in a bulk edit. */
    val mixedFields: Set<PodcastSettingField> = emptySet(),
    /** Fields explicitly edited in the dialog; used by bulk save to overwrite per-podcast settings. */
    val changedFields: Set<PodcastSettingField> = PodcastSettingField.entries.toSet(),
) {
    companion object {
        fun of(feed: FeedEntity) = PodcastSettings(
            speed = feed.playbackSpeed,
            skipIntroSeconds = feed.skipIntroSeconds,
            skipEndingSeconds = feed.skipEndingSeconds,
            autoDownload = feed.autoDownload,
            keepUpdated = feed.keepUpdated,
            notifyNewEpisodes = feed.notifyNewEpisodes,
            customTitle = feed.customTitle,
        )

        /** For editing several podcasts: each value they all share, otherwise the default. */
        fun common(feeds: List<FeedEntity>): PodcastSettings {
            val all = feeds.map(::of)
            val d = PodcastSettings()
            val mixed = mutableSetOf<PodcastSettingField>()
            fun <T> shared(field: PodcastSettingField, get: (PodcastSettings) -> T, default: T): T {
                val distinct = all.map(get).distinct()
                return if (distinct.size <= 1) {
                    distinct.firstOrNull() ?: default
                } else {
                    mixed += field
                    default
                }
            }
            return PodcastSettings(
                speed = shared(PodcastSettingField.SPEED, { it.speed }, d.speed),
                skipIntroSeconds = shared(PodcastSettingField.SKIP_INTRO, { it.skipIntroSeconds }, d.skipIntroSeconds),
                skipEndingSeconds = shared(PodcastSettingField.SKIP_ENDING, { it.skipEndingSeconds }, d.skipEndingSeconds),
                autoDownload = shared(PodcastSettingField.AUTO_DOWNLOAD, { it.autoDownload }, d.autoDownload),
                keepUpdated = shared(PodcastSettingField.KEEP_UPDATED, { it.keepUpdated }, d.keepUpdated),
                notifyNewEpisodes = shared(PodcastSettingField.NOTIFY, { it.notifyNewEpisodes }, d.notifyNewEpisodes),
                mixedFields = mixed,
            )
        }
    }
}

@Composable
fun PodcastSettingsDialog(
    feed: FeedEntity,
    onSave: (PodcastSettings) -> Unit,
    onDismiss: () -> Unit,
    availableSpeeds: List<Float> = PlaybackPrefs.SPEEDS,
) = PodcastSettingsDialog(
    title = "Podcast settings",
    note = null,
    initial = PodcastSettings.of(feed),
    onSave = onSave,
    onDismiss = onDismiss,
    namePlaceholder = feed.title,
    availableSpeeds = availableSpeeds,
)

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
    availableSpeeds: List<Float> = PlaybackPrefs.SPEEDS,
) {
    var name by remember(initial) { mutableStateOf(initial.customTitle.orEmpty()) }
    var keepUpdated by remember(initial) { mutableStateOf(initial.keepUpdated) }
    var notify by remember(initial) { mutableStateOf(initial.notifyNewEpisodes) }
    var speed by remember(initial) { mutableStateOf(initial.speed) }
    var intro by remember(initial) { mutableStateOf(initial.skipIntroSeconds.takeIf { it > 0 }?.toString().orEmpty()) }
    var ending by remember(initial) { mutableStateOf(initial.skipEndingSeconds.takeIf { it > 0 }?.toString().orEmpty()) }
    var autoDownload by remember(initial) { mutableStateOf(initial.autoDownload) }
    var editedFields by remember(initial) { mutableStateOf(emptySet<PodcastSettingField>()) }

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
                        onValueChange = {
                            name = it
                            editedFields = editedFields + PodcastSettingField.CUSTOM_TITLE
                        },
                        label = { Text("Name") },
                        placeholder = { Text(if (initial.customTitle != null) "Feed's own title" else namePlaceholder) },
                        supportingText = { Text("Leave empty to use the feed's title") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("feed_name_field"),
                    )
                    Spacer(Modifier.height(12.dp))
                }
                Text("Playback speed", style = MaterialTheme.typography.labelLarge)
                val showSpeedSelected =
                    PodcastSettingField.SPEED !in initial.mixedFields || PodcastSettingField.SPEED in editedFields
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = showSpeedSelected && speed == null,
                        onClick = {
                            speed = null
                            editedFields = editedFields + PodcastSettingField.SPEED
                        },
                        label = { Text("Default") },
                        modifier = Modifier.testTag("feed_speed_default"),
                    )
                    // A speed set elsewhere (e.g. restored from AntennaPod) that isn't one of the presets.
                    val extra = initial.speed?.takeIf { it !in availableSpeeds }
                    (availableSpeeds + listOfNotNull(extra)).distinct().sorted().forEach { s ->
                        FilterChip(
                            selected = showSpeedSelected && speed == s,
                            onClick = {
                                speed = s
                                editedFields = editedFields + PodcastSettingField.SPEED
                            },
                            label = { Text(Format.speed(s)) },
                            modifier = Modifier.testTag("feed_speed_$s"),
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row {
                    SecondsField("Skip intro (s)", intro, "skip_intro_field", Modifier.weight(1f)) {
                        intro = it
                        editedFields = editedFields + PodcastSettingField.SKIP_INTRO
                    }
                    Spacer(Modifier.width(12.dp))
                    SecondsField("Skip ending (s)", ending, "skip_ending_field", Modifier.weight(1f)) {
                        ending = it
                        editedFields = editedFields + PodcastSettingField.SKIP_ENDING
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .toggleable(
                            value = autoDownload,
                            role = Role.Switch,
                            onValueChange = {
                                autoDownload = it
                                editedFields = editedFields + PodcastSettingField.AUTO_DOWNLOAD
                            },
                        )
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
                ) {
                    keepUpdated = it
                    editedFields = editedFields + PodcastSettingField.KEEP_UPDATED
                }
                SwitchLine(
                    "New-episode notifications",
                    "Notify when the background refresh finds new episodes",
                    notify,
                    "feed_notify",
                ) {
                    notify = it
                    editedFields = editedFields + PodcastSettingField.NOTIFY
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
                        keepUpdated = keepUpdated,
                        notifyNewEpisodes = notify,
                        customTitle = name.trim().takeIf { it.isNotEmpty() },
                        changedFields = if (note == null) PodcastSettingField.entries.toSet() else editedFields,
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
