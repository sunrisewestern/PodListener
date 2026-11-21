package com.podlistener.ui.episode

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.OutlinedButton
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.fromHtml
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.podlistener.data.FeedRepository
import com.podlistener.data.QueueRepository
import com.podlistener.data.db.DownloadState
import com.podlistener.data.db.EpisodeEntity
import com.podlistener.data.db.EpisodeState
import com.podlistener.download.DownloadRepository
import com.podlistener.playback.NowPlaying
import com.podlistener.playback.PlaybackPrefs
import com.podlistener.ui.common.AddToQueueDialog
import com.podlistener.ui.common.CollectMessages
import com.podlistener.ui.common.DownloadActions
import com.podlistener.ui.common.DownloadStatus
import com.podlistener.ui.common.EpisodeOptionsButton
import com.podlistener.ui.common.Format
import com.podlistener.ui.common.MenuAction
import com.podlistener.ui.common.QueuePicker
import com.podlistener.ui.common.Timestamps
import com.podlistener.ui.common.UiMessage
import com.podlistener.ui.podcast.PlayingMarker
import com.podlistener.ui.subscriptions.Cover
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class EpisodeUiState(
    val loaded: Boolean = false,
    val episode: EpisodeEntity? = null,
    val feedTitle: String = "",
    val feedImageUrl: String? = null,
    val playing: PlayingMarker? = null,
)

class EpisodeViewModel(
    val episodeId: Long,
    private val feeds: FeedRepository,
    private val queues: QueueRepository,
    private val prefs: PlaybackPrefs,
    private val nowPlaying: StateFlow<NowPlaying?>,
    downloadRepository: DownloadRepository,
    private val seekIfCurrent: (episodeId: Long, positionMs: Long) -> Unit = { _, _ -> },
) : ViewModel() {
    val downloads = DownloadActions(viewModelScope, downloadRepository)
    val picker = QueuePicker(viewModelScope, queues)

    val state: StateFlow<EpisodeUiState> = combine(
        feeds.observeEpisode(episodeId),
        nowPlaying.map { np -> np?.let { PlayingMarker(it.episodeId, it.isPlaying) } }.distinctUntilChanged(),
    ) { episode, playing ->
        val feed = episode?.let { feeds.getFeed(it.feedId) }
        EpisodeUiState(true, episode, feed?.title.orEmpty(), episode?.imageUrl ?: feed?.imageUrl, playing)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), EpisodeUiState())

    private val _messages = Channel<UiMessage>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    fun playNext() = viewModelScope.launch {
        queues.addNext(prefs.activeQueueId, episodeId, nowPlaying.value?.episodeId)
        _messages.send(UiMessage("Will play next"))
    }

    fun setPlayed(played: Boolean) = viewModelScope.launch {
        if (played) {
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
        } else {
            feeds.setPlayed(episodeId, false)
        }
    }

    /** Back to the start; a played episode becomes unplayed. */
    fun resetPosition() = viewModelScope.launch {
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

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun EpisodeRoute(
    viewModel: EpisodeViewModel,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    onPlay: (Long) -> Unit,
    onPause: () -> Unit,
    onPlayAt: (Long, Long) -> Unit,
    onOpenPodcast: (Long) -> Unit = {},
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val picker by viewModel.picker.state.collectAsStateWithLifecycle()
    picker?.let { AddToQueueDialog(it, onToggle = viewModel.picker::toggle, onDismiss = viewModel.picker::close) }
    CollectMessages(viewModel.messages, snackbarHostState)
    val episode = state.episode
    // The episode's podcast was removed.
    LaunchedEffect(state.loaded, episode == null) { if (state.loaded && episode == null) onBack() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Episode") },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
                },
                actions = {
                    if (episode != null) {
                        EpisodeOptionsButton(
                            listOfNotNull(
                                MenuAction("Play next") { viewModel.playNext() },
                                MenuAction("Add to queue…") { viewModel.picker.open(episode.id) },
                                viewModel.downloads.menuAction(episode.id, episode.downloadState),
                                if (episode.state == EpisodeState.PLAYED) {
                                    MenuAction("Mark unplayed") { viewModel.setPlayed(false) }
                                } else {
                                    MenuAction("Mark played") { viewModel.setPlayed(true) }
                                },
                                if (episode.position > 0 || episode.state == EpisodeState.PLAYED) {
                                    MenuAction("Reset playback position") { viewModel.resetPosition() }
                                } else {
                                    null
                                },
                            ),
                            shareEpisodeId = episode.id,
                        )
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        if (episode == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@Scaffold
        }
        val isPlaying = state.playing?.episodeId == episode.id && state.playing?.isPlaying == true
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clickable { onOpenPodcast(episode.feedId) }
                    .testTag("episode_podcast"),
            ) {
                Cover(state.feedImageUrl, contentDescription = null, modifier = Modifier.size(72.dp).clip(RoundedCornerShape(12.dp)))
                Spacer(Modifier.width(16.dp))
                Column {
                    Text(state.feedTitle, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                    Text(
                        listOf(Format.date(episode.pubDate), Format.duration(episode.duration)).filter { it.isNotEmpty() }
                            .joinToString(" · "),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (episode.state == EpisodeState.PLAYED) {
                        Text("Played", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(episode.title, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.testTag("episode_title"))
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = { if (isPlaying) onPause() else onPlay(episode.id) },
                    modifier = Modifier.testTag("episode_play"),
                ) {
                    Icon(if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        when {
                            isPlaying -> "Pause"
                            episode.position > 0 && episode.state != EpisodeState.PLAYED -> "Resume"
                            else -> "Play"
                        },
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            // Wraps on narrow screens rather than squeezing the labels.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { viewModel.picker.open(episode.id) },
                    modifier = Modifier.testTag("episode_add_to_queue"),
                ) {
                    Icon(Icons.AutoMirrored.Filled.PlaylistAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Add to queue")
                }
                val download = viewModel.downloads.menuAction(episode.id, episode.downloadState)
                OutlinedButton(onClick = download.onClick, modifier = Modifier.testTag("episode_download")) {
                    Icon(
                        when (episode.downloadState) {
                            DownloadState.NONE, DownloadState.FAILED -> Icons.Filled.Download
                            DownloadState.QUEUED, DownloadState.DOWNLOADING -> Icons.Filled.Close
                            DownloadState.DOWNLOADED -> Icons.Filled.Delete
                        },
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(download.label)
                }
            }
            if (episode.downloadState != DownloadState.NONE) {
                Spacer(Modifier.height(6.dp))
                DownloadStatus(episode.downloadState, episode.downloadProgress)
            }
            if (episode.position > 0 && episode.duration > 0 && episode.state != EpisodeState.PLAYED) {
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(
                    progress = { (episode.position.toFloat() / episode.duration).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "${Format.clock(episode.position)} of ${Format.clock(episode.duration)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(16.dp))
            HorizontalDivider()
            Spacer(Modifier.height(16.dp))
            ShowNotes(episode, onSeek = { ms -> onPlayAt(episode.id, ms) })
        }
    }
}

@Composable
private fun ShowNotes(episode: EpisodeEntity, onSeek: (Long) -> Unit) {
    val linkColor = MaterialTheme.colorScheme.primary
    val notes = remember(episode.description, episode.duration, linkColor) {
        buildNotes(episode.description.orEmpty(), episode.duration, linkColor, onSeek)
    }
    if (notes.isEmpty()) {
        Text("No show notes.", color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else {
        Text(notes, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("show_notes"))
    }
}

/** HTML show notes → styled text whose links open in the browser and whose timestamps seek. */
private fun buildNotes(html: String, durationMs: Long, linkColor: Color, onSeek: (Long) -> Unit): AnnotatedString {
    if (html.isBlank()) return AnnotatedString("")
    val styles = TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline))
    // Plain-text notes keep their line breaks.
    val markup = if (html.contains('<')) html else html.replace("\n", "<br>")
    val base = AnnotatedString.fromHtml(markup, linkStyles = styles)
    val trimmed = base.subSequence(0, base.text.trimEnd().length)
    return buildAnnotatedString {
        append(trimmed)
        Timestamps.find(trimmed.text, durationMs).forEach { m ->
            addLink(
                LinkAnnotation.Clickable("timestamp:${m.positionMs}", styles) { onSeek(m.positionMs) },
                m.range.first,
                m.range.last + 1,
            )
        }
    }
}
