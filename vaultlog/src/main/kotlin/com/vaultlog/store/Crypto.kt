package com.vaultlog.store

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Per-batch AES-256-GCM using a non-exportable Android Keystore key — the key
 * material never leaves the TEE/StrongBox. Deliberately dependency-free (no
 * Tink): fintech hosts commonly pin protobuf-javalite, which conflicts with
 * Tink's transitive protobuf; androidx security-crypto is deprecated.
 *
 * Frame layout (what encrypt() returns / decrypt() accepts):
 *   [1 byte flag: 0=plaintext, 1=AES-GCM][if 1: 1 byte ivLen + iv][payload]
 *
 * The flag makes a rare mid-session Keystore failure non-fatal: that batch is
 * written as a marked plaintext frame instead of being dropped, preserving the
 * no-silent-loss guarantee. Batches (not lines) are encrypted, so Keystore
 * round-trips are amortized to a few per minute.
 */
internal class Crypto private constructor(private val key: SecretKey?) {

    val available: Boolean get() = key != null

    fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray {
        val k = key ?: return frame(FLAG_PLAIN, null, plaintext)
        return runCatching {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, k) // Keystore generates a random IV
            cipher.updateAAD(associatedData)
            frame(FLAG_GCM, cipher.iv, cipher.doFinal(plaintext))
        }.getOrElse { t ->
            Log.w(TAG, "encrypt failed, writing marked plaintext frame", t)
            frame(FLAG_PLAIN, null, plaintext)
        }
    }

    fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray {
        require(ciphertext.isNotEmpty()) { "empty frame" }
        return when (ciphertext[0]) {
            FLAG_PLAIN -> ciphertext.copyOfRange(1, ciphertext.size)
            FLAG_GCM -> {
                val k = checkNotNull(key) { "encrypted frame but no key available" }
                val ivLen = ciphertext[1].toInt() and 0xFF
                val iv = ciphertext.copyOfRange(2, 2 + ivLen)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, k, GCMParameterSpec(TAG_BITS, iv))
                cipher.updateAAD(associatedData)
                cipher.doFinal(ciphertext, 2 + ivLen, ciphertext.size - 2 - ivLen)
            }
            else -> throw IllegalStateException("unknown frame flag ${ciphertext[0]}")
        }
    }

    private fun frame(flag: Byte, iv: ByteArray?, payload: ByteArray): ByteArray =
        if (iv == null) {
            ByteArray(1 + payload.size).also {
                it[0] = flag
                payload.copyInto(it, 1)
            }
        } else {
            ByteArray(2 + iv.size + payload.size).also {
                it[0] = flag
                it[1] = iv.size.toByte()
                iv.copyInto(it, 2)
                payload.copyInto(it, 2 + iv.size)
            }
        }

    companion object {
        private const val TAG = "VaultLog"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val KEY_ALIAS = "vaultlog_master_key"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TAG_BITS = 128
        private const val FLAG_PLAIN: Byte = 0
        private const val FLAG_GCM: Byte = 1

        /** No-op crypto for `encrypted = false` (debug builds). */
        fun disabled(): Crypto = Crypto(null)

        /**
         * Never throws: on any Keystore failure the store keeps working with
         * plaintext frames and the condition is surfaced through selfCheck().
         */
        fun create(): Crypto = runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
            Crypto(existing ?: generateKey())
        }.getOrElse { t ->
            Log.w(TAG, "Keystore unavailable, storing plaintext", t)
            Crypto(null)
        }

        private fun generateKey(): SecretKey {
            val generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE,
            )
            generator.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
            return generator.generateKey()
        }
    }
}
