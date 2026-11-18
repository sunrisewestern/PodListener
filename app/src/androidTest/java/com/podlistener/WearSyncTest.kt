package com.podlistener

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.podlistener.data.QueueRepository
import com.podlistener.data.SubscribeResult
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.sync.SnapshotCodec
import com.podlistener.sync.SyncEpisodeState
import com.podlistener.sync.WearSnapshot
import com.podlistener.wear.WearSyncPublisher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Phone side of the watch sync: merge timestamps (schema v7) and the snapshot the watch gets. */
@RunWith(AndroidJUnit4::class)
class WearSyncTest {

    private val fetcher = FakeFeedFetcher()
    private lateinit var container: AppContainer
    private lateinit var ids: Map<String, Long>
    private var clock = 1_000L
    private lateinit var queues: QueueRepository

    @Before
    fun setUp() = runBlocking {
        container = installTestContainer(fetcher)
        fetcher.feeds[FakeFeedFetcher.URL] = FakeFeedFetcher.rss("Show", "c" to "C", "b" to "B", "a" to "A")
        val feedId = (container.feedRepository.subscribe(FakeFeedFetcher.URL) as SubscribeResult.Subscribed).feedId
        ids = container.database.episodeDao().getForFeed(feedId).associate { it.guid to it.id }
        queues = QueueRepository(container.database, now = { clock })
    }

    @After
    fun tearDown() = container.database.close()

    private fun publisher() = WearSyncPublisher(
        container.database, container.playbackPrefs, container.settings.values, sink = {}, now = { clock },
        debounceMs = 0,
    )

    private fun items(queueId: Long = DEFAULT_QUEUE_ID) = runBlocking { container.database.queueDao().items(queueId) }

    @Test
    fun queueEditsKeepWhenEachEpisodeWasAdded() = runBlocking {
        queues.add(DEFAULT_QUEUE_ID, ids.getValue("a"))
        clock = 2_000
        queues.add(DEFAULT_QUEUE_ID, ids.getValue("b"))
        clock = 3_000
        queues.add(DEFAULT_QUEUE_ID, ids.getValue("c"))
        assertEquals(0L, container.database.queueDao().getQueue(DEFAULT_QUEUE_ID)!!.reorderedAt) // only appends

        clock = 4_000
        queues.moveToTop(DEFAULT_QUEUE_ID, ids.getValue("c"))
        assertEquals(listOf("c" to 3_000L, "a" to 1_000L, "b" to 2_000L), items().map { guid(it.episodeId) to it.addedAt })
        assertEquals(4_000L, container.database.queueDao().getQueue(DEFAULT_QUEUE_ID)!!.reorderedAt)

        clock = 5_000
        queues.remove(DEFAULT_QUEUE_ID, ids.getValue("a")) // a removal isn't a reorder
        assertEquals(4_000L, container.database.queueDao().getQueue(DEFAULT_QUEUE_ID)!!.reorderedAt)
        queues.add(DEFAULT_QUEUE_ID, ids.getValue("a")) // re-added: new addedAt
        assertEquals(5_000L, items().first { it.episodeId == ids.getValue("a") }.addedAt)
    }

    @Test
    fun markingPlayedRecordsWhen() = runBlocking {
        container.feedRepository.setPlayed(ids.getValue("a"), true)
        val episode = container.feedRepository.getEpisode(ids.getValue("a"))!!
        assertTrue(episode.stateUpdatedAt > 0)
    }

    @Test
    fun snapshotHasQueuesEpisodesAndSettings() = runBlocking {
        val commute = queues.createQueue("Commute")
        queues.add(DEFAULT_QUEUE_ID, ids.getValue("a"))
        queues.add(DEFAULT_QUEUE_ID, ids.getValue("b"))
        queues.add(commute, ids.getValue("b"))
        container.playbackPrefs.setActiveQueue(commute, at = 777)
        container.playbackPrefs.lastEpisodeId = ids.getValue("c") // played from the inbox, in no queue
        container.feedRepository.savePosition(ids.getValue("a"), 42_000, 0)

        val snapshot = roundTrip(publisher().snapshots().first())
        assertEquals(commute, snapshot.activeQueueId)
        assertEquals(777L, snapshot.activeQueueUpdatedAt)
        assertEquals(listOf("Up next" to listOf("a", "b"), "Commute" to listOf("b")),
            snapshot.queues.map { q -> q.name to q.items.map { guid(it.episodeId) } })
        assertEquals(setOf("a", "b", "c"), snapshot.episodes.map { guid(it.id) }.toSet())
        assertEquals(ids.getValue("c"), snapshot.nowPlayingEpisodeId)
        val a = snapshot.episodes.first { it.id == ids.getValue("a") }
        assertEquals("Show", a.podcastTitle)
        assertEquals(42_000L, a.position)
        assertEquals(SyncEpisodeState.UNPLAYED, a.state)
        assertEquals(container.settings.current.removeFinishedFromQueue, snapshot.settings.removeFinishedFromQueue)
    }

    @Test
    fun clearingTheLibraryStartsANewEpoch() = runBlocking {
        val before = publisher().snapshots().first().libraryEpoch
        container.clearLibrary()
        val after = publisher().snapshots().first()
        assertNotEquals(before, after.libraryEpoch)
        assertTrue(after.episodes.isEmpty())
        assertNull(after.nowPlayingEpisodeId)
    }

    @Test
    fun publishesOnlyChangedContentWithIncreasingSeq() = runBlocking {
        val sent = mutableListOf<WearSnapshot>()
        val publisher = WearSyncPublisher(
            container.database, container.playbackPrefs, container.settings.values,
            sink = { sent += SnapshotCodec.decode(it) }, now = { clock }, debounceMs = 0, progressIntervalMs = 0,
        )
        queues.add(DEFAULT_QUEUE_ID, ids.getValue("a"))
        publisher.publishThrottled(publisher.snapshots().first())
        clock = 2_000
        publisher.publishThrottled(publisher.snapshots().first()) // same content, later time: skipped
        queues.add(DEFAULT_QUEUE_ID, ids.getValue("b"))
        publisher.publishThrottled(publisher.snapshots().first())
        assertEquals(listOf(1L, 2L), sent.map { it.seq })
        assertEquals(listOf(1, 2), sent.map { it.queues.first().items.size })

        // A restarted app (new publisher) remembers what it sent last.
        val again = WearSyncPublisher(
            container.database, container.playbackPrefs, container.settings.values,
            sink = { sent += SnapshotCodec.decode(it) }, now = { clock }, debounceMs = 0,
        )
        again.publishThrottled(again.snapshots().first())
        assertEquals(2, sent.size)
    }

    private fun roundTrip(s: WearSnapshot) = SnapshotCodec.decode(SnapshotCodec.encode(s))
    private fun guid(id: Long) = ids.entries.first { it.value == id }.key
}
