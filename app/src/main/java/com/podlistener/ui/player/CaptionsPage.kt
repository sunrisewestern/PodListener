package com.podlistener.ui.player

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.podlistener.captions.CaptionStatus
import com.podlistener.captions.LiveCaptionsState
import com.podlistener.ui.common.Format
import kotlinx.coroutines.launch

/**
 * The full player's pages: [mainPage], then live captions when [captions] isn't null. Captions run
 * only while their page is showing and the app is in the foreground; while the player itself is
 * showing, [onPlayerOpen] lets them get ready. [captionControls] sits under the captions.
 */
@Composable
internal fun PlayerPages(
    captions: LiveCaptionsState?,
    episodeId: Long,
    onCaptionsVisible: (Boolean) -> Unit,
    onPlayerOpen: (Boolean) -> Unit,
    onDownloadModel: () -> Unit,
    onRetry: () -> Unit,
    onSeek: (Long) -> Unit,
    captionControls: @Composable () -> Unit,
    mainPage: @Composable () -> Unit,
) {
    if (captions == null) {
        mainPage()
        return
    }
    val pagerState = rememberPagerState(pageCount = { 2 })
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val resumed = lifecycle.isAtLeast(Lifecycle.State.RESUMED)
    val visible = pagerState.currentPage == 1 && resumed
    val currentOnPlayerOpen by rememberUpdatedState(onPlayerOpen)
    DisposableEffect(resumed) {
        if (resumed) currentOnPlayerOpen(true)
        onDispose { if (resumed) currentOnPlayerOpen(false) }
    }
    val currentOnVisible by rememberUpdatedState(onCaptionsVisible)
    DisposableEffect(visible, episodeId) {
        currentOnVisible(visible)
        onDispose { if (visible) currentOnVisible(false) }
    }
    val scope = rememberCoroutineScope()
    Column(Modifier.fillMaxSize()) {
        HorizontalPager(
            state = pagerState,
            modifier = Modifier.weight(1f).fillMaxWidth().testTag("player_pager"),
        ) { page ->
            if (page == 0) mainPage() else CaptionsPage(captions, onDownloadModel, onRetry, onSeek, captionControls)
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        ) {
            listOf("Player", "Captions").forEachIndexed { i, label ->
                val selected = pagerState.currentPage == i
                Box(
                    Modifier
                        .size(if (selected) 10.dp else 8.dp)
                        .clip(CircleShape)
                        .background(
                            if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                        )
                        .clickable { scope.launch { pagerState.animateScrollToPage(i) } }
                        .semantics { contentDescription = "$label page" }
                        .testTag("player_page_dot_$i"),
                )
            }
        }
    }
}

@Composable
internal fun CaptionsPage(
    state: LiveCaptionsState,
    onDownloadModel: () -> Unit,
    onRetry: () -> Unit,
    onSeek: (Long) -> Unit,
    controls: @Composable () -> Unit = {},
) {
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp).testTag("captions_page")) {
        Text(
            "Live captions",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(top = 8.dp),
        )
        CaptionsStatus(state.status, state.online, onDownloadModel, onRetry)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            CaptionLines(state, onSeek)
        }
        controls()
    }
}

@Composable
private fun CaptionLines(state: LiveCaptionsState, onSeek: (Long) -> Unit) {
    Column(Modifier.fillMaxSize()) {
        val transcript = state.transcript
        // Words are on their way: the recognizer has audio but nothing to show yet.
        val hearing = state.status == CaptionStatus.Listening && state.hearingAudio && transcript.partial.isEmpty()
        if (transcript.lines.isEmpty() && transcript.partial.isEmpty()) {
            if (state.status == CaptionStatus.Listening) {
                Text(
                    if (hearing) "Listening…" else "Captions appear here as the episode plays.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontStyle = if (hearing) FontStyle.Italic else FontStyle.Normal,
                    modifier = Modifier.padding(vertical = 24.dp).testTag(if (hearing) "captions_hearing" else "captions_empty"),
                )
            }
            return@Column
        }
        val listState = rememberLazyListState()
        var follow by remember { mutableStateOf(true) }
        // A drag by the user stops following; reaching the bottom again resumes it. (Programmatic
        // scrolls don't emit drag interactions, so auto-scroll can't switch itself off.)
        LaunchedEffect(listState) {
            listState.interactionSource.interactions.collect { if (it is DragInteraction.Start) follow = false }
        }
        LaunchedEffect(listState) {
            snapshotFlow { listState.canScrollForward }.collect { more -> if (!more) follow = true }
        }
        val itemCount = transcript.lines.size + if (transcript.partial.isNotEmpty() || hearing) 1 else 0
        // Animate only when a line is added. A changing hypothesis just keeps the bottom in view
        // (no animation, and nothing at all when it's already visible).
        LaunchedEffect(itemCount) {
            if (follow && itemCount > 0) listState.animateScrollToItem(itemCount - 1)
        }
        LaunchedEffect(transcript.partial) {
            if (follow && itemCount > 0 && listState.canScrollForward) listState.scrollToItem(itemCount - 1)
        }
        val scope = rememberCoroutineScope()
        Box(Modifier.fillMaxSize()) {
            LazyColumn(
                state = listState,
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(top = 4.dp, bottom = 8.dp),
                modifier = Modifier.fillMaxSize().testTag("captions_list"),
            ) {
                itemsIndexed(transcript.lines) { i, line ->
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .then(
                                if (line.positionMs != null) Modifier.clickable { onSeek(line.positionMs) } else Modifier,
                            )
                            .padding(horizontal = 4.dp, vertical = 2.dp)
                            .testTag("captions_line_$i"),
                    ) {
                        line.positionMs?.let {
                            Text(
                                Format.clock(it),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Text(line.text, style = MaterialTheme.typography.bodyLarge)
                    }
                }
                if (transcript.partial.isNotEmpty()) {
                    item {
                        Text(
                            transcript.partial,
                            style = MaterialTheme.typography.bodyLarge,
                            fontStyle = FontStyle.Italic,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 4.dp).testTag("captions_partial"),
                        )
                    }
                } else if (hearing) {
                    item {
                        Text(
                            "…",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .padding(horizontal = 4.dp)
                                .semantics { contentDescription = "Listening" }
                                .testTag("captions_hearing"),
                        )
                    }
                }
            }
            if (!follow) {
                SuggestionChip(
                    onClick = {
                        follow = true
                        scope.launch { if (itemCount > 0) listState.animateScrollToItem(itemCount - 1) }
                    },
                    label = { Text("Jump to live") },
                    modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp).testTag("captions_jump_live"),
                )
            }
        }
    }
}

@Composable
private fun CaptionsStatus(status: CaptionStatus, online: Boolean, onDownloadModel: () -> Unit, onRetry: () -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp).testTag("captions_status")) {
        when (status) {
            CaptionStatus.Off -> Unit
            CaptionStatus.NeedsPermission -> {
                var denied by remember { mutableStateOf(false) }
                val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                    if (granted) onRetry() else denied = true
                }
                Text(
                    "Google's on-device speech service only works for apps with microphone access. " +
                        "PodListener never turns the microphone on: captions come from the episode audio.",
                    color = muted,
                    modifier = Modifier.testTag("captions_needs_permission"),
                )
                if (denied) {
                    Text(
                        "Permission denied. You can allow it in Android Settings → Apps → PodListener → Permissions.",
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
                Button(
                    onClick = { launcher.launch(Manifest.permission.RECORD_AUDIO) },
                    modifier = Modifier.padding(top = 8.dp).testTag("captions_allow_permission"),
                ) { Text("Allow") }
            }
            CaptionStatus.Listening -> Text(
                if (online) "Online via Google · nothing is saved" else "On-device · nothing is saved",
                style = MaterialTheme.typography.labelMedium,
                color = muted,
            )
            CaptionStatus.Checking -> Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Text("  Starting speech recognition…", color = muted)
            }
            is CaptionStatus.Unavailable -> Text(status.reason, color = muted, modifier = Modifier.testTag("captions_unavailable"))
            CaptionStatus.Downloadable -> {
                Text("Captions need an on-device speech model (downloaded once).", color = muted)
                Button(onClick = onDownloadModel, modifier = Modifier.padding(top = 8.dp).testTag("captions_download")) {
                    Text("Download speech model")
                }
            }
            is CaptionStatus.Downloading -> {
                Text("Downloading speech model…", color = muted)
                if (status.totalBytes > 0) {
                    LinearProgressIndicator(
                        progress = { (status.downloadedBytes.toFloat() / status.totalBytes).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    )
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 6.dp))
                }
            }
            is CaptionStatus.Error -> {
                Text(
                    status.message,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Start,
                    modifier = Modifier.testTag("captions_error"),
                )
                OutlinedButton(onClick = onRetry, modifier = Modifier.padding(top = 8.dp).testTag("captions_retry")) {
                    Text("Try again")
                }
            }
        }
    }
}
