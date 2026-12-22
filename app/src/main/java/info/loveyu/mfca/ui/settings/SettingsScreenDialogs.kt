package info.loveyu.mfca.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import info.loveyu.mfca.R
import info.loveyu.mfca.debug.DebugApiManager
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.cache.IconCacheManager
import info.loveyu.mfca.util.config.ConfigBackupManager
import info.loveyu.mfca.util.exportAppDataToZip
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun openExternalDataDir(context: Context) {
    val dataDir = context.getExternalFilesDir(null)
    if (dataDir == null) {
        Toast.makeText(context, "外部存储不可用", Toast.LENGTH_SHORT).show()
        return
    }
    try {
        val intent =
            Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
        context.startActivity(Intent.createChooser(intent, "浏览数据文件"))
        Toast.makeText(context, "数据目录: ${dataDir.absolutePath}", Toast.LENGTH_LONG).show()
    } catch (e: Exception) {
        LogManager.logError("UI", "打开数据目录失败: ${e.message}")
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("数据目录", dataDir.absolutePath))
        Toast.makeText(context, "已复制路径: ${dataDir.absolutePath}", Toast.LENGTH_LONG).show()
    }
}

internal fun runExportAppData(
    context: Context,
    scope: CoroutineScope,
    selectedUri: Uri,
    onExportingChange: (Boolean) -> Unit,
    onExportSuccess: (String) -> Unit,
) {
    scope.launch {
        onExportingChange(true)
        try {
            val result = withContext(Dispatchers.IO) { exportAppDataToZip(context, selectedUri) }
            if (result != null) {
                onExportSuccess(result)
                LogManager.logInfo("SETTINGS", "Export completed: $result")
            } else {
                Toast.makeText(context, R.string.export_failed, Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Toast.makeText(context, R.string.export_failed, Toast.LENGTH_SHORT).show()
            LogManager.logError("SETTINGS", "Export error: ${e.message}")
        } finally {
            onExportingChange(false)
        }
    }
}

internal fun toggleDebugApi(context: Context, scope: CoroutineScope, enabled: Boolean) {
    scope.launch {
        if (enabled) {
            val res = withContext(Dispatchers.IO) { DebugApiManager.enable(context) }
            res
                .onSuccess { started ->
                    Toast.makeText(
                        context,
                        "调试 API 已开启，端口 ${started.port}（1 小时后自动关闭）",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                .onFailure { err ->
                    Toast.makeText(context, "启动调试 API 失败: ${err.message}", Toast.LENGTH_LONG).show()
                }
        } else {
            withContext(Dispatchers.IO) { DebugApiManager.disable(reason = "settings_toggle") }
            Toast.makeText(context, "调试 API 已关闭", Toast.LENGTH_SHORT).show()
        }
    }
}

@Composable
internal fun SettingsScreenDialogs(
    context: Context,
    scope: CoroutineScope,
    showClearConfirmDialog: Boolean,
    onDismissClearConfirm: () -> Unit,
    onClearingChange: (Boolean) -> Unit,
    onBackupsCleared: () -> Unit,
    showClearIconCacheDialog: Boolean,
    onDismissClearIconCache: () -> Unit,
    onClearingIconCacheChange: (Boolean) -> Unit,
    onIconCacheCleared: () -> Unit,
    showClearLogsDialog: Boolean,
    onDismissClearLogs: () -> Unit,
    showExportSuccess: String?,
    onConsumeExportSuccess: () -> Unit,
) {
    if (showClearConfirmDialog) {
        ClearBackupDialog(
            onConfirm = {
                onDismissClearConfirm()
                onClearingChange(true)
                scope.launch {
                    val success = withContext(Dispatchers.IO) { ConfigBackupManager.clearAllBackups(context) }
                    if (success) {
                        onBackupsCleared()
                        Toast.makeText(context, R.string.clear_success, Toast.LENGTH_SHORT).show()
                        LogManager.logInfo("SETTINGS", "All backups cleared")
                    } else {
                        Toast.makeText(context, R.string.clear_failed, Toast.LENGTH_SHORT).show()
                    }
                    onClearingChange(false)
                }
            },
            onDismiss = onDismissClearConfirm,
        )
    }

    if (showClearIconCacheDialog) {
        ClearIconCacheDialog(
            onConfirm = {
                onDismissClearIconCache()
                onClearingIconCacheChange(true)
                scope.launch {
                    withContext(Dispatchers.IO) {
                        IconCacheManager.getInstance(context).clearAll()
                        ForwardService.clearIconCaches()
                    }
                    onIconCacheCleared()
                    Toast.makeText(context, "图标缓存已清理", Toast.LENGTH_SHORT).show()
                    LogManager.logInfo("SETTINGS", "Icon cache cleared")
                    onClearingIconCacheChange(false)
                }
            },
            onDismiss = onDismissClearIconCache,
        )
    }

    if (showClearLogsDialog) {
        ClearLogsDialog(
            onConfirm = {
                onDismissClearLogs()
                scope.launch {
                    withContext(Dispatchers.IO) { LogManager.clearAllLogs(context) }
                    Toast.makeText(context, "日志已清空", Toast.LENGTH_SHORT).show()
                    LogManager.logInfo("SETTINGS", "All logs cleared")
                }
            },
            onDismiss = onDismissClearLogs,
        )
    }

    showExportSuccess?.let { path ->
        LaunchedEffect(path) {
            Toast.makeText(context, context.getString(R.string.export_success, path), Toast.LENGTH_LONG).show()
            onConsumeExportSuccess()
        }
    }
}

@Composable
internal fun SettingsSectionTitle(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary,
    )
}
