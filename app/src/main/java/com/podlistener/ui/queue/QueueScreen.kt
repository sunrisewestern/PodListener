package com.podlistener.ui.queue

import androidx.compose.foundation.background
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.toSize
import com.podlistener.ui.common.LongPressDrag
import com.podlistener.ui.common.EdgeSwipe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.derivedStateOf
import kotlinx.coroutines.delay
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
        onMoveToQueue = { episode, queueId -> viewModel.addToQueue(episode.id, queueId) },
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
    /** Long-press-dragging an episode onto another queue's chip moves it there. */
    onMoveToQueue: (ListEpisode, Long) -> Unit = { _, _ -> },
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
    val drag = remember { EpisodeDragState() }
    val dragScope = rememberCoroutineScope()
    val dropOnQueue: (ListEpisode, Long) -> Unit = { episode, queueId -> onMoveToQueue(episode, queueId) }
    // A sideways swipe from the gap between two rows turns the page instead of swiping the row.
    val pageFlingPx = with(LocalDensity.current) { 400.dp.toPx() }
    val edgeSwipe = remember(pagerState) {
        var fromPage = 0
        var settle: Job? = null
        EdgeSwipe(
            zone = 12.dp,
            onStart = {
                settle?.cancel()
                fromPage = pagerState.currentPage
            },
            onDelta = { dx -> pagerState.dispatchRawDelta(-dx) },
            onEnd = { velocityX ->
                // At most one page per swipe, counted from where it started.
                val target = when {
                    velocityX < -pageFlingPx -> fromPage + 1
                    velocityX > pageFlingPx -> fromPage - 1
                    else -> pagerState.currentPage
                }.coerceIn((fromPage - 1).coerceAtLeast(0), (fromPage + 1).coerceAtMost(pagerState.pageCount - 1))
                settle = dragScope.launch { pagerState.animateScrollToPage(target) }
            },
        )
    }
    // Nothing may stay lifted if the queues change underneath (another queue chosen, one deleted).
    LaunchedEffect(state.selectedId, state.queues.size) { drag.cancel() }

    Box(Modifier.fillMaxSize().onGloballyPositioned { drag.containerOrigin = it.positionInRoot() }) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Queue")
                        val timeLeft = remember(state.episodes) { queueTimeLeft(state.episodes) }
                        if (timeLeft != null) {
                            Text(
                                timeLeft,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("queue_time_left"),
                            )
                        }
                    }
                },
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
                drag = drag,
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
                    userScrollEnabled = !drag.active,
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
                        drag = drag,
                        onLiftEnd = { moved -> drag.end(moved, dragScope, dropOnQueue) },
                        edgeSwipe = edgeSwipe,
                    )
                }
            }
        }
    }
    LiftedEpisode(drag, state.queues)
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
    drag: EpisodeDragState,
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
    // While an episode is lifted, holding it near either end of the chips scrolls them.
    var rowBounds by remember { mutableStateOf(Rect.Zero) }
    val edgePx = with(LocalDensity.current) { 48.dp.toPx() }
    val scrollStepPx = with(LocalDensity.current) { 5.dp.toPx() }
    LaunchedEffect(drag.active) {
        if (!drag.active) return@LaunchedEffect
        // Frames run only while the finger is in an end zone, so a lifted episode held anywhere
        // else leaves the UI idle.
        snapshotFlow {
            val p = drag.pointer
            val near = p.y in (rowBounds.top - edgePx)..(rowBounds.bottom + edgePx)
            when {
                !drag.active || !near || drag.settling -> 0f
                p.x < rowBounds.left + edgePx -> -scrollStepPx
                p.x > rowBounds.right - edgePx -> scrollStepPx
                else -> 0f
            }
        }.collectLatest { step ->
            while (step != 0f && queueListState.scrollBy(step) != 0f) withFrameNanos { }
        }
    }

    LazyRow(
        state = queueListState,
        contentPadding = PaddingValues(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .onGloballyPositioned { rowBounds = it.boundsInRoot() }
            .testTag("queue_chips_row"),
    ) {
        items(localQueues, key = { it.id }) { queue ->
            ReorderableItem(queueReorderState, key = queue.id) { isDragging ->
                Box {
                    DisposableEffect(queue.id) { onDispose { drag.chipBounds.remove(queue.id) } }
                    val dropTarget = drag.hoveredQueueId == queue.id
                    FilterChip(
                        selected = queue.id == selectedId || dropTarget,
                        onClick = { if (!longPressActive) onSelect(queue.id) },
                        label = { Text("${queue.name} · ${queue.size}") },
                        modifier = Modifier
                            .onGloballyPositioned {
                                // Only real changes: an equal write would still wake every reader.
                                val b = it.boundsInRoot()
                                if (drag.chipBounds[queue.id] != b) drag.chipBounds[queue.id] = b
                            }
                            .graphicsLayer {
                                val grow = if (dropTarget) 1.12f else 1f
                                scaleX = grow
                                scaleY = grow
                            }
                            .shadow(if (isDragging || dropTarget) 6.dp else 0.dp)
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
    drag: EpisodeDragState,
    onLiftEnd: (Boolean) -> Unit,
    edgeSwipe: EdgeSwipe?,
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
            drag = drag,
            onLiftEnd = onLiftEnd,
            edgeSwipe = edgeSwipe,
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
    drag: EpisodeDragState,
    onLiftEnd: (Boolean) -> Unit,
    edgeSwipe: EdgeSwipe?,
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
                val isPlaying = state.playing?.episodeId == episode.id && state.playing.isPlaying
                // Where the row is on screen, for the lifted copy to start from (and return to).
                val bounds = remember { arrayOf(Rect.Zero) }
                // Swipes starting in the gap between rows page between queues instead.
                // Passed to every page's rows: a swipe keeps going when its page stops being the current one.
                SwipeActionBox(right, left, edgeSwipe = edgeSwipe) {
                    EpisodeCard(
                        episode = episode,
                        isPlaying = isPlaying,
                        onPlayPause = { onPlayPause(episode.id) },
                        actions = actionsFor(episode),
                        addToQueue = addToQueueFor(episode),
                        onClick = { onOpenEpisode(episode.id) },
                        // Only the queue on screen, and only when there is another queue to move to.
                        longPressDrag = if (current && state.queues.size > 1) {
                            LongPressDrag(
                                onStart = { at -> drag.start(episode, isPlaying, state.selectedId, bounds[0], at) },
                                onDrag = drag::moveBy,
                                onEnd = onLiftEnd,
                                onCancel = drag::cancel,
                            )
                        } else {
                            null
                        },
                        modifier = Modifier
                            .onGloballyPositioned { bounds[0] = Rect(it.positionInRoot(), it.size.toSize()) }
                            // The row leaves a gap while its copy is carried around.
                            .graphicsLayer { alpha = if (drag.hides(episode.id)) 0f else 1f }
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

/**
 * An episode picked up with a long press. Its copy follows the finger; dropped on another queue's
 * chip it moves there, dropped anywhere else it glides back into its row.
 */
@Stable
private class EpisodeDragState {
    var episode by mutableStateOf<ListEpisode?>(null)
        private set
    var isPlaying by mutableStateOf(false)
        private set
    private var fromQueueId = 0L
    /** The lifted row's bounds in the root, and where in it the finger is. */
    var origin by mutableStateOf(Rect.Zero)
        private set
    private var grab = Offset.Zero
    var delta by mutableStateOf(Offset.Zero)
        private set
    var settling by mutableStateOf(false)
        private set
    /** Shown only once the finger moves: a hold that just opens the menu, or starts on the reorder
     * handle, never flashes a lifted copy. */
    var moved by mutableStateOf(false)
        private set
    val ghostScale = Animatable(1f)
    val ghostAlpha = Animatable(1f)
    var containerOrigin = Offset.Zero
    val chipBounds = mutableStateMapOf<Long, Rect>()
    /** Rows that were moved away, hidden until the list drops them. */
    private val movedAway = mutableStateListOf<Long>()

    val active: Boolean get() = episode != null
    val pointer: Offset get() = origin.topLeft + grab + delta
    val hoveredQueueId: Long? by derivedStateOf {
        if (episode == null || settling) {
            null
        } else {
            val p = pointer
            chipBounds.entries.firstOrNull { it.key != fromQueueId && it.value.contains(p) }?.key
        }
    }

    fun hides(episodeId: Long) = (moved && episode?.id == episodeId) || episodeId in movedAway

    fun start(episode: ListEpisode, playing: Boolean, queueId: Long, rowBounds: Rect, at: Offset) {
        if (settling) return
        this.episode = episode
        isPlaying = playing
        fromQueueId = queueId
        origin = rowBounds
        grab = at
        delta = Offset.Zero
        moved = false
    }

    fun moveBy(amount: Offset) {
        if (episode != null && !settling) {
            delta += amount
            if (amount != Offset.Zero) moved = true
        }
    }

    /** Cut short: no drop, the row simply comes back. */
    fun cancel() {
        if (settling) return
        episode = null
        moved = false
        delta = Offset.Zero
    }

    fun end(fingerMoved: Boolean, scope: CoroutineScope, onDrop: (ListEpisode, Long) -> Unit) {
        val lifted = episode ?: return
        if (settling) return
        val target = hoveredQueueId
        if (!fingerMoved) {
            // A hold without moving: the card opens its menu, nothing to put back.
            cancel()
            return
        }
        settling = true
        scope.launch {
            if (target != null) {
                movedAway += lifted.id
                onDrop(lifted, target)
                val chip = chipBounds[target]
                val toChip = if (chip != null) chip.center - origin.topLeft - grab else delta
                launch { ghostScale.animateTo(0.3f, tween(220)) }
                launch { ghostAlpha.animateTo(0f, tween(220)) }
                animate(Offset.VectorConverter, delta, toChip, animationSpec = tween(220)) { v, _ -> delta = v }
            } else {
                animate(Offset.VectorConverter, delta, Offset.Zero, animationSpec = spring(stiffness = Spring.StiffnessMediumLow)) { v, _ -> delta = v }
            }
            episode = null
            settling = false
            moved = false
            delta = Offset.Zero
            ghostScale.snapTo(1f)
            ghostAlpha.snapTo(1f)
            if (target != null) {
                // Long enough for the database to drop the row from this queue.
                delay(1_500)
                movedAway -= lifted.id
            }
        }
    }
}

/** The lifted episode, drawn above the screen at the finger. */
@Composable
private fun LiftedEpisode(drag: EpisodeDragState, queues: List<QueueWithCount>) {
    val lifted = drag.episode ?: return
    if (!drag.moved) return
    val density = LocalDensity.current
    val target = drag.hoveredQueueId
    val hint = if (target != null) {
        "Move to ${queues.firstOrNull { it.id == target }?.name.orEmpty()}"
    } else {
        "Drop on a queue name to move"
    }
    Column(
        Modifier
            .offset { (drag.origin.topLeft + drag.delta - drag.containerOrigin).round() }
            .width(with(density) { drag.origin.width.toDp() })
            .graphicsLayer {
                scaleX = drag.ghostScale.value * 1.02f
                scaleY = drag.ghostScale.value * 1.02f
                alpha = drag.ghostAlpha.value
            }
            // Its content (a copy of the row) stays out of tests and accessibility; only its tag remains.
            .clearAndSetSemantics { testTag = "queue_lifted_episode" },
    ) {
        EpisodeCard(
            episode = lifted,
            isPlaying = drag.isPlaying,
            onPlayPause = {},
            actions = emptyList(),
            modifier = Modifier
                .shadow(12.dp, RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.surface, RoundedCornerShape(12.dp)),
            leading = {
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.DragHandle, contentDescription = null)
                }
            },
        )
        if (!drag.settling) {
            Surface(
                color = if (target != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.inverseSurface,
                contentColor = if (target != null) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.inverseOnSurface,
                shape = RoundedCornerShape(50),
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 6.dp),
            ) {
                Text(
                    hint,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
    }
}
