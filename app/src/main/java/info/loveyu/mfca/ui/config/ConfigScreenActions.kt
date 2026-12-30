package info.loveyu.mfca.ui.config

import android.content.Context
import android.content.Intent
import android.widget.Toast
import info.loveyu.mfca.R
import info.loveyu.mfca.config.ConfigLoader
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.Preferences
import info.loveyu.mfca.util.SensitiveRedactor
import info.loveyu.mfca.util.config.ConfigBackupManager
import info.loveyu.mfca.util.config.ConfigDownloader
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 封装配置页的编辑、下载、重载与备份恢复动作，保持 [ConfigActivity] UI 文件精简。 */
internal object ConfigScreenActions {

    fun openFileWithEditor(context: Context, file: File) {
        try {
            val uri =
                androidx.core.content.FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    file,
                )
            val intent =
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "text/yaml")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            context.startActivity(Intent.createChooser(intent, "选择编辑器"))
        } catch (e: Exception) {
            Toast.makeText(context, "无法打开文件: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    fun openCurrentConfigInEditor(
        context: Context,
        scope: CoroutineScope,
        preferences: Preferences,
    ) {
        scope.launch {
            val currentConfig = withContext(Dispatchers.IO) { preferences.loadFullConfig() }
            if (currentConfig.isNullOrBlank()) {
                Toast.makeText(context, R.string.config_not_found, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val result =
                withContext(Dispatchers.IO) {
                    runCatching {
                        // 写入应用私有 cacheDir/shared_config 并清理旧版遗留外存明文配置，避免凭据暴露在外部存储
                        context.getExternalFilesDir(null)?.let { ext ->
                            runCatching { File(ext, "current_config.yaml").delete() }
                        }
                        val dir = File(context.cacheDir, "shared_config").apply { mkdirs() }
                        val tempFile = File(dir, "current_config.yaml")
                        tempFile.writeText(currentConfig)
                        tempFile
                    }
                }
            result
                .onSuccess { openFileWithEditor(context, it) }
                .onFailure { e -> Toast.makeText(context, "无法打开文件: ${e.message}", Toast.LENGTH_SHORT).show() }
        }
    }

    fun restartService(context: Context) {
        val intent =
            Intent(context, ForwardService::class.java).apply {
                action =
                    if (ForwardService.isServiceAlive()) {
                        ForwardService.ACTION_RELOAD_CONFIG
                    } else {
                        ForwardService.ACTION_START
                    }
            }
        runCatching { context.startForegroundService(intent) }.onFailure { e ->
            LogManager.logWarn("CONFIG", "启动或重载 ForwardService 失败: ${e.message}")
        }
    }

    fun downloadConfig(
        context: Context,
        scope: CoroutineScope,
        preferences: Preferences,
        targetUrl: String,
        onLoadingChanged: (Boolean) -> Unit,
    ) {
        if (targetUrl.isBlank()) {
            Toast.makeText(context, R.string.config_url_hint, Toast.LENGTH_SHORT).show()
            return
        }
        onLoadingChanged(true)
        LogManager.logDebug("CONFIG", "开始下载配置: ${SensitiveRedactor.redactUrl(targetUrl)}")
        ConfigDownloader.downloadConfig(context, targetUrl, insecure = preferences.insecureConfigDownload) { result ->
            result.fold(
                onSuccess = { content ->
                    LogManager.logDebug("CONFIG", "配置下载成功，开始解析...")
                    scope.launch {
                        val applyResult =
                            withContext(Dispatchers.IO) {
                                runCatching {
                                    val config = ConfigLoader.loadConfig(content)
                                    LogManager.logDebug("CONFIG", "配置解析成功，版本: ${config.version}")
                                    val currentConfig = preferences.loadFullConfig()
                                    if (currentConfig != null) {
                                        ConfigBackupManager.backupCurrentConfig(context, currentConfig)
                                        LogManager.logDebug("CONFIG", "原配置已备份")
                                    }
                                    preferences.saveFullConfig(content)
                                    preferences.configFilePath = targetUrl
                                }
                            }
                        onLoadingChanged(false)
                        applyResult
                            .onSuccess {
                                ForwardService.currentConfigUrl = targetUrl
                                restartService(context)
                                LogManager.logInfo("CONFIG", "YAML配置应用成功")
                                Toast.makeText(context, R.string.config_download_success, Toast.LENGTH_SHORT).show()
                            }
                            .onFailure { e ->
                                LogManager.logError("CONFIG", "配置解析失败: ${e.message}")
                                Toast.makeText(context, R.string.config_validate_failed, Toast.LENGTH_SHORT).show()
                            }
                    }
                },
                onFailure = { error ->
                    onLoadingChanged(false)
                    LogManager.logError("CONFIG", "配置下载失败: ${error.message}")
                    Toast.makeText(context, R.string.config_download_failed, Toast.LENGTH_SHORT).show()
                },
            )
        }
    }

    fun reloadConfig(
        context: Context,
        scope: CoroutineScope,
        preferences: Preferences,
    ) {
        scope.launch {
            val outcome =
                withContext(Dispatchers.IO) {
                    val savedConfig = preferences.loadFullConfig() ?: return@withContext null
                    runCatching {
                        ConfigLoader.loadConfig(savedConfig)
                        LogManager.logDebug("CONFIG", "配置解析成功")
                    }
                }
            if (outcome == null) {
                LogManager.logWarn("CONFIG", "无保存的配置")
                Toast.makeText(context, R.string.config_reload_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }
            outcome
                .onSuccess {
                    restartService(context)
                    LogManager.logInfo("CONFIG", "配置重载成功")
                    Toast.makeText(context, R.string.config_reload_success, Toast.LENGTH_SHORT).show()
                }
                .onFailure { e ->
                    LogManager.logError("CONFIG", "配置重载失败: ${e.message}")
                    Toast.makeText(context, R.string.config_reload_failed, Toast.LENGTH_SHORT).show()
                }
        }
    }

    fun restoreBackup(
        context: Context,
        scope: CoroutineScope,
        preferences: Preferences,
        backup: ConfigBackupManager.BackupInfo,
    ) {
        scope.launch {
            val outcome =
                withContext(Dispatchers.IO) {
                    val content = ConfigBackupManager.restoreBackup(backup) ?: return@withContext null
                    runCatching {
                        ConfigLoader.loadConfig(content)
                        val currentConfig = preferences.loadFullConfig()
                        if (currentConfig != null) {
                            ConfigBackupManager.backupCurrentConfig(context, currentConfig)
                        }
                        preferences.saveFullConfig(content)
                    }
                }
            if (outcome == null) {
                Toast.makeText(context, R.string.config_restore_failed, Toast.LENGTH_SHORT).show()
                return@launch
            }
            outcome
                .onSuccess {
                    restartService(context)
                    LogManager.logInfo("CONFIG", "已恢复备份: ${backup.displayName}")
                    Toast.makeText(context, R.string.config_restore_success, Toast.LENGTH_SHORT).show()
                }
                .onFailure { e ->
                    LogManager.logError("CONFIG", "备份恢复失败: ${e.message}")
                    Toast.makeText(context, R.string.config_restore_failed, Toast.LENGTH_SHORT).show()
                }
        }
    }
}
