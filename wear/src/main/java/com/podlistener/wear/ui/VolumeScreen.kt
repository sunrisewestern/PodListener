package com.podlistener.wear.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.view.HapticFeedbackConstants
import android.view.ViewConfiguration
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.rotary.RotaryScrollEvent
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.wear.compose.foundation.requestFocusOnHierarchyActive
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.CircularProgressIndicatorDefaults
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import kotlin.math.sign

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

internal fun volumeIconFor(level: VolumeLevel?): ImageVector = when {
    level == null -> Icons.AutoMirrored.Filled.VolumeUp
    level.current <= level.min -> Icons.AutoMirrored.Filled.VolumeOff
    (level.current - level.min) * 2 <= level.range -> Icons.AutoMirrored.Filled.VolumeDown
    else -> Icons.AutoMirrored.Filled.VolumeUp
}

/**
 * Converts a rotary scroll delta into discrete volume steps (+1 louder / -1 quieter) and the
 * updated pixel remainder. Reversing direction clears prior fractional buildup so bezel turns
 * respond immediately, and a 5% tolerance treats a single low-res bezel detent as one step even
 * under floating-point rounding.
 */
internal fun accumulateRotarySteps(accumulated: Float, delta: Float, stepPx: Float): Pair<Int, Float> {
    if (!delta.isFinite() || delta == 0f || !stepPx.isFinite() || stepPx <= 0f) {
        return 0 to accumulated
    }
    val base = if (accumulated != 0f && accumulated.sign != delta.sign) 0f else accumulated
    val total = base + delta
    val eps = stepPx * 0.05f
    val steps = when {
        total >= stepPx - eps -> ((total + eps) / stepPx).toInt()
        total <= -(stepPx - eps) -> ((total - eps) / stepPx).toInt()
        else -> 0
    }.coerceIn(-10, 10)
    val remainder = if (steps != 0) total - steps * stepPx else total
    val cleaned = if (kotlin.math.abs(remainder) < eps) 0f else remainder.coerceIn(-stepPx, stepPx)
    return steps to cleaned
}

@Composable
internal fun rememberRotaryVolumeHandler(
    enabled: Boolean = true,
    onSteps: (Int) -> Unit,
): (RotaryScrollEvent) -> Boolean {
    val context = LocalContext.current
    val density = LocalDensity.current
    var rotary by remember { mutableFloatStateOf(0f) }
    val stepPx = remember(context, density) {
        val isLowRes = context.packageManager.hasSystemFeature("android.hardware.rotaryencoder.lowres")
        val scrollFactor = ViewConfiguration.get(context).scaledVerticalScrollFactor
        if (isLowRes && scrollFactor > 0f) scrollFactor else with(density) { VOLUME_STEP.toPx() }
    }
    return { event ->
        val delta = if (event.verticalScrollPixels != 0f) event.verticalScrollPixels else event.horizontalScrollPixels
        val (steps, nextAcc) = accumulateRotarySteps(rotary, delta, stepPx)
        rotary = nextAcc
        if (enabled && steps != 0) {
            onSteps(steps)
        }
        true
    }
}

/** In-app round-ring volume control for whichever device (watch or phone) is active. */
@Composable
fun VolumeScreen(
    source: PlaySource,
    canControl: Boolean,
    phoneVolume: VolumeLevel? = null,
    onAdjust: (Int) -> Unit,
    onRefreshPhoneVolume: () -> Unit = {},
) {
    val watchVolume = rememberWatchMusicVolume()
    val view = LocalView.current
    LaunchedEffect(source, canControl) {
        if (source == PlaySource.PHONE && canControl) {
            onRefreshPhoneVolume()
        }
    }
    val onRotary = rememberRotaryVolumeHandler(enabled = canControl) { steps ->
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        onAdjust(steps)
        if (source == PlaySource.WATCH) watchVolume.refresh()
    }
    val level = if (source == PlaySource.WATCH) {
        VolumeLevel(watchVolume.current, watchVolume.min, watchVolume.max)
    } else {
        phoneVolume
    }
    ScreenScaffold(timeText = {}) {
        Box(
            Modifier
                .fillMaxSize()
                .testTag("volume_screen")
                .onRotaryScrollEvent(onRotary)
                .requestFocusOnHierarchyActive()
                .focusable(),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator(
                progress = { level?.fraction ?: 0f },
                modifier = Modifier
                    .fillMaxSize()
                    .padding(CircularProgressIndicatorDefaults.FullScreenPadding)
                    .testTag("volume_ring"),
                strokeWidth = CircularProgressIndicatorDefaults.largeStrokeWidth,
            )
            Column(
                modifier = Modifier.padding(28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    volumeIconFor(level),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp),
                )
                if (level != null) {
                    Text(
                        "${level.percent}%",
                        style = MaterialTheme.typography.titleLarge,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.testTag("volume_value"),
                    )
                }
                Text(
                    if (source == PlaySource.WATCH) "Watch volume" else "Phone volume",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilledTonalIconButton(
                        onClick = {
                            onAdjust(-1)
                            if (source == PlaySource.WATCH) watchVolume.refresh()
                        },
                        enabled = canControl && (source == PlaySource.PHONE || watchVolume.current > watchVolume.min),
                        modifier = Modifier.size(40.dp).testTag("volume_down"),
                    ) {
                        Icon(Icons.Filled.Remove, contentDescription = "Volume down")
                    }
                    FilledTonalIconButton(
                        onClick = {
                            onAdjust(+1)
                            if (source == PlaySource.WATCH) watchVolume.refresh()
                        },
                        enabled = canControl && (source == PlaySource.PHONE || watchVolume.current < watchVolume.max),
                        modifier = Modifier.size(40.dp).testTag("volume_up"),
                    ) {
                        Icon(Icons.Filled.Add, contentDescription = "Volume up")
                    }
                }
            }
        }
    }
}
