package com.vaultlog.store

import android.content.Context
import android.util.Log
import com.vaultlog.LocalStoreOptions
import com.vaultlog.model.SessionMeta
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * On-device source of truth. Layout:
 *
 *   files/vaultlog/<sessionId>__<process>/meta.json
 *                                        /chunk_000.vlog   [int32 len][AEAD frame]...
 *
 * Session directories sort chronologically because session IDs are time-ordered,
 * so retention and LRU eviction operate on names alone. All methods are
 * synchronized: the single pipeline consumer is the normal writer, but the
 * crash handler may drain from the crashed thread.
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
    private val processName = processSuffix

    private var chunkIndex = 0
    private var chunkBytesWritten = 0L
    private var fileStream: FileOutputStream? = null
    private var out: DataOutputStream? = null

    var totalBytesWritten: Long = 0L
        private set

    init {
        dir.mkdirs()
        writeMeta { }
    }

    // ---- write path -------------------------------------------------------

    @Synchronized
    fun append(jsonlBatch: ByteArray) {
        try {
            val sink = out ?: openChunk()
            val frame = crypto.encrypt(jsonlBatch, associatedData())
            sink.writeInt(frame.size)
            sink.write(frame)
            chunkBytesWritten += 4 + frame.size
            totalBytesWritten += 4 + frame.size
            if (chunkBytesWritten >= options.chunkBytes) rotate()
        } catch (t: Throwable) {
            Log.w(TAG, "append failed", t)
        }
    }

    /** Flush buffers and fsync — the durability point. */
    @Synchronized
    fun sync() {
        runCatching {
            out?.flush()
            fileStream?.fd?.sync()
        }
    }

    private fun openChunk(): DataOutputStream {
        val file = File(dir, "chunk_%03d.vlog".format(chunkIndex))
        val fos = FileOutputStream(file, true)
        fileStream = fos
        chunkBytesWritten = file.length()
        return DataOutputStream(BufferedOutputStream(fos, 16 * 1024)).also { out = it }
    }

    private fun rotate() {
        sync()
        runCatching { out?.close() }
        out = null
        fileStream = null
        chunkIndex++
        enforceQuota()
    }

    private fun associatedData() = "$sessionId:$chunkIndex".toByteArray()

    // ---- metadata ---------------------------------------------------------

    @Synchronized
    fun markExit(reason: String) = writeMeta { it.put("exitReason", reason) }

    @Synchronized
    fun setUser(userId: String) = writeMeta { it.put("userId", userId) }

    @Synchronized
    fun setKey(key: String, value: String) = writeMeta {
        it.put("keys", (it.optJSONObject("keys") ?: JSONObject()).put(key, value))
    }

    private fun writeMeta(mutate: (JSONObject) -> Unit) {
        runCatching {
            val file = File(dir, "meta.json")
            val json = if (file.exists()) JSONObject(file.readText()) else JSONObject()
                .put("sessionId", sessionId)
                .put("process", processName)
                .put("appVersion", appVersion)
                .put("startedAt", System.currentTimeMillis())
                .put("encrypted", crypto.available)
            mutate(json)
            file.writeText(json.toString())
        }
    }

    // ---- read / maintenance (used by reconciler + upload worker) ----------

    companion object {
        private const val TAG = "VaultLog"
        private const val MAX_FRAME = 8 * 1024 * 1024

        fun rootDir(context: Context): File = File(context.filesDir, "vaultlog")

        fun readMeta(sessionDir: File): SessionMeta? = runCatching {
            val json = JSONObject(File(sessionDir, "meta.json").readText())
            SessionMeta(
                sessionId = json.getString("sessionId"),
                processName = json.optString("process", "main"),
                appVersion = json.optString("appVersion", "?"),
                startedAtEpochMillis = json.optLong("startedAt"),
                exitReason = json.optString("exitReason").ifEmpty { null },
            )
        }.getOrNull()

        fun sessionDirs(context: Context): List<File> =
            rootDir(context).listFiles { f -> f.isDirectory }?.sortedBy { it.name }.orEmpty()

        fun findSessionDir(context: Context, sessionId: String): File? =
            sessionDirs(context).firstOrNull { it.name.startsWith("${sessionId}__") }

        fun markExitReason(sessionDir: File, reason: String) {
            runCatching {
                val file = File(sessionDir, "meta.json")
                val json = JSONObject(file.readText())
                if (json.optString("exitReason").isEmpty()) {
                    file.writeText(json.put("exitReason", reason).toString())
                }
            }
        }

        fun markUploaded(sessionDir: File) {
            runCatching {
                val file = File(sessionDir, "meta.json")
                file.writeText(JSONObject(file.readText()).put("uploaded", true).toString())
            }
        }

        fun isUploaded(sessionDir: File): Boolean = runCatching {
            JSONObject(File(sessionDir, "meta.json").readText()).optBoolean("uploaded")
        }.getOrDefault(false)

        /**
         * Decrypts every intact frame of a session into [target] as JSON Lines.
         * A torn tail frame (mid-write process death) is skipped, not fatal.
         */
        fun readSessionTo(sessionDir: File, crypto: Crypto, target: OutputStream) {
            val sessionId = sessionDir.name.substringBefore("__")
            val chunks = sessionDir.listFiles { f -> f.name.endsWith(".vlog") }
                ?.sortedBy { it.name }.orEmpty()
            for ((index, chunk) in chunks.withIndex()) {
                val ad = "$sessionId:$index".toByteArray()
                DataInputStream(FileInputStream(chunk).buffered()).use { input ->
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
                            ?: break // undecryptable tail — stop, don't crash
                        target.write(plain)
                    }
                }
            }
            target.flush()
        }
    }

    /** Retention + quota, run once at startup off the main thread. */
    @Synchronized
    fun pruneAtStartup(context: Context) {
        val cutoff = System.currentTimeMillis() - options.retentionDays * 86_400_000L
        val dirs = sessionDirs(context).filterNot { it.name.startsWith("${sessionId}__") }
        for (d in dirs) {
            val meta = readMeta(d)
            if (meta == null || meta.startedAtEpochMillis < cutoff) d.deleteRecursively()
        }
        enforceQuota()
    }

    private fun enforceQuota() {
        runCatching {
            var total = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            if (total <= options.maxTotalBytes) return
            for (d in root.listFiles { f -> f.isDirectory }?.sortedBy { it.name }.orEmpty()) {
                if (d == dir) continue
                val size = d.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                d.deleteRecursively()
                total -= size
                if (total <= options.maxTotalBytes) break
            }
        }
    }
}
