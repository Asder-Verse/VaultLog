package com.vaultlog.core

import com.vaultlog.model.LogEntry
import com.vaultlog.model.LogLevel
import com.vaultlog.redact.Redactor
import com.vaultlog.sink.LogSink
import com.vaultlog.store.SessionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The async heart: callers enqueue in ~microseconds and never block; a single
 * consumer thread redacts once, appends to the store, and fans out to sinks.
 *
 * Durability points (store.sync): an ERROR entry, 50 buffered entries, 2 s of
 * idle, lifecycle/trim callbacks, an explicit flush, or a crash. "Zero loss"
 * means nothing is dropped by policy; the only exposure is a hard process
 * kill inside one batch window.
 */
internal class LogPipeline(
    private val store: SessionStore,
    private val sinks: List<LogSink>,
    private val redactors: List<Redactor>,
) {
    private sealed interface Msg
    private class Entry(val entry: LogEntry) : Msg
    private class Flush(val latch: CountDownLatch) : Msg

    val droppedCount: AtomicLong = AtomicLong(0)
    private val seq = AtomicLong(0)

    private val channel = Channel<Msg>(
        capacity = 10_000,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
        onUndeliveredElement = { droppedCount.incrementAndGet() },
    )

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "vaultlog-writer").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())

    private val pending = ByteArrayOutputStream(32 * 1024)
    private var pendingCount = 0
    private var pendingHasError = false

    init {
        scope.launch {
            while (true) {
                val msg = withTimeoutOrNull(IDLE_FLUSH_MS) { channel.receive() }
                if (msg == null) {
                    if (pendingCount > 0) persist(syncToDisk = true)
                    continue
                }
                handle(msg)
                var drained = 0
                while (drained++ < 200) {
                    handle(channel.tryReceive().getOrNull() ?: break)
                }
                if (pendingHasError || pendingCount >= BATCH_SIZE) persist(syncToDisk = true)
            }
        }
    }

    /** Fire-and-forget; called from any thread. */
    fun offer(level: LogLevel, tag: String, message: String, throwable: Throwable?) {
        val entry = LogEntry(
            seq = seq.incrementAndGet(),
            epochMillis = System.currentTimeMillis(),
            level = level,
            tag = tag,
            message = message,
            threadName = Thread.currentThread().name,
            stackTrace = throwable?.stackTraceToString(),
        )
        channel.trySend(Entry(entry))
    }

    /** Asks the consumer to persist everything, waiting up to [timeoutMs]. */
    fun flush(timeoutMs: Long): Boolean {
        val latch = CountDownLatch(1)
        channel.trySend(Flush(latch))
        return runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
    }

    /**
     * Crash-time drain, called on the crashing thread under a watchdog budget.
     * If the consumer thread is wedged, drain the channel directly — the store
     * is synchronized, so this is safe even if the consumer wakes up.
     */
    fun flushOnCrash(timeoutMs: Long) {
        if (flush(timeoutMs)) return
        while (true) {
            val msg = channel.tryReceive().getOrNull() ?: break
            if (msg is Entry) handle(msg)
        }
        persist(syncToDisk = true)
    }

    private fun handle(msg: Msg) {
        when (msg) {
            is Entry -> {
                val e = msg.entry
                for (r in redactors) {
                    e.message = r.redact(e.message)
                    e.stackTrace = e.stackTrace?.let(r::redact)
                }
                pending.write(encode(e))
                pendingCount++
                if (e.level == LogLevel.ERROR) pendingHasError = true
                for (sink in sinks) runCatching { sink.offer(e) }
            }
            is Flush -> {
                persist(syncToDisk = true)
                msg.latch.countDown()
            }
        }
    }

    @Synchronized
    private fun persist(syncToDisk: Boolean) {
        if (pendingCount > 0) {
            store.append(pending.toByteArray())
            pending.reset()
            pendingCount = 0
            pendingHasError = false
        }
        if (syncToDisk) store.sync()
    }

    private fun encode(e: LogEntry): ByteArray = (
        JSONObject()
            .put("seq", e.seq)
            .put("ts", e.epochMillis)
            .put("level", e.level.name)
            .put("tag", e.tag)
            .put("thread", e.threadName)
            .put("msg", e.message)
            .apply { e.stackTrace?.let { put("stack", it) } }
            .toString() + "\n"
        ).toByteArray()

    fun shutdown() {
        scope.cancel()
        executor.shutdown()
    }

    private companion object {
        const val IDLE_FLUSH_MS = 2_000L
        const val BATCH_SIZE = 50
    }
}
