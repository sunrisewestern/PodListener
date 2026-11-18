package com.podlistener.download

import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.podlistener.PodListenerApp
import com.podlistener.data.db.DownloadState
import com.podlistener.data.feed.OkHttpFeedFetcher
import com.podlistener.notifications.Notifications
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/**
 * Downloads one episode to [EpisodeFiles]. Resumes a `.part` file with an HTTP Range request when
 * the server supports it. Network errors are retried by WorkManager; HTTP 4xx fails right away.
 */
class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private class HttpStatusException(val code: Int) : IOException("HTTP $code")

    override suspend fun doWork(): Result {
        val container = (applicationContext as PodListenerApp).container
        val dao = container.database.episodeDao()
        val files = container.downloadRepository.files
        val episodeId = inputData.getLong(KEY_EPISODE_ID, -1)
        val episode = dao.get(episodeId) ?: return Result.success() // unsubscribed meanwhile
        if (episode.downloadState == DownloadState.NONE) return Result.success() // cancelled before start

        val target = files.fileFor(episode.id, episode.mediaUrl, episode.mediaType)
        val part = files.partFor(target)
        try {
            setForeground(foregroundInfo(episode.title, -1))
        } catch (e: IllegalStateException) {
            // Not allowed to start a foreground service right now (app in background); download anyway.
            Log.i(TAG, "Downloading without a foreground service: ${e.message}")
        }
        dao.setDownloadState(episodeId, DownloadState.DOWNLOADING, 0)

        return try {
            download(container.httpClient, episode.mediaUrl, part) { percent ->
                dao.setDownloadState(episodeId, DownloadState.DOWNLOADING, percent)
                setProgress(workDataOf(KEY_PROGRESS to percent))
                Notifications.showDownloadProgress(applicationContext, notificationId(episodeId), episode.title, percent)
            }
            if (!part.renameTo(target)) throw IOException("Couldn't move the download into place")
            if (dao.get(episodeId) == null) {
                target.delete() // unsubscribed while downloading
            } else {
                dao.markDownloaded(episodeId, target.absolutePath, System.currentTimeMillis())
            }
            Result.success()
        } catch (e: CancellationException) {
            // A user cancel clears the state first; a system stop leaves it, so keep the .part to resume.
            if (dao.get(episodeId)?.downloadState == DownloadState.NONE) part.delete()
            throw e
        } catch (e: HttpStatusException) {
            Log.w(TAG, "Download of episode $episodeId failed: HTTP ${e.code}")
            val permanent = e.code in 400..499
            if (!permanent && runAttemptCount < MAX_ATTEMPTS - 1) retry(dao, episodeId) else fail(dao, episodeId, part)
        } catch (e: IOException) {
            Log.w(TAG, "Download of episode $episodeId failed", e)
            if (runAttemptCount < MAX_ATTEMPTS - 1) retry(dao, episodeId) else fail(dao, episodeId, part)
        } finally {
            Notifications.cancel(applicationContext, notificationId(episodeId))
        }
    }

    private suspend fun retry(dao: com.podlistener.data.db.EpisodeDao, episodeId: Long): Result {
        dao.setDownloadState(episodeId, DownloadState.QUEUED, 0)
        return Result.retry()
    }

    private suspend fun fail(dao: com.podlistener.data.db.EpisodeDao, episodeId: Long, part: File): Result {
        part.delete()
        dao.setDownloadState(episodeId, DownloadState.FAILED, 0)
        return Result.failure()
    }

    private suspend fun download(
        client: okhttp3.OkHttpClient,
        url: String,
        part: File,
        onProgress: suspend (Int) -> Unit,
    ) {
        val already = if (part.exists()) part.length() else 0L
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", OkHttpFeedFetcher.USER_AGENT)
            .apply { if (already > 0) header("Range", "bytes=$already-") }
            .build()
        withContext(Dispatchers.IO) {
            client.newCall(request).execute().use { response ->
                if (response.code == 416) {
                    // Our partial file is no good for this server; start over next attempt.
                    part.delete()
                    throw IOException("Range not satisfiable")
                }
                if (!response.isSuccessful) throw HttpStatusException(response.code)
                val body = response.body ?: throw IOException("Empty response")
                val append = response.code == 206 && already > 0
                val offset = if (append) already else 0L
                val length = body.contentLength()
                val total = if (length > 0) offset + length else -1L
                var done = offset
                var lastReport = 0L
                FileOutputStream(part, append).use { out ->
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
        const val MAX_ATTEMPTS = 3
        private const val PROGRESS_INTERVAL_MS = 500L

        fun notificationId(episodeId: Long) = (Notifications.DOWNLOAD_ID_BASE + episodeId % 100_000).toInt()
    }
}
