package com.podlistener.ui.queue

import com.podlistener.data.db.EpisodeState
import com.podlistener.ui.common.ListEpisode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QueueTimeLeftTest {

    private fun episode(minutes: Int, heardMinutes: Int = 0) = ListEpisode(
        id = 1,
        title = "",
        feedTitle = "",
        imageUrl = null,
        date = "",
        duration = "",
        positionMs = heardMinutes * 60_000L,
        durationMs = minutes * 60_000L,
        state = EpisodeState.UNPLAYED,
    )

    @Test
    fun addsUpWhatIsLeftToHear() {
        assertEquals("2 h 15 min left", queueTimeLeft(listOf(episode(90), episode(60, heardMinutes = 15))))
        assertEquals("2 h left", queueTimeLeft(listOf(episode(120))))
        assertEquals("45 min left", queueTimeLeft(listOf(episode(45))))
        assertEquals("Under 1 min left", queueTimeLeft(listOf(episode(30, heardMinutes = 30))))
        // A position past the announced end takes nothing off the others.
        assertEquals("30 min left", queueTimeLeft(listOf(episode(30), episode(10, heardMinutes = 25))))
    }

    @Test
    fun saysAtLeastWhenSomeLengthsAreUnknown() {
        assertEquals("At least 30 min left", queueTimeLeft(listOf(episode(30), episode(0))))
        assertNull(queueTimeLeft(listOf(episode(0))))
        assertNull(queueTimeLeft(listOf(episode(0), episode(30, heardMinutes = 30))))
        assertNull(queueTimeLeft(emptyList()))
    }
}
