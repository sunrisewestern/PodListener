package com.podlistener.wear

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.Configuration
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.podlistener.wear.data.DownloadStatus
import com.podlistener.wear.download.WatchDownloadWorker
import com.podlistener.wear.download.WatchDownloads
import com.podlistener.wear.download.WatchSettings
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.random.Random

/** Downloads on the watch: the worker against a local server, auto-delete and auto-download. */
@RunWith(AndroidJUnit4::class)
class WatchDownloadsTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val server = MockWebServer()
    private lateinit var container: WatchContainer
    private val bytes = Random(7).nextBytes(200 * 1024)
    private lateinit var url1: String
    private lateinit var url2: String

    @Before
    fun setUp() {
        server.start()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            context, Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
        url1 = server.url("/1.mp3").toString()
        url2 = server.url("/2.mp3").toString()
    }

    private fun seed(autoDownload: Boolean = false) {
        container = installTestContainer(autoDownload = autoDownload)
        runBlocking {
            container.repository.apply(
                snapshot(
                    queues = mapOf((1L to "Up next") to listOf(1L, 2L)),
                    episodes = listOf(episode(1).copy(mediaUrl = url1), episode(2).copy(mediaUrl = url2)),
                ),
            )
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
        container.close()
    }

    private val downloads get() = container.downloads

    /** The work request that request() made for [url]. */
    private fun workId(url: String) = runBlocking { downloads.get(url)!!.workId!! }

    private fun runWorker(url: String, id: String = workId(url), attempt: Int = 0): ListenableWorker.Result = runBlocking {
        TestListenableWorkerBuilder<WatchDownloadWorker>(context)
            .setId(java.util.UUID.fromString(id))
            .setInputData(workDataOf(WatchDownloadWorker.KEY_URL to url))
            .setRunAttemptCount(attempt)
            .build()
            .doWork()
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 8_000
        while (!condition()) {
            if (System.currentTimeMillis() > until) throw AssertionError("Timed out waiting for $what")
            Thread.sleep(100)
        }
    }

    @Test
    fun downloadsTheFileAndPlaysItFromThere() {
        seed()
        server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
        runBlocking { downloads.request(url1) }
        assertEquals(ListenableWorker.Result.success(), runWorker(url1))
        val row = runBlocking { downloads.get(url1) }!!
        assertEquals(DownloadStatus.DONE.name, row.status)
        assertEquals(bytes.size.toLong(), row.bytes)
        assertArrayEquals(bytes, runBlocking { downloads.playableFile(url1) }!!.readBytes())
    }

    @Test
    fun resumesAPartialFile() {
        seed()
        runBlocking { downloads.request(url1) }
        downloads.partFor(url1, workId(url1)).apply { parentFile?.mkdirs() }.writeBytes(bytes.copyOfRange(0, 50_000))
        server.enqueue(
            MockResponse().setResponseCode(206).setBody(Buffer().write(bytes.copyOfRange(50_000, bytes.size))),
        )
        assertEquals(ListenableWorker.Result.success(), runWorker(url1))
        assertEquals("bytes=50000-", server.takeRequest().getHeader("Range"))
        assertArrayEquals(bytes, downloads.fileFor(url1).readBytes())
    }

    @Test
    fun stopsAtTheStorageLimit() {
        seed()
        container.settings.update { it.copy(storageCapMb = 256) }
        // Pretend 256 MB are used already by another download.
        runBlocking {
            container.database.downloadDao().upsert(
                com.podlistener.wear.data.DownloadEntity("other", DownloadStatus.DONE.name, 100, 256L * 1024 * 1024),
            )
            downloads.request(url1)
        }
        val row = runBlocking { downloads.get(url1) }!!
        assertEquals(DownloadStatus.FAILED.name, row.status)
        assertEquals(WatchDownloads.STORAGE_FULL, row.error)
    }

    @Test
    fun leavingTheQueueDeletesTheDownload() {
        seed()
        server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
        runBlocking { downloads.request(url1) }
        runWorker(url1)
        assertTrue(downloads.fileFor(url1).exists())
        runBlocking { container.repository.markPlayed(1, fromQueueId = 1) } // finished: out of the queue
        waitFor("the download deleted") { runBlocking { downloads.get(url1) } == null }
        assertFalse(downloads.fileFor(url1).exists())
    }

    @Test
    fun autoDownloadQueuesTheTopEpisodesForChargingOnWiFi() {
        seed(autoDownload = true)
        container.settings.update { it.copy(autoDownloadCount = 1) }
        waitFor("an auto-download") { runBlocking { downloads.get(url1) }?.auto == true }
        assertNull(runBlocking { downloads.get(url2) }) // only the top 1
        val info = WorkManager.getInstance(context).getWorkInfosForUniqueWork(WatchDownloads.workName(url1)).get().single()
        assertEquals(WorkInfo.State.ENQUEUED, info.state) // waiting for its constraints
        val constraints = info.constraints
        assertTrue(constraints.requiresCharging())
        assertEquals(androidx.work.NetworkType.UNMETERED, constraints.requiredNetworkType)
    }

    @Test
    fun cancellingDeletesThePartialFile() {
        seed()
        runBlocking { downloads.request(url1) }
        val part = downloads.partFor(url1, workId(url1)).apply { parentFile?.mkdirs() }
        part.writeBytes(ByteArray(10))
        runBlocking { downloads.delete(url1) }
        assertFalse(part.exists())
        assertNull(runBlocking { downloads.get(url1) })
    }

    @Test
    fun aReplacedWorkerLeavesTheNewDownloadAlone() {
        seed()
        runBlocking { downloads.request(url1) }
        val stale = workId(url1)
        runBlocking {
            downloads.delete(url1)
            downloads.request(url1) // e.g. cancelled and downloaded again
        }
        server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
        assertEquals(ListenableWorker.Result.success(), runWorker(url1, id = stale))
        assertEquals(DownloadStatus.QUEUED.name, runBlocking { downloads.get(url1) }!!.status) // untouched
        assertFalse(downloads.fileFor(url1).exists())
    }

    @Test
    fun aPartialFileTheServerWontResumeStartsOver() {
        seed()
        runBlocking { downloads.request(url1) }
        val part = downloads.partFor(url1, workId(url1)).apply { parentFile?.mkdirs() }
        part.writeBytes(ByteArray(10))
        server.enqueue(MockResponse().setResponseCode(416))
        assertEquals(ListenableWorker.Result.retry(), runWorker(url1))
        assertFalse(part.exists())
    }

    @Test
    fun autoDownloadAtTheLimitIsSkippedNotFailed() {
        seed()
        container.settings.update { it.copy(storageCapMb = 256) }
        runBlocking {
            container.database.downloadDao().upsert(
                com.podlistener.wear.data.DownloadEntity("other", DownloadStatus.DONE.name, 100, 256L * 1024 * 1024),
            )
            assertFalse(downloads.request(url1, auto = true))
        }
        assertNull(runBlocking { downloads.get(url1) }) // tried again when there's room
    }

    @Test
    fun autoDownloadDefaultsOffAndDisablingCancelsPendingAutoDownloads() {
        val prefsName = "watch-settings-default-check"
        context.getSharedPreferences(prefsName, android.content.Context.MODE_PRIVATE).edit().clear().commit()
        assertFalse(WatchSettings(context, prefsName).current.autoDownload)

        seed(autoDownload = true)
        container.settings.update { it.copy(autoDownloadCount = 1) }
        waitFor("an auto-download") { runBlocking { downloads.get(url1) }?.auto == true }

        runBlocking { downloads.request(url2, auto = false) }
        waitFor("a manual download") { runBlocking { downloads.get(url2) }?.auto == false }

        container.settings.update { it.copy(autoDownload = false) }
        waitFor("pending auto-download cancelled") { runBlocking { downloads.get(url1) } == null }
        assertEquals(false, runBlocking { downloads.get(url2) }!!.auto)
    }
}
