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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DragHandle
import androidx.compose.material.icons.filled.History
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.data.db.EpisodeState
import com.podlistener.data.db.QueueEntity
import com.podlistener.data.db.QueueWithCount
import com.podlistener.settings.SwipeAction
import com.podlistener.ui.common.AddToQueueMenu
import com.podlistener.ui.common.CollectMessages
import com.podlistener.ui.common.EpisodeCard
import com.podlistener.ui.common.ListEpisode
import com.podlistener.ui.common.MenuAction
import com.podlistener.ui.common.SyncPagerWithSelection
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import com.podlistener.ui.common.SwipeActionBox
import com.podlistener.ui.common.swipeSides
import kotlinx.coroutines.launch
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState

@Composable
fun QueueRoute(
    viewModel: QueueViewModel,
    snackbarHostState: SnackbarHostState,
    onPlay: (Long) -> Unit,
    onPause: () -> Unit,
    onOpenEpisode: (Long) -> Unit = {},
    onOpenHistory: () -> Unit = {},
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    CollectMessages(viewModel.messages, snackbarHostState)

    val queueEntities = remember(state.queues) {
        state.queues.map { QueueEntity(id = it.id, name = it.name) }
    }

    QueueScreen(
        state = state,
        snackbarHostState = snackbarHostState,
        onRefresh = viewModel::refreshAll,
        episodesFor = viewModel::episodesFor,
        onSelect = viewModel::select,
        onCreate = viewModel::createQueue,
        onRename = viewModel::renameQueue,
        onDelete = viewModel::deleteQueue,
        onReorderQueues = viewModel::reorderQueues,
        onPlayPause = { id ->
            val playing = state.playing
            if (playing?.episodeId == id && playing.isPlaying) onPause() else onPlay(id)
        },
        onSwipe = viewModel::onSwipe,
        onReorder = viewModel::reorder,
        onOpenEpisode = onOpenEpisode,
        onOpenHistory = onOpenHistory,
        addToQueueFor = { episode ->
            AddToQueueMenu(queueEntities) { queueId -> viewModel.addToQueue(episode.id, queueId) }
        },
        actionsFor = { episode ->
            listOfNotNull(
                MenuAction("Move to top") { viewModel.moveToTop(episode.id) },
                MenuAction("Move to bottom") { viewModel.moveToBottom(episode.id) },
                viewModel.downloads.menuAction(episode.id, episode.downloadState),
                MenuAction("Mark played") { viewModel.markPlayed(episode.id) },
                if (episode.positionMs > 0 || episode.state == EpisodeState.PLAYED) {
                    MenuAction("Reset playback position") { viewModel.resetPosition(episode.id) }
                } else {
                    null
                },
                MenuAction("Remove from queue") { viewModel.remove(episode.id) },
            )
        },
    )
}

private enum class NameDialog { Create, Rename }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueScreen(
    state: QueueUiState,
    snackbarHostState: SnackbarHostState,
    onSelect: (Long) -> Unit,
    onCreate: (String) -> Unit,
    onRename: (Long, String) -> Unit,
    onDelete: (Long) -> Unit,
    onReorderQueues: (List<Long>) -> Unit = {},
    onPlayPause: (Long) -> Unit,
    onSwipe: (ListEpisode, SwipeAction, Long) -> Unit,
    onReorder: (List<Long>) -> Unit,
    actionsFor: (ListEpisode) -> List<MenuAction>,
    addToQueueFor: (ListEpisode) -> AddToQueueMenu? = { null },
    onOpenEpisode: (Long) -> Unit = {},
    onOpenHistory: () -> Unit = {},
    onRefresh: () -> Unit = {},
    /** A queue's episodes, for the pages next to the selected one. */
    episodesFor: (Long) -> Flow<List<ListEpisode>> = { flowOf(emptyList()) },
) {
    var nameDialog by remember { mutableStateOf<NameDialog?>(null) }
    var targetQueueForAction by remember { mutableStateOf<QueueWithCount?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var allQueueMenuOpen by remember { mutableStateOf(false) }

    // One page per queue, in chip order. A sideways drag the rows don't take (their swipe actions,
    // reordering) moves between queues.
    val queueIndex = state.queues.indexOfFirst { it.id == state.selectedId }
    val pagerState = rememberPagerState(initialPage = queueIndex.coerceAtLeast(0)) { state.queues.size.coerceAtLeast(1) }
    SyncPagerWithSelection(pagerState, queueIndex) { page -> state.queues.getOrNull(page)?.let { onSelect(it.id) } }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Queue") },
                actions = {
                    IconButton(onClick = onOpenHistory) {
                        Icon(Icons.Filled.History, contentDescription = "History")
                    }
                    Box {
                        IconButton(
                            onClick = { allQueueMenuOpen = true },
                            modifier = Modifier.testTag("all_queue_options"),
                        ) {
                            Icon(Icons.Filled.MoreVert, contentDescription = "Queue options")
                        }
                        DropdownMenu(
                            expanded = allQueueMenuOpen,
                            onDismissRequest = { allQueueMenuOpen = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text("Add queue") },
                                onClick = {
                                    allQueueMenuOpen = false
                                    nameDialog = NameDialog.Create
                                },
                                modifier = Modifier.testTag("menu_add_queue"),
                            )
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            QueueChipsRow(
                queues = state.queues,
                selectedId = state.selectedId,
                onSelect = onSelect,
                onReorderQueues = onReorderQueues,
                onRequestRename = { queue ->
                    targetQueueForAction = queue
                    nameDialog = NameDialog.Rename
                },
                onRequestDelete = { queue ->
                    targetQueueForAction = queue
                    confirmDelete = true
                },
            )
            PullToRefreshBox(
                isRefreshing = state.refreshing,
                onRefresh = onRefresh,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .testTag("queue_refresh"),
            ) {
                HorizontalPager(
                    state = pagerState,
                    key = { page -> state.queues.getOrNull(page)?.id ?: -1L },
                    // The neighbours are ready before they slide in.
                    beyondViewportPageCount = 1,
                    modifier = Modifier.fillMaxSize().testTag("queue_pager"),
                ) { page ->
                    val queue = state.queues.getOrNull(page)
                    QueuePage(
                        state = state,
                        queueId = queue?.id ?: state.selectedId,
                        queueName = queue?.name ?: state.selected?.name.orEmpty(),
                        episodesFor = episodesFor,
                        onPlayPause = onPlayPause,
                        onSwipe = onSwipe,
                        onReorder = onReorder,
                        actionsFor = actionsFor,
                        addToQueueFor = addToQueueFor,
                        onOpenEpisode = onOpenEpisode,
                    )
                }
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
        NameDialog.Rename -> {
            val target = targetQueueForAction ?: state.selected
            if (target != null) {
                NameQueueDialog(
                    title = "Rename queue",
                    initial = target.name,
                    confirmLabel = "Rename",
                    onConfirm = { newName ->
                        nameDialog = null
                        targetQueueForAction = null
                        onRename(target.id, newName)
                    },
                    onDismiss = {
                        nameDialog = null
                        targetQueueForAction = null
                    },
                )
            }
        }
        null -> Unit
    }
    if (confirmDelete) {
        val target = targetQueueForAction ?: state.selected
        if (target != null && target.id != DEFAULT_QUEUE_ID) {
            AlertDialog(
                onDismissRequest = {
                    confirmDelete = false
                    targetQueueForAction = null
                },
                title = { Text("Delete queue?") },
                text = { Text("\"${target.name}\" will be deleted. Its episodes stay in your subscriptions.") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmDelete = false
                        targetQueueForAction = null
                        onDelete(target.id)
                    }) { Text("Delete") }
                },
                dismissButton = {
                    TextButton(onClick = {
                        confirmDelete = false
                        targetQueueForAction = null
                    }) { Text("Cancel") }
                },
            )
        }
    }
}

@Composable
private fun QueueChipsRow(
    queues: List<QueueWithCount>,
    selectedId: Long,
    onSelect: (Long) -> Unit,
    onReorderQueues: (List<Long>) -> Unit,
    onRequestRename: (QueueWithCount) -> Unit,
    onRequestDelete: (QueueWithCount) -> Unit,
) {
    var localQueues by remember { mutableStateOf(queues) }
    var movedQueueDuringDrag by remember { mutableStateOf(false) }
    var longPressActive by remember { mutableStateOf(false) }
    var optionsQueueId by remember { mutableStateOf<Long?>(null) }
    val scope = rememberCoroutineScope()

    val queueListState = rememberLazyListState()
    val queueReorderState = rememberReorderableLazyListState(queueListState) { from, to ->
        movedQueueDuringDrag = true
        localQueues = localQueues.toMutableList().apply { add(to.index, removeAt(from.index)) }
    }
    val queueDragging = queueReorderState.isAnyItemDragging

    LaunchedEffect(queues) {
        if (!queueDragging) localQueues = queues
    }
    // Swiping pages moves the selection: keep its chip in view.
    LaunchedEffect(selectedId) {
        val index = localQueues.indexOfFirst { it.id == selectedId }
        if (index >= 0 && !queueDragging) queueListState.animateScrollToItem(index)
    }

    LazyRow(
        state = queueListState,
        contentPadding = PaddingValues(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth().testTag("queue_chips_row"),
    ) {
        items(localQueues, key = { it.id }) { queue ->
            ReorderableItem(queueReorderState, key = queue.id) { isDragging ->
                Box {
                    FilterChip(
                        selected = queue.id == selectedId,
                        onClick = { if (!longPressActive) onSelect(queue.id) },
                        label = { Text("${queue.name} · ${queue.size}") },
                        modifier = Modifier
                            .shadow(if (isDragging) 6.dp else 0.dp)
                            .longPressDraggableHandle(
                                onDragStarted = {
                                    longPressActive = true
                                    movedQueueDuringDrag = false
                                },
                                onDragStopped = {
                                    val reordered = movedQueueDuringDrag ||
                                        localQueues.map { it.id } != queues.map { it.id }
                                    if (reordered) {
                                        onReorderQueues(localQueues.map { it.id })
                                    } else {
                                        optionsQueueId = queue.id
                                    }
                                    movedQueueDuringDrag = false
                                    scope.launch { longPressActive = false }
                                },
                            )
                            .semantics {
                                onLongClick("Queue options") {
                                    optionsQueueId = queue.id
                                    true
                                }
                            }
                            .testTag("queue_tab_${queue.id}"),
                    )
                    DropdownMenu(
                        expanded = optionsQueueId == queue.id,
                        onDismissRequest = { optionsQueueId = null },
                        modifier = Modifier.testTag("queue_options_menu_${queue.id}"),
                    ) {
                        DropdownMenuItem(
                            text = { Text("Rename queue") },
                            onClick = {
                                optionsQueueId = null
                                onRequestRename(queue)
                            },
                        )
                        if (queue.id != DEFAULT_QUEUE_ID) {
                            DropdownMenuItem(
                                text = { Text("Delete queue") },
                                onClick = {
                                    optionsQueueId = null
                                    onRequestDelete(queue)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * One queue's page. The selected queue shows the screen state's episodes; its neighbours (visible
 * while swiping) load their own.
 */
@Composable
private fun QueuePage(
    state: QueueUiState,
    queueId: Long,
    queueName: String,
    episodesFor: (Long) -> Flow<List<ListEpisode>>,
    onPlayPause: (Long) -> Unit,
    onSwipe: (ListEpisode, SwipeAction, Long) -> Unit,
    onReorder: (List<Long>) -> Unit,
    actionsFor: (ListEpisode) -> List<MenuAction>,
    addToQueueFor: (ListEpisode) -> AddToQueueMenu?,
    onOpenEpisode: (Long) -> Unit,
) {
    val current = queueId == state.selectedId
    val own by remember(queueId) { episodesFor(queueId) }.collectAsStateWithLifecycle(initialValue = null)
    val episodes = if (current) state.episodes else own
    val loaded = if (current) state.loaded else own != null
    val page = state.copy(selectedId = queueId, episodes = episodes.orEmpty(), loaded = loaded)
    if (loaded && page.episodes.isEmpty()) {
        EmptyQueue(queueName, current = current)
    } else {
        ReorderableEpisodeList(
            state = page,
            current = current,
            onPlayPause = onPlayPause,
            onSwipe = onSwipe,
            // Only the selected queue's order is saved (the view model reorders the selected queue).
            onReorder = { if (current) onReorder(it) },
            actionsFor = actionsFor,
            addToQueueFor = addToQueueFor,
            onOpenEpisode = onOpenEpisode,
        )
    }
}

@Composable
private fun ReorderableEpisodeList(
    state: QueueUiState,
    current: Boolean,
    onPlayPause: (Long) -> Unit,
    onSwipe: (ListEpisode, SwipeAction, Long) -> Unit,
    onReorder: (List<Long>) -> Unit,
    actionsFor: (ListEpisode) -> List<MenuAction>,
    addToQueueFor: (ListEpisode) -> AddToQueueMenu?,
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

    val queueEntities = remember(state.queues) {
        state.queues.map { QueueEntity(id = it.id, name = it.name) }
    }
    // Neighbouring pages get their own tags, so "queue_list" always means the one on screen.
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize().testTag(if (current) "queue_list" else "queue_list_${state.selectedId}")) {
        items(local, key = { it.id }) { episode ->
            ReorderableItem(reorderState, key = episode.id) { isDragging ->
                val (right, left) = swipeSides(
                    state.swipe,
                    episode.state,
                    episode.downloadState,
                    queues = queueEntities,
                    removesRow = { it == SwipeAction.REMOVE || (it == SwipeAction.TOGGLE_PLAYED && episode.state != EpisodeState.PLAYED) },
                    handle = { action, queueId -> onSwipe(episode, action, queueId) },
                )
                SwipeActionBox(right, left) {
                    EpisodeCard(
                        episode = episode,
                        isPlaying = state.playing?.episodeId == episode.id && state.playing.isPlaying,
                        onPlayPause = { onPlayPause(episode.id) },
                        actions = actionsFor(episode),
                        addToQueue = addToQueueFor(episode),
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
private fun EmptyQueue(name: String, current: Boolean = true) {
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            "$name is empty",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.testTag(if (current) "queue_empty" else "queue_empty_other"),
        )
        Text(
            "Use an episode's ⋮ menu → \"Add to queue\" or \"Play next\".",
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
