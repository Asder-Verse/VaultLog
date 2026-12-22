package com.vaultlog.upload

import android.content.Context
import android.util.Log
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
    private const val UPLOAD_TAG = "vaultlog-upload"

    private fun constraints(options: UploadOptions): Constraints =
        Constraints.Builder()
            .setRequiredNetworkType(
                if (options.requireUnmetered) NetworkType.UNMETERED else NetworkType.CONNECTED,
            )
            .setRequiresBatteryNotLow(options.requireBatteryNotLow)
            .build()

    /**
     * Runs [block] if WorkManager is usable here. Secondary processes often have
     * none; their sessions are uploaded by the main process at its next start.
     */
    private fun withWorkManager(context: Context, block: (WorkManager) -> Unit) {
        runCatching { block(WorkManager.getInstance(context)) }
            .onFailure { Log.w("VaultLog", "WorkManager unavailable, upload not scheduled or cancelled", it) }
    }

    /** Routine shipping of all sealed sessions; see [UploadOptions.periodicSweepHours]. */
    fun schedulePeriodicSweep(context: Context, everyHours: Long, options: UploadOptions) {
        val request = PeriodicWorkRequestBuilder<SweepWorker>(
            everyHours.coerceAtLeast(1), TimeUnit.HOURS,
        )
            .setConstraints(constraints(options))
            .build()
        withWorkManager(context) {
            it.enqueueUniquePeriodicWork("vaultlog-sweep", ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }

    /** Cancels queued session uploads; the periodic sweep stays scheduled. */
    fun cancelUploads(context: Context) {
        withWorkManager(context) { it.cancelAllWorkByTag(UPLOAD_TAG) }
    }

    fun enqueue(context: Context, sessionId: String, options: UploadOptions) {
        val constraints = constraints(options)

        val request = OneTimeWorkRequestBuilder<UploadWorker>()
            .addTag(UPLOAD_TAG)
            .setInputData(workDataOf(KEY_SESSION_ID to sessionId))
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()

        withWorkManager(context) {
            it.enqueueUniqueWork("vaultlog-upload-$sessionId", ExistingWorkPolicy.KEEP, request)
        }
    }
}
