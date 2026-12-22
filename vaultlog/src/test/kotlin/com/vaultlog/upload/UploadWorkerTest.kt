package com.vaultlog.upload

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker.Result
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import com.vaultlog.VaultLog
import com.vaultlog.core.SessionIds
import com.vaultlog.model.SessionMeta
import com.vaultlog.model.UploadResult
import com.vaultlog.store.SessionStore
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.DataOutputStream
import java.io.File
import java.util.zip.GZIPInputStream

/** One test only: VaultLog is a process-wide singleton and can be initialized once. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
public class UploadWorkerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val uploads = mutableListOf<String>()
    private val plainFrame = byteArrayOf(0) + "ok\n".toByteArray()
    private val unreadableFrame = ByteArray(40).also { it[0] = 1; it[1] = 12 }

    private fun upload(sessionId: String): Result = runBlocking {
        TestListenableWorkerBuilder<UploadWorker>(context)
            .setInputData(workDataOf(UploadScheduler.KEY_SESSION_ID to sessionId))
            .build()
            .doWork()
    }

    private fun closedSession(frame: ByteArray): File {
        val now = System.currentTimeMillis()
        val id = SessionIds.new(now)
        val dir = File(context.filesDir, "vaultlog/${id}__main").apply { mkdirs() }
        val meta = JSONObject().put("sessionId", id).put("process", "main").put("startedAt", now)
        File(dir, "meta.json").writeText(meta.toString())
        DataOutputStream(File(dir, "chunk_000.vlog").outputStream()).use {
            it.writeInt(frame.size)
            it.write(frame)
        }
        return dir
    }

    private fun idOf(dir: File) = dir.name.substringBefore("__")

    @Test
    public fun `only complete readable sessions are marked uploaded`() {
        VaultLog.init(context) {
            localStore { encrypted = false }
            uploadConstraints { periodicSweepHours = 6 }
            uploader(object : LogUploader {
                override suspend fun upload(meta: SessionMeta, gzippedLog: File): UploadResult {
                    uploads += GZIPInputStream(gzippedLog.inputStream()).reader().readText()
                    return UploadResult.Success
                }
            })
        }
        VaultLog.i("test", "hello-live")
        assertTrue(VaultLog.flush())
        VaultLog.uploadCurrentSession()

        val liveId = checkNotNull(VaultLog.sessionId)
        assertEquals(Result.success(), upload(liveId))
        assertTrue(uploads.single().contains("hello-live"))
        assertFalse(SessionStore.isUploaded(checkNotNull(SessionStore.findSessionDir(context, liveId))))

        val complete = closedSession(plainFrame)
        assertEquals(Result.success(), upload(idOf(complete)))
        assertTrue(SessionStore.isUploaded(complete))

        val unreadable = closedSession(unreadableFrame)
        assertEquals(Result.failure(), upload(idOf(unreadable)))
        assertFalse(SessionStore.isUploaded(unreadable))

        VaultLog.setEnabled(false)
        val whileDisabled = closedSession(plainFrame)
        assertEquals(Result.failure(), upload(idOf(whileDisabled)))
        assertFalse(SessionStore.isUploaded(whileDisabled))

        VaultLog.setUser("user-42")
        VaultLog.key("branch", "north")
        VaultLog.flush()
        val liveMeta = File(checkNotNull(SessionStore.findSessionDir(context, liveId)), "meta.json")
        assertFalse(liveMeta.readText().contains("context"))

        assertEquals(2, uploads.size)
        assertTrue(context.cacheDir.listFiles().orEmpty().none { it.name.startsWith("vaultlog-") })
    }
}
