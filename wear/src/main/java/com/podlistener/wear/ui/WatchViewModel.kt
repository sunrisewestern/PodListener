package com.podlistener.wear.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.podlistener.wear.data.WatchEpisodeEntity
import com.podlistener.wear.data.WatchQueueEpisode
import com.podlistener.wear.data.WatchQueueWithCount
import com.podlistener.wear.data.WatchRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class WatchUiState(
    /** False until the first read of the watch database. */
    val loaded: Boolean = false,
    /** False until the first snapshot from the phone has arrived. */
    val synced: Boolean = false,
    val queues: List<WatchQueueWithCount> = emptyList(),
    val activeQueue: WatchQueueWithCount? = null,
    val episodes: List<WatchQueueEpisode> = emptyList(),
    /** The phone's current episode if we have it, else the top of the active queue. */
    val current: WatchEpisodeEntity? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
class WatchViewModel(private val repository: WatchRepository) : ViewModel() {
    private val meta = repository.observeMeta()

    // The phone's current episode can be outside the active queue, so it's observed on its own.
    private val nowPlaying: Flow<WatchEpisodeEntity?> = meta.map { it?.nowPlayingEpisodeId }.distinctUntilChanged()
        .flatMapLatest { id -> if (id == null) flowOf(null) else repository.observeEpisode(id) }

    val state: StateFlow<WatchUiState> = combine(
        meta,
        repository.observeQueues(),
        repository.observeActiveQueue(),
        nowPlaying,
    ) { meta, queues, episodes, nowPlaying ->
        WatchUiState(
            loaded = true,
            synced = meta != null,
            queues = queues,
            activeQueue = queues.firstOrNull { it.id == meta?.activeQueueId },
            episodes = episodes,
            current = nowPlaying ?: episodes.firstOrNull()?.episode,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), WatchUiState())

    fun episode(id: Long): Flow<WatchEpisodeEntity?> = repository.observeEpisode(id)

    fun selectQueue(queueId: Long) {
        viewModelScope.launch { repository.selectQueue(queueId) }
    }
}
