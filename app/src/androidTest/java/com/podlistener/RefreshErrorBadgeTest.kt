package com.podlistener

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.podlistener.data.SubscribeResult
import com.podlistener.ui.PodListenerRoot
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** A podcast whose last refresh failed shows an exclamation badge on its artwork and the reason. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class RefreshErrorBadgeTest {

    @get:Rule val compose = createComposeRule()

    private val fetcher = FakeFeedFetcher()
    private lateinit var container: AppContainer

    @Before
    fun setUp() {
        container = installTestContainer(fetcher)
    }

    @After
    fun tearDown() = container.database.close()

    private fun subscribe(): Long = runBlocking {
        fetcher.feeds[FakeFeedFetcher.URL] = FakeFeedFetcher.rss("Flaky Cast", "e1" to "Pilot")
        val result = container.feedRepository.subscribe(FakeFeedFetcher.URL)
        assertTrue("subscribe failed: $result", result is SubscribeResult.Subscribed)
        (result as SubscribeResult.Subscribed).feedId
    }

    @Test
    fun failedRefreshShowsBadgeAndReasonUntilNextSuccess() {
        val feedId = subscribe()
        fetcher.feeds.remove(FakeFeedFetcher.URL) // fake answers HTTP 404
        val summary = runBlocking { container.feedRepository.refreshAll() }
        assertEquals(listOf("Flaky Cast"), summary.failedFeeds)
        assertEquals(
            "The server answered HTTP 404",
            runBlocking { container.feedRepository.getFeed(feedId) }!!.lastRefreshError,
        )

        compose.setContent { PodListenerRoot(container) }
        // The tile is clickable, so its children are merged: look in the unmerged tree.
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("feed_refresh_error_$feedId"), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }

        compose.onNodeWithText("Flaky Cast").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("podcast_refresh_error_badge"), 5_000)
        compose.onNodeWithTag("podcast_refresh_error").assertTextContains("HTTP 404", substring = true)

        // The next successful refresh clears it.
        fetcher.feeds[FakeFeedFetcher.URL] = FakeFeedFetcher.rss("Flaky Cast", "e1" to "Pilot")
        runBlocking { container.feedRepository.refresh(feedId) }
        assertNull(runBlocking { container.feedRepository.getFeed(feedId) }!!.lastRefreshError)
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasContentDescription("Last refresh failed")).fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithTag("podcast_title").assertTextContains("Flaky Cast")
        assertTrue(compose.onAllNodes(hasText("Last refresh failed", substring = true)).fetchSemanticsNodes().isEmpty())
    }
}
