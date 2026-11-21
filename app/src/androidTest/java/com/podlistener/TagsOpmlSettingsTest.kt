package com.podlistener

import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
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
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.podlistener.data.SubscribeResult
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.data.db.EpisodeState
import com.podlistener.data.opml.ImportState
import com.podlistener.data.opml.OpmlFeed
import com.podlistener.refresh.RefreshWorker
import com.podlistener.ui.PodListenerRoot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class TagsOpmlSettingsTest {

    @get:Rule val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val fetcher = FakeFeedFetcher()
    private lateinit var container: AppContainer
    private val feedIds = mutableMapOf<String, Long>()
    private val episodeIds = mutableMapOf<String, Long>()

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
        val id = (container.feedRepository.subscribe(url) as SubscribeResult.Subscribed).feedId
        feedIds[name] = id
        container.database.episodeDao().getForFeed(id).forEach { episodeIds[it.guid] = it.id }
    }

    private fun twoFeeds() {
        subscribe("alpha", FakeFeedFetcher.URL, FakeFeedFetcher.rss("Alpha Cast", "a1" to "Alpha one"))
        subscribe("beta", "https://test.example/b.xml", FakeFeedFetcher.rss("Beta Cast", "b1" to "Beta one"))
    }

    private fun tags(feed: String) = runBlocking { container.tagRepository.tagNames(feedIds.getValue(feed)) }

    private fun inRow(rowTag: String, matcher: SemanticsMatcher) = compose.onNode(matcher and hasAnyAncestor(hasTestTag(rowTag)))

    @Test
    fun tagFeedsAndFilterTheGrid() {
        twoFeeds()
        compose.setContent { PodListenerRoot(container) }
        compose.waitUntilAtLeastOneExists(hasText("Alpha Cast"), 5_000)
        compose.onNodeWithTag("tag_filter_row").assertDoesNotExist() // no tags yet

        compose.onNodeWithTag("feed_tile_${feedIds["alpha"]}").performTouchInput { longClick() } // select
        compose.onNodeWithContentDescription("Edit tags").performClick()
        compose.onNodeWithTag("new_tag_field").performTextInput("Tech")
        compose.onNodeWithText("Add").performClick()
        compose.onNodeWithTag("tag_choice_Tech").assertIsSelected()
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(5_000) { tags("alpha") == listOf("Tech") }

        compose.waitUntilAtLeastOneExists(hasTestTag("filter_Tech"), 5_000)
        compose.onNodeWithTag("filter_Tech").performClick()
        compose.waitUntilDoesNotExist(hasText("Beta Cast"), 5_000)
        compose.onNodeWithText("Alpha Cast").assertExists()

        compose.onNodeWithTag("filter_Untagged").performClick()
        compose.waitUntilDoesNotExist(hasText("Alpha Cast"), 5_000)
        compose.onNodeWithText("Beta Cast").assertExists()

        // Remove the tag from the podcast screen: the tag disappears and the grid goes back to All.
        compose.onNodeWithTag("filter_Tech").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Alpha Cast"), 5_000)
        compose.onNodeWithText("Alpha Cast").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("podcast_tags"), 5_000)
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Edit tags").performClick()
        compose.onNodeWithTag("tag_choice_Tech").performClick()
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(5_000) { tags("alpha").isEmpty() }
        compose.waitUntilDoesNotExist(hasTestTag("podcast_tags"), 5_000)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Beta Cast"), 5_000)
        compose.onNodeWithText("Alpha Cast").assertExists()
        compose.onNodeWithTag("tag_filter_row").assertDoesNotExist()
        assertTrue(runBlocking { container.tagRepository.observeTags().first().isEmpty() })
    }

    @Test
    fun opmlImportSubscribesAndTagsThenExports() {
        fetcher.feeds["https://test.example/one.xml"] = FakeFeedFetcher.rss("One Cast", "o1" to "One")
        val opml = """
            <?xml version="1.0"?>
            <opml version="2.0"><body>
              <outline text="Tech">
                <outline text="One Cast" type="rss" xmlUrl="https://test.example/one.xml" />
                <outline text="Broken" type="rss" xmlUrl="https://test.example/missing.xml" />
              </outline>
            </body></opml>
        """.trimIndent()

        val result = runBlocking {
            assertTrue(container.opmlRepository.startImport(opml.byteInputStream()))
            val choosing = container.opmlRepository.importState.value as ImportState.Choosing
            assertEquals(2, choosing.feeds.size)
            container.opmlRepository.importSelected(choosing.feeds)!!.join()
            container.opmlRepository.importState.value
        }
        assertEquals(ImportState.Finished(added = 1, alreadySubscribed = 0, failed = listOf("Broken")), result)
        val feedId = runBlocking { container.database.feedDao().findByUrl("https://test.example/one.xml")!!.id }
        assertEquals(listOf("Tech"), runBlocking { container.tagRepository.tagNames(feedId) })

        // Importing again: already subscribed, tags merged, nothing duplicated.
        val again = runBlocking {
            container.opmlRepository.import(listOf(OpmlFeed("https://test.example/one.xml", "One Cast", listOf("Daily"))))
        }
        assertEquals(1, again.alreadySubscribed)
        assertEquals(listOf("Daily", "Tech"), runBlocking { container.tagRepository.tagNames(feedId) })

        val out = ByteArrayOutputStream()
        val count = runBlocking { container.opmlRepository.export(out) }
        val xml = out.toString(Charsets.UTF_8.name())
        assertEquals(1, count)
        assertTrue(xml, xml.contains("xmlUrl=\"https://test.example/one.xml\""))
        assertTrue(xml, xml.contains("category=\"/Daily,/Tech\""))
    }

    @Test
    fun badOpmlReportsAnError() {
        assertFalse(runBlocking { container.opmlRepository.startImport("<html/>".byteInputStream()) })
        assertTrue(container.opmlRepository.importState.value is ImportState.Error)
    }

    @Test
    fun settingsScreenTogglesAndReschedulesRefresh() {
        compose.setContent { PodListenerRoot(container) }
        compose.onNodeWithTag("nav_settings").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("settings_category_playback"), 5_000)

        compose.onNodeWithTag("settings_category_playback").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("setting_delete_downloads"), 5_000)
        compose.onNodeWithTag("setting_remove_finished").assertDoesNotExist()

        compose.onNodeWithTag("setting_delete_downloads").performClick()
        assertFalse(container.settings.current.deleteDownloadAfterPlayed)
        compose.onNodeWithContentDescription("Back").performClick()

        compose.waitUntilAtLeastOneExists(hasTestTag("settings_category_downloads"), 5_000)
        compose.onNodeWithTag("settings_category_downloads").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("setting_mobile_data"), 5_000)
        compose.onNodeWithTag("setting_mobile_data").performClick()
        assertFalse(container.settings.current.downloadOnMobileData)

        compose.onNodeWithTag("setting_refresh_interval").performClick()
        compose.onNodeWithText("Off").performClick()
        assertEquals(0, container.settings.current.refreshIntervalHours)
        compose.waitUntil(5_000) { refreshWorkStates().all { it == WorkInfo.State.CANCELLED } }

        compose.onNodeWithTag("setting_refresh_interval").performClick()
        compose.onNodeWithText("Every 12 hours").performClick()
        assertEquals(12, container.settings.current.refreshIntervalHours)
        compose.waitUntil(5_000) { refreshWorkStates().contains(WorkInfo.State.ENQUEUED) }
        compose.onNodeWithText("Every 12 hours").assertExists()
    }

    private fun refreshWorkStates() = WorkManager.getInstance(context)
        .getWorkInfosForUniqueWork(RefreshWorker.WORK_NAME).get(5, TimeUnit.SECONDS).map { it.state }

    private fun shortEpisodes() {
        val dir = context.cacheDir
        val one = TestAudio.writeSilentWav(File(dir, "t1.wav"), seconds = 3)
        val two = TestAudio.writeSilentWav(File(dir, "t2.wav"), seconds = 3)
        subscribe(
            "short",
            FakeFeedFetcher.URL,
            FakeFeedFetcher.rssWithMedia(
                "Short Cast",
                Triple("s1", "Short one", Uri.fromFile(one).toString()),
                Triple("s2", "Short two", Uri.fromFile(two).toString()),
            ),
        )
        runBlocking {
            container.queueRepository.add(DEFAULT_QUEUE_ID, episodeIds.getValue("s1"))
            container.queueRepository.add(DEFAULT_QUEUE_ID, episodeIds.getValue("s2"))
        }
    }

    private fun queueOrder() = runBlocking {
        container.queueRepository.observeQueue(DEFAULT_QUEUE_ID).first().map { it.episode.guid }
    }

    private fun state(guid: String) = runBlocking { container.feedRepository.getEpisode(episodeIds.getValue(guid))!!.state }

    private fun playFirstFromQueue() {
        compose.setContent { PodListenerRoot(container) }
        compose.onNodeWithTag("nav_queue").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("queue_item_${episodeIds["s1"]}"), 5_000)
        inRow("queue_item_${episodeIds["s1"]}", hasContentDescription("Play")).performClick()
        compose.waitUntil(10_000) { container.playback.state.value?.isPlaying == true }
    }

    @Test
    fun finishedEpisodesAreRemovedFromQueueByDefault() {
        shortEpisodes()
        playFirstFromQueue()
        compose.waitUntil(15_000) { container.playback.state.value?.episodeId == episodeIds["s2"] }
        assertEquals(EpisodeState.PLAYED, state("s1"))
        compose.waitUntil(5_000) { queueOrder() == listOf("s2") }

        // Starting an episode directly from the podcast page auto-queues it and still removes it when finished.
        compose.onNodeWithTag("nav_subscriptions").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("feed_tile_${feedIds["short"]}"), 5_000)
        compose.onNodeWithTag("feed_tile_${feedIds["short"]}").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("episode_${episodeIds["s1"]}"), 5_000)
        inRow("episode_${episodeIds["s1"]}", hasContentDescription("Play")).performClick()
        compose.waitUntil(10_000) { container.playback.state.value?.episodeId == episodeIds["s1"] }
        compose.waitUntil(5_000) { "s1" in queueOrder() }
        compose.waitUntil(15_000) { state("s1") == EpisodeState.PLAYED }
        compose.waitUntil(5_000) { "s1" !in queueOrder() }
    }

    @Test
    fun sleepAtEndOfEpisodeStopsTheQueue() {
        shortEpisodes()
        playFirstFromQueue()
        compose.onNodeWithTag("mini_player").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("sleep_button"), 5_000)
        compose.onNodeWithTag("sleep_button").performClick()
        compose.onNodeWithText("End of episode").performClick()
        compose.waitUntil(5_000) { container.playback.state.value?.sleep?.endOfEpisode == true }

        compose.waitUntil(15_000) { state("s1") == EpisodeState.PLAYED }
        Thread.sleep(2_000) // give it every chance to (wrongly) move on
        assertEquals(episodeIds["s1"], container.playback.state.value?.episodeId)
        assertFalse(container.playback.state.value!!.isPlaying)
        assertEquals(listOf("s2"), queueOrder()) // finished one still removed
        assertFalse(container.playback.state.value!!.sleep.active) // one-shot
    }

    @Test
    fun pressAndDragReordersTagsAndPersistsOrder() {
        twoFeeds()
        runBlocking {
            container.tagRepository.setTags(feedIds.getValue("alpha"), listOf("Alpha", "Beta", "Gamma"))
        }
        compose.setContent { PodListenerRoot(container) }
        compose.waitUntilAtLeastOneExists(hasTestTag("filter_Gamma"), 5_000)

        // Default order is alphabetical before manual reorder.
        assertEquals(
            listOf("Alpha", "Beta", "Gamma"),
            runBlocking { container.tagRepository.observeTags().first().map { it.name } },
        )

        val gammaCenter = compose.onNodeWithTag("filter_Gamma").fetchSemanticsNode().boundsInRoot.center
        val alphaCenter = compose.onNodeWithTag("filter_Alpha").fetchSemanticsNode().boundsInRoot.center
        val dx = alphaCenter.x - gammaCenter.x
        compose.onNodeWithTag("filter_Gamma").performTouchInput {
            down(center)
            advanceEventTime(600)
            moveBy(Offset(dx / 2f, 0f))
            moveBy(Offset(dx / 2f, 0f))
            up()
        }
        compose.waitUntil(5_000) {
            runBlocking { container.tagRepository.observeTags().first().map { it.name } } ==
                listOf("Gamma", "Alpha", "Beta")
        }

        // Fixed "All" stays first and "Untagged" stays last around reordered tags.
        compose.waitForIdle()
        val allX = compose.onNodeWithTag("filter_All").fetchSemanticsNode().boundsInRoot.left
        val gammaX = compose.onNodeWithTag("filter_Gamma").fetchSemanticsNode().boundsInRoot.left
        val betaX = compose.onNodeWithTag("filter_Beta").fetchSemanticsNode().boundsInRoot.left
        val untaggedX = compose.onNodeWithTag("filter_Untagged").fetchSemanticsNode().boundsInRoot.left
        assertTrue(allX < gammaX && gammaX < betaX && betaX < untaggedX)

        // Tapping a reordered tag still filters the grid.
        compose.onNodeWithTag("filter_Gamma").performClick()
        compose.waitUntilDoesNotExist(hasText("Beta Cast"), 5_000)
        compose.onNodeWithText("Alpha Cast").assertExists()

        // Newly created tags append after the custom order.
        runBlocking {
            container.tagRepository.setTags(feedIds.getValue("beta"), listOf("Delta"))
        }
        compose.waitUntil(5_000) {
            runBlocking { container.tagRepository.observeTags().first().map { it.name } } ==
                listOf("Gamma", "Alpha", "Beta", "Delta")
        }
    }
}
