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
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.ui.semantics.selected
import com.podlistener.ui.podcast.PodcastSettingsDialog
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Podcasts
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import com.podlistener.playback.PlaybackPrefs
import com.podlistener.ui.common.EditTagsDialog

@Composable
fun SubscriptionsRoute(
    viewModel: SubscriptionsViewModel,
    snackbarHostState: SnackbarHostState,
    onOpenFeed: (Long) -> Unit,
    onOpenSettings: () -> Unit = {},
    onOpenSearch: () -> Unit = {},
    onOpenHistory: () -> Unit = {},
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
        state = state,
        snackbarHostState = snackbarHostState,
        onRefresh = viewModel::refreshAll,
        onAddClick = viewModel::showAddFeed,
        onOpenFeed = onOpenFeed,
        onFilter = viewModel::setFilter,
        onOpenSettings = onOpenSettings,
        onOpenSearch = onOpenSearch,
        onOpenHistory = onOpenHistory,
        selection = SelectionActions(
            toggle = viewModel::toggleSelected,
            selectAll = viewModel::selectAll,
            clear = viewModel::clearSelection,
            editTags = viewModel::editTagsOfSelected,
            settings = viewModel::openSettingsForSelected,
            unsubscribe = viewModel::unsubscribeSelected,
        ),
        onTagSettings = viewModel::openSettingsForTag,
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
    onOpenSettings: () -> Unit = {},
    onOpenSearch: () -> Unit = {},
    onOpenHistory: () -> Unit = {},
    selection: SelectionActions = SelectionActions(),
    onTagSettings: () -> Unit = {},
) {
    var confirmUnsubscribe by remember { mutableStateOf(false) }
    BackHandler(enabled = state.selecting) { selection.clear() }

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
                    IconButton(onClick = onOpenHistory) {
                        Icon(Icons.Filled.History, contentDescription = "History")
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Filled.Settings, contentDescription = "Settings")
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
            if (state.tags.isNotEmpty()) TagFilterRow(state, onFilter)
            if (state.loaded && state.feeds.isEmpty() && state.filter != SubscriptionFilter.All) {
                Text(
                    "No podcasts here.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(24.dp).testTag("filter_empty"),
                )
            } else if (state.loaded && state.feeds.isEmpty()) {
                EmptySubscriptions()
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 110.dp),
                    contentPadding = PaddingValues(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .testTag("subscriptions_grid"),
                ) {
                    items(state.feeds, key = { it.id }) { feed ->
                        FeedTileContent(
                            feed = feed,
                            selected = feed.id in state.selected,
                            onClick = { if (state.selecting) selection.toggle(feed.id) else onOpenFeed(feed.id) },
                            onLongClick = { selection.toggle(feed.id) },
                        )
                    }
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
private fun TagFilterRow(state: SubscriptionsUiState, onFilter: (SubscriptionFilter) -> Unit) {
    val chips = buildList {
        add(SubscriptionFilter.All to "All")
        state.tags.forEach { add(SubscriptionFilter.Tag(it.id) to it.name) }
        add(SubscriptionFilter.Untagged to "Untagged")
    }
    LazyRow(
        contentPadding = PaddingValues(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth().testTag("tag_filter_row"),
    ) {
        items(chips, key = { it.second + it.first.hashCode() }) { (filter, label) ->
            FilterChip(
                selected = state.filter == filter,
                onClick = { onFilter(filter) },
                label = { Text(label) },
                modifier = Modifier.testTag("filter_$label"),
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
private fun FeedTileContent(feed: FeedWithCounts, selected: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick, onLongClickLabel = "Select")
            .semantics { this.selected = selected }
            .testTag("feed_tile_${feed.id}"),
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
            // New episodes (the ones in the inbox), not everything unplayed.
            if (feed.newCount > 0) {
                Badge(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .semantics { contentDescription = "${feed.newCount} new" },
                ) { Text(feed.newCount.toString()) }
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
