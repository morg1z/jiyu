package com.haise.jiyu.work

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import com.haise.jiyu.backup.BackupManager
import com.haise.jiyu.settings.SettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.time.LocalDate

/** Regresní testy pro [AutoBackupWorker] (audit DATA-12). */
@RunWith(RobolectricTestRunner::class)
class AutoBackupWorkerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun workerParams(runAttemptCount: Int = 0): WorkerParameters = mockk(relaxed = true) {
        every { this@mockk.runAttemptCount } returns runAttemptCount
    }

    @Test
    fun `DATA-12 unavailable SAF folder falls back to app storage and raises fallback warning`() = runBlocking {
        val backupManager = mockk<BackupManager>()
        val settings = mockk<SettingsRepository>(relaxed = true)
        every { settings.backupFolderUri } returns flowOf("content://invalid.provider/tree/missing")
        coEvery { backupManager.exportToFile(any()) } answers {
            firstArg<File>().writeText("""{"version":1}""")
            Result.success(Unit)
        }

        val worker = AutoBackupWorker(context, workerParams(), backupManager, settings)
        val result = worker.doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 1) { settings.setAutoBackupSafFallbackWarning(true) }
        val saved = File(File(context.getExternalFilesDir(null), "backups"), "jiyu_auto_${LocalDate.now()}.json")
        assertTrue("fallback backup file must exist", saved.isFile)
    }

    @Test
    fun `DATA-12 failed export never deletes existing auto-backups`() = runBlocking {
        val dir = File(context.getExternalFilesDir(null), "backups").also { it.mkdirs() }
        val existing = File(dir, "jiyu_auto_${LocalDate.now()}.json").apply { writeText("""{"keep":true}""") }
        val older = File(dir, "jiyu_auto_2020-01-01.json").apply { writeText("""{"older":true}""") }

        val backupManager = mockk<BackupManager>()
        val settings = mockk<SettingsRepository>(relaxed = true)
        every { settings.backupFolderUri } returns flowOf(null)
        coEvery { backupManager.exportToFile(any()) } returns Result.failure(IllegalStateException("disk full"))

        val worker = AutoBackupWorker(context, workerParams(runAttemptCount = 0), backupManager, settings)
        val result = worker.doWork()

        assertEquals(ListenableWorker.Result.retry(), result)
        assertTrue("existing same-day backup must survive failed export", existing.isFile)
        assertTrue("older backup must survive failed export", older.isFile)
        assertEquals("""{"keep":true}""", existing.readText())
    }
}
