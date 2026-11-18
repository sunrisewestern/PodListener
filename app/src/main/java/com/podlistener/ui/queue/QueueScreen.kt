package com.podlistener.ui.queue

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.data.db.EpisodeState
import com.podlistener.ui.common.AddToQueueDialog
import com.podlistener.ui.common.EpisodeCard
import com.podlistener.ui.common.ListEpisode
import com.podlistener.ui.common.MenuAction
import com.podlistener.settings.SwipeAction
import com.podlistener.ui.common.CollectMessages
import com.podlistener.ui.common.SwipeActionBox
import com.podlistener.ui.common.swipeSides
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

@Composable
fun QueueRoute(
    viewModel: QueueViewModel,
    snackbarHostState: SnackbarHostState,
    onPlay: (Long) -> Unit,
    onPause: () -> Unit,
    onOpenEpisode: (Long) -> Unit = {},
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val picker by viewModel.picker.state.collectAsStateWithLifecycle()
    CollectMessages(viewModel.messages, snackbarHostState)

    QueueScreen(
        state = state,
        snackbarHostState = snackbarHostState,
        onSelect = viewModel::select,
        onCreate = { viewModel.createQueue(it) },
        onRename = { viewModel.renameSelected(it) },
        onDelete = { viewModel.deleteSelected() },
        onPlayPause = { id ->
            val playing = state.playing
            if (playing?.episodeId == id && playing.isPlaying) onPause() else onPlay(id)
        },
        onSwipe = viewModel::onSwipe,
        onReorder = { viewModel.reorder(it) },
        onOpenEpisode = onOpenEpisode,
        actionsFor = { episode ->
            listOf(
                MenuAction("Move to top") { viewModel.moveToTop(episode.id) },
                MenuAction("Move to bottom") { viewModel.moveToBottom(episode.id) },
                MenuAction("Add to queue…") { viewModel.picker.open(episode.id) },
                viewModel.downloads.menuAction(episode.id, episode.downloadState),
                MenuAction("Mark played") { viewModel.markPlayed(episode.id) },
                MenuAction("Remove from queue") { viewModel.remove(episode.id) },
            )
        },
    )
    picker?.let { AddToQueueDialog(it, onToggle = viewModel.picker::toggle, onDismiss = viewModel.picker::close) }
}

private enum class NameDialog { Create, Rename }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueScreen(
    state: QueueUiState,
    snackbarHostState: SnackbarHostState,
    onSelect: (Long) -> Unit,
    onCreate: (String) -> Unit,
    onRename: (String) -> Unit,
    onDelete: () -> Unit,
    onPlayPause: (Long) -> Unit,
    onSwipe: (ListEpisode, SwipeAction, Long) -> Unit,
    onReorder: (List<Long>) -> Unit,
    actionsFor: (ListEpisode) -> List<MenuAction>,
    onOpenEpisode: (Long) -> Unit = {},
) {
    var nameDialog by remember { mutableStateOf<NameDialog?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Queue") },
                actions = {
                    IconButton(onClick = { nameDialog = NameDialog.Create }) {
                        Icon(Icons.AutoMirrored.Filled.PlaylistAdd, contentDescription = "New queue")
                    }
                    Box {
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(Icons.Filled.MoreVert, contentDescription = "Queue options")
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text("Rename queue") },
                                onClick = {
                                    menuOpen = false
                                    nameDialog = NameDialog.Rename
                                },
                            )
                            if (state.selectedId != DEFAULT_QUEUE_ID) {
                                DropdownMenuItem(
                                    text = { Text("Delete queue") },
                                    onClick = {
                                        menuOpen = false
                                        confirmDelete = true
                                    },
                                )
                            }
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                items(state.queues, key = { it.id }) { queue ->
                    FilterChip(
                        selected = queue.id == state.selectedId,
                        onClick = { onSelect(queue.id) },
                        label = { Text("${queue.name} · ${queue.size}") },
                        modifier = Modifier.testTag("queue_tab_${queue.id}"),
                    )
                }
            }
            if (state.loaded && state.episodes.isEmpty()) {
                EmptyQueue(state.selected?.name.orEmpty())
            } else {
                ReorderableEpisodeList(state, onPlayPause, onSwipe, onReorder, actionsFor, onOpenEpisode)
            }
        }
    }

    when (nameDialog) {
        NameDialog.Create -> NameQueueDialog(
            title = "New queue",
            initial = "",
            confirmLabel = "Create",
            onConfirm = {
                nameDialog = null
                onCreate(it)
            },
            onDismiss = { nameDialog = null },
        )
        NameDialog.Rename -> NameQueueDialog(
            title = "Rename queue",
            initial = state.selected?.name.orEmpty(),
            confirmLabel = "Rename",
            onConfirm = {
                nameDialog = null
                onRename(it)
            },
            onDismiss = { nameDialog = null },
        )
        null -> Unit
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete queue?") },
            text = { Text("\"${state.selected?.name.orEmpty()}\" will be deleted. Its episodes stay in your subscriptions.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    onDelete()
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ReorderableEpisodeList(
    state: QueueUiState,
    onPlayPause: (Long) -> Unit,
    onSwipe: (ListEpisode, SwipeAction, Long) -> Unit,
    onReorder: (List<Long>) -> Unit,
    actionsFor: (ListEpisode) -> List<MenuAction>,
    onOpenEpisode: (Long) -> Unit,
) {
    // Dragging works on a local copy; the new order is saved once the drag ends.
    var local by remember { mutableStateOf(state.episodes) }
    val listState = rememberLazyListState()
    val reorderState = rememberReorderableLazyListState(listState) { from, to ->
        local = local.toMutableList().apply { add(to.index, removeAt(from.index)) }
    }
    val dragging = reorderState.isAnyItemDragging
    // Take updates from the database (progress, removals) except mid-drag.
    LaunchedEffect(state.episodes) {
        if (!dragging) local = state.episodes
    }
    LaunchedEffect(dragging) {
        if (!dragging && local.map { it.id } != state.episodes.map { it.id }) onReorder(local.map { it.id })
    }

    LazyColumn(state = listState, modifier = Modifier.fillMaxSize().testTag("queue_list")) {
        items(local, key = { it.id }) { episode ->
            ReorderableItem(reorderState, key = episode.id) { isDragging ->
                val (right, left) = swipeSides(
                    state.swipe,
                    episode.state,
                    episode.downloadState,
                    removesRow = { it == SwipeAction.REMOVE || (it == SwipeAction.TOGGLE_PLAYED && episode.state != EpisodeState.PLAYED) },
                    handle = { action, queueId -> onSwipe(episode, action, queueId) },
                )
                SwipeActionBox(right, left) {
                    EpisodeCard(
                        episode = episode,
                        isPlaying = state.playing?.episodeId == episode.id && state.playing.isPlaying,
                        onPlayPause = { onPlayPause(episode.id) },
                        actions = actionsFor(episode),
                        onClick = { onOpenEpisode(episode.id) },
                        modifier = Modifier
                            .shadow(if (isDragging) 8.dp else 0.dp)
                            .background(MaterialTheme.colorScheme.surface)
                            .testTag("queue_item_${episode.id}"),
                        leading = {
                            IconButton(onClick = {}, modifier = Modifier.draggableHandle()) {
                                Icon(Icons.Filled.DragHandle, contentDescription = "Reorder")
                            }
                        },
                    )
                }
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun EmptyQueue(name: String) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("$name is empty", style = MaterialTheme.typography.titleMedium, modifier = Modifier.testTag("queue_empty"))
        Text(
            "Use an episode's ⋮ menu → \"Add to queue…\" or \"Play next\".",
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun NameQueueDialog(
    title: String,
    initial: String,
    confirmLabel: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Name") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (name.isNotBlank()) onConfirm(name) }),
                modifier = Modifier.fillMaxWidth().testTag("queue_name_field"),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(name) }, enabled = name.isNotBlank()) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
