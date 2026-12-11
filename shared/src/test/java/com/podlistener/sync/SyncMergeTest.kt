package com.podlistener.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncMergeTest {
    private val unplayed = ListenState(SyncEpisodeState.UNPLAYED, positionMs = 1_000, lastPlayed = 100, stateUpdatedAt = 0)

    @Test
    fun newerPositionWinsOlderLoses() {
        assertEquals(unplayed.copy(positionMs = 5_000, lastPlayed = 200), SyncMerge.setPosition(unplayed, 5_000, at = 200))
        assertNull(SyncMerge.setPosition(unplayed, 5_000, at = 100))
        assertNull(SyncMerge.setPosition(unplayed, 5_000, at = 50))
    }

    @Test
    fun positionAfterMarkedPlayedMakesItUnplayedButNotBefore() {
        val played = unplayed.copy(state = SyncEpisodeState.PLAYED, positionMs = 0, stateUpdatedAt = 300)
        assertNull(SyncMerge.setPosition(played, 5_000, at = 250)) // listened before it was marked played
        val again = SyncMerge.setPosition(played, 5_000, at = 400)!!
        assertEquals(SyncEpisodeState.UNPLAYED, again.state)
        assertEquals(400L, again.stateUpdatedAt)
    }

    @Test
    fun positionTakesItOutOfTheInbox() {
        val new = unplayed.copy(state = SyncEpisodeState.NEW)
        assertEquals(SyncEpisodeState.UNPLAYED, SyncMerge.setPosition(new, 10, at = 200)!!.state)
    }

    @Test
    fun markPlayedLosesToNewerListeningOrUnmarking() {
        assertEquals(SyncEpisodeState.PLAYED, SyncMerge.markPlayed(unplayed, at = 200)!!.state)
        assertEquals(0L, SyncMerge.markPlayed(unplayed, at = 200)!!.positionMs)
        assertNull(SyncMerge.markPlayed(unplayed.copy(lastPlayed = 500), at = 200)) // listened on the phone since
        assertNull(SyncMerge.markPlayed(unplayed.copy(stateUpdatedAt = 500), at = 200)) // marked unplayed since
    }

    @Test
    fun markPlayedByHandKeepsThePosition() {
        val marked = SyncMerge.markPlayed(unplayed, at = 200, keptPositionMs = 75_000)!!
        assertEquals(SyncEpisodeState.PLAYED, marked.state)
        assertEquals(75_000L, marked.positionMs)
        assertNull(SyncMerge.markPlayed(unplayed.copy(lastPlayed = 500), at = 200, keptPositionMs = 75_000))
    }

    @Test
    fun queueRules() {
        assertTrue(SyncMerge.removeFromQueue(addedAt = 100, at = 200))
        assertFalse(SyncMerge.removeFromQueue(addedAt = 300, at = 200)) // re-added after
        assertFalse(SyncMerge.removeFromQueue(addedAt = null, at = 200)) // not there any more
        assertTrue(SyncMerge.moveToTop(inQueue = true, reorderedAt = 100, at = 200))
        assertFalse(SyncMerge.moveToTop(inQueue = true, reorderedAt = 300, at = 200))
        assertFalse(SyncMerge.moveToTop(inQueue = false, reorderedAt = 0, at = 200))
        assertTrue(SyncMerge.setActiveQueue(queueExists = true, currentUpdatedAt = 100, at = 200))
        assertFalse(SyncMerge.setActiveQueue(queueExists = true, currentUpdatedAt = 300, at = 200))
        assertFalse(SyncMerge.setActiveQueue(queueExists = false, currentUpdatedAt = 0, at = 200))
    }

    @Test
    fun opsRoundTrip() {
        val op = WatchOp("id", WatchOpType.MARK_PLAYED, "e", 5, episodeId = 3, queueId = 1)
        assertEquals(op, OpsCodec.decodeOp(OpsCodec.encode(op)))
        val batch = OpsBatch(listOf(op))
        assertEquals(batch, OpsCodec.decodeBatch(OpsCodec.encode(batch)))
        val result = OpsResult(OpsStatus.OK, listOf("id"), 9)
        assertEquals(result, OpsCodec.decodeResult(OpsCodec.encode(result)))
    }
}
