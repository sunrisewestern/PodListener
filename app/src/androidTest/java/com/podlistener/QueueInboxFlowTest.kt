package com.podlistener

import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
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
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.podlistener.data.SubscribeResult
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.data.db.EpisodeState
import com.podlistener.ui.PodListenerRoot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class QueueInboxFlowTest {

    @get:Rule val compose = createComposeRule()

    private val fetcher = FakeFeedFetcher()
    private lateinit var container: AppContainer
    private val ids = mutableMapOf<String, Long>()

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

    /** Subscribes; only each feed's newest episode lands in the inbox. Records guid → id. */
    private fun subscribe(url: String, xml: String) = runBlocking {
        fetcher.feeds[url] = xml
        val feedId = (container.feedRepository.subscribe(url) as SubscribeResult.Subscribed).feedId
        container.database.episodeDao().getForFeed(feedId).forEach { ids[it.guid] = it.id }
    }

    private fun twoFeeds() {
        subscribe(FakeFeedFetcher.URL, FakeFeedFetcher.rss("Alpha Cast", "a1" to "Alpha one", "a0" to "Alpha zero"))
        subscribe("https://test.example/b.xml", FakeFeedFetcher.rss("Beta Cast", "b1" to "Beta one"))
    }

    private fun queueOrder(queueId: Long = DEFAULT_QUEUE_ID) = runBlocking {
        container.queueRepository.observeQueue(queueId).first().map { it.episode.guid }
    }

    private fun state(guid: String) = runBlocking { container.feedRepository.getEpisode(ids.getValue(guid))!!.state }

    private fun inRow(rowTag: String, matcher: SemanticsMatcher) = compose.onNode(matcher and hasAnyAncestor(hasTestTag(rowTag)))

    private fun openOptions(rowTag: String) = inRow(rowTag, hasContentDescription("Episode options")).performClick()

    private fun launchOn(tab: String) {
        compose.setContent { PodListenerRoot(container) }
        compose.onNodeWithTag("nav_$tab").performClick()
    }

    @Test
    fun inboxListsNewEpisodesSwipeRemovesAndClearAll() {
        twoFeeds()
        launchOn("inbox")
        compose.waitUntilAtLeastOneExists(hasText("Alpha one"), 5_000)
        compose.onNodeWithText("Beta one").assertExists()
        compose.onNodeWithText("Alpha zero").assertDoesNotExist() // older episodes skip the inbox

        compose.onNodeWithTag("inbox_item_${ids["a1"]}").performTouchInput { swipeLeft(startX = width * 0.85f) }
        compose.waitUntilDoesNotExist(hasText("Alpha one"), 5_000)
        assertEquals(EpisodeState.UNPLAYED, state("a1"))

        compose.onNodeWithText("Clear all").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Inbox is empty"), 5_000)
        assertEquals(EpisodeState.UNPLAYED, state("b1"))
    }

    @Test
    fun addToQueueAndPlayNextFromInboxThenReorder() {
        twoFeeds()
        launchOn("inbox")
        compose.waitUntilAtLeastOneExists(hasText("Alpha one"), 5_000)

        openOptions("inbox_item_${ids["a1"]}")
        compose.onNodeWithTag("menu_add_to_queue_$DEFAULT_QUEUE_ID").performClick()
        compose.waitUntil(5_000) { queueOrder() == listOf("a1") }
        compose.waitUntilDoesNotExist(hasText("Alpha one"), 5_000) // queuing leaves the inbox

        openOptions("inbox_item_${ids["b1"]}")
        compose.onNodeWithTag("menu_select_queue").performClick()
        compose.onNodeWithTag("queue_choice_$DEFAULT_QUEUE_ID").performClick()
        compose.waitUntil(5_000) { queueOrder() == listOf("b1", "a1") }

        compose.onNodeWithTag("nav_queue").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("queue_item_${ids["a1"]}"), 5_000)
        compose.onNodeWithText("Up next · 2").assertExists()
        openOptions("queue_item_${ids["a1"]}")
        compose.onNodeWithText("Move to top").performClick()
        compose.waitUntil(5_000) { queueOrder() == listOf("a1", "b1") }

        compose.onNodeWithTag("queue_item_${ids["b1"]}").performTouchInput { swipeLeft(startX = width * 0.85f) }
        compose.waitUntil(5_000) { queueOrder() == listOf("a1") }
    }

    @Test
    fun createRenameAndDeleteQueues() {
        twoFeeds()
        launchOn("queue")
        compose.waitUntilAtLeastOneExists(hasTestTag("queue_empty"), 5_000)

        compose.onNodeWithTag("all_queue_options").performClick()
        compose.onNodeWithTag("menu_add_queue").performClick()
        compose.onNodeWithTag("queue_name_field").performTextInput("Commute")
        compose.onNodeWithText("Create").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Commute · 0"), 5_000)
        val commute = runBlocking { container.queueRepository.observeQueues().first().single { it.name == "Commute" }.id }
        compose.onNodeWithTag("queue_tab_$commute").assertIsSelected()
        assertEquals(commute, container.playbackPrefs.activeQueueId) // the shown queue is the active one

        // Add from a podcast's episode menu.
        compose.onNodeWithTag("nav_subscriptions").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Alpha Cast"), 5_000)
        compose.onNodeWithText("Alpha Cast").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("episode_${ids["a0"]}"), 5_000)
        openOptions("episode_${ids["a0"]}")
        compose.onNodeWithTag("menu_add_to_queue_$commute").performClick()
        compose.waitUntil(5_000) { queueOrder(commute) == listOf("a0") }
        compose.onNodeWithContentDescription("Back").performClick()

        compose.onNodeWithTag("nav_queue").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Commute · 1"), 5_000)
        compose.onNodeWithText("Alpha zero").assertExists()

        compose.onNodeWithTag("queue_tab_$commute").performTouchInput { longClick() }
        compose.waitUntilAtLeastOneExists(hasText("Rename queue"), 5_000)
        compose.onNodeWithText("Rename queue").performClick()
        compose.onNodeWithTag("queue_name_field").performTextReplacement("Drive")
        compose.onNodeWithText("Rename").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Drive · 1"), 5_000)

        compose.onNodeWithTag("queue_tab_$commute").performTouchInput { longClick() }
        compose.waitUntilAtLeastOneExists(hasText("Delete queue"), 5_000)
        compose.onNodeWithText("Delete queue").performClick()
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntilDoesNotExist(hasText("Drive · 1"), 5_000)
        compose.onNodeWithTag("queue_tab_$DEFAULT_QUEUE_ID").assertIsSelected()
        assertEquals(DEFAULT_QUEUE_ID, container.playbackPrefs.activeQueueId)
    }

    @Test
    fun addToQueueMovesAlreadyQueuedEpisodeAndReordersQueues() {
        twoFeeds()
        val commute = runBlocking {
            val q = container.queueRepository.createQueue("Commute")
            container.queueRepository.add(DEFAULT_QUEUE_ID, ids.getValue("a1"))
            container.queueRepository.add(DEFAULT_QUEUE_ID, ids.getValue("b1"))
            q
        }
        val focus = runBlocking { container.queueRepository.createQueue("Focus") }
        launchOn("queue")
        compose.waitUntilAtLeastOneExists(hasTestTag("queue_item_${ids["a1"]}"), 5_000)

        // Merged menu only shows "Add to queue", not "Move to queue".
        openOptions("queue_item_${ids["a1"]}")
        compose.onNodeWithText("Move to queue").assertDoesNotExist()
        compose.onNodeWithTag("menu_move_select_queue").assertDoesNotExist()
        compose.onNodeWithTag("menu_add_to_queue_$commute").performClick()
        compose.waitUntil(5_000) { queueOrder(commute) == listOf("a1") && queueOrder(DEFAULT_QUEUE_ID) == listOf("b1") }

        // Using Select queue… on an already-queued episode moves it out of the current queue into Focus.
        openOptions("queue_item_${ids["b1"]}")
        compose.onNodeWithTag("menu_select_queue").performClick()
        compose.onNodeWithTag("queue_choice_$focus").performClick()
        compose.waitUntil(5_000) { queueOrder(focus) == listOf("b1") && queueOrder(DEFAULT_QUEUE_ID).isEmpty() }

        // Long-press and drag Focus chip to the first position; this order drives the top-2 queues in Add to queue.
        compose.waitUntilAtLeastOneExists(hasTestTag("queue_tab_$focus"), 5_000)
        val focusCenter = compose.onNodeWithTag("queue_tab_$focus").fetchSemanticsNode().boundsInRoot.center
        val defaultCenter = compose.onNodeWithTag("queue_tab_$DEFAULT_QUEUE_ID").fetchSemanticsNode().boundsInRoot.center
        val dx = defaultCenter.x - focusCenter.x
        compose.onNodeWithTag("queue_tab_$focus").performTouchInput {
            down(center)
            advanceEventTime(600)
            moveBy(Offset(dx / 2f, 0f))
            moveBy(Offset(dx / 2f, 0f))
            up()
        }
        compose.waitUntil(5_000) {
            runBlocking { container.queueRepository.observeQueues().first().first().id == focus }
        }

        // Now Focus and Up next are the first two queues shown in Add to queue, while Commute is 3rd.
        compose.onNodeWithTag("queue_tab_$commute").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("queue_item_${ids["a1"]}"), 5_000)
        openOptions("queue_item_${ids["a1"]}")
        compose.onNodeWithTag("menu_add_to_queue_$focus").assertExists()
        compose.onNodeWithTag("menu_add_to_queue_$DEFAULT_QUEUE_ID").assertExists()
        compose.onNodeWithTag("menu_add_to_queue_$commute").assertDoesNotExist()
    }

    @Test
    fun playbackContinuesThroughTheQueue() {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val first = TestAudio.writeSilentWav(File(dir, "q1.wav"), seconds = 3)
        val second = TestAudio.writeSilentWav(File(dir, "q2.wav"), seconds = 3)
        subscribe(
            FakeFeedFetcher.URL,
            FakeFeedFetcher.rssWithMedia(
                "Short Cast",
                Triple("s1", "Short one", Uri.fromFile(first).toString()),
                Triple("s2", "Short two", Uri.fromFile(second).toString()),
            ),
        )
        runBlocking {
            container.queueRepository.add(DEFAULT_QUEUE_ID, ids.getValue("s1"))
            container.queueRepository.add(DEFAULT_QUEUE_ID, ids.getValue("s2"))
        }
        launchOn("queue")
        compose.waitUntilAtLeastOneExists(hasTestTag("queue_item_${ids["s1"]}"), 5_000)
        inRow("queue_item_${ids["s1"]}", hasContentDescription("Play")).performClick()

        // s1 ends → marked played, removed, s2 starts on its own.
        compose.waitUntil(15_000) { container.playback.state.value?.episodeId == ids["s2"] }
        assertEquals(EpisodeState.PLAYED, state("s1"))
        assertEquals(listOf("s2"), queueOrder())

        // s2 ends → queue empty, nothing more to play.
        compose.waitUntil(15_000) { state("s2") == EpisodeState.PLAYED }
        compose.waitUntil(5_000) { queueOrder().isEmpty() }
        compose.waitUntilAtLeastOneExists(hasTestTag("queue_empty"), 5_000)
        assertEquals(ids["s2"], container.playback.state.value?.episodeId)
    }

    @Test
    fun inboxCrossButtonRemovesFromInboxWithUndo() {
        twoFeeds()
        launchOn("inbox")
        compose.waitUntilAtLeastOneExists(hasText("Alpha one"), 5_000)

        compose.onNodeWithTag("remove_inbox_${ids["a1"]}").performClick()
        compose.waitUntilDoesNotExist(hasText("Alpha one"), 5_000)
        assertEquals(EpisodeState.UNPLAYED, state("a1"))

        compose.waitUntilAtLeastOneExists(hasText("Undo"), 5_000)
        compose.onNodeWithText("Undo").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Alpha one"), 5_000)
        assertEquals(EpisodeState.NEW, state("a1"))
    }

    @Test
    fun episodeOptionsShowsTwoQueuesAndScrollableSelectQueue() {
        twoFeeds()
        val extraIds = runBlocking {
            (1..8).map { i -> container.queueRepository.createQueue("Queue $i") }
        }
        launchOn("inbox")
        compose.waitUntilAtLeastOneExists(hasText("Alpha one"), 5_000)

        openOptions("inbox_item_${ids["a1"]}")
        compose.onNodeWithTag("menu_add_to_queue_$DEFAULT_QUEUE_ID").assertExists()
        compose.onNodeWithTag("menu_add_to_queue_${extraIds.first()}").assertExists()
        compose.onNodeWithTag("menu_add_to_queue_${extraIds[1]}").assertDoesNotExist()
        compose.onNodeWithTag("menu_select_queue").assertExists()
        compose.onNodeWithText("Download").assertExists()
        compose.onNodeWithText("Mark played").assertExists()

        compose.onNodeWithTag("menu_select_queue").performClick()
        val lastQueueId = extraIds.last()
        compose.onNodeWithTag("queue_choice_$lastQueueId").performScrollTo().performClick()
        compose.waitUntil(5_000) { queueOrder(lastQueueId) == listOf("a1") }
    }

    @Test
    fun swipeAddToQueueTargetsDefaultUpNextRegardlessOfActiveQueue() {
        twoFeeds()
        val commute = runBlocking { container.queueRepository.createQueue("Commute") }
        container.playbackPrefs.activeQueueId = commute
        launchOn("inbox")
        compose.waitUntilAtLeastOneExists(hasText("Alpha one"), 5_000)

        compose.onNodeWithTag("inbox_item_${ids["a1"]}").performTouchInput { swipeRight(startX = width * 0.15f) }
        compose.waitUntil(5_000) { queueOrder(DEFAULT_QUEUE_ID) == listOf("a1") }
        assertEquals(emptyList<String>(), queueOrder(commute))
    }

    @Test
    fun playingUnqueuedEpisodeAddsToTopOfDefaultUpNext() {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val wav1 = TestAudio.writeSilentWav(File(dir, "u1.wav"), seconds = 15)
        val wav2 = TestAudio.writeSilentWav(File(dir, "u2.wav"), seconds = 15)
        subscribe(
            FakeFeedFetcher.URL,
            FakeFeedFetcher.rssWithMedia(
                "Unqueued Cast",
                Triple("u1", "Unqueued one", Uri.fromFile(wav1).toString()),
                Triple("u2", "Unqueued two", Uri.fromFile(wav2).toString()),
            ),
        )
        val commute = runBlocking {
            val c = container.queueRepository.createQueue("Commute")
            container.queueRepository.add(DEFAULT_QUEUE_ID, ids.getValue("u2"))
            c
        }
        container.playbackPrefs.activeQueueId = commute
        launchOn("inbox")
        compose.waitUntilAtLeastOneExists(hasText("Unqueued one"), 5_000)

        inRow("inbox_item_${ids["u1"]}", hasContentDescription("Play")).performClick()
        compose.waitUntil(10_000) { container.playback.state.value?.isPlaying == true }
        compose.waitUntil(5_000) { queueOrder(DEFAULT_QUEUE_ID) == listOf("u1", "u2") }
    }

    @Test
    fun markingPlayedInQueueRemovesFromQueue() {
        twoFeeds()
        runBlocking {
            container.queueRepository.add(DEFAULT_QUEUE_ID, ids.getValue("a1"))
            container.queueRepository.add(DEFAULT_QUEUE_ID, ids.getValue("b1"))
        }
        launchOn("queue")
        compose.waitUntilAtLeastOneExists(hasTestTag("queue_item_${ids["a1"]}"), 5_000)

        openOptions("queue_item_${ids["a1"]}")
        compose.onNodeWithText("Mark played").performClick()
        compose.waitUntil(5_000) { state("a1") == EpisodeState.PLAYED && queueOrder() == listOf("b1") }

        compose.onNodeWithTag("queue_item_${ids["b1"]}").performTouchInput { swipeRight(startX = width * 0.15f) }
        compose.waitUntil(5_000) { state("b1") == EpisodeState.PLAYED && queueOrder().isEmpty() }
    }

    @Test
    fun playbackContinuesToNextQueueWhenCurrentQueueFinishes() {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val wav1 = TestAudio.writeSilentWav(File(dir, "nq1.wav"), seconds = 3)
        val wav2 = TestAudio.writeSilentWav(File(dir, "nq2.wav"), seconds = 15)
        val wav3 = TestAudio.writeSilentWav(File(dir, "nq3.wav"), seconds = 15)
        subscribe(
            FakeFeedFetcher.URL,
            FakeFeedFetcher.rssWithMedia(
                "Cross Queue Cast",
                Triple("s1", "First queue ep", Uri.fromFile(wav1).toString()),
                Triple("s2", "Second queue ep one", Uri.fromFile(wav2).toString()),
                Triple("s3", "Second queue ep two", Uri.fromFile(wav3).toString()),
            ),
        )
        val (emptyQueue, nextQueue) = runBlocking {
            val e = container.queueRepository.createQueue("Empty")
            val n = container.queueRepository.createQueue("Next Queue")
            container.queueRepository.add(DEFAULT_QUEUE_ID, ids.getValue("s1"))
            container.queueRepository.add(n, ids.getValue("s2"))
            container.queueRepository.add(n, ids.getValue("s3"))
            e to n
        }
        launchOn("queue")
        compose.waitUntilAtLeastOneExists(hasTestTag("queue_item_${ids["s1"]}"), 5_000)
        inRow("queue_item_${ids["s1"]}", hasContentDescription("Play")).performClick()

        // s1 ends naturally (3s) -> empty queue skipped -> s2 starts from nextQueue and tab selects it.
        compose.waitUntil(15_000) { container.playback.state.value?.episodeId == ids["s2"] }
        assertEquals(EpisodeState.PLAYED, state("s1"))
        compose.waitUntil(5_000) {
            queueOrder(DEFAULT_QUEUE_ID).isEmpty() &&
                queueOrder(emptyQueue).isEmpty() &&
                container.playbackPrefs.activeQueueId == nextQueue
        }
        compose.onNodeWithTag("queue_tab_$nextQueue").assertIsSelected()

        // Skipping s2 advances within nextQueue to s3.
        compose.waitUntilAtLeastOneExists(hasTestTag("mini_skip_episode"), 5_000)
        compose.onNodeWithTag("mini_skip_episode").performClick()
        compose.waitUntil(10_000) { container.playback.state.value?.episodeId == ids["s3"] }
        assertEquals(listOf("s3"), queueOrder(nextQueue))

        // Skipping s3 ends the last queue cleanly.
        compose.onNodeWithTag("mini_skip_episode").performClick()
        compose.waitUntil(10_000) { state("s3") == EpisodeState.PLAYED }
        compose.waitUntil(5_000) { queueOrder(nextQueue).isEmpty() }
        compose.waitUntil(5_000) { container.playback.state.value?.isPlaying == false }
    }

    @Test
    fun playingQueuedEpisodeMovesItToTopAndUnqueuedAddsToFirstQueue() {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val wav1 = TestAudio.writeSilentWav(File(dir, "pq1.wav"), seconds = 15)
        val wav2 = TestAudio.writeSilentWav(File(dir, "pq2.wav"), seconds = 15)
        val wav3 = TestAudio.writeSilentWav(File(dir, "pq3.wav"), seconds = 15)
        subscribe(
            FakeFeedFetcher.URL,
            FakeFeedFetcher.rssWithMedia(
                "Order Cast",
                Triple("p1", "First ep", Uri.fromFile(wav1).toString()),
                Triple("p2", "Second ep", Uri.fromFile(wav2).toString()),
                Triple("p3", "Third ep", Uri.fromFile(wav3).toString()),
            ),
        )
        val commute = runBlocking {
            val c = container.queueRepository.createQueue("Commute")
            container.queueRepository.reorderQueues(listOf(c, DEFAULT_QUEUE_ID))
            container.queueRepository.add(DEFAULT_QUEUE_ID, ids.getValue("p2"))
            container.queueRepository.add(DEFAULT_QUEUE_ID, ids.getValue("p3"))
            c
        }
        launchOn("queue")
        compose.onNodeWithTag("queue_tab_$DEFAULT_QUEUE_ID").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("queue_item_${ids["p3"]}"), 5_000)

        // Pressing Play on p3 (2nd in Up next) moves it to the top of Up next.
        inRow("queue_item_${ids["p3"]}", hasContentDescription("Play")).performClick()
        compose.waitUntil(10_000) { container.playback.state.value?.episodeId == ids["p3"] }
        compose.waitUntil(5_000) { queueOrder(DEFAULT_QUEUE_ID) == listOf("p3", "p2") }

        // Pressing Play on unqueued p1 (from Inbox) adds it to the top of Commute (the first queue).
        compose.onNodeWithTag("nav_inbox").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("inbox_item_${ids["p1"]}"), 5_000)
        inRow("inbox_item_${ids["p1"]}", hasContentDescription("Play")).performClick()
        compose.waitUntil(10_000) { container.playback.state.value?.episodeId == ids["p1"] }
        compose.waitUntil(5_000) { queueOrder(commute) == listOf("p1") }
        assertEquals(listOf("p3", "p2"), queueOrder(DEFAULT_QUEUE_ID))
    }

    @Test
    fun pullToRefreshWorksFromTopOfInboxAndQueue() {
        twoFeeds()
        launchOn("inbox")
        compose.waitUntilAtLeastOneExists(hasText("Alpha one"), 5_000)

        // Add a fresh episode to Alpha Cast, pull down in Inbox -> new episode appears.
        fetcher.feeds[FakeFeedFetcher.URL] =
            FakeFeedFetcher.rss("Alpha Cast", "a2" to "Alpha fresh", "a1" to "Alpha one", "a0" to "Alpha zero")
        compose.onNodeWithTag("inbox_refresh").performTouchInput { swipeDown() }
        compose.waitUntilAtLeastOneExists(hasText("Alpha fresh"), 5_000)

        // Add a fresh episode to Beta Cast, switch to empty Queue and pull down -> Inbox badge / feed updates.
        fetcher.feeds["https://test.example/b.xml"] =
            FakeFeedFetcher.rss("Beta Cast", "b2" to "Beta fresh", "b1" to "Beta one")
        compose.onNodeWithTag("nav_queue").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("queue_empty"), 5_000)
        compose.onNodeWithTag("queue_refresh").performTouchInput { swipeDown() }
        compose.waitUntilAtLeastOneExists(hasText("1 new episode"), 5_000)
    }
}
