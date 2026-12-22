package com.vaultlog.model

/** Log severity. Mirrors android.util.Log priorities. */
public enum class LogLevel(internal val priority: Int, internal val letter: Char) {
    VERBOSE(2, 'V'),
    DEBUG(3, 'D'),
    INFO(4, 'I'),
    WARN(5, 'W'),
    ERROR(6, 'E');

    internal companion object {
        internal fun fromPriority(priority: Int): LogLevel =
            entries.lastOrNull { it.priority <= priority } ?: VERBOSE
    }
}

/** One captured log line. Internal on-disk unit; never exposed on the public API. */
internal class LogEntry(
    val seq: Long,
    val epochMillis: Long,
    val level: LogLevel,
    val tag: String,
    var message: String,
    val threadName: String,
    var stackTrace: String?,
)

/**
 * Metadata for one logging session (one process, one cold start).
 * [sessionId] equals the `vaultlog_session_id` custom key stamped on every
 * Crashlytics report of that session — it is the correlation key end to end.
 */
public class SessionMeta(
    public val sessionId: String,
    public val processName: String,
    public val appVersion: String,
    public val startedAtEpochMillis: Long,
    /** crash, anr, native, low_memory, killed, background_kill; null while unknown or clean. */
    public val exitReason: String?,
    internal val pid: Int? = null,
)

/** Outcome of a [com.vaultlog.upload.LogUploader.upload] attempt. */
public sealed class UploadResult {
    /** Delivered; the session is marked uploaded and left to age out per retention. */
    public object Success : UploadResult()

    /** Transient failure; WorkManager retries with exponential backoff. */
    public class Retry(public val cause: Throwable? = null) : UploadResult()

    /** Permanent failure; the attempt is abandoned (file still ages out normally). */
    public class Fail(public val cause: Throwable? = null) : UploadResult()
}
