package com.podlistener.ui.subscriptions

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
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
import com.podlistener.ui.common.EditTagsDialog

@Composable
fun SubscriptionsRoute(
    viewModel: SubscriptionsViewModel,
    snackbarHostState: SnackbarHostState,
    onOpenFeed: (Long) -> Unit,
    onOpenSettings: () -> Unit = {},
    onOpenSearch: () -> Unit = {},
    onOpenHistory: () -> Unit = {},
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val addFeed by viewModel.addFeed.collectAsStateWithLifecycle()
    val tagEditor by viewModel.tagEditor.state.collectAsStateWithLifecycle()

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
        onUnsubscribe = viewModel::unsubscribe,
        onFilter = viewModel::setFilter,
        onEditTags = { viewModel.tagEditor.open(it.id, it.title) },
        onOpenSettings = onOpenSettings,
        onOpenSearch = onOpenSearch,
        onOpenHistory = onOpenHistory,
    )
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
    onUnsubscribe: (Long) -> Unit,
    onFilter: (SubscriptionFilter) -> Unit = {},
    onEditTags: (FeedWithCounts) -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onOpenSearch: () -> Unit = {},
    onOpenHistory: () -> Unit = {},
) {
    var pendingUnsubscribe by remember { mutableStateOf<FeedWithCounts?>(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Subscriptions") },
                actions = {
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
            FloatingActionButton(onClick = onAddClick) {
                Icon(Icons.Filled.Add, contentDescription = "Add podcast")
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
                        FeedTile(
                            feed = feed,
                            onClick = { onOpenFeed(feed.id) },
                            onEditTags = { onEditTags(feed) },
                            onUnsubscribe = { pendingUnsubscribe = feed },
                        )
                    }
                }
            }
          }
        }
    }

    pendingUnsubscribe?.let { feed ->
        ConfirmUnsubscribeDialog(
            title = feed.title,
            onConfirm = {
                onUnsubscribe(feed.id)
                pendingUnsubscribe = null
            },
            onDismiss = { pendingUnsubscribe = null },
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

/** Tap opens the podcast; long-press offers tags and unsubscribing. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FeedTile(feed: FeedWithCounts, onClick: () -> Unit, onEditTags: () -> Unit, onUnsubscribe: () -> Unit) {
    var menuOpen by remember { mutableStateOf(false) }
    Box {
        FeedTileContent(feed, onClick, onLongClick = { menuOpen = true })
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            DropdownMenuItem(text = { Text("Edit tags") }, onClick = {
                menuOpen = false
                onEditTags()
            })
            DropdownMenuItem(text = { Text("Unsubscribe") }, onClick = {
                menuOpen = false
                onUnsubscribe()
            })
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FeedTileContent(feed: FeedWithCounts, onClick: () -> Unit, onLongClick: () -> Unit) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .testTag("feed_tile_${feed.id}"),
    ) {
        Box {
            Cover(
                url = feed.imageUrl,
                contentDescription = null,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(12.dp)),
            )
            if (feed.unplayedCount > 0) {
                Badge(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .semantics { contentDescription = "${feed.unplayedCount} unplayed" },
                ) { Text(feed.unplayedCount.toString()) }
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
