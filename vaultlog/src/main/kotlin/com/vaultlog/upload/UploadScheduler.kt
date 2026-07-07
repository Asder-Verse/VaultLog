package com.vaultlog.upload

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.vaultlog.UploadOptions
import java.util.concurrent.TimeUnit

internal object UploadScheduler {

    const val KEY_SESSION_ID = "sessionId"

    fun enqueue(context: Context, sessionId: String, options: UploadOptions) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(
                if (options.requireUnmetered) NetworkType.UNMETERED else NetworkType.CONNECTED,
            )
            .setRequiresBatteryNotLow(options.requireBatteryNotLow)
            .build()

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
