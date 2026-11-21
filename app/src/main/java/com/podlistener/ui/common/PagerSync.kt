package com.podlistener.ui.common

import androidx.compose.foundation.pager.PagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.drop

/**
 * Keeps a pager of pages (queues, tag groups) and the selected page in step both ways: a page the
 * user swipes to becomes the selection, and a selection made elsewhere (a chip, playback moving to
 * the next queue) scrolls the pager there.
 */
@Composable
fun SyncPagerWithSelection(pagerState: PagerState, selectedIndex: Int, onSwipedTo: (Int) -> Unit) {
    val currentOnSwipedTo by rememberUpdatedState(onSwipedTo)
    val currentSelected by rememberUpdatedState(selectedIndex)
    var placed by remember { mutableStateOf(false) }
    LaunchedEffect(selectedIndex) {
        if (selectedIndex < 0 || selectedIndex >= pagerState.pageCount) return@LaunchedEffect
        if (!placed) {
            // First time (e.g. the pages just loaded): jump, don't animate across.
            pagerState.scrollToPage(selectedIndex)
            placed = true
        } else if (selectedIndex != pagerState.currentPage && !pagerState.isScrollInProgress) {
            pagerState.animateScrollToPage(selectedIndex)
        }
    }
    LaunchedEffect(pagerState) {
        snapshotFlow { pagerState.settledPage }.drop(1).collect { page ->
            if (placed && page != currentSelected) currentOnSwipedTo(page)
        }
    }
}
