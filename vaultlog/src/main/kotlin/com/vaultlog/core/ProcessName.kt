package com.vaultlog.core

import android.app.Application
import android.os.Build
import java.io.File

internal object ProcessName {

    /** Current process name; safe in any process, no IPC. */
    fun get(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Application.getProcessName()
        } else {
            runCatching {
                // /proc/self/cmdline is NUL-terminated
                File("/proc/self/cmdline").readText()
                    .substringBefore('\u0000')
                    .trim()
            }.getOrDefault("unknown")
        }

    /** Filesystem-safe suffix: "com.app:push" -> "push", main process -> "main". */
    fun suffix(packageName: String): String {
        val name = get()
        val raw = if (name == packageName || name.isBlank()) "main"
        else name.substringAfter(':', name)
        return raw.replace(Regex("[^A-Za-z0-9._-]"), "_")
    }
}
