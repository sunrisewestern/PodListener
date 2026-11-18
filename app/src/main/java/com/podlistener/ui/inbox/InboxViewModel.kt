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
import com.podlistener.settings.AppSettings
import com.podlistener.settings.SwipeAction
import com.podlistener.settings.SwipeConfig
import com.podlistener.settings.SwipeScreen
import com.podlistener.ui.common.UiMessage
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
    val swipe: SwipeConfig = SwipeScreen.INBOX.default,
)

class InboxViewModel(
    private val queues: QueueRepository,
    private val feeds: FeedRepository,
    private val prefs: PlaybackPrefs,
    private val nowPlaying: StateFlow<NowPlaying?>,
    downloadRepository: DownloadRepository,
    settings: AppSettings,
) : ViewModel() {

    val downloads = DownloadActions(viewModelScope, downloadRepository)

    private val playing = nowPlaying.map { np -> np?.let { PlayingMarker(it.episodeId, it.isPlaying) } }
        .distinctUntilChanged()

    val state: StateFlow<InboxUiState> = combine(
        queues.observeInbox().map { list -> list.map { it.toListEpisode() } }.flowOn(Dispatchers.Default),
        playing,
        settings.values.map { it.swipe(SwipeScreen.INBOX) }.distinctUntilChanged(),
    ) { episodes, playing, swipe -> InboxUiState(loaded = true, episodes = episodes, playing = playing, swipe = swipe) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), InboxUiState())

    val picker = QueuePicker(viewModelScope, queues)

    private val _messages = Channel<UiMessage>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    /** Removes from the inbox and offers to undo. */
    fun remove(episodeId: Long) = viewModelScope.launch {
        val removal = queues.removeFromInbox(episodeId) ?: return@launch
        _messages.send(
            UiMessage.undo("Removed from inbox") {
                viewModelScope.launch { queues.returnToInbox(removal) }
            },
        )
    }

    fun clearAll() = viewModelScope.launch {
        queues.clearInbox()
        _messages.send(UiMessage("Inbox cleared"))
    }

    fun playNext(episodeId: Long) = viewModelScope.launch {
        queues.addNext(prefs.activeQueueId, episodeId, nowPlaying.value?.episodeId)
        _messages.send(UiMessage("Will play next"))
    }

    fun addToActiveQueue(episodeId: Long) = viewModelScope.launch {
        queues.add(prefs.activeQueueId, episodeId)
        _messages.send(UiMessage("Added to queue"))
    }

    fun markPlayed(episodeId: Long) = viewModelScope.launch { feeds.setPlayed(episodeId, true) }

    /** Swiping a row. Every action here except downloading takes the episode out of the inbox. */
    fun onSwipe(episode: ListEpisode, action: SwipeAction) {
        when (action) {
            SwipeAction.NONE -> Unit
            SwipeAction.REMOVE -> remove(episode.id)
            SwipeAction.ADD_TO_QUEUE -> addToActiveQueue(episode.id)
            SwipeAction.PLAY_NEXT -> playNext(episode.id)
            SwipeAction.TOGGLE_PLAYED -> markPlayed(episode.id)
            SwipeAction.DOWNLOAD -> downloads.toggle(episode.id, episode.downloadState)
        }
    }
}
