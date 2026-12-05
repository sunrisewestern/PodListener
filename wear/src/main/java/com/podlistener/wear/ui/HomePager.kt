package com.podlistener.wear.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.wear.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.Forward30
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.wear.compose.foundation.requestFocusOnHierarchyActive
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.FilledIconButton
import com.podlistener.metronome.Metronome
import com.podlistener.wear.data.DownloadEntity
import com.podlistener.wear.data.DownloadStatus
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.IconButton
import androidx.wear.compose.material3.StepperLevelIndicator
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.foundation.pager.HorizontalPager
import androidx.wear.compose.material3.AnimatedPage
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.HorizontalPagerScaffold
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text

/** Page 0: what's playing. Page 1: the active queue. Page 2: the running metronome (when given). */
@Composable
fun HomePager(
    state: WatchUiState,
    actions: PlayerActions,
    queueActions: QueueActions,
    showPlayer: Boolean = false,
    onPlayerShown: () -> Unit = {},
    metronome: Metronome? = null,
    showMetronome: Boolean = false,
    onMetronomeShown: () -> Unit = {},
) {
    val pagerState = rememberPagerState(pageCount = { if (metronome != null) 3 else 2 })
    LaunchedEffect(showPlayer) {
        if (showPlayer) {
            pagerState.scrollToPage(0)
            onPlayerShown()
        }
    }
    LaunchedEffect(showMetronome) {
        if (showMetronome && metronome != null) {
            pagerState.scrollToPage(2)
            onMetronomeShown()
        }
    }
    HorizontalPagerScaffold(pagerState = pagerState) {
        HorizontalPager(state = pagerState) { page ->
            AnimatedPage(pageIndex = page, pagerState = pagerState) {
                when (page) {
                    0 -> PlayerPage(state, actions, active = pagerState.currentPage == 0)
                    1 -> QueuePage(state, queueActions)
                    else -> metronome?.let { MetronomePage(it) }
                }
            }
        }
    }
}

class PlayerActions(
    val togglePlay: () -> Unit = {},
    val skipBack: () -> Unit = {},
    val skipForward: () -> Unit = {},
    /** +1 louder, -1 quieter (rotating the crown). */
    val volume: (Int) -> Unit = {},
    /** Long-press Play: play on the watch even with the phone around. */
    val playOnWatch: () -> Unit = {},
    val openVolume: () -> Unit = {},
)

@Composable
fun PlayerPage(state: WatchUiState, actions: PlayerActions, active: Boolean = true) {
    val watchVolume = rememberWatchMusicVolume()
    var volumeOverlayTick by remember { mutableIntStateOf(0) }
    var showVolumeOverlay by remember { mutableStateOf(false) }
    LaunchedEffect(volumeOverlayTick) {
        if (volumeOverlayTick > 0) {
            delay(1_500)
            showVolumeOverlay = false
        }
    }
    val onRotary = rememberRotaryVolumeHandler { steps ->
        actions.volume(steps)
        if (state.source == PlaySource.WATCH) {
            watchVolume.refresh()
            volumeOverlayTick++
            showVolumeOverlay = true
        }
    }
    ScreenScaffold {
        Box(
            Modifier
                .fillMaxSize()
                .testTag("player")
                .onRotaryScrollEvent(onRotary)
                .requestFocusOnHierarchyActive()
                .focusable(),
            contentAlignment = Alignment.Center,
        ) {
            val episode = state.player
            if (episode == null) {
                Text(
                    when {
                        !state.loaded -> ""
                        !state.synced -> "Open PodListener on your phone to sync"
                        else -> "Queue is empty. Add episodes on your phone"
                    },
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(24.dp).testTag("player_empty"),
                )
                return@Box
            }
            // Tick once a second while the phone plays, extrapolating its position.
            val phoneNow by produceState(System.currentTimeMillis() + state.phoneClockOffset, episode, state.phoneClockOffset) {
                while (true) {
                    value = System.currentTimeMillis() + state.phoneClockOffset
                    if (!episode.isPlaying) break
                    delay(1_000)
                }
            }
            val position = episode.positionAt(phoneNow)
            if (episode.durationMs > 0) {
                CircularProgressIndicator(
                    progress = { (position.toFloat() / episode.durationMs).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxSize().padding(2.dp),
                )
            }
            if (showVolumeOverlay && state.source == PlaySource.WATCH) {
                StepperLevelIndicator(
                    value = { watchVolume.current },
                    valueProgression = watchVolume.min..watchVolume.max,
                    modifier = Modifier.align(Alignment.CenterEnd),
                )
            }
            Column(
                Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    when {
                        state.source == PlaySource.PHONE -> "On phone"
                        state.connected -> "On watch"
                        else -> "On watch · phone not connected"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("player_source"),
                )
                Text(
                    episode.title,
                    style = MaterialTheme.typography.titleSmall,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("player_title"),
                )
                Text(
                    listOf(episode.podcastTitle, formatRemaining(episode.durationMs, position))
                        .filter { it.isNotEmpty() }.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("player_remaining"),
                )
                val canControl = state.source == PlaySource.WATCH || state.connected
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 4.dp),
                ) {
                    IconButton(onClick = actions.skipBack, enabled = canControl, modifier = Modifier.testTag("player_back")) {
                        Icon(Icons.Filled.Replay10, contentDescription = "Back 10 seconds")
                    }
                    FilledIconButton(
                        onClick = actions.togglePlay,
                        onLongClick = if (state.source == PlaySource.PHONE) actions.playOnWatch else null,
                        onLongClickLabel = "Play on watch",
                        enabled = canControl && !state.busy,
                        modifier = Modifier.size(52.dp).testTag("player_toggle"),
                    ) {
                        Icon(
                            if (episode.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            contentDescription = if (episode.isPlaying) "Pause" else "Play",
                        )
                    }
                    IconButton(onClick = actions.skipForward, enabled = canControl, modifier = Modifier.testTag("player_forward")) {
                        Icon(Icons.Filled.Forward30, contentDescription = "Forward 30 seconds")
                    }
                }
                IconButton(
                    onClick = actions.openVolume,
                    enabled = canControl,
                    modifier = Modifier.size(36.dp).testTag("player_volume"),
                ) {
                    val iconLevel = if (state.source == PlaySource.WATCH) {
                        VolumeLevel(watchVolume.current, watchVolume.min, watchVolume.max)
                    } else {
                        state.phoneVolume
                    }
                    Icon(
                        volumeIconFor(iconLevel),
                        contentDescription = "Volume",
                        modifier = Modifier.size(20.dp),
                    )
                }
                (if (state.needsHeadphones) "Connect Bluetooth headphones to listen" else state.message)?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        modifier = Modifier.testTag("player_message"),
                    )
                }
            }
        }
    }
}

/** Crown travel per volume step. */
internal val VOLUME_STEP = 24.dp

class QueueActions(
    val openEpisode: (Long) -> Unit = {},
    val pickQueue: () -> Unit = {},
    /** Download, cancel, or retry the episode's download. */
    val download: (Long) -> Unit = {},
    val openSettings: () -> Unit = {},
)

@Composable
fun QueuePage(state: WatchUiState, actions: QueueActions) {
    val listState = rememberTransformingLazyColumnState()
    ScreenScaffold(scrollState = listState) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = contentPadding,
            modifier = Modifier.testTag("queue"),
        ) {
            item {
                val name = state.activeQueue?.name ?: "Queue"
                if (state.queues.size > 1) {
                    FilledTonalButton(
                        onClick = actions.pickQueue,
                        label = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        secondaryLabel = { Text("Switch queue") },
                        modifier = Modifier.fillMaxWidth().testTag("queue_header"),
                    )
                } else {
                    ListHeader(Modifier.testTag("queue_header")) { Text(name) }
                }
            }
            if (state.episodes.isEmpty()) {
                item {
                    Text(
                        if (state.synced) "Nothing queued" else "Open PodListener on your phone to sync",
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                    )
                }
            }
            items(state.episodes, key = { it.episode.id }) { item ->
                val e = item.episode
                val download = state.downloads[e.mediaUrl]
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Button(
                        onClick = { actions.openEpisode(e.id) },
                        label = { Text(e.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                        secondaryLabel = {
                            Text(
                                listOf(e.podcastTitle, formatRemaining(e.duration, e.position)).filter { it.isNotEmpty() }
                                    .joinToString(" · "),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        colors = ButtonDefaults.filledTonalButtonColors(),
                        modifier = Modifier.weight(1f).testTag("queue_item_${e.id}"),
                    )
                    DownloadButton(download, onClick = { actions.download(e.id) }, modifier = Modifier.testTag("queue_download_${e.id}"))
                }
            }
            item {
                CompactButton(
                    onClick = actions.openSettings,
                    label = { Text("Settings") },
                    icon = { Icon(Icons.Filled.Settings, contentDescription = null) },
                    modifier = Modifier.testTag("open_settings"),
                )
            }
        }
    }
}

/** Not downloaded: download. On its way: progress (tap cancels). Done: a tick. Failed: retry. */
@Composable
fun DownloadButton(download: DownloadEntity?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val status = download?.status
    Box(contentAlignment = Alignment.Center, modifier = modifier.size(40.dp)) {
        if (status == DownloadStatus.QUEUED.name || status == DownloadStatus.DOWNLOADING.name) {
            val p = download.progress
            if (p >= 0 && status == DownloadStatus.DOWNLOADING.name) {
                CircularProgressIndicator(progress = { p / 100f }, modifier = Modifier.size(36.dp))
            } else {
                CircularProgressIndicator(modifier = Modifier.size(36.dp))
            }
        }
        IconButton(onClick = onClick, enabled = status != DownloadStatus.DONE.name, modifier = Modifier.size(32.dp)) {
            Icon(
                when (status) {
                    null -> Icons.Filled.Download
                    DownloadStatus.DONE.name -> Icons.Filled.DownloadDone
                    DownloadStatus.FAILED.name -> Icons.Filled.Refresh
                    else -> Icons.Filled.Close
                },
                contentDescription = when (status) {
                    null -> "Download"
                    DownloadStatus.DONE.name -> "Downloaded"
                    DownloadStatus.FAILED.name -> "Retry download"
                    else -> "Cancel download"
                },
            )
        }
    }
}
