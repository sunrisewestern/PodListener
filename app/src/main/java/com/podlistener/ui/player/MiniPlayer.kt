package com.podlistener.ui.player

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import kotlinx.coroutines.launch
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
import com.podlistener.ui.subscriptions.Cover

@Composable
fun MiniPlayer(
    nowPlaying: NowPlaying,
    onOpen: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSkipEpisode: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentOnOpen by rememberUpdatedState(onOpen)
    val density = LocalDensity.current
    val openThresholdPx = with(density) { 24.dp.toPx() }
    val maxLiftPx = with(density) { 16.dp.toPx() }
    var dragOffsetPx by remember { mutableFloatStateOf(0f) }
    val scope = rememberCoroutineScope()
    // Ease back down after a lift instead of snapping.
    val settle: () -> Unit = {
        scope.launch {
            animate(dragOffsetPx, 0f, animationSpec = spring(stiffness = Spring.StiffnessMedium)) { v, _ -> dragOffsetPx = v }
        }
    }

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
                        settle()
                    },
                    onDragCancel = { settle() },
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
                    IconButton(onClick = onTogglePlayPause, modifier = Modifier.testTag("mini_play_pause")) {
                        Icon(
                            if (nowPlaying.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = if (nowPlaying.isPlaying) "Pause" else "Play",
                        )
                    }
                    IconButton(onClick = onSkipEpisode, modifier = Modifier.testTag("mini_skip_episode")) {
                        Icon(Icons.Filled.SkipNext, contentDescription = "Skip episode")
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
