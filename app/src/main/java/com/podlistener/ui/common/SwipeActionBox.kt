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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.podlistener.data.db.AppDatabase
import com.podlistener.data.db.DownloadState
import com.podlistener.data.db.EpisodeState
import com.podlistener.data.db.QueueEntity
import com.podlistener.settings.SwipeAction
import com.podlistener.settings.SwipeConfig
import kotlinx.coroutines.delay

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

/** Row with up to two swipe actions; a null side can't be swiped. */
@Composable
fun SwipeActionBox(right: SwipeSide?, left: SwipeSide?, content: @Composable () -> Unit) {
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
    SwipeToDismissBox(
        state = state,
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
