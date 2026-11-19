package com.podlistener.wear.download

import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.podlistener.wear.data.DownloadEntity
import com.podlistener.wear.data.DownloadStatus
import com.podlistener.wear.data.WatchDatabase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Episode files on the watch. Files are named after a hash of the episode URL, so they outlive a
 * new library epoch. Manual downloads start at once on any network (the worker asks for Wi-Fi
 * first); auto-downloads wait for charging + unmetered network + battery not low.
 */
class WatchDownloads(
    private val db: WatchDatabase,
    private val dir: File,
    private val settings: WatchSettings,
    private val workManager: () -> WorkManager,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val dao = db.downloadDao()

    fun observeAll(): Flow<List<DownloadEntity>> = dao.observeAll()
    fun observeWantedUrls(dropPlayed: Boolean): Flow<List<String>> = dao.observeWantedUrls(dropPlayed)
    private val locks = mutableMapOf<String, Mutex>()
    private fun lock(url: String) = synchronized(locks) { locks.getOrPut(url) { Mutex() } }
    suspend fun get(url: String): DownloadEntity? = dao.get(url)
    suspend fun all(): List<DownloadEntity> = dao.all()
    suspend fun usedBytes(except: String = ""): Long = dao.usedBytes(except)
    val capBytes: Long get() = settings.current.storageCapMb * 1024L * 1024L

    fun fileFor(url: String): File = File(dir, hash(url))
    /** Each request writes its own partial file, so a stale worker can't write into a new one's. */
    fun partFor(url: String, workId: String): File = File(dir, "${hash(url)}.$workId.part")

    /** The downloaded file for [url], if it's complete and really there. */
    suspend fun playableFile(url: String): File? =
        fileFor(url).takeIf { dao.get(url)?.status == DownloadStatus.DONE.name && it.exists() }

    /**
     * Starts downloading [url] (no-op if it's already downloaded or on its way). Returns false if
     * there's no room: a manual request then shows "Storage limit reached"; an auto one is just
     * skipped, to be tried again when space frees up.
     */
    suspend fun request(url: String, auto: Boolean = false): Boolean = lock(url).withLock {
        val existing = dao.get(url)
        if (existing != null && existing.status != DownloadStatus.FAILED.name) return@withLock true
        if (usedBytes() >= capBytes) {
            if (!auto) dao.upsert(DownloadEntity(url, DownloadStatus.FAILED.name, error = STORAGE_FULL, updatedAt = now()))
            return@withLock false
        }
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(if (auto) NetworkType.UNMETERED else NetworkType.CONNECTED)
            .setRequiresCharging(auto)
            .setRequiresBatteryNotLow(auto)
            .build()
        val request = OneTimeWorkRequestBuilder<WatchDownloadWorker>()
            .setInputData(workDataOf(WatchDownloadWorker.KEY_URL to url, WatchDownloadWorker.KEY_AUTO to auto))
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(TAG)
            .apply { if (!auto) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST) }
            .build()
        existing?.let { old -> old.workId?.let { partFor(url, it).delete() } }
        dao.upsert(DownloadEntity(url, DownloadStatus.QUEUED.name, auto = auto, updatedAt = now(), workId = request.id.toString()))
        workManager().enqueueUniqueWork(workName(url), ExistingWorkPolicy.REPLACE, request)
        true
    }

    /** Stops a download and deletes its files (also a finished one). */
    suspend fun delete(url: String) = lock(url).withLock {
        dao.delete(url) // first: a worker still running sees it's no longer wanted
        workManager().cancelUniqueWork(workName(url))
        val prefix = hash(url)
        dir.listFiles { f -> f.name.startsWith(prefix) }?.forEach { it.delete() }
    }

    /** Deletes every download except [keepUrl] (the one playing). */
    suspend fun deleteAll(keepUrl: String? = null) {
        dao.all().filter { it.mediaUrl != keepUrl }.forEach { delete(it.mediaUrl) }
        val keep = keepUrl?.let { hash(it) }
        dir.listFiles()?.filter { keep == null || !it.name.startsWith(keep) }?.forEach { it.delete() } // anything left behind
    }

    /**
     * The worker [workId] finished [part]: moves it into place if that worker is still the one
     * responsible (not cancelled or replaced meanwhile). Returns false if it wasn't.
     */
    suspend fun finish(url: String, workId: String, part: File): Boolean = lock(url).withLock {
        val row = dao.get(url)
        if (row == null || row.workId != workId) {
            part.delete()
            return@withLock false
        }
        val file = fileFor(url)
        if (!part.renameTo(file)) return@withLock false
        dao.update(url, DownloadStatus.DONE.name, 100, file.length(), null, now())
        true
    }

    suspend fun isCurrent(url: String, workId: String): Boolean = dao.get(url)?.workId == workId
    suspend fun setEtag(url: String, etag: String?) = dao.setEtag(url, etag)

    /** Updates the row, but only for the worker still responsible for it. */
    suspend fun setProgress(url: String, workId: String, status: DownloadStatus, progress: Int, bytes: Long, error: String? = null) {
        if (dao.get(url)?.workId == workId) dao.update(url, status.name, progress, bytes, error, now())
    }

    companion object {
        const val TAG = "watch-download"
        const val STORAGE_FULL = "Storage limit reached"
        fun workName(url: String) = "download-${hash(url)}"
        fun hash(url: String): String =
            MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }.take(40)
    }
}
