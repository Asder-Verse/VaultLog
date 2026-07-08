package com.vaultlog.upload

import android.net.Uri
import com.google.firebase.storage.FirebaseStorage
import com.google.firebase.storage.StorageException
import com.google.firebase.storage.StorageMetadata
import com.vaultlog.model.SessionMeta
import com.vaultlog.model.UploadResult
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import kotlin.coroutines.resume

/**
 * [LogUploader] backed by Cloud Storage for Firebase in the host's own project
 * (default FirebaseApp). Selected via `uploadTo(LogDestination.FirebaseStorage(...))`.
 *
 * Requirements on the host side:
 *  - Blaze pricing plan (Cloud Storage requires it),
 *  - `implementation("com.google.firebase:firebase-storage")` in the app module
 *    (the library only compiles against it),
 *  - bucket security rules restricting `{pathPrefix}/..` to writes by
 *    authenticated clients and reads by nobody (backend/console access only).
 *
 * Objects land at `{pathPrefix}/{sessionId}.jsonl.gz` — the same session ID as
 * the `vaultlog_session_id` key on Crashlytics reports — with process, app
 * version, start time and exit reason attached as custom object metadata.
 */
public class FirebaseStorageUploader(
    private val pathPrefix: String = "vaultlog/sessions",
    private val bucketUrl: String? = null,
) : LogUploader {

    override suspend fun upload(meta: SessionMeta, gzippedLog: File): UploadResult {
        val storage = runCatching {
            bucketUrl?.let(FirebaseStorage::getInstance) ?: FirebaseStorage.getInstance()
        }.getOrElse { return UploadResult.Fail(it) } // no default FirebaseApp / bad bucket

        val reference = storage.reference
            .child("${pathPrefix.trim('/')}/${meta.sessionId}.jsonl.gz")

        val metadata = StorageMetadata.Builder()
            .setContentType("application/gzip")
            .setCustomMetadata("process", meta.processName)
            .setCustomMetadata("appVersion", meta.appVersion)
            .setCustomMetadata("startedAt", meta.startedAtEpochMillis.toString())
            .setCustomMetadata("exitReason", meta.exitReason ?: "unknown")
            .build()

        return suspendCancellableCoroutine { continuation ->
            val task = reference.putFile(Uri.fromFile(gzippedLog), metadata)
            task.addOnSuccessListener {
                continuation.resume(UploadResult.Success)
            }
            task.addOnFailureListener { error ->
                continuation.resume(classify(error))
            }
            continuation.invokeOnCancellation { runCatching { task.cancel() } }
        }
    }

    private fun classify(error: Exception): UploadResult {
        val code = (error as? StorageException)?.errorCode
        return when (code) {
            // Configuration problems — retrying cannot succeed.
            StorageException.ERROR_NOT_AUTHENTICATED,
            StorageException.ERROR_NOT_AUTHORIZED,
            StorageException.ERROR_BUCKET_NOT_FOUND,
            StorageException.ERROR_PROJECT_NOT_FOUND,
            -> UploadResult.Fail(error)
            // Network, quota, retry-limit, unknown — transient.
            else -> UploadResult.Retry(error)
        }
    }
}
