package com.podlistener.ui.metronome

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.podlistener.metronome.Metronome
import kotlin.math.roundToInt

/**
 * The running metronome: pace in steps a minute, volume, start/stop. It runs on its own or over
 * a playing podcast; closing the dialog leaves it running.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MetronomeDialog(metronome: Metronome, onDismiss: () -> Unit) {
    val state by metronome.state.collectAsStateWithLifecycle()
    // The slider moves freely while dragged and sets the pace when let go.
    var dragging by remember { mutableFloatStateOf(Float.NaN) }
    val shownBpm = if (dragging.isNaN()) state.bpm else dragging.roundToInt()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Running metronome") },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StepButton("−5", "metronome_minus_5") { metronome.adjustBpm(-5) }
                    StepButton("−1", "metronome_minus_1") { metronome.adjustBpm(-1) }
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(76.dp)) {
                        Text(
                            "$shownBpm",
                            style = MaterialTheme.typography.displaySmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.testTag("metronome_bpm"),
                        )
                        Text("steps/min", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    StepButton("+1", "metronome_plus_1") { metronome.adjustBpm(1) }
                    StepButton("+5", "metronome_plus_5") { metronome.adjustBpm(5) }
                }
                Slider(
                    value = shownBpm.toFloat(),
                    onValueChange = { dragging = it },
                    onValueChangeFinished = {
                        if (!dragging.isNaN()) metronome.setBpm(dragging.roundToInt())
                        dragging = Float.NaN
                    },
                    valueRange = Metronome.MIN_BPM.toFloat()..Metronome.MAX_BPM.toFloat(),
                    modifier = Modifier.fillMaxWidth().testTag("metronome_slider"),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Metronome.PRESETS.forEach { bpm ->
                        FilterChip(
                            selected = state.bpm == bpm,
                            onClick = { metronome.setBpm(bpm) },
                            label = { Text("$bpm") },
                            modifier = Modifier.testTag("metronome_preset_$bpm"),
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.AutoMirrored.Filled.VolumeDown, contentDescription = null)
                    Slider(
                        value = state.volume,
                        // Change the sound live while dragging; save once on release.
                        onValueChange = { metronome.setVolume(it, persist = false) },
                        onValueChangeFinished = { metronome.setVolume(metronome.current.volume) },
                        valueRange = 0.05f..1f,
                        modifier = Modifier
                            .weight(1f)
                            .semantics { contentDescription = "Metronome volume" }
                            .testTag("metronome_volume"),
                    )
                }
                Text(
                    "Clicks over your podcast without pausing it, and keeps going with the screen off.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            if (state.running) {
                OutlinedButton(onClick = metronome::stop, modifier = Modifier.testTag("metronome_toggle")) { Text("Stop") }
            } else {
                Button(onClick = metronome::start, modifier = Modifier.testTag("metronome_toggle")) { Text("Start") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("metronome_close")) { Text("Close") } },
        modifier = Modifier.testTag("metronome_dialog"),
    )
}

@Composable
private fun StepButton(label: String, tag: String, onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp),
        modifier = Modifier.width(48.dp).testTag(tag),
    ) { Text(label) }
}
