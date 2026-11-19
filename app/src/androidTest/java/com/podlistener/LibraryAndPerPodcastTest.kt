package com.podlistener

import android.content.Intent
import android.net.Uri
import android.view.KeyEvent
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.media3.session.MediaButtonReceiver
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import com.podlistener.data.SubscribeResult
import com.podlistener.data.db.DownloadState
import com.podlistener.data.db.EpisodeEntity
import com.podlistener.data.db.EpisodeState
import com.podlistener.download.DownloadWorker
import com.podlistener.ui.PodListenerRoot
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit

/** Milestone 6: episode detail, per-podcast settings, near-end, resumption, conditional refresh, history, search, storage. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class LibraryAndPerPodcastTest {

    @get:Rule val compose = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val fetcher = FakeFeedFetcher()
    private lateinit var container: AppContainer
    private var feedId = 0L
    private val ids = mutableMapOf<String, Long>()

    @Before
    fun setUp() {
        container = installTestContainer(fetcher)
        val dir = context.cacheDir
        val a = TestAudio.writeSilentWav(File(dir, "m6a.wav"), seconds = 20)
        val b = TestAudio.writeSilentWav(File(dir, "m6b.wav"), seconds = 20)
        fetcher.feeds[FakeFeedFetcher.URL] = FakeFeedFetcher.rssWithMedia(
            "Kotlin Weekly",
            Triple("a", "Coroutines deep dive", Uri.fromFile(a).toString()),
            Triple("b", "Compose basics", Uri.fromFile(b).toString()),
            notes = mapOf("a" to "<p>Chapters: 0:05 intro, 0:12 main topic.</p><p>More at <a href=\"https://example.com\">example.com</a></p>"),
        )
        fetcher.etags[FakeFeedFetcher.URL] = "\"v1\""
        runBlocking {
            feedId = (container.feedRepository.subscribe(FakeFeedFetcher.URL) as SubscribeResult.Subscribed).feedId
            container.database.episodeDao().getForFeed(feedId).forEach { ids[it.guid] = it.id }
        }
    }

    @After
    fun tearDown() {
        instrumentation.runOnMainSync { container.playback.stop() }
        WorkManager.getInstance(context).cancelAllWorkByTag(DownloadWorker.TAG).result.get(5, TimeUnit.SECONDS)
        compose.waitForIdle()
        Thread.sleep(500)
        container.database.close()
    }

    private fun episode(guid: String): EpisodeEntity = runBlocking { container.feedRepository.getEpisode(ids.getValue(guid))!! }
    private fun now() = container.playback.state.value
    private fun onMain(block: () -> Unit) = instrumentation.runOnMainSync(block)

    private fun launch() {
        compose.setContent { PodListenerRoot(container) }
        compose.waitUntilAtLeastOneExists(hasText("Kotlin Weekly"), 5_000)
    }

    private fun playAndWait(guid: String) {
        onMain { container.playback.play(ids.getValue(guid)) }
        compose.waitUntil(10_000) { now()?.episodeId == ids[guid] && now()?.isPlaying == true }
    }

    @Test
    fun episodeDetailShowsNotesPlaysAndSeeksToTimestamps() {
        launch()
        compose.onNodeWithText("Kotlin Weekly").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("episode_${ids["a"]}"), 5_000)
        compose.onNodeWithTag("episode_${ids["a"]}").performClick()

        compose.waitUntilAtLeastOneExists(hasTestTag("episode_title"), 5_000)
        compose.onNodeWithText("Coroutines deep dive").assertExists()
        compose.onNodeWithText("Chapters: 0:05 intro, 0:12 main topic.", substring = true).assertExists()
        compose.onNodeWithText("example.com", substring = true).assertExists()

        compose.onNodeWithTag("episode_play").performClick()
        compose.waitUntil(10_000) { now()?.isPlaying == true }
        compose.onNodeWithText("Pause").assertExists()

        // What tapping "0:12" does.
        onMain { container.playback.playAt(ids.getValue("a"), 12_000) }
        compose.waitUntil(5_000) { (now()?.positionMs ?: 0) >= 11_500 }
    }

    @Test
    fun perPodcastSpeedAndSkipIntro() {
        runBlocking { container.feedRepository.updateFeedSettings(feedId, 1.5f, skipIntro = 5, skipEnding = 0, autoDownload = false) }
        launch()
        playAndWait("a")
        assertTrue("started after the intro: ${now()!!.positionMs}", now()!!.positionMs >= 4_500)
        compose.waitUntil(5_000) { now()?.speed == 1.5f }
        assertEquals("default speed untouched", 1f, container.playbackPrefs.speed)

        // Changing speed in the player updates this podcast's speed, not the default.
        onMain { container.playback.setSpeed(1.75f) }
        compose.waitUntil(5_000) { runBlocking { container.feedRepository.getFeed(feedId)!!.playbackSpeed } == 1.75f }
        assertEquals(1f, container.playbackPrefs.speed)
    }

    @Test
    fun podcastSettingsDialogSaves() {
        launch()
        compose.onNodeWithText("Kotlin Weekly").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("podcast_title"), 5_000)
        compose.onNodeWithContentDescription("More options").performClick()
        compose.onNodeWithText("Podcast settings").performClick()
        compose.onNodeWithTag("feed_speed_1.25").performClick()
        compose.onNodeWithTag("skip_intro_field").performTextInput("10")
        compose.onNodeWithTag("skip_ending_field").performTextReplacement("20")
        compose.onNodeWithTag("feed_auto_download").performClick()
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil(5_000) { runBlocking { container.feedRepository.getFeed(feedId)!!.autoDownload } }
        val feed = runBlocking { container.feedRepository.getFeed(feedId)!! }
        assertEquals(1.25f, feed.playbackSpeed)
        assertEquals(10, feed.skipIntroSeconds)
        assertEquals(20, feed.skipEndingSeconds)
    }

    @Test
    fun skipEndingFinishesEarly() {
        runBlocking { container.feedRepository.updateFeedSettings(feedId, null, skipIntro = 0, skipEnding = 16, autoDownload = false) }
        launch()
        playAndWait("a")
        // 20 s file, last 16 s skipped: done after ~4 s.
        compose.waitUntil(10_000) { episode("a").state == EpisodeState.PLAYED }
    }

    @Test
    fun movingOnNearTheEndMarksPlayed() {
        launch()
        playAndWait("a")
        onMain {
            container.playback.seekTo(15_000) // 5 s left: under the 30 s threshold
            container.playback.pause()
        }
        compose.waitUntil(5_000) { now()?.isPlaying == false }
        playAndWait("b")
        compose.waitUntil(5_000) { episode("a").state == EpisodeState.PLAYED }
        assertEquals(0L, episode("a").position)
    }

    @Test
    fun mediaButtonResumesTheLastEpisodeWithNothingLoaded() {
        launch()
        playAndWait("b")
        onMain {
            container.playback.seekTo(6_000)
            container.playback.pause()
        }
        compose.waitUntil(5_000) { now()?.isPlaying == false }
        onMain { container.playback.stop() } // nothing loaded any more
        compose.waitUntil(5_000) { now() == null }
        compose.waitUntil(5_000) { episode("b").position >= 5_000 }

        // A headset "play" press goes through Media3's MediaButtonReceiver → onPlaybackResumption.
        val press = Intent(Intent.ACTION_MEDIA_BUTTON)
            .setClass(context, MediaButtonReceiver::class.java)
            .putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY))
        context.sendBroadcast(press)
        compose.waitUntil(15_000) { now()?.episodeId == ids["b"] && now()?.isPlaying == true }
        assertTrue("resumed where it was left: ${now()!!.positionMs}", now()!!.positionMs >= 5_000)
    }

    @Test
    fun refreshSendsValidatorsAndSkipsUnchangedFeeds() {
        assertEquals("\"v1\"", runBlocking { container.feedRepository.getFeed(feedId)!!.etag })
        fetcher.notModified += FakeFeedFetcher.URL
        val before = runBlocking { container.feedRepository.getFeed(feedId)!!.lastRefreshed }
        Thread.sleep(5)
        assertEquals(0, runBlocking { container.feedRepository.refresh(feedId) })
        assertEquals("\"v1\"" to null, fetcher.lastValidators)
        assertTrue(runBlocking { container.feedRepository.getFeed(feedId)!!.lastRefreshed } > before)

        // Changed feed: per-podcast settings survive the metadata update.
        runBlocking { container.feedRepository.updateFeedSettings(feedId, 2f, 3, 4, autoDownload = false) }
        fetcher.notModified.clear()
        runBlocking { container.feedRepository.refresh(feedId) }
        val feed = runBlocking { container.feedRepository.getFeed(feedId)!! }
        assertEquals(2f, feed.playbackSpeed)
        assertEquals(3, feed.skipIntroSeconds)
        assertEquals(4, feed.skipEndingSeconds)
    }

    @Test
    fun autoDownloadsNewEpisodes() {
        val server = MockWebServer().apply { start() }
        try {
            server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(10 * 1024))))
            runBlocking { container.feedRepository.updateFeedSettings(feedId, null, 0, 0, autoDownload = true) }
            fetcher.feeds[FakeFeedFetcher.URL] = FakeFeedFetcher.rssWithMedia(
                "Kotlin Weekly",
                Triple("c", "Brand new", server.url("/c.mp3").toString()),
                Triple("a", "Coroutines deep dive", "https://test.example/a.mp3"),
                Triple("b", "Compose basics", "https://test.example/b.mp3"),
            )
            assertEquals(1, runBlocking { container.feedRepository.refresh(feedId) })
            val newId = runBlocking { container.database.episodeDao().getForFeed(feedId).single { it.guid == "c" }.id }
            compose.waitUntil(20_000) {
                runBlocking { container.feedRepository.getEpisode(newId)!!.downloadState } == DownloadState.DOWNLOADED
            }
            assertEquals(DownloadState.NONE, episode("a").downloadState) // old episodes aren't touched
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun historyListsPlayedEpisodesAndClears() {
        runBlocking { container.feedRepository.savePosition(ids.getValue("b"), 3_000, 20_000) }
        launch()
        compose.onNodeWithContentDescription("History").assertDoesNotExist()
        compose.onNodeWithTag("nav_queue").performClick()
        compose.waitUntilAtLeastOneExists(hasContentDescription("History"), 5_000)
        compose.onNodeWithContentDescription("History").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("history_item_${ids["b"]}"), 5_000)
        compose.onNodeWithText("Coroutines deep dive").assertDoesNotExist()
        compose.onNodeWithTag("history_item_${ids["b"]}").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("episode_title"), 5_000)
        compose.onNodeWithText("Resume").assertExists()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntilAtLeastOneExists(hasText("Clear"), 5_000)
        compose.onNodeWithText("Clear").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("history_empty"), 5_000)
    }

    @Test
    fun searchFindsPodcastsAndEpisodes() {
        launch()
        compose.onNodeWithContentDescription("Search").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("search_field"), 5_000)
        compose.onNodeWithTag("search_field").performTextInput("compose")
        compose.waitUntilAtLeastOneExists(hasTestTag("search_episode_${ids["b"]}"), 5_000)
        compose.onNodeWithTag("search_podcast_$feedId").assertDoesNotExist()

        compose.onNodeWithTag("search_field").performTextReplacement("kotlin")
        compose.waitUntilAtLeastOneExists(hasTestTag("search_podcast_$feedId"), 5_000)
        compose.onNodeWithTag("search_field").performTextReplacement("zzzz")
        compose.waitUntilAtLeastOneExists(hasTestTag("search_empty"), 5_000)

        compose.onNodeWithTag("search_field").performTextReplacement("deep dive")
        compose.waitUntilAtLeastOneExists(hasTestTag("search_episode_${ids["a"]}"), 5_000)
        compose.onNodeWithTag("search_episode_${ids["a"]}").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("episode_title"), 5_000)
    }

    @Test
    fun storageShowsUsageAndDeletesAll() {
        val file = container.episodeFiles.fileFor(ids.getValue("a"), "https://x/a.mp3", "audio/mpeg")
        file.writeBytes(ByteArray(300 * 1024))
        runBlocking { container.database.episodeDao().markDownloaded(ids.getValue("a"), file.absolutePath, 1) }

        launch()
        compose.onNodeWithTag("nav_settings").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("settings_category_downloads"), 5_000)
        compose.onNodeWithTag("settings_category_downloads").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("storage_usage"), 5_000)
        compose.waitUntilAtLeastOneExists(hasText("(1 episode)", substring = true), 5_000)
        compose.onNodeWithText("Phone storage", substring = true).assertExists()

        compose.onNodeWithTag("delete_all_downloads").performScrollTo().performClick() // below the swipe settings
        compose.onNodeWithText("Delete").performClick()
        compose.waitUntilAtLeastOneExists(hasText("(0 episodes)", substring = true), 5_000)
        assertFalse(file.exists())
        assertEquals(DownloadState.NONE, episode("a").downloadState)
        assertNull(episode("a").downloadPath)
    }
}
