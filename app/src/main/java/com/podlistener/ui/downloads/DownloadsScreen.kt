package com.podlistener.ui.downloads

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.podlistener.data.db.DownloadState
import com.podlistener.download.DownloadRepository
import com.podlistener.playback.NowPlaying
import com.podlistener.ui.common.DownloadActions
import com.podlistener.ui.common.EpisodeCard
import com.podlistener.ui.common.ListEpisode
import com.podlistener.ui.common.MenuAction
import com.podlistener.ui.common.toListEpisode
import com.podlistener.ui.inbox.SwipeToRemove
import com.podlistener.ui.podcast.PlayingMarker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

data class DownloadsUiState(
    val loaded: Boolean = false,
    val episodes: List<ListEpisode> = emptyList(),
    val playing: PlayingMarker? = null,
)

class DownloadsViewModel(repository: DownloadRepository, nowPlaying: StateFlow<NowPlaying?>) : ViewModel() {
    val actions = DownloadActions(viewModelScope, repository)

    val state: StateFlow<DownloadsUiState> = combine(
        repository.observeDownloads().map { list -> list.map { it.toListEpisode() } }.flowOn(Dispatchers.Default),
        nowPlaying.map { np -> np?.let { PlayingMarker(it.episodeId, it.isPlaying) } }.distinctUntilChanged(),
    ) { episodes, playing -> DownloadsUiState(true, episodes, playing) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), DownloadsUiState())
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsRoute(
    viewModel: DownloadsViewModel,
    snackbarHostState: SnackbarHostState,
    onPlay: (Long) -> Unit,
    onPause: () -> Unit,
    onOpenEpisode: (Long) -> Unit = {},
    onBack: () -> Unit = {},
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Downloads") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        if (state.loaded && state.episodes.isEmpty()) {
            EmptyDownloads(Modifier.padding(padding))
            return@Scaffold
        }
        LazyColumn(Modifier.fillMaxSize().padding(padding).testTag("downloads_list")) {
            items(state.episodes, key = { it.id }) { episode ->
                // Swiping deletes a finished download or cancels a running one.
                SwipeToRemove(
                    label = if (episode.downloadState == DownloadState.DOWNLOADED) "Delete" else "Cancel",
                    onRemove = {
                        if (episode.downloadState == DownloadState.DOWNLOADED) {
                            viewModel.actions.delete(episode.id)
                        } else {
                            viewModel.actions.cancel(episode.id)
                        }
                    },
                ) {
                    EpisodeCard(
                        episode = episode,
                        isPlaying = state.playing?.episodeId == episode.id && state.playing?.isPlaying == true,
                        onPlayPause = {
                            val playing = state.playing
                            if (playing?.episodeId == episode.id && playing.isPlaying) onPause() else onPlay(episode.id)
                        },
                        actions = listOf(viewModel.actions.menuAction(episode.id, episode.downloadState)) +
                            if (episode.downloadState == DownloadState.FAILED) {
                                listOf(MenuAction("Remove from list") { viewModel.actions.cancel(episode.id) })
                            } else {
                                emptyList()
                            },
                        onClick = { onOpenEpisode(episode.id) },
                        modifier = Modifier
                            .background(MaterialTheme.colorScheme.surface)
                            .testTag("download_item_${episode.id}"),
                    )
                }
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun EmptyDownloads(modifier: Modifier) {
    Column(
        modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(Icons.Filled.Download, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(12.dp))
        Text("No downloads", style = MaterialTheme.typography.titleMedium)
        Text(
            "Download episodes from their ⋮ menu to listen offline. They're removed once you've finished them.",
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
