package com.podlistener.ui.queue

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.podlistener.data.FeedRepository
import com.podlistener.data.QueueAddResult
import com.podlistener.data.QueueRepository
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.data.db.QueueWithCount
import com.podlistener.playback.NowPlaying
import com.podlistener.playback.PlaybackPrefs
import com.podlistener.download.DownloadRepository
import com.podlistener.ui.common.DownloadActions
import com.podlistener.ui.common.Format
import com.podlistener.ui.common.ListEpisode
import com.podlistener.ui.common.QueuePicker
import com.podlistener.ui.common.toListEpisode
import com.podlistener.ui.podcast.PlayingMarker
import com.podlistener.data.db.EpisodeState
import com.podlistener.settings.AppSettings
import com.podlistener.settings.SwipeAction
import com.podlistener.settings.SwipeConfig
import com.podlistener.settings.SwipeScreen
import com.podlistener.ui.common.UiMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class QueueUiState(
    val loaded: Boolean = false,
    val refreshing: Boolean = false,
    val queues: List<QueueWithCount> = emptyList(),
    val selectedId: Long = DEFAULT_QUEUE_ID,
    val episodes: List<ListEpisode> = emptyList(),
    val playing: PlayingMarker? = null,
    val swipe: SwipeConfig = SwipeScreen.QUEUE.default,
) {
    val selected: QueueWithCount? get() = queues.firstOrNull { it.id == selectedId }
}

/**
 * How much listening [episodes] still hold at normal speed, not counting what was already heard:
 * "12 h 30 min left". Feeds may omit an episode's length; then it's "At least …". Null when
 * there's nothing to go by.
 */
fun queueTimeLeft(episodes: List<ListEpisode>): String? {
    val known = episodes.filter { it.durationMs > 0 }
    if (known.isEmpty()) return null
    val leftMs = known.sumOf { (it.durationMs - it.positionMs).coerceAtLeast(0) }
    val left = Format.hoursAndMinutes(leftMs)
    return when {
        known.size == episodes.size -> "$left left"
        leftMs < 60_000 -> null
        else -> "At least $left left"
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class QueueViewModel(
    private val queues: QueueRepository,
    private val feeds: FeedRepository,
    private val prefs: PlaybackPrefs,
    private val nowPlaying: StateFlow<NowPlaying?>,
    downloadRepository: DownloadRepository,
    settings: AppSettings,
    private val seekIfCurrent: (episodeId: Long, positionMs: Long) -> Unit = { _, _ -> },
) : ViewModel() {

    val downloads = DownloadActions(viewModelScope, downloadRepository)
    private val refreshing = MutableStateFlow(false)

    /** The selected tab is also the active queue: playback continues through it. */
    private val selected: StateFlow<Long> = prefs.activeQueue

    private val playing = nowPlaying.map { np -> np?.let { PlayingMarker(it.episodeId, it.isPlaying) } }
        .distinctUntilChanged()

    private val episodes = selected.flatMapLatest { id ->
        queues.observeQueue(id).map { list -> id to list.map { it.toListEpisode() } }
    }.flowOn(Dispatchers.Default)

    val state: StateFlow<QueueUiState> =
        combine(
            queues.observeQueuesWithCounts(),
            episodes,
            playing,
            settings.values.map { it.swipe(SwipeScreen.QUEUE) }.distinctUntilChanged(),
            refreshing,
        ) { all, (id, list), playing, swipe, isRefreshing ->
            QueueUiState(
                loaded = true,
                refreshing = isRefreshing,
                queues = all,
                selectedId = id,
                episodes = list,
                playing = playing,
                swipe = swipe,
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), QueueUiState())

    /** Any queue's episodes, for the queue pages beside the selected one. */
    fun episodesFor(queueId: Long): Flow<List<ListEpisode>> =
        queues.observeQueue(queueId).map { list -> list.map { it.toListEpisode() } }.flowOn(Dispatchers.Default)

    val picker = QueuePicker(viewModelScope, queues)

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

    init {
        // The remembered queue may have been deleted.
        viewModelScope.launch {
            val all = queues.observeQueuesWithCounts().first()
            if (all.none { it.id == selected.value }) select(DEFAULT_QUEUE_ID)
        }
    }

    fun select(queueId: Long) {
        prefs.activeQueueId = queueId
    }

    fun createQueue(name: String) = viewModelScope.launch {
        if (name.isBlank()) return@launch
        select(queues.createQueue(name))
    }

    fun renameQueue(queueId: Long, name: String) = viewModelScope.launch {
        if (name.isNotBlank()) queues.renameQueue(queueId, name)
    }

    fun renameSelected(name: String) = renameQueue(selected.value, name)

    fun deleteQueue(queueId: Long) = viewModelScope.launch {
        if (queueId == DEFAULT_QUEUE_ID) return@launch
        if (selected.value == queueId) select(DEFAULT_QUEUE_ID)
        queues.deleteQueue(queueId)
    }

    fun deleteSelected() = deleteQueue(selected.value)

    fun reorderQueues(orderedQueueIds: List<Long>) = viewModelScope.launch {
        queues.reorderQueues(orderedQueueIds)
    }

    fun addToQueue(episodeId: Long, queueId: Long) = viewModelScope.launch {
        val result = queues.addToQueue(queueId, episodeId)
        val name = queues.queueName(queueId)
        val message = when (result) {
            QueueAddResult.ADDED -> "Added to $name"
            QueueAddResult.MOVED -> "Moved to $name"
            QueueAddResult.ALREADY_IN_QUEUE -> "Already in $name"
        }
        _messages.send(UiMessage(message))
    }

    /** Removes from the selected queue and offers to put it back where it was. */
    fun remove(episodeId: Long) = viewModelScope.launch {
        val queueId = selected.value
        val index = queues.remove(queueId, episodeId)
        if (index < 0) return@launch
        _messages.send(
            UiMessage.undo("Removed from queue") {
                viewModelScope.launch { queues.insertAt(queueId, episodeId, index) }
            },
        )
    }

    fun playNext(episodeId: Long) = viewModelScope.launch {
        queues.addNext(selected.value, episodeId, nowPlaying.value?.episodeId)
        _messages.send(UiMessage("Will play next"))
    }

    fun togglePlayed(episode: ListEpisode) {
        if (episode.state != EpisodeState.PLAYED) {
            markPlayed(episode.id)
        } else {
            viewModelScope.launch { feeds.setPlayed(episode.id, false) }
        }
    }

    fun onSwipe(episode: ListEpisode, action: SwipeAction, queueId: Long = DEFAULT_QUEUE_ID) {
        when (action) {
            SwipeAction.NONE, SwipeAction.ADD_TO_QUEUE -> Unit
            SwipeAction.REMOVE -> remove(episode.id)
            SwipeAction.PLAY_NEXT -> playNext(episode.id)
            SwipeAction.TOGGLE_PLAYED -> togglePlayed(episode)
            SwipeAction.DOWNLOAD -> downloads.toggle(episode.id, episode.downloadState)
        }
    }
    fun reorder(ids: List<Long>) = viewModelScope.launch { queues.reorder(selected.value, ids) }
    fun moveToTop(episodeId: Long) = viewModelScope.launch { queues.moveToTop(selected.value, episodeId) }
    fun moveToBottom(episodeId: Long) = viewModelScope.launch { queues.moveToBottom(selected.value, episodeId) }
    fun markPlayed(episodeId: Long) = viewModelScope.launch {
        val change = feeds.markPlayed(episodeId)
        val removedFrom = queues.removeFromAllQueues(episodeId)
        if (change != null || removedFrom.isNotEmpty()) {
            _messages.send(
                UiMessage.undo("Marked as played") {
                    viewModelScope.launch {
                        change?.let { feeds.undoPlayed(it) }
                        removedFrom.forEach { (qId, idx) -> queues.insertAt(qId, episodeId, idx) }
                    }
                },
            )
        }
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
