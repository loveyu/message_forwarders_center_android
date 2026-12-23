package info.loveyu.mfca.m2m.core

import android.content.Context
import info.loveyu.mfca.m2m.models.M2mCoreState
import info.loveyu.mfca.plugin.PluginManager
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.StoragePathResolver
import java.io.File
import java.util.zip.GZIPInputStream

object M2mCoreManager {
    private const val PLUGIN_NAME = "m2m"

    fun inspectCore(context: Context): M2mCoreState {
        val plugin = PluginManager.getInstalledPath(context, PLUGIN_NAME)
        return M2mCoreState(
            isReady = plugin.exists() && plugin.length() > 0,
            path = plugin.absolutePath.takeIf { plugin.exists() && plugin.length() > 0 },
            pluginVersion = null,
            hasBackup = PluginManager.hasBackup(context, PLUGIN_NAME),
        )
    }

    fun hasBackupCore(context: Context): Boolean = PluginManager.hasBackup(context, PLUGIN_NAME)

    fun rollbackCore(context: Context): Result<File> =
        PluginManager.rollbackFromBackup(context, PLUGIN_NAME)

    fun ensureCore(context: Context, pluginUrl: String? = null, proxyAddress: String? = null): Result<File> = runCatching {
        val plugin = resolveCore(context, pluginUrl, proxyAddress)
        require(plugin.exists() && plugin.length() > 0) { "m2m plugin file is empty or missing: ${plugin.absolutePath}" }
        LogManager.logInfo("VPN", "Using m2m plugin: ${plugin.absolutePath}")
        plugin
    }

    fun deleteCore(context: Context) {
        PluginManager.uninstall(context, PLUGIN_NAME)
        LogManager.logInfo("VPN", "Deleted m2m core plugin cache")
    }

    fun cancelDownload() {
        PluginManager.cancelInstall(PLUGIN_NAME)
    }

    fun downloadCore(context: Context, pluginUrl: String, proxyAddress: String? = null): Result<File> = runCatching {
        // 禁止先删旧核心再下载：由 PluginManager 校验 ELF 并自动备份旧 .so 为 .bak 后再原子替换，
        // 确保下载失败或新核心异常时旧版本始终可恢复。
        val redactedUrl = info.loveyu.mfca.util.SensitiveRedactor.redactUrl(pluginUrl)
        val plugin =
            if (isLocalUrl(pluginUrl)) {
                LogManager.logInfo("VPN", "Installing m2m core from local path: $redactedUrl")
                installFromLocalPath(context, pluginUrl)
            } else {
                LogManager.logInfo("VPN", "Re-downloading m2m core from $redactedUrl")
                PluginManager.installFromUrl(context, PLUGIN_NAME, pluginUrl, proxyAddress, forceRedownload = true)
            }
        require(plugin.exists() && plugin.length() > 0) { "Downloaded plugin file is empty or missing" }
        LogManager.logInfo("VPN", "Installed m2m plugin: ${plugin.absolutePath}")
        plugin
    }

    private fun resolveCore(context: Context, pluginUrl: String?, proxyAddress: String? = null): File {
        if (!pluginUrl.isNullOrBlank()) {
            if (isLocalUrl(pluginUrl)) {
                val source = StoragePathResolver.resolveFile(context, pluginUrl, allowRawPath = true)
                val installed = PluginManager.getInstalledPath(context, PLUGIN_NAME)
                val isCompressed =
                    source.name.lowercase().endsWith(".gz") ||
                        source.name.lowercase().endsWith(".gzip")
                val sameSize = isCompressed || source.length() == installed.length()
                if (
                    PluginManager.isInstalledFrom(context, PLUGIN_NAME, pluginUrl) &&
                    source.exists() &&
                    sameSize &&
                    source.lastModified() <= installed.lastModified()
                ) {
                    return installed
                }
                return installFromLocalPath(context, pluginUrl)
            }
            if (PluginManager.isInstalledFrom(context, PLUGIN_NAME, pluginUrl)) {
                return PluginManager.getInstalledPath(context, PLUGIN_NAME)
            }
            // URL changed or not yet installed from this URL — re-download
            return PluginManager.installFromUrl(context, PLUGIN_NAME, pluginUrl, proxyAddress)
        }
        // No URL configured — use whatever is installed
        if (PluginManager.isInstalled(context, PLUGIN_NAME)) {
            return PluginManager.getInstalledPath(context, PLUGIN_NAME)
        }
        error(
            "libm2m_plugin.so is not installed. " +
                "Install it via PluginManager or set plugin.m2mCore in the config.",
        )
    }

    private fun isLocalUrl(url: String): Boolean {
        val trimmed = url.trim()
        return trimmed.startsWith("data://") ||
            trimmed.startsWith("sdcard://") ||
            trimmed.startsWith("cache://") ||
            trimmed.startsWith("file://")
    }

    private fun installFromLocalPath(context: Context, pluginUrl: String): File {
        val source = StoragePathResolver.resolveFile(context, pluginUrl, allowRawPath = true)
        require(source.exists() && source.isFile && source.length() > 0L) {
            "本地 m2m 插件文件不存在或为空: $pluginUrl"
        }
        val lowerName = source.name.lowercase()
        return if (lowerName.endsWith(".gz") || lowerName.endsWith(".gzip")) {
            val tempSo = File(context.cacheDir, "m2m_extract_${System.nanoTime()}.so")
            try {
                GZIPInputStream(source.inputStream().buffered()).use { gis ->
                    tempSo.outputStream().buffered().use { out -> gis.copyTo(out) }
                }
                PluginManager.installFromFile(context, PLUGIN_NAME, tempSo, sourceUrl = pluginUrl)
            } finally {
                runCatching { tempSo.delete() }
            }
        } else {
            PluginManager.installFromFile(context, PLUGIN_NAME, source, sourceUrl = pluginUrl)
        }
    }
}
