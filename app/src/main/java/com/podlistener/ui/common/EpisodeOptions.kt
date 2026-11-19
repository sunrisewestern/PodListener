package com.podlistener.ui.common

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.podlistener.data.db.AppDatabase
import com.podlistener.data.db.QueueEntity

data class MenuAction(val label: String, val onClick: () -> Unit)

data class AddToQueueMenu(
    val queues: List<QueueEntity>,
    val onAddToQueue: (Long) -> Unit,
)

private enum class QueueSubmenu { NONE, ADD, MOVE }

/** The ⋮ button on an episode row. */
@Composable
fun EpisodeOptionsButton(
    actions: List<MenuAction>,
    addToQueue: AddToQueueMenu? = null,
    moveToQueue: AddToQueueMenu? = null,
) {
    var open by remember { mutableStateOf(false) }
    EpisodeOptionsButton(
        actions = actions,
        expanded = open,
        onExpandedChange = { open = it },
        addToQueue = addToQueue,
        moveToQueue = moveToQueue,
    )
}

/** The ⋮ button with its menu state hoisted, so a long-press on the row can open the same menu. */
@Composable
fun EpisodeOptionsButton(
    actions: List<MenuAction>,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    addToQueue: AddToQueueMenu? = null,
    moveToQueue: AddToQueueMenu? = null,
) {
    var submenu by remember(expanded) { mutableStateOf(QueueSubmenu.NONE) }
    Box {
        IconButton(onClick = { onExpandedChange(true) }) {
            Icon(Icons.Filled.MoreVert, contentDescription = "Episode options")
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = {
                submenu = QueueSubmenu.NONE
                onExpandedChange(false)
            },
            modifier = Modifier
                .heightIn(max = if (submenu != QueueSubmenu.NONE) 320.dp else 520.dp)
                .testTag("episode_menu"),
        ) {
            val activeSubmenu = when (submenu) {
                QueueSubmenu.ADD -> addToQueue
                QueueSubmenu.MOVE -> moveToQueue
                QueueSubmenu.NONE -> null
            }
            if (activeSubmenu != null) {
                SelectQueueMenuItems(
                    queues = activeSubmenu.resolvedQueues(),
                    onSelect = { queueId ->
                        submenu = QueueSubmenu.NONE
                        onExpandedChange(false)
                        activeSubmenu.onAddToQueue(queueId)
                    },
                )
            } else {
                if (addToQueue != null) {
                    QuickQueueMenuSection(
                        header = "Add to queue",
                        queues = addToQueue.resolvedQueues(),
                        itemTagPrefix = "menu_add_to_queue_",
                        selectTag = "menu_select_queue",
                        onPickQueue = { queueId ->
                            onExpandedChange(false)
                            addToQueue.onAddToQueue(queueId)
                        },
                        onSelectMore = { submenu = QueueSubmenu.ADD },
                    )
                }
                if (moveToQueue != null) {
                    if (addToQueue != null) HorizontalDivider()
                    QuickQueueMenuSection(
                        header = "Move to queue",
                        queues = moveToQueue.resolvedQueues(),
                        itemTagPrefix = "menu_move_to_queue_",
                        selectTag = "menu_move_select_queue",
                        onPickQueue = { queueId ->
                            onExpandedChange(false)
                            moveToQueue.onAddToQueue(queueId)
                        },
                        onSelectMore = { submenu = QueueSubmenu.MOVE },
                    )
                }
                if ((addToQueue != null || moveToQueue != null) && actions.isNotEmpty()) {
                    HorizontalDivider()
                }
                actions.forEach { action ->
                    DropdownMenuItem(
                        text = { Text(action.label) },
                        onClick = {
                            onExpandedChange(false)
                            action.onClick()
                        },
                    )
                }
            }
        }
    }
}

private fun AddToQueueMenu.resolvedQueues(): List<QueueEntity> =
    queues.ifEmpty {
        listOf(QueueEntity(id = AppDatabase.DEFAULT_QUEUE_ID, name = AppDatabase.DEFAULT_QUEUE_NAME))
    }

@Composable
private fun QuickQueueMenuSection(
    header: String,
    queues: List<QueueEntity>,
    itemTagPrefix: String,
    selectTag: String,
    onPickQueue: (Long) -> Unit,
    onSelectMore: () -> Unit,
) {
    Text(
        header,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
    )
    queues.take(2).forEach { queue ->
        DropdownMenuItem(
            text = { Text(queue.name) },
            onClick = { onPickQueue(queue.id) },
            modifier = Modifier.testTag("$itemTagPrefix${queue.id}"),
        )
    }
    DropdownMenuItem(
        text = { Text("Select queue…") },
        onClick = onSelectMore,
        modifier = Modifier.testTag(selectTag),
    )
}

@Composable
private fun SelectQueueMenuItems(
    queues: List<QueueEntity>,
    onSelect: (Long) -> Unit,
) {
    Text(
        "Select queue",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
    )
    queues.forEach { queue ->
        DropdownMenuItem(
            text = { Text(queue.name) },
            onClick = { onSelect(queue.id) },
            modifier = Modifier.testTag("queue_choice_${queue.id}"),
        )
    }
}
