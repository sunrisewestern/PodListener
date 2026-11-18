package com.podlistener.wear

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.podlistener.wear.data.WatchRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun tearDown() = container.database.close()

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
}
