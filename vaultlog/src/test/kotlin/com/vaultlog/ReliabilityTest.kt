package com.vaultlog

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.vaultlog.core.CrashHandler
import com.vaultlog.core.LogPipeline
import com.vaultlog.core.SessionIds
import com.vaultlog.core.StartupReconciler
import com.vaultlog.model.LogLevel
import com.vaultlog.redact.Redactor
import com.vaultlog.store.Crypto
import com.vaultlog.store.SessionStore
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** One regression test per reliability guarantee that was previously broken. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
public class ReliabilityTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val root = File(context.filesDir, "vaultlog")

    private fun liveStore(
        options: LocalStoreOptions = LocalStoreOptions(),
        crypto: Crypto = Crypto.disabled(),
    ) = SessionStore(context, options, crypto, SessionIds.new(), "main", "1")

    private fun dirOf(store: SessionStore) = File(root, "${store.sessionId}__main")

    private fun pipeline(store: SessionStore, vararg redactors: Redactor) =
        LogPipeline(store, emptyList(), redactors.toList())

    private fun textOf(dir: File, crypto: Crypto = Crypto.disabled()): String =
        ByteArrayOutputStream().also { SessionStore.readSessionTo(dir, crypto, it) }.toString("UTF-8")

    /** A session left behind by a process that no longer runs. */
    private fun closedSession(startedAt: Long, pid: Int? = null, bytes: Int = 0): File {
        val id = SessionIds.new(startedAt)
        val dir = File(root, "${id}__main").apply { mkdirs() }
        val meta = JSONObject().put("sessionId", id).put("process", "main").put("startedAt", startedAt)
        File(dir, "meta.json").writeText(meta.putOpt("pid", pid).toString())
        if (bytes > 0) File(dir, "chunk_000.vlog").writeBytes(ByteArray(bytes))
        return dir
    }

    @Test
    public fun `crash reaches next handler in time while store is locked`() {
        val store = liveStore()
        val handler = CrashHandler(pipeline(store), store) { _, _ -> }
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        thread(isDaemon = true) { synchronized(store) { locked.countDown(); release.await() } }
        locked.await()

        val start = System.nanoTime()
        handler.uncaughtException(Thread.currentThread(), RuntimeException("x"))
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        release.countDown()

        assertTrue("took $elapsedMs ms", elapsedMs < 3_000)
        assertEquals("crash", SessionStore.readMeta(dirOf(store))?.exitReason)
    }

    @Test
    public fun `crash is saved with exit reason`() {
        val store = liveStore()
        CrashHandler(pipeline(store), store) { _, _ -> }
            .uncaughtException(Thread.currentThread(), RuntimeException("kaboom"))
        assertTrue(textOf(dirOf(store)).contains("kaboom"))
        assertEquals("crash", SessionStore.readMeta(dirOf(store))?.exitReason)
    }

    @Test
    public fun `disabled crash handler only delegates`() {
        val store = liveStore()
        var delegated = false
        CrashHandler(pipeline(store), store, { false }) { _, _ -> delegated = true }
            .uncaughtException(Thread.currentThread(), RuntimeException("x"))
        assertTrue(delegated)
        assertEquals("", textOf(dirOf(store)))
        assertNull(SessionStore.readMeta(dirOf(store))?.exitReason)
    }

    @Test
    public fun `each session gets its own exit reason`() {
        val now = System.currentTimeMillis()
        val hour = 3_600_000L
        val starts = listOf(now - 3 * hour, now - 2 * hour, now - hour)
        val legacyClean = closedSession(starts[0])
        val clean = closedSession(starts[1], pid = 101)
        val anr = closedSession(starts[2], pid = 102)
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        for (i in 0..2) {
            val reason = if (i == 2) ApplicationExitInfo.REASON_ANR else ApplicationExitInfo.REASON_USER_REQUESTED
            Shadows.shadowOf(manager).addApplicationExitInfo(context.packageName, 100 + i, reason, 0)
        }
        val timestamp = ApplicationExitInfo::class.java.getDeclaredField("mTimestamp")
        timestamp.isAccessible = true
        manager.getHistoricalProcessExitReasons(null, 0, 16)
            .forEach { timestamp.setLong(it, starts[it.pid - 100] + 60_000) }

        StartupReconciler(context, liveStore(), false, true, UploadOptions()).run()

        assertNull(SessionStore.readMeta(legacyClean)?.exitReason)
        assertNull(SessionStore.readMeta(clean)?.exitReason)
        assertEquals("anr", SessionStore.readMeta(anr)?.exitReason)
    }

    @Test
    public fun `visible kills are uploaded and background kills only labelled`() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        val start = System.currentTimeMillis() - 3_600_000L
        val kills = listOf(
            Triple(ApplicationExitInfo.REASON_LOW_MEMORY, 100, "low_memory"),
            Triple(ApplicationExitInfo.REASON_SIGNALED, 200, "killed"),
            Triple(ApplicationExitInfo.REASON_LOW_MEMORY, 400, "background_kill"),
        )
        val dirs = kills.indices.map { closedSession(start + it, pid = 200 + it) }
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        kills.forEachIndexed { i, kill ->
            Shadows.shadowOf(manager).addApplicationExitInfo(context.packageName, 200 + i, kill.first, 0)
        }
        val fields = listOf("mTimestamp", "mImportance").map { name ->
            ApplicationExitInfo::class.java.getDeclaredField(name).apply { isAccessible = true }
        }
        manager.getHistoricalProcessExitReasons(null, 0, 16).forEach {
            fields[0].setLong(it, start + 60_000)
            fields[1].setInt(it, kills[it.pid - 200].second)
        }

        StartupReconciler(context, liveStore(), true, true, UploadOptions()).run()

        assertEquals(kills.map { it.third }, dirs.map { SessionStore.readMeta(it)?.exitReason })
        val queued = dirs.map { dir ->
            val work = "vaultlog-upload-${dir.name.substringBefore("__")}"
            WorkManager.getInstance(context).getWorkInfosForUniqueWork(work).get().size
        }
        assertEquals(listOf(1, 1, 0), queued)
    }

    @Test
    public fun `clear removes earlier logs and context but keeps logging`() {
        val closed = closedSession(System.currentTimeMillis() - 1_000, bytes = 10)
        val store = liveStore()
        val pipeline = pipeline(store)
        store.setUser("user-42")
        pipeline.offer(LogLevel.INFO, "t", "saved-before", null)
        assertTrue(pipeline.flush(2_000))
        pipeline.offer(LogLevel.INFO, "t", "pending-before", null)

        assertTrue(pipeline.clear(2_000))
        assertFalse(closed.exists())
        assertFalse(File(dirOf(store), "meta.json").readText().contains("context"))

        pipeline.offer(LogLevel.INFO, "t", "after", null)
        assertTrue(pipeline.flush(2_000))
        val text = textOf(dirOf(store))
        assertTrue(text.contains("after"))
        assertFalse(text.contains("before"))
    }

    @Test
    public fun `clear reports a session it cannot delete`() {
        val live = closedSession(System.currentTimeMillis() - 1_000, bytes = 10)
        RandomAccessFile(File(live, "session.lock"), "rw").use { file ->
            file.channel.lock()
            assertFalse(pipeline(liveStore()).clear(2_000))
        }
        assertTrue(live.exists())
    }

    @Test
    public fun `damaged metadata does not delete the session`() {
        val dir = closedSession(System.currentTimeMillis() - 1_000, bytes = 10)
        File(dir, "meta.json").writeText("")
        liveStore().pruneAtStartup(context)
        assertTrue(dir.exists())
        assertEquals("main", SessionStore.readMeta(dir)?.processName)
        SessionStore.markUploaded(dir)
        assertTrue(SessionStore.isUploaded(dir))
    }

    @Test
    public fun `quota evicts closed sessions but not another live process`() {
        val now = System.currentTimeMillis()
        val closed = closedSession(now - 2_000, bytes = 5_000)
        val live = closedSession(now - 1_000, bytes = 5_000)
        RandomAccessFile(File(live, "session.lock"), "rw").use { file ->
            file.channel.lock()
            liveStore(LocalStoreOptions().apply { maxTotalBytes = 1_000 }).pruneAtStartup(context)
            assertTrue(SessionStore.isLive(live))
        }
        assertTrue(live.exists())
        assertFalse(closed.exists())
        assertFalse(SessionStore.isLive(live))
    }

    @Test
    public fun `live session respects quota and stays readable`() {
        val options = LocalStoreOptions().apply { maxTotalBytes = 5_000; chunkBytes = 1_000 }
        val store = liveStore(options)
        repeat(40) { assertTrue(store.append("line-$it ${"x".repeat(500)}\n".toByteArray())) }
        store.sync()
        val size = dirOf(store).listFiles().orEmpty().sumOf { it.length() }
        assertTrue("size=$size", size <= 6_100)
        val text = textOf(dirOf(store))
        assertTrue(text.contains("line-39 "))
        assertFalse(text.contains("line-0 "))
    }

    @Test
    public fun `missing keystore drops and counts unless plaintext is allowed`() {
        val lock = File(root, "key.lock")
        val strict = liveStore(crypto = Crypto.create(lock, allowPlaintext = false))
        val strictPipeline = pipeline(strict)
        strictPipeline.offer(LogLevel.INFO, "t", "secret", null)
        assertFalse(strictPipeline.flush(2_000))
        assertEquals(1L, strictPipeline.droppedCount.get())
        assertEquals("", textOf(dirOf(strict)))

        val lenient = liveStore(crypto = Crypto.create(lock, allowPlaintext = true))
        val lenientPipeline = pipeline(lenient)
        lenientPipeline.offer(LogLevel.INFO, "t", "kept", null)
        assertTrue(lenientPipeline.flush(2_000))
        assertTrue(textOf(dirOf(lenient)).contains("kept"))
    }

    @Test
    public fun `user id and keys are not readable in metadata`() {
        val store = liveStore()
        store.setUser("user-42")
        store.setKey("branch", "north")
        store.saveMetaIfDirty()
        val text = File(dirOf(store), "meta.json").readText()
        assertTrue(text.contains("context"))
        assertFalse(text.contains("user-42") || text.contains("north"))
    }

    @Test
    public fun `failing redactor withholds text and logging continues`() {
        val store = liveStore()
        val pipeline = pipeline(store, Redactor { if ("bad" in it) error("boom") else it })
        pipeline.offer(LogLevel.INFO, "t", "bad secret", null)
        pipeline.offer(LogLevel.INFO, "t", "good", null)
        assertTrue(pipeline.flush(2_000))
        val text = textOf(dirOf(store))
        assertFalse(text.contains("secret"))
        assertTrue(text.contains("withheld") && text.contains("good"))
    }

    @Test
    public fun `steady slow logging is saved without a flush`() {
        val store = liveStore()
        val pipeline = pipeline(store)
        repeat(8) { pipeline.offer(LogLevel.INFO, "t", "m$it", null); Thread.sleep(500) }
        assertTrue(textOf(dirOf(store)).contains("m0"))
        assertTrue(pipeline.flush(2_000))
        assertEquals(8, textOf(dirOf(store)).lines().count { it.isNotEmpty() })
        assertEquals(0L, pipeline.droppedCount.get())
    }

    @Test
    public fun `failed write is reported and counted`() {
        val store = liveStore()
        val pipeline = pipeline(store)
        dirOf(store).deleteRecursively()
        pipeline.offer(LogLevel.INFO, "t", "m", null)
        assertFalse(pipeline.flush(2_000))
        assertEquals(1L, pipeline.droppedCount.get())
    }

    @Test
    public fun `undecryptable frames are counted and later frames still read`() {
        val dir = closedSession(System.currentTimeMillis())
        DataOutputStream(File(dir, "chunk_000.vlog").outputStream()).use {
            val encrypted = ByteArray(40).also { frame -> frame[0] = 1; frame[1] = 12 }
            val plain = byteArrayOf(0) + "ok\n".toByteArray()
            for (frame in listOf(encrypted, plain)) { it.writeInt(frame.size); it.write(frame) }
        }
        val out = ByteArrayOutputStream()
        val result = SessionStore.readSessionTo(dir, Crypto.disabled(), out)
        assertEquals(1, result.unreadable)
        assertEquals(1, result.readable)
        assertEquals("ok\n", out.toString("UTF-8"))
    }
}
