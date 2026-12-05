package com.podlistener.wear.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.navArgument
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import android.media.AudioManager
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.flow.map
import com.podlistener.wear.WatchContainer
import com.podlistener.wear.playback.MediaControllerWatchPlayer

/** Home (Player | Queue pager) → Episode detail, Queue picker. Swipe right to go back. */
@Composable
fun WatchNav(
    container: WatchContainer,
    askNotifications: (() -> Unit)? = null,
    showMetronome: Boolean = false,
    onMetronomeShown: () -> Unit = {},
) {
    val context = LocalContext.current.applicationContext
    val viewModel: WatchViewModel = viewModel {
        WatchViewModel(
            repository = container.repository,
            phone = container.phone,
            local = container.localPlayback.state,
            player = MediaControllerWatchPlayer(context),
            downloads = container.downloads,
            settings = container.settings,
            localVolume = { steps ->
                val audio = context.getSystemService(AudioManager::class.java)
                val direction = if (steps > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
                repeat(kotlin.math.abs(steps)) { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0) }
            },
            onEpochMismatch = container::refreshFromPhone,
        )
    }
    // Set when something is started from another screen, so Home opens on the Player page.
    var showPlayer by remember { mutableStateOf(false) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val nav = rememberSwipeDismissableNavController()
    // The metronome notification opens the app on the metronome page, even from a nested screen.
    LaunchedEffect(showMetronome) {
        if (showMetronome && nav.currentDestination?.route != "home") nav.popBackStack("home", inclusive = false)
    }
    MaterialTheme {
        AppScaffold {
            SwipeDismissableNavHost(navController = nav, startDestination = "home") {
                composable("home") {
                    HomePager(
                        state = state,
                        showPlayer = showPlayer,
                        onPlayerShown = { showPlayer = false },
                        metronome = container.metronome,
                        showMetronome = showMetronome,
                        onMetronomeShown = onMetronomeShown,
                        actions = remember(viewModel) {
                            PlayerActions(
                                togglePlay = viewModel::togglePlay,
                                skipBack = viewModel::skipBack,
                                skipForward = viewModel::skipForward,
                                volume = viewModel::volume,
                                playOnWatch = viewModel::playShownOnWatch,
                                openVolume = { nav.navigate("volume") { launchSingleTop = true } },
                            )
                        },
                        queueActions = remember(viewModel) {
                            QueueActions(
                                openEpisode = { nav.navigate("episode/$it") },
                                pickQueue = { nav.navigate("queues") },
                                download = viewModel::toggleDownload,
                                openSettings = { nav.navigate("settings") },
                            )
                        },
                    )
                }
                composable("settings") {
                    SettingsScreen(
                        state,
                        SettingsActions(
                            update = viewModel::updateSettings,
                            deleteAllDownloads = viewModel::deleteAllDownloads,
                            askNotifications = askNotifications,
                        ),
                    )
                }
                composable("volume") {
                    VolumeScreen(
                        source = state.source,
                        canControl = state.source == PlaySource.WATCH || state.connected,
                        phoneVolume = state.phoneVolume,
                        onAdjust = viewModel::volume,
                        onRefreshPhoneVolume = viewModel::refreshPhoneVolume,
                    )
                }
                composable("queues") {
                    QueuePickerScreen(state) { id ->
                        viewModel.selectQueue(id)
                        nav.popBackStack()
                    }
                }
                composable(
                    "episode/{id}",
                    arguments = listOf(navArgument("id") { type = NavType.LongType }),
                ) { entry ->
                    val id = entry.arguments?.getLong("id") ?: return@composable
                    val episode = remember(id) { viewModel.episode(id) }
                    val url by remember(id) { episode.map { it?.mediaUrl } }.collectAsStateWithLifecycle(null)
                    val inQueue = state.episodes.any { it.episode.id == id }
                    EpisodeDetailScreen(
                        episode,
                        actions = EpisodeActions(
                            canPlayOnPhone = state.connected,
                            inQueue = inQueue,
                            playOnWatch = {
                                viewModel.playOnWatch(id)
                                showPlayer = true
                                nav.popBackStack("home", inclusive = false)
                            },
                            playOnPhone = {
                                viewModel.playOnPhone(id)
                                showPlayer = true
                                nav.popBackStack("home", inclusive = false)
                            },
                            moveToTop = {
                                viewModel.moveToTop(id)
                                nav.popBackStack()
                            },
                            removeFromQueue = {
                                viewModel.removeFromQueue(id)
                                nav.popBackStack()
                            },
                            markPlayed = {
                                viewModel.markPlayed(id)
                                nav.popBackStack()
                            },
                            download = url?.let { state.downloads[it] },
                            toggleDownload = { viewModel.toggleDownload(id) },
                            deleteDownload = { viewModel.deleteDownload(id) },
                        ),
                    )
                }
            }
        }
    }
}
