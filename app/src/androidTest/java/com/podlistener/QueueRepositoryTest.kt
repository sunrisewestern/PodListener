package com.podlistener

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.podlistener.data.NextQueuedEpisode
import com.podlistener.data.QueueAddResult
import com.podlistener.data.SubscribeResult
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.data.db.EpisodeState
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
    fun eachQueueUsesItsOwnAddLocation() = runBlocking {
        val commute = queues.createQueue("Commute")
        // Leave inbox on "a" without ever playing it (position == 0): must NOT count as last playing.
        queues.add(commute, ids.getValue("a"))
        queues.add(commute, ids.getValue("b"))
        queues.add(commute, ids.getValue("c"))
        assertEquals(QueueLocation.AFTER_CURRENT, queues.addLocation(commute))

        // After current, but Commute isn't playing and nothing was played from it -> top.
        queues.addToQueue(commute, ids.getValue("d"), playingEpisodeId = null)
        assertEquals(listOf("d", "a", "b", "c"), order(commute))

        // "b" was the last one played from Commute -> "e" goes right after it.
        container.playbackPrefs.setLastEpisodeIdForQueue(commute, ids.getValue("b"))
        queues.addToQueue(commute, ids.getValue("e"), playingEpisodeId = null)
        assertEquals(listOf("d", "a", "b", "e", "c"), order(commute))

        // Commute set to bottom; Up next keeps its own (top).
        queues.setAddLocation(commute, QueueLocation.BOTTOM)
        queues.setAddLocation(DEFAULT_QUEUE_ID, QueueLocation.TOP)
        queues.remove(commute, ids.getValue("e"))
        queues.addToQueue(commute, ids.getValue("e"), playingEpisodeId = null)
        assertEquals(listOf("d", "a", "b", "c", "e"), order(commute))
        assertEquals(QueueLocation.TOP, queues.addLocation(DEFAULT_QUEUE_ID))

        // Carrying over the old app-wide setting sets every queue.
        queues.setAddLocationForAll(QueueLocation.AFTER_CURRENT)
        assertEquals(QueueLocation.AFTER_CURRENT, queues.addLocation(commute))
        assertEquals(QueueLocation.AFTER_CURRENT, queues.addLocation(DEFAULT_QUEUE_ID))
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

    private fun episode(guid: String) = runBlocking { container.feedRepository.getEpisode(ids.getValue(guid))!! }

    @Test
    fun putBackReturnsASkippedEpisodeToItsQueueWhereItWas() = runBlocking {
        val feeds = container.feedRepository
        val commute = queues.createQueue("Commute")
        listOf("a", "b", "c").forEach { queues.add(commute, ids.getValue(it)) }
        feeds.savePosition(ids.getValue("a"), 125_000, 600_000)
        // Skipped by mistake, as the player does it: played (position kept), then out of the queue.
        feeds.markPlayedByPlayer(ids.getValue("a"), 125_000, commute, keepPosition = true)
        queues.advanceAcrossQueues(commute, ids.getValue("a"))
        assertEquals(listOf("b", "c"), order(commute))
        assertEquals(EpisodeState.PLAYED, episode("a").state)
        assertEquals(125_000L, episode("a").position)

        val putBack = queues.putBack(ids.getValue("a"), nearEndMs = 30_000, playingEpisodeId = ids.getValue("b"))!!
        assertEquals(commute, putBack.queueId)
        assertEquals(125_000L, putBack.positionMs)
        // Next up after the one now playing, unplayed, at the old position.
        assertEquals(listOf("b", "a", "c"), order(commute))
        assertEquals(EpisodeState.UNPLAYED, episode("a").state)
        assertEquals(125_000L, episode("a").position)

        queues.undoPutBack(putBack)
        assertEquals(listOf("b", "c"), order(commute))
        assertEquals(EpisodeState.PLAYED, episode("a").state)
        assertEquals(125_000L, episode("a").position)
    }

    @Test
    fun markingPlayedKeepsThePositionAndUndoRestoresTheState() = runBlocking {
        val feeds = container.feedRepository
        feeds.savePosition(ids.getValue("a"), 125_000, 600_000)
        val stateBefore = episode("a").state

        val change = feeds.markPlayed(ids.getValue("a"))!!
        assertEquals(EpisodeState.PLAYED, episode("a").state)
        assertEquals(125_000L, episode("a").position)

        feeds.undoPlayed(change)
        assertEquals(stateBefore, episode("a").state)
        assertEquals(125_000L, episode("a").position)

        // Marking played the other way (podcast list swipe) keeps it too; marking unplayed starts over.
        feeds.setPlayed(ids.getValue("a"), true)
        assertEquals(125_000L, episode("a").position)
        feeds.setPlayed(ids.getValue("a"), false)
        assertEquals(EpisodeState.UNPLAYED, episode("a").state)
        assertEquals(0L, episode("a").position)
    }

    @Test
    fun skippingMarksPlayedButKeepsThePositionWhileFinishingResetsIt() = runBlocking {
        val feeds = container.feedRepository
        feeds.savePosition(ids.getValue("a"), 125_000, 600_000)
        feeds.savePosition(ids.getValue("b"), 598_000, 600_000)

        // Skip: the live position (a little past the saved one) becomes the saved one.
        feeds.markPlayedByPlayer(ids.getValue("a"), 130_000, queueId = null, keepPosition = true)
        assertEquals(EpisodeState.PLAYED, episode("a").state)
        assertEquals(130_000L, episode("a").position)
        assertEquals(130_000L, episode("a").playedAtPosition)

        // Finished: back to the start.
        feeds.markPlayedByPlayer(ids.getValue("b"), positionMs = 0, queueId = null)
        assertEquals(EpisodeState.PLAYED, episode("b").state)
        assertEquals(0L, episode("b").position)
    }

    @Test
    fun putBackOfAFinishedEpisodeStartsOverInTheFirstQueue() = runBlocking {
        val feeds = container.feedRepository
        queues.add(DEFAULT_QUEUE_ID, ids.getValue("a"))
        // Finished (10 s left of 10 min), never queued.
        feeds.savePosition(ids.getValue("d"), 590_000, 600_000)
        feeds.setPlayed(ids.getValue("d"), true)

        val putBack = queues.putBack(ids.getValue("d"), nearEndMs = 30_000, playingEpisodeId = null)!!
        assertEquals(DEFAULT_QUEUE_ID, putBack.queueId)
        assertEquals(0L, putBack.positionMs)
        assertEquals(listOf("d", "a"), order())
        assertEquals(EpisodeState.UNPLAYED, episode("d").state)
        assertEquals(0L, episode("d").position)
    }

    @Test
    fun putBackFallsBackToTheFirstQueueWhenItsQueueIsGone() = runBlocking {
        val feeds = container.feedRepository
        val commute = queues.createQueue("Commute")
        queues.add(commute, ids.getValue("b"))
        feeds.savePosition(ids.getValue("b"), 40_000, 600_000)
        feeds.setPlayed(ids.getValue("b"), true)
        queues.deleteQueue(commute)

        val putBack = queues.putBack(ids.getValue("b"), nearEndMs = 30_000, playingEpisodeId = null)!!
        assertEquals(DEFAULT_QUEUE_ID, putBack.queueId)
        assertEquals(listOf("b"), order())
        assertEquals(40_000L, episode("b").position)
    }

    @Test
    fun playingOrQueueingAPlayedEpisodeMakesItUnplayed() = runBlocking {
        val feeds = container.feedRepository
        feeds.setPlayed(ids.getValue("a"), true)
        feeds.onPlaybackStarted(ids.getValue("a"))
        assertEquals(EpisodeState.UNPLAYED, episode("a").state)

        feeds.setPlayed(ids.getValue("b"), true)
        queues.addToQueue(DEFAULT_QUEUE_ID, ids.getValue("b"))
        assertEquals(EpisodeState.UNPLAYED, episode("b").state)

        feeds.setPlayed(ids.getValue("c"), true)
        queues.addNext(DEFAULT_QUEUE_ID, ids.getValue("c"), currentEpisodeId = null)
        assertEquals(EpisodeState.UNPLAYED, episode("c").state)

        // Restoring a queue (backup) keeps played episodes played.
        feeds.setPlayed(ids.getValue("d"), true)
        queues.appendAll(DEFAULT_QUEUE_ID, listOf(ids.getValue("d")))
        assertEquals(EpisodeState.PLAYED, episode("d").state)
    }
}
