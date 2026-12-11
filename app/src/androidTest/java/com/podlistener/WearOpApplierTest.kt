package com.podlistener

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.podlistener.data.QueueRepository
import com.podlistener.data.SubscribeResult
import com.podlistener.data.db.AppDatabase.Companion.DEFAULT_QUEUE_ID
import com.podlistener.data.db.EpisodeState
import com.podlistener.sync.OpsBatch
import com.podlistener.sync.OpsStatus
import com.podlistener.sync.WatchOp
import com.podlistener.sync.WatchOpType
import com.podlistener.wear.WearOpApplier
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The phone applying the watch's edits. */
@RunWith(AndroidJUnit4::class)
class WearOpApplierTest {
    private val fetcher = FakeFeedFetcher()
    private lateinit var container: AppContainer
    private lateinit var queues: QueueRepository
    private lateinit var applier: WearOpApplier
    private lateinit var ids: Map<String, Long>
    private lateinit var epoch: String
    private var clock = 1_000L
    private val deleted = mutableListOf<Long>()
    private var n = 0

    @Before
    fun setUp() = runBlocking {
        container = installTestContainer(fetcher)
        fetcher.feeds[FakeFeedFetcher.URL] = FakeFeedFetcher.rss("Show", "c" to "C", "b" to "B", "a" to "A")
        val feedId = (container.feedRepository.subscribe(FakeFeedFetcher.URL) as SubscribeResult.Subscribed).feedId
        ids = container.database.episodeDao().getForFeed(feedId).associate { it.guid to it.id }
        queues = QueueRepository(container.database, now = { clock })
        listOf("a", "b", "c").forEach { queues.add(DEFAULT_QUEUE_ID, ids.getValue(it)) }
        epoch = container.database.syncMetaDao().get()!!.libraryEpoch
        applier = WearOpApplier(
            container.database, queues, container.playbackPrefs, settings = { container.settings.current },
            deleteDownload = { deleted += it }, now = { clock },
        )
    }

    @After
    fun tearDown() = container.database.close()

    private fun op(type: WatchOpType, at: Long, guid: String? = null, queueId: Long? = DEFAULT_QUEUE_ID, position: Long? = null) =
        WatchOp("op${n++}", type, epoch, at, episodeId = guid?.let { ids.getValue(it) }, queueId = queueId, positionMs = position)

    private fun apply(vararg ops: WatchOp) = runBlocking { applier.apply(OpsBatch(ops.toList())) }
    private fun episode(guid: String) = runBlocking { container.feedRepository.getEpisode(ids.getValue(guid))!! }
    private fun order() = runBlocking { container.database.queueDao().episodeIds(DEFAULT_QUEUE_ID).map { id -> ids.entries.first { it.value == id }.key } }

    @Test
    fun positionAndPlayedFromTheWatch() {
        val result = apply(op(WatchOpType.SET_POSITION, 5_000, "a", position = 42_000), op(WatchOpType.MARK_PLAYED, 6_000, "b"))
        assertEquals(OpsStatus.OK, result.status)
        assertEquals(2, result.done.size)
        assertEquals(42_000L, episode("a").position)
        assertEquals(5_000L, episode("a").lastPlayed)
        assertEquals(EpisodeState.PLAYED, episode("b").state)
        assertEquals(listOf("a", "c"), order()) // finished: out of the queue it played from
        assertEquals(listOf(ids.getValue("b")), deleted) // and its phone download deleted
    }

    @Test
    fun markedPlayedOnTheWatchKeepsItsPosition() {
        apply(op(WatchOpType.MARK_PLAYED, 6_000, "b", position = 75_000))
        assertEquals(EpisodeState.PLAYED, episode("b").state)
        assertEquals(75_000L, episode("b").position)
        assertEquals(75_000L, episode("b").playedAtPosition) // "Put back" resumes there
    }

    @Test
    fun olderEditsLoseToNewerPhoneChanges() = runBlocking {
        container.feedRepository.savePosition(ids.getValue("a"), 90_000, 0) // the phone, just now (real clock)
        apply(op(WatchOpType.SET_POSITION, 5_000, "a", position = 1_000))
        assertEquals(90_000L, episode("a").position)
        // Re-added to the queue after the watch removed it: stays.
        clock = 10_000
        queues.remove(DEFAULT_QUEUE_ID, ids.getValue("c"))
        queues.add(DEFAULT_QUEUE_ID, ids.getValue("c"))
        apply(op(WatchOpType.REMOVE_FROM_QUEUE, 8_000, "c"))
        assertTrue("c" in order())
    }

    @Test
    fun aResentBatchIsAppliedOnce() {
        val move = op(WatchOpType.MOVE_TO_TOP, 5_000, "c")
        apply(move)
        assertEquals(listOf("c", "a", "b"), order())
        clock = 6_000
        runBlocking { queues.moveToBottom(DEFAULT_QUEUE_ID, ids.getValue("c")) }
        val again = apply(move) // the reply was lost, so the watch sends it again
        assertEquals(listOf(move.opId), again.done)
        assertEquals(listOf("a", "b", "c"), order())
    }

    @Test
    fun twoMovesInOneBatchBothApply() {
        clock = 50_000 // the phone applies them later than they were made
        apply(op(WatchOpType.MOVE_TO_TOP, 5_000, "b"), op(WatchOpType.MOVE_TO_TOP, 6_000, "c"))
        assertEquals(listOf("c", "b", "a"), order())
    }

    @Test
    fun activeQueueSwitchFromTheWatch() = runBlocking {
        val commute = queues.createQueue("Commute")
        apply(op(WatchOpType.SET_ACTIVE_QUEUE, 5_000, queueId = commute))
        assertEquals(commute, container.playbackPrefs.activeQueueId)
        container.playbackPrefs.setActiveQueue(DEFAULT_QUEUE_ID, 9_000)
        apply(op(WatchOpType.SET_ACTIVE_QUEUE, 7_000, queueId = commute)) // older than the phone's switch
        assertEquals(DEFAULT_QUEUE_ID, container.playbackPrefs.activeQueueId)
    }

    @Test
    fun editsFromAnotherLibraryAreRefused() {
        val result = apply(op(WatchOpType.MARK_PLAYED, 5_000, "a").copy(libraryEpoch = "old"))
        assertEquals(OpsStatus.EPOCH_MISMATCH, result.status)
        assertEquals(EpisodeState.UNPLAYED, episode("a").state)
    }
}
