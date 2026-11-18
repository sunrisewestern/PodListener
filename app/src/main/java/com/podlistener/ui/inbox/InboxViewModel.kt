package com.podlistener.ui.inbox

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.podlistener.data.FeedRepository
import com.podlistener.data.QueueRepository
import com.podlistener.playback.NowPlaying
import com.podlistener.playback.PlaybackPrefs
import com.podlistener.download.DownloadRepository
import com.podlistener.ui.common.DownloadActions
import com.podlistener.ui.common.ListEpisode
import com.podlistener.ui.common.QueuePicker
import com.podlistener.ui.common.toListEpisode
import com.podlistener.ui.podcast.PlayingMarker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class InboxUiState(
    val loaded: Boolean = false,
    val episodes: List<ListEpisode> = emptyList(),
    val playing: PlayingMarker? = null,
)

class InboxViewModel(
    private val queues: QueueRepository,
    private val feeds: FeedRepository,
    private val prefs: PlaybackPrefs,
    private val nowPlaying: StateFlow<NowPlaying?>,
    downloadRepository: DownloadRepository,
) : ViewModel() {

    val downloads = DownloadActions(viewModelScope, downloadRepository)

    private val playing = nowPlaying.map { np -> np?.let { PlayingMarker(it.episodeId, it.isPlaying) } }
        .distinctUntilChanged()

    val state: StateFlow<InboxUiState> = combine(
        queues.observeInbox().map { list -> list.map { it.toListEpisode() } }.flowOn(Dispatchers.Default),
        playing,
    ) { episodes, playing -> InboxUiState(loaded = true, episodes = episodes, playing = playing) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), InboxUiState())

    val picker = QueuePicker(viewModelScope, queues)

    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    fun remove(episodeId: Long) = viewModelScope.launch { queues.removeFromInbox(episodeId) }

    fun clearAll() = viewModelScope.launch {
        queues.clearInbox()
        _messages.send("Inbox cleared")
    }

    fun playNext(episodeId: Long) = viewModelScope.launch {
        queues.addNext(prefs.activeQueueId, episodeId, nowPlaying.value?.episodeId)
        _messages.send("Will play next")
    }

    fun markPlayed(episodeId: Long) = viewModelScope.launch { feeds.setPlayed(episodeId, true) }
}
