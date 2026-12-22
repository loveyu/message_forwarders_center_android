package info.loveyu.mfca.shell

import android.content.Context
import android.content.Intent
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import info.loveyu.mfca.plugin.PluginManager
import info.loveyu.mfca.util.LogManager
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** CLI 插件导出的单条命令描述。 */
internal data class CliCommandSpec(
    val name: String,
    val summary: String,
) {
    fun toJsonObject(): JSONObject {
        return JSONObject().apply {
            put("name", name)
            put("summary", summary)
        }
    }
}

/** CLI 工具集插件运行状态快照。 */
internal data class CliPluginStatus(
    val installed: Boolean,
    val loaded: Boolean,
    val running: Boolean,
    val version: String?,
    val soPath: String,
    val soSizeBytes: Long,
    val socketPath: String,
    val fgCmdAvailable: Boolean,
    val commands: List<CliCommandSpec>,
    val error: String?,
) {
    fun toJsonObject(): JSONObject {
        return JSONObject().apply {
            put("installed", installed)
            put("loaded", loaded)
            put("running", running)
            if (!version.isNullOrBlank()) put("version", version) else put("version", JSONObject.NULL)
            put("soPath", soPath)
            put("soSizeBytes", soSizeBytes)
            put("socketPath", socketPath)
            put("fgCmdAvailable", fgCmdAvailable)
            put("commandCount", commands.size)
            put("commands", JSONArray(commands.map { it.toJsonObject() }))
            if (!error.isNullOrBlank()) put("error", error) else put("error", JSONObject.NULL)
        }
    }
}

/**
 * CLI 工具集插件管理器（主进程协调侧）。
 *
 * `libcli_plugin.so` 实际运行在独立进程 [CliPluginService] (`:cli`) 中，避免与主进程 `libm2m_plugin.so`
 * 共享进程引发双 Go Runtime 冲突；主进程通过 Unix Socket 探活与状态快照文件协调其生命周期。
 */
internal object CliPluginManager {
    private const val TAG = "CLI_PLUGIN"
    const val PLUGIN_NAME = "cli"
    private const val FGCMD_LIB_NAME = "libfgcmd.so"
    private const val START_WAIT_MS = 3_000L
    private val CMD_NAME_REGEX = Regex("^[a-zA-Z0-9._-]+$")

    private val lock = Any()

    fun binDir(context: Context): File = File(context.filesDir, "shell/bin").apply { mkdirs() }

    fun socketFile(context: Context): File {
        val dir = File(context.cacheDir, "shell").apply { mkdirs() }
        return File(dir, "cli.sock")
    }

    fun stateFile(context: Context): File {
        val dir = File(context.cacheDir, "shell").apply { mkdirs() }
        return File(dir, "cli_state.json")
    }

    fun fgCmdBinary(context: Context): File? {
        val nativeDir = context.applicationInfo.nativeLibraryDir ?: return null
        val f = File(nativeDir, FGCMD_LIB_NAME)
        return if (f.exists() && f.canExecute()) f else null
    }

    /** 若 `libcli_plugin.so` 已安装且 `:cli` 服务未就绪，则拉起 `:cli` 服务并等待就绪。 */
    fun ensureStarted(context: Context): CliPluginStatus {
        val appCtx = context.applicationContext
        synchronized(lock) {
            val soFile = PluginManager.getInstalledPath(appCtx, PLUGIN_NAME)
            if (!soFile.exists() || soFile.length() == 0L) {
                clearSymlinks(appCtx)
                return getStatus(appCtx)
            }
            if (isSocketAlive(socketFile(appCtx))) {
                val status = getStatus(appCtx)
                if (status.commands.isNotEmpty()) {
                    syncCommandSymlinks(appCtx, status.commands)
                }
                return status
            }

            try {
                val intent =
                    Intent(appCtx, CliPluginService::class.java).apply {
                        action = CliPluginService.ACTION_START
                    }
                appCtx.startService(intent)
                val deadline = System.currentTimeMillis() + START_WAIT_MS
                while (System.currentTimeMillis() < deadline) {
                    if (isSocketAlive(socketFile(appCtx))) {
                        break
                    }
                    Thread.sleep(60)
                }
            } catch (e: Exception) {
                LogManager.logWarn(TAG, "启动 :cli 插件服务失败: ${e.message}")
            }
            return getStatus(appCtx)
        }
    }

    /** 从远程 URL 或本地路径安装/热更新 `libcli_plugin.so`，并重启 `:cli` 进程加载新版本。 */
    fun installAndStart(
        context: Context,
        source: String,
        proxyAddress: String? = null,
    ): Result<CliPluginStatus> {
        val appCtx = context.applicationContext
        val trimmed = source.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("插件来源路径或 URL 不能为空"))
        }
        return runCatching {
            // 先停止旧的 :cli 独立进程，确保新 .so 立即热生效
            runCatching {
                appCtx.startService(
                    Intent(appCtx, CliPluginService::class.java).apply {
                        action = CliPluginService.ACTION_RESTART_KILL
                    },
                )
            }
            Thread.sleep(150)

            val installedFile =
                if (trimmed.startsWith("http://", ignoreCase = true) ||
                    trimmed.startsWith("https://", ignoreCase = true)
                ) {
                    PluginManager.installFromUrl(appCtx, PLUGIN_NAME, trimmed, proxyAddress)
                } else {
                    val localPath = trimmed.removePrefix("file://")
                    val f = File(localPath)
                    if (!f.exists() || !f.isFile) {
                        throw IllegalArgumentException("本地插件文件不存在: $localPath")
                    }
                    PluginManager.installFromFile(appCtx, PLUGIN_NAME, f, trimmed)
                }
            runCatching { installedFile.setWritable(false, false) }
            ensureStarted(appCtx)
        }
    }

    fun getStatus(context: Context): CliPluginStatus {
        val appCtx = context.applicationContext
        val soFile = PluginManager.getInstalledPath(appCtx, PLUGIN_NAME)
        val installed = soFile.exists() && soFile.length() > 0L
        val sock = socketFile(appCtx)
        val running = installed && isSocketAlive(sock)
        val persisted = readState(appCtx)
        val commands =
            if (running && persisted != null) {
                persisted.commands
            } else {
                emptyList()
            }

        return CliPluginStatus(
            installed = installed,
            loaded = running || (persisted?.loaded == true && installed),
            running = running,
            version = persisted?.version,
            soPath = soFile.absolutePath,
            soSizeBytes = if (installed) soFile.length() else 0L,
            socketPath = sock.absolutePath,
            fgCmdAvailable = fgCmdBinary(appCtx) != null,
            commands = commands,
            error = if (running) null else persisted?.error,
        )
    }

    fun stop(context: Context) {
        val appCtx = context.applicationContext
        runCatching {
            appCtx.startService(
                Intent(appCtx, CliPluginService::class.java).apply {
                    action = CliPluginService.ACTION_STOP
                },
            )
        }
    }

    internal fun parseCommandsJson(rawJson: String): List<CliCommandSpec> {
        return try {
            val arr = JSONArray(rawJson)
            val result = mutableListOf<CliCommandSpec>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name", "").trim()
                if (name.isEmpty() || !CMD_NAME_REGEX.matches(name)) continue
                result.add(CliCommandSpec(name = name, summary = obj.optString("summary", "")))
            }
            result
        } catch (_: Exception) {
            emptyList()
        }
    }

    internal fun syncCommandSymlinks(context: Context, commands: List<CliCommandSpec>) {
        val fgCmd = fgCmdBinary(context) ?: return
        val dir = binDir(context)
        val desired = commands.map { it.name }.toSet()

        // 清理已不存在的旧命令符号链接（保留内置 zsh 入口）
        dir.listFiles()?.forEach { f ->
            if (f.name != "zsh" && f.name !in desired) {
                runCatching { f.delete() }
            }
        }
        for (cmd in commands) {
            val link = File(dir, cmd.name)
            val existingTarget = runCatching { Os.readlink(link.absolutePath) }.getOrNull()
            if (existingTarget == fgCmd.absolutePath) continue
            runCatching { link.delete() }
            runCatching { Os.symlink(fgCmd.absolutePath, link.absolutePath) }
                .onFailure { err ->
                    LogManager.logWarn(TAG, "创建命令链接 [${cmd.name}] 失败: ${err.message}")
                }
        }
    }

    internal fun clearSymlinks(context: Context) {
        val dir = File(context.filesDir, "shell/bin")
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { runCatching { it.delete() } }
    }

    private fun isSocketAlive(sock: File): Boolean {
        if (!sock.exists()) return false
        return try {
            LocalSocket().use { client ->
                client.connect(LocalSocketAddress(sock.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private data class PersistedState(
        val loaded: Boolean,
        val version: String?,
        val commands: List<CliCommandSpec>,
        val error: String?,
    )

    private fun readState(context: Context): PersistedState? {
        val file = stateFile(context)
        if (!file.exists()) return null
        return try {
            val obj = JSONObject(file.readText())
            val cmdsArr = obj.optJSONArray("commands")?.toString() ?: "[]"
            PersistedState(
                loaded = obj.optBoolean("loaded", false),
                version = obj.optString("version", "").takeIf { it.isNotBlank() && it != "null" },
                commands = parseCommandsJson(cmdsArr),
                error = obj.optString("error", "").takeIf { it.isNotBlank() && it != "null" },
            )
        } catch (_: Exception) {
            null
        }
    }
}
