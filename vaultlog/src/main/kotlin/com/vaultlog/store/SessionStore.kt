package com.vaultlog.store

import android.content.Context
import android.os.Process
import android.util.Base64
import android.util.Log
import com.vaultlog.LocalStoreOptions
import com.vaultlog.core.SessionIds
import com.vaultlog.model.SessionMeta
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.util.Collections
import java.util.Locale

/**
 * On-device source of truth. Layout:
 *
 *   files/vaultlog/<sessionId>__<process>/meta.json
 *                                        /chunk_000.vlog   [int32 len][AEAD frame]...
 *                                        /session.lock     held while the process lives
 *
 * Session directories sort chronologically because session IDs are time-ordered,
 * so retention and LRU eviction operate on names alone. Chunk writes are
 * synchronized. Metadata has its own locks, so callers and the crash handler
 * never wait for chunk I/O. Only the owning process writes to a live session.
 */
internal class SessionStore(
    context: Context,
    private val options: LocalStoreOptions,
    private val crypto: Crypto,
    val sessionId: String,
    processSuffix: String,
    private val appVersion: String,
) {
    private val root = File(context.filesDir, "vaultlog")
    private val dir = File(root, "${sessionId}__$processSuffix")
    val processName: String = processSuffix

    private var chunkIndex = 0
    private var chunkBytesWritten = 0L
    private var fileStream: FileOutputStream? = null
    private var out: DataOutputStream? = null

    var totalBytesWritten: Long = 0L
        private set

    private val startedAt = System.currentTimeMillis()
    private val metaLock = Any()
    private val metaWriteLock = Any()
    private val hostContext = JSONObject()
    private var exitReason: String? = null
    @Volatile private var metaDirty = true
    private var liveLock: FileLock? = null

    init {
        dir.mkdirs()
        ownLiveDirs += dir.name
        liveLock = runCatching {
            RandomAccessFile(File(dir, LOCK_FILE), "rw").channel.lock()
        }.getOrNull()
        saveMetaIfDirty()
    }

    // ---- write path -------------------------------------------------------

    /** False if the batch could not be encrypted or written. */
    @Synchronized
    fun append(jsonlBatch: ByteArray): Boolean =
        try {
            val frame = crypto.encrypt(jsonlBatch, associatedData())
            if (frame == null) false else writeFrame(frame)
        } catch (t: Throwable) {
            Log.w(TAG, "append failed", t)
            abandonChunk()
            false
        }

    private fun writeFrame(frame: ByteArray): Boolean {
        val sink = out ?: openChunk()
        sink.writeInt(frame.size)
        sink.write(frame)
        chunkBytesWritten += 4 + frame.size
        totalBytesWritten += 4 + frame.size
        return chunkBytesWritten < options.chunkBytes || rotate()
    }

    /** Flush buffers and fsync, the durability point; false if either failed. */
    @Synchronized
    fun sync(): Boolean {
        saveMetaIfDirty()
        return try {
            out?.flush()
            fileStream?.fd?.sync()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "sync failed", t)
            abandonChunk()
            false
        }
    }

    /** Moves to a new chunk so a half-written frame cannot corrupt later ones. */
    private fun abandonChunk() {
        runCatching { out?.close() }
        runCatching { fileStream?.close() }
        out = null
        fileStream = null
        if (File(dir, chunkName(chunkIndex)).length() > 0) chunkIndex++
    }

    private fun openChunk(): DataOutputStream {
        val file = File(dir, chunkName(chunkIndex))
        val fos = FileOutputStream(file, true)
        fileStream = fos
        chunkBytesWritten = file.length()
        return DataOutputStream(BufferedOutputStream(fos, 16 * 1024)).also { out = it }
    }

    private fun rotate(): Boolean {
        if (!sync()) return false
        runCatching { out?.close() }
        out = null
        fileStream = null
        chunkIndex++
        enforceQuota()
        return true
    }

    private fun associatedData() = "$sessionId:$chunkIndex".toByteArray()

    // ---- metadata ---------------------------------------------------------

    fun markExit(reason: String) = changeMeta { exitReason = reason }

    fun setUser(userId: String) = changeMeta { hostContext.put("userId", userId) }

    fun setKey(key: String, value: String) = changeMeta {
        hostContext.put("keys", (hostContext.optJSONObject("keys") ?: JSONObject()).put(key, value))
    }

    /** Changes metadata in memory only; [saveMetaIfDirty] writes it. */
    private fun changeMeta(change: () -> Unit) {
        synchronized(metaLock) { change() }
        metaDirty = true
    }

    /** Writes metadata if it changed; user ID and custom keys go in encrypted. */
    fun saveMetaIfDirty() {
        if (!metaDirty) return
        synchronized(metaWriteLock) {
            metaDirty = false
            val (reason, context) = synchronized(metaLock) { exitReason to hostContext.toString() }
            runCatching {
                val json = JSONObject()
                    .put("sessionId", sessionId)
                    .put("process", processName)
                    .put("pid", Process.myPid())
                    .put("appVersion", appVersion)
                    .put("startedAt", startedAt)
                    .put("encrypted", crypto.available)
                    .putOpt("exitReason", reason)
                writeMetaFile(dir, json)
                if (context == "{}") return
                crypto.encrypt(context.toByteArray(), "$sessionId:meta".toByteArray())?.let {
                    writeMetaFile(dir, json.put("context", Base64.encodeToString(it, Base64.NO_WRAP)))
                }
            }.onFailure {
                metaDirty = true
                Log.w(TAG, "metadata write failed", it)
            }
        }
    }

    /**
     * Deletes every closed session, plus this session's logs, user ID and keys.
     * False if anything is left, including sessions of other running processes.
     */
    @Synchronized
    fun clear(): Boolean {
        runCatching { out?.close() }
        runCatching { fileStream?.close() }
        out = null
        fileStream = null
        chunkIndex++
        chunksOf(dir).forEach { it.second.delete() }
        changeMeta { listOf("userId", "keys").forEach(hostContext::remove) }
        saveMetaIfDirty()
        root.listFiles { f -> f.isDirectory }.orEmpty()
            .filterNot(::isLive)
            .forEach { it.deleteRecursively() }
        val onlyOwnLeft = root.listFiles { f -> f.isDirectory }.orEmpty().all { it.name == dir.name }
        return onlyOwnLeft && chunksOf(dir).isEmpty() && !metaDirty
    }

    // ---- read / maintenance (used by reconciler + upload worker) ----------

    companion object {
        private const val TAG = "VaultLog"
        private const val MAX_FRAME = 8 * 1024 * 1024
        private const val META_FILE = "meta.json"
        private const val LOCK_FILE = "session.lock"
        private val ownLiveDirs: MutableSet<String> = Collections.synchronizedSet(HashSet())

        private fun chunkName(index: Int): String = "chunk_%03d.vlog".format(Locale.US, index)

        private fun chunkIndexOf(file: File): Int? =
            file.name.removePrefix("chunk_").removeSuffix(".vlog").toIntOrNull()

        private fun chunksOf(sessionDir: File): List<Pair<Int, File>> =
            sessionDir.listFiles { f -> f.name.endsWith(".vlog") }.orEmpty()
                .mapNotNull { f -> chunkIndexOf(f)?.let { it to f } }
                .sortedBy { it.first }

        /** Replaces meta.json atomically, so a kill never leaves it half-written. */
        private fun writeMetaFile(sessionDir: File, json: JSONObject) {
            val temp = File(sessionDir, "$META_FILE.${Process.myPid()}.tmp")
            temp.writeText(json.toString())
            check(temp.renameTo(File(sessionDir, META_FILE))) { "meta rename failed" }
        }

        private fun readMetaJson(sessionDir: File): JSONObject? = runCatching {
            JSONObject(File(sessionDir, META_FILE).readText())
        }.getOrNull()

        /** Minimal metadata from the directory name, for sessions with a damaged meta.json. */
        private fun recoverMetaJson(sessionDir: File): JSONObject? {
            val sessionId = sessionDir.name.substringBefore("__")
            val startedAt = SessionIds.timestampOf(sessionId) ?: return null
            return JSONObject().put("sessionId", sessionId).put("startedAt", startedAt)
                .put("process", sessionDir.name.substringAfter("__", "main"))
        }

        /**
         * True while the process that owns the session is running. Own sessions are
         * matched by name: closing a second handle would release our POSIX lock.
         */
        fun isLive(sessionDir: File): Boolean {
            if (sessionDir.name in ownLiveDirs) return true
            val file = File(sessionDir, LOCK_FILE)
            if (!file.exists()) return false
            return runCatching {
                RandomAccessFile(file, "rw").use { it.channel.tryLock() == null }
            }.getOrDefault(true)
        }

        fun rootDir(context: Context): File = File(context.filesDir, "vaultlog")

        fun readMeta(sessionDir: File): SessionMeta? = runCatching {
            val json = readMetaJson(sessionDir) ?: recoverMetaJson(sessionDir) ?: return null
            SessionMeta(
                sessionId = json.getString("sessionId"),
                processName = json.optString("process", "main"),
                appVersion = json.optString("appVersion", "?"),
                startedAtEpochMillis = json.optLong("startedAt"),
                exitReason = json.optString("exitReason").ifEmpty { null },
                pid = json.optInt("pid").takeIf { it > 0 },
            )
        }.getOrNull()

        fun sessionDirs(context: Context): List<File> =
            rootDir(context).listFiles { f -> f.isDirectory }?.sortedBy { it.name }.orEmpty()

        fun findSessionDir(context: Context, sessionId: String): File? =
            sessionDirs(context).firstOrNull { it.name.startsWith("${sessionId}__") }

        fun markExitReason(sessionDir: File, reason: String) {
            runCatching {
                val json = readMetaJson(sessionDir) ?: recoverMetaJson(sessionDir) ?: return
                if (json.optString("exitReason").isEmpty()) {
                    writeMetaFile(sessionDir, json.put("exitReason", reason))
                }
            }
        }

        fun markUploaded(sessionDir: File) {
            runCatching {
                val json = readMetaJson(sessionDir) ?: recoverMetaJson(sessionDir) ?: return
                writeMetaFile(sessionDir, json.put("uploaded", true))
            }
        }

        fun isUploaded(sessionDir: File): Boolean =
            readMetaJson(sessionDir)?.optBoolean("uploaded") ?: false

        /**
         * Decrypts every intact frame of a session into [target] as JSON Lines.
         * A torn tail frame (mid-write process death) is skipped, not fatal.
         * Complete frames that fail to decrypt are skipped and counted.
         */
        fun readSessionTo(sessionDir: File, crypto: Crypto, target: OutputStream): ReadResult {
            var readable = 0
            var unreadable = 0
            val sessionId = sessionDir.name.substringBefore("__")
            for ((index, chunk) in chunksOf(sessionDir)) {
                val ad = "$sessionId:$index".toByteArray()
                val stream = try {
                    FileInputStream(chunk)
                } catch (_: FileNotFoundException) {
                    continue
                }
                DataInputStream(stream.buffered()).use { input ->
                    while (true) {
                        val len = try {
                            input.readInt()
                        } catch (_: EOFException) {
                            break
                        }
                        if (len !in 1..MAX_FRAME) break
                        val frame = ByteArray(len)
                        try {
                            input.readFully(frame)
                        } catch (_: EOFException) {
                            break // torn tail
                        }
                        val plain = runCatching { crypto.decrypt(frame, ad) }.getOrNull()
                        if (plain == null) {
                            unreadable++
                        } else {
                            readable++
                            target.write(plain)
                        }
                    }
                }
            }
            target.flush()
            return ReadResult(readable, unreadable)
        }
    }

    /** Frame counts from [readSessionTo]. */
    class ReadResult(val readable: Int, val unreadable: Int)

    /** Retention + quota, run once at startup off the main thread. */
    @Synchronized
    fun pruneAtStartup(context: Context) {
        val cutoff = System.currentTimeMillis() - options.retentionDays * 86_400_000L
        val dirs = sessionDirs(context).filterNot(::isLive)
        for (d in dirs) {
            val meta = readMeta(d)
            if (meta == null || meta.startedAtEpochMillis < cutoff) d.deleteRecursively()
        }
        enforceQuota()
    }

    /** Evicts oldest closed sessions first, then this session's own oldest chunks. */
    private fun enforceQuota() {
        runCatching {
            var total = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            if (total <= options.maxTotalBytes) return
            for (d in root.listFiles { f -> f.isDirectory }?.sortedBy { it.name }.orEmpty()) {
                if (isLive(d)) continue
                val size = d.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                d.deleteRecursively()
                total -= size
                if (total <= options.maxTotalBytes) return
            }
            for ((index, chunk) in chunksOf(dir)) {
                if (index >= chunkIndex || total <= options.maxTotalBytes) return
                val size = chunk.length()
                if (chunk.delete()) total -= size
            }
        }
    }
}
