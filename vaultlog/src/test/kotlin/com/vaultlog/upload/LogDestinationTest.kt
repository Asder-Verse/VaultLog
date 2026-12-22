package com.vaultlog.upload

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The integration-time destination switch resolves to the right uploader.
 *
 * firebase-storage is compileOnly and absent from the test classpath, which is
 * exactly the situation of a host that forgot to add it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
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
    public fun `FirebaseStorage without its dependency disables uploads`() {
        assertNull(LogDestination.FirebaseStorage().createUploader())
    }

    @Test
    public fun `HostServer defaults to empty headers`() {
        val uploader = LogDestination.HostServer("https://api.example.com/logs").createUploader()
        assertTrue(uploader is HttpLogUploader)
    }
}
