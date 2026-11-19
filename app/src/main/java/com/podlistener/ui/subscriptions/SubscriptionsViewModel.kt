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
import com.podlistener.ui.podcast.PodcastSettingField
import com.podlistener.ui.podcast.PodcastSettings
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
    /** Multi-selection; empty = not selecting. */
    val selected: Set<Long> = emptySet(),
) {
    val selecting: Boolean get() = selected.isNotEmpty()
    val filterTag: TagEntity? get() = (filter as? SubscriptionFilter.Tag)?.let { f -> tags.firstOrNull { it.id == f.tagId } }
}

/** The "podcast settings for several podcasts" dialog. */
data class BulkSettingsState(
    val title: String,
    val note: String,
    val feedIds: List<Long>,
    val initial: PodcastSettings,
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
    private val selection = MutableStateFlow<Set<Long>>(emptySet())

    /** A tag filter whose tag no longer exists falls back to All. */
    private val effectiveFilter = combine(filter, tags.observeTags()) { f, all ->
        val valid = f !is SubscriptionFilter.Tag || all.any { it.id == f.tagId }
        (if (valid) f else SubscriptionFilter.All) to all
    }

    val state: StateFlow<SubscriptionsUiState> =
        combine(
            effectiveFilter.flatMapLatest { (f, all) -> tags.observeSubscriptions(f).map { Triple(it, f, all) } },
            refreshing,
            selection,
        ) { (feeds, f, all), refreshing, selected ->
            // Only what's on screen can be selected (a filter change or unsubscribe drops the rest).
            val visible = selected.filterTo(mutableSetOf()) { id -> feeds.any { it.id == id } }
            SubscriptionsUiState(
                feeds = feeds,
                loaded = true,
                refreshing = refreshing,
                tags = all,
                filter = f,
                selected = visible,
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SubscriptionsUiState())

    val tagEditor = TagEditor(viewModelScope, tags)

    fun setFilter(f: SubscriptionFilter) {
        filter.value = f
        selection.value = emptySet()
    }

    // ---- multi-select ----

    /** Starts from what's visibly selected, so podcasts that left the grid don't linger in the selection. */
    fun toggleSelected(feedId: Long) {
        val visible = state.value.selected
        selection.value = if (feedId in visible) visible - feedId else visible + feedId
    }
    fun selectAll() {
        selection.value = state.value.feeds.map { it.id }.toSet()
    }
    fun clearSelection() {
        selection.value = emptySet()
    }

    private fun selectedIds(): List<Long> = state.value.selected.toList()

    fun unsubscribeSelected() {
        val ids = selectedIds()
        clearSelection()
        viewModelScope.launch {
            repository.unsubscribeAll(ids)
            _events.send(SubscriptionsEvent.Message(if (ids.size == 1) "Unsubscribed" else "Unsubscribed from ${ids.size} podcasts"))
        }
    }

    fun editTagsOfSelected() {
        val ids = selectedIds()
        if (ids.isEmpty()) return
        val title = if (ids.size == 1) state.value.feeds.firstOrNull { it.id == ids[0] }?.title ?: "1 podcast" else "${ids.size} podcasts"
        tagEditor.openMany(ids, title)
        clearSelection()
    }

    // ---- settings for several podcasts ----

    private val _bulkSettings = MutableStateFlow<BulkSettingsState?>(null)
    val bulkSettings: StateFlow<BulkSettingsState?> = _bulkSettings.asStateFlow()

    fun openSettingsForSelected() {
        val ids = selectedIds()
        openBulkSettings(
            ids,
            if (ids.size == 1) "Settings for 1 podcast" else "Settings for ${ids.size} podcasts",
            if (ids.size == 1) "Applies to the selected podcast." else "Applies to the ${ids.size} selected podcasts.",
        )
    }

    /** Settings for every podcast with the tag currently filtered on. */
    fun openSettingsForTag() {
        val tag = state.value.filterTag ?: return
        val ids = state.value.feeds.map { it.id }
        openBulkSettings(
            ids,
            "Settings for \"${tag.name}\"",
            if (ids.size == 1) "Applies to the 1 podcast tagged ${tag.name}." else "Applies to the ${ids.size} podcasts tagged ${tag.name}.",
        )
    }

    private fun openBulkSettings(ids: List<Long>, title: String, note: String) {
        if (ids.isEmpty()) return
        viewModelScope.launch {
            val initial = PodcastSettings.common(repository.getFeeds(ids))
            _bulkSettings.value = BulkSettingsState(title, note, ids, initial)
        }
    }

    fun dismissBulkSettings() {
        _bulkSettings.value = null
    }

    /**
     * Writes only what the user changed in the dialog: a setting left as shown keeps each podcast's
     * own value (they may differ, in which case the dialog showed the default).
     */
    fun saveBulkSettings(settings: PodcastSettings) {
        val target = _bulkSettings.value ?: return
        _bulkSettings.value = null
        clearSelection()
        val changed = settings.changedFields
        viewModelScope.launch {
            repository.getFeeds(target.feedIds).forEach { feed ->
                val own = PodcastSettings.of(feed)
                repository.updateFeedSettings(
                    feed.id,
                    speed = if (PodcastSettingField.SPEED in changed) settings.speed else own.speed,
                    skipIntro = if (PodcastSettingField.SKIP_INTRO in changed) settings.skipIntroSeconds else own.skipIntroSeconds,
                    skipEnding = if (PodcastSettingField.SKIP_ENDING in changed) settings.skipEndingSeconds else own.skipEndingSeconds,
                    autoDownload = if (PodcastSettingField.AUTO_DOWNLOAD in changed) settings.autoDownload else own.autoDownload,
                )
                repository.setUpdatePrefs(
                    feed.id,
                    keepUpdated = if (PodcastSettingField.KEEP_UPDATED in changed) settings.keepUpdated else own.keepUpdated,
                    notifyNewEpisodes = if (PodcastSettingField.NOTIFY in changed) settings.notifyNewEpisodes else own.notifyNewEpisodes,
                )
            }
            val n = target.feedIds.size
            _events.send(SubscriptionsEvent.Message(if (n == 1) "Saved settings for 1 podcast" else "Saved settings for $n podcasts"))
        }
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
