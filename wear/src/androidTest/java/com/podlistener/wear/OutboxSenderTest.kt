package com.podlistener.wear

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.podlistener.sync.OpsResult
import com.podlistener.sync.OpsStatus
import com.podlistener.wear.data.WatchRepository
import com.podlistener.wear.sync.OutboxSender
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OutboxSenderTest {
    private lateinit var container: WatchContainer
    private lateinit var repo: WatchRepository
    private val phone = FakePhone(connected = true)
    private var clock = 10_000L
    private var refreshed = 0

    @Before
    fun setUp() = runBlocking {
        container = installTestContainer()
        repo = WatchRepository(container.database, now = { clock })
        repo.apply(snapshot(generatedAt = clock))
        repo.removeFromQueue(1, 1)
        repo.savePosition(2, 5_000)
    }

    @After
    fun tearDown() = container.close()

    private fun sender() = OutboxSender(repo, phone, onEpochMismatch = { refreshed++ }, now = { clock })

    @Test
    fun confirmedEditsAreDeletedAndTheClockOffsetMeasured() = runBlocking {
        phone.opsReply = { batch -> OpsResult(OpsStatus.OK, batch.ops.map { it.opId }, phoneNow = clock + 7_000) }
        assertTrue(sender().flush())
        assertEquals(emptyList<Any>(), repo.pendingOps())
        assertEquals(7_000L, repo.observeMeta().first()!!.phoneClockOffset)
    }

    @Test
    fun onlyConfirmedOnesGo() = runBlocking {
        phone.opsReply = { batch -> OpsResult(OpsStatus.OK, listOf(batch.ops.first().opId), clock) }
        sender().flush()
        assertEquals(1, repo.pendingOps().size)
    }

    @Test
    fun unreachableKeepsThemForLater() = runBlocking {
        phone.opsReply = { null }
        assertFalse(sender().flush())
        assertEquals(2, repo.pendingOps().size)
    }

    @Test
    fun anotherLibraryOnThePhoneDropsThemAndResyncs() = runBlocking {
        phone.opsReply = { OpsResult(OpsStatus.EPOCH_MISMATCH, phoneNow = clock) }
        assertTrue(sender().flush())
        assertEquals(emptyList<Any>(), repo.pendingOps())
        assertEquals(1, refreshed)
    }
}
