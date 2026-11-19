package com.podlistener

import android.net.Uri
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.podlistener.data.SubscribeResult
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.data.db.EpisodeEntity
import com.podlistener.data.db.EpisodeState
import com.podlistener.settings.AutoSleepMode
import com.podlistener.settings.PlayerControlButton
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
        compose.waitUntilAtLeastOneExists(hasTestTag("sleep_timer_banner"), 5_000)
        compose.onNodeWithTag("sleep_banner_minutes").assertTextEquals("15 min")
        compose.onNodeWithText("30 minutes").performClick()
        compose.waitUntil(5_000) {
            (container.playback.state.value?.sleep?.remainingAt(android.os.SystemClock.elapsedRealtime()) ?: 0) > 29 * 60_000
        }
        compose.onNodeWithTag("sleep_button").assertTextContains("Sleep in 2", substring = true)

        // Re-opening the banner remembers the last set time (30 min).
        compose.onNodeWithTag("sleep_button").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("sleep_timer_banner"), 5_000)
        compose.onNodeWithTag("sleep_banner_minutes").assertTextEquals("30 min")
        compose.onNodeWithText("Cancel timer").performClick()
        compose.waitUntil(5_000) { container.playback.state.value?.sleep?.active == false }
        assertTrue(container.playback.state.value!!.isPlaying)
    }

    @Test
    fun skipTheRestMarksPlayedAndAdvancesQueue() {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val wav1 = TestAudio.writeSilentWav(File(dir, "skip1.wav"), seconds = 20)
        val wav2 = TestAudio.writeSilentWav(File(dir, "skip2.wav"), seconds = 20)
        val skipUrl = "https://test.example/skip-feed.xml"
        fetcher.feeds[skipUrl] = FakeFeedFetcher.rssWithMedia(
            "Skip Cast",
            Triple("sk1", "Skip one", Uri.fromFile(wav1).toString()),
            Triple("sk2", "Skip two", Uri.fromFile(wav2).toString()),
        )
        val (sk1Id, sk2Id) = runBlocking {
            val fId = (container.feedRepository.subscribe(skipUrl) as SubscribeResult.Subscribed).feedId
            val eps = container.database.episodeDao().getForFeed(fId).associateBy { it.guid }
            val id1 = eps.getValue("sk1").id
            val id2 = eps.getValue("sk2").id
            container.queueRepository.add(DEFAULT_QUEUE_ID, id1)
            container.queueRepository.add(DEFAULT_QUEUE_ID, id2)
            id1 to id2
        }

        compose.setContent { PodListenerRoot(container) }
        InstrumentationRegistry.getInstrumentation().runOnMainSync { container.playback.play(sk1Id) }
        compose.waitUntil(10_000) { container.playback.state.value?.episodeId == sk1Id && container.playback.state.value?.isPlaying == true }
        compose.waitUntilAtLeastOneExists(hasTestTag("mini_player"), 5_000)
        compose.onNodeWithTag("mini_player").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("player_skip_rest"), 5_000)

        compose.onNodeWithTag("player_skip_rest").performClick()
        compose.waitUntil(10_000) { container.playback.state.value?.episodeId == sk2Id }
        compose.waitUntil(5_000) { runBlocking { container.feedRepository.getEpisode(sk1Id)!!.state } == EpisodeState.PLAYED }
    }

    @Test
    fun autoStartSleepTimerStartsOnPlayback() {
        container.settings.update {
            it.copy(autoSleepMode = AutoSleepMode.ALWAYS, lastSleepTimerMinutes = 25)
        }
        openPodcastAndPlay()
        compose.waitUntil(5_000) { container.playback.state.value?.sleep?.active == true }
        val remaining = container.playback.state.value!!.sleep.remainingAt(android.os.SystemClock.elapsedRealtime())
        assertTrue("remaining $remaining", remaining > 24 * 60_000L)
    }

    @Test
    fun resumeActionPlaysLastOrQueuedEpisodeAndStopClears() {
        openPodcastAndPlay()
        compose.onNodeWithTag("mini_play_pause").performClick()
        compose.waitUntil(5_000) { container.playback.state.value?.isPlaying == false }

        InstrumentationRegistry.getInstrumentation().runOnMainSync { container.playback.resume() }
        compose.waitUntil(10_000) { container.playback.state.value?.isPlaying == true }

        InstrumentationRegistry.getInstrumentation().runOnMainSync { container.playback.stop() }
        compose.waitUntil(5_000) { container.playback.state.value == null }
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

    @Test
    fun miniPlayerShowsConfiguredControlsInOrder() {
        container.settings.update {
            it.copy(miniPlayerButtons = PlayerControlButton.entries.toSet())
        }
        openPodcastAndPlay()

        val tags = listOf(
            "mini_sleep_timer",
            "mini_speed",
            "mini_rewind",
            "mini_play_pause",
            "mini_fast_forward",
            "mini_skip_episode",
        )
        tags.forEach { tag -> compose.waitUntilAtLeastOneExists(hasTestTag(tag), 5_000) }
        val leftEdges = tags.map { tag ->
            compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.left
        }
        for (i in 0 until leftEdges.lastIndex) {
            assertTrue(
                "Expected ${tags[i]} (${leftEdges[i]}) left of ${tags[i + 1]} (${leftEdges[i + 1]})",
                leftEdges[i] < leftEdges[i + 1],
            )
        }
    }

    @Test
    fun toggleResumeStopAlternatesBetweenPlayingAndPaused() {
        openPodcastAndPlay()
        assertEquals(true, container.playback.state.value?.isPlaying)

        InstrumentationRegistry.getInstrumentation().runOnMainSync { container.playback.toggleResumeStop() }
        compose.waitUntil(5_000) { container.playback.state.value?.isPlaying == false }

        InstrumentationRegistry.getInstrumentation().runOnMainSync { container.playback.toggleResumeStop() }
        compose.waitUntil(10_000) { container.playback.state.value?.isPlaying == true }
    }

    @Test
    fun slideUpMiniPlayerOpensAndSlideDownMinimizes() {
        openPodcastAndPlay()

        compose.onNodeWithTag("mini_player").performTouchInput { swipeUp() }
        compose.waitUntilAtLeastOneExists(hasTestTag("player_screen"), 5_000)
        compose.onNodeWithTag("player_title").assertIsDisplayed()

        // Dragging down from the body minimizes back to the mini player.
        compose.onNodeWithTag("player_screen").performTouchInput {
            swipeDown(startY = centerY, endY = bottom)
        }
        compose.waitUntilDoesNotExist(hasTestTag("player_screen"), 5_000)
        compose.waitUntilAtLeastOneExists(hasTestTag("mini_player"), 5_000)

        // Swiping up again and dragging down from the top bar also minimizes.
        compose.onNodeWithTag("mini_player").performTouchInput { swipeUp() }
        compose.waitUntilAtLeastOneExists(hasTestTag("player_screen"), 5_000)
        compose.onNodeWithTag("player_screen").performTouchInput {
            swipeDown(startY = top + 24f, endY = centerY + 120f)
        }
        compose.waitUntilDoesNotExist(hasTestTag("player_screen"), 5_000)
        compose.waitUntilAtLeastOneExists(hasTestTag("mini_player"), 5_000)
    }

    @Test
    fun clickingPodcastNameInPlayerOpensPodcastPage() {
        openPodcastAndPlay()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("nav_inbox"), 5_000)
        compose.onNodeWithTag("nav_inbox").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Inbox is empty"), 5_000)

        compose.onNodeWithTag("mini_player").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("player_podcast"), 5_000)
        compose.onNodeWithTag("player_podcast").assertTextEquals("Audio Cast").performClick()

        compose.waitUntilAtLeastOneExists(hasTestTag("podcast_title"), 5_000)
        compose.onNodeWithTag("podcast_title").assertTextEquals("Audio Cast")
        compose.onNodeWithTag("mini_player").assertIsDisplayed()

        // Opening the player from the podcast page and tapping the podcast name returns without stacking duplicates.
        compose.onNodeWithTag("mini_player").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("player_podcast"), 5_000)
        compose.onNodeWithTag("player_podcast").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("podcast_title"), 5_000)

        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Inbox is empty"), 5_000)
    }
}
