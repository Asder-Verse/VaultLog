package com.vaultlog.core

import com.vaultlog.model.LogLevel
import com.vaultlog.store.SessionStore

/**
 * Wraps whatever handler was installed before us — Crashlytics', when VaultLog
 * is initialized after Firebase — so the chain is VaultLog -> Crashlytics -> system.
 * Everything here runs under a hard time budget: a crash handler must never hang.
 */
internal class CrashHandler(
    private val pipeline: LogPipeline,
    private val store: SessionStore,
    private val isEnabled: () -> Boolean = { true },
    private val delegate: Thread.UncaughtExceptionHandler?,
) : Thread.UncaughtExceptionHandler {

    override fun uncaughtException(thread: Thread, throwable: Throwable) {
        if (isEnabled()) runCatching {
            store.markExit("crash")
            pipeline.offer(
                LogLevel.ERROR, "VaultLog",
                "FATAL uncaught exception on thread ${thread.name}", throwable,
            )
            pipeline.flushOnCrash(timeoutMs = 2_000)
        }
        delegate?.uncaughtException(thread, throwable)
    }
}
