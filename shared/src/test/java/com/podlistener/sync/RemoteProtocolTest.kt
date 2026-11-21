package com.podlistener.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class RemoteProtocolTest {
    private val playing = PhoneNowPlaying(
        libraryEpoch = "e", episodeId = 3, title = "T", durationMs = 100_000, isPlaying = true,
        positionMs = 10_000, positionAt = 1_000, speed = 2f,
    )

    @Test
    fun extrapolatesWhilePlayingAtSpeed() {
        assertEquals(30_000L, playing.positionAt(11_000)) // 10 s at 2x
        assertEquals(100_000L, playing.positionAt(1_000_000)) // clamped to the duration
        assertEquals(10_000L, playing.positionAt(0)) // clocks out of step: never goes back
    }

    @Test
    fun pausedStaysPut() {
        assertEquals(10_000L, playing.copy(isPlaying = false).positionAt(50_000))
    }

    @Test
    fun roundTrips() {
        assertEquals(playing, RemoteCodec.decodeNowPlaying(RemoteCodec.encode(playing)))
        val command = RemoteCommand(RemoteCommandType.PLAY_EPISODE, "e", episodeId = 4, queueId = 2)
        assertEquals(command, RemoteCodec.decodeCommand(RemoteCodec.encode(command)))
        val result = RemoteResult(RemoteStatus.NEEDS_PHONE, "x")
        assertEquals(result, RemoteCodec.decodeResult(RemoteCodec.encode(result)))
        val volumeResult = RemoteResult(RemoteStatus.OK, phoneNow = 1234L, volume = 7, volumeMin = 0, volumeMax = 15)
        assertEquals(volumeResult, RemoteCodec.decodeResult(RemoteCodec.encode(volumeResult)))
    }
}
