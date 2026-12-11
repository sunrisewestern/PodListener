package com.podlistener

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.podlistener.data.SubscribeResult
import com.podlistener.ui.PodListenerRoot
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class SubscriptionsFlowTest {

    @get:Rule val compose = createComposeRule()

    private val fetcher = FakeFeedFetcher()
    private lateinit var container: AppContainer

    @Before
    fun setUp() {
        container = installTestContainer(fetcher)
    }

    @After
    fun tearDown() = container.database.close()

    private fun launch() = compose.setContent { PodListenerRoot(container) }

    private fun subscribeDirectly(url: String): Long = runBlocking {
        val result = container.feedRepository.subscribe(url)
        assertTrue("subscribe failed: $result", result is SubscribeResult.Subscribed)
        (result as SubscribeResult.Subscribed).feedId
    }

    @Test
    fun emptyStateShowsHint() {
        launch()
        compose.waitUntilAtLeastOneExists(hasText("No subscriptions yet"), 5_000)
    }

    @Test
    fun subscribeByUrlOpensPodcastAndShowsInGrid() {
        fetcher.feeds[FakeFeedFetcher.URL] =
            FakeFeedFetcher.rss("Kotlin Weekly", "e2" to "Coroutines deep dive", "e1" to "Hello Compose")
        launch()

        compose.onNodeWithContentDescription("Add podcast").performClick()
        compose.onNodeWithTag("feed_url_field").performTextInput(FakeFeedFetcher.URL)
        compose.onNodeWithText("Subscribe").performClick()

        // Lands on the podcast detail screen.
        compose.waitUntilAtLeastOneExists(hasTestTag("podcast_title"), 5_000)
        compose.onNodeWithTag("podcast_title").assertIsDisplayed()
        compose.onNodeWithText("Test Author").assertIsDisplayed()
        compose.onNodeWithText("2 episodes").assertIsDisplayed()
        compose.onNodeWithText("Coroutines deep dive").assertIsDisplayed()
        compose.onNodeWithText("Hello Compose").assertIsDisplayed()
        // Only the newest episode goes to the inbox on first subscribe.
        compose.onNodeWithText("NEW", substring = true).assertIsDisplayed()

        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("subscriptions_grid"), 5_000)
        compose.onNodeWithText("Kotlin Weekly").assertIsDisplayed()
        // The badge counts new (inbox) episodes only: just the newest one after subscribing.
        compose.onNodeWithContentDescription("1 new").assertIsDisplayed()
    }

    @Test
    fun failedSubscribeShowsErrorInDialog() {
        launch()
        compose.onNodeWithContentDescription("Add podcast").performClick()
        compose.onNodeWithTag("feed_url_field").performTextInput("https://test.example/missing.xml")
        compose.onNodeWithText("Subscribe").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("add_feed_error"), 5_000)
        compose.onNodeWithText("HTTP 404", substring = true).assertIsDisplayed()
    }

    @Test
    fun markPlayedTogglesAndUpdatesCount() {
        fetcher.feeds[FakeFeedFetcher.URL] = FakeFeedFetcher.rss("Toggle Cast", "a" to "Only episode")
        val feedId = subscribeDirectly(FakeFeedFetcher.URL)
        val episodeId = runBlocking { container.database.episodeDao().getForFeed(feedId).single().id }
        runBlocking { container.feedRepository.savePosition(episodeId, 95_000, 600_000) }
        launch()

        compose.waitUntilAtLeastOneExists(hasText("Toggle Cast"), 5_000)
        compose.onNodeWithText("Toggle Cast").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Only episode"), 5_000)
        compose.onNodeWithContentDescription("Episode options").performClick()
        compose.onNodeWithText("Mark played").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Played"), 5_000)
        // Played, but the playback position stays where it was.
        compose.waitUntil(5_000) {
            runBlocking { container.feedRepository.getEpisode(episodeId) }!!
                .let { it.state == com.podlistener.data.db.EpisodeState.PLAYED && it.position == 95_000L }
        }

        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Toggle Cast"), 5_000)
        compose.waitUntilDoesNotExist(hasContentDescription("1 new"), 5_000)
    }

    @Test
    fun refreshAddsNewEpisodesAsNew() {
        fetcher.feeds[FakeFeedFetcher.URL] = FakeFeedFetcher.rss("Growing Cast", "a" to "First")
        subscribeDirectly(FakeFeedFetcher.URL)
        fetcher.feeds[FakeFeedFetcher.URL] =
            FakeFeedFetcher.rss("Growing Cast", "c" to "Third", "b" to "Second", "a" to "First")
        launch()

        compose.waitUntilAtLeastOneExists(hasText("Growing Cast"), 5_000)
        compose.onNodeWithText("Growing Cast").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("podcast_title"), 5_000)
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Refresh").performClick()

        compose.waitUntilAtLeastOneExists(hasText("2 new episodes"), 5_000)
        compose.onNodeWithText("Third").assertIsDisplayed()
        compose.onNodeWithText("3 episodes").assertIsDisplayed()
        // The first keeps its inbox mark from subscribing; the two fresh ones join it.
        assertTrue(compose.onAllNodesWithText("NEW").fetchSemanticsNodes().size == 3)
    }

    @Test
    fun longPressUnsubscribesFromGrid() {
        fetcher.feeds[FakeFeedFetcher.URL] = FakeFeedFetcher.rss("Doomed Cast", "a" to "Ep")
        val id = subscribeDirectly(FakeFeedFetcher.URL)
        launch()

        compose.waitUntilAtLeastOneExists(hasTestTag("feed_tile_$id"), 5_000)
        compose.onNodeWithTag("feed_tile_$id").performTouchInput { longClick() } // starts selecting
        compose.onNodeWithTag("selection_count").assertTextEquals("1 selected")
        compose.onNodeWithContentDescription("Unsubscribe").performClick()
        compose.onNodeWithText("Unsubscribe?").assertIsDisplayed()
        compose.onNodeWithText("Unsubscribe").performClick()
        compose.waitUntilAtLeastOneExists(hasText("No subscriptions yet"), 5_000)
    }

    @Test
    fun unsubscribeFromDetailReturnsToEmptyGrid() {
        fetcher.feeds[FakeFeedFetcher.URL] = FakeFeedFetcher.rss("Leaving Cast", "a" to "Ep")
        subscribeDirectly(FakeFeedFetcher.URL)
        launch()

        compose.waitUntilAtLeastOneExists(hasText("Leaving Cast"), 5_000)
        compose.onNodeWithText("Leaving Cast").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("podcast_title"), 5_000)
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Unsubscribe").performClick()
        compose.onNodeWithText("Unsubscribe?").assertIsDisplayed()
        compose.onNodeWithText("Unsubscribe").performClick()
        compose.waitUntilAtLeastOneExists(hasText("No subscriptions yet"), 5_000)
    }
}
