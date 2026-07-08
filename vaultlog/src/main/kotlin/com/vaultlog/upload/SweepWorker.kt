package com.vaultlog.upload

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.vaultlog.VaultLog

/**
 * Periodic sweep: enqueues upload work for every sealed, not-yet-uploaded
 * session. Scheduled by [UploadScheduler.schedulePeriodicSweep] when the host
 * sets `uploadConstraints { periodicSweepHours = n }`. The live session is
 * intentionally excluded — it uploads after it seals (next sweep), on crash,
 * or via an explicit uploadCurrentSession() call.
 */
internal class SweepWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        // Workers only run in a started process, so init has normally happened;
        // if not, the next period retries naturally.
        VaultLog.internalsOrNull()?.uploader ?: return Result.success()
        VaultLog.uploadPendingSessions()
        return Result.success()
    }
}
