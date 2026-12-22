package com.vaultlog.upload

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.vaultlog.VaultLog
import com.vaultlog.model.UploadResult
import com.vaultlog.store.SessionStore
import java.io.File
import java.util.zip.GZIPOutputStream

/**
 * Decrypts a sealed session into a gzip temp file and hands it to the host's
 * [LogUploader]. Constraints, retry and backoff are owned by WorkManager.
 */
internal class UploadWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        // Init happens in Application.onCreate, which precedes any worker; a miss
        // here is a transient ordering race, not a failure.
        val internals = VaultLog.internalsOrNull() ?: return Result.retry()
        val uploader = internals.uploader ?: return Result.failure()
        if (!VaultLog.isEnabled) return Result.failure()
        val sessionId = inputData.getString(UploadScheduler.KEY_SESSION_ID)
            ?: return Result.failure()
        val dir = SessionStore.findSessionDir(applicationContext, sessionId)
            ?: return Result.failure() // aged out — nothing to do
        val meta = SessionStore.readMeta(dir) ?: return Result.failure()

        val gz = File(applicationContext.cacheDir, "vaultlog-$sessionId.jsonl.gz")
        try {
            val wasLive = SessionStore.isLive(dir)
            val read = GZIPOutputStream(gz.outputStream().buffered()).use { out ->
                SessionStore.readSessionTo(dir, internals.crypto, out)
            }
            if (read.unreadable > 0) {
                Log.w("VaultLog", "session $sessionId: ${read.unreadable} unreadable frames")
                if (read.readable == 0) return Result.failure()
            }
            return when (val result = runCatching { uploader.upload(meta, gz) }
                .getOrElse { UploadResult.Retry(it) }) {
                is UploadResult.Success -> {
                    if (!wasLive) SessionStore.markUploaded(dir)
                    Result.success()
                }
                is UploadResult.Retry ->
                    if (runAttemptCount < MAX_ATTEMPTS) Result.retry() else Result.failure()
                is UploadResult.Fail -> Result.failure()
            }
        } finally {
            gz.delete()
        }
    }

    private companion object {
        const val MAX_ATTEMPTS = 5
    }
}
