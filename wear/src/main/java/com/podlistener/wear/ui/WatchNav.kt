package com.podlistener.wear.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.navArgument
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import com.podlistener.wear.data.WatchRepository

/** Home (Player | Queue pager) → Episode detail, Queue picker. Swipe right to go back. */
@Composable
fun WatchNav(repository: WatchRepository) {
    val viewModel: WatchViewModel = viewModel { WatchViewModel(repository) }
    val state by viewModel.state.collectAsStateWithLifecycle()
    val nav = rememberSwipeDismissableNavController()
    MaterialTheme {
        AppScaffold {
            SwipeDismissableNavHost(navController = nav, startDestination = "home") {
                composable("home") {
                    HomePager(
                        state = state,
                        onOpenEpisode = { nav.navigate("episode/$it") },
                        onPickQueue = { nav.navigate("queues") },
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
                    EpisodeDetailScreen(episode)
                }
            }
        }
    }
}
