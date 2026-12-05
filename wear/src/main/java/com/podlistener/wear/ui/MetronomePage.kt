package com.podlistener.wear.ui

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Vibration
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.requestFocusOnHierarchyActive
import androidx.wear.compose.material3.FilledIconButton
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.podlistener.metronome.Metronome

/**
 * The running metronome on the watch, with or without the phone: pace (crown or −/+), start/stop,
 * and whether it clicks, buzzes, or both.
 */
@Composable
fun MetronomePage(metronome: Metronome) {
    val state by metronome.state.collectAsStateWithLifecycle()
    val onRotary = rememberRotaryVolumeHandler { steps -> metronome.adjustBpm(steps) }
    ScreenScaffold {
        Box(
            Modifier
                .fillMaxSize()
                .testTag("metronome")
                .onRotaryScrollEvent(onRotary)
                .requestFocusOnHierarchyActive()
                .focusable(),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
            ) {
                Text(
                    "Metronome",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    IconButton(
                        onClick = { metronome.adjustBpm(-1) },
                        modifier = Modifier.size(36.dp).testTag("metronome_slower"),
                    ) { Icon(Icons.Filled.Remove, contentDescription = "Slower") }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            "${state.bpm}",
                            style = MaterialTheme.typography.displaySmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.testTag("metronome_bpm"),
                        )
                        Text("steps/min", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(
                        onClick = { metronome.adjustBpm(1) },
                        modifier = Modifier.size(36.dp).testTag("metronome_faster"),
                    ) { Icon(Icons.Filled.Add, contentDescription = "Faster") }
                }
                FilledIconButton(
                    onClick = metronome::toggle,
                    // Nothing to hear or feel: say so by not starting.
                    enabled = state.running || state.sound || state.vibrate,
                    modifier = Modifier.size(52.dp).testTag("metronome_toggle"),
                ) {
                    Icon(
                        if (state.running) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                        contentDescription = if (state.running) "Stop metronome" else "Start metronome",
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Toggle(
                        on = state.sound,
                        icon = if (state.sound) Icons.AutoMirrored.Filled.VolumeUp else Icons.AutoMirrored.Filled.VolumeOff,
                        label = "Click sound",
                        tag = "metronome_sound",
                    ) { metronome.setSound(!state.sound) }
                    Toggle(
                        on = state.vibrate,
                        icon = Icons.Filled.Vibration,
                        label = "Vibrate on each beat",
                        tag = "metronome_vibrate",
                    ) { metronome.setVibrate(!state.vibrate) }
                }
            }
        }
    }
}

@Composable
private fun Toggle(on: Boolean, icon: ImageVector, label: String, tag: String, onClick: () -> Unit) {
    val modifier = Modifier
        .size(36.dp)
        .semantics { stateDescription = if (on) "On" else "Off" }
        .testTag(tag)
    if (on) {
        FilledTonalIconButton(onClick = onClick, modifier = modifier) {
            Icon(icon, contentDescription = label, modifier = Modifier.size(18.dp))
        }
    } else {
        IconButton(onClick = onClick, modifier = modifier) {
            Icon(icon, contentDescription = label, modifier = Modifier.size(18.dp))
        }
    }
}
