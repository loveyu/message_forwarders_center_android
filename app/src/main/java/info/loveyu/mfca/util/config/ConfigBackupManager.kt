package info.loveyu.mfca.util.config

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ConfigBackupManager {

    private const val BACKUP_DIR = "config_backups"
    private const val BACKUP_PREFIX = "config_backup_"
    private const val BACKUP_SUFFIX = ".yaml"
    private const val MAX_BACKUPS = 50

    data class BackupInfo(
        val file: File,
        val timestamp: Date,
        val displayName: String
    )

    fun getBackupDir(context: Context): File {
        val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(baseDir, BACKUP_DIR)
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    private val backupLock = Any()

    fun backupCurrentConfig(context: Context, configJson: String): BackupInfo? = synchronized(backupLock) {
        try {
            val backupDir = getBackupDir(context)
            val now = Date()
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.getDefault()).format(now)
            var backupFile = File(backupDir, "$BACKUP_PREFIX$timestamp$BACKUP_SUFFIX")
            var suffix = 1
            while (backupFile.exists()) {
                backupFile = File(backupDir, "$BACKUP_PREFIX${timestamp}_${suffix++}$BACKUP_SUFFIX")
            }
            val tmpFile = File(backupDir, ".$BACKUP_PREFIX${timestamp}_${System.nanoTime()}.tmp")
            try {
                tmpFile.writeText(configJson)
                if (!tmpFile.renameTo(backupFile)) {
                    tmpFile.copyTo(backupFile, overwrite = true)
                    tmpFile.delete()
                }
            } catch (e: Exception) {
                runCatching { tmpFile.delete() }
                throw e
            }
            pruneOldBackups(backupDir)

            BackupInfo(
                file = backupFile,
                timestamp = now,
                displayName = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(now)
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun pruneOldBackups(backupDir: File) {
        val files =
            backupDir.listFiles { f ->
                f.isFile && f.name.startsWith(BACKUP_PREFIX) && f.name.endsWith(BACKUP_SUFFIX)
            } ?: return
        if (files.size <= MAX_BACKUPS) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_BACKUPS)
            .forEach { runCatching { it.delete() } }
    }

    fun listBackups(context: Context): List<BackupInfo> {
        val backupDir = getBackupDir(context)
        val msFormat = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.getDefault())
        val secFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault())

        return backupDir.listFiles()
            ?.filter { it.name.startsWith(BACKUP_PREFIX) && it.name.endsWith(BACKUP_SUFFIX) }
            ?.mapNotNull { file ->
                try {
                    val timestampStr = file.name
                        .removePrefix(BACKUP_PREFIX)
                        .removeSuffix(BACKUP_SUFFIX)
                    val timestamp =
                        runCatching { msFormat.parse(timestampStr) }.getOrNull()
                            ?: runCatching { secFormat.parse(timestampStr) }.getOrNull()
                            ?: Date(file.lastModified())
                    val displayName = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(timestamp)

                    BackupInfo(
                        file = file,
                        timestamp = timestamp,
                        displayName = displayName
                    )
                } catch (e: Exception) {
                    null
                }
            }
            ?.sortedByDescending { it.timestamp }
            ?: emptyList()
    }

    fun restoreBackup(backup: BackupInfo): String? {
        return try {
            backup.file.readText()
        } catch (e: Exception) {
            null
        }
    }

    fun deleteBackup(backup: BackupInfo): Boolean {
        return try {
            backup.file.delete()
        } catch (e: Exception) {
            false
        }
    }

    fun clearAllBackups(context: Context): Boolean {
        return try {
            val backupDir = getBackupDir(context)
            backupDir.listFiles()?.forEach { it.delete() }
            true
        } catch (e: Exception) {
            false
        }
    }
}
