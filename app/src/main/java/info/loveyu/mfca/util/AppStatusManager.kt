package info.loveyu.mfca.util

import android.content.Context
import info.loveyu.mfca.config.AppStatusConfig
import org.snakeyaml.engine.v2.api.Dump
import org.snakeyaml.engine.v2.api.DumpSettings
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.io.File

object AppStatusManager {
    private const val STATUS_FILE_NAME = "app_status.yaml"

    private val loadSettings = LoadSettings.builder().build()
    private val dumpSettings = DumpSettings.builder().build()
    private val fileLock = Any()

    fun loadStatus(context: Context): AppStatusConfig {
        val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
        val file = File(baseDir, STATUS_FILE_NAME)
        synchronized(fileLock) {
            if (!file.exists()) {
                return AppStatusConfig()
            }

            return try {
                val data = Load(loadSettings).loadFromString(file.readText()) as? Map<String, Any>
                    ?: return AppStatusConfig()

                AppStatusConfig(
                    configUrl = data["configUrl"] as? String ?: "",
                    isRunning = data["isRunning"] as? Boolean ?: false,
                    isReceivingEnabled = data["isReceivingEnabled"] as? Boolean ?: true,
                    isForwardingEnabled = data["isForwardingEnabled"] as? Boolean ?: true,
                    isWakeLockEnabled = data["isWakeLockEnabled"] as? Boolean ?: false,
                    isWifiLockEnabled = data["isWifiLockEnabled"] as? Boolean ?: false,
                    autoStart = data["autoStart"] as? Boolean ?: false,
                    appAutoStartOnBoot = data["appAutoStartOnBoot"] as? Boolean ?: false
                )
            } catch (e: Exception) {
                LogManager.logWarn("APP_STATUS", "Failed to load status: ${e.message}")
                AppStatusConfig()
            }
        }
    }

    fun saveStatus(context: Context, status: AppStatusConfig) {
        synchronized(fileLock) {
            try {
                val saveYaml = Dump(dumpSettings)

                val data = mapOf(
                    "configUrl" to status.configUrl,
                    "isRunning" to status.isRunning,
                    "isReceivingEnabled" to status.isReceivingEnabled,
                    "isForwardingEnabled" to status.isForwardingEnabled,
                    "isWakeLockEnabled" to status.isWakeLockEnabled,
                    "isWifiLockEnabled" to status.isWifiLockEnabled,
                    "autoStart" to status.autoStart,
                    "appAutoStartOnBoot" to status.appAutoStartOnBoot
                )

                val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
                baseDir.mkdirs()
                val file = File(baseDir, STATUS_FILE_NAME)
                val tmpFile = File(baseDir, ".$STATUS_FILE_NAME.${System.nanoTime()}.tmp")
                try {
                    tmpFile.writeText(saveYaml.dumpToString(data))
                    if (!tmpFile.renameTo(file)) {
                        tmpFile.copyTo(file, overwrite = true)
                        tmpFile.delete()
                    }
                } catch (e: Exception) {
                    runCatching { tmpFile.delete() }
                    throw e
                }
                LogManager.logDebug("APP_STATUS", "Status saved")
            } catch (e: Exception) {
                LogManager.logWarn("APP_STATUS", "Failed to save status: ${e.message}")
            }
        }
    }
}
