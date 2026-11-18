package com.podlistener.ui.subscriptions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.podlistener.data.FeedRepository
import com.podlistener.data.SubscribeResult
import com.podlistener.data.SubscriptionFilter
import com.podlistener.data.TagRepository
import com.podlistener.data.db.FeedWithCounts
import com.podlistener.data.db.TagEntity
import com.podlistener.ui.common.TagEditor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SubscriptionsUiState(
    val feeds: List<FeedWithCounts> = emptyList(),
    val loaded: Boolean = false,
    val refreshing: Boolean = false,
    val tags: List<TagEntity> = emptyList(),
    val filter: SubscriptionFilter = SubscriptionFilter.All,
)

data class AddFeedState(
    val visible: Boolean = false,
    val url: String = "",
    val busy: Boolean = false,
    val error: String? = null,
)

sealed interface SubscriptionsEvent {
    data class OpenFeed(val feedId: Long) : SubscriptionsEvent
    data class Message(val text: String) : SubscriptionsEvent
}

@OptIn(ExperimentalCoroutinesApi::class)
class SubscriptionsViewModel(
    private val repository: FeedRepository,
    private val tags: TagRepository,
) : ViewModel() {

    private val refreshing = MutableStateFlow(false)
    private val filter = MutableStateFlow<SubscriptionFilter>(SubscriptionFilter.All)

    /** A tag filter whose tag no longer exists falls back to All. */
    private val effectiveFilter = combine(filter, tags.observeTags()) { f, all ->
        val valid = f !is SubscriptionFilter.Tag || all.any { it.id == f.tagId }
        (if (valid) f else SubscriptionFilter.All) to all
    }

    val state: StateFlow<SubscriptionsUiState> =
        combine(
            effectiveFilter.flatMapLatest { (f, all) -> tags.observeSubscriptions(f).map { Triple(it, f, all) } },
            refreshing,
        ) { (feeds, f, all), refreshing ->
            SubscriptionsUiState(feeds = feeds, loaded = true, refreshing = refreshing, tags = all, filter = f)
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SubscriptionsUiState())

    val tagEditor = TagEditor(viewModelScope, tags)

    fun setFilter(f: SubscriptionFilter) {
        filter.value = f
    }

    private val _addFeed = MutableStateFlow(AddFeedState())
    val addFeed: StateFlow<AddFeedState> = _addFeed.asStateFlow()

    private val _events = Channel<SubscriptionsEvent>(Channel.BUFFERED)
    val events = _events.receiveAsFlow()

    fun refreshAll() {
        if (refreshing.value) return
        viewModelScope.launch {
            refreshing.value = true
            try {
                val summary = repository.refreshAll()
                val text = buildString {
                    append(
                        when (summary.newEpisodes) {
                            0 -> "No new episodes"
                            1 -> "1 new episode"
                            else -> "${summary.newEpisodes} new episodes"
                        },
                    )
                    if (summary.failedFeeds.isNotEmpty()) {
                        append(" · couldn't refresh ${summary.failedFeeds.joinToString()}")
                    }
                }
                _events.send(SubscriptionsEvent.Message(text))
            } finally {
                refreshing.value = false
            }
        }
    }

    fun showAddFeed() = _addFeed.update { AddFeedState(visible = true) }
    fun dismissAddFeed() = _addFeed.update { if (it.busy) it else AddFeedState() }
    fun onUrlChange(url: String) = _addFeed.update { it.copy(url = url, error = null) }

    fun subscribe() {
        val current = _addFeed.value
        if (current.busy) return
        _addFeed.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            when (val result = repository.subscribe(current.url)) {
                is SubscribeResult.Subscribed -> {
                    _addFeed.value = AddFeedState()
                    _events.send(SubscriptionsEvent.OpenFeed(result.feedId))
                }
                is SubscribeResult.AlreadySubscribed -> {
                    _addFeed.value = AddFeedState()
                    _events.send(SubscriptionsEvent.Message("You're already subscribed"))
                    _events.send(SubscriptionsEvent.OpenFeed(result.feedId))
                }
                is SubscribeResult.Failed -> _addFeed.update { it.copy(busy = false, error = result.message) }
            }
        }
    }

    fun unsubscribe(feedId: Long) {
        viewModelScope.launch { repository.unsubscribe(feedId) }
    }
}
