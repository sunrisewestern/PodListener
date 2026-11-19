package com.podlistener.ui.podcast

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.podlistener.data.db.DownloadState
import com.podlistener.data.db.EpisodeState
import com.podlistener.playback.PlaybackPrefs
import com.podlistener.ui.common.AddToQueueMenu
import com.podlistener.ui.common.DownloadStatus
import com.podlistener.ui.common.EditTagsDialog
import com.podlistener.ui.common.EpisodeOptionsButton
import com.podlistener.ui.common.Format
import com.podlistener.ui.common.MenuAction
import com.podlistener.ui.common.SwipeActionBox
import com.podlistener.ui.common.swipeSides
import com.podlistener.settings.SwipeAction
import com.podlistener.ui.subscriptions.ConfirmUnsubscribeDialog
import com.podlistener.ui.subscriptions.Cover

@Composable
fun PodcastRoute(
    viewModel: PodcastViewModel,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    onPlay: (Long) -> Unit,
    onPause: () -> Unit,
    onOpenEpisode: (Long) -> Unit = {},
    availableSpeeds: List<Float> = PlaybackPrefs.SPEEDS,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val tagEditor by viewModel.tagEditor.state.collectAsStateWithLifecycle()
    val feed by viewModel.feed.collectAsStateWithLifecycle()
    var showSettings by remember { mutableStateOf(false) }
    if (showSettings) {
        feed?.let { f ->
            PodcastSettingsDialog(
                f,
                onSave = {
                    showSettings = false
                    viewModel.saveSettings(it)
                },
                onDismiss = { showSettings = false },
                availableSpeeds = availableSpeeds,
            )
        }
    }
    tagEditor?.let { EditTagsDialog(it, onSave = viewModel.tagEditor::save, onDismiss = viewModel.tagEditor::close) }
    LaunchedEffect(viewModel) {
        viewModel.messages.collect { snackbarHostState.showSnackbar(it) }
    }
    // The feed is gone (unsubscribed here or elsewhere): leave the screen, exactly once.
    val feedGone = state.loaded && state.header == null
    LaunchedEffect(feedGone) {
        if (feedGone) onBack()
    }
    PodcastScreen(
        state = state,
        snackbarHostState = snackbarHostState,
        onBack = onBack,
        onRefresh = viewModel::refresh,
        onTogglePlayed = { item -> viewModel.setPlayed(item.id, item.state != EpisodeState.PLAYED) },
        onUnsubscribe = viewModel::unsubscribe,
        onOpenEpisode = { onOpenEpisode(it.id) },
        onOpenSettings = { showSettings = true },
        onEditTags = { state.header?.let { h -> viewModel.tagEditor.open(viewModel.feedId, h.title) } },
        downloadAction = { viewModel.downloads.menuAction(it.id, it.downloadState) },
        onAddToQueue = { item, queueId -> viewModel.addToQueue(item.id, queueId) },
        onMoveToQueue = { item, queueId -> viewModel.moveToQueue(item.id, queueId) },
        onRemoveFromInbox = { viewModel.removeFromInbox(it.id) },
        onSwipe = viewModel::onSwipe,
        onPlayPause = { item ->
            val playing = state.playing
            if (playing?.episodeId == item.id && playing.isPlaying) onPause() else onPlay(item.id)
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PodcastScreen(
    state: PodcastUiState,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onTogglePlayed: (EpisodeItem) -> Unit,
    onUnsubscribe: () -> Unit,
    onPlayPause: (EpisodeItem) -> Unit = {},
    onAddToQueue: (EpisodeItem, Long) -> Unit = { _, _ -> },
    onMoveToQueue: (EpisodeItem, Long) -> Unit = { _, _ -> },
    onRemoveFromInbox: (EpisodeItem) -> Unit = {},
    downloadAction: (EpisodeItem) -> MenuAction? = { null },
    onEditTags: () -> Unit = {},
    onOpenEpisode: (EpisodeItem) -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onSwipe: (EpisodeItem, SwipeAction, Long) -> Unit = { _, _, _ -> },
) {
    var menuOpen by remember { mutableStateOf(false) }
    var confirmUnsubscribe by remember { mutableStateOf(false) }
    val header = state.header

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(header?.title.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Filled.MoreVert, contentDescription = "More options")
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("Refresh") },
                            onClick = {
                                menuOpen = false
                                onRefresh()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Podcast settings") },
                            onClick = {
                                menuOpen = false
                                onOpenSettings()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Edit tags") },
                            onClick = {
                                menuOpen = false
                                onEditTags()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("Unsubscribe") },
                            onClick = {
                                menuOpen = false
                                confirmUnsubscribe = true
                            },
                        )
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        if (!state.loaded || header == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            return@Scaffold
        }
        PullToRefreshBox(
            isRefreshing = state.refreshing,
            onRefresh = onRefresh,
            modifier = Modifier.fillMaxSize().padding(padding),
        ) {
            LazyColumn(Modifier.fillMaxSize().testTag("episode_list")) {
                item(key = "header") { Header(header, episodeCount = state.episodes.size, tags = state.tags) }
                items(state.episodes, key = { it.id }) { episode ->
                    val (right, left) = swipeSides(
                        state.swipe,
                        episode.state,
                        episode.downloadState,
                        removesRow = { false },
                        handle = { action, queueId -> onSwipe(episode, action, queueId) },
                    )
                    SwipeActionBox(right, left) {
                    EpisodeRow(
                        episode,
                        isPlaying = state.playing?.episodeId == episode.id && state.playing.isPlaying,
                        onOpen = { onOpenEpisode(episode) },
                        onPlayPause = { onPlayPause(episode) },
                        onRemoveFromInbox = if (episode.state == EpisodeState.NEW) ({ onRemoveFromInbox(episode) }) else null,
                        addToQueue = AddToQueueMenu(state.queues) { queueId -> onAddToQueue(episode, queueId) },
                        moveToQueue = AddToQueueMenu(state.queues) { queueId -> onMoveToQueue(episode, queueId) },
                        actions = listOfNotNull(
                            downloadAction(episode),
                            MenuAction(if (episode.state == EpisodeState.PLAYED) "Mark unplayed" else "Mark played") {
                                onTogglePlayed(episode)
                            },
                        ),
                    )
                    }
                    HorizontalDivider()
                }
            }
        }
    }

    if (confirmUnsubscribe && header != null) {
        ConfirmUnsubscribeDialog(
            title = header.title,
            onConfirm = {
                confirmUnsubscribe = false
                onUnsubscribe()
            },
            onDismiss = { confirmUnsubscribe = false },
        )
    }
}

@Composable
private fun Header(header: PodcastHeader, episodeCount: Int, tags: List<String>) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Cover(
                url = header.imageUrl,
                contentDescription = "${header.title} cover",
                modifier = Modifier.size(96.dp).clip(RoundedCornerShape(12.dp)),
            )
            Spacer(Modifier.width(16.dp))
            Column {
                Text(header.title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.testTag("podcast_title"))
                header.author?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(
                    if (episodeCount == 1) "1 episode" else "$episodeCount episodes",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (tags.isNotEmpty()) {
                    Text(
                        tags.joinToString(" · "),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("podcast_tags"),
                    )
                }
            }
        }
        if (header.description.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            Text(
                header.description,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = if (expanded) Int.MAX_VALUE else 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.animateContentSize().clickable { expanded = !expanded },
            )
        }
    }
    HorizontalDivider()
}

@Composable
private fun EpisodeRow(
    episode: EpisodeItem,
    isPlaying: Boolean,
    onPlayPause: () -> Unit,
    actions: List<MenuAction>,
    addToQueue: AddToQueueMenu? = null,
    moveToQueue: AddToQueueMenu? = null,
    onRemoveFromInbox: (() -> Unit)? = null,
    onOpen: () -> Unit,
) {
    var expanded by rememberSaveable(episode.id) { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }
    val played = episode.state == EpisodeState.PLAYED
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface)
            // Long-press opens the same menu as ⋮.
            .combinedClickable(onClick = onOpen, onLongClick = { menuOpen = true }, onLongClickLabel = "Episode options")
            .padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp)
            .testTag("episode_${episode.id}"),
        verticalAlignment = Alignment.Top,
    ) {
        Column(
            Modifier
                .weight(1f)
                .alpha(if (played) 0.6f else 1f)
                .animateContentSize(),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (played) {
                    Text(
                        "Played",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.Bold,
                    )
                }
                if (episode.state == EpisodeState.NEW) {
                    Text(
                        "NEW",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Text(
                    listOf(episode.date, episode.duration).filter { it.isNotEmpty() }.joinToString(" · "),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                episode.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = if (played) FontWeight.Normal else FontWeight.SemiBold,
                maxLines = if (expanded) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis,
            )
            val inProgress = !played && episode.positionMs > 0 && episode.durationMs > 0
            if (inProgress) {
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LinearProgressIndicator(
                        progress = { (episode.positionMs.toFloat() / episode.durationMs).coerceIn(0f, 1f) },
                        modifier = Modifier.width(80.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        Format.duration((episode.durationMs - episode.positionMs).coerceAtLeast(0)) + " left",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (episode.downloadState != DownloadState.NONE) {
                Spacer(Modifier.height(4.dp))
                DownloadStatus(episode.downloadState, episode.downloadProgress)
            }
            if (episode.notes.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    episode.notes,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = if (expanded) Int.MAX_VALUE else 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Column(horizontalAlignment = Alignment.End) {
            if (onRemoveFromInbox != null) {
                IconButton(
                    onClick = onRemoveFromInbox,
                    modifier = Modifier
                        .size(24.dp)
                        .testTag("remove_inbox_${episode.id}"),
                ) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "Remove from inbox",
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onPlayPause, modifier = Modifier.testTag("play_${episode.id}")) {
                    Icon(
                        if (isPlaying) Icons.Filled.PauseCircle else Icons.Filled.PlayCircle,
                        contentDescription = if (isPlaying) "Pause" else "Play",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
                EpisodeOptionsButton(
                    actions = actions,
                    expanded = menuOpen,
                    onExpandedChange = { menuOpen = it },
                    addToQueue = addToQueue,
                    moveToQueue = moveToQueue,
                )
            }
        }
    }
}
