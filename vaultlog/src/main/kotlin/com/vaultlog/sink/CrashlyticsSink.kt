package com.vaultlog.sink

import android.content.Context
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.crashlytics.FirebaseCrashlytics
import com.vaultlog.CrashlyticsOptions
import com.vaultlog.FirebaseConnection
import com.vaultlog.model.LogEntry
import com.vaultlog.model.LogLevel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Budget-managed forwarding into Crashlytics' 64 KB rotating log buffer.
 *
 * Strategy: stay *under* the buffer so Crashlytics never evicts what we send.
 * Level gate (default INFO+) -> compact encoding (delta seconds, level letter)
 * -> consecutive-duplicate suppression -> byte accounting with a rising gate
 * (WARN at 80% spend, ERROR at 95%).
 *
 * Non-fatals: Crashlytics stores only the 8 most recent recorded exceptions
 * per session, so [issue] reports the first occurrence per fingerprint and
 * turns repeats into counted log lines.
 */
internal class CrashlyticsSink(
    private val crashlytics: FirebaseCrashlytics,
    private val options: CrashlyticsOptions,
    sessionId: String,
    private val sessionStartMillis: Long,
) : LogSink {

    private val spent = AtomicInteger(0)
    private val issueCounts = ConcurrentHashMap<String, AtomicInteger>()

    @Volatile private var lastLine: String? = null
    @Volatile private var repeats = 0

    init {
        crashlytics.setCustomKey(SESSION_KEY, sessionId)
    }

    override fun offer(entry: LogEntry) {
        if (entry.level < effectiveGate()) return
        val line = encode(entry)
        if (line == lastLine) {
            repeats++
            return
        }
        flushRepeats()
        lastLine = line
        send(line)
        entry.stackTrace?.let { send(it.lineSequence().take(6).joinToString("\n")) }
    }

    /** First occurrence per fingerprint becomes a real non-fatal; repeats become counted lines. */
    fun issue(fingerprint: String, throwable: () -> Throwable) {
        val count = issueCounts.getOrPut(fingerprint) { AtomicInteger(0) }.incrementAndGet()
        if (count == 1) {
            crashlytics.setCustomKey("vaultlog_issue_last", fingerprint)
            crashlytics.recordException(throwable())
        } else if (Integer.bitCount(count) == 1) { // 2, 4, 8, ... keep budget flat
            send("issue[$fingerprint] repeated x$count")
        }
    }

    fun setUser(userId: String) = crashlytics.setUserId(userId)

    fun setKey(key: String, value: String) = crashlytics.setCustomKey(key, value)

    private fun effectiveGate(): LogLevel {
        val used = spent.get()
        return when {
            used >= options.budgetBytes * 95 / 100 -> LogLevel.ERROR
            used >= options.budgetBytes * 80 / 100 -> maxOf(LogLevel.WARN, options.minLevel)
            else -> options.minLevel
        }
    }

    private fun encode(entry: LogEntry): String {
        val dt = (entry.epochMillis - sessionStartMillis) / 1000.0
        val msg = if (entry.message.length > 1_500) entry.message.take(1_500) + "…" else entry.message
        return "+%.3f %c/%s %s".format(dt, entry.level.letter, entry.tag, msg)
    }

    private fun flushRepeats() {
        if (repeats > 0) {
            send("  x$repeats")
            repeats = 0
        }
    }

    private fun send(line: String) {
        spent.addAndGet(line.toByteArray().size + 1)
        crashlytics.log(line)
    }

    companion object {
        internal const val SESSION_KEY = "vaultlog_session_id"
        private const val TAG = "VaultLog"

        /**
         * Attaches to the host's Firebase project. Crashlytics only works with the
         * *default* FirebaseApp, so Mode B initializes the default app from the
         * provided options when none exists. Returns null in Mode C (no Firebase):
         * the pipeline then runs local-only.
         */
        fun create(
            context: Context,
            connection: FirebaseConnection?,
            options: CrashlyticsOptions,
            sessionId: String,
            sessionStartMillis: Long,
        ): CrashlyticsSink? {
            val instance = runCatching { FirebaseCrashlytics.getInstance() }.getOrElse {
                if (connection == null) {
                    Log.i(TAG, "No default FirebaseApp — running local-only (Mode C)")
                    return null
                }
                runCatching {
                    FirebaseApp.initializeApp(
                        context,
                        FirebaseOptions.Builder()
                            .setApplicationId(connection.applicationId)
                            .setApiKey(connection.apiKey)
                            .setProjectId(connection.projectId)
                            .build(),
                    )
                    FirebaseCrashlytics.getInstance()
                }.getOrElse { t ->
                    Log.w(TAG, "Firebase init from options failed — local-only", t)
                    return null
                }
            }
            return CrashlyticsSink(instance, options, sessionId, sessionStartMillis)
        }
    }
}
