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

/** The ⋮ button on an episode row. */
@Composable
fun EpisodeOptionsButton(
    actions: List<MenuAction>,
    addToQueue: AddToQueueMenu? = null,
) {
    var open by remember { mutableStateOf(false) }
    EpisodeOptionsButton(actions, expanded = open, onExpandedChange = { open = it }, addToQueue = addToQueue)
}

/** The ⋮ button with its menu state hoisted, so a long-press on the row can open the same menu. */
@Composable
fun EpisodeOptionsButton(
    actions: List<MenuAction>,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    addToQueue: AddToQueueMenu? = null,
) {
    var showQueueList by remember(expanded) { mutableStateOf(false) }
    Box {
        IconButton(onClick = { onExpandedChange(true) }) {
            Icon(Icons.Filled.MoreVert, contentDescription = "Episode options")
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = {
                showQueueList = false
                onExpandedChange(false)
            },
            modifier = Modifier.heightIn(max = 320.dp).testTag("episode_menu"),
        ) {
            if (addToQueue != null) {
                val availableQueues = addToQueue.queues.ifEmpty {
                    listOf(QueueEntity(id = AppDatabase.DEFAULT_QUEUE_ID, name = AppDatabase.DEFAULT_QUEUE_NAME))
                }
                if (showQueueList) {
                    Text(
                        "Select queue",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                    availableQueues.forEach { queue ->
                        DropdownMenuItem(
                            text = { Text(queue.name) },
                            onClick = {
                                showQueueList = false
                                onExpandedChange(false)
                                addToQueue.onAddToQueue(queue.id)
                            },
                            modifier = Modifier.testTag("queue_choice_${queue.id}"),
                        )
                    }
                } else {
                    Text(
                        "Add to queue",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                    availableQueues.take(2).forEach { queue ->
                        DropdownMenuItem(
                            text = { Text(queue.name) },
                            onClick = {
                                onExpandedChange(false)
                                addToQueue.onAddToQueue(queue.id)
                            },
                            modifier = Modifier.testTag("menu_add_to_queue_${queue.id}"),
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("Select queue…") },
                        onClick = { showQueueList = true },
                        modifier = Modifier.testTag("menu_select_queue"),
                    )
                    if (actions.isNotEmpty()) {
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
            } else {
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
