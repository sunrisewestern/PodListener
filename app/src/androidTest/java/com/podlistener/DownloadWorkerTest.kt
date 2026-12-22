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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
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
import java.util.concurrent.TimeUnit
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
    private val realRetryDelays = DownloadWorker.retryDelaysMs

    @Before
    fun setUp() {
        DownloadWorker.retryDelaysMs = listOf(10L, 10L, 10L)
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
        DownloadWorker.retryDelaysMs = realRetryDelays
        server.shutdown()
        container.database.close()
    }

    private fun episode(): EpisodeEntity = runBlocking { container.feedRepository.getEpisode(episodeId)!! }

    private fun runWorker(attempt: Int = 0): ListenableWorker.Result = runBlocking { work(attempt) }

    private suspend fun work(attempt: Int = 0): ListenableWorker.Result =
        TestListenableWorkerBuilder<DownloadWorker>(context)
            .setInputData(workDataOf(DownloadWorker.KEY_EPISODE_ID to episodeId))
            .setRunAttemptCount(attempt)
            .build()
            .doWork()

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
        serve { MockResponse().setResponseCode(503) }
        repeat(DownloadWorker.MAX_ATTEMPTS - 1) {
            assertEquals(ListenableWorker.Result.retry(), runWorker())
            assertEquals(DownloadState.QUEUED, episode().downloadState)
        }
        assertEquals(ListenableWorker.Result.failure(), runWorker())
        assertEquals(DownloadState.FAILED, episode().downloadState)
    }

    @Test
    fun truncatedBodyIsNotAcceptedAsComplete() {
        // Says 100 KB, sends 10 KB and hangs up, every time.
        serve { MockResponse().dropAfter(bytes.copyOfRange(0, 10 * 1024), bytes.size) }
        assertEquals(ListenableWorker.Result.retry(), runWorker())
        assertEquals(DownloadState.QUEUED, episode().downloadState)
    }

    private fun serve(answer: (rangeFrom: Int?) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                answer(request.getHeader("Range")?.removePrefix("bytes=")?.removeSuffix("-")?.toInt())
        }
    }

    /** Announces [announced] bytes, sends only [sent], then the connection is gone. */
    private fun MockResponse.dropAfter(sent: ByteArray, announced: Int) = setBody(Buffer().write(sent))
        .setHeader("Content-Length", announced)
        .setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)

    private fun MockResponse.partial(from: Int, total: Int) =
        setResponseCode(206).setHeader("Content-Range", "bytes $from-${total - 1}/$total")

    /** Wi-Fi to mobile and back a few times: each drop used to use up one of three attempts. */
    @Test
    fun droppedConnectionsAreResumedAndDontFailTheDownload() {
        val chunk = 20 * 1024
        serve { from ->
            val start = from ?: 0
            val sent = bytes.copyOfRange(start, minOf(start + chunk, bytes.size))
            val response = MockResponse().dropAfter(sent, bytes.size - start).setHeader("ETag", "\"v1\"")
            if (from == null) response else response.partial(from, bytes.size)
        }

        assertEquals(ListenableWorker.Result.success(), runWorker(attempt = 10))
        assertArrayEquals(bytes, File(episode().downloadPath!!).readBytes())
        assertEquals(5, server.requestCount)
        assertEquals(null, server.takeRequest().getHeader("If-Range"))
        assertEquals("\"v1\"", server.takeRequest().getHeader("If-Range"))
        // Only the finished file is left.
        assertEquals(listOf("$episodeId.mp3"), container.episodeFiles.dir.list()!!.toList())
    }

    @Test
    fun onlyRunsInARowThatGainNothingCount() {
        serve { from ->
            if (from == null) {
                MockResponse().dropAfter(bytes.copyOfRange(0, 40 * 1024), bytes.size)
            } else {
                MockResponse().dropAfter(ByteArray(0), bytes.size - from).partial(from, bytes.size)
            }
        }
        // The first gets 40 KB, however often WorkManager started it; the others get nothing.
        repeat(DownloadWorker.MAX_ATTEMPTS) {
            assertEquals(ListenableWorker.Result.retry(), runWorker(attempt = 10 + it))
            assertEquals(DownloadState.QUEUED, episode().downloadState)
        }
        assertEquals(ListenableWorker.Result.failure(), runWorker(attempt = 20))
        assertEquals(DownloadState.FAILED, episode().downloadState)
        assertEquals(emptyList<String>(), container.episodeFiles.dir.list()!!.toList())
    }

    /** Ads inserted per request: the rest of another version must not be glued on. */
    @Test
    fun aFileThatChangedBetweenRequestsStartsOver() {
        val other = Random(7).nextBytes(90 * 1024)
        var whole = 0
        serve { from ->
            when {
                from != null -> MockResponse().partial(from, other.size)
                    .setBody(Buffer().write(other.copyOfRange(from, other.size)))
                whole++ == 0 -> MockResponse().dropAfter(bytes.copyOfRange(0, 40 * 1024), bytes.size)
                else -> MockResponse().setBody(Buffer().write(other))
            }
        }
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertArrayEquals(other, File(episode().downloadPath!!).readBytes())
    }

    /** Some servers send a long file in slices, whatever was asked for. */
    @Test
    fun aSliceIsNotTakenForTheWholeRest() {
        container.episodeFiles.partFor(container.episodeFiles.fileFor(episodeId, episode().mediaUrl, "audio/mpeg"))
            .writeBytes(bytes.copyOfRange(0, 10 * 1024))
        serve { from ->
            val slice = bytes.copyOfRange(from!!, minOf(from + 30 * 1024, bytes.size))
            MockResponse().setResponseCode(206).setBody(Buffer().write(slice))
                .setHeader("Content-Range", "bytes $from-${from + slice.size - 1}/${bytes.size}")
        }
        assertEquals(ListenableWorker.Result.success(), runWorker())
        assertArrayEquals(bytes, File(episode().downloadPath!!).readBytes())
    }

    @Test
    fun aDownloadCancelledMidwayStaysCancelled() = runBlocking {
        serve { MockResponse().setBody(Buffer().write(bytes)).throttleBody(10 * 1024, 200, TimeUnit.MILLISECONDS) }
        val run = launch(Dispatchers.IO) { work() }
        withTimeout(5_000) { while (episode().downloadProgress < 10) delay(20) }
        container.downloadRepository.cancel(episodeId)
        run.join() // WorkManager isn't involved here, so this run even gets to the end
        assertEquals(DownloadState.NONE, episode().downloadState)
        assertEquals(emptyList<String>(), container.episodeFiles.dir.list()!!.toList())
    }

    @Test
    fun aDownloadStoppedByTheSystemWaitsAgainAtOnce() = runBlocking {
        serve { MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
        val run = launch(Dispatchers.IO) { work() }
        withTimeout(5_000) { while (server.requestCount == 0) delay(50) }
        // Not after the 60 s read timeout: another run may start meanwhile and write the same file.
        withTimeout(5_000) { run.cancelAndJoin() }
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
