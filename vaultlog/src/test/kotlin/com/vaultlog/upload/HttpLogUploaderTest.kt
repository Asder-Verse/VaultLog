package com.vaultlog.upload

import com.vaultlog.model.SessionMeta
import com.vaultlog.model.UploadResult
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Verifies the HTTP contract backend developers depend on (Diagnostics API spec):
 * 2xx = delivered, 408/429/5xx = retry, other 4xx = permanent drop, and the
 * request shape (PUT /{sessionId}, gzip body, X-VaultLog-* + auth headers).
 *
 * Pure JVM: [MockWebServer] stands in for the backend, so no Android runtime is
 * needed. HttpURLConnection (used by [HttpLogUploader]) talks to it unchanged.
 */
public class HttpLogUploaderTest {

    private lateinit var server: MockWebServer
    private lateinit var logFile: File

    @Before
    public fun setUp() {
        server = MockWebServer().apply { start() }
        logFile = File.createTempFile("vaultlog-test", ".jsonl.gz")
            .apply { writeBytes(ByteArray(32) { 1 }) }
    }

    @After
    public fun tearDown() {
        server.shutdown()
        logFile.delete()
    }

    private fun endpoint() = server.url("/sessions").toString()

    private fun meta(id: String = SESSION_ID) =
        SessionMeta(id, "main", "7.6.0", 1_700_000_000_000L, "crash")

    @Test
    public fun `2xx maps to Success`(): Unit = runBlocking {
        server.enqueue(MockResponse().setResponseCode(204))
        val result = HttpLogUploader(endpoint()).upload(meta(), logFile)
        assertTrue(result is UploadResult.Success)
    }

    @Test
    public fun `429 throttled maps to Retry`(): Unit = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429))
        assertTrue(HttpLogUploader(endpoint()).upload(meta(), logFile) is UploadResult.Retry)
    }

    @Test
    public fun `500 server error maps to Retry`(): Unit = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500))
        assertTrue(HttpLogUploader(endpoint()).upload(meta(), logFile) is UploadResult.Retry)
    }

    @Test
    public fun `400 bad request maps to permanent Fail`(): Unit = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400))
        assertTrue(HttpLogUploader(endpoint()).upload(meta(), logFile) is UploadResult.Fail)
    }

    @Test
    public fun `I O failure maps to Retry`(): Unit = runBlocking {
        server.shutdown() // nothing listening -> connection refused
        val result = HttpLogUploader(endpoint()).upload(meta(), logFile)
        assertTrue(result is UploadResult.Retry)
    }

    @Test
    public fun `request is an idempotent PUT keyed by session id with metadata and auth headers`(): Unit =
        runBlocking {
            server.enqueue(MockResponse().setResponseCode(204))

            HttpLogUploader(
                endpoint = endpoint(),
                headers = { mapOf("Authorization" to "Bearer tok") },
            ).upload(meta(SESSION_ID), logFile)

            val request = server.takeRequest()
            assertEquals("PUT", request.method)
            assertEquals("/sessions/$SESSION_ID", request.path)
            assertEquals("application/gzip", request.getHeader("Content-Type"))
            assertEquals("main", request.getHeader("X-VaultLog-Process"))
            assertEquals("7.6.0", request.getHeader("X-VaultLog-App-Version"))
            assertEquals("crash", request.getHeader("X-VaultLog-Exit-Reason"))
            assertEquals("Bearer tok", request.getHeader("Authorization"))
            assertEquals(32, request.bodySize)
        }

    private companion object {
        const val SESSION_ID = "0197a3b2-4c1d-7e5f-8a9b-0c1d2e3f4a5b"
    }
}
