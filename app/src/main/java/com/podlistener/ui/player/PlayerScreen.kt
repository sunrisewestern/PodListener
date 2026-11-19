package com.podlistener.ui.player

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Forward30
import androidx.compose.material.icons.filled.Forward5
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.Replay30
import androidx.compose.material.icons.filled.Replay5
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.podlistener.playback.NowPlaying
import com.podlistener.playback.PlaybackPrefs
import com.podlistener.playback.SleepTimer
import com.podlistener.ui.common.Format
import com.podlistener.ui.subscriptions.Cover
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(
    nowPlaying: NowPlaying?,
    onClose: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSkipBack: () -> Unit,
    onSkipForward: () -> Unit,
    onSeek: (Long) -> Unit,
    onSpeed: (Float) -> Unit,
    onSleepTimer: (Long) -> Unit = {},
    onSleepAtEndOfEpisode: () -> Unit = {},
    onCancelSleep: () -> Unit = {},
    onSkipRest: () -> Unit = {},
    rewindSeconds: Int = 10,
    fastForwardSeconds: Int = 30,
    availableSpeeds: List<Float> = PlaybackPrefs.SPEEDS,
    lastSleepTimerMinutes: Int = 15,
    onSaveLastSleepMinutes: (Int) -> Unit = {},
) {
    var showSleepBanner by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Now playing") },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "Close player")
                    }
                },
            )
        },
    ) { padding ->
        if (nowPlaying == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Text("Nothing is playing", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            return@Scaffold
        }
        Box(Modifier.fillMaxSize().padding(padding)) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 8.dp),
            ) {
                Cover(
                    url = nowPlaying.artworkUri,
                    contentDescription = null,
                    modifier = Modifier
                        .widthIn(max = 360.dp)
                        .fillMaxWidth()
                        .aspectRatio(1f)
                        .clip(RoundedCornerShape(16.dp)),
                )
                Spacer(Modifier.height(24.dp))
                Text(
                    nowPlaying.title,
                    style = MaterialTheme.typography.titleLarge,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag("player_title"),
                )
                Text(
                    nowPlaying.podcast,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(16.dp))
                SeekBar(nowPlaying, onSeek)
                Spacer(Modifier.height(8.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    IconButton(
                        onClick = onSkipBack,
                        modifier = Modifier.size(52.dp).testTag("player_rewind"),
                    ) {
                        Icon(
                            rewindIconFor(rewindSeconds),
                            contentDescription = "Rewind $rewindSeconds seconds",
                            modifier = Modifier.size(34.dp),
                        )
                    }
                    FilledIconButton(
                        onClick = onTogglePlayPause,
                        modifier = Modifier.size(68.dp).testTag("player_play_pause"),
                    ) {
                        if (nowPlaying.isBuffering) {
                            CircularProgressIndicator(Modifier.size(30.dp), color = MaterialTheme.colorScheme.onPrimary)
                        } else {
                            Icon(
                                if (nowPlaying.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                contentDescription = if (nowPlaying.isPlaying) "Pause" else "Play",
                                modifier = Modifier.size(38.dp),
                            )
                        }
                    }
                    IconButton(
                        onClick = onSkipForward,
                        modifier = Modifier.size(52.dp).testTag("player_fast_forward"),
                    ) {
                        Icon(
                            forwardIconFor(fastForwardSeconds),
                            contentDescription = "Skip forward $fastForwardSeconds seconds",
                            modifier = Modifier.size(34.dp),
                        )
                    }
                    IconButton(
                        onClick = onSkipRest,
                        modifier = Modifier.size(52.dp).testTag("player_skip_rest"),
                    ) {
                        Icon(
                            Icons.Filled.SkipNext,
                            contentDescription = "Skip the rest",
                            modifier = Modifier.size(34.dp),
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    SpeedButton(nowPlaying.speed, availableSpeeds, onSpeed)
                    SleepButton(nowPlaying.sleep, onClick = { showSleepBanner = !showSleepBanner })
                }
            }

            if (showSleepBanner) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.25f))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = { showSleepBanner = false },
                        ),
                )
                SleepTimerBanner(
                    sleep = nowPlaying.sleep,
                    lastMinutes = lastSleepTimerMinutes,
                    onSetMinutes = { minutes ->
                        onSaveLastSleepMinutes(minutes)
                        onSleepTimer(minutes * 60_000L)
                        showSleepBanner = false
                    },
                    onSleepAtEndOfEpisode = {
                        onSleepAtEndOfEpisode()
                        showSleepBanner = false
                    },
                    onCancel = {
                        onCancelSleep()
                        showSleepBanner = false
                    },
                    onDismiss = { showSleepBanner = false },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(16.dp)
                        .fillMaxWidth()
                        .testTag("sleep_timer_banner"),
                )
            }
        }
    }
}

private fun rewindIconFor(seconds: Int) = when (seconds) {
    5 -> Icons.Filled.Replay5
    10 -> Icons.Filled.Replay10
    30 -> Icons.Filled.Replay30
    else -> Icons.Filled.Replay
}

private fun forwardIconFor(seconds: Int) = when (seconds) {
    5 -> Icons.Filled.Forward5
    10 -> Icons.Filled.Forward10
    30 -> Icons.Filled.Forward30
    else -> Icons.Filled.FastForward
}

@Composable
private fun SeekBar(nowPlaying: NowPlaying, onSeek: (Long) -> Unit) {
    // While dragging, show the drag position instead of the (lagging) player position.
    var dragging by remember { mutableStateOf<Float?>(null) }
    val duration = nowPlaying.durationMs
    val fraction = dragging ?: if (duration > 0) (nowPlaying.positionMs.toFloat() / duration).coerceIn(0f, 1f) else 0f
    Slider(
        value = fraction,
        onValueChange = { dragging = it },
        onValueChangeFinished = {
            dragging?.let { onSeek((it * duration).toLong()) }
            dragging = null
        },
        enabled = duration > 0,
        modifier = Modifier.fillMaxWidth().testTag("player_seek"),
    )
    val shownPosition = if (dragging != null) (fraction * duration).toLong() else nowPlaying.positionMs
    Row(Modifier.fillMaxWidth()) {
        Text(Format.clock(shownPosition), style = MaterialTheme.typography.labelMedium, modifier = Modifier.testTag("player_elapsed"))
        Spacer(Modifier.weight(1f))
        Text(
            if (duration > 0) "-" + Format.clock(duration - shownPosition) else "",
            style = MaterialTheme.typography.labelMedium,
        )
    }
}

private val SLEEP_MINUTES = listOf(15, 30, 45, 60)

@Composable
private fun SleepButton(
    sleep: SleepTimer,
    onClick: () -> Unit,
) {
    // Tick once a second while the timer runs.
    val remaining by produceState(sleep.remainingAt(SystemClock.elapsedRealtime()), sleep) {
        while (true) {
            value = sleep.remainingAt(SystemClock.elapsedRealtime())
            if (!sleep.running) break
            delay(1_000)
        }
    }
    OutlinedButton(onClick = onClick, modifier = Modifier.testTag("sleep_button")) {
        Icon(Icons.Filled.Bedtime, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            when {
                sleep.endOfEpisode -> "End of episode"
                remaining > 0 -> "Sleep in ${Format.clock(remaining)}"
                else -> "Sleep timer"
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SleepTimerBanner(
    sleep: SleepTimer,
    lastMinutes: Int,
    onSetMinutes: (Int) -> Unit,
    onSleepAtEndOfEpisode: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var selectedMinutes by remember(lastMinutes) { mutableStateOf(lastMinutes.takeIf { it > 0 } ?: 15) }
    ElevatedCard(modifier = modifier) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Filled.Bedtime, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(8.dp))
                Text("Sleep timer", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Filled.Close, contentDescription = "Close sleep timer")
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                OutlinedButton(
                    onClick = { selectedMinutes = (selectedMinutes - 5).coerceAtLeast(1) },
                    modifier = Modifier.testTag("sleep_minus_5"),
                ) { Text("-5") }
                Text(
                    "$selectedMinutes min",
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f).testTag("sleep_banner_minutes"),
                )
                OutlinedButton(
                    onClick = { selectedMinutes = (selectedMinutes + 5).coerceAtMost(240) },
                    modifier = Modifier.testTag("sleep_plus_5"),
                ) { Text("+5") }
                Button(
                    onClick = { onSetMinutes(selectedMinutes) },
                    modifier = Modifier.testTag("sleep_timer_set"),
                ) { Text("Set timer") }
            }
            Spacer(Modifier.height(10.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SLEEP_MINUTES.forEach { minutes ->
                    OutlinedButton(onClick = { onSetMinutes(minutes) }) {
                        Text("$minutes minutes")
                    }
                }
                OutlinedButton(onClick = onSleepAtEndOfEpisode) {
                    Text("End of episode")
                }
                if (sleep.active) {
                    TextButton(onClick = onCancel) {
                        Text("Cancel timer")
                    }
                }
            }
        }
    }
}

@Composable
private fun SpeedButton(
    speed: Float,
    availableSpeeds: List<Float>,
    onSpeed: (Float) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val choices = remember(availableSpeeds, speed) {
        (availableSpeeds + speed).distinct().sorted()
    }
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.testTag("speed_button")) {
            Text(Format.speed(speed))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            choices.forEach { s ->
                DropdownMenuItem(
                    text = { Text(Format.speed(s)) },
                    onClick = {
                        open = false
                        onSpeed(s)
                    },
                )
            }
        }
    }
}
