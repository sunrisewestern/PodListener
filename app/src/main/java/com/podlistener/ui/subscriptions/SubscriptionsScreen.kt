package com.podlistener.ui.subscriptions

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.SyncDisabled
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.semantics.selected
import com.podlistener.ui.podcast.PodcastSettingsDialog
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.filled.Error
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.Check
import com.podlistener.settings.SubscriptionSort
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Podcasts
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.podlistener.data.SubscriptionFilter
import com.podlistener.data.db.FeedWithCounts
import com.podlistener.data.db.TagEntity
import com.podlistener.playback.PlaybackPrefs
import com.podlistener.ui.common.EditTagsDialog
import com.podlistener.ui.common.SyncPagerWithSelection
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

@Composable
fun SubscriptionsRoute(
    viewModel: SubscriptionsViewModel,
    snackbarHostState: SnackbarHostState,
    onOpenFeed: (Long) -> Unit,
    onOpenSearch: () -> Unit = {},
    availableSpeeds: List<Float> = PlaybackPrefs.SPEEDS,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val addFeed by viewModel.addFeed.collectAsStateWithLifecycle()
    val tagEditor by viewModel.tagEditor.state.collectAsStateWithLifecycle()
    val bulkSettings by viewModel.bulkSettings.collectAsStateWithLifecycle()

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is SubscriptionsEvent.OpenFeed -> onOpenFeed(event.feedId)
                is SubscriptionsEvent.Message -> snackbarHostState.showSnackbar(event.text)
            }
        }
    }

    SubscriptionsScreen(
        feedsFor = viewModel::feedsFor,
        state = state,
        snackbarHostState = snackbarHostState,
        onRefresh = viewModel::refreshAll,
        onAddClick = viewModel::showAddFeed,
        onOpenFeed = onOpenFeed,
        onFilter = viewModel::setFilter,
        onReorderTags = viewModel::reorderTags,
        onOpenSearch = onOpenSearch,
        selection = SelectionActions(
            toggle = viewModel::toggleSelected,
            selectAll = viewModel::selectAll,
            clear = viewModel::clearSelection,
            editTags = viewModel::editTagsOfSelected,
            settings = viewModel::openSettingsForSelected,
            unsubscribe = viewModel::unsubscribeSelected,
        ),
        onTagSettings = viewModel::openSettingsForTag,
        onSort = viewModel::setSort,
    )
    bulkSettings?.let {
        PodcastSettingsDialog(
            title = it.title,
            note = it.note,
            initial = it.initial,
            onSave = viewModel::saveBulkSettings,
            onDismiss = viewModel::dismissBulkSettings,
            availableSpeeds = availableSpeeds,
        )
    }
    tagEditor?.let {
        EditTagsDialog(it, onSave = viewModel.tagEditor::save, onDismiss = viewModel.tagEditor::close)
    }
    if (addFeed.visible) {
        AddFeedDialog(
            state = addFeed,
            onUrlChange = viewModel::onUrlChange,
            onSubscribe = viewModel::subscribe,
            onDismiss = viewModel::dismissAddFeed,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SubscriptionsScreen(
    state: SubscriptionsUiState,
    snackbarHostState: SnackbarHostState,
    onRefresh: () -> Unit,
    onAddClick: () -> Unit,
    onOpenFeed: (Long) -> Unit,
    onFilter: (SubscriptionFilter) -> Unit = {},
    onReorderTags: (List<Long>) -> Unit = {},
    onOpenSearch: () -> Unit = {},
    selection: SelectionActions = SelectionActions(),
    onTagSettings: () -> Unit = {},
    onSort: (SubscriptionSort) -> Unit = {},
    /** A tag group's podcasts, for the pages next to the selected one. */
    feedsFor: (SubscriptionFilter) -> Flow<List<FeedWithCounts>> = { flowOf(emptyList()) },
) {
    var confirmUnsubscribe by remember { mutableStateOf(false) }
    BackHandler(enabled = state.selecting) { selection.clear() }

    // One page per tag group, in chip order: All, each tag, Untagged.
    val pages = remember(state.tags) { subscriptionPages(state.tags) }
    val pageIndex = pages.indexOf(state.filter)
    val pagerState = rememberPagerState(initialPage = pageIndex.coerceAtLeast(0)) { pages.size }
    SyncPagerWithSelection(pagerState, pageIndex) { page -> pages.getOrNull(page)?.let(onFilter) }

    Scaffold(
        topBar = {
            if (state.selecting) {
                SelectionTopBar(state, selection, onUnsubscribe = { confirmUnsubscribe = true })
            } else TopAppBar(
                title = { Text("Subscriptions") },
                actions = {
                    state.filterTag?.let { tag ->
                        IconButton(onClick = onTagSettings, modifier = Modifier.testTag("tag_settings")) {
                            Icon(Icons.Filled.Tune, contentDescription = "Settings for ${tag.name}")
                        }
                    }
                    IconButton(onClick = onOpenSearch) {
                        Icon(Icons.Filled.Search, contentDescription = "Search")
                    }
                    Box {
                        var sortMenuOpen by remember { mutableStateOf(false) }
                        IconButton(onClick = { sortMenuOpen = true }, modifier = Modifier.testTag("subscriptions_sort")) {
                            Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = "Sort podcasts")
                        }
                        DropdownMenu(expanded = sortMenuOpen, onDismissRequest = { sortMenuOpen = false }) {
                            SubscriptionSort.entries.forEach { option ->
                                DropdownMenuItem(
                                    text = { Text(option.label) },
                                    leadingIcon = {
                                        if (option == state.sort) Icon(Icons.Filled.Check, contentDescription = "Selected")
                                    },
                                    onClick = {
                                        sortMenuOpen = false
                                        onSort(option)
                                    },
                                    modifier = Modifier.testTag("subscriptions_sort_${option.name}"),
                                )
                            }
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        floatingActionButton = {
            if (!state.selecting) {
                FloatingActionButton(onClick = onAddClick) {
                    Icon(Icons.Filled.Add, contentDescription = "Add podcast")
                }
            }
        },
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = state.refreshing,
            onRefresh = onRefresh,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .testTag("subscriptions_refresh"),
        ) {
          Column(Modifier.fillMaxSize()) {
            if (state.tags.isNotEmpty()) {
                TagFilterRow(state, onFilter, onReorderTags)
            }
            if (state.tags.isEmpty()) {
                SubscriptionPage(state, SubscriptionFilter.All, feedsFor, selection, onOpenFeed)
            } else {
                HorizontalPager(
                    state = pagerState,
                    key = { page -> pages.getOrNull(page).toString() },
                    beyondViewportPageCount = 1,
                    // Selecting podcasts is about this page; don't slide away mid-selection.
                    userScrollEnabled = !state.selecting,
                    modifier = Modifier.fillMaxSize().testTag("subscriptions_pager"),
                ) { page ->
                    SubscriptionPage(state, pages.getOrNull(page) ?: SubscriptionFilter.All, feedsFor, selection, onOpenFeed)
                }
            }
          }
        }
    }

    if (confirmUnsubscribe && state.selecting) {
        val chosen = state.feeds.filter { it.id in state.selected }
        AlertDialog(
            onDismissRequest = { confirmUnsubscribe = false },
            title = { Text("Unsubscribe?") },
            text = {
                Text(
                    if (chosen.size == 1) {
                        "Remove \"${chosen[0].title}\" and all its episodes?"
                    } else {
                        "Remove these ${chosen.size} podcasts and all their episodes?"
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmUnsubscribe = false
                    selection.unsubscribe()
                }) { Text("Unsubscribe") }
            },
            dismissButton = { TextButton(onClick = { confirmUnsubscribe = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun TagFilterRow(
    state: SubscriptionsUiState,
    onFilter: (SubscriptionFilter) -> Unit,
    onReorderTags: (List<Long>) -> Unit,
) {
    var localTags by remember { mutableStateOf(state.tags) }
    var movedTagDuringDrag by remember { mutableStateOf(false) }
    var longPressActive by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val tagListState = rememberLazyListState()
    val tagReorderState = rememberReorderableLazyListState(tagListState) { from, to ->
        // Item 0 is the fixed "All" chip; translate LazyRow indices into localTags indices.
        val fromIdx = from.index - 1
        val toIdx = (to.index - 1).coerceIn(0, localTags.lastIndex)
        if (fromIdx in localTags.indices && fromIdx != toIdx) {
            movedTagDuringDrag = true
            localTags = localTags.toMutableList().apply { add(toIdx, removeAt(fromIdx)) }
        }
    }
    val tagDragging = tagReorderState.isAnyItemDragging

    LaunchedEffect(state.tags) {
        if (!tagDragging) localTags = state.tags
    }
    // Swiping pages moves the selection: keep its chip in view (item 0 is "All").
    LaunchedEffect(state.filter) {
        val index = when (val f = state.filter) {
            SubscriptionFilter.All -> 0
            SubscriptionFilter.Untagged -> localTags.size + 1
            is SubscriptionFilter.Tag -> localTags.indexOfFirst { it.id == f.tagId } + 1
        }
        if (index >= 0 && !tagDragging) tagListState.animateScrollToItem(index)
    }

    LazyRow(
        state = tagListState,
        contentPadding = PaddingValues(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("tag_filter_row"),
    ) {
        item(key = "all") {
            FilterChip(
                selected = state.filter == SubscriptionFilter.All,
                onClick = { onFilter(SubscriptionFilter.All) },
                label = { Text("All") },
                modifier = Modifier.testTag("filter_All"),
            )
        }
        items(localTags, key = { "tag_${it.id}" }) { tag ->
            ReorderableItem(tagReorderState, key = "tag_${tag.id}") { isDragging ->
                FilterChip(
                    selected = state.filter == SubscriptionFilter.Tag(tag.id),
                    onClick = { if (!longPressActive) onFilter(SubscriptionFilter.Tag(tag.id)) },
                    label = { Text(tag.name) },
                    modifier = Modifier
                        .shadow(if (isDragging) 6.dp else 0.dp)
                        .longPressDraggableHandle(
                            onDragStarted = {
                                longPressActive = true
                                movedTagDuringDrag = false
                            },
                            onDragStopped = {
                                val reordered = movedTagDuringDrag ||
                                    localTags.map { it.id } != state.tags.map { it.id }
                                if (reordered) {
                                    onReorderTags(localTags.map { it.id })
                                }
                                movedTagDuringDrag = false
                                scope.launch { longPressActive = false }
                            },
                        )
                        .testTag("filter_${tag.name}"),
                )
            }
        }
        item(key = "untagged") {
            FilterChip(
                selected = state.filter == SubscriptionFilter.Untagged,
                onClick = { onFilter(SubscriptionFilter.Untagged) },
                label = { Text("Untagged") },
                modifier = Modifier.testTag("filter_Untagged"),
            )
        }
    }
}

/** What the selection top bar can do. */
data class SelectionActions(
    val toggle: (Long) -> Unit = {},
    val selectAll: () -> Unit = {},
    val clear: () -> Unit = {},
    val editTags: () -> Unit = {},
    val settings: () -> Unit = {},
    val unsubscribe: () -> Unit = {},
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SelectionTopBar(state: SubscriptionsUiState, actions: SelectionActions, onUnsubscribe: () -> Unit) {
    TopAppBar(
        title = { Text("${state.selected.size} selected", modifier = Modifier.testTag("selection_count")) },
        navigationIcon = {
            IconButton(onClick = actions.clear) { Icon(Icons.Filled.Close, contentDescription = "Cancel selection") }
        },
        actions = {
            if (state.selected.size < state.feeds.size) {
                IconButton(onClick = actions.selectAll) { Icon(Icons.Filled.SelectAll, contentDescription = "Select all") }
            }
            IconButton(onClick = actions.editTags) {
                Icon(Icons.AutoMirrored.Filled.Label, contentDescription = "Edit tags")
            }
            IconButton(onClick = actions.settings) { Icon(Icons.Filled.Tune, contentDescription = "Podcast settings") }
            IconButton(onClick = onUnsubscribe) { Icon(Icons.Filled.Delete, contentDescription = "Unsubscribe") }
        },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    )
}

/** Tap opens the podcast (or toggles it while selecting); long-press starts selecting. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FeedTileContent(
    feed: FeedWithCounts,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
    tagSuffix: String = "",
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick, onLongClickLabel = "Select")
            .semantics { this.selected = selected }
            .testTag("feed_tile_${feed.id}$tagSuffix"),
    ) {
        Box {
            Cover(
                url = feed.imageUrl,
                contentDescription = null,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .then(
                        if (selected) {
                            Modifier.border(3.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(12.dp))
                        } else {
                            Modifier
                        },
                    ),
            )
            if (selected) {
                Box(
                    Modifier
                        .matchParentSize()
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
                )
                Icon(
                    Icons.Filled.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(6.dp)
                        .background(MaterialTheme.colorScheme.surface, CircleShape),
                )
            }
            if (!feed.keepUpdated) {
                NotUpdatedBadge(
                    Modifier.align(Alignment.BottomEnd).padding(6.dp).testTag("feed_not_updated_${feed.id}$tagSuffix"),
                )
            }
            Row(
                modifier = Modifier.align(Alignment.TopEnd).padding(6.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // New episodes (the ones in the inbox), not everything unplayed.
                if (feed.newCount > 0) {
                    Badge(
                        modifier = Modifier.semantics { contentDescription = "${feed.newCount} new" },
                    ) { Text(feed.newCount.toString()) }
                }
                if (feed.lastRefreshError != null) {
                    RefreshErrorBadge(Modifier.testTag("feed_refresh_error_${feed.id}$tagSuffix"))
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = feed.title,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 2.dp),
        )
    }
}

/** Exclamation mark shown on a podcast's artwork while its last refresh failed. */
@Composable
fun RefreshErrorBadge(modifier: Modifier = Modifier) {
    Icon(
        Icons.Filled.Error,
        contentDescription = "Last refresh failed",
        tint = MaterialTheme.colorScheme.error,
        modifier = modifier
            .size(22.dp)
            .background(MaterialTheme.colorScheme.surface, CircleShape),
    )
}

/** Crossed-out sync arrows shown on a podcast's artwork while its "Keep updated" setting is off. */
@Composable
fun NotUpdatedBadge(modifier: Modifier = Modifier) {
    Icon(
        Icons.Filled.SyncDisabled,
        contentDescription = "Not kept updated",
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier
            .size(22.dp)
            .background(MaterialTheme.colorScheme.surface, CircleShape)
            .padding(3.dp),
    )
}

@Composable
fun Cover(url: String?, contentDescription: String?, modifier: Modifier = Modifier) {
    Box(modifier.background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        Icon(
            Icons.Filled.Podcasts,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (url != null) {
            AsyncImage(
                model = url,
                contentDescription = contentDescription,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
private fun EmptySubscriptions() {
    // A scrollable-free column still lets PullToRefreshBox show; there's nothing to refresh anyway.
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            Icons.Filled.Podcasts,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.height(48.dp),
        )
        Spacer(Modifier.height(12.dp))
        Text("No subscriptions yet", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            "Tap + and paste a podcast's RSS feed URL.",
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
fun AddFeedDialog(
    state: AddFeedState,
    onUrlChange: (String) -> Unit,
    onSubscribe: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add podcast") },
        text = {
            Column {
                OutlinedTextField(
                    value = state.url,
                    onValueChange = onUrlChange,
                    label = { Text("Feed URL") },
                    placeholder = { Text("https://example.com/feed.xml") },
                    singleLine = true,
                    enabled = !state.busy,
                    isError = state.error != null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { onSubscribe() }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("feed_url_field"),
                )
                if (state.error != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        state.error,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag("add_feed_error"),
                    )
                }
            }
        },
        confirmButton = {
            if (state.busy) {
                CircularProgressIndicator(modifier = Modifier.padding(8.dp).height(24.dp))
            } else {
                TextButton(onClick = onSubscribe, enabled = state.url.isNotBlank()) { Text("Subscribe") }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !state.busy) { Text("Cancel") }
        },
    )
}

@Composable
fun ConfirmUnsubscribeDialog(title: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Unsubscribe?") },
        text = { Text("Remove \"$title\" and all its episodes?") },
        confirmButton = { TextButton(onClick = onConfirm) { Text("Unsubscribe") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Tag groups in chip order: All, each tag, Untagged. */
internal fun subscriptionPages(tags: List<TagEntity>): List<SubscriptionFilter> =
    listOf<SubscriptionFilter>(SubscriptionFilter.All) +
        tags.map { SubscriptionFilter.Tag(it.id) } +
        SubscriptionFilter.Untagged

/** One tag group's podcasts. The selected group shows the screen state; its neighbours load their own. */
@Composable
private fun SubscriptionPage(
    state: SubscriptionsUiState,
    filter: SubscriptionFilter,
    feedsFor: (SubscriptionFilter) -> Flow<List<FeedWithCounts>>,
    selection: SelectionActions,
    onOpenFeed: (Long) -> Unit,
) {
    val current = filter == state.filter
    val own by remember(filter) { feedsFor(filter) }.collectAsStateWithLifecycle(initialValue = null)
    val feeds = if (current) state.feeds else own.orEmpty()
    val loaded = if (current) state.loaded else own != null
    if (loaded && feeds.isEmpty() && filter != SubscriptionFilter.All) {
        Text(
            "No podcasts here.",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(24.dp).testTag(if (current) "filter_empty" else "filter_empty_other"),
        )
    } else if (loaded && feeds.isEmpty()) {
        EmptySubscriptions()
    } else {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 110.dp),
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxSize()
                // Neighbouring pages get their own tags, so these always mean the page on screen.
                .testTag(if (current) "subscriptions_grid" else "subscriptions_grid_other"),
        ) {
            items(feeds, key = { it.id }) { feed ->
                FeedTileContent(
                    feed = feed,
                    selected = current && feed.id in state.selected,
                    onClick = { if (current && state.selecting) selection.toggle(feed.id) else onOpenFeed(feed.id) },
                    onLongClick = { if (current) selection.toggle(feed.id) },
                    modifier = Modifier.animateItem(),
                    tagSuffix = if (current) "" else "_other",
                )
            }
        }
    }
}
