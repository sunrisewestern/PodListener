package com.podlistener.wear.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.Download
import com.podlistener.wear.data.DownloadEntity
import com.podlistener.wear.data.DownloadStatus
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.RemoveCircleOutline
import androidx.compose.material.icons.filled.VerticalAlignTop
import androidx.compose.material.icons.filled.Watch
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.podlistener.wear.data.WatchEpisodeEntity
import kotlinx.coroutines.flow.Flow

class EpisodeActions(
    val canPlayOnPhone: Boolean = false,
    /** In the active queue: offers Move to top and Remove from queue. */
    val inQueue: Boolean = false,
    val playOnWatch: () -> Unit = {},
    val playOnPhone: () -> Unit = {},
    val moveToTop: () -> Unit = {},
    val removeFromQueue: () -> Unit = {},
    val markPlayed: () -> Unit = {},
    val download: DownloadEntity? = null,
    /** Download, cancel or retry. */
    val toggleDownload: () -> Unit = {},
    val deleteDownload: () -> Unit = {},
)

/** The episode and what can be done with it. (Download comes in W4.) */
@Composable
fun EpisodeDetailScreen(
    episodeFlow: Flow<WatchEpisodeEntity?>,
    actions: EpisodeActions = EpisodeActions(),
) {
    // LOADING until the first read, so "not on the watch" doesn't flash while it loads.
    val episode by episodeFlow.collectAsStateWithLifecycle(initialValue = LOADING)
    val listState = rememberTransformingLazyColumnState()
    ScreenScaffold(scrollState = listState) { contentPadding ->
        TransformingLazyColumn(state = listState, contentPadding = contentPadding, modifier = Modifier.testTag("episode")) {
            val e = episode
            if (e === LOADING) return@TransformingLazyColumn
            if (e == null) {
                item { Text("Episode not on the watch", textAlign = TextAlign.Center) }
                return@TransformingLazyColumn
            }
            item {
                Text(
                    e.title,
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).testTag("episode_title"),
                )
            }
            item {
                Text(
                    e.podcastTitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            item {
                val parts = listOf(
                    formatDate(e.pubDate),
                    if (e.duration > 0) formatClock(e.duration) else "",
                    if (e.state == "PLAYED") "Played" else formatRemaining(e.duration, e.position),
                ).filter { it.isNotEmpty() }.distinct()
                Text(
                    parts.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().testTag("episode_info"),
                )
            }
            item {
                Button(
                    onClick = actions.playOnWatch,
                    label = { Text("Play on watch") },
                    icon = { Icon(Icons.Filled.Watch, contentDescription = null) },
                    modifier = Modifier.fillMaxWidth().testTag("episode_play_watch"),
                )
            }
            if (actions.canPlayOnPhone) {
                item {
                    Button(
                        onClick = actions.playOnPhone,
                        label = { Text("Play on phone") },
                        icon = { Icon(Icons.Filled.PhoneAndroid, contentDescription = null) },
                        colors = ButtonDefaults.filledTonalButtonColors(),
                        modifier = Modifier.fillMaxWidth().testTag("episode_play_phone"),
                    )
                }
            }
            item {
                val d = actions.download
                val done = d?.status == DownloadStatus.DONE.name
                Button(
                    onClick = if (done) actions.deleteDownload else actions.toggleDownload,
                    label = {
                        Text(
                            when (d?.status) {
                                null -> "Download"
                                DownloadStatus.DONE.name -> "Delete download"
                                DownloadStatus.FAILED.name -> "Retry download"
                                else -> "Cancel download"
                            },
                        )
                    },
                    secondaryLabel = when {
                        d == null -> null
                        d.status == DownloadStatus.DOWNLOADING.name && d.progress >= 0 -> { { Text("${d.progress}%") } }
                        d.status == DownloadStatus.QUEUED.name -> { { Text(if (d.auto) "Waiting for charging + Wi-Fi" else "Waiting") } }
                        d.status == DownloadStatus.FAILED.name -> { { Text(d.error ?: "Failed") } }
                        done -> { { Text(formatSize(d.bytes)) } }
                        else -> null
                    },
                    icon = { Icon(if (done) Icons.Filled.Delete else Icons.Filled.Download, contentDescription = null) },
                    colors = ButtonDefaults.filledTonalButtonColors(),
                    modifier = Modifier.fillMaxWidth().testTag("episode_download"),
                )
            }
            if (actions.inQueue) {
                item {
                    Button(
                        onClick = actions.moveToTop,
                        label = { Text("Move to top") },
                        icon = { Icon(Icons.Filled.VerticalAlignTop, contentDescription = null) },
                        colors = ButtonDefaults.filledTonalButtonColors(),
                        modifier = Modifier.fillMaxWidth().testTag("episode_move_top"),
                    )
                }
                item {
                    Button(
                        onClick = actions.removeFromQueue,
                        label = { Text("Remove from queue") },
                        icon = { Icon(Icons.Filled.RemoveCircleOutline, contentDescription = null) },
                        colors = ButtonDefaults.filledTonalButtonColors(),
                        modifier = Modifier.fillMaxWidth().testTag("episode_remove"),
                    )
                }
            }
            if (e.state != "PLAYED") {
                item {
                    Button(
                        onClick = actions.markPlayed,
                        label = { Text("Mark played") },
                        icon = { Icon(Icons.Filled.Done, contentDescription = null) },
                        colors = ButtonDefaults.filledTonalButtonColors(),
                        modifier = Modifier.fillMaxWidth().testTag("episode_mark_played"),
                    )
                }
            }
        }
    }
}

private val LOADING = WatchEpisodeEntity(
    id = -1, title = "", podcastTitle = "", artworkUrl = null, mediaUrl = "", mediaType = null, duration = 0,
    pubDate = null, position = 0, lastPlayed = 0, state = "", stateUpdatedAt = 0, speed = null,
    skipIntroSeconds = 0, skipEndingSeconds = 0,
)
