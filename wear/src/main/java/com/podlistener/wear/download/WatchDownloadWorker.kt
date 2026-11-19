package com.podlistener.wear.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.podlistener.wear.R
import com.podlistener.wear.WatchApp
import com.podlistener.wear.data.DownloadStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.FileOutputStream
import java.io.IOException
import kotlin.coroutines.resume

/**
 * Downloads one episode into its own partial file (named after this work request, so retries of it
 * resume and a replaced or cancelled worker can't touch the new one's file). Manual downloads run in
 * the foreground and ask for Wi-Fi first (the Bluetooth link through the phone is slow);
 * auto-downloads run in the background in the job's time slices and resume where they stopped.
 * Resumes with an HTTP Range request guarded by If-Range, and stops at the storage limit.
 */
class WatchDownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val url get() = inputData.getString(KEY_URL).orEmpty()
    private val workId get() = id.toString()

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Downloads", NotificationManager.IMPORTANCE_LOW))
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(R.drawable.ic_ongoing)
            .setContentTitle("Downloading episode")
            .setOngoing(true)
            .setSilent(true)
            .build()
        // One notification per download, so parallel ones don't take each other's.
        return ForegroundInfo(NOTIFICATION_BASE + (url.hashCode() and 0x7FFF), notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    override suspend fun doWork(): Result {
        if (url.isEmpty()) return Result.failure()
        val auto = inputData.getBoolean(KEY_AUTO, false)
        val container = (applicationContext as WatchApp).container
        val downloads = container.downloads
        if (!downloads.isCurrent(url, workId)) return Result.success() // deleted or replaced meanwhile
        if (!auto) {
            try {
                setForeground(getForegroundInfo())
            } catch (e: IllegalStateException) {
                Log.d(TAG, "Downloading without a foreground notification: ${e.message}")
            }
        }
        val cm = applicationContext.getSystemService(ConnectivityManager::class.java)
        // Auto-downloads only run on unmetered networks anyway.
        val wifi = if (!auto && container.preferWifiForDownloads) requestWifi(cm) else null
        return try {
            download(downloads, wifi?.first)
        } finally {
            wifi?.let { (_, callback) -> runCatching { cm.unregisterNetworkCallback(callback) } }
        }
    }

    private suspend fun download(downloads: WatchDownloads, network: Network?): Result = withContext(Dispatchers.IO) {
        val container = (applicationContext as WatchApp).container
        val client: OkHttpClient = if (network == null) {
            container.httpClient
        } else {
            // Its own connection pool: a socket opened over Bluetooth mustn't be reused for Wi-Fi.
            container.httpClient.newBuilder()
                .connectionPool(ConnectionPool())
                .socketFactory(network.socketFactory)
                .dns(object : Dns { override fun lookup(hostname: String) = network.getAllByName(hostname).toList() })
                .build()
        }
        val part = downloads.partFor(url, workId)
        part.parentFile?.mkdirs()
        val have = if (part.exists()) part.length() else 0L
        val etag = downloads.get(url)?.etag
        val request = Request.Builder().url(url).apply {
            if (have > 0) {
                header("Range", "bytes=$have-")
                etag?.let { header("If-Range", it) } // a changed file comes back whole (200), not spliced
            }
        }.build()
        val call = client.newCall(request)
        // A cancelled or stopped worker aborts the read at once instead of waiting for the timeout.
        val cancelHook = currentCoroutineContext()[Job]?.invokeOnCompletion { if (it != null) call.cancel() }
        try {
            call.execute().use { response ->
                if (response.code == 416 && have > 0) {
                    part.delete() // the partial file doesn't fit the server's any more: start over
                    return@withContext retryOrFail(downloads, part, "Server refused to resume")
                }
                if (!response.isSuccessful) {
                    return@withContext if (response.code >= 500) {
                        retryOrFail(downloads, part, "Server said ${response.code}")
                    } else {
                        fail(downloads, part, "Server said ${response.code}")
                    }
                }
                val resumed = response.code == 206 && have > 0
                downloads.setEtag(url, response.header("ETag") ?: response.header("Last-Modified"))
                val body = response.body ?: throw IOException("No body")
                val length = body.contentLength()
                val total = if (length >= 0) length + (if (resumed) have else 0) else -1
                val cap = downloads.capBytes
                if (total > 0 && downloads.usedBytes(except = url) + total > cap) {
                    return@withContext fail(downloads, part, WatchDownloads.STORAGE_FULL)
                }
                var done = if (resumed) have else 0L
                var lastReport = 0L
                downloads.setProgress(url, workId, DownloadStatus.DOWNLOADING, percent(done, total), done)
                FileOutputStream(part, resumed).use { out ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (isStopped) {
                                // Out of time (or cancelled): keep the partial file to resume from.
                                downloads.setProgress(url, workId, DownloadStatus.QUEUED, percent(done, total), done)
                                return@withContext Result.retry()
                            }
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            done += n
                            val t = System.currentTimeMillis()
                            if (t - lastReport > 1_000) {
                                lastReport = t
                                // Also catches downloads of unknown size, and others filling the space meanwhile.
                                if (downloads.usedBytes(except = url) + done > cap) {
                                    return@withContext fail(downloads, part, WatchDownloads.STORAGE_FULL)
                                }
                                if (!downloads.isCurrent(url, workId)) {
                                    part.delete()
                                    return@withContext Result.success() // deleted or replaced meanwhile
                                }
                                downloads.setProgress(url, workId, DownloadStatus.DOWNLOADING, percent(done, total), done)
                            }
                        }
                    }
                }
                if (!downloads.finish(url, workId, part)) {
                    if (downloads.isCurrent(url, workId)) throw IOException("Couldn't move the download into place")
                }
                Result.success()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            if (isStopped) return@withContext Result.retry()
            Log.w(TAG, "Download failed: ${e.message}")
            retryOrFail(downloads, part, e.message ?: "Network error")
        } finally {
            cancelHook?.dispose()
        }
    }

    private suspend fun retryOrFail(downloads: WatchDownloads, part: java.io.File, error: String): Result {
        if (runAttemptCount + 1 >= MAX_ATTEMPTS) return fail(downloads, part, error)
        downloads.setProgress(url, workId, DownloadStatus.QUEUED, 0, if (part.exists()) part.length() else 0, error)
        return Result.retry()
    }

    private suspend fun fail(downloads: WatchDownloads, part: java.io.File, error: String): Result {
        part.delete()
        downloads.setProgress(url, workId, DownloadStatus.FAILED, 0, 0, error)
        return Result.failure()
    }

    /** Asks the system to bring up Wi-Fi; null if it doesn't come within a few seconds. */
    private suspend fun requestWifi(cm: ConnectivityManager): Pair<Network, ConnectivityManager.NetworkCallback>? {
        var callback: ConnectivityManager.NetworkCallback? = null
        val network = withTimeoutOrNull(WIFI_WAIT_MS) {
            suspendCancellableCoroutine<Network> { cont ->
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (cont.isActive) cont.resume(network)
                    }
                }
                callback = cb
                // Never leave the Wi-Fi request behind if the wait is cancelled.
                cont.invokeOnCancellation { runCatching { cm.unregisterNetworkCallback(cb) } }
                cm.requestNetwork(
                    NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build(),
                    cb,
                )
            }
        }
        val cb = callback ?: return null
        return network?.let { it to cb }
    }

    private fun percent(done: Long, total: Long): Int = if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else -1

    companion object {
        const val KEY_URL = "url"
        const val KEY_AUTO = "auto"
        private const val TAG = "WatchDownload"
        private const val CHANNEL = "downloads"
        private const val NOTIFICATION_BASE = 20_000
        private const val WIFI_WAIT_MS = 10_000L
        private const val MAX_ATTEMPTS = 5
    }
}
