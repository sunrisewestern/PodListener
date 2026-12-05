package com.podlistener

import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.podlistener.data.SubscribeResult
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.data.db.EpisodeEntity
import com.podlistener.data.db.EpisodeState
import com.podlistener.playback.PlaybackService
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
        compose.waitUntil(10_000) { container.playback.state.value?.isPlaying == true }
        // Secondary podcast page shows bottom nav bar, not the mini player.
        compose.onNodeWithTag("mini_player").assertDoesNotExist()
        compose.onNodeWithTag("nav_subscriptions").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("mini_player"), 10_000)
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
    fun miniPlayerOnlyShowsPlayPauseAndSkipEpisode() {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val wav1 = TestAudio.writeSilentWav(File(dir, "mini1.wav"), seconds = 20)
        val wav2 = TestAudio.writeSilentWav(File(dir, "mini2.wav"), seconds = 20)
        val url = "https://test.example/mini-feed.xml"
        fetcher.feeds[url] = FakeFeedFetcher.rssWithMedia(
            "Mini Cast",
            Triple("m1", "Mini one", Uri.fromFile(wav1).toString()),
            Triple("m2", "Mini two", Uri.fromFile(wav2).toString()),
        )
        val (m1Id, m2Id) = runBlocking {
            val fId = (container.feedRepository.subscribe(url) as SubscribeResult.Subscribed).feedId
            val eps = container.database.episodeDao().getForFeed(fId).associateBy { it.guid }
            val id1 = eps.getValue("m1").id
            val id2 = eps.getValue("m2").id
            container.queueRepository.add(DEFAULT_QUEUE_ID, id1)
            container.queueRepository.add(DEFAULT_QUEUE_ID, id2)
            id1 to id2
        }
        container.settings.update {
            it.copy(notificationControlButtons = PlayerControlButton.entries.toSet())
        }
        compose.setContent { PodListenerRoot(container) }
        InstrumentationRegistry.getInstrumentation().runOnMainSync { container.playback.play(m1Id) }
        compose.waitUntil(10_000) {
            container.playback.state.value?.episodeId == m1Id && container.playback.state.value?.isPlaying == true
        }
        compose.waitUntilAtLeastOneExists(hasTestTag("mini_player"), 5_000)

        compose.onNodeWithTag("mini_play_pause").assertIsDisplayed()
        compose.onNodeWithTag("mini_skip_episode").assertIsDisplayed()
        compose.onNodeWithTag("mini_sleep_timer").assertDoesNotExist()
        compose.onNodeWithTag("mini_speed").assertDoesNotExist()
        compose.onNodeWithTag("mini_rewind").assertDoesNotExist()
        compose.onNodeWithTag("mini_fast_forward").assertDoesNotExist()

        compose.onNodeWithTag("mini_skip_episode").performClick()
        compose.waitUntil(10_000) { container.playback.state.value?.episodeId == m2Id }
        compose.waitUntil(5_000) {
            runBlocking { container.feedRepository.getEpisode(m1Id)!!.state } == EpisodeState.PLAYED
        }
    }

    @Test
    fun notificationControlsFollowSettingsAndExecuteActions() {
        openPodcastAndPlay()

        // Default: Rewind + Fast-forward beside play, the running metronome far left.
        compose.waitUntil(5_000) {
            container.playback.mediaButtonPreferences.value.map {
                it.sessionCommand?.customAction ?: it.playerCommand.toString()
            } == listOf(
                Player.COMMAND_SEEK_BACK.toString(),
                Player.COMMAND_SEEK_FORWARD.toString(),
                PlaybackService.ACTION_TOGGLE_METRONOME,
            )
        }
        // Its icon follows the metronome, which runs over the podcast without pausing it.
        fun metronomeIcon() = container.playback.mediaButtonPreferences.value
            .single { it.sessionCommand?.customAction == PlaybackService.ACTION_TOGGLE_METRONOME }.iconResId
        assertEquals(R.drawable.ic_notif_metronome, metronomeIcon())
        container.metronome.start()
        compose.waitUntil(5_000) { metronomeIcon() == R.drawable.ic_notif_metronome_active }
        Thread.sleep(1_000)
        assertEquals(true, container.playback.state.value?.isPlaying)
        container.metronome.stop()
        compose.waitUntil(5_000) { metronomeIcon() == R.drawable.ic_notif_metronome }

        // All 5 enabled: the notification has four places (see notificationLayout). Rewind and
        // fast-forward sit by play, sleep timer far left, skip episode far right; speed has no room.
        container.settings.update {
            it.copy(notificationControlButtons = PlayerControlButton.entries.toSet())
        }
        compose.waitUntil(5_000) {
            container.playback.mediaButtonPreferences.value.map {
                it.sessionCommand?.customAction ?: it.playerCommand.toString()
            } == listOf(
                Player.COMMAND_SEEK_BACK.toString(),
                Player.COMMAND_SEEK_FORWARD.toString(),
                PlaybackService.ACTION_TOGGLE_SLEEP_TIMER,
                PlaybackService.ACTION_SKIP_EPISODE,
            )
        }

        // Without the seek buttons, speed gets a place too.
        container.settings.update {
            it.copy(
                notificationControlButtons = setOf(
                    PlayerControlButton.SLEEP_TIMER,
                    PlayerControlButton.SPEED,
                    PlayerControlButton.SKIP_EPISODE,
                ),
            )
        }
        compose.waitUntil(5_000) {
            container.playback.mediaButtonPreferences.value.mapNotNull { it.sessionCommand?.customAction } == listOf(
                PlaybackService.ACTION_TOGGLE_SLEEP_TIMER,
                PlaybackService.ACTION_SKIP_EPISODE,
                PlaybackService.ACTION_CYCLE_SPEED,
            )
        }

        InstrumentationRegistry.getInstrumentation().runOnMainSync { container.playback.cycleSpeed() }
        compose.waitUntil(5_000) { container.playback.state.value?.speed == 1.25f }

        InstrumentationRegistry.getInstrumentation().runOnMainSync { container.playback.toggleSleepTimer() }
        compose.waitUntil(5_000) { container.playback.state.value?.sleep?.active == true }

        InstrumentationRegistry.getInstrumentation().runOnMainSync { container.playback.toggleSleepTimer() }
        compose.waitUntil(5_000) { container.playback.state.value?.sleep?.active == false }

        container.settings.update { it.copy(notificationControlButtons = emptySet()) }
        compose.waitUntil(5_000) { container.playback.mediaButtonPreferences.value.isEmpty() }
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
    fun playerOpensEpisodeDetails() {
        openPodcastAndPlay()
        compose.onNodeWithTag("mini_player").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("player_episode_details"), 5_000)
        compose.onNodeWithTag("player_episode_details").performClick()

        compose.waitUntilDoesNotExist(hasTestTag("player_screen"), 5_000)
        compose.waitUntilAtLeastOneExists(hasTestTag("episode_title") and hasText("Twenty seconds of silence"), 5_000)
        // Playback keeps going; the mini player stays on the episode page.
        compose.onNodeWithTag("mini_player").assertIsDisplayed()
        assertTrue(container.playback.state.value?.isPlaying == true)
    }

    @Test
    fun backClosesPlayerBeforeLeavingTheScreen() {
        openPodcastAndPlay()
        compose.onNodeWithTag("mini_player").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("player_screen"), 5_000)

        androidx.test.espresso.Espresso.pressBack()
        compose.waitUntilDoesNotExist(hasTestTag("player_screen"), 5_000)
        // Only the player closed: still on Subscriptions, where it was opened (Back here would leave the app).
        compose.onNodeWithTag("subscriptions_grid").assertIsDisplayed()
        compose.onNodeWithTag("mini_player").assertIsDisplayed()

        // From an inner screen (the episode page, which also shows the mini player), Back closes the
        // player and stays on that page instead of popping it.
        compose.onNodeWithTag("feed_tile_$feedId").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Twenty seconds of silence"), 5_000)
        compose.onAllNodesWithText("Twenty seconds of silence").onFirst().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("episode_title"), 5_000)
        compose.waitUntilAtLeastOneExists(hasTestTag("mini_player"), 5_000)
        compose.onNodeWithTag("mini_player").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("player_screen"), 5_000)
        androidx.test.espresso.Espresso.pressBack()
        compose.waitUntilDoesNotExist(hasTestTag("player_screen"), 5_000)
        compose.onNodeWithTag("episode_title").assertIsDisplayed()
    }

    @Test
    fun resetPlaybackPositionMarksUnplayedWithUndo() {
        runBlocking {
            container.database.episodeDao().setListenState(episodeId, EpisodeState.PLAYED, 7_000, 1_000, 1_000)
        }
        compose.setContent { PodListenerRoot(container) }
        compose.waitUntilAtLeastOneExists(hasText("Audio Cast"), 5_000)
        compose.onNodeWithText("Audio Cast").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Twenty seconds of silence"), 5_000)
        compose.onAllNodesWithText("Twenty seconds of silence").onFirst().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("episode_title"), 5_000)

        compose.onNodeWithContentDescription("Episode options").performClick()
        compose.onNodeWithText("Reset playback position").performClick()
        compose.waitUntil(5_000) { episode().let { it.position == 0L && it.state == EpisodeState.UNPLAYED } }

        compose.waitUntilAtLeastOneExists(hasText("Undo"), 5_000)
        compose.onNodeWithText("Undo").performClick()
        compose.waitUntil(5_000) { episode().let { it.position == 7_000L && it.state == EpisodeState.PLAYED } }

        // A new, untouched episode has nothing to reset.
        runBlocking { container.database.episodeDao().setListenState(episodeId, EpisodeState.NEW, 0, 1_000, 2_000) }
        compose.onNodeWithContentDescription("Episode options").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Mark played"), 5_000)
        compose.onNodeWithText("Reset playback position").assertDoesNotExist()
    }

    @Test
    fun tappingArtworkInFullPlayerPausesAndResumes() {
        openPodcastAndPlay()
        InstrumentationRegistry.getInstrumentation().runOnMainSync { container.playback.play(episodeId) }
        compose.waitUntil(10_000) { container.playback.state.value?.isPlaying == true }
        compose.onNodeWithTag("mini_player").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("player_artwork"), 5_000)

        compose.onNodeWithTag("player_artwork").performClick()
        compose.waitUntil(5_000) { container.playback.state.value?.isPlaying == false }
        compose.onNodeWithTag("player_artwork").performClick()
        compose.waitUntil(5_000) { container.playback.state.value?.isPlaying == true }
    }

    @Test
    fun earbudNextAndPreviousKeysJumpForwardAndBack() {
        container.settings.update { it.copy(rewindSeconds = 10, fastForwardSeconds = 5) }
        runBlocking { container.feedRepository.savePosition(episodeId, 12_000, 20_000) }
        openPodcastAndPlay()
        InstrumentationRegistry.getInstrumentation().runOnMainSync { container.playback.pause() }
        compose.waitUntil(5_000) { container.playback.state.value?.isPlaying == false }
        val audio = InstrumentationRegistry.getInstrumentation().targetContext
            .getSystemService(android.media.AudioManager::class.java)
        fun press(keyCode: Int) {
            audio.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, keyCode))
            audio.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, keyCode))
        }
        val start = container.playback.state.value!!.positionMs

        // Triple tap on most earbuds: back 10 s.
        press(android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS)
        compose.waitUntil(5_000) { container.playback.state.value!!.positionMs <= start - 8_000 }
        val afterBack = container.playback.state.value!!.positionMs

        // Double tap: forward 5 s, same episode.
        press(android.view.KeyEvent.KEYCODE_MEDIA_NEXT)
        compose.waitUntil(5_000) { container.playback.state.value!!.positionMs >= afterBack + 4_000 }
        val state = container.playback.state.value!!
        assertTrue("position ${state.positionMs}", state.positionMs < afterBack + 7_000)
        assertEquals(episodeId, state.episodeId)
    }

    @Test
    fun swipeUpOnFullPlayerStaysOnPlayer() {
        openPodcastAndPlay()
        compose.onNodeWithTag("mini_player").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("player_title"), 5_000)

        compose.onNodeWithTag("player_screen").performTouchInput {
            swipeUp(startY = centerY + 200f, endY = top + 40f)
        }
        compose.waitForIdle()
        Thread.sleep(1_000)
        compose.onNodeWithTag("player_title").assertIsDisplayed()
        assertEquals(0, compose.onAllNodesWithTag("episode_title").fetchSemanticsNodes().size)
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
    fun draggingMiniPlayerMovesFullPlayerWithFinger() {
        openPodcastAndPlay()
        compose.waitUntilAtLeastOneExists(hasTestTag("mini_player"), 5_000)
        val travel = compose.onNodeWithTag("mini_player").fetchSemanticsNode().boundsInRoot.top

        // Slow drags (no fling): where the finger lets go decides.
        fun TouchInjectionScope.slowly(dy: Float) {
            repeat(20) {
                moveBy(Offset(0f, dy / 20f))
                advanceEventTime(60)
            }
            // Hold still so the release carries no velocity.
            repeat(4) {
                advanceEventTime(60)
                moveBy(Offset(0f, 0.01f))
            }
        }

        // Mid-drag the full player is already on screen, following the finger.
        compose.onNodeWithTag("mini_player").performTouchInput {
            down(center)
            slowly(-travel * 0.4f)
        }
        compose.waitUntilAtLeastOneExists(hasTestTag("player_screen"), 2_000)
        // Back down and let go: it collapses into the mini player again.
        compose.onNodeWithTag("mini_player").performTouchInput {
            slowly(travel * 0.35f)
            up()
        }
        compose.waitUntilDoesNotExist(hasTestTag("player_screen"), 5_000)
        compose.onNodeWithTag("mini_player").assertIsDisplayed()

        // Let go past a third of the way: it settles open.
        compose.onNodeWithTag("mini_player").performTouchInput {
            down(center)
            slowly(-travel * 0.5f)
            up()
        }
        compose.waitUntilAtLeastOneExists(hasTestTag("player_title"), 5_000)
        compose.waitUntilDoesNotExist(hasTestTag("mini_player"), 5_000)
        compose.onNodeWithTag("player_title").assertIsDisplayed()
    }

    @Test
    fun clickingPodcastNameInPlayerOpensPodcastPage() {
        openPodcastAndPlay()
        compose.waitUntilAtLeastOneExists(hasTestTag("nav_inbox"), 5_000)
        compose.onNodeWithTag("nav_inbox").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Inbox is empty"), 5_000)
        compose.onNodeWithTag("mini_player").assertIsDisplayed()

        compose.onNodeWithTag("mini_player").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("player_podcast"), 5_000)
        compose.onNodeWithTag("nav_inbox").assertDoesNotExist()
        compose.onNodeWithTag("mini_player").assertDoesNotExist()
        compose.onNodeWithTag("player_podcast").assertTextEquals("Audio Cast").performClick()

        // Secondary podcast page: bottom nav bar shown, mini player hidden.
        compose.waitUntilAtLeastOneExists(hasTestTag("podcast_title"), 5_000)
        compose.onNodeWithTag("podcast_title").assertTextEquals("Audio Cast")
        compose.onNodeWithTag("nav_subscriptions").assertIsDisplayed()
        compose.onNodeWithTag("mini_player").assertDoesNotExist()

        // Episode detail page: mini player shown, bottom nav bar hidden.
        compose.onNodeWithTag("episode_$episodeId").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("episode_title"), 5_000)
        compose.onNodeWithTag("mini_player").assertIsDisplayed()
        compose.onNodeWithTag("nav_subscriptions").assertDoesNotExist()

        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("podcast_title"), 5_000)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Inbox is empty"), 5_000)
    }
}
