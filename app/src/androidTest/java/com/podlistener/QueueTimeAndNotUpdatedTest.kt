package com.podlistener

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.podlistener.data.SubscribeResult
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.ui.PodListenerRoot
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The queue says how much listening it holds; podcasts with "Keep updated" off carry a badge. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class QueueTimeAndNotUpdatedTest {

    @get:Rule val compose = createComposeRule()

    private val fetcher = FakeFeedFetcher()
    private lateinit var container: AppContainer
    private var feedId = 0L
    private lateinit var episodeIds: List<Long>

    @Before
    fun setUp() {
        container = installTestContainer(fetcher)
        // Every fake episode is 30 minutes long.
        fetcher.feeds[FakeFeedFetcher.URL] =
            FakeFeedFetcher.rss("Timed Cast", "e3" to "Third", "e2" to "Second", "e1" to "First")
        runBlocking {
            feedId = (container.feedRepository.subscribe(FakeFeedFetcher.URL) as SubscribeResult.Subscribed).feedId
            episodeIds = container.database.episodeDao().getForFeed(feedId).map { it.id }
        }
    }

    @After
    fun tearDown() = container.database.close()

    @Test
    fun queueShowsTheTimeLeftAndKeepsItCurrent() {
        runBlocking { episodeIds.forEach { container.queueRepository.addToQueue(DEFAULT_QUEUE_ID, it) } }
        compose.setContent { PodListenerRoot(container) }
        compose.onNodeWithTag("nav_queue").performClick()
        compose.waitUntilAtLeastOneExists(hasText("1 h 30 min left"), 5_000)
        compose.onNodeWithTag("queue_time_left").assertTextEquals("1 h 30 min left")

        runBlocking { container.feedRepository.savePosition(episodeIds[0], 10 * 60_000L, 30 * 60_000L) }
        compose.waitUntilAtLeastOneExists(hasText("1 h 20 min left"), 5_000)

        runBlocking { episodeIds.forEach { container.queueRepository.remove(DEFAULT_QUEUE_ID, it) } }
        compose.waitUntilDoesNotExist(hasTestTag("queue_time_left"), 5_000)
    }

    @Test
    fun podcastLeftOutOfRefreshesShowsABadge() {
        compose.setContent { PodListenerRoot(container) }
        compose.onNodeWithTag("nav_subscriptions").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("feed_tile_$feedId"), 5_000)
        // The tile is clickable, so its children are merged: look in the unmerged tree.
        fun badges() = compose.onAllNodes(hasTestTag("feed_not_updated_$feedId"), useUnmergedTree = true)
            .fetchSemanticsNodes().size
        compose.waitUntil(5_000) { badges() == 0 }

        runBlocking { container.feedRepository.setUpdatePrefs(feedId, keepUpdated = false, notifyNewEpisodes = true) }
        compose.waitUntil(5_000) { badges() == 1 }

        compose.onNodeWithText("Timed Cast").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("podcast_not_updated"), 5_000)
        compose.onNodeWithTag("podcast_not_updated_badge").assertExists()

        runBlocking { container.feedRepository.setUpdatePrefs(feedId, keepUpdated = true, notifyNewEpisodes = true) }
        compose.waitUntilDoesNotExist(hasTestTag("podcast_not_updated"), 5_000)
        compose.waitUntilDoesNotExist(hasTestTag("podcast_not_updated_badge"), 5_000)
    }
}
