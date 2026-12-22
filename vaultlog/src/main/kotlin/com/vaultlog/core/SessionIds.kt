package com.vaultlog.core

import java.security.SecureRandom

/**
 * UUIDv7-style, time-ordered session IDs. Lexicographic order == chronological
 * order, which lets the store evict "oldest first" by directory name alone.
 */
internal object SessionIds {

    private val random = SecureRandom()

    /** Creation time encoded in [sessionId], or null if it is not one of ours. */
    fun timestampOf(sessionId: String): Long? =
        sessionId.takeIf { it.length == 36 }?.replace("-", "")?.take(12)?.toLongOrNull(16)

    fun new(nowMillis: Long = System.currentTimeMillis()): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        // 48-bit big-endian unix millis
        bytes[0] = (nowMillis ushr 40).toByte()
        bytes[1] = (nowMillis ushr 32).toByte()
        bytes[2] = (nowMillis ushr 24).toByte()
        bytes[3] = (nowMillis ushr 16).toByte()
        bytes[4] = (nowMillis ushr 8).toByte()
        bytes[5] = nowMillis.toByte()
        // version 7, RFC 4122 variant
        bytes[6] = ((bytes[6].toInt() and 0x0F) or 0x70).toByte()
        bytes[8] = ((bytes[8].toInt() and 0x3F) or 0x80).toByte()

        val hex = StringBuilder(36)
        for ((i, b) in bytes.withIndex()) {
            if (i == 4 || i == 6 || i == 8 || i == 10) hex.append('-')
            hex.append("0123456789abcdef"[(b.toInt() ushr 4) and 0xF])
            hex.append("0123456789abcdef"[b.toInt() and 0xF])
        }
        return hex.toString()
    }
}
