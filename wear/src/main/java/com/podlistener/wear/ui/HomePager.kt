package com.podlistener.wear.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.wear.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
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

/** Page 0: what's playing. Page 1: the active queue. */
@Composable
fun HomePager(state: WatchUiState, onOpenEpisode: (Long) -> Unit, onPickQueue: () -> Unit) {
    val pagerState = rememberPagerState(pageCount = { 2 })
    HorizontalPagerScaffold(pagerState = pagerState) {
        HorizontalPager(state = pagerState) { page ->
            AnimatedPage(pageIndex = page, pagerState = pagerState) {
                when (page) {
                    0 -> PlayerPage(state)
                    else -> QueuePage(state, onOpenEpisode, onPickQueue)
                }
            }
        }
    }
}

@Composable
fun PlayerPage(state: WatchUiState) {
    ScreenScaffold {
        Box(Modifier.fillMaxSize().testTag("player"), contentAlignment = Alignment.Center) {
            val episode = state.current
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
            if (episode.duration > 0) {
                CircularProgressIndicator(
                    progress = { (episode.position.toFloat() / episode.duration).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxSize().padding(4.dp),
                )
            }
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    episode.podcastTitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    episode.title,
                    style = MaterialTheme.typography.titleMedium,
                    textAlign = TextAlign.Center,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("player_title"),
                )
                Text(
                    formatRemaining(episode.duration, episode.position),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
fun QueuePage(state: WatchUiState, onOpenEpisode: (Long) -> Unit, onPickQueue: () -> Unit) {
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
                        onClick = onPickQueue,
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
                Button(
                    onClick = { onOpenEpisode(e.id) },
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
                    modifier = Modifier.fillMaxWidth().testTag("queue_item_${e.id}"),
                )
            }
        }
    }
}
