package com.podlistener.ui.podcast

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.podlistener.data.FeedRepository
import com.podlistener.data.db.EpisodeEntity
import com.podlistener.data.db.DownloadState
import com.podlistener.data.db.EpisodeState
import com.podlistener.download.DownloadRepository
import com.podlistener.ui.common.DownloadActions
import com.podlistener.data.db.FeedEntity
import com.podlistener.data.feed.FeedFetchException
import com.podlistener.data.feed.FeedParseException
import com.podlistener.data.QueueAddResult
import com.podlistener.data.QueueRepository
import com.podlistener.data.TagRepository
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.data.db.QueueEntity
import com.podlistener.ui.common.TagEditor
import com.podlistener.ui.common.UiMessage
import com.podlistener.playback.NowPlaying
import com.podlistener.playback.PlaybackPrefs
import com.podlistener.ui.common.Format
import com.podlistener.settings.AppSettings
import com.podlistener.settings.SwipeAction
import com.podlistener.settings.SwipeConfig
import com.podlistener.settings.SwipeScreen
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

data class EpisodeItem(
    val id: Long,
    val title: String,
    /** Plain-text show notes. */
    val notes: String,
    val date: String,
    val duration: String,
    val state: EpisodeState,
    val positionMs: Long,
    val durationMs: Long,
    val downloadState: DownloadState = DownloadState.NONE,
    val downloadProgress: Int = 0,
)

/** Which episode the player has, so rows can show play vs pause. */
data class PlayingMarker(val episodeId: Long, val isPlaying: Boolean)

data class PodcastHeader(
    val title: String,
    val author: String?,
    val description: String,
    val imageUrl: String?,
)

data class PodcastUiState(
    val loaded: Boolean = false,
    /** Null once loaded means the feed was removed. */
    val header: PodcastHeader? = null,
    val episodes: List<EpisodeItem> = emptyList(),
    val refreshing: Boolean = false,
    val playing: PlayingMarker? = null,
    val tags: List<String> = emptyList(),
    val swipe: SwipeConfig = SwipeScreen.PODCAST.default,
    val queues: List<QueueEntity> = emptyList(),
)

class PodcastViewModel(
    val feedId: Long,
    private val repository: FeedRepository,
    private val queues: QueueRepository,
    private val prefs: PlaybackPrefs,
    private val nowPlaying: StateFlow<NowPlaying?>,
    downloadRepository: DownloadRepository,
    tagRepository: TagRepository,
    settings: AppSettings,
) : ViewModel() {

    val tagEditor = TagEditor(viewModelScope, tagRepository)

    /** The raw feed, for the per-podcast settings dialog. */
    val feed: StateFlow<FeedEntity?> = repository.observeFeed(feedId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun saveSettings(settings: PodcastSettings) {
        viewModelScope.launch {
            repository.updateFeedSettings(
                feedId,
                settings.speed,
                settings.skipIntroSeconds,
                settings.skipEndingSeconds,
                settings.autoDownload,
            )
            repository.setUpdatePrefs(feedId, settings.keepUpdated, settings.notifyNewEpisodes)
            repository.rename(feedId, settings.customTitle)
            _messages.send(UiMessage("Podcast settings saved"))
        }
    }
    private val tagNames = tagRepository.observeTagNames(feedId)

    val downloads = DownloadActions(viewModelScope, downloadRepository)

    fun playNext(episodeId: Long) {
        viewModelScope.launch {
            queues.addNext(prefs.activeQueueId, episodeId, nowPlaying.value?.episodeId)
            _messages.send(UiMessage("Will play next"))
        }
    }

    private val refreshing = MutableStateFlow(false)

    private val header = repository.observeFeed(feedId).map { it?.toHeader() }.flowOn(Dispatchers.Default)
    private val episodes = repository.observeEpisodes(feedId)
        .map { list -> list.map { it.toItem() } }
        .flowOn(Dispatchers.Default)

    private val playing = nowPlaying.map { np -> np?.let { PlayingMarker(it.episodeId, it.isPlaying) } }
        .distinctUntilChanged()

    val state: StateFlow<PodcastUiState> =
        combine(
            combine(header, episodes, refreshing) { h, e, r -> Triple(h, e, r) },
            playing,
            tagNames,
            settings.values.map { it.swipe(SwipeScreen.PODCAST) }.distinctUntilChanged(),
            queues.observeQueues(),
        ) { (header, episodes, refreshing), playing, tags, swipe, queueList ->
            PodcastUiState(
                loaded = true,
                header = header,
                episodes = episodes,
                refreshing = refreshing,
                playing = playing,
                tags = tags,
                swipe = swipe,
                queues = queueList,
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PodcastUiState())

    private val _messages = Channel<UiMessage>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    fun refresh() {
        if (refreshing.value) return
        viewModelScope.launch {
            refreshing.value = true
            val message = try {
                when (val n = repository.refresh(feedId)) {
                    0 -> "No new episodes"
                    1 -> "1 new episode"
                    else -> "$n new episodes"
                }
            } catch (e: FeedFetchException) {
                e.message ?: "Refresh failed"
            } catch (e: FeedParseException) {
                e.message ?: "Refresh failed"
            } finally {
                refreshing.value = false
            }
            _messages.send(UiMessage(message))
        }
    }

    fun setPlayed(episodeId: Long, played: Boolean) {
        viewModelScope.launch {
            if (played) {
                val change = repository.markPlayed(episodeId) ?: return@launch
                _messages.send(
                    UiMessage.undo("Marked as played") {
                        viewModelScope.launch { repository.undoPlayed(change) }
                    },
                )
            } else {
                repository.setPlayed(episodeId, false)
            }
        }
    }

    fun addToQueue(episodeId: Long, queueId: Long = DEFAULT_QUEUE_ID) {
        viewModelScope.launch {
            val result = queues.addToQueue(queueId, episodeId)
            val name = queues.queueName(queueId)
            val message = when (result) {
                QueueAddResult.ADDED -> "Added to $name"
                QueueAddResult.MOVED -> "Moved to $name"
                QueueAddResult.ALREADY_IN_QUEUE -> "Already in $name"
            }
            _messages.send(UiMessage(message))
        }
    }

    fun removeFromInbox(episodeId: Long) {
        viewModelScope.launch {
            queues.removeFromInbox(episodeId)
        }
    }

    fun onSwipe(episode: EpisodeItem, action: SwipeAction, queueId: Long = DEFAULT_QUEUE_ID) {
        when (action) {
            SwipeAction.NONE, SwipeAction.REMOVE -> Unit
            SwipeAction.ADD_TO_QUEUE -> addToQueue(episode.id, queueId)
            SwipeAction.PLAY_NEXT -> playNext(episode.id)
            SwipeAction.TOGGLE_PLAYED -> setPlayed(episode.id, episode.state != EpisodeState.PLAYED)
            SwipeAction.DOWNLOAD -> downloads.toggle(episode.id, episode.downloadState)
        }
    }

    /** The screen navigates back when the feed flow reports the feed is gone. */
    fun unsubscribe() {
        viewModelScope.launch { repository.unsubscribe(feedId) }
    }
}

private fun FeedEntity.toHeader() = PodcastHeader(
    title = title,
    author = author,
    description = Format.plainText(description),
    imageUrl = imageUrl,
)

private fun EpisodeEntity.toItem() = EpisodeItem(
    id = id,
    title = title,
    notes = Format.plainText(description),
    date = Format.date(pubDate),
    duration = Format.duration(duration),
    state = state,
    positionMs = position,
    durationMs = duration,
    downloadState = downloadState,
    downloadProgress = downloadProgress,
)
