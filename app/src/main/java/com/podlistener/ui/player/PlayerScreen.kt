package com.podlistener.ui.player

import android.os.SystemClock
import androidx.compose.animation.core.animate
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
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
import androidx.compose.material.icons.outlined.Info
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.material3.LocalContentColor
import androidx.compose.ui.res.painterResource
import com.podlistener.R
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.podlistener.captions.LiveCaptionsState
import com.podlistener.playback.NowPlaying
import com.podlistener.playback.PlaybackPrefs
import com.podlistener.playback.SleepTimer
import com.podlistener.ui.common.Format
import com.podlistener.ui.subscriptions.Cover
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(
    nowPlaying: NowPlaying?,
    onClose: () -> Unit,
    onOpenPodcast: (() -> Unit)? = null,
    onOpenEpisode: (() -> Unit)? = null,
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
    /** Null hides the captions page (setting off). */
    captions: LiveCaptionsState? = null,
    onCaptionsVisible: (Boolean) -> Unit = {},
    onCaptionsPlayerOpen: (Boolean) -> Unit = {},
    onDownloadCaptionsModel: () -> Unit = {},
    onRetryCaptions: () -> Unit = {},
    metronomeRunning: Boolean = false,
    onOpenMetronome: (() -> Unit)? = null,
) {
    var showSleepBanner by remember { mutableStateOf(false) }
    val currentShowSleepBanner by rememberUpdatedState(showSleepBanner)
    val currentOnClose by rememberUpdatedState(onClose)
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val dismissThresholdPx = with(density) { 64.dp.toPx() }
    val flingThresholdPx = with(density) { 400.dp.toPx() }
    var dragOffsetPx by remember { mutableFloatStateOf(0f) }
    var snapBackJob by remember { mutableStateOf<Job?>(null) }
    var dismissed by remember { mutableStateOf(false) }

    fun closeOnce() {
        if (!dismissed) {
            dismissed = true
            currentOnClose()
        }
    }

    fun snapBack() {
        snapBackJob?.cancel()
        val start = dragOffsetPx
        if (start == 0f) return
        snapBackJob = scope.launch {
            animate(initialValue = start, targetValue = 0f) { value, _ ->
                dragOffsetPx = value
            }
            dragOffsetPx = 0f
        }
    }

    fun finishDrag(velocityY: Float) {
        if (dragOffsetPx >= dismissThresholdPx || (dragOffsetPx > 0f && velocityY >= flingThresholdPx)) {
            closeOnce()
        } else {
            snapBack()
        }
    }

    val nestedScrollConnection = remember(dismissThresholdPx, flingThresholdPx) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (currentShowSleepBanner || source != NestedScrollSource.UserInput) return Offset.Zero
                if (available.y < 0f && dragOffsetPx > 0f) {
                    snapBackJob?.cancel()
                    val next = (dragOffsetPx + available.y).coerceAtLeast(0f)
                    val consumed = next - dragOffsetPx
                    dragOffsetPx = next
                    return Offset(0f, consumed)
                }
                return Offset.Zero
            }

            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (currentShowSleepBanner || source != NestedScrollSource.UserInput) return Offset.Zero
                if (available.y > 0f) {
                    snapBackJob?.cancel()
                    dragOffsetPx += available.y
                    return Offset(0f, available.y)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (!currentShowSleepBanner && dragOffsetPx != 0f) {
                    finishDrag(available.y)
                    return available
                }
                return Velocity.Zero
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .testTag("player_screen")
            .nestedScroll(nestedScrollConnection)
            .pointerInput(dismissThresholdPx, flingThresholdPx) {
                val velocityTracker = VelocityTracker()
                detectVerticalDragGestures(
                    onDragStart = {
                        snapBackJob?.cancel()
                        velocityTracker.resetTracking()
                    },
                    onVerticalDrag = { change, dragAmount ->
                        if (currentShowSleepBanner) return@detectVerticalDragGestures
                        change.consume()
                        velocityTracker.addPosition(change.uptimeMillis, change.position)
                        dragOffsetPx = (dragOffsetPx + dragAmount).coerceAtLeast(0f)
                    },
                    onDragEnd = {
                        if (!currentShowSleepBanner) {
                            finishDrag(velocityTracker.calculateVelocity().y)
                        }
                    },
                    onDragCancel = {
                        snapBack()
                    },
                )
            },
    ) {
        Scaffold(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { translationY = dragOffsetPx },
            topBar = {
                TopAppBar(
                    title = { Text("Now playing") },
                    navigationIcon = {
                        IconButton(onClick = ::closeOnce) {
                            Icon(Icons.Filled.KeyboardArrowDown, contentDescription = "Close player")
                        }
                    },
                    actions = {
                        if (onOpenMetronome != null) {
                            IconButton(onClick = onOpenMetronome, modifier = Modifier.testTag("player_metronome")) {
                                Icon(
                                    painterResource(if (metronomeRunning) R.drawable.ic_notif_metronome_active else R.drawable.ic_notif_metronome),
                                    contentDescription = if (metronomeRunning) "Running metronome (on)" else "Running metronome",
                                    tint = if (metronomeRunning) MaterialTheme.colorScheme.primary else LocalContentColor.current,
                                )
                            }
                        }
                        if (nowPlaying != null && onOpenEpisode != null) {
                            IconButton(onClick = onOpenEpisode, modifier = Modifier.testTag("player_episode_details")) {
                                Icon(Icons.Outlined.Info, contentDescription = "Episode details")
                            }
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
                PlayerPages(
                    captions = captions,
                    episodeId = nowPlaying.episodeId,
                    onCaptionsVisible = onCaptionsVisible,
                    onPlayerOpen = onCaptionsPlayerOpen,
                    onDownloadModel = onDownloadCaptionsModel,
                    onRetry = onRetryCaptions,
                    onSeek = onSeek,
                    captionControls = {
                        CaptionControls(
                            nowPlaying = nowPlaying,
                            rewindSeconds = rewindSeconds,
                            fastForwardSeconds = fastForwardSeconds,
                            onTogglePlayPause = onTogglePlayPause,
                            onSkipBack = onSkipBack,
                            onSkipForward = onSkipForward,
                            onSeek = onSeek,
                        )
                    },
                ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp, vertical = 8.dp),
                ) {
                    // Tapping the artwork pauses or resumes, like the big button.
                    Cover(
                        url = nowPlaying.artworkUri,
                        contentDescription = null,
                        modifier = Modifier
                            .widthIn(max = 360.dp)
                            .fillMaxWidth()
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(16.dp))
                            .clickable(
                                onClickLabel = if (nowPlaying.isPlaying) "Pause" else "Play",
                                onClick = onTogglePlayPause,
                            )
                            .testTag("player_artwork"),
                    )
                    Spacer(Modifier.height(24.dp))
                    Text(
                        nowPlaying.title,
                        style = MaterialTheme.typography.titleLarge,
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .then(if (onOpenEpisode != null) Modifier.clickable(onClick = onOpenEpisode) else Modifier)
                            .padding(horizontal = 8.dp, vertical = 2.dp)
                            .testTag("player_title"),
                    )
                    Text(
                        nowPlaying.podcast,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (onOpenPodcast != null) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .then(if (onOpenPodcast != null) Modifier.clickable(onClick = onOpenPodcast) else Modifier)
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                            .testTag("player_podcast"),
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
                        SeekIcon(
                            seconds = rewindSeconds,
                            forward = false,
                            contentDescription = "Rewind $rewindSeconds seconds",
                            size = 34.dp,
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
                        SeekIcon(
                            seconds = fastForwardSeconds,
                            forward = true,
                            contentDescription = "Skip forward $fastForwardSeconds seconds",
                            size = 34.dp,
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
}

/** Built-in numbered icon for [seconds], or null when Material has none (e.g. 15, 60). */
internal fun rewindIconFor(seconds: Int): ImageVector? = when (seconds) {
    5 -> Icons.Filled.Replay5
    10 -> Icons.Filled.Replay10
    30 -> Icons.Filled.Replay30
    else -> null
}

internal fun forwardIconFor(seconds: Int): ImageVector? = when (seconds) {
    5 -> Icons.Filled.Forward5
    10 -> Icons.Filled.Forward10
    30 -> Icons.Filled.Forward30
    else -> null
}

/**
 * Rewind / fast-forward icon showing the jump length. Uses Material's numbered icons where they
 * exist; for any other value draws the same circular arrow (mirrored for forward) with the number
 * inside, so every setting looks like the presets instead of falling back to a generic glyph.
 */
@Composable
internal fun SeekIcon(
    seconds: Int,
    forward: Boolean,
    contentDescription: String,
    size: Dp,
    modifier: Modifier = Modifier,
) {
    val builtIn = if (forward) forwardIconFor(seconds) else rewindIconFor(seconds)
    if (builtIn != null) {
        Icon(builtIn, contentDescription = contentDescription, modifier = modifier.size(size))
        return
    }
    Box(
        modifier = modifier
            .size(size)
            .semantics { this.contentDescription = contentDescription }
            .testTag(if (forward) "seek_icon_forward_$seconds" else "seek_icon_rewind_$seconds"),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Filled.Replay,
            contentDescription = null,
            modifier = Modifier
                .matchParentSize()
                .graphicsLayer { if (forward) scaleX = -1f },
        )
        // The arrow's inner circle is centred slightly below the middle (y = 13 of 24).
        val digits = seconds.toString()
        val fontScale = if (digits.length >= 3) 0.22f else 0.29f
        Text(
            text = digits,
            color = LocalContentColor.current,
            fontWeight = FontWeight.Bold,
            fontSize = with(LocalDensity.current) { (size * fontScale).toSp() },
            lineHeight = with(LocalDensity.current) { (size * fontScale).toSp() },
            maxLines = 1,
            modifier = Modifier.offset(y = size * (1f / 24f)),
        )
    }
}

/** A compact seek bar and transport row under the live captions. */
@Composable
private fun CaptionControls(
    nowPlaying: NowPlaying,
    rewindSeconds: Int,
    fastForwardSeconds: Int,
    onTogglePlayPause: () -> Unit,
    onSkipBack: () -> Unit,
    onSkipForward: () -> Unit,
    onSeek: (Long) -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp).testTag("captions_controls"),
    ) {
        SeekBar(nowPlaying, onSeek, tagPrefix = "captions")
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            IconButton(onClick = onSkipBack, modifier = Modifier.size(48.dp).testTag("captions_rewind")) {
                SeekIcon(
                    seconds = rewindSeconds,
                    forward = false,
                    contentDescription = "Rewind $rewindSeconds seconds",
                    size = 30.dp,
                )
            }
            FilledIconButton(onClick = onTogglePlayPause, modifier = Modifier.size(56.dp).testTag("captions_play_pause")) {
                if (nowPlaying.isBuffering) {
                    CircularProgressIndicator(Modifier.size(26.dp), color = MaterialTheme.colorScheme.onPrimary)
                } else {
                    Icon(
                        if (nowPlaying.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (nowPlaying.isPlaying) "Pause" else "Play",
                        modifier = Modifier.size(32.dp),
                    )
                }
            }
            IconButton(onClick = onSkipForward, modifier = Modifier.size(48.dp).testTag("captions_fast_forward")) {
                SeekIcon(
                    seconds = fastForwardSeconds,
                    forward = true,
                    contentDescription = "Skip forward $fastForwardSeconds seconds",
                    size = 30.dp,
                )
            }
        }
    }
}

@Composable
private fun SeekBar(nowPlaying: NowPlaying, onSeek: (Long) -> Unit, tagPrefix: String = "player") {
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
        modifier = Modifier.fillMaxWidth().testTag("${tagPrefix}_seek"),
    )
    val shownPosition = if (dragging != null) (fraction * duration).toLong() else nowPlaying.positionMs
    Row(Modifier.fillMaxWidth()) {
        Text(Format.clock(shownPosition), style = MaterialTheme.typography.labelMedium, modifier = Modifier.testTag("${tagPrefix}_elapsed"))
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
