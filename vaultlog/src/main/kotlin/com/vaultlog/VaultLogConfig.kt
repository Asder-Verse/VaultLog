package com.vaultlog

import com.vaultlog.model.LogLevel
import com.vaultlog.redact.Redactor
import com.vaultlog.upload.LogUploader

/** DSL entry point: `VaultLog.init(context) { ... }` */
public class VaultLogConfigBuilder internal constructor() {

    /** Master switch. Bind to Remote Config for a remote kill switch. */
    public var enabled: Boolean = true

    /**
     * Mirror entries to logcat in debuggable builds. Turn off when the host
     * already writes to logcat itself (avoids duplicate lines).
     */
    public var logcatMirror: Boolean = true

    /** Auto-enqueue upload for sessions that ended in crash/ANR/native exit. */
    public var autoUploadCrashSessions: Boolean = true

    internal var crashlytics: CrashlyticsOptions = CrashlyticsOptions()
    internal var localStore: LocalStoreOptions = LocalStoreOptions()
    internal var upload: UploadOptions = UploadOptions()
    internal val redactors: MutableList<Redactor> = mutableListOf()
    internal var uploader: LogUploader? = null
    internal var firebase: FirebaseConnection? = null

    public fun crashlytics(block: CrashlyticsOptions.() -> Unit) {
        crashlytics.apply(block)
    }

    public fun localStore(block: LocalStoreOptions.() -> Unit) {
        localStore.apply(block)
    }

    public fun uploadConstraints(block: UploadOptions.() -> Unit) {
        upload.apply(block)
    }

    public fun redact(vararg redactor: Redactor) {
        redactors += redactor
    }

    /**
     * Integration-time choice of where full session logs are shipped:
     * `uploadTo(LogDestination.HostServer("https://api...", headers))` or
     * `uploadTo(LogDestination.FirebaseStorage())`. Not calling this (and not
     * setting [uploader]) keeps logs on-device only.
     */
    public fun uploadTo(destination: com.vaultlog.upload.LogDestination) {
        this.uploader = destination.createUploader()
    }

    /** Escape hatch for bespoke transports (presigned URLs, custom clients). */
    public fun uploader(uploader: LogUploader) {
        this.uploader = uploader
    }

    /**
     * Mode B: connect to the host's Firebase project without the google-services
     * plugin. VaultLog initializes the *default* FirebaseApp from these values if
     * (and only if) none exists — Crashlytics cannot run against a secondary app.
     */
    public fun firebase(applicationId: String, apiKey: String, projectId: String) {
        firebase = FirebaseConnection(applicationId, apiKey, projectId)
    }
}

public class CrashlyticsOptions internal constructor() {
    /**
     * Minimum level forwarded to Crashlytics. Volatile and read per entry, so
     * [VaultLog.setCrashlyticsMinLevel] takes effect immediately at runtime.
     */
    @Volatile
    public var minLevel: LogLevel = LogLevel.INFO

    /**
     * Soft byte budget kept under Crashlytics' 64 KB rotating buffer so nothing we
     * send is ever evicted. The gate rises to WARN at 80% spend, ERROR at 95%.
     */
    @Volatile
    public var budgetBytes: Int = 60_000
}

public class LocalStoreOptions internal constructor() {
    /** Global cap; evicts oldest sessions, then the live session's oldest chunks. */
    public var maxTotalBytes: Long = 20L * 1024 * 1024

    /** Sessions older than this are deleted at startup. */
    public var retentionDays: Int = 7

    /** AES-256-GCM at rest with a non-exportable Android Keystore key. */
    public var encrypted: Boolean = true

    /**
     * What to do when the Keystore fails: false (default) drops the affected
     * local logs and counts them in selfCheck(); true stores them unencrypted.
     */
    public var allowPlaintextFallback: Boolean = false

    /** A chunk file is sealed and a new one opened past this size. */
    public var chunkBytes: Int = 256 * 1024
}

public class UploadOptions internal constructor() {
    public var requireUnmetered: Boolean = true
    public var requireBatteryNotLow: Boolean = true

    /**
     * When set (and an uploader is configured), a periodic WorkManager sweep
     * uploads every sealed, not-yet-uploaded session — so ALL sessions reach
     * the backend routinely, not only crashed ones. Minimum 1 hour.
     * Null (default) = upload only on crash, ANR, or explicit calls.
     */
    public var periodicSweepHours: Long? = null
}

internal class FirebaseConnection(
    val applicationId: String,
    val apiKey: String,
    val projectId: String,
)
