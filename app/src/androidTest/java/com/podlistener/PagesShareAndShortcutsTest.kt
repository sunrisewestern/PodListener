package com.podlistener

import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.podlistener.data.SubscribeResult
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.settings.QueueLocation
import com.podlistener.settings.SwipeAction
import com.podlistener.settings.SwipeConfig
import com.podlistener.settings.SwipeScreen
import com.podlistener.shortcuts.QueueShortcuts
import com.podlistener.shortcuts.ShortcutActionActivity
import com.podlistener.ui.PodListenerRoot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Swiping between queue / tag-group pages, sharing, the "Play <queue>" shortcuts, numbered seek
 * icons, and playback continuing in the queue the playing episode was moved to.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class PagesShareAndShortcutsTest {

    @get:Rule val compose = createComposeRule()

    private val fetcher = FakeFeedFetcher()
    private lateinit var container: AppContainer
    private val ids = mutableMapOf<String, Long>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Before
    fun setUp() {
        container = installTestContainer(fetcher)
    }

    @After
    fun tearDown() {
        instrumentation.runOnMainSync { container.playback.stop() }
        compose.waitForIdle()
        Thread.sleep(500)
        container.database.close()
    }

    private fun subscribe(url: String, xml: String): Long = runBlocking {
        fetcher.feeds[url] = xml
        val feedId = (container.feedRepository.subscribe(url) as SubscribeResult.Subscribed).feedId
        container.database.episodeDao().getForFeed(feedId).forEach { ids[it.guid] = it.id }
        feedId
    }

    /** A feed of short silent episodes the player can really play. */
    private fun audioFeed(vararg guids: String) {
        val dir = instrumentation.targetContext.cacheDir
        val episodes = guids.map { guid ->
            val wav = TestAudio.writeSilentWav(File(dir, "$guid.wav"), seconds = 20)
            Triple(guid, "Episode $guid", Uri.fromFile(wav).toString())
        }
        subscribe("https://test.example/audio-${guids.joinToString("")}.xml", FakeFeedFetcher.rssWithMedia("Audio Cast", *episodes.toTypedArray()))
    }

    private fun queueOrder(queueId: Long) = runBlocking {
        container.queueRepository.observeQueue(queueId).first().map { it.episode.guid }
    }

    private fun noQueueRowSwipes() = container.settings.update {
        it.copy(swipes = it.swipes + (SwipeScreen.QUEUE to SwipeConfig(SwipeAction.NONE, SwipeAction.NONE)))
    }

    @Test
    fun movingThePlayingEpisodeToAnotherQueueContinuesInThatQueue() {
        audioFeed("p1", "p2", "p3")
        val queueB = runBlocking {
            container.queueRepository.add(DEFAULT_QUEUE_ID, ids.getValue("p1"))
            container.queueRepository.add(DEFAULT_QUEUE_ID, ids.getValue("p2"))
            container.queueRepository.createQueue("Later").also { container.queueRepository.add(it, ids.getValue("p3")) }
        }
        compose.setContent { PodListenerRoot(container) }
        instrumentation.runOnMainSync { container.playback.play(ids.getValue("p1")) }
        compose.waitUntil(10_000) { container.playback.state.value?.let { it.episodeId == ids["p1"] && it.isPlaying } == true }

        // Move the playing episode to the top of "Later" (as the queue menu does).
        runBlocking {
            container.queueRepository.addToQueue(
                queueB,
                ids.getValue("p1"),
                location = QueueLocation.TOP,
                playingEpisodeId = null,
            )
        }
        assertEquals(listOf("p1", "p3"), queueOrder(queueB))
        assertEquals(listOf("p2"), queueOrder(DEFAULT_QUEUE_ID))

        instrumentation.runOnMainSync { container.playback.skipEpisode() }
        // Continues with what follows it in "Later", not with the old queue's top.
        compose.waitUntil(10_000) { container.playback.state.value?.episodeId == ids["p3"] }
        assertEquals(listOf("p2"), queueOrder(DEFAULT_QUEUE_ID))
    }

    @Test
    fun swipingTheQueuePageMovesBetweenQueues() {
        subscribe(FakeFeedFetcher.URL, FakeFeedFetcher.rss("Alpha Cast", "a1" to "Alpha one"))
        val second = runBlocking { container.queueRepository.createQueue("Second") }
        noQueueRowSwipes()
        compose.setContent { PodListenerRoot(container) }
        compose.onNodeWithTag("nav_queue").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("queue_refresh"), 5_000)

        compose.onNodeWithTag("queue_refresh").performTouchInput { swipeLeft() }
        compose.waitUntil(5_000) { container.playbackPrefs.activeQueueId == second }
        compose.waitUntilAtLeastOneExists(hasText("Second is empty"), 5_000)

        // No page past the last one.
        compose.onNodeWithTag("queue_refresh").performTouchInput { swipeLeft() }
        compose.waitForIdle()
        assertEquals(second, container.playbackPrefs.activeQueueId)

        compose.onNodeWithTag("queue_refresh").performTouchInput { swipeRight() }
        compose.waitUntil(5_000) { container.playbackPrefs.activeQueueId == DEFAULT_QUEUE_ID }
    }

    @Test
    fun swipingAnEpisodeRowRunsItsActionNotAPageChange() {
        subscribe(FakeFeedFetcher.URL, FakeFeedFetcher.rss("Alpha Cast", "a1" to "Alpha one"))
        runBlocking {
            container.queueRepository.add(DEFAULT_QUEUE_ID, ids.getValue("a1"))
            container.queueRepository.createQueue("Second")
        }
        container.settings.update {
            it.copy(swipes = it.swipes + (SwipeScreen.QUEUE to SwipeConfig(SwipeAction.REMOVE, SwipeAction.REMOVE)))
        }
        compose.setContent { PodListenerRoot(container) }
        compose.onNodeWithTag("nav_queue").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("queue_item_${ids["a1"]}"), 5_000)

        compose.onNodeWithTag("queue_item_${ids["a1"]}").performTouchInput { swipeLeft(startX = width * 0.85f) }
        compose.waitForIdle()
        // The page must not have turned...
        assertEquals("page swipe took the row's gesture", DEFAULT_QUEUE_ID, container.playbackPrefs.activeQueueId)
        // ...and the row's own action ran.
        compose.waitUntil(5_000) { queueOrder(DEFAULT_QUEUE_ID).isEmpty() }
    }

    @Test
    fun swipingSubscriptionsMovesBetweenTagGroups() {
        val alpha = subscribe(FakeFeedFetcher.URL, FakeFeedFetcher.rss("Alpha Cast", "a1" to "Alpha one"))
        val beta = subscribe("https://test.example/b.xml", FakeFeedFetcher.rss("Beta Cast", "b1" to "Beta one"))
        runBlocking { container.tagRepository.setTags(alpha, listOf("News")) }
        compose.setContent { PodListenerRoot(container) }
        compose.waitUntilAtLeastOneExists(hasTestTag("feed_tile_$beta"), 5_000)
        compose.onNodeWithTag("feed_tile_$alpha").assertExists()

        // All -> News: only the tagged podcast.
        compose.onNodeWithTag("subscriptions_grid").performTouchInput { swipeLeft() }
        compose.waitUntilDoesNotExist(hasTestTag("feed_tile_$beta"), 5_000)
        compose.onNodeWithTag("feed_tile_$alpha").assertExists()

        // News -> Untagged.
        compose.onNodeWithTag("subscriptions_grid").performTouchInput { swipeLeft() }
        compose.waitUntilAtLeastOneExists(hasTestTag("feed_tile_$beta"), 5_000)
        compose.waitUntilDoesNotExist(hasTestTag("feed_tile_$alpha"), 5_000)

        // Back to All.
        compose.onNodeWithTag("subscriptions_grid").performTouchInput { swipeRight() }
        compose.onNodeWithTag("subscriptions_grid").performTouchInput { swipeRight() }
        compose.waitUntilAtLeastOneExists(hasTestTag("feed_tile_$alpha"), 5_000)
        compose.waitUntilAtLeastOneExists(hasTestTag("feed_tile_$beta"), 5_000)
    }

    @Test
    fun episodeMenuCopiesLinkAndPodcastMenuOffersShare() {
        val alpha = subscribe(FakeFeedFetcher.URL, FakeFeedFetcher.rss("Alpha Cast", "a1" to "Alpha one"))
        compose.setContent { PodListenerRoot(container) }
        compose.onNodeWithTag("nav_inbox").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Alpha one"), 5_000)

        compose.onNode(hasContentDescription("Episode options") and hasAnyAncestor(hasTestTag("inbox_item_${ids["a1"]}")))
            .performClick()
        compose.onNodeWithTag("menu_share").assertExists()
        compose.onNodeWithTag("menu_copy_link").performClick()
        // No episode web page in this feed, so the link is the audio file.
        compose.waitUntil(5_000) { clipboardText() == "https://test.example/a1.mp3" }

        compose.onNodeWithTag("nav_subscriptions").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("feed_tile_$alpha"), 5_000)
        compose.onNodeWithTag("feed_tile_$alpha").performClick()
        compose.waitUntilAtLeastOneExists(hasContentDescription("More options"), 5_000)
        compose.onNode(hasContentDescription("More options")).performClick()
        compose.onNodeWithTag("podcast_menu_share").assertExists()
        compose.onNodeWithTag("podcast_menu_copy_link").performClick()
        compose.waitUntil(5_000) { clipboardText() == FakeFeedFetcher.URL }
    }

    @Test
    fun playerShowsNumberedSeekIconsForNonPresetTimes() {
        audioFeed("s1")
        container.settings.update { it.copy(rewindSeconds = 60, fastForwardSeconds = 15) }
        compose.setContent { PodListenerRoot(container) }
        instrumentation.runOnMainSync { container.playback.play(ids.getValue("s1")) }
        compose.waitUntilAtLeastOneExists(hasTestTag("mini_player"), 10_000)
        compose.onNodeWithTag("mini_player").performClick()
        // The icons sit inside IconButtons, which merge their children's semantics.
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("seek_icon_rewind_60"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("seek_icon_forward_15", useUnmergedTree = true).assertExists()
        compose.onNode(hasText("60") and hasAnyAncestor(hasTestTag("seek_icon_rewind_60")), useUnmergedTree = true).assertExists()
        compose.onNode(hasText("15") and hasAnyAncestor(hasTestTag("seek_icon_forward_15")), useUnmergedTree = true).assertExists()
    }

    @Test
    fun queueShortcutsArePublishedAndPlayThatQueue() {
        audioFeed("q1", "q2")
        val later = runBlocking {
            container.queueRepository.add(DEFAULT_QUEUE_ID, ids.getValue("q1"))
            container.queueRepository.createQueue("Later").also { container.queueRepository.add(it, ids.getValue("q2")) }
        }
        val context = instrumentation.targetContext
        val queues = runBlocking { container.queueRepository.observeQueues().first() }
        QueueShortcuts.sync(context, queues)
        val published = ShortcutManagerCompat.getDynamicShortcuts(context).map { it.id }
        assertTrue(published.toString(), QueueShortcuts.shortcutId(later) in published)
        assertTrue(published.toString(), QueueShortcuts.shortcutId(DEFAULT_QUEUE_ID) in published)

        // The shortcut goes to the invisible activity: it plays the queue without opening the app.
        val intent = QueueShortcuts.intent(context, later).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        assertEquals(ShortcutActionActivity::class.java.name, intent.component?.className)
        context.startActivity(intent)
        compose.waitUntil(15_000) { container.playback.state.value?.let { it.episodeId == ids["q2"] && it.isPlaying } == true }
        assertEquals(later, container.playbackPrefs.activeQueueId)
        assertNoActivityShown()
        ShortcutManagerCompat.removeAllDynamicShortcuts(context)
    }

    @Test
    fun resumeStopShortcutTogglesWithoutOpeningTheApp() {
        audioFeed("t1")
        val context = instrumentation.targetContext
        instrumentation.runOnMainSync { container.playback.play(ids.getValue("t1")) }
        compose.waitUntil(10_000) { container.playback.state.value?.isPlaying == true }

        val toggle = Intent(context, ShortcutActionActivity::class.java)
            .setAction(MainActivity.ACTION_TOGGLE_PLAYBACK)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(toggle)
        compose.waitUntil(10_000) { container.playback.state.value?.isPlaying == false }
        assertNoActivityShown()

        context.startActivity(toggle)
        compose.waitUntil(10_000) { container.playback.state.value?.let { it.episodeId == ids["t1"] && it.isPlaying } == true }
        assertNoActivityShown()
    }

    /** Used from another app (a side key, a routine), the published shortcut leaves that app in front. */
    @Test
    fun resumeStopShortcutLeavesTheOtherAppInFront() {
        audioFeed("f1")
        val context = instrumentation.targetContext
        instrumentation.runOnMainSync { container.playback.play(ids.getValue("f1")) }
        compose.waitUntil(10_000) { container.playback.state.value?.isPlaying == true }

        // A new queue, so the sync isn't skipped as already done.
        val queues = runBlocking {
            container.queueRepository.createQueue("Front ${System.nanoTime()}")
            container.queueRepository.observeQueues().first()
        }
        QueueShortcuts.sync(context, queues)
        val shortcut = ShortcutManagerCompat.getDynamicShortcuts(context).single { it.id == QueueShortcuts.TOGGLE_ID }
        val intent = shortcut.intent
        val sendsHome = Intent.FLAG_ACTIVITY_TASK_ON_HOME or Intent.FLAG_ACTIVITY_CLEAR_TASK
        assertEquals("Flags ${Integer.toHexString(intent.flags)}", 0, intent.flags and sendsHome)

        shell("am start -W -a android.settings.SETTINGS")
        try {
            compose.waitUntil(10_000) { "com.android.settings" in frontActivity() }
            // As the launcher service starts a dynamic shortcut: its own flags plus NEW_TASK.
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            compose.waitUntil(10_000) { container.playback.state.value?.isPlaying == false }
            assertNoActivityShown()
            val front = frontActivity()
            assertTrue("In front: $front", "com.android.settings" in front)
        } finally {
            shell("am force-stop com.android.settings")
            ShortcutManagerCompat.removeAllDynamicShortcuts(context)
        }
    }

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }

    private fun frontActivity(): String =
        shell("dumpsys activity activities").lineSequence().firstOrNull { "topResumedActivity=" in it }.orEmpty()

    /** The shortcut activity has closed and the app's screen (MainActivity) didn't come up. */
    private fun assertNoActivityShown() {
        instrumentation.waitForIdleSync()
        Thread.sleep(500)
        var shown: Collection<android.app.Activity> = emptyList()
        instrumentation.runOnMainSync {
            val monitor = ActivityLifecycleMonitorRegistry.getInstance()
            // The compose rule's own empty host activity doesn't count.
            shown = Stage.entries.filter { it != Stage.DESTROYED }.flatMap { monitor.getActivitiesInStage(it) }
                .filter { it is MainActivity || it is ShortcutActionActivity }
        }
        assertTrue("Activities still up: $shown", shown.isEmpty())
    }

    /** Reads the clipboard as the shell may, since Android limits reads to the focused app. */
    private fun clipboardText(): String? {
        var text: String? = null
        val automation = instrumentation.uiAutomation
        automation.adoptShellPermissionIdentity("android.permission.READ_CLIPBOARD_IN_BACKGROUND")
        try {
            instrumentation.runOnMainSync {
                val clipboard = instrumentation.targetContext.getSystemService(ClipboardManager::class.java)
                text = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
            }
        } finally {
            automation.dropShellPermissionIdentity()
        }
        return text
    }
}
