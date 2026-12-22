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
                if (read.readable == 0) {
                    report(internals, "failed (logs unreadable)")
                    return Result.failure()
                }
            }
            return when (val result = runCatching { uploader.upload(meta, gz) }
                .getOrElse { UploadResult.Retry(it) }) {
                is UploadResult.Success -> {
                    if (!wasLive) SessionStore.markUploaded(dir)
                    report(internals, "ok")
                    Result.success()
                }
                is UploadResult.Retry -> {
                    val willRetry = runAttemptCount < MAX_ATTEMPTS
                    report(internals, if (willRetry) "retrying" else "failed", result.cause)
                    if (willRetry) Result.retry() else Result.failure()
                }
                is UploadResult.Fail -> {
                    report(internals, "failed", result.cause)
                    Result.failure()
                }
            }
        } finally {
            gz.delete()
        }
    }

    /** Keeps the outcome for selfCheck() and logs a warning unless it succeeded. */
    private fun report(internals: VaultLog.Internals, outcome: String, cause: Throwable? = null) {
        val detail = cause?.let {
            " (${it.javaClass.simpleName}: ${it.message?.lineSequence()?.first()?.take(200)})"
        }.orEmpty()
        val status = internals.pipeline.redact(outcome + detail)
        internals.lastUpload = status
        if (outcome != "ok") Log.w("VaultLog", "upload $status")
    }

    companion object {
        private const val MAX_ATTEMPTS = 5

        /** Decrypted upload files, normally deleted as soon as an upload ends. */
        fun tempFiles(context: Context): List<File> =
            context.cacheDir.listFiles { f ->
                f.name.startsWith("vaultlog-") && f.name.endsWith(".jsonl.gz")
            }.orEmpty().toList()
    }
}
