package com.vaultlog.upload

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.vaultlog.UploadOptions
import java.util.concurrent.TimeUnit

internal object UploadScheduler {

    const val KEY_SESSION_ID = "sessionId"

    private fun constraints(options: UploadOptions): Constraints =
        Constraints.Builder()
            .setRequiredNetworkType(
                if (options.requireUnmetered) NetworkType.UNMETERED else NetworkType.CONNECTED,
            )
            .setRequiresBatteryNotLow(options.requireBatteryNotLow)
            .build()

    /** Routine shipping of all sealed sessions; see [UploadOptions.periodicSweepHours]. */
    fun schedulePeriodicSweep(context: Context, everyHours: Long, options: UploadOptions) {
        val request = PeriodicWorkRequestBuilder<SweepWorker>(
            everyHours.coerceAtLeast(1), TimeUnit.HOURS,
        )
            .setConstraints(constraints(options))
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            "vaultlog-sweep",
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    fun enqueue(context: Context, sessionId: String, options: UploadOptions) {
        val constraints = constraints(options)

        val request = OneTimeWorkRequestBuilder<UploadWorker>()
            .setInputData(workDataOf(KEY_SESSION_ID to sessionId))
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            "vaultlog-upload-$sessionId",
            ExistingWorkPolicy.KEEP,
            request,
        )
    }
}
