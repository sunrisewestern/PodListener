package com.podlistener.wear

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.podlistener.sync.WatchOpType
import com.podlistener.wear.data.WatchRepository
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
class WatchRepositoryTest {
    private lateinit var container: WatchContainer
    private var clock = 5_000L
    private lateinit var repo: WatchRepository

    @Before
    fun setUp() {
        container = installTestContainer()
        repo = WatchRepository(container.database, now = { clock })
    }

    @After
    fun tearDown() = container.close()

    private fun activeTitles() = runBlocking { repo.observeActiveQueue().first().map { it.episode.title } }

    @Test
    fun appliesQueuesInOrder() = runBlocking {
        repo.apply(snapshot(queues = mapOf((1L to "Up next") to listOf(2L, 1L), (5L to "Commute") to listOf(1L))))
        assertEquals(listOf("Episode 2", "Episode 1"), activeTitles())
        assertEquals(listOf("Up next" to 2, "Commute" to 1), repo.observeQueues().first().map { it.name to it.size })
    }

    @Test
    fun laterSnapshotReplacesAndDropsWhatIsGone() = runBlocking {
        repo.apply(snapshot(queues = mapOf((1L to "Up next") to listOf(1L, 2L), (5L to "Commute") to listOf(2L))))
        repo.apply(snapshot(seq = 2, queues = mapOf((1L to "Up next") to listOf(3L, 1L))))
        assertEquals(listOf("Episode 3", "Episode 1"), activeTitles())
        assertEquals(listOf("Up next"), repo.observeQueues().first().map { it.name })
        assertNull(repo.observeEpisode(2).first())
    }

    @Test
    fun olderSnapshotIsIgnored() = runBlocking {
        repo.apply(snapshot(seq = 2, queues = mapOf((1L to "Up next") to listOf(3L))))
        assertFalse(repo.apply(snapshot(seq = 1)))
        assertFalse(repo.apply(snapshot(seq = 2))) // the same one again
        assertEquals(listOf("Episode 3"), activeTitles())
    }

    @Test
    fun newLibraryEpochStartsOver() = runBlocking {
        repo.apply(snapshot(epoch = "a", seq = 9, queues = mapOf((1L to "Up next") to listOf(1L))))
        // A new library starts its numbering again and reuses nothing: still applied, old rows gone.
        repo.apply(snapshot(epoch = "b", seq = 1, queues = mapOf((1L to "Up next") to listOf(7L))))
        assertEquals(listOf("Episode 7"), activeTitles())
        assertNull(repo.observeEpisode(1).first())
    }

    @Test
    fun positionsUpdateInPlace() = runBlocking {
        repo.apply(snapshot())
        repo.apply(snapshot(seq = 2, episodes = listOf(episode(1, position = 60_000), episode(2))))
        assertEquals(60_000L, repo.observeEpisode(1).first()!!.position)
    }

    @Test
    fun newerQueueSwitchWinsInPhoneTime() = runBlocking {
        val two = mapOf((1L to "Up next") to listOf(1L), (5L to "Commute") to listOf(2L))
        // The watch clock is 100 s behind the phone's.
        clock = 5_000
        repo.apply(snapshot(queues = two, generatedAt = 105_000, activeQueueUpdatedAt = 100_000))
        clock = 6_000
        repo.selectQueue(5) // on the watch, after the phone's switch: 106 000 in phone time
        assertEquals(106_000L, repo.observeMeta().first()!!.activeQueueUpdatedAt)
        repo.apply(snapshot(seq = 2, queues = two, generatedAt = 107_000, activeQueueUpdatedAt = 100_000))
        assertEquals(listOf("Episode 2"), activeTitles())
        // The phone switches again later: the phone wins.
        repo.apply(snapshot(seq = 3, queues = two, generatedAt = 109_000, activeQueueId = 1, activeQueueUpdatedAt = 108_000))
        assertEquals(listOf("Episode 1"), activeTitles())
    }

    @Test
    fun selectedQueueThatIsDeletedFallsBackToThePhones() = runBlocking {
        repo.apply(snapshot(queues = mapOf((1L to "Up next") to listOf(1L), (5L to "Commute") to listOf(2L))))
        repo.selectQueue(5)
        repo.apply(snapshot(seq = 2, queues = mapOf((1L to "Up next") to listOf(1L))))
        assertEquals(1L, repo.observeMeta().first()!!.activeQueueId)
    }

    @Test
    fun nowPlayingCanBeOutsideTheQueues() = runBlocking {
        repo.apply(snapshot(episodes = listOf(episode(1), episode(2), episode(9)), nowPlaying = 9))
        assertEquals(9L, repo.observeMeta().first()!!.nowPlayingEpisodeId)
        assertEquals("Episode 9", repo.observeEpisode(9).first()!!.title)
    }

    @Test
    fun phoneNowPlayingIsKeptAndDroppedWithTheLibrary() = runBlocking {
        repo.apply(snapshot())
        repo.setPhoneNowPlaying(phonePlaying())
        val (stored, receivedAt) = repo.observePhoneNowPlaying().first()!!
        assertEquals("From the inbox", stored.title)
        assertEquals(clock, receivedAt)
        repo.apply(snapshot(epoch = "other"))
        assertNull(repo.observePhoneNowPlaying().first())
    }

    @Test
    fun olderNowPlayingDoesNotReplaceANewerOne() = runBlocking {
        repo.apply(snapshot())
        repo.setPhoneNowPlaying(phonePlaying(title = "Newer", positionAt = 2_000))
        repo.setPhoneNowPlaying(phonePlaying(title = "Older", positionAt = 1_000))
        assertEquals("Newer", repo.observePhoneNowPlaying().first()!!.first.title)
    }

    @Test
    fun onlyTheFirstSnapshotGuessesTheClockOffset() = runBlocking {
        clock = 10_000
        repo.apply(snapshot(generatedAt = 15_000)) // first guess: phone 5 s ahead
        clock = 9_000_000
        repo.apply(snapshot(seq = 2, generatedAt = 20_000)) // waited in the Data Layer for hours
        assertEquals(5_000L, repo.observeMeta().first()!!.phoneClockOffset)
        repo.setClockOffset(3_000) // measured by a quick request/reply
        repo.apply(snapshot(seq = 3, generatedAt = 30_000))
        assertEquals(3_000L, repo.observeMeta().first()!!.phoneClockOffset)
    }

    @Test
    fun editsInQuickSuccessionKeepTheirOrder() = runBlocking {
        repo.apply(snapshot(generatedAt = clock))
        repo.markPlayed(1, fromQueueId = null)
        repo.savePosition(1, 3_000) // started again in the same millisecond
        val ops = repo.pendingOps()
        assertTrue(ops[0].at < ops[1].at)
        assertEquals("UNPLAYED", repo.episode(1)!!.state)
    }

    @Test
    fun markingPlayedByHandKeepsThePositionAndFinishingResetsIt() = runBlocking {
        repo.apply(snapshot(generatedAt = clock, queues = mapOf((1L to "Up next") to listOf(1L, 2L, 3L))))
        clock = 6_000
        repo.savePosition(1, 42_000)
        repo.markPlayed(1, fromQueueId = 1, keepPosition = true)
        repo.markPlayed(2, fromQueueId = 1, keepPosition = true, livePositionMs = 51_000)
        repo.markPlayed(3, fromQueueId = 1) // finished
        assertEquals("PLAYED", repo.episode(1)!!.state)
        assertEquals(42_000L, repo.episode(1)!!.position)
        assertEquals(51_000L, repo.episode(2)!!.position)
        assertEquals(0L, repo.episode(3)!!.position)
        val played = repo.pendingOps().filter { it.type == WatchOpType.MARK_PLAYED }.associate { it.episodeId to it.positionMs }
        assertEquals(mapOf(1L to 42_000L, 2L to 51_000L, 3L to null), played)
        // Laid over a snapshot made before the phone got them: still kept.
        repo.apply(snapshot(seq = 2, generatedAt = clock, queues = mapOf((1L to "Up next") to listOf(1L, 2L, 3L))))
        assertEquals(42_000L, repo.episode(1)!!.position)
        assertEquals(51_000L, repo.episode(2)!!.position)
    }

    @Test
    fun unsentEditsAreLaidOverANewSnapshot() = runBlocking {
        repo.apply(snapshot(generatedAt = clock, queues = mapOf((1L to "Up next") to listOf(1L, 2L, 3L))))
        clock = 6_000
        repo.savePosition(1, 42_000)
        repo.markPlayed(2, fromQueueId = 1)
        // The phone's next snapshot was made before it got those edits.
        repo.apply(snapshot(seq = 2, generatedAt = clock, queues = mapOf((1L to "Up next") to listOf(1L, 2L, 3L))))
        assertEquals(42_000L, repo.episode(1)!!.position)
        assertEquals("PLAYED", repo.episode(2)!!.state)
        assertEquals(listOf("Episode 1", "Episode 3"), activeTitles())
        // A newer phone position wins over an unsent older one.
        repo.apply(
            snapshot(
                seq = 3, generatedAt = clock, queues = mapOf((1L to "Up next") to listOf(1L, 3L)),
                episodes = listOf(episode(1, position = 99_000).copy(lastPlayed = clock + 50_000), episode(3)),
            ),
        )
        assertEquals(99_000L, repo.episode(1)!!.position)
    }

    @Test
    fun onlyTheLatestPositionWaitsToBeSent() = runBlocking {
        repo.apply(snapshot())
        repo.savePosition(1, 1_000)
        repo.savePosition(1, 2_000)
        assertEquals(listOf(2_000L), repo.pendingOps().map { it.positionMs })
    }

    @Test
    fun aNewLibraryDropsUnsentEdits() = runBlocking {
        repo.apply(snapshot())
        repo.removeFromQueue(1, 1)
        repo.apply(snapshot(epoch = "other"))
        assertEquals(emptyList<Any>(), repo.pendingOps())
    }

    @Test
    fun thePlayingEpisodeStaysWhenThePhoneDropsIt() = runBlocking {
        repo.apply(snapshot())
        repo.apply(snapshot(seq = 2, queues = mapOf((1L to "Up next") to listOf(2L))), keep = setOf(1L))
        assertEquals("Episode 1", repo.episode(1)?.title)
    }

    @Test
    fun selectingAQueueTellsThePhone() = runBlocking {
        repo.apply(snapshot(queues = mapOf((1L to "Up next") to listOf(1L), (5L to "Commute") to listOf(2L))))
        repo.selectQueue(5)
        with(repo.pendingOps().single()) {
            assertEquals(com.podlistener.sync.WatchOpType.SET_ACTIVE_QUEUE, type)
            assertEquals(5L, queueId)
        }
    }
}
