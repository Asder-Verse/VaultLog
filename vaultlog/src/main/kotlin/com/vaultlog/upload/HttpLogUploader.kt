package com.vaultlog.upload

import com.vaultlog.model.SessionMeta
import com.vaultlog.model.UploadResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Ready-made [LogUploader] for hosts that just want session logs on their
 * backend without writing networking code. Dependency-free (HttpURLConnection)
 * so it works regardless of the host's HTTP stack.
 *
 * Uploads as `PUT {endpoint}/{sessionId}` with a gzip body — PUT keyed by
 * session ID is idempotent, so WorkManager retries can never duplicate a
 * session server-side (latest write wins).
 *
 * ```kotlin
 * uploader(HttpLogUploader(
 *     endpoint = "https://api.example.com/v1/diagnostics/sessions",
 *     headers = { mapOf("Authorization" to "Bearer ${tokenProvider.token()}") },
 * ))
 * ```
 *
 * [headers] is invoked per attempt, so short-lived auth tokens stay fresh
 * across WorkManager retries.
 */
public class HttpLogUploader(
    private val endpoint: String,
    private val headers: () -> Map<String, String> = { emptyMap() },
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 30_000,
) : LogUploader {

    override suspend fun upload(meta: SessionMeta, gzippedLog: File): UploadResult =
        withContext(Dispatchers.IO) {
            runCatching { attempt(meta, gzippedLog) }
                .getOrElse { UploadResult.Retry(it) } // I/O failure -> transient
        }

    private fun attempt(meta: SessionMeta, gzippedLog: File): UploadResult {
        val connection = URL("${endpoint.trimEnd('/')}/${meta.sessionId}")
            .openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "PUT"
            connection.doOutput = true
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.setRequestProperty("Content-Type", "application/gzip")
            connection.setRequestProperty("X-VaultLog-Process", meta.processName)
            connection.setRequestProperty("X-VaultLog-App-Version", meta.appVersion)
            connection.setRequestProperty("X-VaultLog-Started-At", meta.startedAtEpochMillis.toString())
            connection.setRequestProperty("X-VaultLog-Exit-Reason", meta.exitReason ?: "unknown")
            for ((key, value) in headers()) connection.setRequestProperty(key, value)
            connection.setFixedLengthStreamingMode(gzippedLog.length())

            connection.outputStream.use { out ->
                gzippedLog.inputStream().use { it.copyTo(out) }
            }

            return when (val code = connection.responseCode) {
                in 200..299 -> UploadResult.Success
                408, 429 -> UploadResult.Retry() // timeout / throttled
                in 400..499 -> UploadResult.Fail( // our request is wrong; retrying won't help
                    IllegalStateException("upload rejected: HTTP $code"),
                )
                else -> UploadResult.Retry( // 5xx and anything unexpected
                    IllegalStateException("upload failed: HTTP $code"),
                )
            }
        } finally {
            connection.disconnect()
        }
    }
}
