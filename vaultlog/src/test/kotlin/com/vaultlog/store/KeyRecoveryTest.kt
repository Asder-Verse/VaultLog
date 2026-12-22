package com.vaultlog.store

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStoreException
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.UnrecoverableKeyException
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/** Simulates a damaged Android Keystore, which cannot be provoked on a real device. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
public class KeyRecoveryTest {

    @get:Rule
    public val folder: TemporaryFolder = TemporaryFolder()

    private val data = "log line".toByteArray()
    private val context = "session:0".toByteArray()

    private fun create() = Crypto.create(File(folder.root, "key.lock"), allowPlaintext = false)

    @Before
    public fun install() {
        FakeKeystore.reset()
        Security.addProvider(FakeKeystore.FakeProvider())
    }

    @After
    public fun uninstall() {
        Security.removeProvider("AndroidKeyStore")
    }

    @Test
    public fun `unreadable key is replaced and encryption resumes`() {
        create()
        val lost = FakeKeystore.key
        FakeKeystore.failure = { UnrecoverableKeyException("damaged") }

        val crypto = create()

        assertTrue(crypto.available)
        assertFalse(lost == FakeKeystore.key)
        val frame = checkNotNull(crypto.encrypt(data, context))
        assertEquals(1, frame[0].toInt())
        assertArrayEquals(data, crypto.decrypt(frame, context))
    }

    @Test
    public fun `temporary keystore error never replaces the key`() {
        val frame = checkNotNull(create().encrypt(data, context))
        FakeKeystore.failure = { KeyStoreException("busy") }
        assertFalse(create().available)

        FakeKeystore.failure = null
        assertArrayEquals(data, create().decrypt(frame, context))
    }
}

/** In-memory stand-in for the Android Keystore; deleting the key clears its failure. */
internal object FakeKeystore {
    var key: SecretKey? = null
    var failure: (() -> Exception)? = null

    fun reset() {
        key = null
        failure = null
    }

    class FakeProvider : Provider("AndroidKeyStore", 1.0, "test") {
        init {
            put("KeyStore.AndroidKeyStore", Store::class.java.name)
            put("KeyGenerator.AES", Generator::class.java.name)
        }
    }

    class Generator : KeyGeneratorSpi() {
        override fun engineInit(random: SecureRandom?) = Unit
        override fun engineInit(params: AlgorithmParameterSpec?, random: SecureRandom?) = Unit
        override fun engineInit(keysize: Int, random: SecureRandom?) = Unit
        override fun engineGenerateKey(): SecretKey =
            SecretKeySpec(ByteArray(32).also(SecureRandom()::nextBytes), "AES").also { key = it }
    }

    class Store : KeyStoreSpi() {
        override fun engineGetKey(alias: String?, password: CharArray?): Key? {
            failure?.let { throw it() }
            return key
        }
        override fun engineDeleteEntry(alias: String?) = reset()
        override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
        override fun engineContainsAlias(alias: String?) = key != null
        override fun engineSize() = if (key == null) 0 else 1
        override fun engineIsKeyEntry(alias: String?) = key != null
        override fun engineIsCertificateEntry(alias: String?) = false
        override fun engineAliases(): Enumeration<String> = Collections.emptyEnumeration()
        override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
        override fun engineGetCertificate(alias: String?): Certificate? = null
        override fun engineGetCertificateAlias(cert: Certificate?): String? = null
        override fun engineGetCreationDate(alias: String?): Date? = null
        override fun engineSetKeyEntry(a: String?, k: Key?, p: CharArray?, c: Array<out Certificate>?) = Unit
        override fun engineSetKeyEntry(a: String?, k: ByteArray?, c: Array<out Certificate>?) = Unit
        override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = Unit
        override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit
    }
}
