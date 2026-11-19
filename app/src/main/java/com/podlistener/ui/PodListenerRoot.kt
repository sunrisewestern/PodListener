package com.podlistener.ui

import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.Podcasts
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.podlistener.AppContainer
import com.podlistener.notifications.Notifications
import com.podlistener.ui.downloads.DownloadsRoute
import com.podlistener.ui.downloads.DownloadsViewModel
import com.podlistener.ui.episode.EpisodeRoute
import com.podlistener.ui.episode.EpisodeViewModel
import com.podlistener.ui.inbox.InboxRoute
import com.podlistener.ui.library.HistoryRoute
import com.podlistener.ui.library.HistoryViewModel
import com.podlistener.ui.library.SearchRoute
import com.podlistener.ui.library.SearchViewModel
import com.podlistener.ui.inbox.InboxViewModel
import com.podlistener.ui.player.MiniPlayer
import com.podlistener.ui.player.PlayerScreen
import com.podlistener.ui.podcast.PodcastRoute
import com.podlistener.ui.podcast.PodcastViewModel
import com.podlistener.ui.queue.QueueRoute
import com.podlistener.ui.settings.SettingsCategory
import com.podlistener.ui.settings.SettingsCategoryRoute
import com.podlistener.ui.settings.SettingsRoute
import com.podlistener.ui.settings.SettingsViewModel
import com.podlistener.ui.queue.QueueViewModel
import com.podlistener.ui.subscriptions.SubscriptionsRoute
import com.podlistener.ui.subscriptions.SubscriptionsViewModel
import com.podlistener.ui.theme.PodListenerTheme

private enum class TopLevel(val route: String, val label: String, val icon: ImageVector) {
    Inbox("inbox", "Inbox", Icons.Filled.Inbox),
    Queue("queue", "Queue", Icons.AutoMirrored.Filled.QueueMusic),
    Subscriptions("subscriptions", "Subscriptions", Icons.Filled.Podcasts),
    Settings("settings", "Settings", Icons.Filled.Settings),
}

private const val PODCAST_ROUTE = "podcast/{feedId}"
private const val PLAYER_ROUTE = "player"
private const val SETTINGS_CATEGORY_ROUTE = "settings/{category}"
private const val EPISODE_ROUTE = "episode/{episodeId}"
private const val HISTORY_ROUTE = "history"
private const val SEARCH_ROUTE = "search"
private const val DOWNLOADS_ROUTE = "downloads"

/** App root. Takes the [AppContainer] so UI tests can pass one backed by an in-memory DB and fake network. */
@Composable
fun PodListenerRoot(
    container: AppContainer,
    navController: NavHostController = rememberNavController(),
    destination: String? = null,
    onDestinationHandled: () -> Unit = {},
) {
    PodListenerTheme {
        NotificationPermissionRequest(container)
        val snackbarHostState = remember { SnackbarHostState() }
        val backStack by navController.currentBackStackEntryAsState()
        val currentRoute = backStack?.destination?.route
        // Opened from a notification or launcher shortcut (wait until NavHost has attached its graph).
        LaunchedEffect(destination, currentRoute) {
            if (destination == null || currentRoute == null) return@LaunchedEffect
            val route = when (destination) {
                Notifications.DESTINATION_INBOX -> TopLevel.Inbox.route
                Notifications.DESTINATION_QUEUE -> TopLevel.Queue.route
                else -> null
            }
            if (route != null) {
                navController.navigate(route) {
                    popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                    launchSingleTop = true
                }
            }
            onDestinationHandled()
        }
        val showBottomBar = TopLevel.entries.any { it.route == currentRoute }
        val playback = container.playback
        val nowPlaying by playback.state.collectAsStateWithLifecycle()
        val appSettings by container.settings.values.collectAsStateWithLifecycle()
        val inboxCount by remember(container) { container.queueRepository.observeInboxCount() }
            .collectAsStateWithLifecycle(initialValue = 0)

        // Bind to the playback service while the UI is visible; playback itself keeps going without it.
        LifecycleStartEffect(playback) {
            playback.connect()
            onStopOrDispose { playback.disconnect() }
        }

        Scaffold(
            bottomBar = {
                Column {
                    val np = nowPlaying
                    if (np != null && currentRoute != PLAYER_ROUTE) {
                        MiniPlayer(
                            nowPlaying = np,
                            onOpen = { navController.navigate(PLAYER_ROUTE) { launchSingleTop = true } },
                            onTogglePlayPause = playback::togglePlayPause,
                            onSkipBack = playback::skipBack,
                            onSkipForward = playback::skipForward,
                            onSkipEpisode = playback::skipEpisode,
                            onSpeed = playback::setSpeed,
                            onSleepTimer = playback::setSleepTimer,
                            onSleepAtEndOfEpisode = playback::sleepAtEndOfEpisode,
                            onCancelSleep = playback::cancelSleepTimer,
                            controls = appSettings.miniPlayerButtons,
                            rewindSeconds = appSettings.rewindSeconds,
                            fastForwardSeconds = appSettings.fastForwardSeconds,
                            availableSpeeds = appSettings.availableSpeeds,
                            lastSleepTimerMinutes = appSettings.lastSleepTimerMinutes,
                            onSaveLastSleepMinutes = { minutes ->
                                container.settings.update { it.copy(lastSleepTimerMinutes = minutes) }
                            },
                            // Without the navigation bar below, keep clear of the system gesture area.
                            modifier = if (showBottomBar) Modifier else Modifier.navigationBarsPadding(),
                        )
                    }
                    if (showBottomBar) BottomBar(navController, currentRoute, inboxCount)
                }
            },
        ) { outer ->
            val openEpisode: (Long) -> Unit = { id -> navController.navigate("episode/$id") { launchSingleTop = true } }
            val bottom = PaddingValues(bottom = outer.calculateBottomPadding())
            NavHost(
                navController = navController,
                startDestination = TopLevel.Subscriptions.route,
                // Inner screens have their own Scaffold/top bar; only keep clear of the bottom bars.
                modifier = Modifier.padding(bottom).consumeWindowInsets(bottom),
            ) {
                composable(TopLevel.Subscriptions.route) {
                    val vm: SubscriptionsViewModel = viewModel(
                        factory = viewModelFactory { initializer { SubscriptionsViewModel(container.feedRepository, container.tagRepository) } },
                    )
                    SubscriptionsRoute(
                        viewModel = vm,
                        snackbarHostState = snackbarHostState,
                        onOpenFeed = { id -> navController.navigate("podcast/$id") { launchSingleTop = true } },
                        onOpenSearch = { navController.navigate(SEARCH_ROUTE) { launchSingleTop = true } },
                        availableSpeeds = appSettings.availableSpeeds,
                    )
                }
                composable(
                    PODCAST_ROUTE,
                    arguments = listOf(navArgument("feedId") { type = NavType.LongType }),
                ) { entry ->
                    val feedId = entry.arguments!!.getLong("feedId")
                    val vm: PodcastViewModel = viewModel(
                        key = "podcast_$feedId",
                        factory = viewModelFactory {
                            initializer {
                                PodcastViewModel(
                                    feedId,
                                    container.feedRepository,
                                    container.queueRepository,
                                    container.playbackPrefs,
                                    playback.state,
                                    container.downloadRepository,
                                    container.tagRepository,
                                    container.settings,
                                )
                            }
                        },
                    )
                    PodcastRoute(
                        viewModel = vm,
                        snackbarHostState = snackbarHostState,
                        onBack = { navController.popBackStack() },
                        onPlay = playback::play,
                        onPause = playback::pause,
                        onOpenEpisode = openEpisode,
                        availableSpeeds = appSettings.availableSpeeds,
                    )
                }
                composable(
                    EPISODE_ROUTE,
                    arguments = listOf(navArgument("episodeId") { type = NavType.LongType }),
                ) { entry ->
                    val episodeId = entry.arguments!!.getLong("episodeId")
                    val vm: EpisodeViewModel = viewModel(
                        key = "episode_$episodeId",
                        factory = viewModelFactory {
                            initializer {
                                EpisodeViewModel(
                                    episodeId,
                                    container.feedRepository,
                                    container.queueRepository,
                                    container.playbackPrefs,
                                    playback.state,
                                    container.downloadRepository,
                                )
                            }
                        },
                    )
                    EpisodeRoute(
                        vm,
                        snackbarHostState,
                        onBack = { navController.popBackStack() },
                        onPlay = playback::play,
                        onPause = playback::pause,
                        onPlayAt = playback::playAt,
                        onOpenPodcast = { feedId -> navController.navigate("podcast/$feedId") { launchSingleTop = true } },
                    )
                }
                composable(HISTORY_ROUTE) {
                    val vm: HistoryViewModel = viewModel(
                        factory = viewModelFactory { initializer { HistoryViewModel(container.feedRepository, playback.state) } },
                    )
                    HistoryRoute(vm, onBack = { navController.popBackStack() }, onOpenEpisode = openEpisode,
                        onPlay = playback::play, onPause = playback::pause)
                }
                composable(SEARCH_ROUTE) {
                    val vm: SearchViewModel = viewModel(
                        factory = viewModelFactory { initializer { SearchViewModel(container.feedRepository, playback.state) } },
                    )
                    SearchRoute(
                        vm,
                        onBack = { navController.popBackStack() },
                        onOpenPodcast = { id -> navController.navigate("podcast/$id") { launchSingleTop = true } },
                        onOpenEpisode = openEpisode,
                        onPlay = playback::play,
                        onPause = playback::pause,
                    )
                }
                composable(
                    PLAYER_ROUTE,
                    enterTransition = { slideInVertically(initialOffsetY = { it }) },
                    exitTransition = { slideOutVertically(targetOffsetY = { it }) },
                    popEnterTransition = { slideInVertically(initialOffsetY = { it }) },
                    popExitTransition = { slideOutVertically(targetOffsetY = { it }) },
                ) {
                    val scope = rememberCoroutineScope()
                    val np = nowPlaying
                    PlayerScreen(
                        nowPlaying = np,
                        onClose = { navController.popBackStack() },
                        onOpenPodcast = np?.let { current ->
                            {
                                val openFeed: (Long) -> Unit = { feedId ->
                                    if (navController.currentBackStackEntry?.destination?.route == PLAYER_ROUTE) {
                                        val prev = navController.previousBackStackEntry
                                        if (prev?.destination?.route == PODCAST_ROUTE &&
                                            prev.arguments?.getLong("feedId") == feedId
                                        ) {
                                            navController.popBackStack()
                                        } else {
                                            navController.navigate("podcast/$feedId") {
                                                popUpTo(PLAYER_ROUTE) { inclusive = true }
                                                launchSingleTop = true
                                            }
                                        }
                                    }
                                }
                                val directFeedId = current.feedId
                                if (directFeedId != null) {
                                    openFeed(directFeedId)
                                } else {
                                    scope.launch {
                                        val feedId = container.feedRepository.getEpisode(current.episodeId)?.feedId
                                        if (feedId != null) openFeed(feedId)
                                    }
                                }
                            }
                        },
                        onTogglePlayPause = playback::togglePlayPause,
                        onSkipBack = playback::skipBack,
                        onSkipForward = playback::skipForward,
                        onSeek = playback::seekTo,
                        onSpeed = playback::setSpeed,
                        onSleepTimer = playback::setSleepTimer,
                        onSleepAtEndOfEpisode = playback::sleepAtEndOfEpisode,
                        onCancelSleep = playback::cancelSleepTimer,
                        onSkipRest = playback::skipEpisode,
                        rewindSeconds = appSettings.rewindSeconds,
                        fastForwardSeconds = appSettings.fastForwardSeconds,
                        availableSpeeds = appSettings.availableSpeeds,
                        lastSleepTimerMinutes = appSettings.lastSleepTimerMinutes,
                        onSaveLastSleepMinutes = { minutes ->
                            container.settings.update { it.copy(lastSleepTimerMinutes = minutes) }
                        },
                    )
                }
                composable(TopLevel.Settings.route) {
                    val vm = settingsViewModel(container)
                    SettingsRoute(
                        viewModel = vm,
                        snackbarHostState = snackbarHostState,
                        onOpenCategory = { category ->
                            navController.navigate("settings/${category.routeKey}") { launchSingleTop = true }
                        },
                    )
                }
                composable(
                    SETTINGS_CATEGORY_ROUTE,
                    arguments = listOf(navArgument("category") { type = NavType.StringType }),
                ) { entry ->
                    val category = SettingsCategory.fromKey(entry.arguments?.getString("category"))
                    if (category == null) {
                        LaunchedEffect(Unit) { navController.popBackStack() }
                        return@composable
                    }
                    val vm = settingsViewModel(container)
                    SettingsCategoryRoute(
                        category = category,
                        viewModel = vm,
                        snackbarHostState = snackbarHostState,
                        onBack = { navController.popBackStack() },
                        onOpenDownloads = { navController.navigate(DOWNLOADS_ROUTE) { launchSingleTop = true } },
                    )
                }
                composable(TopLevel.Inbox.route) {
                    val vm: InboxViewModel = viewModel(
                        factory = viewModelFactory {
                            initializer {
                                InboxViewModel(
                                    container.queueRepository,
                                    container.feedRepository,
                                    container.playbackPrefs,
                                    playback.state,
                                    container.downloadRepository,
                                    container.settings,
                                )
                            }
                        },
                    )
                    InboxRoute(vm, snackbarHostState, onPlay = playback::play, onPause = playback::pause, onOpenEpisode = openEpisode)
                }
                composable(TopLevel.Queue.route) {
                    val vm: QueueViewModel = viewModel(
                        factory = viewModelFactory {
                            initializer {
                                QueueViewModel(
                                    container.queueRepository,
                                    container.feedRepository,
                                    container.playbackPrefs,
                                    playback.state,
                                    container.downloadRepository,
                                    container.settings,
                                )
                            }
                        },
                    )
                    QueueRoute(
                        vm,
                        snackbarHostState,
                        onPlay = playback::play,
                        onPause = playback::pause,
                        onOpenEpisode = openEpisode,
                        onOpenHistory = { navController.navigate(HISTORY_ROUTE) { launchSingleTop = true } },
                    )
                }
                composable(DOWNLOADS_ROUTE) {
                    val vm: DownloadsViewModel = viewModel(
                        factory = viewModelFactory {
                            initializer { DownloadsViewModel(container.downloadRepository, playback.state) }
                        },
                    )
                    DownloadsRoute(
                        vm,
                        snackbarHostState,
                        onPlay = playback::play,
                        onPause = playback::pause,
                        onOpenEpisode = openEpisode,
                        onBack = { navController.popBackStack() },
                    )
                }
            }
        }
    }
}

/**
 * Asks once for the notification permission (Android 13+), after the first subscription, when
 * download progress and new-episode notifications start to matter. Media controls don't need it.
 */
@Composable
private fun NotificationPermissionRequest(container: AppContainer) {
    if (!container.askForNotificationPermission || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    val hasSubscriptions by remember(container) {
        container.feedRepository.observeSubscriptions().map { it.isNotEmpty() }
    }.collectAsStateWithLifecycle(initialValue = false)
    LaunchedEffect(hasSubscriptions) {
        val prefs = container.playbackPrefs
        if (hasSubscriptions && !Notifications.canPost(context) && !prefs.askedNotificationPermission) {
            prefs.askedNotificationPermission = true
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}

@Composable
private fun BottomBar(navController: NavHostController, currentRoute: String?, inboxCount: Int) {
    NavigationBar {
        TopLevel.entries.forEach { dest ->
            NavigationBarItem(
                selected = currentRoute == dest.route,
                onClick = {
                    navController.navigate(dest.route) {
                        popUpTo(navController.graph.findStartDestination().id) { saveState = true }
                        launchSingleTop = true
                        restoreState = true
                    }
                },
                icon = {
                    if (dest == TopLevel.Inbox && inboxCount > 0) {
                        BadgedBox(badge = { Badge { Text(inboxCount.toString()) } }) {
                            Icon(dest.icon, contentDescription = null)
                        }
                    } else {
                        Icon(dest.icon, contentDescription = null)
                    }
                },
                label = { Text(dest.label, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) },
                modifier = Modifier.testTag("nav_${dest.route}"),
            )
        }
    }
}

@Composable
private fun settingsViewModel(container: AppContainer): SettingsViewModel {
    val appContext = LocalContext.current.applicationContext
    return viewModel(
        factory = viewModelFactory {
            initializer {
                SettingsViewModel(
                    appContext,
                    container.settings,
                    container.playbackPrefs,
                    container.opmlRepository,
                    container.downloadRepository,
                    container.backupImporter,
                    container.database,
                )
            }
        },
    )
}
