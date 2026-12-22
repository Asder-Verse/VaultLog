package com.vaultlog.upload

import android.util.Log

/**
 * Where full session logs are shipped — chosen once, at integration time, via
 * `VaultLog.init { uploadTo(...) }`. Exactly one of:
 *
 *  - [HostServer]: the host app's backend API (PUT gzip keyed by session ID).
 *    Recommended for fintech: reuses the app's auth, audit and retention stack.
 *  - [FirebaseStorage]: a Cloud Storage for Firebase bucket in the host's own
 *    Firebase project. Requires the Blaze plan and the host adding
 *    `com.google.firebase:firebase-storage` to its dependencies.
 *
 * Hosts with bespoke needs (presigned URLs, multipart, custom clients) can
 * ignore this and pass their own implementation to `uploader(...)` instead.
 */
public sealed class LogDestination {

    /** Host-owned endpoint; see [HttpLogUploader] for the exact HTTP contract. */
    public class HostServer(
        public val endpoint: String,
        /** Invoked per attempt — short-lived auth tokens stay fresh across retries. */
        public val headers: () -> Map<String, String> = { emptyMap() },
    ) : LogDestination()

    /**
     * Cloud Storage for Firebase in the host's project. Objects land at
     * `{pathPrefix}/{sessionId}.jsonl.gz` with session metadata attached.
     * [bucketUrl] (e.g. "gs://my-app-logs") targets a non-default bucket.
     */
    public class FirebaseStorage(
        public val pathPrefix: String = "vaultlog/sessions",
        public val bucketUrl: String? = null,
    ) : LogDestination()

    internal fun createUploader(): LogUploader? = when (this) {
        is HostServer -> HttpLogUploader(endpoint, headers)
        is FirebaseStorage ->
            // firebase-storage is compileOnly for the library; loading the
            // uploader fails cleanly if the host didn't add the dependency.
            runCatching<LogUploader> {
                Class.forName("com.google.firebase.storage.FirebaseStorage")
                FirebaseStorageUploader(pathPrefix, bucketUrl)
            }
                .getOrElse { t ->
                    Log.e(
                        "VaultLog",
                        "LogDestination.FirebaseStorage requires the host to add " +
                            "com.google.firebase:firebase-storage — uploads disabled",
                        t,
                    )
                    null
                }
    }
}
