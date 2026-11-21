package com.podlistener

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.podlistener.data.NextQueuedEpisode
import com.podlistener.data.QueueAddResult
import com.podlistener.data.SubscribeResult
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.data.db.EpisodeState
import com.podlistener.settings.NonPlayingQueueLocation
import com.podlistener.settings.QueueLocation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class QueueRepositoryTest {

    private val fetcher = FakeFeedFetcher()
    private lateinit var container: AppContainer
    private val queues get() = container.queueRepository
    private lateinit var ids: Map<String, Long>

    @Before
    fun setUp() = runBlocking {
        container = installTestContainer(fetcher)
        fetcher.feeds[FakeFeedFetcher.URL] =
            FakeFeedFetcher.rss("Q", "e" to "E", "d" to "D", "c" to "C", "b" to "B", "a" to "A")
        val feedId = (container.feedRepository.subscribe(FakeFeedFetcher.URL) as SubscribeResult.Subscribed).feedId
        ids = container.database.episodeDao().getForFeed(feedId).associate { it.guid to it.id }
    }

    @After
    fun tearDown() = container.database.close()

    private fun order(queueId: Long = DEFAULT_QUEUE_ID) = runBlocking {
        queues.observeQueue(queueId).first().map { it.episode.guid }
    }

    @Test
    fun defaultQueueExists() = runBlocking {
        val all = queues.observeQueues().first()
        assertEquals(listOf(DEFAULT_QUEUE_ID to "Up next"), all.map { it.id to it.name })
    }

    @Test
    fun addAppendsOnceAndLeavesInbox() = runBlocking {
        assertEquals(EpisodeState.NEW, container.feedRepository.getEpisode(ids.getValue("e"))!!.state)
        queues.add(DEFAULT_QUEUE_ID, ids.getValue("e"))
        queues.add(DEFAULT_QUEUE_ID, ids.getValue("a"))
        queues.add(DEFAULT_QUEUE_ID, ids.getValue("e")) // duplicate ignored
        assertEquals(listOf("e", "a"), order())
        assertEquals(EpisodeState.UNPLAYED, container.feedRepository.getEpisode(ids.getValue("e"))!!.state)
    }

    @Test
    fun playNextGoesAfterTheCurrentEpisode() = runBlocking {
        listOf("a", "b", "c").forEach { queues.add(DEFAULT_QUEUE_ID, ids.getValue(it)) }
        queues.addNext(DEFAULT_QUEUE_ID, ids.getValue("d"), currentEpisodeId = ids.getValue("a"))
        assertEquals(listOf("a", "d", "b", "c"), order())
        // Not playing anything from this queue: goes to the top. Already queued: moves.
        queues.addNext(DEFAULT_QUEUE_ID, ids.getValue("c"), currentEpisodeId = null)
        assertEquals(listOf("c", "a", "d", "b"), order())
    }

    @Test
    fun reorderAndMoves() = runBlocking {
        listOf("a", "b", "c").forEach { queues.add(DEFAULT_QUEUE_ID, ids.getValue(it)) }
        queues.reorder(DEFAULT_QUEUE_ID, listOf("c", "a", "b").map(ids::getValue))
        assertEquals(listOf("c", "a", "b"), order())
        queues.reorder(DEFAULT_QUEUE_ID, listOf("c", "a").map(ids::getValue)) // not a permutation: ignored
        assertEquals(listOf("c", "a", "b"), order())
        queues.moveToBottom(DEFAULT_QUEUE_ID, ids.getValue("c"))
        assertEquals(listOf("a", "b", "c"), order())
        queues.moveToTop(DEFAULT_QUEUE_ID, ids.getValue("b"))
        assertEquals(listOf("b", "a", "c"), order())
        queues.remove(DEFAULT_QUEUE_ID, ids.getValue("a"))
        assertEquals(listOf("b", "c"), order())
    }

    @Test
    fun advanceRemovesFinishedAndReturnsNext() = runBlocking {
        listOf("a", "b", "c").forEach { queues.add(DEFAULT_QUEUE_ID, ids.getValue(it)) }
        assertEquals(ids.getValue("c"), queues.advance(DEFAULT_QUEUE_ID, ids.getValue("b")))
        assertEquals(listOf("a", "c"), order())
        // Finished episode no longer queued: continue from the top.
        assertEquals(ids.getValue("a"), queues.advance(DEFAULT_QUEUE_ID, ids.getValue("e")))
        assertNull(queues.advance(DEFAULT_QUEUE_ID, ids.getValue("c")))
        assertEquals(listOf("a"), order())
    }

    @Test
    fun episodesCanBeInSeveralQueues() = runBlocking {
        val commute = queues.createQueue(" Commute ")
        queues.setMembership(commute, ids.getValue("a"), true)
        queues.setMembership(DEFAULT_QUEUE_ID, ids.getValue("a"), true)
        assertEquals(setOf(DEFAULT_QUEUE_ID, commute), queues.observeMembership(ids.getValue("a")).first().toSet())
        assertEquals("Commute", queues.observeQueues().first().single { it.id == commute }.name)
        assertEquals(listOf(1, 1), queues.observeQueuesWithCounts().first().map { it.size })

        queues.deleteQueue(commute)
        assertEquals(listOf(DEFAULT_QUEUE_ID), queues.observeMembership(ids.getValue("a")).first())
        assertTrue(queues.contains(DEFAULT_QUEUE_ID, ids.getValue("a")))
        assertFalse(queues.contains(DEFAULT_QUEUE_ID, ids.getValue("b")))
    }

    @Test(expected = IllegalArgumentException::class)
    fun defaultQueueCannotBeDeleted() = runBlocking { queues.deleteQueue(DEFAULT_QUEUE_ID) }

    @Test
    fun unsubscribingRemovesEpisodesFromQueues() = runBlocking {
        queues.add(DEFAULT_QUEUE_ID, ids.getValue("a"))
        val feedId = container.feedRepository.getEpisode(ids.getValue("a"))!!.feedId
        container.feedRepository.unsubscribe(feedId)
        assertEquals(emptyList<String>(), order())
    }

    @Test
    fun addToQueueRespectsLocationAndFallsBackToDefault() = runBlocking {
        listOf("a", "b", "c").forEach { queues.add(DEFAULT_QUEUE_ID, ids.getValue(it)) }
        queues.addToQueue(DEFAULT_QUEUE_ID, ids.getValue("d"), QueueLocation.AFTER_CURRENT, playingEpisodeId = ids.getValue("a"))
        assertEquals(listOf("a", "d", "b", "c"), order())

        queues.addToQueue(DEFAULT_QUEUE_ID, ids.getValue("e"), QueueLocation.TOP, playingEpisodeId = ids.getValue("a"))
        assertEquals(listOf("e", "a", "d", "b", "c"), order())

        queues.remove(DEFAULT_QUEUE_ID, ids.getValue("e"))
        queues.addToQueue(DEFAULT_QUEUE_ID, ids.getValue("e"), QueueLocation.BOTTOM, playingEpisodeId = ids.getValue("a"))
        assertEquals(listOf("a", "d", "b", "c", "e"), order())

        queues.remove(DEFAULT_QUEUE_ID, ids.getValue("e"))
        queues.addToQueue(DEFAULT_QUEUE_ID, ids.getValue("e"), QueueLocation.AFTER_CURRENT, playingEpisodeId = null)
        assertEquals(listOf("e", "a", "d", "b", "c"), order())

        // Nonexistent/deleted queue ID falls back to DEFAULT_QUEUE_ID.
        val temp = queues.createQueue("Temp")
        queues.deleteQueue(temp)
        queues.remove(DEFAULT_QUEUE_ID, ids.getValue("e"))
        queues.addToQueue(temp, ids.getValue("e"), QueueLocation.BOTTOM, playingEpisodeId = null)
        assertEquals(listOf("a", "d", "b", "c", "e"), order())
    }

    @Test
    fun ensureInQueueOnPlayMovesQueuedToTopAndAddsUnqueuedToFirstQueue() = runBlocking {
        val commute = queues.createQueue("Commute")
        queues.add(commute, ids.getValue("c"))
        queues.add(commute, ids.getValue("a"))
        queues.add(DEFAULT_QUEUE_ID, ids.getValue("b"))

        // With moveToTopIfQueued = false, existing order in Commute is preserved.
        assertFalse(queues.ensureInQueueOnPlay(ids.getValue("a"), moveToTopIfQueued = false))
        assertEquals(listOf("c", "a"), order(commute))
        assertEquals(listOf("b"), order(DEFAULT_QUEUE_ID))

        // Default (moveToTopIfQueued = true): already in Commute -> moves to top of Commute, not added to Up next.
        assertFalse(queues.ensureInQueueOnPlay(ids.getValue("a")))
        assertEquals(listOf("a", "c"), order(commute))
        assertEquals(listOf("b"), order(DEFAULT_QUEUE_ID))

        // Not in any queue (and still NEW in inbox): added to top of first queue (Up next) and leaves inbox.
        assertEquals(EpisodeState.NEW, container.feedRepository.getEpisode(ids.getValue("e"))!!.state)
        assertTrue(queues.ensureInQueueOnPlay(ids.getValue("e")))
        assertEquals(listOf("e", "b"), order(DEFAULT_QUEUE_ID))
        assertEquals(EpisodeState.UNPLAYED, container.feedRepository.getEpisode(ids.getValue("e"))!!.state)

        // When Commute is reordered to be the first queue, unqueued episodes go to the top of Commute.
        queues.reorderQueues(listOf(commute, DEFAULT_QUEUE_ID))
        assertTrue(queues.ensureInQueueOnPlay(ids.getValue("d")))
        assertEquals(listOf("d", "a", "c"), order(commute))
        assertEquals(listOf("e", "b"), order(DEFAULT_QUEUE_ID))
    }

    @Test
    fun addToNonPlayingQueueRespectsTopBottomAndAfterLastPlaying() = runBlocking {
        val commute = queues.createQueue("Commute")
        // Leave inbox on "a" without ever playing it (position == 0): must NOT count as last playing.
        queues.add(commute, ids.getValue("a"))
        queues.add(commute, ids.getValue("b"))
        queues.add(commute, ids.getValue("c"))

        // No episode played in Commute yet + AFTER_LAST_PLAYING -> falls back to top.
        queues.addToQueue(
            commute,
            ids.getValue("d"),
            location = QueueLocation.AFTER_CURRENT,
            playingEpisodeId = null,
            nonPlayingLocation = NonPlayingQueueLocation.AFTER_LAST_PLAYING,
        )
        assertEquals(listOf("d", "a", "b", "c"), order(commute))

        // Record "b" as the last playing episode in Commute -> "e" inserts right after "b".
        container.playbackPrefs.setLastEpisodeIdForQueue(commute, ids.getValue("b"))
        queues.addToQueue(
            commute,
            ids.getValue("e"),
            location = QueueLocation.AFTER_CURRENT,
            playingEpisodeId = null,
            nonPlayingLocation = NonPlayingQueueLocation.AFTER_LAST_PLAYING,
        )
        assertEquals(listOf("d", "a", "b", "e", "c"), order(commute))

        // NonPlayingQueueLocation.BOTTOM puts it at the end when nothing is playing.
        queues.remove(commute, ids.getValue("e"))
        queues.addToQueue(
            commute,
            ids.getValue("e"),
            location = QueueLocation.AFTER_CURRENT,
            playingEpisodeId = null,
            nonPlayingLocation = NonPlayingQueueLocation.BOTTOM,
        )
        assertEquals(listOf("d", "a", "b", "c", "e"), order(commute))

        // NonPlayingQueueLocation.TOP puts it at index 0 when nothing is playing.
        queues.remove(commute, ids.getValue("e"))
        queues.addToQueue(
            commute,
            ids.getValue("e"),
            location = QueueLocation.AFTER_CURRENT,
            playingEpisodeId = null,
            nonPlayingLocation = NonPlayingQueueLocation.TOP,
        )
        assertEquals(listOf("e", "d", "a", "b", "c"), order(commute))
    }

    @Test
    fun addToQueueMovesAcrossQueuesAndReportsResult() = runBlocking {
        val commute = queues.createQueue("Commute")
        val focus = queues.createQueue("Focus")

        assertEquals(QueueAddResult.ADDED, queues.addToQueue(DEFAULT_QUEUE_ID, ids.getValue("a")))
        assertEquals(listOf("a"), order(DEFAULT_QUEUE_ID))

        assertEquals(QueueAddResult.ALREADY_IN_QUEUE, queues.addToQueue(DEFAULT_QUEUE_ID, ids.getValue("a")))
        assertEquals(listOf("a"), order(DEFAULT_QUEUE_ID))

        assertEquals(QueueAddResult.MOVED, queues.addToQueue(commute, ids.getValue("a")))
        assertEquals(emptyList<String>(), order(DEFAULT_QUEUE_ID))
        assertEquals(listOf("a"), order(commute))

        assertEquals(QueueAddResult.MOVED, queues.addToQueue(focus, ids.getValue("a")))
        assertEquals(emptyList<String>(), order(commute))
        assertEquals(listOf("a"), order(focus))
    }

    @Test
    fun advanceAcrossQueuesContinuesToNextNonEmptyQueueInOrder() = runBlocking {
        val commute = queues.createQueue("Commute")
        val focus = queues.createQueue("Focus")
        // Reorder queues so Focus precedes Commute: [Up next (default), Focus, Commute].
        queues.reorderQueues(listOf(DEFAULT_QUEUE_ID, focus, commute))

        queues.add(DEFAULT_QUEUE_ID, ids.getValue("a"))
        // Leave Focus empty? No: test empty skipped between Default and Commute first.
        queues.add(commute, ids.getValue("c"))
        queues.add(commute, ids.getValue("d"))
        // Also put "a" in commute to ensure finished episode is removed from all queues and deduplicated.
        queues.setMembership(commute, ids.getValue("a"), true)
        queues.reorder(commute, listOf(ids.getValue("a"), ids.getValue("c"), ids.getValue("d")))

        // Default ("a") finishes -> Focus is empty -> jumps to Commute's first un-finished episode ("c").
        assertEquals(
            NextQueuedEpisode(commute, ids.getValue("c")),
            queues.advanceAcrossQueues(DEFAULT_QUEUE_ID, ids.getValue("a")),
        )
        assertEquals(emptyList<String>(), order(DEFAULT_QUEUE_ID))
        assertEquals(listOf("c", "d"), order(commute))

        // Add "e" to Focus (which is before Commute in order) and advance through Commute.
        queues.add(focus, ids.getValue("e"))
        assertEquals(
            NextQueuedEpisode(commute, ids.getValue("d")),
            queues.advanceAcrossQueues(commute, ids.getValue("c")),
        )
        // Commute ("d") is the last queue -> finishes without wrapping back to Focus.
        assertNull(queues.advanceAcrossQueues(commute, ids.getValue("d")))
        assertEquals(emptyList<String>(), order(commute))
        assertEquals(listOf("e"), order(focus))
    }
}
