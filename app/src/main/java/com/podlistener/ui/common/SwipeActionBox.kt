package com.podlistener.ui.common

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxDefaults
import androidx.compose.material3.SwipeToDismissBoxState
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import kotlin.math.abs
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.systemGestures
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.findRootCoordinates
import com.podlistener.data.db.AppDatabase
import com.podlistener.data.db.DownloadState
import com.podlistener.data.db.EpisodeState
import com.podlistener.data.db.QueueEntity
import com.podlistener.settings.SwipeAction
import com.podlistener.settings.SwipeConfig
import kotlinx.coroutines.delay

/** Where a sideways drag from a row's edge goes: [onDelta] each move (px), [onEnd] the release velocity. */
class EdgeSwipe(
    val zone: Dp,
    val onStart: () -> Unit,
    val onDelta: (Float) -> Unit,
    val onEnd: (Float) -> Unit,
)

/**
 * One swipe direction: what the background says, and whether the row goes away afterwards
 * ([removes]: the row stays dismissed until the list drops it, otherwise it springs back).
 */
data class SwipeSide(
    val label: String,
    val removes: Boolean,
    val destructive: Boolean,
    val onSwipe: () -> Unit,
)

/**
 * Row with up to two swipe actions; a null side can't be swiped. A sideways swipe that starts within
 * [EdgeSwipe.zone] of the row's top or bottom edge (the gap between two rows), or at the screen's
 * left or right edge (the back gesture), isn't the row's: it goes to [edgeSwipe] instead (swiping
 * between queues), or nowhere.
 */
@Composable
fun SwipeActionBox(
    right: SwipeSide?,
    left: SwipeSide?,
    edgeSwipe: EdgeSwipe? = null,
    content: @Composable () -> Unit,
) {
    // Nothing to swipe: leave horizontal drags to the page (swiping between queues).
    if (right == null && left == null) {
        content()
        return
    }
    val currentRight by rememberUpdatedState(right)
    val currentLeft by rememberUpdatedState(left)
    val density = LocalDensity.current
    val threshold = SwipeToDismissBoxDefaults.positionalThreshold
    // Deliberately not saveable: a row that comes back (undo) must not come back dismissed.
    val state = remember {
        SwipeToDismissBoxState(SwipeToDismissBoxValue.Settled, density, { true }, threshold)
    }
    // The action runs once per completed swipe, after the row has settled at the edge.
    LaunchedEffect(state.currentValue) {
        val side = when (state.currentValue) {
            SwipeToDismissBoxValue.StartToEnd -> currentRight
            SwipeToDismissBoxValue.EndToStart -> currentLeft
            SwipeToDismissBoxValue.Settled -> return@LaunchedEffect
        }
        side?.onSwipe?.invoke()
        // Spring back, unless the row is about to leave the list; if it doesn't, come back anyway.
        if (side == null || !side.removes) {
            state.reset()
        } else {
            delay(1_500)
            state.reset()
        }
    }
    val currentEdgeSwipe by rememberUpdatedState(edgeSwipe)
    // A drag from the screen's left or right edge is the system back gesture (or a slip of the
    // thumb), never the row's swipe action. The zone is the system's gesture inset, at least 20dp.
    val gestureInsets = WindowInsets.systemGestures
    val minSidePx = with(density) { 20.dp.toPx() }
    val leftZonePx = maxOf(gestureInsets.getLeft(density, LayoutDirection.Ltr).toFloat(), minSidePx)
    val rightZonePx = maxOf(gestureInsets.getRight(density, LayoutDirection.Ltr).toFloat(), minSidePx)
    val currentLeftZone by rememberUpdatedState(leftZonePx)
    val currentRightZone by rememberUpdatedState(rightZonePx)
    var rowLeftInWindow by remember { mutableFloatStateOf(0f) }
    var windowWidth by remember { mutableFloatStateOf(0f) }
    val edgeModifier = Modifier
        .onGloballyPositioned { coords ->
            rowLeftInWindow = coords.positionInWindow().x
            windowWidth = coords.findRootCoordinates().size.width.toFloat()
        }
        .pointerInput(Unit) {
        // Runs ahead of the row (Initial pass): a sideways drag from the top or bottom strip, or from
        // the left or right screen edge, is taken here and consumed so the row doesn't swipe. When
        // there's an [edgeSwipe] (the queue pager), it's handed there.
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val xInWindow = rowLeftInWindow + down.position.x
            val fromSide = xInWindow < currentLeftZone ||
                (windowWidth > 0f && xInWindow > windowWidth - currentRightZone)
            val zone = currentEdgeSwipe?.zone?.toPx()
            val fromGap = zone != null && (down.position.y < zone || down.position.y > size.height - zone)
            if (!fromSide && !fromGap) return@awaitEachGesture
            val slop = viewConfiguration.touchSlop
            val longPress = viewConfiguration.longPressTimeoutMillis
            val tracker = VelocityTracker()
            tracker.addPointerInputChange(down)
            var total = Offset.Zero
            var dragging = false
            try {
            while (true) {
                val change = awaitPointerEvent(PointerEventPass.Initial).changes
                    .firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) {
                    if (dragging) {
                        change.consume()
                        dragging = false
                        currentEdgeSwipe?.onEnd?.invoke(tracker.calculateVelocity().x)
                    }
                    break
                }
                tracker.addPointerInputChange(change)
                val delta = change.positionChange()
                if (dragging) {
                    change.consume()
                    currentEdgeSwipe?.onDelta?.invoke(delta.x)
                    continue
                }
                total += delta
                when {
                    // Vertical: the list scrolls. Held still: the row's long press wins.
                    abs(total.y) > slop && abs(total.y) >= abs(total.x) -> break
                    change.uptimeMillis - down.uptimeMillis > longPress && abs(total.x) <= slop -> break
                    abs(total.x) > slop -> {
                        dragging = true
                        change.consume()
                        currentEdgeSwipe?.onStart?.invoke()
                        currentEdgeSwipe?.onDelta?.invoke(total.x)
                    }
                }
            }
            } finally {
                // Cut short (the row left the screen mid-swipe): still settle the page.
                if (dragging) currentEdgeSwipe?.onEnd?.invoke(0f)
            }
        }
    }
    SwipeToDismissBox(
        state = state,
        modifier = edgeModifier,
        enableDismissFromStartToEnd = right != null,
        enableDismissFromEndToStart = left != null,
        backgroundContent = {
            val side = when (state.dismissDirection) {
                SwipeToDismissBoxValue.StartToEnd -> right
                SwipeToDismissBoxValue.EndToStart -> left
                SwipeToDismissBoxValue.Settled -> null
            }
            if (side != null) {
                val colors = MaterialTheme.colorScheme
                val toRight = state.dismissDirection == SwipeToDismissBoxValue.StartToEnd
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(if (side.destructive) colors.errorContainer else colors.primaryContainer)
                        .padding(horizontal = 24.dp),
                    contentAlignment = if (toRight) Alignment.CenterStart else Alignment.CenterEnd,
                ) {
                    Text(
                        side.label,
                        color = if (side.destructive) colors.onErrorContainer else colors.onPrimaryContainer,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("swipe_action_label"),
                    )
                }
            }
        },
    ) { content() }
}

fun queueNameFor(queues: List<QueueEntity>, queueId: Long): String =
    queues.firstOrNull { it.id == queueId }?.name
        ?: queues.firstOrNull { it.id == AppDatabase.DEFAULT_QUEUE_ID }?.name
        ?: AppDatabase.DEFAULT_QUEUE_NAME

/**
 * Builds the two sides of an episode row from the user's [config]. [handle] performs an action;
 * [removesRow] says whether, on this screen, the action makes the row leave the list.
 */
fun swipeSides(
    config: SwipeConfig,
    state: EpisodeState,
    downloadState: DownloadState,
    queues: List<QueueEntity> = emptyList(),
    removeLabel: String = "Remove",
    removesRow: (SwipeAction) -> Boolean,
    handle: (SwipeAction, Long) -> Unit,
): Pair<SwipeSide?, SwipeSide?> {
    fun side(action: SwipeAction, queueId: Long): SwipeSide? {
        val label = when (action) {
            SwipeAction.NONE -> return null
            SwipeAction.REMOVE -> removeLabel
            SwipeAction.ADD_TO_QUEUE -> "Add to ${queueNameFor(queues, queueId)}"
            SwipeAction.PLAY_NEXT -> "Play next"
            SwipeAction.TOGGLE_PLAYED -> if (state == EpisodeState.PLAYED) "Mark unplayed" else "Mark played"
            SwipeAction.DOWNLOAD -> when (downloadState) {
                DownloadState.NONE -> "Download"
                DownloadState.FAILED -> "Retry download"
                DownloadState.QUEUED, DownloadState.DOWNLOADING -> "Cancel download"
                DownloadState.DOWNLOADED -> "Delete download"
            }
        }
        val destructive = action == SwipeAction.REMOVE ||
            (action == SwipeAction.DOWNLOAD && downloadState != DownloadState.NONE && downloadState != DownloadState.FAILED)
        return SwipeSide(label, removesRow(action), destructive) { handle(action, queueId) }
    }
    return side(config.right, config.rightQueueId) to side(config.left, config.leftQueueId)
}
