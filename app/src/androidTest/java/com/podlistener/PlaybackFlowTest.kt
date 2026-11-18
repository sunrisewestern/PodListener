package com.podlistener

import android.net.Uri
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.podlistener.data.SubscribeResult
import com.podlistener.data.db.EpisodeEntity
import com.podlistener.data.db.EpisodeState
import com.podlistener.ui.PodListenerRoot
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Drives real playback through PlaybackService with a locally generated WAV file, so no network
 * is needed. Checks the mini/full player, resume-position saving, speed and end-of-episode.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class PlaybackFlowTest {

    @get:Rule val compose = createComposeRule()

    private val fetcher = FakeFeedFetcher()
    private lateinit var container: AppContainer
    private var feedId = 0L
    private var episodeId = 0L

    @Before
    fun setUp() {
        container = installTestContainer(fetcher)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val audio = TestAudio.writeSilentWav(File(context.cacheDir, "test-episode.wav"), seconds = 20)
        fetcher.feeds[FakeFeedFetcher.URL] = FakeFeedFetcher.rssWithMedia(
            "Audio Cast",
            Triple("tone", "Twenty seconds of silence", Uri.fromFile(audio).toString()),
        )
        runBlocking {
            val result = container.feedRepository.subscribe(FakeFeedFetcher.URL)
            feedId = (result as SubscribeResult.Subscribed).feedId
            episodeId = episode().id
        }
    }

    @After
    fun tearDown() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { container.playback.stop() }
        compose.waitForIdle()
        Thread.sleep(500) // let the service finish its last write before the DB closes
        container.database.close()
    }

    private fun episode(): EpisodeEntity = runBlocking {
        container.database.episodeDao().getForFeed(feedId).single()
    }

    private fun openPodcastAndPlay() {
        compose.setContent { PodListenerRoot(container) }
        compose.waitUntilAtLeastOneExists(hasText("Audio Cast"), 5_000)
        compose.onNodeWithText("Audio Cast").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("play_$episodeId"), 5_000)
        compose.onNodeWithTag("play_$episodeId").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("mini_player"), 10_000)
        // Mini player's button flips to Pause once audio is actually playing.
        compose.waitUntil(10_000) { container.playback.state.value?.isPlaying == true }
    }

    @Test
    fun playShowsMiniPlayerAndLeavesInbox() {
        assertEquals(EpisodeState.NEW, episode().state)
        openPodcastAndPlay()

        compose.onNodeWithTag("mini_player").assertIsDisplayed()
        compose.onNode(
            hasText("Twenty seconds of silence") and hasAnyAncestor(hasTestTag("mini_player")),
            useUnmergedTree = true,
        ).assertExists()
        compose.waitUntil(5_000) { episode().state == EpisodeState.UNPLAYED }
    }

    @Test
    fun pauseSavesResumePosition() {
        openPodcastAndPlay()
        Thread.sleep(2_000)
        compose.onNodeWithTag("mini_play_pause").performClick()
        compose.waitUntil(5_000) { container.playback.state.value?.isPlaying == false }
        compose.waitUntil(5_000) { episode().position >= 1_000 }
        val saved = episode()
        assertTrue("position ${saved.position}", saved.position in 1_000..10_000)
        // The feed claims 30:00; the player's measured 20 s replaces it.
        assertTrue("duration ${saved.duration}", saved.duration in 19_000..21_000)
    }

    @Test
    fun resumesFromSavedPosition() {
        runBlocking { container.feedRepository.savePosition(episodeId, 12_000, 20_000) }
        openPodcastAndPlay()
        val position = container.playback.state.value!!.positionMs
        assertTrue("resumed at $position", position >= 11_000)
    }

    @Test
    fun sleepTimerPausesPlayback() {
        openPodcastAndPlay()
        compose.onNodeWithTag("mini_player").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("sleep_button"), 5_000)
        // The menu offers minutes; the controller API takes any duration, so use 2 s here.
        InstrumentationRegistry.getInstrumentation().runOnMainSync { container.playback.setSleepTimer(2_000) }
        compose.waitUntil(5_000) { container.playback.state.value?.sleep?.active == true }
        compose.onNodeWithTag("sleep_button").assertTextContains("Sleep in", substring = true)
        compose.waitUntil(8_000) { container.playback.state.value?.isPlaying == false }
        compose.waitUntil(5_000) { container.playback.state.value?.sleep?.active == false }
        compose.onNodeWithTag("sleep_button").assertTextContains("Sleep timer")
    }

    @Test
    fun sleepTimerMenuSetsAndCancels() {
        openPodcastAndPlay()
        compose.onNodeWithTag("mini_player").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("sleep_button"), 5_000)
        compose.onNodeWithTag("sleep_button").performClick()
        compose.onNodeWithText("15 minutes").performClick()
        compose.waitUntil(5_000) {
            (container.playback.state.value?.sleep?.remainingAt(android.os.SystemClock.elapsedRealtime()) ?: 0) > 14 * 60_000
        }
        compose.onNodeWithTag("sleep_button").assertTextContains("Sleep in 1", substring = true)

        compose.onNodeWithTag("sleep_button").performClick()
        compose.onNodeWithText("Cancel timer").performClick()
        compose.waitUntil(5_000) { container.playback.state.value?.sleep?.active == false }
        assertTrue(container.playback.state.value!!.isPlaying)
    }

    @Test
    fun fullPlayerSkipsAndChangesSpeed() {
        openPodcastAndPlay()
        compose.onNodeWithTag("mini_player").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("player_title"), 5_000)
        compose.onNodeWithText("Twenty seconds of silence").assertIsDisplayed()

        compose.onNodeWithTag("speed_button").performClick()
        compose.onNodeWithText("1.5×").performClick()
        compose.waitUntil(5_000) { container.playbackPrefs.speed == 1.5f }
        compose.onNodeWithTag("speed_button").assertTextContains("1.5×")

        compose.onNodeWithContentDescription("Rewind 10 seconds").performClick()
        compose.waitUntil(5_000) { container.playback.state.value!!.positionMs < 3_000 }

        // +30 s on a 20 s file runs to the end: the episode is marked played.
        compose.onNodeWithContentDescription("Skip forward 30 seconds").performClick()
        compose.waitUntil(10_000) { episode().state == EpisodeState.PLAYED }
        assertEquals(0L, episode().position)
        compose.waitUntilAtLeastOneExists(hasContentDescription("Play"), 5_000)

        compose.onNodeWithContentDescription("Close player").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("mini_player"), 5_000)
    }
}
