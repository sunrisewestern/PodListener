package com.podlistener

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.podlistener.data.SubscribeResult
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.ui.PodListenerRoot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Queue page: long-press drag onto a queue chip, drop-elsewhere snap back, and swiping between rows. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class QueueDragAndEdgeSwipeTest {

    @get:Rule val compose = createComposeRule()

    private val fetcher = FakeFeedFetcher()
    private lateinit var container: AppContainer
    private val ids = mutableMapOf<String, Long>()
    private var commute = 0L

    @Before
    fun setUp() {
        container = installTestContainer(fetcher)
        runBlocking {
            fetcher.feeds[FakeFeedFetcher.URL] = FakeFeedFetcher.rss("Alpha Cast", "a1" to "Alpha one", "a0" to "Alpha zero")
            val feedId = (container.feedRepository.subscribe(FakeFeedFetcher.URL) as SubscribeResult.Subscribed).feedId
            container.database.episodeDao().getForFeed(feedId).forEach { ids[it.guid] = it.id }
            commute = container.queueRepository.createQueue("Commute")
            container.queueRepository.add(DEFAULT_QUEUE_ID, ids.getValue("a1"))
            container.queueRepository.add(DEFAULT_QUEUE_ID, ids.getValue("a0"))
        }
        compose.setContent { PodListenerRoot(container) }
        compose.onNodeWithTag("nav_queue").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("queue_item_${ids["a1"]}"), 5_000)
    }

    @After
    fun tearDown() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { container.playback.stop() }
        compose.waitForIdle()
        Thread.sleep(500)
        container.database.close()
    }

    private fun queueOrder(queueId: Long) = runBlocking {
        container.queueRepository.observeQueue(queueId).first().map { it.episode.guid }
    }

    /** Long-presses the row, then drags it by [by] in small steps and lets go. */
    private fun liftAndDrag(rowTag: String, by: Offset) {
        compose.onNodeWithTag(rowTag).performTouchInput { down(center) }
        // Let the long-press timer fire while the finger is held still, as it does on a device;
        // the copy then appears with the first move.
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithTag(rowTag).performTouchInput {
            advanceEventTime(1_000)
            repeat(10) {
                moveBy(by / 10f)
                advanceEventTime(30)
            }
        }
        compose.waitUntilAtLeastOneExists(hasTestTag("queue_lifted_episode"), 2_000)
        compose.onNodeWithTag(rowTag).performTouchInput { up() }
    }

    @Test
    fun longPressDragOntoQueueChipMovesEpisodeThere() {
        val rowTag = "queue_item_${ids["a1"]}"
        val row = compose.onNodeWithTag(rowTag).fetchSemanticsNode().boundsInRoot.center
        val chip = compose.onNodeWithTag("queue_tab_$commute").fetchSemanticsNode().boundsInRoot.center
        liftAndDrag(rowTag, chip - row)

        compose.waitUntil(5_000) { queueOrder(commute) == listOf("a1") && queueOrder(DEFAULT_QUEUE_ID) == listOf("a0") }
        compose.waitUntilDoesNotExist(hasTestTag("queue_lifted_episode"), 5_000)
    }

    @Test
    fun droppingAwayFromQueueChipsPutsEpisodeBack() {
        val rowTag = "queue_item_${ids["a1"]}"
        liftAndDrag(rowTag, Offset(40f, 260f))

        compose.waitUntilDoesNotExist(hasTestTag("queue_lifted_episode"), 5_000)
        compose.onNodeWithTag(rowTag).assertIsDisplayed()
        assertEquals(listOf("a1", "a0"), queueOrder(DEFAULT_QUEUE_ID))
        assertEquals(emptyList<String>(), queueOrder(commute))
    }

    @Test
    fun swipeFromGapBetweenRowsChangesQueueNotRow() {
        // Bottom strip of the first row = the gap above the second one.
        compose.onNodeWithTag("queue_item_${ids["a1"]}").performTouchInput {
            swipe(start = Offset(right - 40f, bottom - 6f), end = Offset(left + 20f, bottom - 6f), durationMillis = 250)
        }
        compose.waitUntil(5_000) {
            runCatching { compose.onNodeWithTag("queue_tab_$commute").assertIsSelected() }.isSuccess
        }
        compose.waitUntilAtLeastOneExists(hasText("Commute is empty"), 5_000)
        // The row's own swipe action did not run.
        assertEquals(listOf("a1", "a0"), queueOrder(DEFAULT_QUEUE_ID))
    }

    @Test
    fun swipeFromScreenEdgeDoesNotTriggerRowAction() {
        // From the very right edge (the back-gesture strip), across most of the row.
        compose.onNodeWithTag("queue_item_${ids["a1"]}").performTouchInput {
            swipe(start = Offset(right - 2f, centerY), end = Offset(left + 20f, centerY), durationMillis = 250)
        }
        compose.waitForIdle()
        compose.onAllNodesWithTag("swipe_action_label").assertCountEquals(0)
        assertEquals(listOf("a1", "a0"), queueOrder(DEFAULT_QUEUE_ID))
    }
}
