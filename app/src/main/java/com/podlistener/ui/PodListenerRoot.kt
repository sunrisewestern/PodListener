package com.podlistener.ui

import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarDuration
import com.podlistener.ui.settings.AppUpdateDialog
import androidx.compose.animation.AnimatedVisibility
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.navigation.NavBackStackEntry
import com.podlistener.playback.NowPlaying
import com.podlistener.settings.SettingsValues
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animate
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.podlistener.ui.player.MiniPlayerBar
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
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
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import com.podlistener.PodListenerApp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.flow.map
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
import com.podlistener.ui.metronome.MetronomeDialog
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
import com.podlistener.ui.theme.isDark

private enum class TopLevel(val route: String, val label: String, val icon: ImageVector) {
    Inbox("inbox", "Inbox", Icons.Filled.Inbox),
    Queue("queue", "Queue", Icons.AutoMirrored.Filled.QueueMusic),
    Subscriptions("subscriptions", "Subscriptions", Icons.Filled.Podcasts),
    Settings("settings", "Settings", Icons.Filled.Settings),
}

private const val PODCAST_ROUTE = "podcast/{feedId}"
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
    val themeMode by remember(container) { container.settings.values.map { it.themeMode } }
        .collectAsStateWithLifecycle(container.settings.current.themeMode)
    PodListenerTheme(darkTheme = themeMode.isDark()) {
        NotificationPermissionRequest(container)
        val snackbarHostState = remember { SnackbarHostState() }
        val backStack by navController.currentBackStackEntryAsState()
        val currentRoute = backStack?.destination?.route
        // The running metronome's dialog sits above everything, the full player included.
        var metronomeOpen by rememberSaveable { mutableStateOf(false) }
        if (metronomeOpen) {
            MetronomeDialog(container.metronome, onDismiss = { metronomeOpen = false })
        }
        // App updates: the dialog sits above everything; the daily check offers a new version in a snackbar.
        AppUpdateDialog(container.appUpdater)
        if (container.checkForUpdatesOnStart) {
            LaunchedEffect(container) {
                val release = container.appUpdater.checkIfDue() ?: return@LaunchedEffect
                val result = snackbarHostState.showSnackbar(
                    "PodListener ${release.version} is available",
                    actionLabel = "Update",
                    duration = SnackbarDuration.Long,
                )
                if (result == SnackbarResult.ActionPerformed) container.appUpdater.offer(release)
            }
        }
        // Opened from a notification or launcher shortcut (wait until NavHost has attached its graph).
        LaunchedEffect(destination, currentRoute) {
            if (destination == null || currentRoute == null) return@LaunchedEffect
            if (destination == Notifications.DESTINATION_METRONOME) metronomeOpen = true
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
        val playback = container.playback
        val nowPlaying by playback.state.collectAsStateWithLifecycle()
        val appSettings by container.settings.values.collectAsStateWithLifecycle()
        val inboxCount by remember(container) { container.queueRepository.observeInboxCount() }
            .collectAsStateWithLifecycle(initialValue = 0)
        val isTopLevel = TopLevel.entries.any { it.route == currentRoute }
        val showBottomBar = currentRoute != null && currentRoute != EPISODE_ROUTE
        val showMiniPlayer = nowPlaying != null && (isTopLevel || currentRoute == EPISODE_ROUTE)
        // The full player is an overlay above everything rather than a destination: the screen under it
        // stays composed and keeps its size, so opening and closing it never rebuilds or relays out the app.
        var playerOpen by rememberSaveable { mutableStateOf(false) }
        var playerSession by remember { mutableIntStateOf(0) }
        // The player is a sheet: 0 = collapsed into the mini player, 1 = fully open. Dragging the mini
        // player moves it with the finger, like pulling out a drawer; release settles it open or closed.
        var sheetProgress by remember { mutableFloatStateOf(if (playerOpen) 1f else 0f) }
        val sheetScope = rememberCoroutineScope()
        val sheetJob = remember { arrayOfNulls<Job>(1) }
        var rootHeightPx by remember { mutableFloatStateOf(0f) }
        var miniTopPx by remember { mutableFloatStateOf(0f) }
        // How far the sheet's top edge travels: from the mini player's top (or the screen's bottom) to 0.
        // Fixed while the sheet is out, so the mini player coming or going mid-move doesn't make it jump.
        val liveTravelPx = { if (showMiniPlayer && miniTopPx > 0f) miniTopPx else rootHeightPx }
        var frozenTravelPx by remember { mutableFloatStateOf(0f) }
        val sheetTravelPx = { if (frozenTravelPx > 0f) frozenTravelPx else liveTravelPx() }
        // One PlayerScreen per showing of the sheet; a new one only after it was closed.
        var sessionLive by remember { mutableStateOf(playerOpen) }
        val sheetShown by remember { derivedStateOf { sheetProgress > 0f } }
        val density = LocalDensity.current
        val sheetFlingPx = with(density) { 150.dp.toPx() }
        fun animateSheet(target: Float, spec: AnimationSpec<Float>, velocity: Float = 0f) {
            sheetJob[0]?.cancel()
            sheetJob[0] = sheetScope.launch {
                animate(sheetProgress, target, velocity, spec) { value, _ -> sheetProgress = value.coerceIn(0f, 1f) }
                if (target == 0f) frozenTravelPx = 0f
            }
        }
        fun startPlayerSession() {
            if (sheetProgress == 0f) frozenTravelPx = liveTravelPx()
            if (!sessionLive) {
                playerSession++
                sessionLive = true
            }
        }
        val openPlayer: (Float) -> Unit = { velocity ->
            startPlayerSession()
            playerOpen = true
            animateSheet(1f, sheetOpenSpring, velocity)
        }
        val closePlayer = {
            playerOpen = false
            sessionLive = false
            animateSheet(0f, sheetCloseTween)
        }
        val onMiniDragStart = {
            sheetJob[0]?.cancel()
            startPlayerSession()
        }
        val onMiniDrag: (Float) -> Unit = { dy ->
            val travel = sheetTravelPx()
            if (travel > 0f) sheetProgress = (sheetProgress - dy / travel).coerceIn(0f, 1f)
        }
        val onMiniDragEnd: (Float) -> Unit = { velocityY ->
            val travel = sheetTravelPx().coerceAtLeast(1f)
            val open = when {
                velocityY < -sheetFlingPx -> true
                velocityY > sheetFlingPx -> false
                else -> sheetProgress > 0.25f
            }
            if (open) openPlayer(-velocityY / travel) else animateSheet(0f, sheetOpenSpring, -velocityY / travel)
        }
        // Bind to the playback service while the UI is visible; playback itself keeps going without it.
        LifecycleStartEffect(playback) {
            playback.connect()
            onStopOrDispose { playback.disconnect() }
        }

        Box(Modifier.fillMaxSize().onSizeChanged { rootHeightPx = it.height.toFloat() }) {
            Scaffold(
                // Covered by the player: keep the screen underneath out of accessibility and tests.
                modifier = if (playerOpen) Modifier.clearAndSetSemantics {} else Modifier,
                bottomBar = {
                    Column {
                        // Keep the last episode while the mini player animates away.
                        var lastNp by remember { mutableStateOf(nowPlaying) }
                        val current = nowPlaying
                        if (current != null) SideEffect { lastNp = current }
                        val np = current ?: lastNp
                        AnimatedVisibility(
                            visible = np != null && showMiniPlayer,
                            enter = expandVertically(tween(240), expandFrom = Alignment.Top) + fadeIn(tween(200)),
                            exit = shrinkVertically(tween(200), shrinkTowards = Alignment.Top) + fadeOut(tween(150)),
                        ) {
                            if (np != null) MiniPlayer(
                                nowPlaying = np,
                                onOpen = { openPlayer(0f) },
                                onTogglePlayPause = playback::togglePlayPause,
                                onSkipEpisode = playback::skipEpisode,
                                onDragStart = onMiniDragStart,
                                onDrag = onMiniDrag,
                                onDragEnd = onMiniDragEnd,
                                modifier = Modifier
                                    .onGloballyPositioned { miniTopPx = it.positionInRoot().y }
                                    // The sheet draws its own copy of the bar while it moves.
                                    .graphicsLayer { alpha = if (sheetProgress > 0f) 0f else 1f }
                                    // Without the navigation bar below, keep clear of the system gesture area.
                                    .then(if (showBottomBar) Modifier else Modifier.navigationBarsPadding()),
                            )
                        }
                        AnimatedVisibility(
                            visible = showBottomBar,
                            enter = expandVertically(tween(240), expandFrom = Alignment.Top) + fadeIn(tween(200)),
                            exit = shrinkVertically(tween(200), shrinkTowards = Alignment.Top) + fadeOut(tween(150)),
                        ) {
                            BottomBar(navController, currentRoute, inboxCount)
                        }
                    }
                },
            ) { outer ->
                val openEpisode: (Long) -> Unit = { id -> navController.navigate("episode/$id") { launchSingleTop = true } }
                val bottom = PaddingValues(bottom = outer.calculateBottomPadding())
                NavHost(
                    navController = navController,
                    startDestination = TopLevel.Subscriptions.route,
                    enterTransition = { screenEnter(initialState.destination.route, targetState.destination.route) },
                    exitTransition = { screenExit(initialState.destination.route, targetState.destination.route) },
                    popEnterTransition = { screenPopEnter(initialState.destination.route, targetState.destination.route) },
                    popExitTransition = { screenPopExit(initialState.destination.route, targetState.destination.route) },
                    // Inner screens have their own Scaffold/top bar; only keep clear of the bottom bars.
                    modifier = Modifier.padding(bottom).consumeWindowInsets(bottom),
                ) {
                    composable(TopLevel.Subscriptions.route) {
                        val vm: SubscriptionsViewModel = viewModel(
                            factory = viewModelFactory { initializer { SubscriptionsViewModel(container.feedRepository, container.tagRepository, container.settings) } },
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
                                        playback::seekIfCurrent,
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
                                        playback::seekIfCurrent,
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
                            factory = viewModelFactory { initializer { HistoryViewModel(
                                    container.feedRepository,
                                    playback.state,
                                    playback::seekIfCurrent,
                                    container.queueRepository,
                                    nearEndMs = { container.settings.current.nearEndSeconds * 1_000L },
                                ) } },
                        )
                        HistoryRoute(vm, onBack = { navController.popBackStack() }, onOpenEpisode = openEpisode,
                            onPlay = playback::play, onPause = playback::pause, snackbarHostState = snackbarHostState)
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
                    composable(TopLevel.Settings.route) {
                        val vm = settingsViewModel(container)
                        SettingsRoute(
                            viewModel = vm,
                            snackbarHostState = snackbarHostState,
                            onOpenMetronome = { metronomeOpen = true },
                            appUpdater = container.appUpdater,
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
                                        playback::seekIfCurrent,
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

            if (sheetShown) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .graphicsLayer { translationY = (1f - sheetProgress) * sheetTravelPx() },
                ) {
                    // Registered when the sheet appears, so it is newer than the NavHost's handler (built
                    // later than this composition, inside the Scaffold) and Back closes the player first.
                    BackHandler(enabled = playerOpen, onBack = closePlayer)
                    Box(
                        Modifier
                            .fillMaxSize()
                            // Fades in over the first part of the pull, so the sheet grows out of the bar.
                            .graphicsLayer { alpha = (sheetProgress / 0.35f).coerceIn(0f, 1f) },
                    ) {
                        // A fresh player (drag offset, dismissed flag) each time it opens.
                        key(playerSession) {
                            PlayerOverlay(
                                container = container,
                                navController = navController,
                                nowPlaying = nowPlaying,
                                appSettings = appSettings,
                                onClose = closePlayer,
                                onOpenMetronome = { metronomeOpen = true },
                            )
                        }
                    }
                    val np = nowPlaying
                    val barShown by remember { derivedStateOf { sheetProgress < 0.25f } }
                    if (np != null && showMiniPlayer && barShown) {
                        MiniPlayerBar(
                            nowPlaying = np,
                            onTogglePlayPause = playback::togglePlayPause,
                            onSkipEpisode = playback::skipEpisode,
                            modifier = Modifier
                                .clearAndSetSemantics {}
                                .graphicsLayer { alpha = (1f - sheetProgress / 0.25f).coerceIn(0f, 1f) }
                                .then(if (showBottomBar) Modifier else Modifier.navigationBarsPadding()),
                        )
                    }
                }
            }
        }
    }
}

/** The full player, shown over the app. Links in it close it over the screen they open. */
@Composable
private fun PlayerOverlay(
    container: AppContainer,
    navController: NavHostController,
    nowPlaying: NowPlaying?,
    appSettings: SettingsValues,
    onClose: () -> Unit,
    onOpenMetronome: () -> Unit,
) {
    val playback = container.playback
    val metronome by container.metronome.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var leaving by remember { mutableStateOf(false) }
    val liveCaptions = (LocalContext.current.applicationContext as? PodListenerApp)?.liveCaptions
    val captionsState = liveCaptions?.state?.collectAsStateWithLifecycle()
    // Caption engine or language changed while the captions page is open: switch now.
    LaunchedEffect(appSettings.captionEngine, appSettings.captionLanguage) { liveCaptions?.onSettingsChanged() }
    // Close the player; open [route] under it unless that screen is already the one underneath.
    fun closeOnto(route: String, alreadyShown: (NavBackStackEntry) -> Boolean) {
        if (leaving) return
        leaving = true
        onClose()
        val under = navController.currentBackStackEntry
        if (under == null || !alreadyShown(under)) navController.navigate(route) { launchSingleTop = true }
    }
    PlayerScreen(
        nowPlaying = nowPlaying,
        onClose = onClose,
        onOpenPodcast = nowPlaying?.let { current ->
            {
                val openFeed: (Long) -> Unit = { feedId ->
                    closeOnto("podcast/$feedId") {
                        it.destination.route == PODCAST_ROUTE && it.arguments?.getLong("feedId") == feedId
                    }
                }
                val directFeedId = current.feedId
                if (directFeedId != null) {
                    openFeed(directFeedId)
                } else {
                    scope.launch { container.feedRepository.getEpisode(current.episodeId)?.feedId?.let(openFeed) }
                }
            }
        },
        onOpenEpisode = nowPlaying?.let { current ->
            {
                closeOnto("episode/${current.episodeId}") {
                    it.destination.route == EPISODE_ROUTE && it.arguments?.getLong("episodeId") == current.episodeId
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
        captions = if (appSettings.liveCaptions) captionsState?.value else null,
        onCaptionsVisible = { visible -> liveCaptions?.setVisible(visible, nowPlaying?.episodeId) },
        onCaptionsPlayerOpen = { open -> liveCaptions?.setPlayerOpen(open) },
        onDownloadCaptionsModel = { liveCaptions?.downloadModel() },
        onRetryCaptions = { liveCaptions?.retry() },
        metronomeRunning = metronome.running,
        onOpenMetronome = onOpenMetronome,
    )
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

private fun selectedTabForRoute(route: String?): TopLevel? = when (route) {
    TopLevel.Inbox.route -> TopLevel.Inbox
    TopLevel.Queue.route, HISTORY_ROUTE -> TopLevel.Queue
    TopLevel.Subscriptions.route, PODCAST_ROUTE, SEARCH_ROUTE -> TopLevel.Subscriptions
    TopLevel.Settings.route, SETTINGS_CATEGORY_ROUTE, DOWNLOADS_ROUTE -> TopLevel.Settings
    else -> null
}

@Composable
private fun BottomBar(navController: NavHostController, currentRoute: String?, inboxCount: Int) {
    val selectedTab = selectedTabForRoute(currentRoute)
    NavigationBar {
        TopLevel.entries.forEach { dest ->
            NavigationBarItem(
                selected = selectedTab == dest,
                onClick = {
                    if (selectedTab == dest && currentRoute != dest.route) {
                        if (navController.popBackStack(dest.route, inclusive = false)) return@NavigationBarItem
                    }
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
                    container.feedRepository,
                    container.metronome,
                )
            }
        },
    )
}

// ---- screen transitions ----

private val sheetOpenSpring = spring<Float>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow)
private val sheetCloseTween = tween<Float>(260, easing = FastOutLinearInEasing)

private fun isTopLevelRoute(route: String?) = TopLevel.entries.any { it.route == route }

/** Tabs cross-fade; opening a detail screen slides it in a little from the end side. */
private fun screenEnter(from: String?, to: String?): EnterTransition = when {
    isTopLevelRoute(from) && isTopLevelRoute(to) -> fadeIn(tween(220, delayMillis = 60))
    else -> slideInHorizontally(tween(300, easing = FastOutSlowInEasing)) { it / 10 } + fadeIn(tween(240))
}

private fun screenExit(from: String?, to: String?): ExitTransition = when {
    isTopLevelRoute(from) && isTopLevelRoute(to) -> fadeOut(tween(120))
    else -> slideOutHorizontally(tween(300, easing = FastOutSlowInEasing)) { -it / 20 } + fadeOut(tween(200))
}

private fun screenPopEnter(from: String?, to: String?): EnterTransition = when {
    else -> slideInHorizontally(tween(300, easing = FastOutSlowInEasing)) { -it / 20 } + fadeIn(tween(240))
}

private fun screenPopExit(from: String?, to: String?): ExitTransition = when {
    else -> slideOutHorizontally(tween(260, easing = FastOutSlowInEasing)) { it / 10 } + fadeOut(tween(200))
}
