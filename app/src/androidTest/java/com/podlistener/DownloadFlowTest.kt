package com.podlistener

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import com.podlistener.data.SubscribeResult
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * End to end through the real WorkManager: download from the ⋮ menu, see it on the Downloads tab,
 * play it offline, and have it deleted once it's finished. Also cancelling a slow download.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class DownloadFlowTest {

    @get:Rule val compose = createComposeRule()

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val fetcher = FakeFeedFetcher()
    private val server = MockWebServer()
    private lateinit var container: AppContainer
    private var episodeId = 0L

    @Before
    fun setUp() {
        server.start()
        container = installTestContainer(fetcher)
        fetcher.feeds[FakeFeedFetcher.URL] = FakeFeedFetcher.rssWithMedia(
            "Offline Cast",
            Triple("o1", "Offline episode", server.url("/o1.wav").toString()),
        )
        runBlocking {
            val feedId = (container.feedRepository.subscribe(FakeFeedFetcher.URL) as SubscribeResult.Subscribed).feedId
            episodeId = container.database.episodeDao().getForFeed(feedId).single().id
        }
    }

    @After
    fun tearDown() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { container.playback.stop() }
        WorkManager.getInstance(context).cancelAllWorkByTag(DownloadWorker.TAG).result.get(5, TimeUnit.SECONDS)
        compose.waitForIdle()
        Thread.sleep(500)
        server.shutdown()
        container.database.close()
    }

    private fun episode(): EpisodeEntity = runBlocking { container.feedRepository.getEpisode(episodeId)!! }

    private fun inRow(rowTag: String, matcher: SemanticsMatcher) =
        compose.onNode(matcher and hasAnyAncestor(hasTestTag(rowTag)))

    private fun progressShown() =
        compose.onAllNodes(hasTestTag("download_progress"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun downloadFromPodcastScreen() {
        compose.setContent { PodListenerRoot(container) }
        compose.waitUntilAtLeastOneExists(hasText("Offline Cast"), 5_000)
        compose.onNodeWithText("Offline Cast").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("episode_$episodeId"), 5_000)
        inRow("episode_$episodeId", hasContentDescription("Episode options")).performClick()
        compose.onNodeWithText("Download").performClick()
    }

    @Test
    fun downloadPlayOfflineAndDeleteWhenFinished() {
        val wav = TestAudio.writeSilentWav(File(context.cacheDir, "offline.wav"), seconds = 4)
        server.enqueue(MockResponse().setBody(Buffer().write(wav.readBytes())).setHeader("Content-Type", "audio/wav"))

        downloadFromPodcastScreen()
        compose.waitUntil(20_000) { episode().downloadState == DownloadState.DOWNLOADED }
        val file = File(episode().downloadPath!!)
        assertTrue(file.exists())
        compose.waitUntilAtLeastOneExists(hasContentDescription("Downloaded"), 5_000) // row icon

        compose.onNodeWithContentDescription("Back").performClick()
        // Downloads now live in Settings -> Downloads & updates.
        compose.waitUntilAtLeastOneExists(hasTestTag("nav_settings"), 5_000)
        compose.onNodeWithTag("nav_settings").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("settings_category_downloads"), 5_000)
        compose.onNodeWithTag("settings_category_downloads").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("open_downloads"), 5_000)
        compose.onNodeWithTag("open_downloads").performScrollTo().performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("download_item_$episodeId"), 5_000)
        inRow("download_item_$episodeId", hasContentDescription("Play")).performClick()
        compose.waitUntil(10_000) { container.playback.state.value?.isPlaying == true }
        assertEquals("played from the file, not the server", 1, server.requestCount)

        // 4 s file: it ends, gets marked played, and the download is removed.
        compose.waitUntil(15_000) { episode().state == EpisodeState.PLAYED }
        compose.waitUntil(5_000) { episode().downloadState == DownloadState.NONE }
        assertFalse(file.exists())
        compose.waitUntilAtLeastOneExists(hasText("No downloads"), 5_000)
    }

    @Test
    fun cancelARunningDownload() {
        // ~1 MB at 32 KB/s: plenty of time to cancel.
        server.enqueue(
            MockResponse()
                .setBody(Buffer().write(ByteArray(1024 * 1024)))
                .throttleBody(32 * 1024, 1, TimeUnit.SECONDS),
        )
        downloadFromPodcastScreen()
        compose.waitUntil(20_000) { episode().downloadState == DownloadState.DOWNLOADING }
        // The status sits inside the clickable row, so look in the unmerged tree.
        compose.waitUntil(5_000) { progressShown() }

        inRow("episode_$episodeId", hasContentDescription("Episode options")).performClick()
        compose.onNodeWithText("Cancel download").performClick()
        compose.waitUntil(5_000) { episode().downloadState == DownloadState.NONE }
        compose.waitUntil(10_000) {
            container.episodeFiles.dir.listFiles().orEmpty().none { it.name.startsWith("$episodeId.") }
        }
        compose.waitUntil(5_000) { !progressShown() }
    }

    @Test
    fun autoDownloadWhenAddedToQueue() {
        val wav = TestAudio.writeSilentWav(File(context.cacheDir, "autoq.wav"), seconds = 4)
        server.enqueue(MockResponse().setBody(Buffer().write(wav.readBytes())).setHeader("Content-Type", "audio/wav"))
        container.settings.update { it.copy(autoDownloadOnAddToQueue = true) }

        compose.setContent { PodListenerRoot(container) }
        compose.onNodeWithTag("nav_inbox").performClick()
        compose.waitUntilAtLeastOneExists(hasTestTag("inbox_item_$episodeId"), 5_000)
        inRow("inbox_item_$episodeId", hasContentDescription("Episode options")).performClick()
        compose.onNodeWithTag("menu_add_to_queue_$DEFAULT_QUEUE_ID").performClick()

        compose.waitUntil(20_000) { episode().downloadState == DownloadState.DOWNLOADED }
        assertTrue(File(episode().downloadPath!!).exists())
    }
}
