package com.podlistener

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.podlistener.data.SubscribeResult
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.data.db.EpisodeState
import com.podlistener.data.opml.ImportState
import com.podlistener.data.opml.OpmlFeed
import com.podlistener.settings.QueueLocation
import com.podlistener.settings.SwipeAction
import com.podlistener.settings.SwipeConfig
import com.podlistener.settings.SwipeScreen
import com.podlistener.ui.PodListenerRoot
import com.podlistener.ui.settings.OpmlImportDialog
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** v0.3: undo, configurable swipes, long-press menus, multi-select, tag settings, OPML selection, restore. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ListActionsAndSelectionTest {

    @get:Rule val compose = createComposeRule()

    private val fetcher = FakeFeedFetcher()
    private lateinit var container: AppContainer
    private val ids = mutableMapOf<String, Long>()
    private val feedIds = mutableMapOf<String, Long>()

    @Before
    fun setUp() {
        container = installTestContainer(fetcher)
    }

    @After
    fun tearDown() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { container.playback.stop() }
        compose.waitForIdle()
        Thread.sleep(500)
        container.database.close()
    }

    private fun subscribe(name: String, url: String, xml: String) = runBlocking {
        fetcher.feeds[url] = xml
        val feedId = (container.feedRepository.subscribe(url) as SubscribeResult.Subscribed).feedId
        feedIds[name] = feedId
        container.database.episodeDao().getForFeed(feedId).forEach { ids[it.guid] = it.id }
    }

    private fun twoFeeds() {
        subscribe("alpha", FakeFeedFetcher.URL, FakeFeedFetcher.rss("Alpha Cast", "a1" to "Alpha one", "a0" to "Alpha zero"))
        subscribe("beta", "https://test.example/b.xml", FakeFeedFetcher.rss("Beta Cast", "b1" to "Beta one"))
    }

    private fun state(guid: String) = runBlocking { container.feedRepository.getEpisode(ids.getValue(guid))!!.state }
    private fun feed(name: String) = runBlocking { container.feedRepository.getFeed(feedIds.getValue(name))!! }
    private fun queueOrder() = runBlocking {
        container.queueRepository.observeQueue(DEFAULT_QUEUE_ID).first().map { it.episode.guid }
    }

    private fun inRow(rowTag: String, matcher: SemanticsMatcher) = compose.onNode(matcher and hasAnyAncestor(hasTestTag(rowTag)))

    private fun launchOn(tab: String) {
        compose.setContent { PodListenerRoot(container) }
        compose.onNodeWithTag("nav_$tab").performClick()
    }

    @Test
    fun removingFromInboxCanBeUndone() {
        twoFeeds()
        launchOn("inbox")
        compose.waitUntilAtLeastOneExists(hasText("Alpha one"), 5_000)

        compose.onNodeWithTag("inbox_item_${ids["a1"]}").performTouchInput { swipeLeft() }
        compose.waitUntilDoesNotExist(hasText("Alpha one"), 5_000)
        assertEquals(EpisodeState.UNPLAYED, state("a1"))

        compose.waitUntilAtLeastOneExists(hasText("Undo"), 5_000)
        compose.onNodeWithText("Undo").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Alpha one"), 5_000)
        assertEquals(EpisodeState.NEW, state("a1"))
    }

    @Test
    fun removingFromQueueCanBeUndoneAtSamePosition() {
        twoFeeds()
        runBlocking {
            listOf("a1", "a0", "b1").forEach { container.queueRepository.add(DEFAULT_QUEUE_ID, ids.getValue(it)) }
        }
        launchOn("queue")
        compose.waitUntilAtLeastOneExists(hasTestTag("queue_item_${ids["a0"]}"), 5_000)

        compose.onNodeWithTag("queue_item_${ids["a0"]}").performTouchInput { swipeLeft() }
        compose.waitUntil(5_000) { queueOrder() == listOf("a1", "b1") }
        compose.waitUntilAtLeastOneExists(hasText("Undo"), 5_000)
        compose.onNodeWithText("Undo").performClick()
        compose.waitUntil(5_000) { queueOrder() == listOf("a1", "a0", "b1") }
    }

    @Test
    fun swipeActionsFollowSettings() {
        twoFeeds()
        container.settings.update {
            it.copy(swipes = it.swipes + (SwipeScreen.INBOX to SwipeConfig(right = SwipeAction.TOGGLE_PLAYED, left = SwipeAction.NONE)))
        }
        launchOn("inbox")
        compose.waitUntilAtLeastOneExists(hasText("Alpha one"), 5_000)

        compose.onNodeWithTag("inbox_item_${ids["b1"]}").performTouchInput { swipeLeft() } // does nothing now
        compose.waitForIdle()
        Thread.sleep(500)
        assertEquals(EpisodeState.NEW, state("b1"))

        compose.onNodeWithTag("inbox_item_${ids["a1"]}").performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { state("a1") == EpisodeState.PLAYED }
    }

    @Test
    fun swipeSettingIsChosenInSettings() {
        launchOn("subscriptions")
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.onNodeWithTag("setting_swipe_queue_right").performScrollTo().performClick()
        compose.onNodeWithTag("setting_swipe_queue_right_DOWNLOAD").performClick()
        compose.waitUntil(5_000) { container.settings.current.swipe(SwipeScreen.QUEUE).right == SwipeAction.DOWNLOAD }

        compose.onNodeWithTag("setting_near_end").performScrollTo().performClick()
        compose.onNodeWithTag("setting_near_end_120").performClick()
        compose.waitUntil(5_000) { container.settings.current.nearEndSeconds == 120 }
        compose.onNodeWithText("Last 2 minutes").assertIsDisplayed()
    }

    @Test
    fun longPressOpensEpisodeOptions() {
        twoFeeds()
        launchOn("inbox")
        compose.waitUntilAtLeastOneExists(hasText("Alpha one"), 5_000)
        compose.onNodeWithTag("inbox_item_${ids["a1"]}").performTouchInput { longClick() }
        compose.waitUntilAtLeastOneExists(hasTestTag("episode_menu"), 5_000)
        compose.onNodeWithTag("menu_add_to_queue_$DEFAULT_QUEUE_ID").performClick()
        compose.waitUntil(5_000) { queueOrder() == listOf("a1") }

        // And on a podcast's page.
        compose.onNodeWithTag("nav_subscriptions").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Beta Cast"), 5_000)
        compose.onNodeWithText("Beta Cast").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("episode_${ids["b1"]}"), 5_000)
        compose.onNodeWithTag("episode_${ids["b1"]}").performTouchInput { longClick() }
        compose.waitUntilAtLeastOneExists(hasTestTag("episode_menu"), 5_000)
        compose.onNodeWithText("Mark played").performClick()
        compose.waitUntil(5_000) { state("b1") == EpisodeState.PLAYED }
    }

    @Test
    fun multiSelectAppliesSettingsAndUnsubscribes() {
        twoFeeds()
        launchOn("subscriptions")
        compose.waitUntilAtLeastOneExists(hasTestTag("feed_tile_${feedIds["alpha"]}"), 5_000)

        compose.onNodeWithTag("feed_tile_${feedIds["alpha"]}").performTouchInput { longClick() }
        compose.onNodeWithTag("selection_count").assertTextEquals("1 selected")
        compose.onNodeWithTag("feed_tile_${feedIds["beta"]}").performClick() // tap adds while selecting
        compose.onNodeWithTag("selection_count").assertTextEquals("2 selected")

        compose.onNodeWithContentDescription("Podcast settings").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("bulk_settings_note"), 5_000)
        compose.onNodeWithTag("feed_speed_1.5").performClick()
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(5_000) { feed("alpha").playbackSpeed == 1.5f && feed("beta").playbackSpeed == 1.5f }
        compose.onNodeWithTag("selection_count").assertDoesNotExist()

        compose.onNodeWithTag("feed_tile_${feedIds["alpha"]}").performTouchInput { longClick() }
        compose.onNodeWithContentDescription("Select all").performClick()
        compose.onNodeWithTag("selection_count").assertTextEquals("2 selected")
        compose.onNodeWithContentDescription("Unsubscribe").performClick()
        compose.onNodeWithText("Remove these 2 podcasts", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Unsubscribe").performClick()
        compose.waitUntilAtLeastOneExists(hasText("No subscriptions yet"), 5_000)
    }

    @Test
    fun tagGroupSettingsApplyToTaggedPodcasts() {
        twoFeeds()
        runBlocking { container.tagRepository.setTags(feedIds.getValue("alpha"), listOf("News")) }
        launchOn("subscriptions")
        compose.waitUntilAtLeastOneExists(hasTestTag("filter_News"), 5_000)
        compose.onNodeWithTag("tag_settings").assertDoesNotExist() // only while filtering on a tag

        compose.onNodeWithTag("filter_News").performClick()
        compose.waitUntilDoesNotExist(hasText("Beta Cast"), 5_000)
        compose.onNodeWithTag("tag_settings").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("bulk_settings_note"), 5_000)
        compose.onNodeWithTag("bulk_settings_note").assertTextContains("1 podcast tagged News", substring = true)
        compose.onNodeWithTag("feed_auto_download").assertIsOff().performClick()
        compose.onNodeWithTag("feed_auto_download").assertIsOn()
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(5_000) { feed("alpha").autoDownload }
        assertEquals(false, feed("beta").autoDownload)
    }

    @Test
    fun multiSelectEditsTagsOfSeveral() {
        twoFeeds()
        runBlocking { container.tagRepository.setTags(feedIds.getValue("alpha"), listOf("Keep")) }
        launchOn("subscriptions")
        compose.waitUntilAtLeastOneExists(hasTestTag("feed_tile_${feedIds["alpha"]}"), 5_000)
        compose.onNodeWithTag("feed_tile_${feedIds["alpha"]}").performTouchInput { longClick() }
        compose.onNodeWithTag("feed_tile_${feedIds["beta"]}").performClick()
        compose.onNodeWithContentDescription("Edit tags").performClick()
        compose.onNodeWithText("Tags for 2 podcasts").assertIsDisplayed()
        compose.onNodeWithTag("tag_choice_Keep").performClick() // add "Keep" to both
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(5_000) {
            runBlocking {
                container.tagRepository.tagNames(feedIds.getValue("alpha")) == listOf("Keep") &&
                    container.tagRepository.tagNames(feedIds.getValue("beta")) == listOf("Keep")
            }
        }
    }

    @Test
    fun episodePageHasQueueAndDownloadButtons() {
        twoFeeds()
        launchOn("inbox")
        compose.waitUntilAtLeastOneExists(hasText("Alpha one"), 5_000)
        compose.onNodeWithText("Alpha one").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("episode_add_to_queue"), 5_000)
        compose.onNodeWithTag("episode_download").assertTextContains("Download")
        compose.onNodeWithTag("episode_add_to_queue").performClick()
        compose.onNodeWithTag("queue_choice_$DEFAULT_QUEUE_ID").performClick()
        compose.waitUntil(5_000) { queueOrder() == listOf("a1") }
    }

    @Test
    fun opmlDialogSelectsWhichPodcastsToImport() {
        val feeds = listOf(
            OpmlFeed("https://test.example/1.xml", "One"),
            OpmlFeed("https://test.example/2.xml", "Two"),
            OpmlFeed("https://test.example/3.xml", "Three"),
        )
        var imported: List<OpmlFeed>? = null
        compose.setContent {
            OpmlImportDialog(
                ImportState.Choosing(feeds, subscribedUrls = setOf("https://test.example/3.xml")),
                onImport = { imported = it },
                onDismiss = {},
            )
        }
        compose.onNodeWithText("Already subscribed").assertIsDisplayed()
        compose.onNodeWithTag("opml_import_confirm").assertTextEquals("Import 2")
        compose.onNodeWithTag("opml_select_none").performClick()
        compose.onNodeWithTag("opml_import_confirm").assertIsNotEnabled()
        compose.onNodeWithTag("opml_feed_https://test.example/2.xml").performClick()
        compose.onNodeWithTag("opml_import_confirm").assertIsEnabled().assertTextEquals("Import 1").performClick()
        assertEquals(listOf(feeds[1]), imported)

        compose.onNodeWithTag("opml_select_all").performClick()
        compose.onNodeWithTag("opml_import_confirm").performClick()
        assertEquals(feeds.take(2), imported)
    }

    @Test
    fun opmlImportOnlySubscribesToChosenFeeds() {
        fetcher.feeds["https://test.example/one.xml"] = FakeFeedFetcher.rss("One Cast", "o1" to "One")
        fetcher.feeds["https://test.example/two.xml"] = FakeFeedFetcher.rss("Two Cast", "t1" to "Two")
        val opml = """
            <?xml version="1.0"?>
            <opml version="2.0"><body>
              <outline text="One Cast" type="rss" xmlUrl="https://test.example/one.xml" />
              <outline text="Two Cast" type="rss" xmlUrl="https://test.example/two.xml" />
            </body></opml>
        """.trimIndent()
        runBlocking {
            assertTrue(container.opmlRepository.startImport(opml.byteInputStream()))
            val choosing = container.opmlRepository.importState.value as ImportState.Choosing
            container.opmlRepository.importSelected(choosing.feeds.filter { it.title == "Two Cast" })!!.join()
            assertEquals(listOf("https://test.example/two.xml"), container.database.feedDao().getAll().map { it.url })
        }
    }

    @Test
    fun reopeningShowsLastEpisodeInMiniPlayer() {
        twoFeeds()
        container.playbackPrefs.lastEpisodeId = ids.getValue("a1")
        compose.setContent { PodListenerRoot(container) }
        compose.waitUntilAtLeastOneExists(hasTestTag("mini_player"), 10_000)
        compose.waitUntilAtLeastOneExists(hasTestTag("mini_player") and hasText("Alpha one", substring = true), 10_000)
        assertEquals(false, container.playback.state.value?.isPlaying)
    }

    @Test
    fun finishedLastEpisodeIsNotRestored() {
        twoFeeds()
        runBlocking { container.feedRepository.setPlayed(ids.getValue("a1"), true) }
        container.playbackPrefs.lastEpisodeId = ids.getValue("a1")
        compose.setContent { PodListenerRoot(container) }
        compose.waitUntilAtLeastOneExists(hasTestTag("subscriptions_grid"), 5_000)
        Thread.sleep(1_500)
        compose.onNodeWithTag("mini_player").assertDoesNotExist()
    }

    @Test
    fun badgeCountsOnlyNewEpisodes() {
        twoFeeds() // Alpha has 2 unplayed, 1 of them new
        launchOn("subscriptions")
        compose.waitUntilAtLeastOneExists(hasTestTag("feed_tile_${feedIds["alpha"]}"), 5_000)
        val alphaTile = hasTestTag("feed_tile_${feedIds["alpha"]}")
        compose.onNode(alphaTile and hasContentDescription("1 new")).assertExists()
        runBlocking { container.queueRepository.removeFromInbox(ids.getValue("a1")) }
        compose.waitUntilDoesNotExist(alphaTile and hasContentDescription("1 new"), 5_000)
    }

    @Test
    fun queueLocationAutoDownloadAndSwipeQueueSettings() {
        twoFeeds()
        val commute = runBlocking { container.queueRepository.createQueue("Commute") }
        launchOn("subscriptions")
        compose.onNodeWithContentDescription("Settings").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("setting_add_to_queue_location"), 5_000)

        compose.onNodeWithText("After current playing").assertIsDisplayed()
        compose.onNodeWithTag("setting_add_to_queue_location").performClick()
        compose.onNodeWithTag("setting_add_to_queue_location_BOTTOM").performClick()
        compose.waitUntil(5_000) { container.settings.current.addToQueueLocation == QueueLocation.BOTTOM }
        compose.onNodeWithText("Bottom").assertIsDisplayed()

        compose.onNodeWithTag("setting_auto_download_on_queue").performClick()
        compose.waitUntil(5_000) { container.settings.current.autoDownloadOnAddToQueue }

        compose.onNodeWithTag("setting_swipe_inbox_right_queue").performScrollTo().performClick()
        compose.onNodeWithTag("setting_swipe_inbox_right_queue_$commute").performClick()
        compose.waitUntil(5_000) { container.settings.current.swipe(SwipeScreen.INBOX).rightQueueId == commute }

        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithTag("nav_inbox").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Alpha one"), 5_000)
        compose.onNodeWithTag("inbox_item_${ids["a1"]}").performTouchInput { swipeRight() }
        compose.waitUntil(5_000) {
            runBlocking { container.queueRepository.observeQueue(commute).first().map { it.episode.guid } } == listOf("a1")
        }
    }

    @Test
    fun episodeDetailPodcastClickNavigatesToPodcastPage() {
        twoFeeds()
        launchOn("inbox")
        compose.waitUntilAtLeastOneExists(hasText("Alpha one"), 5_000)
        compose.onNodeWithText("Alpha one").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("episode_podcast"), 5_000)
        compose.onNodeWithTag("episode_podcast").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("podcast_title"), 5_000)
        compose.onNodeWithTag("podcast_title").assertTextEquals("Alpha Cast")
    }
}
