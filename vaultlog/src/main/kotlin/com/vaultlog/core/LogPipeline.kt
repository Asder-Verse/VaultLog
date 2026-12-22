package com.vaultlog.core

import com.vaultlog.model.LogEntry
import com.vaultlog.model.LogLevel
import com.vaultlog.redact.Redactor
import com.vaultlog.sink.LogSink
import com.vaultlog.store.SessionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * The async heart: callers enqueue in ~microseconds and never block; a single
 * consumer thread redacts once, appends to the store, and fans out to sinks.
 *
 * Durability points (store.sync): an ERROR entry, 50 buffered entries, 2 s after
 * the oldest unsaved entry, lifecycle/trim callbacks, an explicit flush, or a
 * crash. Entries lost to queue overflow or failed writes are in [droppedCount].
 */
internal class LogPipeline(
    private val store: SessionStore,
    private val sinks: List<LogSink>,
    private val redactors: List<Redactor>,
) {
    private sealed interface Msg
    private class Entry(val entry: LogEntry) : Msg
    private class Request(val work: () -> Boolean) : Msg {
        val latch = CountDownLatch(1)
        @Volatile var succeeded = false
    }
    private object SaveMeta : Msg

    val droppedCount: AtomicLong = AtomicLong(0)
    private val seq = AtomicLong(0)

    private val channel = Channel<Msg>(
        capacity = 10_000,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
        onUndeliveredElement = { if (it is Entry) droppedCount.incrementAndGet() },
    )

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "vaultlog-writer").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())

    private val pending = ByteArrayOutputStream(32 * 1024)
    private var pendingCount = 0
    private var pendingHasError = false
    private var oldestPendingNanos = 0L

    init {
        scope.launch {
            while (true) {
                val msg = if (pendingCount == 0) channel.receive() else receiveWithin(remainingMs())
                if (msg != null) {
                    handle(msg)
                    var drained = 0
                    while (drained++ < 200 && pending.size() < MAX_BATCH_BYTES) {
                        handle(channel.tryReceive().getOrNull() ?: break)
                    }
                }
                if (isPersistDue()) persist()
            }
        }
    }

    /** Next message, or null after [timeoutMs]; unlike withTimeout, never loses one. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun receiveWithin(timeoutMs: Long): Msg? = select {
        channel.onReceive { it }
        onTimeout(timeoutMs) { null }
    }

    private fun remainingMs(): Long =
        (MAX_UNSAVED_MS - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - oldestPendingNanos))
            .coerceAtLeast(0)

    @Synchronized
    private fun isPersistDue(): Boolean = pendingCount > 0 &&
        (pendingHasError || pendingCount >= BATCH_SIZE ||
            pending.size() >= MAX_BATCH_BYTES || remainingMs() == 0L)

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

    /** Asks the consumer to write changed session metadata. */
    fun saveMeta() {
        channel.trySend(SaveMeta)
    }

    /** Persists everything; true only if it reached disk within [timeoutMs]. */
    fun flush(timeoutMs: Long): Boolean = runInOrder(timeoutMs, ::persist)

    /** Discards everything logged before this call; true only if done within [timeoutMs]. */
    fun clear(timeoutMs: Long): Boolean = runInOrder(timeoutMs) {
        resetPending()
        store.clear()
    }

    /** Runs [work] on the consumer, after every message already queued. */
    private fun runInOrder(timeoutMs: Long, work: () -> Boolean): Boolean {
        val request = Request(work)
        channel.trySend(request)
        return runCatching { request.latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
            .getOrDefault(false) && request.succeeded
    }

    /**
     * Crash-time drain, called on the crashing thread under a watchdog budget.
     * If the consumer is wedged, a helper thread drains instead, so a lock held
     * by the consumer can never keep the crash from reaching the next handler.
     */
    fun flushOnCrash(timeoutMs: Long) {
        val reserveMs = timeoutMs / 4
        if (flush(timeoutMs - reserveMs)) return
        thread(name = "vaultlog-crash-drain", isDaemon = true) {
            runCatching {
                store.saveMetaIfDirty()
                while (true) handle(channel.tryReceive().getOrNull() ?: break)
                persist()
            }
        }.join(reserveMs)
    }

    /** Applies all redactors; if one fails, the text is withheld rather than leaked. */
    fun redact(text: String): String =
        runCatching { redactors.fold(text) { acc, r -> r.redact(acc) } }
            .getOrDefault("[withheld: redactor failed]")

    @Synchronized
    private fun handle(msg: Msg) {
        when (msg) {
            is Entry -> {
                val e = msg.entry
                e.message = redact(e.message)
                e.stackTrace = e.stackTrace?.let(::redact)
                if (pendingCount++ == 0) oldestPendingNanos = System.nanoTime()
                pending.write(encode(e))
                if (e.level == LogLevel.ERROR) pendingHasError = true
                for (sink in sinks) runCatching { sink.offer(e) }
            }
            is Request -> {
                msg.succeeded = runCatching(msg.work).getOrDefault(false)
                msg.latch.countDown()
            }
            is SaveMeta -> store.saveMetaIfDirty()
        }
    }

    @Synchronized
    private fun persist(): Boolean {
        val batch = pending.toByteArray()
        val count = pendingCount
        resetPending()
        val saved = (count == 0 || store.append(batch)) && store.sync()
        if (!saved) droppedCount.addAndGet(count.toLong())
        return saved
    }

    private fun resetPending() {
        pending.reset()
        pendingCount = 0
        pendingHasError = false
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
        const val MAX_UNSAVED_MS = 2_000L
        const val BATCH_SIZE = 50
        const val MAX_BATCH_BYTES = 256 * 1024
    }
}
