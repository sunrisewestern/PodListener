package com.podlistener.wear.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeDown
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.rotary.RotaryScrollEvent
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.StepperLevelIndicator
import androidx.wear.compose.material3.Text

class WatchVolumeState(
    val current: Int,
    val min: Int,
    val max: Int,
    val refresh: () -> Unit,
)

/** Observes the watch's media stream volume and updates on system volume broadcasts. */
@Composable
fun rememberWatchMusicVolume(): WatchVolumeState {
    val context = LocalContext.current
    val audio = remember(context) { context.getSystemService(AudioManager::class.java) }
    var current by remember(audio) { mutableIntStateOf(audio.getStreamVolume(AudioManager.STREAM_MUSIC)) }
    val min = remember(audio) { audio.getStreamMinVolume(AudioManager.STREAM_MUSIC) }
    val max = remember(audio, min) { audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(min + 1) }
    val refresh = remember(audio) {
        { current = audio.getStreamVolume(AudioManager.STREAM_MUSIC) }
    }
    DisposableEffect(context, audio) {
        refresh()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                refresh()
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter("android.media.VOLUME_CHANGED_ACTION"),
            ContextCompat.RECEIVER_EXPORTED,
        )
        onDispose { context.unregisterReceiver(receiver) }
    }
    return WatchVolumeState(current = current, min = min, max = max, refresh = refresh)
}

internal fun volumeIconFor(source: PlaySource, watchVolume: WatchVolumeState): ImageVector = when {
    source != PlaySource.WATCH -> Icons.AutoMirrored.Filled.VolumeUp
    watchVolume.current <= watchVolume.min -> Icons.AutoMirrored.Filled.VolumeOff
    watchVolume.current * 2 <= watchVolume.max -> Icons.AutoMirrored.Filled.VolumeDown
    else -> Icons.AutoMirrored.Filled.VolumeUp
}

@Composable
internal fun rememberRotaryVolumeHandler(onSteps: (Int) -> Unit): (RotaryScrollEvent) -> Boolean {
    var rotary by remember { mutableFloatStateOf(0f) }
    val stepPx = with(LocalDensity.current) { VOLUME_STEP.toPx() }
    return { event ->
        val delta = event.verticalScrollPixels
        if (delta.isFinite()) {
            rotary += delta
            val steps = (rotary / stepPx).toInt().coerceIn(-10, 10)
            if (steps != 0) {
                onSteps(steps)
                rotary -= steps * stepPx
                rotary = rotary.coerceIn(-stepPx, stepPx)
            }
        }
        true
    }
}

/** In-app volume controls for whichever device (watch or phone) is active. */
@Composable
fun VolumeScreen(
    source: PlaySource,
    canControl: Boolean,
    onAdjust: (Int) -> Unit,
) {
    val watchVolume = rememberWatchMusicVolume()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val onRotary = rememberRotaryVolumeHandler { steps ->
        onAdjust(steps)
        watchVolume.refresh()
    }
    ScreenScaffold {
        Box(
            Modifier
                .fillMaxSize()
                .testTag("volume_screen")
                .onRotaryScrollEvent(onRotary)
                .focusRequester(focus)
                .focusable(),
            contentAlignment = Alignment.Center,
        ) {
            if (source == PlaySource.WATCH) {
                StepperLevelIndicator(
                    value = { watchVolume.current },
                    valueProgression = watchVolume.min..watchVolume.max,
                    modifier = Modifier.align(Alignment.CenterEnd),
                )
            }
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilledTonalIconButton(
                    onClick = {
                        onAdjust(+1)
                        watchVolume.refresh()
                    },
                    enabled = canControl && (source == PlaySource.PHONE || watchVolume.current < watchVolume.max),
                    modifier = Modifier.testTag("volume_up"),
                ) {
                    Icon(Icons.Filled.Add, contentDescription = "Volume up")
                }
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Icon(
                        volumeIconFor(source, watchVolume),
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(
                        if (source == PlaySource.WATCH) "Watch volume" else "Phone volume",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    if (source == PlaySource.WATCH) {
                        val percent = (watchVolume.current - watchVolume.min) * 100 /
                            (watchVolume.max - watchVolume.min).coerceAtLeast(1)
                        Text(
                            "$percent%",
                            style = MaterialTheme.typography.titleSmall,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.testTag("volume_value"),
                        )
                    }
                }
                FilledTonalIconButton(
                    onClick = {
                        onAdjust(-1)
                        watchVolume.refresh()
                    },
                    enabled = canControl && (source == PlaySource.PHONE || watchVolume.current > watchVolume.min),
                    modifier = Modifier.testTag("volume_down"),
                ) {
                    Icon(Icons.Filled.Remove, contentDescription = "Volume down")
                }
            }
        }
    }
}
