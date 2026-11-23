package com.podlistener.refresh

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.podlistener.PodListenerApp
import com.podlistener.notifications.Notifications
import com.podlistener.settings.SettingsValues
import java.time.Duration
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.concurrent.TimeUnit

/**
 * Background refresh of all subscriptions; notifies about new episodes. Runs every few hours, or
 * once a day at a set time: then each run books the next one.
 */
class RefreshWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val container = (applicationContext as PodListenerApp).container
        val summary = container.feedRepository.refreshAll()
        Notifications.showNewEpisodes(applicationContext, summary.notifyEpisodeTitles)
        if (inputData.getBoolean(KEY_DAILY, false)) {
            // Book tomorrow's run, if the setting still says so (it may have changed meanwhile).
            val minuteOfDay = container.settings.current.refreshDailyAtMinute
            if (minuteOfDay >= 0) enqueueDaily(applicationContext, minuteOfDay, ExistingWorkPolicy.APPEND_OR_REPLACE)
        }
        return Result.success()
    }

    companion object {
        const val WORK_NAME = "refresh-feeds"
        const val DAILY_WORK_NAME = "refresh-feeds-daily"
        private const val KEY_DAILY = "daily"

        private val networkConstraint = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        /** Schedules what [values] asks for: daily at a time, every few hours, or nothing. */
        fun schedule(context: Context, values: SettingsValues, replace: Boolean = false) {
            if (values.refreshDailyAtMinute >= 0) {
                WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
                enqueueDaily(
                    context,
                    values.refreshDailyAtMinute,
                    if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
                )
            } else {
                WorkManager.getInstance(context).cancelUniqueWork(DAILY_WORK_NAME)
                schedule(context, values.refreshIntervalHours, replace)
            }
        }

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
                .setConstraints(networkConstraint)
                .setInitialDelay(hours.toLong(), TimeUnit.HOURS)
                .build()
            workManager.enqueueUniquePeriodicWork(
                WORK_NAME,
                if (replace) ExistingPeriodicWorkPolicy.UPDATE else ExistingPeriodicWorkPolicy.KEEP,
                request,
            )
        }

        private fun enqueueDaily(context: Context, minuteOfDay: Int, policy: ExistingWorkPolicy) {
            val delay = delayUntil(minuteOfDay, LocalDateTime.now())
            val request = OneTimeWorkRequestBuilder<RefreshWorker>()
                .setConstraints(networkConstraint)
                .setInitialDelay(delay.toMillis(), TimeUnit.MILLISECONDS)
                .setInputData(workDataOf(KEY_DAILY to true))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(DAILY_WORK_NAME, policy, request)
        }

        /** Time from [now] to the next [minuteOfDay] o'clock: later today, or else tomorrow. */
        fun delayUntil(minuteOfDay: Int, now: LocalDateTime): Duration {
            val at = LocalTime.of((minuteOfDay / 60).coerceIn(0, 23), (minuteOfDay % 60).coerceIn(0, 59))
            var next = now.toLocalDate().atTime(at)
            // A minute's grace: a run that starts a little early mustn't book the same time again.
            if (!next.isAfter(now.plusMinutes(1))) next = next.plusDays(1)
            return Duration.between(now, next)
        }
    }
}
