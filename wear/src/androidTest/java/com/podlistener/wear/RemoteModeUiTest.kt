package com.podlistener.wear

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performRotaryScrollInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.podlistener.sync.RemoteCommandType
import com.podlistener.sync.RemoteResult
import com.podlistener.sync.RemoteStatus
import com.podlistener.wear.ui.MainActivity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.junit.runners.model.Statement

/** The Player page controlling the phone. */
@RunWith(AndroidJUnit4::class)
class RemoteModeUiTest {
    private lateinit var container: WatchContainer
    private lateinit var phone: FakePhone

    private val seed = object : TestRule {
        override fun apply(base: Statement, description: Description) = object : Statement() {
            override fun evaluate() {
                phone = FakePhone(connected = !description.methodName.startsWith("disconnected"))
                container = installTestContainer(phone)
                runBlocking {
                    container.repository.apply(
                        snapshot(
                            queues = mapOf((1L to "Up next") to listOf(1L, 2L)),
                            episodes = listOf(episode(1, "Morning news"), episode(2, "Long interview"), episode(9, "From the inbox")),
                        ),
                    )
                    when {
                        // Last heard from 10 minutes ago (e.g. read back from the Data Layer's cache).
                        description.methodName.startsWith("stale") -> container.repository.setPhoneNowPlaying(
                            phonePlaying(positionAt = System.currentTimeMillis() - 10 * 60_000),
                        )
                        else -> container.repository.setPhoneNowPlaying(phonePlaying())
                    }
                }
                base.evaluate()
            }
        }
    }
    private val compose = createAndroidComposeRule<MainActivity>()

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(seed).around(compose)

    @Test
    fun showsWhatThePhonePlaysAndPausesIt() {
        compose.onNodeWithText("From the inbox").assertIsDisplayed()
        compose.onNodeWithTag("player_source").assertTextContains("On phone")
        compose.onNodeWithContentDescription("Pause").performClick()
        compose.waitUntil(3_000) { phone.commands.isNotEmpty() }
        assertEquals(RemoteCommandType.TOGGLE, phone.commands.single().type)
        assertEquals("epoch-1", phone.commands.single().libraryEpoch)
    }

    @Test
    fun skipsGoToThePhone() {
        compose.onNodeWithTag("player_back").performClick()
        compose.onNodeWithTag("player_forward").performClick()
        compose.waitUntil(3_000) { phone.commands.size == 2 }
        assertEquals(listOf(RemoteCommandType.SKIP_BACK, RemoteCommandType.SKIP_FORWARD), phone.commands.map { it.type })
    }

    @Test
    fun whenThePhoneCantStartPlaybackItSaysSo() {
        phone.reply = RemoteResult(RemoteStatus.NEEDS_PHONE, "Open PodListener on your phone to start playback")
        compose.onNodeWithTag("player_toggle").performClick()
        compose.waitUntil(3_000) { compose.onAllNodes(hasTestTag("player_message")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("player_message").assertTextContains("Open PodListener on your phone", substring = true)
    }

    @Test
    fun disconnectedShowsTheLastKnownEpisodeToPlayOnTheWatch() {
        compose.onNodeWithText("From the inbox").assertIsDisplayed()
        compose.onNodeWithTag("player_source").assertTextContains("phone not connected", substring = true)
        compose.onNodeWithContentDescription("Play").assertIsDisplayed() // not shown as playing
        assertEquals(emptyList<Any>(), phone.commands)
    }

    @Test
    fun staleNowPlayingIsShownPaused() {
        compose.onNodeWithText("From the inbox").assertIsDisplayed()
        compose.onNodeWithContentDescription("Play").assertIsDisplayed()
    }

    @Test
    fun playOnPhoneFromEpisodeDetail() {
        compose.onNodeWithTag("player").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onNodeWithTag("queue_item_2").performClick()
        compose.onNodeWithTag("episode").performScrollToNode(androidx.compose.ui.test.hasTestTag("episode_play_phone"))
        compose.onNodeWithTag("episode_play_phone").performClick()
        compose.waitUntil(3_000) { phone.commands.isNotEmpty() }
        with(phone.commands.single()) {
            assertEquals(RemoteCommandType.PLAY_EPISODE, type)
            assertEquals(2L, episodeId)
            assertEquals(1L, queueId)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun volumeButtonSendsVolumeCommandsToPhoneAndGoesBack() {
        phone.reply = RemoteResult(RemoteStatus.OK, volume = 5, volumeMin = 0, volumeMax = 10)
        compose.onNodeWithTag("player_volume").performClick()
        compose.onNodeWithTag("volume_screen").assertIsDisplayed()
        compose.onNodeWithTag("volume_ring").assertIsDisplayed()
        compose.waitUntil(3_000) {
            compose.onAllNodes(hasTestTag("volume_value")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("volume_value").assertTextContains("50%")

        compose.onNodeWithTag("volume_up").performClick()
        compose.waitUntil(3_000) {
            phone.commands.any { it.type == RemoteCommandType.VOLUME && it.direction > 0 }
        }

        compose.onNodeWithTag("volume_down").performClick()
        compose.waitUntil(3_000) {
            phone.commands.any { it.type == RemoteCommandType.VOLUME && it.direction < 0 }
        }

        val beforeRotary = phone.commands.count { it.type == RemoteCommandType.VOLUME && it.direction > 0 }
        compose.onNodeWithTag("volume_screen").performRotaryScrollInput { rotateToScrollVertically(200f) }
        compose.waitUntil(3_000) {
            phone.commands.count { it.type == RemoteCommandType.VOLUME && it.direction > 0 } > beforeRotary
        }

        compose.waitForIdle()
        Espresso.pressBack()
        compose.waitUntil(3_000) {
            compose.onAllNodes(hasTestTag("volume_screen")).fetchSemanticsNodes().isEmpty() &&
                compose.onAllNodes(hasTestTag("player_toggle")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("player_toggle").assertIsDisplayed()
    }
}
