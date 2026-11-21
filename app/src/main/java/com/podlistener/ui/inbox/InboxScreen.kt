package com.podlistener.ui.inbox

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.podlistener.ui.common.AddToQueueMenu
import com.podlistener.ui.common.EpisodeCard
import com.podlistener.ui.common.ListEpisode
import com.podlistener.ui.common.MenuAction
import com.podlistener.ui.common.CollectMessages
import com.podlistener.ui.common.SwipeActionBox
import com.podlistener.ui.common.swipeSides
import com.podlistener.settings.SwipeAction

@Composable
fun InboxRoute(
    viewModel: InboxViewModel,
    snackbarHostState: SnackbarHostState,
    onPlay: (Long) -> Unit,
    onPause: () -> Unit,
    onOpenEpisode: (Long) -> Unit = {},
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    CollectMessages(viewModel.messages, snackbarHostState)

    InboxScreen(
        state = state,
        snackbarHostState = snackbarHostState,
        onRefresh = viewModel::refreshAll,
        onPlayPause = { id ->
            val playing = state.playing
            if (playing?.episodeId == id && playing.isPlaying) onPause() else onPlay(id)
        },
        onSwipe = viewModel::onSwipe,
        onClearAll = { viewModel.clearAll() },
        onRemove = viewModel::remove,
        onOpenEpisode = onOpenEpisode,
        addToQueueFor = { episode ->
            AddToQueueMenu(state.queues) { queueId -> viewModel.addToQueue(episode.id, queueId) }
        },
        actionsFor = { episode ->
            listOf(
                viewModel.downloads.menuAction(episode.id, episode.downloadState),
                MenuAction("Mark played") { viewModel.markPlayed(episode.id) },
            )
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InboxScreen(
    state: InboxUiState,
    snackbarHostState: SnackbarHostState,
    onPlayPause: (Long) -> Unit,
    onSwipe: (ListEpisode, SwipeAction, Long) -> Unit,
    onClearAll: () -> Unit,
    onRemove: (Long) -> Unit,
    addToQueueFor: (ListEpisode) -> AddToQueueMenu,
    actionsFor: (ListEpisode) -> List<MenuAction>,
    onOpenEpisode: (Long) -> Unit = {},
    onRefresh: () -> Unit = {},
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Inbox") },
                actions = {
                    if (state.episodes.isNotEmpty()) TextButton(onClick = onClearAll) { Text("Clear all") }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = state.refreshing,
            onRefresh = onRefresh,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .testTag("inbox_refresh"),
        ) {
            if (state.loaded && state.episodes.isEmpty()) {
                EmptyInbox(Modifier)
            } else {
                LazyColumn(Modifier.fillMaxSize().testTag("inbox_list")) {
                    items(state.episodes, key = { it.id }) { episode ->
                        // Rows glide into place when others are added, removed or reordered.
                        Column(Modifier.animateItem()) {
                            val (right, left) = swipeSides(
                                state.swipe,
                                episode.state,
                                episode.downloadState,
                                queues = state.queues,
                                removesRow = { it != SwipeAction.DOWNLOAD && it != SwipeAction.NONE },
                                handle = { action, queueId -> onSwipe(episode, action, queueId) },
                            )
                            SwipeActionBox(right, left) {
                                EpisodeCard(
                                    episode = episode,
                                    isPlaying = state.playing?.episodeId == episode.id && state.playing.isPlaying,
                                    onPlayPause = { onPlayPause(episode.id) },
                                    actions = actionsFor(episode),
                                    addToQueue = addToQueueFor(episode),
                                    onRemoveFromInbox = { onRemove(episode.id) },
                                    onClick = { onOpenEpisode(episode.id) },
                                    modifier = Modifier
                                        .background(MaterialTheme.colorScheme.surface)
                                        .testTag("inbox_item_${episode.id}"),
                                )
                            }
                            HorizontalDivider()
                        }
                    }
                }
            }
        }
    }
}

/** Swipe either way to remove; the red-ish background says what will happen. */
@Composable
fun SwipeToRemove(label: String = "Remove", onRemove: () -> Unit, content: @Composable () -> Unit) {
    val dismissState = rememberSwipeToDismissBoxState(
        confirmValueChange = { value ->
            if (value != SwipeToDismissBoxValue.Settled) {
                onRemove()
                true
            } else {
                false
            }
        },
    )
    SwipeToDismissBox(
        state = dismissState,
        backgroundContent = {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.errorContainer)
                    .padding(horizontal = 24.dp),
                contentAlignment = if (dismissState.dismissDirection == SwipeToDismissBoxValue.StartToEnd) {
                    Alignment.CenterStart
                } else {
                    Alignment.CenterEnd
                },
            ) {
                Text(label, color = MaterialTheme.colorScheme.onErrorContainer)
            }
        },
    ) { content() }
}

@Composable
private fun EmptyInbox(modifier: Modifier) {
    Column(
        modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(Icons.Filled.Inbox, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(12.dp))
        Text("Inbox is empty", style = MaterialTheme.typography.titleMedium)
        Text(
            "New episodes from your subscriptions show up here.",
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
