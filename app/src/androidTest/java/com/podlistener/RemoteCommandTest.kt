package com.podlistener

import android.net.Uri
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.podlistener.data.SubscribeResult
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.playback.PlaybackController
import com.podlistener.sync.PhoneNowPlaying
import com.podlistener.sync.RemoteCodec
import com.podlistener.sync.RemoteCommand
import com.podlistener.sync.RemoteCommandType
import com.podlistener.sync.RemoteStatus
import com.podlistener.wear.RemoteCommandHandler
import com.podlistener.wear.WearLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.Collections

/** The watch's remote control on the phone: commands go to the real playback service. */
@RunWith(AndroidJUnit4::class)
class RemoteCommandTest {
    // An activity in front, as when the user has PodListener open (Android then allows playback to start).
    @get:Rule val compose = createComposeRule()

    private val fetcher = FakeFeedFetcher()
    private val nowPlaying: MutableList<PhoneNowPlaying> = Collections.synchronizedList(mutableListOf())
    private val link = object : WearLink {
        override suspend fun putSnapshot(bytes: ByteArray) = Unit
        override suspend fun putNowPlaying(bytes: ByteArray) {
            nowPlaying += RemoteCodec.decodeNowPlaying(bytes)
        }
        override suspend fun pauseWatch() = Unit
    }
    private lateinit var container: AppContainer
    private lateinit var handler: RemoteCommandHandler
    private lateinit var controller: PlaybackController
    private val blocked = MutableStateFlow(0L)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var ids: List<Long>
    private lateinit var epoch: String

    @Before
    fun setUp() {
        container = installTestContainer(fetcher, wearLink = link)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val audio = TestAudio.writeSilentWav(File(context.cacheDir, "remote-episode.wav"), seconds = 30)
        fetcher.feeds[FakeFeedFetcher.URL] = FakeFeedFetcher.rssWithMedia(
            "Remote Cast",
            Triple("one", "First", Uri.fromFile(audio).toString()),
            Triple("two", "Second", Uri.fromFile(audio).toString()),
        )
        compose.setContent { Text("PodListener") }
        runBlocking {
            val feedId = (container.feedRepository.subscribe(FakeFeedFetcher.URL) as SubscribeResult.Subscribed).feedId
            ids = container.database.episodeDao().getForFeed(feedId).sortedBy { it.title }.map { it.id }
            ids.forEach { container.queueRepository.add(DEFAULT_QUEUE_ID, it) }
            epoch = container.database.syncMetaDao().get()!!.libraryEpoch
        }
        controller = PlaybackController(context.applicationContext)
        handler = RemoteCommandHandler(
            context.applicationContext, container.database, container.playbackPrefs, controller, blocked, scope,
            startCheckMs = 1_500,
        )
    }

    @After
    fun tearDown() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            controller.stop()
            controller.disconnect()
            container.playback.stop()
        }
        Thread.sleep(500)
        scope.cancel()
        container.database.close()
    }

    private fun send(type: RemoteCommandType, episodeId: Long? = null, libraryEpoch: String = epoch) = runBlocking {
        handler.handle(RemoteCommand(type, libraryEpoch, episodeId = episodeId, queueId = DEFAULT_QUEUE_ID))
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 8_000
        while (!condition()) {
            if (System.currentTimeMillis() > until) throw AssertionError("Timed out waiting for $what")
            Thread.sleep(100)
        }
    }

    @Test
    fun aCommandFromAnotherLibraryIsRefused() {
        assertEquals(RemoteStatus.EPOCH_MISMATCH, send(RemoteCommandType.PLAY, libraryEpoch = "other").status)
    }

    @Test
    fun playEpisodeAndTogglePublishNowPlaying() {
        assertEquals(RemoteStatus.OK, send(RemoteCommandType.PLAY_EPISODE, episodeId = ids[1]).status)
        waitFor("playing on the phone") { nowPlaying.any { it.isPlaying && it.episodeId == ids[1] } }
        val playing = nowPlaying.last { it.isPlaying }
        assertEquals("Second", playing.title)
        assertEquals("Remote Cast", playing.podcastTitle)
        assertEquals(epoch, playing.libraryEpoch)
        assertTrue(playing.playbackStartedAt > 0)

        assertEquals(RemoteStatus.OK, send(RemoteCommandType.TOGGLE).status)
        waitFor("paused") { nowPlaying.last().let { !it.isPlaying && it.episodeId == ids[1] } }
    }

    @Test
    fun playWithNothingLoadedStartsTheTopOfTheQueue() {
        assertEquals(RemoteStatus.OK, send(RemoteCommandType.PLAY).status)
        waitFor("playing the first queued episode") { nowPlaying.any { it.isPlaying && it.episodeId == ids[0] } }
    }

    @Test
    fun blockedBackgroundStartAsksForThePhone() {
        // Pretend Android refused to start the service in the foreground right after the command.
        scope.launch {
            delay(200)
            blocked.value = System.currentTimeMillis()
        }
        val result = send(RemoteCommandType.PLAY_EPISODE, episodeId = ids[0])
        assertEquals(RemoteStatus.NEEDS_PHONE, result.status)
    }

    @Test
    fun nothingQueuedAndNothingLoaded() {
        runBlocking { ids.forEach { container.queueRepository.remove(DEFAULT_QUEUE_ID, it) } }
        assertEquals(RemoteStatus.NOTHING_TO_PLAY, send(RemoteCommandType.PLAY).status)
        assertEquals(RemoteStatus.NOTHING_TO_PLAY, send(RemoteCommandType.PLAY_EPISODE, episodeId = 999_999).status)
    }

    @Test
    fun volumeCommandReturnsCurrentStreamRange() = runBlocking {
        val result = handler.handle(RemoteCommand(RemoteCommandType.VOLUME, epoch, direction = 0))
        assertEquals(RemoteStatus.OK, result.status)
        assertTrue(result.volume != null && result.volumeMin != null && result.volumeMax != null)
        assertTrue(result.volumeMax!! > result.volumeMin!!)
        assertTrue(result.volume!! in result.volumeMin!!..result.volumeMax!!)
    }
}
