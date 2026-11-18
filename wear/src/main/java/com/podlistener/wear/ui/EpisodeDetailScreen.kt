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
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import com.podlistener.wear.data.WatchEpisodeEntity
import kotlinx.coroutines.flow.Flow

/** Read-only for now; play, download and queue actions come in later milestones. */
@Composable
fun EpisodeDetailScreen(episodeFlow: Flow<WatchEpisodeEntity?>) {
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
        }
    }
}

private val LOADING = WatchEpisodeEntity(
    id = -1, title = "", podcastTitle = "", artworkUrl = null, mediaUrl = "", mediaType = null, duration = 0,
    pubDate = null, position = 0, lastPlayed = 0, state = "", stateUpdatedAt = 0, speed = null,
    skipIntroSeconds = 0, skipEndingSeconds = 0,
)
