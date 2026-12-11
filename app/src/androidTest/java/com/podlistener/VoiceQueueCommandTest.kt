package com.podlistener

import android.content.ComponentName
import android.net.Uri
import android.os.Bundle
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionToken
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.podlistener.data.SubscribeResult
import com.podlistener.data.db.AppDatabase
import com.podlistener.playback.PlaybackService
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * "Play my queue" from a voice assistant: the LOAD_QUEUE session command loads the first episode of
 * the named (or active) queue without starting it, and explains when it can't.
 */
@RunWith(AndroidJUnit4::class)
class VoiceQueueCommandTest {

    private val fetcher = FakeFeedFetcher()
    private lateinit var container: AppContainer
    private lateinit var controller: MediaController
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Before
    fun setUp() {
        container = installTestContainer(fetcher)
        val context = instrumentation.targetContext
        val audio = TestAudio.writeSilentWav(File(context.cacheDir, "queue-episode.wav"), seconds = 20)
        val audioUrl = Uri.fromFile(audio).toString()
        fetcher.feeds[FakeFeedFetcher.URL] = FakeFeedFetcher.rssWithMedia(
            "Highway Talk",
            Triple("hw2", "Second Exit", audioUrl),
            Triple("hw1", "First Exit", audioUrl),
        )
        runBlocking { container.feedRepository.subscribe(FakeFeedFetcher.URL) as SubscribeResult.Subscribed }
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        controller = onMain { MediaController.Builder(context, token).buildAsync() }.get(10, TimeUnit.SECONDS)
    }

    @After
    fun tearDown() {
        instrumentation.runOnMainSync {
            controller.release()
            container.playback.stop()
        }
        Thread.sleep(500) // let the service finish its last write before the DB closes
        container.database.close()
    }

    @Test
    fun namedQueueLoadsItsFirstEpisodeWithoutPlaying() {
        val commute = runBlocking {
            container.queueRepository.createQueue("Commute").also {
                container.queueRepository.appendAll(it, listOf(episodeId("First Exit"), episodeId("Second Exit")))
            }
        }
        assertTrue(onMain { controller.isSessionCommandAvailable(LOAD_QUEUE) })

        val result = loadQueue("the commute queue")
        assertEquals(SessionResult.RESULT_SUCCESS, result.resultCode)
        assertEquals(PlaybackService.STATUS_LOADED, result.extras.getString(PlaybackService.EXTRA_LOAD_STATUS))
        assertEquals("Commute", result.extras.getString(PlaybackService.EXTRA_QUEUE_NAME))
        assertEquals("First Exit", result.extras.getString(PlaybackService.EXTRA_EPISODE_TITLE))
        assertEquals("Highway Talk", result.extras.getString(PlaybackService.EXTRA_PODCAST_TITLE))

        val expected = episodeId("First Exit").toString()
        waitUntil(10_000) { onMain { controller.currentMediaItem?.mediaId } == expected }
        assertFalse(onMain { controller.playWhenReady })
        assertEquals(commute, container.playbackPrefs.activeQueueId)
    }

    @Test
    fun noNameLoadsTheActiveQueue() {
        runBlocking { container.queueRepository.appendAll(AppDatabase.DEFAULT_QUEUE_ID, listOf(episodeId("Second Exit"))) }
        container.playbackPrefs.activeQueueId = AppDatabase.DEFAULT_QUEUE_ID

        val result = loadQueue(null)
        assertEquals(SessionResult.RESULT_SUCCESS, result.resultCode)
        assertEquals("Second Exit", result.extras.getString(PlaybackService.EXTRA_EPISODE_TITLE))
        val expected = episodeId("Second Exit").toString()
        waitUntil(10_000) { onMain { controller.currentMediaItem?.mediaId } == expected }
    }

    @Test
    fun unknownQueueListsTheQueues() {
        runBlocking { container.queueRepository.createQueue("Commute") }
        val result = loadQueue("gardening")
        assertEquals(SessionError.ERROR_BAD_VALUE, result.resultCode)
        assertEquals(PlaybackService.STATUS_NO_QUEUE, result.extras.getString(PlaybackService.EXTRA_LOAD_STATUS))
        assertEquals(
            listOf(AppDatabase.DEFAULT_QUEUE_NAME, "Commute"),
            result.extras.getStringArrayList(PlaybackService.EXTRA_QUEUE_NAMES),
        )
    }

    @Test
    fun emptyQueueSaysSo() {
        runBlocking { container.queueRepository.createQueue("Commute") }
        val result = loadQueue("commute")
        assertEquals(SessionError.ERROR_BAD_VALUE, result.resultCode)
        assertEquals(PlaybackService.STATUS_EMPTY_QUEUE, result.extras.getString(PlaybackService.EXTRA_LOAD_STATUS))
        assertEquals("Commute", result.extras.getString(PlaybackService.EXTRA_QUEUE_NAME))
        assertEquals(null, onMain { controller.currentMediaItem })
    }

    @Test
    fun playingEpisodeIsPausedAndTheQueueCarriesOnWhereItWasLeft() {
        val first = episodeId("First Exit")
        val second = episodeId("Second Exit")
        val commute = runBlocking {
            container.queueRepository.createQueue("Commute").also { container.queueRepository.appendAll(it, listOf(first, second)) }
        }
        container.playbackPrefs.setLastEpisodeIdForQueue(commute, second)
        // Playing from another queue ("Up next"), so Commute's place stays at the second episode.
        runBlocking { container.queueRepository.appendAll(AppDatabase.DEFAULT_QUEUE_ID, listOf(first)) }
        container.playbackPrefs.activeQueueId = AppDatabase.DEFAULT_QUEUE_ID
        playEpisode(first)

        val result = loadQueue("commute")
        assertEquals("Second Exit", result.extras.getString(PlaybackService.EXTRA_EPISODE_TITLE))
        waitUntil(10_000) { onMain { controller.currentMediaItem?.mediaId } == second.toString() }
        assertFalse(onMain { controller.playWhenReady })
    }

    @Test
    fun deletedActiveQueueFallsBackToTheFirstQueue() {
        runBlocking { container.queueRepository.appendAll(AppDatabase.DEFAULT_QUEUE_ID, listOf(episodeId("First Exit"))) }
        container.playbackPrefs.activeQueueId = 999L
        val result = loadQueue(null)
        assertEquals(SessionResult.RESULT_SUCCESS, result.resultCode)
        assertEquals(AppDatabase.DEFAULT_QUEUE_NAME, result.extras.getString(PlaybackService.EXTRA_QUEUE_NAME))
        assertEquals("First Exit", result.extras.getString(PlaybackService.EXTRA_EPISODE_TITLE))
    }

    @Test
    fun skipSaysWhatCameNext() {
        assertEquals(PlaybackService.SKIP_NOTHING_LOADED, skip().getString(PlaybackService.EXTRA_SKIP_STATUS))

        val first = episodeId("First Exit")
        val second = episodeId("Second Exit")
        runBlocking { container.queueRepository.createQueue("Commute").also { container.queueRepository.appendAll(it, listOf(first, second)) } }
        assertEquals(SessionResult.RESULT_SUCCESS, loadQueue("commute").resultCode)
        waitUntil(10_000) { onMain { controller.currentMediaItem?.mediaId } == first.toString() }

        val skipped = skip()
        assertEquals(PlaybackService.SKIP_NEXT_STARTED, skipped.getString(PlaybackService.EXTRA_SKIP_STATUS))
        assertEquals("Second Exit", skipped.getString(PlaybackService.EXTRA_EPISODE_TITLE))
        waitUntil(10_000) { onMain { controller.currentMediaItem?.mediaId } == second.toString() }

        assertEquals(PlaybackService.SKIP_END_OF_QUEUES, skip().getString(PlaybackService.EXTRA_SKIP_STATUS))
    }

    @Test
    fun whatsNextChangesNothing() {
        assertEquals(PlaybackService.PEEK_NOTHING_LOADED, peek().getString(PlaybackService.EXTRA_PEEK_STATUS))

        val first = episodeId("First Exit")
        val second = episodeId("Second Exit")
        runBlocking { container.queueRepository.createQueue("Commute").also { container.queueRepository.appendAll(it, listOf(first, second)) } }
        assertEquals(SessionResult.RESULT_SUCCESS, loadQueue("commute").resultCode)
        waitUntil(10_000) { onMain { controller.currentMediaItem?.mediaId } == first.toString() }

        val next = peek()
        assertEquals(PlaybackService.PEEK_NEXT_UP, next.getString(PlaybackService.EXTRA_PEEK_STATUS))
        assertEquals("Second Exit", next.getString(PlaybackService.EXTRA_EPISODE_TITLE))
        assertEquals("Commute", next.getString(PlaybackService.EXTRA_QUEUE_NAME))
        assertFalse(next.getBoolean(PlaybackService.EXTRA_SLEEP_STOPS_FIRST))
        // Still on the first episode, and both are still queued.
        assertEquals(first.toString(), onMain { controller.currentMediaItem?.mediaId })
        assertEquals(PlaybackService.PEEK_NEXT_UP, peek().getString(PlaybackService.EXTRA_PEEK_STATUS))

        skip()
        waitUntil(10_000) { onMain { controller.currentMediaItem?.mediaId } == second.toString() }
        assertEquals(PlaybackService.PEEK_END_OF_QUEUES, peek().getString(PlaybackService.EXTRA_PEEK_STATUS))
    }

    private fun peek(): Bundle =
        onMain { controller.sendCustomCommand(PEEK_NEXT, Bundle.EMPTY) }.get(10, TimeUnit.SECONDS).extras

    private fun playEpisode(episodeId: Long) {
        instrumentation.runOnMainSync {
            controller.setMediaItem(androidx.media3.common.MediaItem.Builder().setMediaId(episodeId.toString()).build())
            controller.prepare()
            controller.play()
        }
        // isPlaying, unlike the media item and playWhenReady, isn't set ahead by the controller: the
        // service has loaded the episode (its onSetMediaItems is done) and it plays.
        waitUntil(10_000) { onMain { controller.currentMediaItem?.mediaId == episodeId.toString() && controller.isPlaying } }
    }

    private fun skip(): Bundle =
        onMain { controller.sendCustomCommand(SKIP_EPISODE, Bundle.EMPTY) }.get(10, TimeUnit.SECONDS).extras

    private fun loadQueue(name: String?): SessionResult {
        val args = Bundle().apply { name?.let { putString(PlaybackService.ARG_QUEUE_NAME, it) } }
        return onMain { controller.sendCustomCommand(LOAD_QUEUE, args) }.get(10, TimeUnit.SECONDS)
    }

    private fun episodeId(title: String): Long = runBlocking {
        container.feedRepository.searchEpisodes(title).first().first { it.episode.title == title }.episode.id
    }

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
        val LOAD_QUEUE = SessionCommand(PlaybackService.ACTION_LOAD_QUEUE, Bundle.EMPTY)
        val SKIP_EPISODE = SessionCommand(PlaybackService.ACTION_SKIP_EPISODE, Bundle.EMPTY)
        val PEEK_NEXT = SessionCommand(PlaybackService.ACTION_PEEK_NEXT, Bundle.EMPTY)
    }
}
