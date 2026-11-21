package com.podlistener.ui.inbox

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.podlistener.data.FeedRepository
import com.podlistener.data.QueueAddResult
import com.podlistener.data.QueueRepository
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.data.db.QueueEntity
import com.podlistener.playback.NowPlaying
import com.podlistener.playback.PlaybackPrefs
import com.podlistener.download.DownloadRepository
import com.podlistener.ui.common.DownloadActions
import com.podlistener.ui.common.ListEpisode
import com.podlistener.ui.common.toListEpisode
import com.podlistener.ui.podcast.PlayingMarker
import com.podlistener.settings.AppSettings
import com.podlistener.settings.SwipeAction
import com.podlistener.settings.SwipeConfig
import com.podlistener.settings.SwipeScreen
import com.podlistener.ui.common.UiMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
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
    val refreshing: Boolean = false,
    val episodes: List<ListEpisode> = emptyList(),
    val playing: PlayingMarker? = null,
    val swipe: SwipeConfig = SwipeScreen.INBOX.default,
    val queues: List<QueueEntity> = emptyList(),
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
    private val refreshing = MutableStateFlow(false)

    private val playing = nowPlaying.map { np -> np?.let { PlayingMarker(it.episodeId, it.isPlaying) } }
        .distinctUntilChanged()

    val state: StateFlow<InboxUiState> = combine(
        queues.observeInbox().map { list -> list.map { it.toListEpisode() } }.flowOn(Dispatchers.Default),
        playing,
        settings.values.map { it.swipe(SwipeScreen.INBOX) }.distinctUntilChanged(),
        queues.observeQueues(),
        refreshing,
    ) { episodes, playing, swipe, queueList, isRefreshing ->
        InboxUiState(
            loaded = true,
            refreshing = isRefreshing,
            episodes = episodes,
            playing = playing,
            swipe = swipe,
            queues = queueList,
        )
    }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), InboxUiState())

    private val _messages = Channel<UiMessage>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    fun refreshAll() {
        if (refreshing.value) return
        viewModelScope.launch {
            refreshing.value = true
            try {
                val summary = feeds.refreshAll()
                _messages.send(UiMessage(summary.message()))
            } finally {
                refreshing.value = false
            }
        }
    }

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

    fun addToQueue(episodeId: Long, queueId: Long = DEFAULT_QUEUE_ID) = viewModelScope.launch {
        val result = queues.addToQueue(queueId, episodeId)
        val name = queues.queueName(queueId)
        val message = when (result) {
            QueueAddResult.ADDED -> "Added to $name"
            QueueAddResult.MOVED -> "Moved to $name"
            QueueAddResult.ALREADY_IN_QUEUE -> "Already in $name"
        }
        _messages.send(UiMessage(message))
    }

    fun markPlayed(episodeId: Long) = viewModelScope.launch {
        val change = feeds.markPlayed(episodeId) ?: return@launch
        _messages.send(
            UiMessage.undo("Marked as played") {
                viewModelScope.launch { feeds.undoPlayed(change) }
            },
        )
    }

    /** Swiping a row. Every action here except downloading takes the episode out of the inbox. */
    fun onSwipe(episode: ListEpisode, action: SwipeAction, queueId: Long = DEFAULT_QUEUE_ID) {
        when (action) {
            SwipeAction.NONE -> Unit
            SwipeAction.REMOVE -> remove(episode.id)
            SwipeAction.ADD_TO_QUEUE -> addToQueue(episode.id, queueId)
            SwipeAction.PLAY_NEXT -> playNext(episode.id)
            SwipeAction.TOGGLE_PLAYED -> markPlayed(episode.id)
            SwipeAction.DOWNLOAD -> downloads.toggle(episode.id, episode.downloadState)
        }
    }
}
