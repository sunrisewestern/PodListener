package com.podlistener.ui.common

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.podlistener.data.db.DownloadState
import kotlinx.coroutines.launch

/** The one download entry an episode's ⋮ menu offers for its current state. */
fun downloadMenuAction(
    state: DownloadState,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
): MenuAction = when (state) {
    DownloadState.NONE -> MenuAction("Download", onDownload)
    DownloadState.FAILED -> MenuAction("Retry download", onDownload)
    DownloadState.QUEUED, DownloadState.DOWNLOADING -> MenuAction("Cancel download", onCancel)
    DownloadState.DOWNLOADED -> MenuAction("Delete download", onDelete)
}

/** Small status shown on episode rows: nothing, progress, done, or failed. */
@Composable
fun DownloadStatus(state: DownloadState, progress: Int, modifier: Modifier = Modifier) {
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    when (state) {
        DownloadState.NONE -> Unit
        DownloadState.DOWNLOADED -> Icon(
            Icons.Filled.DownloadDone,
            contentDescription = "Downloaded",
            tint = MaterialTheme.colorScheme.primary,
            modifier = modifier.size(16.dp),
        )
        DownloadState.FAILED -> Row(modifier, verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.ErrorOutline, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text("Download failed", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
        }
        DownloadState.QUEUED, DownloadState.DOWNLOADING -> Row(
            modifier.testTag("download_progress"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (state == DownloadState.DOWNLOADING && progress >= 0) {
                CircularProgressIndicator(progress = { progress / 100f }, strokeWidth = 2.dp, modifier = Modifier.size(14.dp))
            } else {
                CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(14.dp))
            }
            Spacer(Modifier.width(6.dp))
            Text(
                when {
                    state == DownloadState.QUEUED -> "Waiting to download"
                    progress >= 0 -> "Downloading $progress%"
                    else -> "Downloading"
                },
                style = MaterialTheme.typography.labelSmall,
                color = color,
            )
        }
    }
}

/** View-model helper so every screen's ⋮ menu can download / cancel / delete. */
class DownloadActions(
    private val scope: kotlinx.coroutines.CoroutineScope,
    private val repository: com.podlistener.download.DownloadRepository,
) {
    fun download(episodeId: Long) {
        scope.launch { repository.enqueue(episodeId) }
    }

    fun cancel(episodeId: Long) {
        scope.launch { repository.cancel(episodeId) }
    }

    fun delete(episodeId: Long) {
        scope.launch { repository.delete(episodeId) }
    }

    /** The one sensible download step for [state]: download, retry, cancel, or delete. */
    fun toggle(episodeId: Long, state: DownloadState) = when (state) {
        DownloadState.NONE, DownloadState.FAILED -> download(episodeId)
        DownloadState.QUEUED, DownloadState.DOWNLOADING -> cancel(episodeId)
        DownloadState.DOWNLOADED -> delete(episodeId)
    }

    fun menuAction(episodeId: Long, state: DownloadState) = downloadMenuAction(
        state,
        onDownload = { download(episodeId) },
        onCancel = { cancel(episodeId) },
        onDelete = { delete(episodeId) },
    )
}
