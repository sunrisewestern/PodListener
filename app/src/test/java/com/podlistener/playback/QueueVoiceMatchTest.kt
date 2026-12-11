package com.podlistener.playback

import com.podlistener.playback.QueueVoiceMatch.NamedQueue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QueueVoiceMatchTest {
    private val queues = listOf(
        NamedQueue(1, "Up next"),
        NamedQueue(2, "Commute"),
        NamedQueue(3, "Morning queue"),
        NamedQueue(4, "Drive home"),
        NamedQueue(5, "Drive to work"),
    )

    private fun pick(spoken: String?) = QueueVoiceMatch.pick(spoken, queues, activeId = 2)

    @Test fun noNameMeansTheActiveQueue() {
        for (spoken in listOf(null, "", "my queue", "the queue", "queue on PodListener", "My Queue please",
            "my queue from the top", "my queue again")) {
            assertEquals(spoken, 2L, pick(spoken))
        }
    }

    @Test fun queueByNameInAnyCase() {
        assertEquals(1L, pick("up next"))
        assertEquals(1L, pick("my Up Next queue"))
        assertEquals(2L, pick("COMMUTE"))
        assertEquals(2L, pick("the commute queue"))
        assertEquals(2L, pick("queue called commute"))
    }

    @Test fun genericWordsInTheQueueNameDontMatter() {
        assertEquals(3L, pick("morning"))
        assertEquals(3L, pick("my morning queue"))
    }

    @Test fun partOfANameOnlyWhenItFitsOneQueue() {
        assertEquals(4L, pick("home"))
        assertEquals(5L, pick("work queue"))
        // "drive" is in two queue names.
        assertNull(pick("drive"))
    }

    @Test fun unknownNameIsNoQueue() {
        assertNull(pick("gardening"))
        assertNull(pick("comm"))
        // More than a queue's name is not that queue.
        assertNull(pick("highway talk commute"))
        assertNull(pick("work from home"))
    }
}
