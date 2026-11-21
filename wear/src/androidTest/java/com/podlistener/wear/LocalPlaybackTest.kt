package com.podlistener.wear

import android.media.AudioManager
import android.net.Uri
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performRotaryScrollInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.podlistener.sync.WatchOpType
import com.podlistener.wear.data.WatchDatabase
import com.podlistener.wear.ui.MainActivity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement

/** Playing on the watch itself, with the phone away, and its edits reaching the phone later. */
@RunWith(AndroidJUnit4::class)
class LocalPlaybackTest {
    private lateinit var container: WatchContainer
    private lateinit var phone: FakePhone

    private val seed = object : TestRule {
        override fun apply(base: Statement, description: Description) = object : Statement() {
            override fun evaluate() {
                phone = FakePhone(connected = false)
                container = installTestContainer(phone)
                val short = Uri.fromFile(silentWav("short.wav", seconds = 2)).toString()
                val long = Uri.fromFile(silentWav("long.wav", seconds = 60)).toString()
                runBlocking {
                    container.repository.apply(
                        snapshot(
                            queues = mapOf((1L to "Up next") to listOf(1L, 2L)),
                            episodes = listOf(
                                episode(1, "Short one", duration = 2_000).copy(mediaUrl = short),
                                episode(2, "Long one", duration = 60_000).copy(mediaUrl = long),
                            ),
                        ),
                    )
                }
                base.evaluate()
            }
        }
    }
    private val compose = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(seed).around(compose)

    @After
    fun tearDown() {
        container.localPlayback.pause()
        Thread.sleep(300)
    }

    private fun waitFor(what: String, timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > until) throw AssertionError("Timed out waiting for $what")
            Thread.sleep(100)
        }
    }

    private fun ops() = runBlocking { container.repository.pendingOps() }

    /** Episode detail is a scrolling list: bring the button into view first. */
    private fun clickInDetail(tag: String) {
        compose.onNodeWithTag("episode").performScrollToNode(hasTestTag(tag))
        compose.onNodeWithTag(tag).performClick()
    }

    @Test
    fun playsOnTheWatchAndGoesOnWithTheQueue() {
        compose.onNodeWithTag("player_source").assertTextContains("On watch", substring = true)
        compose.onNodeWithTag("player_toggle").performClick()
        waitFor("the first episode to play") { container.localPlayback.state.value?.let { it.episodeId == 1L && it.isPlaying } == true }
        // Two seconds later it has ended: played, out of the queue, and the next one plays.
        waitFor("the next episode") { container.localPlayback.state.value?.let { it.episodeId == 2L && it.isPlaying } == true }
        val finished = runBlocking { container.repository.episode(1) }!!
        assertEquals("PLAYED", finished.state)
        assertEquals(listOf(2L), runBlocking { container.repository.queueEpisodeIds(1) })
        val markPlayed = ops().single { it.type == WatchOpType.MARK_PLAYED }
        assertEquals(1L, markPlayed.episodeId)
        assertEquals(1L, markPlayed.queueId)
    }

    @Test
    fun pausingSavesThePositionAndThePhoneGetsItWhenBack() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { } // activity up
        compose.onNodeWithTag("player").performTouchInput { swipeLeft() }
        compose.onNodeWithTag("queue_item_2").performClick()
        clickInDetail("episode_play_watch")
        waitFor("playing on the watch") { container.localPlayback.state.value?.let { it.episodeId == 2L && it.isPlaying } == true }
        Thread.sleep(1_500)
        compose.onNodeWithTag("player_toggle").performClick() // pause
        waitFor("a saved position") { ops().any { it.type == WatchOpType.SET_POSITION && (it.positionMs ?: 0) > 500 } }
        assertTrue(runBlocking { container.repository.episode(2) }!!.position > 500)
        assertTrue(phone.batches.isEmpty()) // phone away: kept for later

        phone.connected.value = true
        phone.reachable.value = true
        waitFor("the edits sent and confirmed", 15_000) { ops().isEmpty() }
        assertTrue(phone.batches.flatMap { it.ops }.any { it.type == WatchOpType.SET_POSITION && it.episodeId == 2L })
    }

    @Test
    fun thePhoneStartingPausesTheWatch() {
        compose.onNodeWithTag("player").performTouchInput { swipeLeft() }
        compose.onNodeWithTag("queue_item_2").performClick()
        clickInDetail("episode_play_watch")
        waitFor("playing on the watch") { container.localPlayback.state.value?.let { it.episodeId == 2L && it.isPlaying } == true }
        container.localPlayback.pause() // what the phone's "pause the watch" message does
        waitFor("paused") { container.localPlayback.state.value?.isPlaying == false }
    }

    @Test
    fun queueEditsOnTheWatch() {
        compose.onNodeWithTag("player").performTouchInput { swipeLeft() }
        compose.onNodeWithTag("queue_item_2").performClick()
        clickInDetail("episode_move_top")
        compose.waitForIdle()
        waitFor("moved") { runBlocking { container.repository.queueEpisodeIds(1) } == listOf(2L, 1L) }
        compose.onNodeWithTag("queue_item_1").performClick()
        clickInDetail("episode_remove")
        waitFor("removed") { runBlocking { container.repository.queueEpisodeIds(1) } == listOf(2L) }
        assertEquals(listOf(WatchOpType.MOVE_TO_TOP, WatchOpType.REMOVE_FROM_QUEUE), ops().map { it.type })
        compose.onNodeWithTag("queue_item_2").assertIsDisplayed()
    }

    @Test
    fun watchContainerAllowsSpeakerByDefault() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val defaultContainer = WatchContainer(context, WatchDatabase.inMemory(context), snapshots = null)
        try {
            assertFalse(defaultContainer.requireHeadphones)
        } finally {
            defaultContainer.close()
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun volumeButtonOpensVolumeScreenAdjustsWatchVolumeAndGoesBack() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val audio = context.getSystemService(AudioManager::class.java)
        val min = audio.getStreamMinVolume(AudioManager.STREAM_MUSIC)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val original = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val mid = ((min + max) / 2).coerceIn(min, (max - 1).coerceAtLeast(min))
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, mid, 0)
        try {
            compose.onNodeWithTag("player_volume").performClick()
            compose.onNodeWithTag("volume_screen").assertIsDisplayed()
            compose.onNodeWithTag("volume_ring").assertIsDisplayed()
            compose.onNodeWithTag("volume_value").assertIsDisplayed()

            compose.onNodeWithTag("volume_up").performClick()
            compose.waitUntil(3_000) { audio.getStreamVolume(AudioManager.STREAM_MUSIC) == mid + 1 }

            compose.onNodeWithTag("volume_down").performClick()
            compose.waitUntil(3_000) { audio.getStreamVolume(AudioManager.STREAM_MUSIC) == mid }

            compose.onNodeWithTag("volume_screen").performRotaryScrollInput { rotateToScrollVertically(200f) }
            compose.waitUntil(3_000) { audio.getStreamVolume(AudioManager.STREAM_MUSIC) > mid }

            compose.waitForIdle()
            Espresso.pressBack()
            compose.waitUntil(3_000) {
                compose.onAllNodes(hasTestTag("volume_screen")).fetchSemanticsNodes().isEmpty() &&
                    compose.onAllNodes(hasTestTag("player_toggle")).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("player_toggle").assertIsDisplayed()
        } finally {
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, original, 0)
        }
    }
}
