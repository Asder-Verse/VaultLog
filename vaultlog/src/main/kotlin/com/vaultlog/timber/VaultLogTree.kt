package com.vaultlog.timber

import com.vaultlog.VaultLog
import com.vaultlog.model.LogLevel
import timber.log.Timber

/**
 * Routes existing Timber call sites through VaultLog unchanged:
 * `Timber.plant(VaultLogTree())`.
 *
 * Timber is a compileOnly dependency — this class is only loadable when the
 * host app ships Timber itself.
 */
public class VaultLogTree : Timber.Tree() {
    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        VaultLog.log(LogLevel.fromPriority(priority), tag ?: "App", message, t)
    }
}
