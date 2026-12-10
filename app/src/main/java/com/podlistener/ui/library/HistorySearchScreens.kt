package com.podlistener.ui.library

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.podlistener.data.FeedRepository
import com.podlistener.data.QueueRepository
import com.podlistener.ui.common.Format
import com.podlistener.data.db.FeedEntity
import com.podlistener.playback.NowPlaying
import com.podlistener.ui.common.CollectMessages
import com.podlistener.ui.common.EpisodeCard
import com.podlistener.ui.common.MenuAction
import com.podlistener.ui.common.UiMessage
import com.podlistener.data.db.EpisodeState
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import com.podlistener.ui.common.ListEpisode
import com.podlistener.ui.common.toListEpisode
import com.podlistener.ui.podcast.PlayingMarker
import com.podlistener.ui.subscriptions.Cover
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

private fun Flow<NowPlaying?>.markers() =
    map { np -> np?.let { PlayingMarker(it.episodeId, it.isPlaying) } }.distinctUntilChanged()

// ---- History ----

data class HistoryUiState(
    val loaded: Boolean = false,
    val episodes: List<ListEpisode> = emptyList(),
    val playing: PlayingMarker? = null,
    /** Episodes in some queue. */
    val queued: Set<Long> = emptySet(),
) {
    /** "Put back" is for episodes finished or skipped by mistake: played, or no longer queued. */
    fun canPutBack(episode: ListEpisode) = episode.state == EpisodeState.PLAYED || episode.id !in queued
}

class HistoryViewModel(
    private val feeds: FeedRepository,
    private val nowPlaying: StateFlow<NowPlaying?>,
    private val seekIfCurrent: (episodeId: Long, positionMs: Long) -> Unit = { _, _ -> },
    private val queues: QueueRepository,
    /** The "near the end" setting: a played episode stopped this close to the end had finished. */
    private val nearEndMs: () -> Long,
) : ViewModel() {
    private val _messages = Channel<UiMessage>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    val state: StateFlow<HistoryUiState> = combine(
        feeds.observeHistory().map { list -> list.map { it.toListEpisode() } }.flowOn(Dispatchers.Default),
        nowPlaying.markers(),
        queues.observeQueuedEpisodeIds(),
    ) { episodes, playing, queued -> HistoryUiState(true, episodes, playing, queued) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HistoryUiState())

    /**
     * "Put back": an episode skipped or finished by mistake goes back into the queue it left, next
     * up, and a played one is unplayed again at the position it had.
     */
    fun putBack(episodeId: Long) = viewModelScope.launch {
        val result = queues.putBack(episodeId, nearEndMs(), playingEpisodeId = nowPlaying.value?.episodeId)
            ?: return@launch
        if (result.unmarkedAt != null) seekIfCurrent(episodeId, result.positionMs)
        val at = if (result.positionMs > 0) " at ${Format.clock(result.positionMs)}" else ""
        _messages.send(
            UiMessage.undo("Put back in ${queues.queueName(result.queueId)}$at") {
                viewModelScope.launch {
                    // Started listening to it again meanwhile: that's not undone.
                    if (nowPlaying.value?.let { it.episodeId == episodeId && it.isPlaying } == true) return@launch
                    if (queues.undoPutBack(result) && result.unmarkedAt != null) seekIfCurrent(episodeId, 0)
                }
            },
        )
    }

    fun clear() {
        viewModelScope.launch { feeds.clearHistory() }
    }

    /** Back to the start; a played episode becomes unplayed. */
    fun resetPosition(episodeId: Long) = viewModelScope.launch {
        seekIfCurrent(episodeId, 0)
        val change = feeds.resetPosition(episodeId) ?: return@launch
        _messages.send(
            UiMessage.undo("Playback position reset") {
                viewModelScope.launch {
                    feeds.undoResetPosition(change)
                    seekIfCurrent(episodeId, change.previousPosition)
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryRoute(
    viewModel: HistoryViewModel,
    onBack: () -> Unit,
    onOpenEpisode: (Long) -> Unit,
    onPlay: (Long) -> Unit,
    onPause: () -> Unit,
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    CollectMessages(viewModel.messages, snackbarHostState)
    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text("History") },
                navigationIcon = { BackButton(onBack) },
                actions = { if (state.episodes.isNotEmpty()) TextButton(onClick = viewModel::clear) { Text("Clear") } },
            )
        },
    ) { padding ->
        if (state.loaded && state.episodes.isEmpty()) {
            Text(
                "Episodes you play show up here.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(padding).padding(24.dp).testTag("history_empty"),
            )
            return@Scaffold
        }
        LazyColumn(Modifier.fillMaxSize().padding(padding).testTag("history_list")) {
            items(state.episodes, key = { it.id }) { episode ->
                EpisodeRowFor(
                    episode,
                    state.playing,
                    onOpenEpisode,
                    onPlay,
                    onPause,
                    "history_item_${episode.id}",
                    actions = listOfNotNull(
                        if (state.canPutBack(episode)) MenuAction("Put back in queue") { viewModel.putBack(episode.id) } else null,
                        if (episode.positionMs > 0 || episode.state == EpisodeState.PLAYED) {
                            MenuAction("Reset playback position") { viewModel.resetPosition(episode.id) }
                        } else {
                            null
                        },
                    ),
                )
                HorizontalDivider()
            }
        }
    }
}

// ---- Search ----

data class SearchUiState(
    val query: String = "",
    val podcasts: List<FeedEntity> = emptyList(),
    val episodes: List<ListEpisode> = emptyList(),
    val playing: PlayingMarker? = null,
    val searched: Boolean = false,
)

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class SearchViewModel(private val feeds: FeedRepository, nowPlaying: StateFlow<NowPlaying?>) : ViewModel() {
    private val query = MutableStateFlow("")
    val queryText: StateFlow<String> = query.asStateFlow()

    private val results = query.debounce(200).map { it.trim() }.distinctUntilChanged().flatMapLatest { q ->
        if (q.length < 2) {
            flowOf(Triple(q, emptyList<FeedEntity>(), emptyList<ListEpisode>()))
        } else {
            combine(feeds.searchFeeds(q), feeds.searchEpisodes(q)) { p, e -> Triple(q, p, e.map { it.toListEpisode() }) }
        }
    }.flowOn(Dispatchers.Default)

    val state: StateFlow<SearchUiState> = combine(results, nowPlaying.markers()) { (q, p, e), playing ->
        SearchUiState(q, p, e, playing, searched = q.length >= 2)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SearchUiState())

    fun setQuery(q: String) {
        query.value = q
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchRoute(
    viewModel: SearchViewModel,
    onBack: () -> Unit,
    onOpenPodcast: (Long) -> Unit,
    onOpenEpisode: (Long) -> Unit,
    onPlay: (Long) -> Unit,
    onPause: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val query by viewModel.queryText.collectAsStateWithLifecycle()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { BackButton(onBack) },
                title = {
                    TextField(
                        value = query,
                        onValueChange = viewModel::setQuery,
                        placeholder = { Text("Search your podcasts") },
                        singleLine = true,
                        trailingIcon = {
                            if (query.isNotEmpty()) {
                                IconButton(onClick = { viewModel.setQuery("") }) {
                                    Icon(Icons.Filled.Close, contentDescription = "Clear search")
                                }
                            }
                        },
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = Color.Transparent,
                            unfocusedContainerColor = Color.Transparent,
                        ),
                        modifier = Modifier.fillMaxWidth().focusRequester(focus).testTag("search_field"),
                    )
                },
            )
        },
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding).testTag("search_results")) {
            if (state.searched && state.podcasts.isEmpty() && state.episodes.isEmpty()) {
                item { Text("Nothing found for \"${state.query}\".", modifier = Modifier.padding(24.dp).testTag("search_empty")) }
            }
            if (state.podcasts.isNotEmpty()) {
                item { SectionHeader("Podcasts") }
                items(state.podcasts, key = { "p${it.id}" }) { feed ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenPodcast(feed.id) }
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                            .testTag("search_podcast_${feed.id}"),
                    ) {
                        Cover(feed.imageUrl, null, Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)))
                        Spacer(Modifier.width(12.dp))
                        Text(feed.title, style = MaterialTheme.typography.titleSmall)
                    }
                }
            }
            if (state.episodes.isNotEmpty()) {
                item { SectionHeader("Episodes") }
                items(state.episodes, key = { "e${it.id}" }) { episode ->
                    EpisodeRowFor(episode, state.playing, onOpenEpisode, onPlay, onPause, "search_episode_${episode.id}")
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
    )
}

@Composable
private fun BackButton(onBack: () -> Unit) {
    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
}

@Composable
private fun EpisodeRowFor(
    episode: ListEpisode,
    playing: PlayingMarker?,
    onOpenEpisode: (Long) -> Unit,
    onPlay: (Long) -> Unit,
    onPause: () -> Unit,
    tag: String,
    actions: List<MenuAction> = emptyList(),
) {
    val isPlaying = playing?.episodeId == episode.id && playing.isPlaying
    EpisodeCard(
        episode = episode,
        isPlaying = isPlaying,
        onPlayPause = { if (isPlaying) onPause() else onPlay(episode.id) },
        actions = actions,
        onClick = { onOpenEpisode(episode.id) },
        modifier = Modifier.testTag(tag),
    )
}
