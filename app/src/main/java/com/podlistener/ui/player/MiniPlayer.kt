package com.podlistener.ui.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.podlistener.playback.NowPlaying
import com.podlistener.playback.PlaybackPrefs
import com.podlistener.settings.AppSettings
import com.podlistener.settings.OrderedControlSlot
import com.podlistener.settings.PlayerControlButton
import com.podlistener.settings.orderedControlSlots
import com.podlistener.ui.common.Format
import com.podlistener.ui.subscriptions.Cover

@Composable
fun MiniPlayer(
    nowPlaying: NowPlaying,
    onOpen: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSkipBack: () -> Unit = {},
    onSkipForward: () -> Unit,
    onSkipEpisode: () -> Unit = {},
    onSpeed: (Float) -> Unit = {},
    onSleepTimer: (Long) -> Unit = {},
    onSleepAtEndOfEpisode: () -> Unit = {},
    onCancelSleep: () -> Unit = {},
    controls: Set<PlayerControlButton> = AppSettings.DEFAULT_MINI_PLAYER_BUTTONS,
    rewindSeconds: Int = 10,
    fastForwardSeconds: Int = 30,
    availableSpeeds: List<Float> = PlaybackPrefs.SPEEDS,
    lastSleepTimerMinutes: Int = 15,
    onSaveLastSleepMinutes: (Int) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val slots = remember(controls) { orderedControlSlots(controls) }
    val currentOnOpen by rememberUpdatedState(onOpen)
    val density = LocalDensity.current
    val openThresholdPx = with(density) { 24.dp.toPx() }
    val maxLiftPx = with(density) { 16.dp.toPx() }
    var dragOffsetPx by remember { mutableFloatStateOf(0f) }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .testTag("mini_player")
            .clickable(onClick = onOpen)
            .pointerInput(openThresholdPx, maxLiftPx) {
                var totalDragY = 0f
                detectVerticalDragGestures(
                    onDragStart = {
                        totalDragY = 0f
                        dragOffsetPx = 0f
                    },
                    onVerticalDrag = { change, dragAmount ->
                        change.consume()
                        totalDragY += dragAmount
                        dragOffsetPx = totalDragY.coerceIn(-maxLiftPx, 0f)
                    },
                    onDragEnd = {
                        if (totalDragY <= -openThresholdPx) {
                            currentOnOpen()
                        }
                        dragOffsetPx = 0f
                    },
                    onDragCancel = {
                        dragOffsetPx = 0f
                    },
                )
            },
    ) {
        Surface(
            tonalElevation = 3.dp,
            modifier = Modifier
                .fillMaxWidth()
                .graphicsLayer { translationY = dragOffsetPx },
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
            val progress = if (nowPlaying.durationMs > 0) {
                (nowPlaying.positionMs.toFloat() / nowPlaying.durationMs).coerceIn(0f, 1f)
            } else {
                0f
            }
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth().padding(0.dp))
            if (slots.size <= 2) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Cover(
                        url = nowPlaying.artworkUri,
                        contentDescription = null,
                        modifier = Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)),
                    )
                    Spacer(Modifier.width(12.dp))
                    MiniPlayerTrackInfo(nowPlaying, Modifier.weight(1f))
                    slots.forEach { slot ->
                        MiniPlayerControlSlot(
                            slot = slot,
                            nowPlaying = nowPlaying,
                            onTogglePlayPause = onTogglePlayPause,
                            onSkipBack = onSkipBack,
                            onSkipForward = onSkipForward,
                            onSkipEpisode = onSkipEpisode,
                            onSpeed = onSpeed,
                            onSleepTimer = onSleepTimer,
                            onSleepAtEndOfEpisode = onSleepAtEndOfEpisode,
                            onCancelSleep = onCancelSleep,
                            rewindSeconds = rewindSeconds,
                            fastForwardSeconds = fastForwardSeconds,
                            availableSpeeds = availableSpeeds,
                            lastSleepTimerMinutes = lastSleepTimerMinutes,
                            onSaveLastSleepMinutes = onSaveLastSleepMinutes,
                        )
                    }
                }
            } else {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 2.dp),
                ) {
                    Cover(
                        url = nowPlaying.artworkUri,
                        contentDescription = null,
                        modifier = Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)),
                    )
                    Spacer(Modifier.width(12.dp))
                    MiniPlayerTrackInfo(nowPlaying, Modifier.weight(1f))
                }
                Row(
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 2.dp),
                ) {
                    slots.forEach { slot ->
                        MiniPlayerControlSlot(
                            slot = slot,
                            nowPlaying = nowPlaying,
                            onTogglePlayPause = onTogglePlayPause,
                            onSkipBack = onSkipBack,
                            onSkipForward = onSkipForward,
                            onSkipEpisode = onSkipEpisode,
                            onSpeed = onSpeed,
                            onSleepTimer = onSleepTimer,
                            onSleepAtEndOfEpisode = onSleepAtEndOfEpisode,
                            onCancelSleep = onCancelSleep,
                            rewindSeconds = rewindSeconds,
                            fastForwardSeconds = fastForwardSeconds,
                            availableSpeeds = availableSpeeds,
                            lastSleepTimerMinutes = lastSleepTimerMinutes,
                            onSaveLastSleepMinutes = onSaveLastSleepMinutes,
                        )
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun MiniPlayerTrackInfo(nowPlaying: NowPlaying, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(
            nowPlaying.title,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            nowPlaying.podcast,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun MiniPlayerControlSlot(
    slot: OrderedControlSlot,
    nowPlaying: NowPlaying,
    onTogglePlayPause: () -> Unit,
    onSkipBack: () -> Unit,
    onSkipForward: () -> Unit,
    onSkipEpisode: () -> Unit,
    onSpeed: (Float) -> Unit,
    onSleepTimer: (Long) -> Unit,
    onSleepAtEndOfEpisode: () -> Unit,
    onCancelSleep: () -> Unit,
    rewindSeconds: Int,
    fastForwardSeconds: Int,
    availableSpeeds: List<Float>,
    lastSleepTimerMinutes: Int,
    onSaveLastSleepMinutes: (Int) -> Unit,
) {
    when (slot) {
        OrderedControlSlot.SLEEP_TIMER -> {
            var sleepMenuOpen by remember { mutableStateOf(false) }
            val sleepDurations = remember(lastSleepTimerMinutes) {
                (listOf(lastSleepTimerMinutes, 15, 30, 45, 60)).distinct().sorted()
            }
            Box {
                IconButton(
                    onClick = { sleepMenuOpen = true },
                    modifier = Modifier.testTag("mini_sleep_timer"),
                ) {
                    Icon(
                        Icons.Filled.Bedtime,
                        contentDescription = if (nowPlaying.sleep.active) "Sleep timer active" else "Sleep timer",
                        tint = if (nowPlaying.sleep.active) MaterialTheme.colorScheme.primary else LocalContentColor.current,
                    )
                }
                DropdownMenu(expanded = sleepMenuOpen, onDismissRequest = { sleepMenuOpen = false }) {
                    sleepDurations.forEach { minutes ->
                        DropdownMenuItem(
                            text = { Text("$minutes minutes") },
                            onClick = {
                                sleepMenuOpen = false
                                onSaveLastSleepMinutes(minutes)
                                onSleepTimer(minutes * 60_000L)
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("End of episode") },
                        onClick = {
                            sleepMenuOpen = false
                            onSleepAtEndOfEpisode()
                        },
                    )
                    if (nowPlaying.sleep.active) {
                        DropdownMenuItem(
                            text = { Text("Cancel timer") },
                            onClick = {
                                sleepMenuOpen = false
                                onCancelSleep()
                            },
                        )
                    }
                }
            }
        }
        OrderedControlSlot.SPEED -> {
            var speedMenuOpen by remember { mutableStateOf(false) }
            val speedChoices = remember(availableSpeeds, nowPlaying.speed) {
                (availableSpeeds + nowPlaying.speed).distinct().sorted()
            }
            Box {
                TextButton(
                    onClick = { speedMenuOpen = true },
                    contentPadding = PaddingValues(horizontal = 6.dp),
                    modifier = Modifier.testTag("mini_speed"),
                ) {
                    Text(Format.speed(nowPlaying.speed), maxLines = 1, softWrap = false)
                }
                DropdownMenu(expanded = speedMenuOpen, onDismissRequest = { speedMenuOpen = false }) {
                    speedChoices.forEach { s ->
                        DropdownMenuItem(
                            text = { Text(Format.speed(s)) },
                            onClick = {
                                speedMenuOpen = false
                                onSpeed(s)
                            },
                        )
                    }
                }
            }
        }
        OrderedControlSlot.REWIND -> {
            IconButton(onClick = onSkipBack, modifier = Modifier.testTag("mini_rewind")) {
                Icon(rewindIconFor(rewindSeconds), contentDescription = "Rewind $rewindSeconds seconds")
            }
        }
        OrderedControlSlot.PLAY_PAUSE -> {
            IconButton(onClick = onTogglePlayPause, modifier = Modifier.testTag("mini_play_pause")) {
                Icon(
                    if (nowPlaying.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    contentDescription = if (nowPlaying.isPlaying) "Pause" else "Play",
                )
            }
        }
        OrderedControlSlot.FAST_FORWARD -> {
            IconButton(onClick = onSkipForward, modifier = Modifier.testTag("mini_fast_forward")) {
                Icon(forwardIconFor(fastForwardSeconds), contentDescription = "Skip forward $fastForwardSeconds seconds")
            }
        }
        OrderedControlSlot.SKIP_EPISODE -> {
            IconButton(onClick = onSkipEpisode, modifier = Modifier.testTag("mini_skip_episode")) {
                Icon(Icons.Filled.SkipNext, contentDescription = "Skip episode")
            }
        }
    }
}
