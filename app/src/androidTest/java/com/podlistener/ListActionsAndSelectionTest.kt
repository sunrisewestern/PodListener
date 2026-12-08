package com.podlistener

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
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
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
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
import com.podlistener.notifications.Notifications
import com.podlistener.settings.AutoSleepMode
import com.podlistener.settings.PlayerControlButton
import com.podlistener.settings.QueueLocation
import com.podlistener.settings.SwipeAction
import com.podlistener.settings.SwipeConfig
import com.podlistener.settings.SwipeScreen
import com.podlistener.ui.PodListenerRoot
import com.podlistener.ui.settings.OpmlImportDialog
import com.podlistener.widget.PodListenerExpandedWidget
import com.podlistener.widget.PodListenerSquareWidget
import com.podlistener.widget.PodListenerWidget
import com.podlistener.widget.WidgetConfig
import com.podlistener.widget.WidgetConfigureActivity
import com.podlistener.widget.WidgetConfigureScreen
import com.podlistener.widget.WidgetPrefs
import com.podlistener.widget.WidgetShape
import com.podlistener.widget.WidgetSnapshot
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
    private fun position(guid: String) = runBlocking { container.feedRepository.getEpisode(ids.getValue(guid))!!.position }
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

        compose.onNodeWithTag("inbox_item_${ids["a1"]}").performTouchInput { swipeLeft(startX = width * 0.85f) }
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

        compose.onNodeWithTag("queue_item_${ids["a0"]}").performTouchInput { swipeLeft(startX = width * 0.85f) }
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

        compose.onNodeWithTag("inbox_item_${ids["b1"]}").performTouchInput { swipeLeft(startX = width * 0.85f) } // does nothing now
        compose.waitForIdle()
        Thread.sleep(500)
        assertEquals(EpisodeState.NEW, state("b1"))

        compose.onNodeWithTag("inbox_item_${ids["a1"]}").performTouchInput { swipeRight(startX = width * 0.15f) }
        compose.waitUntil(5_000) { state("a1") == EpisodeState.PLAYED }
    }

    @Test
    fun swipeSettingIsChosenInSettings() {
        launchOn("subscriptions")
        compose.onNodeWithTag("nav_settings").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("settings_category_interface"), 5_000)
        compose.onNodeWithTag("settings_category_interface").performClick()
        compose.onNodeWithTag("setting_swipe_queue_right").performScrollTo().performClick()
        compose.onNodeWithTag("setting_swipe_queue_right_DOWNLOAD").performClick()
        compose.waitUntil(5_000) { container.settings.current.swipe(SwipeScreen.QUEUE).right == SwipeAction.DOWNLOAD }

        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("settings_category_playback"), 5_000)
        compose.onNodeWithTag("settings_category_playback").performClick()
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

    private fun isShown(text: String): Boolean {
        val nodes = compose.onAllNodesWithText(text)
        return (0 until nodes.fetchSemanticsNodes().size).any { runCatching { nodes[it].assertIsDisplayed() }.isSuccess }
    }

    @Test
    fun tagGroupSettingsApplyToTaggedPodcasts() {
        twoFeeds()
        runBlocking { container.tagRepository.setTags(feedIds.getValue("alpha"), listOf("News")) }
        launchOn("subscriptions")
        compose.waitUntilAtLeastOneExists(hasTestTag("filter_News"), 5_000)
        compose.onNodeWithTag("tag_settings").assertDoesNotExist() // only while filtering on a tag

        compose.onNodeWithTag("filter_News").performClick()
        // The pager keeps the neighbouring "All" page composed off-screen, so check only what's visible.
        compose.waitUntil(5_000) { !isShown("Beta Cast") && isShown("Alpha Cast") }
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
        compose.onNodeWithTag("nav_settings").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("settings_category_playback"), 5_000)
        compose.onNodeWithTag("settings_category_playback").performClick()
        // One row per queue; changing Commute's leaves Up next alone.
        compose.waitUntilAtLeastOneExists(hasTestTag("setting_add_to_queue_location_$commute"), 5_000)
        compose.onNodeWithTag("setting_add_to_queue_location_${DEFAULT_QUEUE_ID}").assertIsDisplayed()
        compose.onNodeWithText("When queue is not playing").assertDoesNotExist()
        compose.onNodeWithTag("setting_add_to_queue_location_$commute").performClick()
        compose.onNodeWithTag("setting_add_to_queue_location_${commute}_BOTTOM").performClick()
        compose.waitUntil(5_000) {
            runBlocking { container.queueRepository.addLocation(commute) } == QueueLocation.BOTTOM
        }
        assertEquals(QueueLocation.AFTER_CURRENT, runBlocking { container.queueRepository.addLocation(DEFAULT_QUEUE_ID) })

        compose.onNodeWithTag("setting_auto_download_on_queue").performClick()
        compose.waitUntil(5_000) { container.settings.current.autoDownloadOnAddToQueue }

        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("settings_category_interface"), 5_000)
        compose.onNodeWithTag("settings_category_interface").performClick()
        compose.onNodeWithTag("setting_swipe_inbox_right_queue").performScrollTo().performClick()
        compose.onNodeWithTag("setting_swipe_inbox_right_queue_$commute").performClick()
        compose.waitUntil(5_000) { container.settings.current.swipe(SwipeScreen.INBOX).rightQueueId == commute }

        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("nav_inbox"), 5_000)
        compose.onNodeWithTag("nav_inbox").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Alpha one"), 5_000)
        compose.onNodeWithTag("inbox_item_${ids["a1"]}").performTouchInput { swipeRight(startX = width * 0.15f) }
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

    @Test
    fun globalTagGroupMultiSelectAndPerPodcastHierarchy() {
        twoFeeds()
        runBlocking {
            container.tagRepository.setTags(feedIds.getValue("alpha"), listOf("News"))
            container.tagRepository.setTags(feedIds.getValue("beta"), listOf("News"))
        }
        launchOn("subscriptions")
        compose.waitUntilAtLeastOneExists(hasTestTag("filter_News"), 5_000)

        // Changing global speed does not touch tag-group or per-podcast speed.
        compose.onNodeWithTag("nav_settings").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("settings_category_playback"), 5_000)
        compose.onNodeWithTag("settings_category_playback").performClick()
        compose.onNodeWithTag("setting_playback_speed").performScrollTo().performClick()
        compose.onNodeWithTag("setting_playback_speed_1.5").performClick()
        compose.waitUntil(5_000) { container.playbackPrefs.speed == 1.5f }
        assertEquals(null, feed("alpha").playbackSpeed)
        assertEquals(null, feed("beta").playbackSpeed)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("nav_subscriptions"), 5_000)
        compose.onNodeWithTag("nav_subscriptions").performClick()

        // Multi-select sets alpha to 1.75x while beta stays default (null).
        compose.onNodeWithTag("feed_tile_${feedIds["alpha"]}").performTouchInput { longClick() }
        compose.onNodeWithContentDescription("Podcast settings").performClick()
        compose.onNodeWithTag("feed_speed_1.75").performClick()
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(5_000) { feed("alpha").playbackSpeed == 1.75f }
        assertEquals(null, feed("beta").playbackSpeed)

        // Changing global speed again does not alter alpha's per-podcast speed.
        compose.onNodeWithTag("nav_settings").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("settings_category_playback"), 5_000)
        compose.onNodeWithTag("settings_category_playback").performClick()
        compose.onNodeWithTag("setting_playback_speed").performScrollTo().performClick()
        compose.onNodeWithTag("setting_playback_speed_1.25").performClick()
        compose.waitUntil(5_000) { container.playbackPrefs.speed == 1.25f }
        assertEquals(1.75f, feed("alpha").playbackSpeed)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("nav_subscriptions"), 5_000)
        compose.onNodeWithTag("nav_subscriptions").performClick()

        // Tag group setting changed afterwards covers both alpha and beta (including setting back to Default).
        compose.onNodeWithTag("filter_News").performClick()
        compose.onNodeWithTag("tag_settings").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("bulk_settings_note"), 5_000)
        compose.onNodeWithTag("feed_speed_2.0").performClick()
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(5_000) { feed("alpha").playbackSpeed == 2.0f && feed("beta").playbackSpeed == 2.0f }

        // Multi-select alpha back to 1.5x, then tag group back to Default covers both.
        compose.onNodeWithTag("feed_tile_${feedIds["alpha"]}").performTouchInput { longClick() }
        compose.onNodeWithContentDescription("Podcast settings").performClick()
        compose.onNodeWithTag("feed_speed_1.5").performClick()
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(5_000) { feed("alpha").playbackSpeed == 1.5f }

        compose.onNodeWithTag("tag_settings").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("bulk_settings_note"), 5_000)
        compose.onNodeWithTag("feed_speed_default").performClick()
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(5_000) { feed("alpha").playbackSpeed == null && feed("beta").playbackSpeed == null }
    }

    @Test
    fun playerSkipSpeedSleepAndMiniPlayerSettings() {
        launchOn("subscriptions")
        compose.onNodeWithTag("nav_settings").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("settings_category_playback"), 5_000)
        compose.onNodeWithTag("settings_category_playback").performClick()

        compose.onNodeWithTag("setting_rewind_seconds").performScrollTo().performClick()
        compose.onNodeWithTag("setting_rewind_seconds_5").performClick()
        compose.waitUntil(5_000) { container.settings.current.rewindSeconds == 5 }

        compose.onNodeWithTag("setting_fast_forward_seconds").performScrollTo().performClick()
        compose.onNodeWithTag("setting_fast_forward_seconds_15").performClick()
        compose.waitUntil(5_000) { container.settings.current.fastForwardSeconds == 15 }

        compose.onNodeWithTag("setting_playback_speed_selection").performScrollTo().performClick()
        compose.onNodeWithTag("speed_option_2.5").performClick()
        compose.onNodeWithTag("custom_speed_field").performTextInput("1.35")
        compose.onNodeWithTag("custom_speed_field").assertTextContains("1.3")
        compose.onNodeWithTag("add_custom_speed").performClick()
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(5_000) {
            1.3f in container.settings.current.availableSpeeds &&
                2.5f in container.settings.current.availableSpeeds
        }

        compose.onNodeWithTag("setting_auto_sleep_mode").performScrollTo().performClick()
        compose.onNodeWithTag("setting_auto_sleep_mode_TIME_PERIOD").performClick()
        compose.waitUntil(5_000) { container.settings.current.autoSleepMode == AutoSleepMode.TIME_PERIOD }
        compose.onNodeWithTag("setting_auto_sleep_start").performScrollTo().performClick()
        compose.onNodeWithTag("auto_sleep_hour_field").performTextReplacement("21")
        compose.onNodeWithTag("auto_sleep_minute_field").performTextReplacement("45")
        compose.onNodeWithTag("auto_sleep_time_save").performClick()
        compose.waitUntil(5_000) {
            container.settings.current.autoSleepStartHour == 21 && container.settings.current.autoSleepStartMinute == 45
        }

        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("settings_category_interface"), 5_000)
        compose.onNodeWithTag("settings_category_interface").performClick()
        compose.onNodeWithTag("setting_notification_control_SLEEP_TIMER").performScrollTo().performClick()
        compose.onNodeWithTag("setting_notification_control_SPEED").performScrollTo().performClick()
        compose.onNodeWithTag("setting_notification_control_SKIP_EPISODE").performScrollTo().performClick()
        compose.waitUntil(5_000) {
            container.settings.current.notificationControlButtons == PlayerControlButton.entries.toSet()
        }

        // Widget settings no longer live in the app's main Settings screen.
        compose.onNodeWithTag("setting_widget_opacity").assertDoesNotExist()
        compose.onNodeWithTag("setting_widget_cover_bg").assertDoesNotExist()
        compose.onNodeWithTag("setting_widget_btn_0").assertDoesNotExist()
    }

    @Test
    fun widgetConfigureScreenEditsAndSaves() {
        var saved: WidgetConfig? = null
        compose.setContent {
            WidgetConfigureScreen(
                initial = WidgetConfig(),
                shape = WidgetShape.EXPANDED_4X2,
                onSave = { saved = it },
                onCancel = {},
            )
        }
        compose.onNodeWithTag("widget_cfg_btn_SPEED").performClick()
        compose.onNodeWithTag("widget_cfg_btn_SKIP_EPISODE").performClick()
        compose.onNodeWithTag("widget_cfg_opacity").performClick()
        compose.onNodeWithTag("widget_cfg_opacity_60").performClick()
        compose.onNodeWithTag("widget_cfg_cover_bg").performClick()
        compose.onNodeWithTag("widget_cfg_effect").performScrollTo().performClick()
        compose.onNodeWithTag("widget_cfg_effect_FROSTED").performClick()
        compose.onNodeWithTag("widget_cfg_save").performClick()

        compose.waitUntil(5_000) { saved != null }
        assertEquals(
            setOf(
                PlayerControlButton.SLEEP_TIMER,
                PlayerControlButton.METRONOME,
                PlayerControlButton.SPEED,
                PlayerControlButton.REWIND,
                PlayerControlButton.FAST_FORWARD,
            ),
            saved!!.buttons,
        )
        assertEquals(60, saved!!.opacityPercent)
        assertEquals(true, saved!!.useCoverBackground)
        assertEquals(com.podlistener.widget.WidgetBackgroundEffect.FROSTED, saved!!.backgroundEffect)
    }

    @Test
    fun widgetConfigureBarEnforcesMaxTwoButtons() {
        var saved: WidgetConfig? = null
        compose.setContent {
            WidgetConfigureScreen(
                initial = WidgetConfig(buttons = WidgetPrefs.DEFAULT_BAR_4X1_BUTTONS),
                shape = WidgetShape.BAR_4X1,
                onSave = { saved = it },
                onCancel = {},
            )
        }
        compose.onNodeWithTag("widget_cfg_btn_SLEEP_TIMER").assertIsNotEnabled()
        compose.onNodeWithTag("widget_cfg_btn_REWIND").performClick()
        compose.onNodeWithTag("widget_cfg_btn_SKIP_EPISODE").assertIsEnabled().performClick()
        compose.onNodeWithTag("widget_cfg_save").performClick()

        compose.waitUntil(5_000) { saved != null }
        assertEquals(setOf(PlayerControlButton.FAST_FORWARD, PlayerControlButton.SKIP_EPISODE), saved!!.buttons)
    }

    @Test
    fun appShortcutsAndWidgetProvidersRegistered() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val parser = context.resources.getXml(R.xml.shortcuts)
        val targets = mutableListOf<Pair<String?, String?>>()
        var event = parser.eventType
        val androidNs = "http://schemas.android.com/apk/res/android"
        while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (event == org.xmlpull.v1.XmlPullParser.START_TAG && parser.name == "intent") {
                targets += parser.getAttributeValue(androidNs, "action") to parser.getAttributeValue(androidNs, "targetClass")
            }
            event = parser.next()
        }
        // Resume / Stop acts without opening the app; Open queue opens it.
        assertEquals(
            listOf(
                MainActivity.ACTION_TOGGLE_PLAYBACK to com.podlistener.shortcuts.ShortcutActionActivity::class.java.name,
                MainActivity.ACTION_OPEN_QUEUE to MainActivity::class.java.name,
            ),
            targets,
        )

        val providers = android.appwidget.AppWidgetManager.getInstance(context).installedProviders
        val barProvider = providers.firstOrNull { it.provider.className == PodListenerWidget::class.java.name }
        val expandedProvider = providers.firstOrNull { it.provider.className == PodListenerExpandedWidget::class.java.name }
        val squareProvider = providers.firstOrNull { it.provider.className == PodListenerSquareWidget::class.java.name }
        assertTrue("Bar widget registered", barProvider != null)
        assertTrue("Expanded 4x2 widget registered", expandedProvider != null)
        assertTrue("Square widget registered", squareProvider != null)
        assertEquals(WidgetConfigureActivity::class.java.name, barProvider!!.configure?.className)
        assertEquals(WidgetConfigureActivity::class.java.name, expandedProvider!!.configure?.className)
        assertEquals(WidgetConfigureActivity::class.java.name, squareProvider!!.configure?.className)

        val density = context.resources.displayMetrics.density
        assertTrue(
            "Bar widget disallows 2x1 width (${barProvider.minResizeWidth / density}dp)",
            barProvider.minResizeWidth / density >= 220f,
        )
        assertTrue(
            "Expanded widget disallows 2x1 width (${expandedProvider.minResizeWidth / density}dp)",
            expandedProvider.minResizeWidth / density >= 220f,
        )
        assertTrue(
            "Expanded widget disallows 1-row height (${expandedProvider.minResizeHeight / density}dp)",
            expandedProvider.minResizeHeight / density >= 100f,
        )
        assertTrue(
            "Square widget disallows 2x1 height (${squareProvider.minResizeHeight / density}dp)",
            squareProvider.minResizeHeight / density >= 100f,
        )
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            assertTrue("Bar previewLayout set", barProvider.previewLayout != 0)
            assertTrue("Expanded previewLayout set", expandedProvider.previewLayout != 0)
            assertTrue("Square previewLayout set", squareProvider.previewLayout != 0)
        }

        // Verify all three responsive widget shapes inflate and bind cleanly with RemoteViews.
        val bitmap = android.graphics.Bitmap.createBitmap(64, 64, android.graphics.Bitmap.Config.ARGB_8888)
        val partialSnapshot = WidgetSnapshot(
            title = "Test Episode",
            podcast = "Test Podcast",
            positionMs = 65_000L,
            durationMs = 300_000L,
            isPlaying = true,
            speed = 1.5f,
            sleepActive = true,
            sleepMinutes = 20,
            rewindSeconds = 10,
            fastForwardSeconds = 30,
            buttons = setOf(
                PlayerControlButton.SLEEP_TIMER,
                PlayerControlButton.REWIND,
                PlayerControlButton.FAST_FORWARD,
            ),
            opacityPercent = 60,
            useCoverBackground = true,
            coverBitmap = bitmap,
        )
        // Every background effect binds, over the cover and on the plain background.
        val palette = com.podlistener.widget.WidgetPalette(dark = 0xFF223344.toInt(), light = 0xFFAABBCC.toInt())
        com.podlistener.widget.WidgetBackgroundEffect.entries.forEach { effect ->
            WidgetShape.entries.forEach { shape ->
                listOf(true, false).forEach { cover ->
                    val effectViews = PodListenerWidget.buildRemoteViews(
                        context,
                        shape,
                        partialSnapshot.copy(useCoverBackground = cover, backgroundEffect = effect, palette = palette),
                    ).apply(context, android.widget.FrameLayout(context))
                    val scrim = effectViews.findViewById<android.widget.ImageView>(R.id.widget_bg_scrim)
                    assertTrue("$effect/$shape/cover=$cover has a background", scrim.drawable != null)
                }
            }
        }

        WidgetShape.entries.forEach { shape ->
            val views = PodListenerWidget.buildRemoteViews(context, shape, partialSnapshot)
            val parent = android.widget.FrameLayout(context)
            val inflated = views.apply(context, parent)
            val titleView = inflated.findViewById<android.widget.TextView>(R.id.widget_title)
            val posView = inflated.findViewById<android.widget.TextView>(R.id.widget_position)
            assertEquals("Test Episode", titleView.text.toString())
            assertEquals("1:05 / 5:00", posView.text.toString())
            assertEquals(android.view.View.VISIBLE, inflated.findViewById<android.view.View>(R.id.widget_bg_cover).visibility)
            assertEquals(android.view.View.GONE, inflated.findViewById<android.view.View>(R.id.widget_cover_thumb).visibility)

            val thumbViews = PodListenerWidget.buildRemoteViews(
                context,
                shape,
                partialSnapshot.copy(useCoverBackground = false),
            ).apply(context, android.widget.FrameLayout(context))
            assertEquals(android.view.View.GONE, thumbViews.findViewById<android.view.View>(R.id.widget_bg_cover).visibility)
            assertEquals(android.view.View.VISIBLE, thumbViews.findViewById<android.view.View>(R.id.widget_cover_thumb).visibility)

            if (shape == WidgetShape.EXPANDED_4X2) {
                assertEquals("Test Podcast", inflated.findViewById<android.widget.TextView>(R.id.widget_podcast).text.toString())
                assertEquals("-3:55 left", inflated.findViewById<android.widget.TextView>(R.id.widget_meta_badge).text.toString())
                assertEquals(android.view.View.VISIBLE, inflated.findViewById<android.view.View>(R.id.widget_slot_sleep).visibility)
                assertEquals(android.view.View.GONE, inflated.findViewById<android.view.View>(R.id.widget_slot_speed).visibility)
                assertEquals(android.view.View.VISIBLE, inflated.findViewById<android.view.View>(R.id.widget_slot_rewind).visibility)
                assertEquals(android.view.View.VISIBLE, inflated.findViewById<android.view.View>(R.id.widget_slot_fast_forward).visibility)
                assertEquals(android.view.View.GONE, inflated.findViewById<android.view.View>(R.id.widget_slot_skip).visibility)
            } else {
                assertEquals(android.view.View.VISIBLE, inflated.findViewById<android.view.View>(R.id.widget_btn_sleep).visibility)
                assertEquals(android.view.View.GONE, inflated.findViewById<android.view.View>(R.id.widget_btn_speed).visibility)
                assertEquals(android.view.View.VISIBLE, inflated.findViewById<android.view.View>(R.id.widget_btn_rewind).visibility)
                assertEquals(android.view.View.VISIBLE, inflated.findViewById<android.view.View>(R.id.widget_btn_fast_forward).visibility)
                assertEquals(android.view.View.GONE, inflated.findViewById<android.view.View>(R.id.widget_btn_skip).visibility)
            }
        }

        // Verify left-to-right button order in 4x1 and 4x2: sleep -> metronome -> speed -> rewind -> play_pause -> fast_forward -> skip.
        val allSnapshot = partialSnapshot.copy(buttons = PlayerControlButton.entries.toSet())
        val barInflated = PodListenerWidget.buildRemoteViews(context, WidgetShape.BAR_4X1, allSnapshot)
            .apply(context, android.widget.FrameLayout(context))
        val barRow = barInflated.findViewById<android.widget.LinearLayout>(R.id.widget_controls_row)
        val barButtonIds = (0 until barRow.childCount).map { barRow.getChildAt(it).id }.filter { it != R.id.widget_info }
        assertEquals(
            listOf(
                R.id.widget_btn_sleep,
                R.id.widget_btn_metronome,
                R.id.widget_btn_speed,
                R.id.widget_btn_rewind,
                R.id.widget_play_pause,
                R.id.widget_btn_fast_forward,
                R.id.widget_btn_skip,
            ),
            barButtonIds,
        )

        val expandedInflated = PodListenerWidget.buildRemoteViews(context, WidgetShape.EXPANDED_4X2, allSnapshot)
            .apply(context, android.widget.FrameLayout(context))
        val expandedRow = expandedInflated.findViewById<android.widget.LinearLayout>(R.id.widget_controls_row)
        val expandedSlotIds = (0 until expandedRow.childCount).map { expandedRow.getChildAt(it).id }
        assertEquals(
            listOf(
                R.id.widget_slot_sleep,
                R.id.widget_slot_metronome,
                R.id.widget_slot_speed,
                R.id.widget_slot_rewind,
                R.id.widget_play_pause,
                R.id.widget_slot_fast_forward,
                R.id.widget_slot_skip,
            ),
            expandedSlotIds,
        )

        // Verify queue destination navigation (used by Open queue shortcut).
        compose.setContent { PodListenerRoot(container, destination = Notifications.DESTINATION_QUEUE) }
        compose.waitUntilAtLeastOneExists(hasTestTag("queue_empty"), 5_000)
    }

    @Test
    fun swipeActionRevealsTargetQueueName() {
        twoFeeds()
        val commute = runBlocking { container.queueRepository.createQueue("Commute") }
        container.settings.update {
            it.copy(
                swipes = it.swipes + (
                    SwipeScreen.INBOX to SwipeConfig(
                        right = SwipeAction.ADD_TO_QUEUE,
                        left = SwipeAction.REMOVE,
                        rightQueueId = commute,
                    )
                ),
            )
        }
        launchOn("inbox")
        compose.waitUntilAtLeastOneExists(hasText("Alpha one"), 5_000)

        compose.onNodeWithTag("inbox_item_${ids["a1"]}").performTouchInput {
            // Not from the very edge: that's the back gesture, which rows ignore.
            down(Offset(width * 0.15f, centerY))
            moveBy(Offset(width * 0.45f, 0f))
        }
        compose.waitUntilAtLeastOneExists(hasText("Add to Commute"), 5_000)
        compose.onNodeWithText("Add to Commute").assertIsDisplayed()

        compose.onNodeWithTag("inbox_item_${ids["a1"]}").performTouchInput {
            moveBy(Offset(width * 0.45f, 0f))
            up()
        }
        compose.waitUntil(5_000) {
            runBlocking { container.queueRepository.observeQueue(commute).first().map { it.episode.guid } } == listOf("a1")
        }
        compose.waitUntilAtLeastOneExists(hasText("Added to Commute"), 5_000)
    }

    @Test
    fun markingPlayedOffersUndoAcrossInboxQueuePodcastAndEpisode() {
        twoFeeds()
        launchOn("inbox")
        compose.waitUntilAtLeastOneExists(hasText("Alpha one"), 5_000)

        // Inbox: mark played -> Undo restores it to the Inbox as NEW.
        inRow("inbox_item_${ids["a1"]}", hasContentDescription("Episode options")).performClick()
        compose.onNodeWithText("Mark played").performClick()
        compose.waitUntilDoesNotExist(hasText("Alpha one"), 5_000)
        assertEquals(EpisodeState.PLAYED, state("a1"))
        compose.waitUntilAtLeastOneExists(hasText("Marked as played"), 5_000)
        compose.onNodeWithText("Undo").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Alpha one"), 5_000)
        assertEquals(EpisodeState.NEW, state("a1"))

        // Queue: mark played via swipe -> Undo restores state, saved position, and original queue index.
        runBlocking {
            listOf("a1", "a0", "b1").forEach { container.queueRepository.add(DEFAULT_QUEUE_ID, ids.getValue(it)) }
            container.feedRepository.savePosition(ids.getValue("a0"), 12_000L, 60_000L)
        }
        compose.onNodeWithTag("nav_queue").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("queue_item_${ids["a0"]}"), 5_000)
        compose.onNodeWithTag("queue_item_${ids["a0"]}").performTouchInput { swipeRight(startX = width * 0.15f) }
        compose.waitUntil(5_000) { queueOrder() == listOf("a1", "b1") && state("a0") == EpisodeState.PLAYED }
        assertEquals(0L, position("a0"))
        compose.waitUntilAtLeastOneExists(hasText("Undo"), 5_000)
        compose.onNodeWithText("Undo").performClick()
        compose.waitUntil(5_000) { queueOrder() == listOf("a1", "a0", "b1") && state("a0") == EpisodeState.UNPLAYED }
        assertEquals(12_000L, position("a0"))

        // Podcast page: mark played -> Undo restores state and saved position.
        compose.onNodeWithTag("nav_subscriptions").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Alpha Cast"), 5_000)
        compose.onNodeWithText("Alpha Cast").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("episode_${ids["a0"]}"), 5_000)
        inRow("episode_${ids["a0"]}", hasContentDescription("Episode options")).performClick()
        compose.onNodeWithText("Mark played").performClick()
        compose.waitUntil(5_000) { state("a0") == EpisodeState.PLAYED }
        assertEquals(0L, position("a0"))
        compose.waitUntilAtLeastOneExists(hasText("Undo"), 5_000)
        compose.onNodeWithText("Undo").performClick()
        compose.waitUntil(5_000) { state("a0") == EpisodeState.UNPLAYED && position("a0") == 12_000L }

        // Episode detail page: mark played -> Undo restores state and saved position.
        compose.onNodeWithTag("episode_${ids["a0"]}").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("episode_title"), 5_000)
        compose.onNodeWithContentDescription("Episode options").performClick()
        compose.onNodeWithText("Mark played").performClick()
        compose.waitUntil(5_000) { state("a0") == EpisodeState.PLAYED }
        compose.waitUntilAtLeastOneExists(hasText("Undo"), 5_000)
        compose.onNodeWithText("Undo").performClick()
        compose.waitUntil(5_000) { state("a0") == EpisodeState.UNPLAYED && position("a0") == 12_000L }
    }

    @Test
    fun settingsBottomTabAndMultiLayerNavigation() {
        launchOn("subscriptions")
        compose.onNodeWithTag("nav_inbox").assertIsDisplayed()
        compose.onNodeWithTag("nav_queue").assertIsDisplayed()
        compose.onNodeWithTag("nav_subscriptions").assertIsDisplayed()
        compose.onNodeWithTag("nav_settings").assertIsDisplayed()
        compose.onNodeWithContentDescription("Settings").assertDoesNotExist()

        compose.onNodeWithTag("nav_settings").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("settings_category_playback"), 5_000)
        compose.onNodeWithTag("nav_settings").assertIsDisplayed()
        compose.onNodeWithTag("settings_category_interface").assertIsDisplayed()
        compose.onNodeWithTag("settings_category_downloads").assertIsDisplayed()
        compose.onNodeWithTag("settings_category_backup").assertIsDisplayed()

        compose.onNodeWithTag("settings_category_playback").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("setting_delete_downloads"), 5_000)
        compose.onNodeWithTag("setting_remove_finished").assertDoesNotExist()
        compose.onNodeWithTag("nav_settings").assertIsDisplayed()
        compose.onNodeWithText("Playback").assertIsDisplayed()
        compose.onNodeWithTag("nav_settings").performClick()

        compose.waitUntilAtLeastOneExists(hasTestTag("settings_category_playback"), 5_000)
        compose.onNodeWithTag("nav_settings").assertIsDisplayed()
        compose.onNodeWithTag("settings_category_interface").assertIsDisplayed()
        compose.onNodeWithTag("settings_category_downloads").assertIsDisplayed()
        compose.onNodeWithTag("settings_category_backup").assertIsDisplayed()
    }
}
