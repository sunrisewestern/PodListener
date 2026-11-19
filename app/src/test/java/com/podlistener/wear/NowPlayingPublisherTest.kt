package com.podlistener.wear

import com.podlistener.sync.PhoneNowPlaying
import com.podlistener.sync.RemoteCodec
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NowPlayingPublisherTest {
    private val playing = PlayerState(
        episodeId = 7, title = "Ep", podcastTitle = "Show", artworkUrl = null, durationMs = 600_000,
        isPlaying = true, positionMs = 10_000, speed = 1f, queueId = 1,
    )

    private fun TestScope.publisher(sent: MutableList<PhoneNowPlaying>) = NowPlayingPublisher(
        backgroundScope,
        sink = { sent += RemoteCodec.decodeNowPlaying(it) },
        libraryEpoch = { "e" },
        mediaUrl = { "https://example.com/$it.mp3" },
        now = { testScheduler.currentTime },
        debounceMs = 300,
        heartbeatMs = 60_000,
    )

    @Test
    fun debouncesAndSendsTheLatest() = runTest {
        val sent = mutableListOf<PhoneNowPlaying>()
        val p = publisher(sent)
        p.update(playing.copy(isPlaying = false))
        p.update(playing)
        runCurrent()
        advanceTimeBy(301)
        assertEquals(1, sent.size)
        with(sent.single()) {
            assertEquals(true, isPlaying)
            assertEquals("https://example.com/7.mp3", mediaUrl)
            assertEquals(1L, queueId)
            assertEquals(300L, playbackStartedAt)
        }
    }

    @Test
    fun heartbeatWhilePlayingWithAdvancedPosition() = runTest {
        val sent = mutableListOf<PhoneNowPlaying>()
        val p = publisher(sent)
        p.update(playing)
        advanceTimeBy(301)
        advanceTimeBy(60_000)
        assertEquals(2, sent.size)
        assertEquals(70_300L, sent[1].positionMs) // 10 s + 60.3 s of playback
        assertEquals(sent[0].playbackStartedAt, sent[1].playbackStartedAt)
        // Paused: no more heartbeats.
        p.update(playing.copy(isPlaying = false, positionMs = 75_000))
        advanceTimeBy(301)
        advanceTimeBy(200_000)
        assertEquals(3, sent.size)
        assertEquals(0L, sent[2].playbackStartedAt)
    }

    @Test
    fun anUpdateThatOnlyConfirmsTheExpectedPositionIsSkipped() = runTest {
        val sent = mutableListOf<PhoneNowPlaying>()
        val p = publisher(sent)
        p.update(playing)
        advanceTimeBy(301)
        advanceTimeBy(5_000)
        p.update(playing.copy(positionMs = 15_300)) // where it should be by now
        advanceTimeBy(301)
        assertEquals(1, sent.size)
        p.update(playing.copy(positionMs = 120_000)) // a seek
        advanceTimeBy(301)
        assertEquals(2, sent.size)
        backgroundScope.cancel()
    }

    @Test
    fun eventsThatChangeNothingDontPostponeTheHeartbeat() = runTest {
        val sent = mutableListOf<PhoneNowPlaying>()
        val p = publisher(sent)
        p.update(playing)
        advanceTimeBy(301)
        // Confirming events every 20 s for two minutes.
        repeat(6) {
            advanceTimeBy(20_000)
            p.update(playing.copy(positionMs = playing.positionMs + testScheduler.currentTime - 300 + 300))
        }
        advanceTimeBy(1_000)
        assertEquals(3, sent.size) // the first publish + heartbeats at ~60 s and ~120 s
        backgroundScope.cancel()
    }
}
