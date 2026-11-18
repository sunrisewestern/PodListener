package com.podlistener.wear

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.podlistener.wear.ui.MainActivity
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WatchUiTest {
    private lateinit var container: WatchContainer

    /** Seeds the watch database before the activity starts. */
    private val seed = object : TestRule {
        override fun apply(base: Statement, description: Description) = object : Statement() {
            override fun evaluate() {
                container = installTestContainer()
                if (!description.methodName.startsWith("notSynced")) runBlocking {
                    container.repository.apply(
                        snapshot(
                            queues = mapOf((1L to "Up next") to listOf(1L, 2L), (5L to "Commute") to listOf(3L)),
                            episodes = listOf(
                                episode(1, "Morning news", position = 600_000),
                                episode(2, "Long interview"),
                                episode(3, "Commute pick"),
                                episode(9, "From the inbox"),
                            ),
                            nowPlaying = 9,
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

    @Test
    fun playerShowsThePhonesCurrentEpisode() {
        compose.onNodeWithTag("player_title").assertIsDisplayed()
        compose.onNodeWithText("From the inbox").assertIsDisplayed()
    }

    @Test
    fun queuePageListsTheActiveQueueAndOpensAnEpisode() {
        compose.onNodeWithTag("player").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onNodeWithText("Up next").assertIsDisplayed()
        compose.onNodeWithTag("queue_item_1").assertIsDisplayed()
        compose.onNodeWithText("Long interview").assertIsDisplayed()
        compose.onNodeWithTag("queue_item_1").performClick()
        compose.onNodeWithTag("episode_title").assertIsDisplayed()
        compose.onNodeWithText("Show 1").assertIsDisplayed()
        compose.onNodeWithText("50 min left", substring = true).assertIsDisplayed()
    }

    @Test
    fun switchingQueues() {
        compose.onNodeWithTag("player").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        compose.onNodeWithTag("queue_header").performClick()
        compose.onNodeWithTag("queue_option_5").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Commute").assertIsDisplayed()
        compose.onNodeWithText("Commute pick").assertIsDisplayed()
    }

    @Test
    fun notSyncedYetSaysSo() {
        compose.onNodeWithTag("player_empty").assertIsDisplayed()
        compose.onNodeWithText("Open PodListener on your phone to sync").assertIsDisplayed()
    }
}
