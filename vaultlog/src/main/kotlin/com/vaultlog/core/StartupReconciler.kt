package com.vaultlog.core

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.vaultlog.UploadOptions
import com.vaultlog.store.SessionStore
import com.vaultlog.upload.UploadScheduler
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
) {
    fun run() {
        store.pruneAtStartup(context)

        val exitInfos = historicalExits()
        val crashedPreviously = runCatching {
            FirebaseCrashlytics.getInstance().didCrashOnPreviousExecution()
        }.getOrDefault(false)

        val sealed = SessionStore.sessionDirs(context)
            .filterNot { it.name.startsWith("${store.sessionId}__") }
        var newestUnattributedMain: File? = null

        for (dir in sealed) {
            val meta = SessionStore.readMeta(dir) ?: continue
            var reason = meta.exitReason
            if (reason == null) {
                reason = exitInfos.firstOrNull {
                    suffixOf(it.processName) == meta.processName &&
                        it.timestamp >= meta.startedAtEpochMillis
                }?.let(::mapReason)
                reason?.let { SessionStore.markExitReason(dir, it) }
                if (reason == null && meta.processName == "main") newestUnattributedMain = dir
            }
            maybeEnqueue(dir, reason)
        }

        // API < 30 fallback: Crashlytics knows the last execution crashed but we
        // couldn't attribute it — blame the newest unattributed main session.
        if (crashedPreviously) {
            newestUnattributedMain?.let {
                SessionStore.markExitReason(it, "crash")
                maybeEnqueue(it, "crash")
            }
        }
    }

    private fun maybeEnqueue(dir: File, reason: String?) {
        if (!uploaderConfigured || !autoUploadCrashSessions) return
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
        else -> null
    }

    private fun suffixOf(processName: String): String =
        if (processName == context.packageName) "main"
        else processName.substringAfter(':', processName)
            .replace(Regex("[^A-Za-z0-9._-]"), "_")

    private companion object {
        val ABNORMAL = setOf("crash", "anr", "native")
    }
}
