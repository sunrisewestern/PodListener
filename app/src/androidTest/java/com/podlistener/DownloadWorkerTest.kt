package com.podlistener

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.podlistener.data.SubscribeResult
import com.podlistener.data.db.DownloadState
import com.podlistener.data.db.EpisodeEntity
import com.podlistener.download.DownloadWorker
import com.podlistener.refresh.RefreshWorker
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.random.Random

/** Runs DownloadWorker / RefreshWorker directly against a local HTTP server. */
@RunWith(AndroidJUnit4::class)
class DownloadWorkerTest {

    // Workers reach the container through applicationContext, which the builder takes from this.
    private val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val fetcher = FakeFeedFetcher()
    private val server = MockWebServer()
    private lateinit var container: AppContainer
    private val bytes = Random(42).nextBytes(100 * 1024)
    private var episodeId = 0L

    @Before
    fun setUp() {
        server.start()
        container = installTestContainer(fetcher)
        val mediaUrl = server.url("/media/episode.mp3").toString()
        fetcher.feeds[FakeFeedFetcher.URL] =
            FakeFeedFetcher.rssWithMedia("Download Cast", Triple("d1", "Download me", mediaUrl))
        runBlocking {
            val feedId = (container.feedRepository.subscribe(FakeFeedFetcher.URL) as SubscribeResult.Subscribed).feedId
            episodeId = container.database.episodeDao().getForFeed(feedId).single().id
            // What DownloadRepository.enqueue does, minus scheduling a real WorkManager job.
            container.database.episodeDao().setDownloadState(episodeId, DownloadState.QUEUED, 0)
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
        container.database.close()
    }

    private fun episode(): EpisodeEntity = runBlocking { container.feedRepository.getEpisode(episodeId)!! }

    private fun runWorker(attempt: Int = 0): ListenableWorker.Result = runBlocking {
        TestListenableWorkerBuilder<DownloadWorker>(context)
            .setInputData(workDataOf(DownloadWorker.KEY_EPISODE_ID to episodeId))
            .setRunAttemptCount(attempt)
            .build()
            .doWork()
    }

    @Test
    fun downloadsTheFileAndPlaysItLocally() {
        server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
        assertEquals(ListenableWorker.Result.success(), runWorker())

        val ep = episode()
        assertEquals(DownloadState.DOWNLOADED, ep.downloadState)
        assertEquals(100, ep.downloadProgress)
        val file = File(ep.downloadPath!!)
        assertArrayEquals(bytes, file.readBytes())
        assertTrue("stored in the test dir", file.parentFile == container.episodeFiles.dir)
        assertEquals("${episodeId}.mp3", file.name)
        assertTrue(container.downloadRepository.playbackUri(ep).startsWith("file://"))
        assertEquals("PodListener", server.takeRequest().getHeader("User-Agent")!!.substringBefore('/'))
    }

    @Test
    fun resumesAPartialDownloadWithRange() {
        val target = container.episodeFiles.fileFor(episodeId, episode().mediaUrl, "audio/mpeg")
        val part = container.episodeFiles.partFor(target)
        part.writeBytes(bytes.copyOfRange(0, 40 * 1024))
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range") ?: return MockResponse().setBody(Buffer().write(bytes))
                val from = range.removePrefix("bytes=").removeSuffix("-").toInt()
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $from-${bytes.size - 1}/${bytes.size}")
                    .setBody(Buffer().write(bytes.copyOfRange(from, bytes.size)))
            }
        }

        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals("bytes=40960-", server.takeRequest().getHeader("Range"))
        assertArrayEquals(bytes, File(episode().downloadPath!!).readBytes())
        assertFalse(part.exists())
    }

    @Test
    fun notFoundFailsWithoutRetrying() {
        server.enqueue(MockResponse().setResponseCode(404))
        assertEquals(ListenableWorker.Result.failure(), runWorker())
        assertEquals(DownloadState.FAILED, episode().downloadState)
    }

    @Test
    fun serverErrorsRetryThenFail() {
        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(ListenableWorker.Result.retry(), runWorker(attempt = 0))
        assertEquals(DownloadState.QUEUED, episode().downloadState)

        server.enqueue(MockResponse().setResponseCode(503))
        assertEquals(ListenableWorker.Result.failure(), runWorker(attempt = DownloadWorker.MAX_ATTEMPTS - 1))
        assertEquals(DownloadState.FAILED, episode().downloadState)
    }

    @Test
    fun truncatedBodyIsNotAcceptedAsComplete() {
        // Says 100 KB, sends 10 KB and hangs up.
        server.enqueue(
            MockResponse()
                .setBody(Buffer().write(bytes.copyOfRange(0, 10 * 1024)))
                .setHeader("Content-Length", bytes.size)
                .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
        assertEquals(ListenableWorker.Result.retry(), runWorker())
        assertEquals(DownloadState.QUEUED, episode().downloadState)
    }

    @Test
    fun cancelledBeforeStartDoesNothing() {
        runBlocking { container.downloadRepository.cancel(episodeId) }
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertEquals(0, server.requestCount)
        assertEquals(DownloadState.NONE, episode().downloadState)
    }

    @Test
    fun deleteAndUnsubscribeRemoveFiles() {
        server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
        runWorker()
        val file = File(episode().downloadPath!!)
        assertTrue(file.exists())

        runBlocking { container.downloadRepository.delete(episodeId) }
        assertFalse(file.exists())
        assertEquals(DownloadState.NONE, episode().downloadState)
        assertEquals(episode().mediaUrl, container.downloadRepository.playbackUri(episode()))

        runBlocking { container.database.episodeDao().setDownloadState(episodeId, DownloadState.QUEUED, 0) }
        server.enqueue(MockResponse().setBody(Buffer().write(bytes)))
        runWorker()
        val again = File(episode().downloadPath!!)
        assertTrue(again.exists())
        runBlocking { container.feedRepository.unsubscribe(episode().feedId) }
        assertFalse(again.exists())
    }

    @Test
    fun refreshWorkerAddsNewEpisodesToTheInbox() {
        val mediaUrl = server.url("/media/episode.mp3").toString()
        fetcher.feeds[FakeFeedFetcher.URL] = FakeFeedFetcher.rssWithMedia(
            "Download Cast",
            Triple("d3", "Brand new", mediaUrl),
            Triple("d2", "Also new", mediaUrl),
            Triple("d1", "Download me", mediaUrl),
        )
        val result = runBlocking { TestListenableWorkerBuilder<RefreshWorker>(context).build().doWork() }
        assertEquals(ListenableWorker.Result.success(), result)
        val inbox = runBlocking { container.queueRepository.observeInbox().first().map { it.episode.title } }
        assertEquals(setOf("Brand new", "Also new", "Download me"), inbox.toSet())
    }
}
