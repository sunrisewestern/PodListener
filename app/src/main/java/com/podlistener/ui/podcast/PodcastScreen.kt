package com.podlistener.ui.podcast

import com.podlistener.ui.common.Sharing
import androidx.compose.ui.platform.LocalContext
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.podlistener.ui.common.CollectMessages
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
import com.podlistener.ui.subscriptions.NotUpdatedBadge
import com.podlistener.ui.subscriptions.RefreshErrorBadge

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
    CollectMessages(viewModel.messages, snackbarHostState)
    // The feed is gone (unsubscribed here or elsewhere): leave the screen, exactly once.
    val feedGone = state.loaded && state.header == null
    LaunchedEffect(feedGone) {
        if (feedGone) onBack()
    }
    val context = LocalContext.current
    PodcastScreen(
        state = state,
        snackbarHostState = snackbarHostState,
        onBack = onBack,
        onRefresh = viewModel::refresh,
        onTogglePlayed = { item -> viewModel.setPlayed(item.id, item.state != EpisodeState.PLAYED) },
        onResetPosition = { item -> viewModel.resetPosition(item.id) },
        onUnsubscribe = viewModel::unsubscribe,
        onOpenEpisode = { onOpenEpisode(it.id) },
        onOpenSettings = { showSettings = true },
        onEditTags = { state.header?.let { h -> viewModel.tagEditor.open(viewModel.feedId, h.title) } },
        onShare = { feed?.let { f -> Sharing.share(context, f.title, Sharing.podcastText(f)) } },
        onCopyLink = { feed?.let { f -> Sharing.copy(context, f.title, Sharing.podcastLink(f)) } },
        onCopyFeedUrl = feed?.takeIf { Sharing.podcastLink(it) != it.url }?.let { f ->
            { Sharing.copy(context, f.title, f.url) }
        },
        downloadAction = { viewModel.downloads.menuAction(it.id, it.downloadState) },
        onAddToQueue = { item, queueId -> viewModel.addToQueue(item.id, queueId) },
        onRemoveFromInbox = { viewModel.removeFromInbox(it.id) },
        onSwipe = viewModel::onSwipe,
        onSort = viewModel::setSort,
        onFilter = viewModel::setFilter,
        onResetFilter = viewModel::resetFilter,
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
    onRemoveFromInbox: (EpisodeItem) -> Unit = {},
    downloadAction: (EpisodeItem) -> MenuAction? = { null },
    onResetPosition: (EpisodeItem) -> Unit = {},
    onEditTags: () -> Unit = {},
    onOpenEpisode: (EpisodeItem) -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onSwipe: (EpisodeItem, SwipeAction, Long) -> Unit = { _, _, _ -> },
    onSort: (EpisodeSort) -> Unit = {},
    onFilter: (EpisodeFilter) -> Unit = {},
    onResetFilter: () -> Unit = {},
    onShare: () -> Unit = {},
    onCopyLink: () -> Unit = {},
    /** Only when the podcast has a website, so "Copy link" isn't already the feed. */
    onCopyFeedUrl: (() -> Unit)? = null,
) {
    var menuOpen by remember { mutableStateOf(false) }
    var topSortMenuOpen by remember { mutableStateOf(false) }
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
                    Box {
                        IconButton(
                            onClick = { topSortMenuOpen = true },
                            modifier = Modifier.testTag("top_bar_sort_button"),
                        ) {
                            Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = "Sort episodes")
                        }
                        SortDropdownMenu(
                            expanded = topSortMenuOpen,
                            selected = state.sort,
                            onSelect = onSort,
                            onDismiss = { topSortMenuOpen = false },
                        )
                    }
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
                            text = { Text("Share") },
                            onClick = {
                                menuOpen = false
                                onShare()
                            },
                            modifier = Modifier.testTag("podcast_menu_share"),
                        )
                        DropdownMenuItem(
                            text = { Text("Copy link") },
                            onClick = {
                                menuOpen = false
                                onCopyLink()
                            },
                            modifier = Modifier.testTag("podcast_menu_copy_link"),
                        )
                        if (onCopyFeedUrl != null) {
                            DropdownMenuItem(
                                text = { Text("Copy RSS feed URL") },
                                onClick = {
                                    menuOpen = false
                                    onCopyFeedUrl()
                                },
                                modifier = Modifier.testTag("podcast_menu_copy_feed_url"),
                            )
                        }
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
                item(key = "header") {
                    Header(
                        header = header,
                        visibleCount = state.episodes.size,
                        totalCount = state.totalEpisodeCount,
                        filtered = state.filter.isActive,
                        tags = state.tags,
                    )
                }
                item(key = "filter_sort_bar") {
                    FilterSortBar(
                        sort = state.sort,
                        filter = state.filter,
                        onSort = onSort,
                        onFilter = onFilter,
                        onResetFilter = onResetFilter,
                    )
                    HorizontalDivider()
                }
                if (state.filter.isActive && state.episodes.isEmpty()) {
                    item(key = "filter_empty") {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 24.dp, vertical = 32.dp)
                                .testTag("episode_filter_empty"),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                "No episodes match these filters.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(
                                onClick = onResetFilter,
                                modifier = Modifier.testTag("episode_filter_reset"),
                            ) {
                                Text("Reset filters")
                            }
                        }
                    }
                }
                items(state.episodes, key = { it.id }) { episode ->
                    // Rows glide into place when others are added, removed or reordered.
                    Column(Modifier.animateItem()) {
                        val (right, left) = swipeSides(
                            state.swipe,
                            episode.state,
                            episode.downloadState,
                            queues = state.queues,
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
                            actions = listOfNotNull(
                                downloadAction(episode),
                                MenuAction(if (episode.state == EpisodeState.PLAYED) "Mark unplayed" else "Mark played") {
                                    onTogglePlayed(episode)
                                },
                                if (episode.positionMs > 0 || episode.state == EpisodeState.PLAYED) {
                                    MenuAction("Reset playback position") { onResetPosition(episode) }
                                } else {
                                    null
                                },
                            ),
                        )
                        }
                        HorizontalDivider()
                    }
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
private fun Header(
    header: PodcastHeader,
    visibleCount: Int,
    totalCount: Int,
    filtered: Boolean,
    tags: List<String>,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box {
                Cover(
                    url = header.imageUrl,
                    contentDescription = "${header.title} cover",
                    modifier = Modifier.size(96.dp).clip(RoundedCornerShape(12.dp)),
                )
                Row(
                    modifier = Modifier.align(Alignment.TopEnd).padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    if (!header.keepUpdated) NotUpdatedBadge(Modifier.testTag("podcast_not_updated_badge"))
                    if (header.lastRefreshError != null) {
                        RefreshErrorBadge(Modifier.testTag("podcast_refresh_error_badge"))
                    }
                }
            }
            Spacer(Modifier.width(16.dp))
            Column {
                Text(header.title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.testTag("podcast_title"))
                header.author?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val countLabel = when {
                    filtered -> "$visibleCount of $totalCount episodes"
                    totalCount == 1 -> "1 episode"
                    else -> "$totalCount episodes"
                }
                Text(
                    countLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("podcast_episode_count"),
                )
                if (!header.keepUpdated) {
                    Text(
                        "Keep updated is off: new episodes show only when you refresh here",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("podcast_not_updated"),
                    )
                }
                header.lastRefreshError?.let {
                    Text(
                        "Last refresh failed: $it",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("podcast_refresh_error"),
                    )
                }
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
private fun SortDropdownMenu(
    expanded: Boolean,
    selected: EpisodeSort,
    onSelect: (EpisodeSort) -> Unit,
    onDismiss: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        EpisodeSort.entries.forEach { option ->
            DropdownMenuItem(
                text = { Text(option.label) },
                trailingIcon = if (option == selected) {
                    { Icon(Icons.Filled.Check, contentDescription = "Selected") }
                } else {
                    null
                },
                onClick = {
                    onDismiss()
                    onSelect(option)
                },
                modifier = Modifier.testTag("episode_sort_${option.name}"),
            )
        }
    }
}

@Composable
private fun FilterSortBar(
    sort: EpisodeSort,
    filter: EpisodeFilter,
    onSort: (EpisodeSort) -> Unit,
    onFilter: (EpisodeFilter) -> Unit,
    onResetFilter: () -> Unit,
) {
    var sortMenuOpen by remember { mutableStateOf(false) }
    LazyRow(
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().testTag("episode_filter_bar"),
    ) {
        item(key = "sort") {
            Box {
                FilterChip(
                    selected = sort != EpisodeSort.DATE_DESC,
                    onClick = { sortMenuOpen = true },
                    leadingIcon = {
                        Icon(
                            Icons.AutoMirrored.Filled.Sort,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    label = { Text(sort.label) },
                    modifier = Modifier.testTag("episode_sort_button"),
                )
                SortDropdownMenu(
                    expanded = sortMenuOpen,
                    selected = sort,
                    onSelect = onSort,
                    onDismiss = { sortMenuOpen = false },
                )
            }
        }
        item(key = "unplayed") {
            val selected = filter.played == PlayedFilter.UNPLAYED
            FilterChip(
                selected = selected,
                onClick = {
                    onFilter(filter.copy(played = if (selected) PlayedFilter.ALL else PlayedFilter.UNPLAYED))
                },
                label = { Text("Unplayed") },
                modifier = Modifier.testTag("episode_filter_unplayed"),
            )
        }
        item(key = "in_progress") {
            val selected = filter.played == PlayedFilter.IN_PROGRESS
            FilterChip(
                selected = selected,
                onClick = {
                    onFilter(filter.copy(played = if (selected) PlayedFilter.ALL else PlayedFilter.IN_PROGRESS))
                },
                label = { Text("In progress") },
                modifier = Modifier.testTag("episode_filter_in_progress"),
            )
        }
        item(key = "played") {
            val selected = filter.played == PlayedFilter.PLAYED
            FilterChip(
                selected = selected,
                onClick = {
                    onFilter(filter.copy(played = if (selected) PlayedFilter.ALL else PlayedFilter.PLAYED))
                },
                label = { Text("Played") },
                modifier = Modifier.testTag("episode_filter_played"),
            )
        }
        item(key = "downloaded") {
            FilterChip(
                selected = filter.downloadedOnly,
                onClick = { onFilter(filter.copy(downloadedOnly = !filter.downloadedOnly)) },
                label = { Text("Downloaded") },
                modifier = Modifier.testTag("episode_filter_downloaded"),
            )
        }
        item(key = "queued") {
            FilterChip(
                selected = filter.queuedOnly,
                onClick = { onFilter(filter.copy(queuedOnly = !filter.queuedOnly)) },
                label = { Text("Queued") },
                modifier = Modifier.testTag("episode_filter_queued"),
            )
        }
        if (filter.isActive) {
            item(key = "clear") {
                FilterChip(
                    selected = false,
                    onClick = onResetFilter,
                    leadingIcon = {
                        Icon(Icons.Filled.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                    },
                    label = { Text("Clear") },
                    modifier = Modifier.testTag("episode_filter_clear"),
                )
            }
        }
    }
}

@Composable
private fun EpisodeRow(
    episode: EpisodeItem,
    isPlaying: Boolean,
    onPlayPause: () -> Unit,
    actions: List<MenuAction>,
    addToQueue: AddToQueueMenu? = null,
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
                        .size(32.dp)
                        .testTag("remove_inbox_${episode.id}"),
                ) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "Remove from inbox",
                        modifier = Modifier.size(20.dp),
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
                    shareEpisodeId = episode.id,
                )
            }
        }
    }
}
