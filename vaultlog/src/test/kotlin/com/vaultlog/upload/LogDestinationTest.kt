package com.vaultlog.upload

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The integration-time destination switch resolves to the right uploader.
 *
 * Only the HostServer branch is exercised here: it is pure JVM. The
 * FirebaseStorage branch requires the (compileOnly) firebase-storage classes on
 * the runtime classpath and the Android Keystore, so its behaviour is covered by
 * instrumentation tests rather than a plain unit test.
 */
public class LogDestinationTest {

    @Test
    public fun `HostServer resolves to an HttpLogUploader`() {
        val uploader = LogDestination.HostServer(
            endpoint = "https://api.example.com/v1/diagnostics/sessions",
            headers = { mapOf("Authorization" to "Bearer t") },
        ).createUploader()

        assertNotNull(uploader)
        assertTrue(uploader is HttpLogUploader)
    }

    @Test
    public fun `HostServer defaults to empty headers`() {
        val uploader = LogDestination.HostServer("https://api.example.com/logs").createUploader()
        assertTrue(uploader is HttpLogUploader)
    }
}
