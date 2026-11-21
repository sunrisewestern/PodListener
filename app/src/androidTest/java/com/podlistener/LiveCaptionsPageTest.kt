package com.podlistener

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.podlistener.captions.CaptionLine
import com.podlistener.captions.CaptionStatus
import com.podlistener.captions.CaptionTranscript
import com.podlistener.captions.LiveCaptionsState
import com.podlistener.playback.NowPlaying
import com.podlistener.ui.player.PlayerScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The full player's captions page, with seeded caption state (no ML Kit needed). */
@RunWith(AndroidJUnit4::class)
class LiveCaptionsPageTest {
    @get:Rule val compose = createComposeRule()

    private val nowPlaying = NowPlaying(
        episodeId = 7, title = "Episode seven", podcast = "Test cast", artworkUri = null,
        isPlaying = true, isBuffering = false, ended = false,
        positionMs = 120_000, durationMs = 3_600_000, speed = 1f,
    )

    private val captions = LiveCaptionsState(
        status = CaptionStatus.Listening,
        episodeId = 7,
        transcript = CaptionTranscript(
            lines = listOf(CaptionLine("Welcome back to the show.", 61_000), CaptionLine("Today we talk about tides.", 75_000)),
        ).onPartial("and the moon", 118_000),
    )

    @Test fun swipeShowsCaptionsReportsVisibilityAndTapSeeks() {
        val visibility = mutableListOf<Boolean>()
        val seeks = mutableListOf<Long>()
        compose.setContent {
            PlayerScreen(
                nowPlaying = nowPlaying, onClose = {}, onTogglePlayPause = {}, onSkipBack = {}, onSkipForward = {},
                onSeek = { seeks += it }, onSpeed = {},
                captions = captions, onCaptionsVisible = { visibility += it },
            )
        }
        compose.onNodeWithTag("player_title").assertIsDisplayed()
        compose.onNodeWithTag("player_pager").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onNodeWithTag("captions_page").assertIsDisplayed()
        compose.onNodeWithText("Today we talk about tides.").assertIsDisplayed()
        compose.onNodeWithTag("captions_partial").assertIsDisplayed()
        assertEquals(true, visibility.lastOrNull())

        compose.onNodeWithTag("captions_line_0").performClick()
        assertEquals(listOf(61_000L), seeks)

        compose.onNodeWithTag("player_page_dot_0").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("player_title").assertIsDisplayed()
        assertEquals(false, visibility.lastOrNull())
    }

    @Test fun downloadableShowsDownloadButton() {
        var downloads = 0
        compose.setContent {
            PlayerScreen(
                nowPlaying = nowPlaying, onClose = {}, onTogglePlayPause = {}, onSkipBack = {}, onSkipForward = {},
                onSeek = {}, onSpeed = {},
                captions = LiveCaptionsState(status = CaptionStatus.Downloadable, episodeId = 7),
                onDownloadCaptionsModel = { downloads++ },
            )
        }
        compose.onNodeWithTag("player_page_dot_1").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("captions_download").performClick()
        assertEquals(1, downloads)
    }

    @Test fun needsPermissionExplainsAndOffersAllow() {
        compose.setContent {
            PlayerScreen(
                nowPlaying = nowPlaying, onClose = {}, onTogglePlayPause = {}, onSkipBack = {}, onSkipForward = {},
                onSeek = {}, onSpeed = {},
                captions = LiveCaptionsState(status = CaptionStatus.NeedsPermission, episodeId = 7),
            )
        }
        compose.onNodeWithTag("player_page_dot_1").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("captions_needs_permission").assertIsDisplayed()
        compose.onNodeWithTag("captions_allow_permission").assertIsDisplayed()
    }

    @Test fun settingOffMeansNoPager() {
        var state by mutableStateOf<LiveCaptionsState?>(null)
        compose.setContent {
            PlayerScreen(
                nowPlaying = nowPlaying, onClose = {}, onTogglePlayPause = {}, onSkipBack = {}, onSkipForward = {},
                onSeek = {}, onSpeed = {}, captions = state,
            )
        }
        assertTrue(compose.onAllNodesWithTagCount("player_pager") == 0)
        state = captions
        compose.waitForIdle()
        compose.onNodeWithTag("player_pager").assertIsDisplayed()
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.onAllNodesWithTagCount(tag: String) =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes().size
}
