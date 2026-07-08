package com.vaultlog.upload

import com.vaultlog.model.SessionMeta
import com.vaultlog.model.UploadResult
import java.io.File

/**
 * Host-provided delivery of a complete session log.
 *
 * VaultLog owns scheduling (WorkManager: unmetered + battery-not-low by default),
 * retry/backoff, and preparation: [gzippedLog] is the full session as gzip-compressed
 * JSON Lines, already decrypted from the at-rest store for transport over the host's
 * authenticated channel. Store it under [SessionMeta.sessionId] — that is the value
 * of the `vaultlog_session_id` key on the corresponding Crashlytics reports.
 */
public interface LogUploader {
    public suspend fun upload(meta: SessionMeta, gzippedLog: File): UploadResult
}
