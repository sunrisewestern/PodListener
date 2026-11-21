package com.podlistener.ui.common

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.podlistener.data.db.DownloadState
import com.podlistener.data.db.EpisodeState
import com.podlistener.data.db.EpisodeWithFeed
import com.podlistener.ui.subscriptions.Cover

/** An episode in a list that mixes podcasts (inbox, queues). */
data class ListEpisode(
    val id: Long,
    val title: String,
    val feedTitle: String,
    val imageUrl: String?,
    val date: String,
    val duration: String,
    val positionMs: Long,
    val durationMs: Long,
    val state: EpisodeState,
    val downloadState: DownloadState = DownloadState.NONE,
    val downloadProgress: Int = 0,
)

fun EpisodeWithFeed.toListEpisode() = ListEpisode(
    id = episode.id,
    title = episode.title,
    feedTitle = feedTitle,
    imageUrl = episode.imageUrl ?: feedImageUrl,
    date = Format.date(episode.pubDate),
    duration = Format.duration(episode.duration),
    positionMs = episode.position,
    durationMs = episode.duration,
    state = episode.state,
    downloadState = episode.downloadState,
    downloadProgress = episode.downloadProgress,
)

/**
 * Cover · podcast/date · title · progress, then play/pause and the options menu.
 * [leading] is an optional slot (the queue's drag handle).
 */
@Composable
fun EpisodeCard(
    episode: ListEpisode,
    isPlaying: Boolean,
    onPlayPause: () -> Unit,
    actions: List<MenuAction>,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    addToQueue: AddToQueueMenu? = null,
    onRemoveFromInbox: (() -> Unit)? = null,
) {
    // Long-press opens the same menu as ⋮.
    var menuOpen by remember { mutableStateOf(false) }
    val hasMenu = actions.isNotEmpty() || addToQueue != null
    val played = episode.state == EpisodeState.PLAYED
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = { onClick?.invoke() },
                onLongClick = if (hasMenu) ({ menuOpen = true }) else null,
                onLongClickLabel = "Episode options",
            )
            .padding(start = if (leading == null) 16.dp else 4.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
    ) {
        leading?.invoke()
        Cover(
            url = episode.imageUrl,
            contentDescription = null,
            modifier = Modifier
                .size(52.dp)
                .clip(RoundedCornerShape(8.dp))
                .alpha(if (played) 0.55f else 1f),
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f).alpha(if (played) 0.6f else 1f)) {
            val meta = listOf(episode.feedTitle, episode.date).filter { it.isNotEmpty() }.joinToString(" · ")
            if (played) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "Played",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.testTag("episode_played_badge_${episode.id}"),
                    )
                    if (meta.isNotEmpty()) {
                        Text(
                            meta,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            } else {
                Text(
                    meta,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                episode.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = if (played) FontWeight.Normal else FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val inProgress = episode.state != EpisodeState.PLAYED && episode.positionMs > 0 && episode.durationMs > 0
            if (inProgress) {
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LinearProgressIndicator(
                        progress = { (episode.positionMs.toFloat() / episode.durationMs).coerceIn(0f, 1f) },
                        modifier = Modifier.width(64.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        Format.duration((episode.durationMs - episode.positionMs).coerceAtLeast(0)) + " left",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else if (episode.duration.isNotEmpty()) {
                Text(
                    episode.duration,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (episode.downloadState != DownloadState.NONE) {
                Spacer(Modifier.height(4.dp))
                DownloadStatus(episode.downloadState, episode.downloadProgress)
            }
        }
        Column(
            horizontalAlignment = Alignment.End,
            modifier = if (onRemoveFromInbox != null) Modifier.align(Alignment.Top) else Modifier,
        ) {
            if (onRemoveFromInbox != null) {
                IconButton(
                    onClick = onRemoveFromInbox,
                    modifier = Modifier
                        .size(32.dp)
                        .testTag("remove_inbox_${episode.id}"),
                ) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "Remove from inbox",
                        modifier = Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onPlayPause) {
                    Icon(
                        if (isPlaying) Icons.Filled.PauseCircle else Icons.Filled.PlayCircle,
                        contentDescription = if (isPlaying) "Pause" else "Play",
                        tint = if (played && !isPlaying) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )
                }
                if (hasMenu) {
                    EpisodeOptionsButton(
                        actions = actions,
                        expanded = menuOpen,
                        onExpandedChange = { menuOpen = it },
                        addToQueue = addToQueue,
                        shareEpisodeId = episode.id,
                    )
                }
            }
        }
    }
}
