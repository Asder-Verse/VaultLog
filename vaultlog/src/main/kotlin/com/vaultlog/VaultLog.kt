package com.vaultlog

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.os.Bundle
import android.util.Log
import com.vaultlog.core.CrashHandler
import com.vaultlog.core.LogPipeline
import com.vaultlog.core.ProcessName
import com.vaultlog.core.SessionIds
import com.vaultlog.core.StartupReconciler
import com.vaultlog.model.LogLevel
import com.vaultlog.redact.redactedWith
import com.vaultlog.sink.CrashlyticsSink
import com.vaultlog.sink.LogSink
import com.vaultlog.sink.LogcatSink
import com.vaultlog.store.Crypto
import com.vaultlog.store.SessionStore
import com.vaultlog.upload.LogUploader
import com.vaultlog.upload.UploadScheduler
import com.vaultlog.upload.UploadWorker
import java.io.File
import kotlin.concurrent.thread

/**
 * Loss-proof logging companion for Firebase Crashlytics.
 *
 * Every accepted log line is persisted to an encrypted on-device store (the
 * source of truth); a budget-managed subset is forwarded to Crashlytics so
 * reports stay rich without ever overflowing its 64 KB per-session buffer; the
 * complete session log is retrievable via the `vaultlog_session_id` custom key
 * stamped on every report.
 *
 * Call [init] once in [Application.onCreate], in every process. All logging
 * methods are fire-and-forget, safe on any thread, and no-ops before init —
 * the library never crashes or blocks its host.
 */
public object VaultLog {

    internal class Internals(
        val appContext: Context,
        val pipeline: LogPipeline,
        val store: SessionStore,
        val crypto: Crypto,
        val crashlyticsSink: CrashlyticsSink?,
        val crashlyticsOptions: CrashlyticsOptions,
        val uploader: LogUploader?,
        val uploadOptions: UploadOptions,
    ) {
        @Volatile var lastUpload: String = "none"
    }

    @Volatile private var internals: Internals? = null
    @Volatile private var enabled: Boolean = true

    internal val isEnabled: Boolean get() = enabled

    @JvmStatic
    @JvmOverloads
    public fun init(context: Context, configure: VaultLogConfigBuilder.() -> Unit = {}) {
        if (internals != null) return
        synchronized(this) {
            if (internals != null) return
            val app = context.applicationContext
            val builder = VaultLogConfigBuilder().apply(configure)
            enabled = builder.enabled && !switchedOffFile(app).exists()

            val sessionStart = System.currentTimeMillis()
            val sessionId = SessionIds.new(sessionStart)
            val crypto = if (builder.localStore.encrypted) {
                Crypto.create(
                    lockFile = File(SessionStore.rootDir(app), "key.lock"),
                    allowPlaintext = builder.localStore.allowPlaintextFallback,
                )
            } else {
                Crypto.disabled()
            }
            val appVersion = runCatching {
                app.packageManager.getPackageInfo(app.packageName, 0).versionName
            }.getOrNull() ?: "?"

            val store = SessionStore(
                context = app,
                options = builder.localStore,
                crypto = crypto,
                sessionId = sessionId,
                processSuffix = ProcessName.suffix(app.packageName),
                appVersion = appVersion,
            )

            // Attaches to the host's default FirebaseApp (Mode A), initializes it
            // from options (Mode B), or stays dormant without Firebase (Mode C).
            val crashlyticsSink = CrashlyticsSink.create(
                app, builder.firebase, builder.crashlytics, sessionId, sessionStart,
            )

            val sinks = buildList<LogSink> {
                crashlyticsSink?.let(::add)
                val debuggable = app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
                if (builder.logcatMirror && debuggable) add(LogcatSink())
            }

            val pipeline = LogPipeline(store, sinks, builder.redactors.toList())
            internals = Internals(
                app, pipeline, store, crypto, crashlyticsSink,
                builder.crashlytics, builder.uploader, builder.upload,
            )

            // Installed after Firebase init so Crashlytics' handler is our delegate:
            // chain = VaultLog (flush) -> Crashlytics (report) -> system.
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler(CrashHandler(pipeline, store, ::enabled, previous))

            registerFlushHooks(app, pipeline)

            // Routine backend shipping of all sessions, if the host opted in.
            if (builder.uploader != null) {
                builder.upload.periodicSweepHours?.let { hours ->
                    UploadScheduler.schedulePeriodicSweep(app, hours, builder.upload)
                }
            }

            thread(name = "vaultlog-reconcile", isDaemon = true) {
                runCatching {
                    StartupReconciler(
                        context = app,
                        store = store,
                        uploaderConfigured = builder.uploader != null,
                        autoUploadCrashSessions = builder.autoUploadCrashSessions,
                        uploadOptions = builder.upload,
                        isEnabled = ::enabled,
                    ).run()
                }
            }
        }
    }

    // ---- logging ----------------------------------------------------------

    @JvmStatic
    @JvmOverloads
    public fun v(tag: String, message: String, throwable: Throwable? = null) {
        log(LogLevel.VERBOSE, tag, message, throwable)
    }

    @JvmStatic
    @JvmOverloads
    public fun d(tag: String, message: String, throwable: Throwable? = null) {
        log(LogLevel.DEBUG, tag, message, throwable)
    }

    @JvmStatic
    @JvmOverloads
    public fun i(tag: String, message: String, throwable: Throwable? = null) {
        log(LogLevel.INFO, tag, message, throwable)
    }

    @JvmStatic
    @JvmOverloads
    public fun w(tag: String, message: String, throwable: Throwable? = null) {
        log(LogLevel.WARN, tag, message, throwable)
    }

    @JvmStatic
    @JvmOverloads
    public fun e(tag: String, message: String, throwable: Throwable? = null) {
        log(LogLevel.ERROR, tag, message, throwable)
    }

    @JvmStatic
    @JvmOverloads
    public fun log(level: LogLevel, tag: String, message: String, throwable: Throwable? = null) {
        if (!enabled) return
        internals?.pipeline?.offer(level, tag, message, throwable)
    }

    /**
     * Non-fatal that respects Crashlytics' 8-per-session store: the first
     * occurrence per [fingerprint] is recorded as a real non-fatal, repeats
     * are persisted locally and surfaced as counted log lines. If a redactor
     * changes an exception message, Crashlytics gets a redacted copy instead.
     */
    @JvmStatic
    public fun issue(fingerprint: String, throwable: Throwable) {
        if (!enabled) return
        val ints = internals ?: return
        ints.pipeline.offer(LogLevel.ERROR, "Issue", "issue[$fingerprint]", throwable)
        ints.crashlyticsSink?.issue(fingerprint) { throwable.redactedWith(ints.pipeline::redact) }
    }

    // ---- context ----------------------------------------------------------

    @JvmStatic
    public fun setUser(userId: String) {
        if (!enabled) return
        val ints = internals ?: return
        ints.crashlyticsSink?.setUser(userId)
        ints.store.setUser(userId)
        ints.pipeline.saveMeta()
    }

    @JvmStatic
    public fun key(key: String, value: String) {
        if (!enabled) return
        val ints = internals ?: return
        ints.crashlyticsSink?.setKey(key, value)
        ints.store.setKey(key, value)
        ints.pipeline.saveMeta()
    }

    /**
     * Kill switch: when off, nothing is logged (crashes included), no upload runs,
     * and [setUser] and [key] are ignored; call them again after switching back on.
     * Call after [init]. Switching off survives restarts, even if init sets
     * `enabled = true`, until this is called with true.
     */
    @JvmStatic
    public fun setEnabled(value: Boolean) {
        synchronized(this) {
            enabled = value
            val file = switchedOffFile(internals?.appContext ?: return)
            runCatching {
                if (value) file.delete() else file.createNewFile()
                check(file.exists() != value)
            }.onFailure { Log.w("VaultLog", "kill switch not saved for the next start", it) }
        }
    }

    private fun switchedOffFile(context: Context) = File(SessionStore.rootDir(context), "disabled")

    /**
     * Deletes all on-device logs, the user ID and custom keys, and cancels queued
     * uploads; call it on logout or account removal. Works while disabled. An upload
     * already running may finish, and Crashlytics and uploaded copies are untouched.
     * False if it timed out or something remains, such as another process's live session.
     */
    @JvmStatic
    @JvmOverloads
    public fun clearLogs(timeoutMs: Long = 2_000): Boolean {
        val ints = internals ?: return false
        UploadScheduler.cancelUploads(ints.appContext)
        UploadWorker.tempFiles(ints.appContext).forEach { it.delete() }
        return ints.pipeline.clear(timeoutMs)
    }

    /**
     * Runtime control: raise/lower what gets forwarded to Crashlytics without a
     * release (bind to the host's server-driven flags). Takes effect on the next
     * log call; local persistence is unaffected. Storage knobs (quota, retention,
     * encryption) are deliberately init-only.
     */
    @JvmStatic
    public fun setCrashlyticsMinLevel(level: LogLevel) {
        internals?.crashlyticsOptions?.minLevel = level
    }

    /** Correlation key stamped on this session's Crashlytics reports. */
    @JvmStatic
    public val sessionId: String?
        get() = internals?.store?.sessionId

    // ---- retrieval --------------------------------------------------------

    /** Uploads the live session as-is (wire to a "Report a problem" action). */
    @JvmStatic
    public fun uploadCurrentSession() {
        if (!enabled) return
        val ints = internals ?: return
        if (ints.uploader == null) return
        ints.pipeline.flush(timeoutMs = 2_000)
        UploadScheduler.enqueue(ints.appContext, ints.store.sessionId, ints.uploadOptions)
    }

    /** Uploads all sealed, not-yet-uploaded sessions (wire to a remote pull flag). */
    @JvmStatic
    public fun uploadPendingSessions() {
        if (!enabled) return
        val ints = internals ?: return
        if (ints.uploader == null) return
        for (dir in SessionStore.sessionDirs(ints.appContext)) {
            if (SessionStore.isLive(dir)) continue
            if (SessionStore.isUploaded(dir)) continue
            UploadScheduler.enqueue(ints.appContext, dir.name.substringBefore("__"), ints.uploadOptions)
        }
    }

    /** Forces pending entries to disk; true if it completed within the timeout. */
    @JvmStatic
    @JvmOverloads
    public fun flush(timeoutMs: Long = 2_000): Boolean =
        internals?.pipeline?.flush(timeoutMs) ?: false

    /**
     * One-line integration status; also emitted at INFO through the pipeline.
     * `uploader` only says a destination is set. `lastUpload` is the result of the
     * latest attempt since app start: none, ok, retrying or failed, with the cause.
     */
    @JvmStatic
    public fun selfCheck(): String {
        val ints = internals
            ?: return "VaultLog NOT INITIALIZED — call VaultLog.init in Application.onCreate"
        val status = "VaultLog ok enabled=$enabled session=${ints.store.sessionId} " +
            "crashlytics=${ints.crashlyticsSink != null} encrypted=${ints.crypto.available} " +
            "uploader=${ints.uploader != null} lastUpload=${ints.lastUpload} " +
            "dropped=${ints.pipeline.droppedCount.get()}"
        i("VaultLog", status)
        return status
    }

    internal fun internalsOrNull(): Internals? = internals

    // ---- flush hooks ------------------------------------------------------

    private fun registerFlushHooks(app: Context, pipeline: LogPipeline) {
        (app as? Application)?.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityStopped(activity: Activity) {
                    pipeline.flush(timeoutMs = 0) // request, don't wait
                }
                override fun onActivityCreated(a: Activity, b: Bundle?) {}
                override fun onActivityStarted(a: Activity) {}
                override fun onActivityResumed(a: Activity) {}
                override fun onActivityPaused(a: Activity) {}
                override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
                override fun onActivityDestroyed(a: Activity) {}
            },
        )
        app.registerComponentCallbacks(object : ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) {
                pipeline.flush(timeoutMs = 0)
            }
            override fun onConfigurationChanged(newConfig: Configuration) {}
            @Deprecated("Deprecated in ComponentCallbacks")
            override fun onLowMemory() {
                pipeline.flush(timeoutMs = 0)
            }
        })
    }
}
