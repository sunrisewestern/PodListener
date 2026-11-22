package com.podlistener

import android.content.ComponentName
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.common.util.concurrent.ListenableFuture
import com.podlistener.data.SubscribeResult
import com.podlistener.playback.ArtworkProvider
import com.podlistener.playback.AutoLibrary
import com.podlistener.playback.PlaybackService
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Browses the playback service the way Android Auto does: a [MediaBrowser] asking for the root,
 * the tabs, a podcast's episodes and search results, and a voice "play <podcast>" request.
 */
@RunWith(AndroidJUnit4::class)
class AndroidAutoBrowseTest {

    private val fetcher = FakeFeedFetcher()
    private lateinit var container: AppContainer
    private lateinit var browser: MediaBrowser
    private var feedId = 0L
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Before
    fun setUp() {
        container = installTestContainer(fetcher)
        val context = instrumentation.targetContext
        val audio = TestAudio.writeSilentWav(File(context.cacheDir, "auto-episode.wav"), seconds = 20)
        val audioUrl = Uri.fromFile(audio).toString()
        fetcher.feeds[FakeFeedFetcher.URL] = FakeFeedFetcher.rssWithMedia(
            "Highway Talk",
            Triple("hw2", "Second Exit", audioUrl),
            Triple("hw1", "First Exit", audioUrl),
        )
        fetcher.feeds[OTHER_URL] = FakeFeedFetcher.rssWithMedia("Garden Hour", Triple("g1", "Tomatoes", audioUrl))
        runBlocking {
            feedId = (container.feedRepository.subscribe(FakeFeedFetcher.URL) as SubscribeResult.Subscribed).feedId
            container.feedRepository.subscribe(OTHER_URL)
        }
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = onMain { MediaBrowser.Builder(context, token).buildAsync() }
        browser = future.get(10, TimeUnit.SECONDS)
    }

    @After
    fun tearDown() {
        instrumentation.runOnMainSync {
            browser.stop()
            browser.release()
            container.playback.stop()
        }
        Thread.sleep(500) // let the service finish its last write before the DB closes
        container.database.close()
    }

    @Test
    fun rootHasFourTabs() {
        val result = await { browser.getLibraryRoot(null) }
        val root = result.value!!
        assertEquals(AutoLibrary.ROOT, root.mediaId)
        // Car browsers read the grid/list hints from the root's params.
        assertEquals(
            MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM,
            result.params!!.extras.getInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE, -1),
        )
        val tabs = children(root.mediaId)
        assertEquals(listOf("Queue", "Inbox", "Podcasts", "Downloads"), tabs.map { it.mediaMetadata.title.toString() })
        assertTrue(tabs.all { it.mediaMetadata.isBrowsable == true && it.mediaMetadata.isPlayable == false })
    }

    @Test
    fun podcastsTabListsSubscriptionsWithEpisodes() {
        val podcasts = children(AutoLibrary.PODCASTS)
        assertEquals(setOf("Highway Talk", "Garden Hour"), podcasts.map { it.mediaMetadata.title.toString() }.toSet())
        // The test feeds have no cover: no artwork URI rather than one that is bound to fail.
        assertTrue(podcasts.all { it.mediaMetadata.artworkUri == null })

        val highway = podcasts.first { it.mediaMetadata.title.toString() == "Highway Talk" }
        val episodes = children(highway.mediaId)
        assertEquals(listOf("Second Exit", "First Exit"), episodes.map { it.mediaMetadata.title.toString() })
        assertTrue(episodes.all { it.mediaMetadata.isPlayable == true && it.mediaId.toLongOrNull() != null })
        assertEquals("Highway Talk", episodes.first().mediaMetadata.artist.toString())
        assertEquals(
            MediaConstants.EXTRAS_VALUE_COMPLETION_STATUS_NOT_PLAYED,
            episodes.first().mediaMetadata.extras!!.getInt(MediaConstants.EXTRAS_KEY_COMPLETION_STATUS, -1),
        )
    }

    @Test
    fun queueAndInboxTabsShowTheirEpisodes() {
        val firstExit = episodeId("First Exit")
        runBlocking { container.queueRepository.add(container.playbackPrefs.activeQueueId, firstExit) }
        val queue = children(AutoLibrary.QUEUE)
        assertTrue(queue.any { it.mediaId == firstExit.toString() && it.mediaMetadata.isPlayable == true })

        val inboxTitles = runBlocking { container.queueRepository.observeInbox().first() }.map { it.episode.title }
        assertEquals(inboxTitles, children(AutoLibrary.INBOX).map { it.mediaMetadata.title.toString() })
    }

    @Test
    fun searchFindsPodcastsAndEpisodes() {
        val searched = await { browser.search("Exit", null) }
        assertEquals(LibraryResult.RESULT_SUCCESS, searched.resultCode)
        val results = await { browser.getSearchResult("Exit", 0, 50, null) }.value!!
        assertEquals(setOf("Second Exit", "First Exit"), results.map { it.mediaMetadata.title.toString() }.toSet())

        val podcastHits = await { browser.getSearchResult("Garden", 0, 50, null) }.value!!
        assertTrue(podcastHits.any { it.mediaId == AutoLibrary.PODCAST_PREFIX + podcastId("Garden Hour") })
    }

    @Test
    fun recentRootOffersTheLastEpisode() {
        val firstExit = episodeId("First Exit")
        container.playbackPrefs.lastEpisodeId = firstExit
        val root = await { browser.getLibraryRoot(LibraryParams.Builder().setRecent(true).build()) }.value!!
        assertEquals(listOf(firstExit.toString()), children(root.mediaId).map { it.mediaId })
    }

    @Test
    fun voiceRequestPlaysNewestEpisodeOfMatchingPodcast() {
        val request = MediaItem.Builder()
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setSearchQuery("highway talk").build())
            .build()
        instrumentation.runOnMainSync {
            browser.setMediaItem(request)
            browser.prepare()
        }
        val expected = episodeId("Second Exit").toString()
        waitUntil(10_000) { onMain { browser.currentMediaItem?.mediaId } == expected }
        assertEquals("Second Exit", onMain { browser.mediaMetadata.title?.toString() })
    }

    @Test
    fun artworkUrisAreContentUrisVersionedByImageAddress() {
        val context = instrumentation.targetContext
        val first = ArtworkProvider.uri(context, ArtworkProvider.Kind.FEED, 7, "https://img.example/a.jpg")!!
        // Car screens only load icons from content URIs, and cache them (and failures) per URI.
        assertEquals("content", first.scheme)
        assertEquals(listOf("feed", "7"), first.pathSegments)
        val changed = ArtworkProvider.uri(context, ArtworkProvider.Kind.FEED, 7, "https://img.example/b.jpg")!!
        assertTrue(first != changed)
        assertEquals(first, ArtworkProvider.uri(context, ArtworkProvider.Kind.FEED, 7, "https://img.example/a.jpg"))
        assertEquals(null, ArtworkProvider.uri(context, ArtworkProvider.Kind.FEED, 7, null))
    }

    @Test
    fun unknownFolderIsAnError() {
        val result = await { browser.getChildren("node:nope", 0, 50, null) }
        assertTrue(result.resultCode != LibraryResult.RESULT_SUCCESS)
    }

    // ---- helpers ----

    private fun children(parentId: String): List<MediaItem> {
        val result = await { browser.getChildren(parentId, 0, 100, null) }
        assertEquals("children of $parentId", LibraryResult.RESULT_SUCCESS, result.resultCode)
        return result.value!!
    }

    private fun episodeId(title: String): Long = runBlocking {
        container.feedRepository.searchEpisodes(title).first().first { it.episode.title == title }.episode.id
    }

    private fun podcastId(title: String): Long = runBlocking {
        container.feedRepository.observeSubscriptions().first().first { it.title == title }.id
    }

    private fun <T> await(call: () -> ListenableFuture<T>): T = onMain(call).get(10, TimeUnit.SECONDS)

    private fun <T> onMain(block: () -> T): T {
        var value: Result<T>? = null
        instrumentation.runOnMainSync { value = runCatching(block) }
        return value!!.getOrThrow()
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("Timed out")
            Thread.sleep(100)
        }
    }

    private companion object {
        const val OTHER_URL = "https://test.example/garden.xml"
    }
}
