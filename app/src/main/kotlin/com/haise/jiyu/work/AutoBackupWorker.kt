package com.haise.jiyu.work

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.haise.jiyu.backup.BackupManager
import com.haise.jiyu.settings.SettingsRepository
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.flow.first
import java.io.File
import java.time.LocalDate

/** Výsledek běhu automatické zálohy pro zobrazení varování při selhání SAF složky (DATA-12). */
internal enum class AutoBackupOutcome {
    SAVED_TO_TARGET,
    FELL_BACK_TO_APP_STORAGE,
    FAILED,
}

@HiltWorker
class AutoBackupWorker @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted params: WorkerParameters,
    private val backupManager: BackupManager,
    private val settings: SettingsRepository,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        return try {
            val folderUri = settings.backupFolderUri.first()
            val outcome = if (folderUri != null) {
                backupToSaf(folderUri)
            } else {
                if (backupToAppStorage()) AutoBackupOutcome.SAVED_TO_TARGET else AutoBackupOutcome.FAILED
            }
            when (outcome) {
                AutoBackupOutcome.SAVED_TO_TARGET -> {
                    settings.setAutoBackupSafFallbackWarning(false)
                    Result.success()
                }
                AutoBackupOutcome.FELL_BACK_TO_APP_STORAGE -> {
                    // Audit DATA-12: uživatel musí v nastavení vidět, že vybraná SAF složka nebyla
                    // dostupná a záloha skončila jen v interním úložišti aplikace.
                    settings.setAutoBackupSafFallbackWarning(true)
                    Result.success()
                }
                AutoBackupOutcome.FAILED -> {
                    // exportToUri/exportToFile vrací Result - selhaný export nesmí spouštět rotaci.
                    if (runAttemptCount < 3) Result.retry() else Result.failure()
                }
            }
        } catch (e: Exception) {
            // Zrušení nesmí přejít do retry (audit #7).
            if (e is kotlinx.coroutines.CancellationException) throw e
            // Trvalá chyba (např. uživatel odebral oprávnění k SAF složce) by se jinak
            // opakovala navždy při každém periodickém běhu - stejný strop jako SyncWorker.
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }

    /** Zálohuje do uživatelem vybrané SAF složky (může být lokálně synchronizovaná cloudová složka). */
    private suspend fun backupToSaf(folderUriString: String): AutoBackupOutcome {
        val treeUri = Uri.parse(folderUriString)
        val dir = DocumentFile.fromTreeUri(context, treeUri)
        if (dir == null || !dir.canWrite()) {
            return if (backupToAppStorage()) AutoBackupOutcome.FELL_BACK_TO_APP_STORAGE else AutoBackupOutcome.FAILED
        }
        val fileName = "jiyu_auto_${LocalDate.now()}.json"
        val tempFileName = "jiyu_auto_${LocalDate.now()}.tmp.json"

        // Audit DATA-12: nejdřív zapíšeme do dočasného souboru, aby při chybě exportu zůstal
        // případný starší dnešní soubor zachován; starý dnešní soubor smažeme až po úspěchu.
        dir.findFile(tempFileName)?.delete()
        val tempFile = dir.createFile("application/json", tempFileName)
            ?: return if (backupToAppStorage()) AutoBackupOutcome.FELL_BACK_TO_APP_STORAGE else AutoBackupOutcome.FAILED
        if (backupManager.exportToUri(tempFile.uri).isFailure) {
            // Oklestěný/prázdný soubor po selhaném exportu nesmí zůstat jako "záloha".
            tempFile.delete()
            return AutoBackupOutcome.FAILED
        }

        val previousSameDay = dir.findFile(fileName)
        previousSameDay?.delete()
        tempFile.renameTo(fileName)

        // Rotace AŽ PO úspěšném zápisu nové zálohy.
        dir.listFiles()
            .filter { it.name?.startsWith("jiyu_auto_") == true && it.name?.endsWith(".tmp.json") != true }
            .sortedByDescending { it.lastModified() }
            .drop(3)
            .forEach { it.delete() }
        return AutoBackupOutcome.SAVED_TO_TARGET
    }

    private suspend fun backupToAppStorage(): Boolean {
        val dir = File(context.getExternalFilesDir(null), "backups").also { it.mkdirs() }
        val target = File(dir, "jiyu_auto_${LocalDate.now()}.json")
        val temp = File(dir, "jiyu_auto_${LocalDate.now()}.tmp.json")
        if (backupManager.exportToFile(temp).isFailure) {
            temp.delete()
            return false
        }
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
        // Keep only the 3 most recent auto-backups
        dir.listFiles()
            ?.filter { it.name.startsWith("jiyu_auto_") && !it.name.endsWith(".tmp.json") }
            ?.sortedByDescending { it.lastModified() }
            ?.drop(3)
            ?.forEach { it.delete() }
        return true
    }
}
