package com.vaultlog.sink

import android.util.Log
import com.vaultlog.model.LogEntry

internal interface LogSink {
    fun offer(entry: LogEntry)
}

/** Mirrors entries to logcat; attached in debuggable builds only. */
internal class LogcatSink : LogSink {
    override fun offer(entry: LogEntry) {
        val text = entry.stackTrace?.let { "${entry.message}\n$it" } ?: entry.message
        Log.println(entry.level.priority, entry.tag, text)
    }
}
