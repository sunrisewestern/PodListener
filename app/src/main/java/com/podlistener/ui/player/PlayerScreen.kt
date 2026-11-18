package com.podlistener.ui.player

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.filled.Forward30
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.podlistener.playback.NowPlaying
import com.podlistener.playback.PlaybackPrefs
import com.podlistener.playback.SleepTimer
import android.os.SystemClock
import kotlinx.coroutines.delay
import com.podlistener.ui.common.Format
import com.podlistener.ui.subscriptions.Cover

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
) {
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
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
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
                horizontalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                IconButton(onClick = onSkipBack, modifier = Modifier.size(56.dp)) {
                    Icon(Icons.Filled.Replay10, contentDescription = "Rewind 10 seconds", modifier = Modifier.size(36.dp))
                }
                FilledIconButton(
                    onClick = onTogglePlayPause,
                    modifier = Modifier.size(72.dp).testTag("player_play_pause"),
                ) {
                    if (nowPlaying.isBuffering) {
                        CircularProgressIndicator(Modifier.size(32.dp), color = MaterialTheme.colorScheme.onPrimary)
                    } else {
                        Icon(
                            if (nowPlaying.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = if (nowPlaying.isPlaying) "Pause" else "Play",
                            modifier = Modifier.size(40.dp),
                        )
                    }
                }
                IconButton(onClick = onSkipForward, modifier = Modifier.size(56.dp)) {
                    Icon(Icons.Filled.Forward30, contentDescription = "Skip forward 30 seconds", modifier = Modifier.size(36.dp))
                }
            }
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SpeedButton(nowPlaying.speed, onSpeed)
                SleepButton(nowPlaying.sleep, onSleepTimer, onSleepAtEndOfEpisode, onCancelSleep)
            }
        }
    }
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
    onSleepTimer: (Long) -> Unit,
    onSleepAtEndOfEpisode: () -> Unit,
    onCancel: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    // Tick once a second while the timer runs.
    val remaining by produceState(sleep.remainingAt(SystemClock.elapsedRealtime()), sleep) {
        while (true) {
            value = sleep.remainingAt(SystemClock.elapsedRealtime())
            if (!sleep.running) break
            delay(1_000)
        }
    }
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.testTag("sleep_button")) {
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
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            SLEEP_MINUTES.forEach { minutes ->
                DropdownMenuItem(
                    text = { Text("$minutes minutes") },
                    onClick = {
                        open = false
                        onSleepTimer(minutes * 60_000L)
                    },
                )
            }
            DropdownMenuItem(
                text = { Text("End of episode") },
                onClick = {
                    open = false
                    onSleepAtEndOfEpisode()
                },
            )
            if (sleep.active) {
                DropdownMenuItem(
                    text = { Text("Cancel timer") },
                    onClick = {
                        open = false
                        onCancel()
                    },
                )
            }
        }
    }
}

@Composable
private fun SpeedButton(speed: Float, onSpeed: (Float) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }, modifier = Modifier.testTag("speed_button")) {
            Text(Format.speed(speed))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            PlaybackPrefs.SPEEDS.forEach { s ->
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
