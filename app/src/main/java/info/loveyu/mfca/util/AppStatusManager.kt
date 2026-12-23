package info.loveyu.mfca.util

import android.content.Context
import info.loveyu.mfca.config.AppStatusConfig
import info.loveyu.mfca.receiver.ServiceWatchdogJob
import info.loveyu.mfca.service.ForwardService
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

    /**
     * 读取持久化运行状态。
     * 优先使用内部私有目录（开机解锁后立即可读，不依赖外部 FUSE 挂载），
     * 首次升级时自动将旧外部存储中的状态文件迁移到内部目录并清理旧文件。
     */
    fun loadStatus(context: Context): AppStatusConfig {
        val internalFile = File(context.filesDir, STATUS_FILE_NAME)
        val legacyExternalFile =
            runCatching { context.getExternalFilesDir(null)?.let { File(it, STATUS_FILE_NAME) } }
                .getOrNull()
        val fallbackAutoStart = runCatching { Preferences(context).autoStart }.getOrDefault(false)
        return loadStatusFromFiles(
            internalFile = internalFile,
            legacyExternalFile = legacyExternalFile,
            fallbackAutoStart = fallbackAutoStart,
        )
    }

    internal fun loadStatusFromFiles(
        internalFile: File,
        legacyExternalFile: File?,
        fallbackAutoStart: Boolean,
    ): AppStatusConfig {
        synchronized(fileLock) {
            if (internalFile.exists()) {
                return parseStatusFile(internalFile)
                    ?: defaultStatusWithAutoStart(fallbackAutoStart)
            }
            if (legacyExternalFile != null && legacyExternalFile.exists()) {
                val migrated = parseStatusFile(legacyExternalFile)
                if (migrated != null) {
                    val saved = saveStatusToFile(internalFile, migrated)
                    if (saved) {
                        runCatching { legacyExternalFile.delete() }
                        LogManager.logInfo("APP_STATUS", "Migrated app_status.yaml from external to internal storage")
                    }
                    return migrated
                }
            }
            return defaultStatusWithAutoStart(fallbackAutoStart)
        }
    }

    /** 统一更新开机自启开关，同步落盘 Preferences 与内部状态文件，并维护看门狗调度。 */
    fun setAutoStart(context: Context, enabled: Boolean): AppStatusConfig {
        val preferences = Preferences(context)
        preferences.autoStart = enabled
        val updated =
            synchronized(fileLock) {
                val current = loadStatus(context)
                val next = current.copy(autoStart = enabled, appAutoStartOnBoot = enabled)
                saveStatusToFile(File(context.filesDir, STATUS_FILE_NAME), next)
                next
            }
        if (enabled) {
            ServiceWatchdogJob.schedule(context)
        } else if (!ForwardService.isServiceAlive()) {
            ServiceWatchdogJob.cancel(context)
        }
        return updated
    }

    fun saveStatus(context: Context, status: AppStatusConfig) {
        synchronized(fileLock) {
            saveStatusToFile(File(context.filesDir, STATUS_FILE_NAME), status)
        }
    }

    /** 在 fileLock 内原子执行读-改-写，避免并发修改不同开关互相覆盖丢更新。 */
    fun updateStatus(context: Context, transform: (AppStatusConfig) -> AppStatusConfig): AppStatusConfig {
        return synchronized(fileLock) {
            val next = transform(loadStatus(context))
            saveStatusToFile(File(context.filesDir, STATUS_FILE_NAME), next)
            next
        }
    }

    internal fun saveStatusToFile(file: File, status: AppStatusConfig): Boolean {
        return try {
            val saveYaml = Dump(dumpSettings)
            val data =
                mapOf(
                    "configUrl" to status.configUrl,
                    "isRunning" to status.isRunning,
                    "isReceivingEnabled" to status.isReceivingEnabled,
                    "isForwardingEnabled" to status.isForwardingEnabled,
                    "isWakeLockEnabled" to status.isWakeLockEnabled,
                    "isWifiLockEnabled" to status.isWifiLockEnabled,
                    "autoStart" to status.autoStart,
                    "appAutoStartOnBoot" to status.appAutoStartOnBoot,
                )

            val baseDir = file.parentFile
            if (baseDir != null && !baseDir.exists()) {
                baseDir.mkdirs()
            }
            val tmpFile = File(baseDir, ".${file.name}.${System.nanoTime()}.tmp")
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
            true
        } catch (e: Exception) {
            LogManager.logWarn("APP_STATUS", "Failed to save status: ${e.message}")
            false
        }
    }

    private fun parseStatusFile(file: File): AppStatusConfig? {
        return try {
            val data =
                Load(loadSettings).loadFromString(file.readText()) as? Map<*, *> ?: return null
            val autoStart = data["autoStart"] as? Boolean ?: false
            AppStatusConfig(
                configUrl = data["configUrl"] as? String ?: "",
                isRunning = data["isRunning"] as? Boolean ?: false,
                isReceivingEnabled = data["isReceivingEnabled"] as? Boolean ?: true,
                isForwardingEnabled = data["isForwardingEnabled"] as? Boolean ?: true,
                isWakeLockEnabled = data["isWakeLockEnabled"] as? Boolean ?: false,
                isWifiLockEnabled = data["isWifiLockEnabled"] as? Boolean ?: false,
                autoStart = autoStart,
                appAutoStartOnBoot = data["appAutoStartOnBoot"] as? Boolean ?: autoStart,
            )
        } catch (e: Exception) {
            LogManager.logWarn("APP_STATUS", "Failed to load status: ${e.message}")
            null
        }
    }

    private fun defaultStatusWithAutoStart(autoStart: Boolean): AppStatusConfig {
        return AppStatusConfig(autoStart = autoStart, appAutoStartOnBoot = autoStart)
    }
}
