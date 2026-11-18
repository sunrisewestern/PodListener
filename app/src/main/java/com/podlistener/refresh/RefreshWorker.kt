package com.podlistener.refresh

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.podlistener.PodListenerApp
import com.podlistener.notifications.Notifications
import java.util.concurrent.TimeUnit

/** Periodic background refresh of all subscriptions; notifies about new episodes. */
class RefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val repository = (applicationContext as PodListenerApp).container.feedRepository
        val summary = repository.refreshAll()
        Notifications.showNewEpisodes(applicationContext, summary.notifyEpisodeTitles)
        return Result.success()
    }

    companion object {
        const val WORK_NAME = "refresh-feeds"

        /**
         * Schedules the refresh every [hours] hours, or cancels it for 0. At app start pass
         * [replace] = false to keep an existing schedule; after a settings change pass true.
         */
        fun schedule(context: Context, hours: Int, replace: Boolean = false) {
            val workManager = WorkManager.getInstance(context)
            if (hours <= 0) {
                workManager.cancelUniqueWork(WORK_NAME)
                return
            }
            val request = PeriodicWorkRequestBuilder<RefreshWorker>(hours.toLong(), TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInitialDelay(hours.toLong(), TimeUnit.HOURS)
                .build()
            workManager.enqueueUniquePeriodicWork(
                WORK_NAME,
                if (replace) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }
    }
}
