package com.podlistener.download

import android.net.Uri
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.podlistener.data.db.AppDatabase
import com.podlistener.data.db.DownloadState
import com.podlistener.data.db.EpisodeEntity
import com.podlistener.data.db.EpisodeWithFeed
import kotlinx.coroutines.flow.Flow
import java.io.File
import java.util.concurrent.TimeUnit

class DownloadRepository(
    private val db: AppDatabase,
    val files: EpisodeFiles,
    private val allowMobileData: () -> Boolean = { true },
    private val workManager: () -> WorkManager,
) {
    private val episodes = db.episodeDao()

    fun observeDownloads(): Flow<List<EpisodeWithFeed>> = episodes.observeDownloads()

    suspend fun enqueue(episodeId: Long) {
        val episode = episodes.get(episodeId) ?: return
        if (episode.downloadState == DownloadState.DOWNLOADED && localFile(episode) != null) return
        episodes.setDownloadState(episodeId, DownloadState.QUEUED, 0)
        val request = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(workDataOf(DownloadWorker.KEY_EPISODE_ID to episodeId))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(if (allowMobileData()) NetworkType.CONNECTED else NetworkType.UNMETERED)
                    .build(),
            )
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .addTag(DownloadWorker.TAG)
            .build()
        workManager().enqueueUniqueWork(workName(episodeId), ExistingWorkPolicy.KEEP, request)
    }

    /** Cancels a queued or running download and throws away what was fetched. */
    suspend fun cancel(episodeId: Long) {
        // State first: the worker checks it to tell a user cancel from a system stop.
        episodes.clearDownload(episodeId)
        workManager().cancelUniqueWork(workName(episodeId))
        files.deletePartial(episodeId)
    }

    suspend fun delete(episodeId: Long) {
        val episode = episodes.get(episodeId) ?: return
        files.delete(episode.downloadPath)
        episodes.clearDownload(episodeId)
    }

    /** Removes the file of a finished download; leaves queued/running downloads alone. */
    suspend fun deleteIfDownloaded(episodeId: Long) {
        if (episodes.get(episodeId)?.downloadState == DownloadState.DOWNLOADED) delete(episodeId)
    }

    /** What the player should open: the downloaded file if it's really there, else the stream. */
    fun playbackUri(episode: EpisodeEntity): String =
        localFile(episode)?.let { Uri.fromFile(it).toString() } ?: episode.mediaUrl

    private fun localFile(episode: EpisodeEntity): File? {
        if (episode.downloadState != DownloadState.DOWNLOADED) return null
        return episode.downloadPath?.let(::File)?.takeIf { it.isFile && it.length() > 0 }
    }

    companion object {
        fun workName(episodeId: Long) = "download-$episodeId"
    }
}
