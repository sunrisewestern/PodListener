package com.podlistener.download

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.podlistener.PodListenerApp
import com.podlistener.data.db.DownloadState
import com.podlistener.data.db.EpisodeDao
import com.podlistener.data.feed.OkHttpFeedFetcher
import com.podlistener.notifications.Notifications
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Downloads one episode to [EpisodeFiles]. Resumes a `.part` file with an HTTP Range request when
 * the server supports it. A dropped connection (say, Wi-Fi to mobile data) is picked up again right
 * here; when that gets nowhere WorkManager retries later. It fails after [MAX_ATTEMPTS] runs in a row
 * that gained nothing although there was a network, or right away on HTTP 4xx.
 */
class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private class HttpStatusException(val code: Int) : IOException("HTTP $code")

    /** There's no network this download may use; not the download's fault, so not a failed attempt. */
    private class NoNetworkException(cause: IOException?) : IOException("No network to download on", cause)

    private val container get() = (applicationContext as PodListenerApp).container

    // After a cancel, a new run can start while the old one is still winding down: never let two
    // of them write the same files.
    override suspend fun doWork(): Result {
        val episodeId = inputData.getLong(KEY_EPISODE_ID, -1)
        return locks.getOrPut(episodeId) { Mutex() }.withLock { downloadEpisode(episodeId) }
    }

    private suspend fun downloadEpisode(episodeId: Long): Result {
        val dao = container.database.episodeDao()
        val files = container.downloadRepository.files
        val episode = dao.get(episodeId)
        if (episode == null || episode.downloadState == DownloadState.NONE) {
            files.deletePartial(episodeId) // unsubscribed meanwhile, or cancelled before start
            return Result.success()
        }

        val target = files.fileFor(episode.id, episode.mediaUrl, episode.mediaType)
        val part = files.partFor(target)
        val startedWith = part.length()
        try {
            setForeground(foregroundInfo(episode.title, -1))
        } catch (e: IllegalStateException) {
            // Not allowed to start a foreground service right now (app in background); download anyway.
            Log.i(TAG, "Downloading without a foreground service: ${e.message}")
        }

        return try {
            dao.updateDownload(episodeId, DownloadState.DOWNLOADING, 0)
            downloadThroughDrops(container.httpClient, episode.mediaUrl, part, files.versionFor(target)) { percent ->
                dao.updateDownload(episodeId, DownloadState.DOWNLOADING, percent)
                setProgress(workDataOf(KEY_PROGRESS to percent))
                Notifications.showDownloadProgress(applicationContext, notificationId(episodeId), episode.title, percent)
            }
            if (!part.renameTo(target)) throw IOException("Couldn't move the download into place")
            files.deletePartial(episodeId)
            if (isUnwanted(dao, episodeId)) {
                target.delete() // cancelled or unsubscribed while downloading
            } else {
                dao.markDownloaded(episodeId, target.absolutePath, System.currentTimeMillis())
            }
            Result.success()
        } catch (e: CancellationException) {
            // A user cancel clears the state first; a system stop leaves it, so keep the .part to resume.
            withContext(NonCancellable) {
                if (isUnwanted(dao, episodeId)) {
                    files.deletePartial(episodeId)
                } else {
                    dao.requeueDownload(episodeId)
                }
            }
            throw e
        } catch (e: IOException) {
            Log.w(TAG, "Download of episode $episodeId failed", e)
            // Being stopped right now mustn't leave it looking like it's still downloading.
            withContext(NonCancellable) {
                if (isUnwanted(dao, episodeId)) {
                    files.deletePartial(episodeId)
                    return@withContext Result.success()
                }
                val tries = files.triesFor(target)
                val fruitless = when {
                    e is HttpStatusException && e.code in 400..499 -> MAX_ATTEMPTS
                    e is NoNetworkException || part.length() > startedWith -> 0
                    else -> 1 + (if (tries.exists()) tries.readText().toIntOrNull() ?: 0 else 0)
                }
                if (fruitless >= MAX_ATTEMPTS) {
                    files.deletePartial(episodeId)
                    dao.updateDownload(episodeId, DownloadState.FAILED, 0)
                    Result.failure()
                } else {
                    tries.writeText("$fruitless")
                    dao.updateDownload(episodeId, DownloadState.QUEUED, 0)
                    Result.retry()
                }
            }
        } finally {
            Notifications.cancel(applicationContext, notificationId(episodeId))
        }
    }

    private suspend fun isUnwanted(dao: EpisodeDao, episodeId: Long): Boolean {
        val state = dao.get(episodeId)?.downloadState
        return state == null || state == DownloadState.NONE
    }

    /** [download], resumed after each dropped connection until it's done or gets nowhere. */
    private suspend fun downloadThroughDrops(
        client: okhttp3.OkHttpClient,
        url: String,
        part: File,
        version: File,
        onProgress: suspend (Int) -> Unit,
    ) {
        var furthest = part.length()
        var fruitless = 0
        var dropped: IOException? = null
        while (true) {
            // Between two networks there's none for a moment.
            withTimeoutOrNull(NETWORK_WAIT_MS) { while (!networkUsable()) delay(500) }
                ?: throw NoNetworkException(dropped)
            dropped?.let {
                Log.i(TAG, "Connection dropped (${it.message}), resuming at ${part.length()} bytes")
                client.connectionPool.evictAll() // idle connections may belong to the network that's gone
            }
            try {
                return download(client, url, part, version, onProgress)
            } catch (e: HttpStatusException) {
                throw e
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive() // stopping the worker aborts the request too
                dropped = e
            }
            if (part.length() > furthest) {
                furthest = part.length()
                fruitless = 0
            }
            if (networkUsable()) {
                if (fruitless == retryDelaysMs.size) throw dropped
                delay(retryDelaysMs[fruitless++])
            }
        }
    }

    /** Whether there's a network, and one the mobile-data setting allows right now. */
    private fun networkUsable(): Boolean {
        val manager = applicationContext.getSystemService(ConnectivityManager::class.java)
        val network = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        if (!network.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        return container.settings.current.downloadOnMobileData ||
            network.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
            // An unlimited 5G plan, say: WorkManager counts it as unmetered too.
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                network.hasCapability(NetworkCapabilities.NET_CAPABILITY_TEMPORARILY_NOT_METERED))
    }

    private suspend fun download(
        client: okhttp3.OkHttpClient,
        url: String,
        part: File,
        version: File,
        onProgress: suspend (Int) -> Unit,
    ) {
        val already = if (part.exists()) part.length() else 0L
        // Line 1: ETag or Last-Modified (may be empty); line 2: the whole file's size, if known.
        val known = if (already > 0 && version.exists()) version.readLines() else emptyList()
        val knownTag = known.getOrNull(0)?.ifEmpty { null }
        val knownTotal = known.getOrNull(1)?.toLongOrNull()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", OkHttpFeedFetcher.USER_AGENT)
            // Byte positions only fit when nothing is compressed on the way.
            .header("Accept-Encoding", "identity")
            .apply {
                if (already > 0) {
                    header("Range", "bytes=$already-")
                    // A file that changed meanwhile comes back whole instead of being spliced.
                    // (Weak ETags aren't allowed here.)
                    knownTag?.takeUnless { it.startsWith("W/") }?.let { header("If-Range", it) }
                }
            }
            .build()
        val call = client.newCall(request)
        withContext(Dispatchers.IO) {
            // A stopped worker aborts a stalled read at once instead of waiting for the timeout.
            val aborter = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    call.cancel()
                }
            }
            call.execute().use { response ->
                if (response.code == 416) {
                    // Our partial file is no good for this server; start over next attempt.
                    part.delete()
                    version.delete()
                    throw IOException("Range not satisfiable")
                }
                if (!response.isSuccessful) throw HttpStatusException(response.code)
                val body = response.body ?: throw IOException("Empty response")
                val append = response.code == 206 && already > 0
                val tag = response.header("ETag") ?: response.header("Last-Modified")
                // "bytes 1000-4999/5000"
                val range = response.header("Content-Range")?.let { CONTENT_RANGE.find(it)?.groupValues }
                val rangeTotal = range?.get(2)?.toLongOrNull()
                if (append) {
                    // Shows with inserted ads can differ per request, more so from another network.
                    val sameFile = range?.get(1)?.toLongOrNull() == already &&
                        (knownTotal == null || rangeTotal == null || rangeTotal == knownTotal) &&
                        (knownTag == null || tag == null || tag == knownTag)
                    if (!sameFile) {
                        part.delete()
                        version.delete()
                        throw IOException("The rest doesn't belong to the part we have")
                    }
                }
                val offset = if (append) already else 0L
                val length = body.contentLength()
                // A server may send less than the rest of the file in one go.
                val total = if (append && rangeTotal != null) rangeTotal else if (length > 0) offset + length else -1L
                var done = offset
                var lastReport = 0L
                if (!append) version.delete()
                FileOutputStream(part, append).use { out ->
                    if (!append) {
                        version.writeText("${tag.orEmpty()}\n${if (total > 0) total else ""}")
                    }
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            done += read
                            val now = System.currentTimeMillis()
                            if (now - lastReport > PROGRESS_INTERVAL_MS) {
                                lastReport = now
                                onProgress(if (total > 0) (done * 100 / total).toInt() else -1)
                            }
                        }
                    }
                }
                if (total > 0 && done < total) throw IOException("Connection closed early ($done of $total bytes)")
            }
            aborter.cancel()
        }
    }

    private fun foregroundInfo(title: String, percent: Int): ForegroundInfo {
        val notification = Notifications.downloadProgress(applicationContext, title, percent)
        val id = notificationId(inputData.getLong(KEY_EPISODE_ID, -1))
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(id, notification)
        }
    }

    companion object {
        const val KEY_EPISODE_ID = "episodeId"
        const val KEY_PROGRESS = "progress"
        const val TAG = "download"
        /** Runs in a row without a single new byte before a download counts as failed. */
        const val MAX_ATTEMPTS = 3
        private const val PROGRESS_INTERVAL_MS = 500L
        private const val NETWORK_WAIT_MS = 30_000L
        private val CONTENT_RANGE = Regex("""bytes (\d+)-\d*/(\d+|\*)""")
        private val locks = ConcurrentHashMap<Long, Mutex>()

        /** Pauses before trying again while connected; tests shorten them. */
        @VisibleForTesting
        internal var retryDelaysMs = listOf(1_000L, 5_000L, 15_000L)

        fun notificationId(episodeId: Long) = (Notifications.DOWNLOAD_ID_BASE + episodeId % 100_000).toInt()
    }
}
