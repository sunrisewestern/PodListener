package com.podlistener.ui.common

import android.content.Context
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import com.podlistener.PodListenerApp
import com.podlistener.data.db.EpisodeEntity
import com.podlistener.data.db.FeedEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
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
    shareEpisodeId: Long? = null,
) {
    var open by remember { mutableStateOf(false) }
    EpisodeOptionsButton(
        actions = actions,
        expanded = open,
        onExpandedChange = { open = it },
        addToQueue = addToQueue,
        shareEpisodeId = shareEpisodeId,
    )
}

/** The ⋮ button with its menu state hoisted, so a long-press on the row can open the same menu. */
@Composable
fun EpisodeOptionsButton(
    actions: List<MenuAction>,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    addToQueue: AddToQueueMenu? = null,
    shareEpisodeId: Long? = null,
) {
    var showSelectQueue by remember(expanded) { mutableStateOf(false) }
    val share = rememberEpisodeShare()
    Box {
        IconButton(onClick = { onExpandedChange(true) }) {
            Icon(Icons.Filled.MoreVert, contentDescription = "Episode options")
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = {
                showSelectQueue = false
                onExpandedChange(false)
            },
            modifier = Modifier
                .heightIn(max = if (showSelectQueue) 320.dp else 520.dp)
                .testTag("episode_menu"),
        ) {
            if (showSelectQueue && addToQueue != null) {
                SelectQueueMenuItems(
                    queues = addToQueue.resolvedQueues(),
                    onSelect = { queueId ->
                        showSelectQueue = false
                        onExpandedChange(false)
                        addToQueue.onAddToQueue(queueId)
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
                        onSelectMore = { showSelectQueue = true },
                    )
                }
                if (addToQueue != null && actions.isNotEmpty()) {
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
                if (shareEpisodeId != null) {
                    if (addToQueue != null || actions.isNotEmpty()) HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text("Share") },
                        onClick = {
                            onExpandedChange(false)
                            share.share(shareEpisodeId)
                        },
                        modifier = Modifier.testTag("menu_share"),
                    )
                    DropdownMenuItem(
                        text = { Text("Copy link") },
                        onClick = {
                            onExpandedChange(false)
                            share.copyLink(shareEpisodeId)
                        },
                        modifier = Modifier.testTag("menu_copy_link"),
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

/** Share / copy-link for an episode by id; looks the episode up, since list rows don't carry its links. */
class EpisodeShare(private val context: Context, private val scope: CoroutineScope) {
    private val container get() = (context.applicationContext as PodListenerApp).container

    fun share(episodeId: Long) = withEpisode(episodeId) { episode, feed ->
        Sharing.share(context, episode.title, Sharing.episodeText(episode, feed))
    }

    fun copyLink(episodeId: Long) = withEpisode(episodeId) { episode, _ ->
        Sharing.copy(context, episode.title, Sharing.episodeLink(episode))
    }

    private fun withEpisode(episodeId: Long, block: (EpisodeEntity, FeedEntity?) -> Unit) {
        scope.launch {
            val episode = container.feedRepository.getEpisode(episodeId) ?: return@launch
            val feed = container.feedRepository.getFeed(episode.feedId)
            block(episode, feed)
        }
    }
}

@Composable
fun rememberEpisodeShare(): EpisodeShare {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    return remember(context, scope) { EpisodeShare(context, scope) }
}
