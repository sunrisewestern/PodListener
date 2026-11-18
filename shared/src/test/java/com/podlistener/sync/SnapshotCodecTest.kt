package com.podlistener.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

class SnapshotCodecTest {
    private val episode = SyncEpisode(
        id = 7, title = "Ep 7", podcastTitle = "Show", mediaUrl = "https://example.com/7.mp3",
        duration = 3_600_000, position = 60_000, lastPlayed = 1000, state = SyncEpisodeState.UNPLAYED,
        speed = 1.5f, skipIntroSeconds = 10,
    )
    private val snapshot = WearSnapshot(
        libraryEpoch = "abc",
        generatedAt = 123,
        activeQueueId = 2,
        activeQueueUpdatedAt = 99,
        settings = SyncSettings(defaultSpeed = 1.25f, removeFinishedFromQueue = false),
        queues = listOf(
            SyncQueue(1, "Up next", items = listOf(SyncQueueItem(7, addedAt = 5))),
            SyncQueue(2, "Commute", sortIndex = 1, reorderedAt = 8),
        ),
        episodes = listOf(episode),
        nowPlayingEpisodeId = 7,
    )

    @Test
    fun roundTrip() {
        assertEquals(snapshot, SnapshotCodec.decode(SnapshotCodec.encode(snapshot)))
    }

    @Test
    fun unknownFieldsAndMissingOptionalFieldsAreFine() {
        val text = """
            {"libraryEpoch":"e","generatedAt":1,"activeQueueId":1,"futureField":{"x":1},
             "episodes":[{"id":1,"title":"t","podcastTitle":"p","mediaUrl":"u","alsoNew":true}]}
        """.trimIndent()
        val bytes = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(text.toByteArray()) } }
        val decoded = SnapshotCodec.decode(bytes.toByteArray())
        assertEquals("e", decoded.libraryEpoch)
        assertEquals(SyncEpisodeState.UNPLAYED, decoded.episodes.single().state)
        assertEquals(SyncSettings(), decoded.settings)
    }

    @Test
    fun withoutProgressIgnoresOnlyPositionsAndTime() {
        val moved = snapshot.copy(generatedAt = 999, episodes = listOf(episode.copy(position = 90_000, lastPlayed = 2000)))
        assertEquals(snapshot.withoutProgress(), moved.withoutProgress())
        val played = snapshot.copy(episodes = listOf(episode.copy(state = SyncEpisodeState.PLAYED)))
        assertNotEquals(snapshot.withoutProgress(), played.withoutProgress())
    }
}
