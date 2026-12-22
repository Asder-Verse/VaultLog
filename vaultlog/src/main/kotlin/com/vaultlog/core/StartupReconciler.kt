package com.vaultlog.core

import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.vaultlog.UploadOptions
import com.vaultlog.model.SessionMeta
import com.vaultlog.store.SessionStore
import com.vaultlog.upload.UploadScheduler
import com.vaultlog.upload.UploadWorker
import java.io.File

/**
 * Runs once per process start, off the main thread. Handles what cannot be
 * handled in-process at death time:
 *  - retention + quota pruning,
 *  - attributing exit reasons to previous sessions (ANR and native crashes are
 *    only visible post-mortem via ApplicationExitInfo; Java crashes are
 *    corroborated by Crashlytics' didCrashOnPreviousExecution),
 *  - queueing full-log upload for sessions that died abnormally.
 */
internal class StartupReconciler(
    private val context: Context,
    private val store: SessionStore,
    private val uploaderConfigured: Boolean,
    private val autoUploadCrashSessions: Boolean,
    private val uploadOptions: UploadOptions,
    private val isEnabled: () -> Boolean = { true },
) {
    fun run() {
        store.pruneAtStartup(context)
        deleteStaleUploadFiles()

        val exitInfos = historicalExits()
        val sealed = SessionStore.sessionDirs(context)
            .filterNot(SessionStore::isLive)
        var newestMain: Pair<File, String?>? = null

        for (dir in sealed) {
            val meta = SessionStore.readMeta(dir) ?: continue
            var reason = meta.exitReason
            if (reason == null) {
                reason = exitOf(meta, exitInfos)?.let(::mapReason)
                reason?.let { SessionStore.markExitReason(dir, it) }
            }
            if (meta.processName == "main") newestMain = dir to reason
            maybeEnqueue(dir, reason)
        }

        newestMain?.let { (dir, reason) ->
            if (reason == null && crashlyticsSawCrash()) {
                SessionStore.markExitReason(dir, "crash")
                maybeEnqueue(dir, "crash")
            }
        }
    }

    /** The exit that ended this session: same process, first one after it started. */
    private fun exitOf(meta: SessionMeta, exits: List<ApplicationExitInfo>): ApplicationExitInfo? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return exits.filter {
            suffixOf(it.processName) == meta.processName &&
                it.timestamp >= meta.startedAtEpochMillis &&
                (meta.pid == null || it.pid == meta.pid)
        }.minByOrNull { it.timestamp }
    }

    /** Fallback for API levels below 30, which have no ApplicationExitInfo. */
    private fun crashlyticsSawCrash(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R && store.processName == "main" &&
            runCatching { FirebaseCrashlytics.getInstance().didCrashOnPreviousExecution() }
                .getOrDefault(false)

    /** Removes decrypted upload files orphaned by a process kill mid-upload. */
    private fun deleteStaleUploadFiles() {
        val cutoff = System.currentTimeMillis() - 3_600_000L
        UploadWorker.tempFiles(context).filter { it.lastModified() < cutoff }.forEach { it.delete() }
    }

    private fun maybeEnqueue(dir: File, reason: String?) {
        if (!uploaderConfigured || !autoUploadCrashSessions || !isEnabled()) return
        if (reason !in ABNORMAL) return
        if (SessionStore.isUploaded(dir)) return
        val sessionId = dir.name.substringBefore("__")
        UploadScheduler.enqueue(context, sessionId, uploadOptions)
    }

    private fun historicalExits(): List<ApplicationExitInfo> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                am.getHistoricalProcessExitReasons(null, 0, 16)
            }.getOrDefault(emptyList())
        } else emptyList()

    private fun mapReason(info: ApplicationExitInfo): String? = when (info.reason) {
        ApplicationExitInfo.REASON_CRASH -> "crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "native"
        ApplicationExitInfo.REASON_ANR -> "anr"
        ApplicationExitInfo.REASON_LOW_MEMORY -> killReason(info, "low_memory")
        ApplicationExitInfo.REASON_SIGNALED,
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
        -> killReason(info, "killed")
        else -> null
    }

    /** Android routinely kills background apps, so those get a label that is not auto-uploaded. */
    private fun killReason(info: ApplicationExitInfo, whenVisible: String): String =
        if (info.importance <= RunningAppProcessInfo.IMPORTANCE_VISIBLE) whenVisible
        else "background_kill"

    private fun suffixOf(processName: String): String =
        if (processName == context.packageName) "main"
        else processName.substringAfter(':', processName)
            .replace(Regex("[^A-Za-z0-9._-]"), "_")

    private companion object {
        val ABNORMAL = setOf("crash", "anr", "native", "low_memory", "killed")
    }
}
