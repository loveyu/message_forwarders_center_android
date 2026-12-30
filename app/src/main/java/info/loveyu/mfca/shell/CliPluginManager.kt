package info.loveyu.mfca.shell

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.IBinder
import android.os.Process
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
    private const val START_WAIT_MS = 4_000L
    private const val STOP_WAIT_MS = 2_500L
    private val CMD_NAME_REGEX = Regex("^[a-zA-Z0-9._-]+$")

    private val lock = Any()
    private val lifecycleEpoch = java.util.concurrent.atomic.AtomicLong(0L)
    private val bindGuard = Any()
    private var serviceBound = false
    private var boundContext: Context? = null
    private val serviceConnection =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit

            override fun onServiceDisconnected(name: ComponentName?) {
                unbindIfBound()
            }

            override fun onBindingDied(name: ComponentName?) {
                unbindIfBound()
            }

            override fun onNullBinding(name: ComponentName?) {
                unbindIfBound()
            }
        }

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

            lifecycleEpoch.incrementAndGet()
            try {
                // 若旧进程已死但主线程尚未收到 onServiceDisconnected，先解绑清理残留 serviceBound
                unbind(appCtx)
                val intent =
                    Intent(appCtx, CliPluginService::class.java).apply {
                        action = CliPluginService.ACTION_START
                    }
                bind(appCtx, intent)
                runCatching { appCtx.startService(intent) }
                val startWallMs = System.currentTimeMillis()
                var ready = false
                val deadline = startWallMs + START_WAIT_MS
                while (System.currentTimeMillis() < deadline) {
                    val snap = readState(appCtx)
                    if (isSocketAlive(socketFile(appCtx)) && snap?.running == true) {
                        ready = true
                        break
                    }
                    // :cli 本次启动已明确落盘失败错误时立即短路退出，避免损坏 .so 拖慢每次 Shell 执行 4 秒
                    if (snap != null && !snap.running && !snap.error.isNullOrBlank() && snap.updatedAtMs >= startWallMs) {
                        break
                    }
                    Thread.sleep(60)
                }
                if (!ready) {
                    // 同时清理已发出的 startService，避免冷启动慢时遗留脱离绑定生命周期的孤儿 :cli 进程
                    stopAndWaitProcessExitLocked(appCtx)
                }
            } catch (e: Exception) {
                stopAndWaitProcessExitLocked(appCtx)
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
            synchronized(lock) {
                // 先完成下载/ELF 校验并原子替换磁盘文件，失败不破坏当前仍在运行的旧 :cli 进程
                val installedFile =
                    if (trimmed.startsWith("http://", ignoreCase = true) ||
                        trimmed.startsWith("https://", ignoreCase = true)
                    ) {
                        PluginManager.installFromUrl(
                            appCtx,
                            PLUGIN_NAME,
                            trimmed,
                            proxyAddress = proxyAddress,
                            forceRedownload = true,
                        )
                    } else {
                        val localPath = trimmed.removePrefix("file://")
                        val f = File(localPath)
                        if (!f.exists() || !f.isFile) {
                            throw IllegalArgumentException("本地插件文件不存在: $localPath")
                        }
                        PluginManager.installFromFile(appCtx, PLUGIN_NAME, f, trimmed)
                    }
                runCatching { installedFile.setWritable(false, false) }

                // 再确保旧 :cli 独立进程彻底退出并清理旧 socket，随后拉起新进程加载新 .so
                stopAndWaitProcessExitLocked(appCtx)
                ensureStarted(appCtx)
            }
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
        synchronized(lock) {
            stopAndWaitProcessExitLocked(appCtx)
        }
    }

    /** 宿主停服时异步联动停止 `:cli` 并解绑，带代次防误杀并发新启动的 `:cli`。 */
    fun stopOnHostServiceShutdown(context: Context) {
        val appCtx = context.applicationContext
        val stopEpoch = lifecycleEpoch.incrementAndGet()
        Thread({
            synchronized(lock) {
                if (lifecycleEpoch.get() != stopEpoch) return@synchronized
                stopAndWaitProcessExitLocked(appCtx)
            }
        }, "cli-host-stop").apply {
            isDaemon = true
            start()
        }
    }

    internal fun parseCommandsJson(rawJson: String): List<CliCommandSpec> {
        return try {
            val arr = JSONArray(rawJson)
            val result = mutableListOf<CliCommandSpec>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name", "").trim()
                if (name.isEmpty() || name == "." || name == ".." || name == "zsh" || !CMD_NAME_REGEX.matches(name)) continue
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
            if (cmd.name == "." || cmd.name == ".." || cmd.name == "zsh") continue
            val link = File(dir, cmd.name)
            val existingTarget = runCatching { Os.readlink(link.absolutePath) }.getOrNull()
            if (existingTarget == fgCmd.absolutePath) continue
            // 使用临时软链 + Os.rename 原子替换，消除双进程并发 syncCommandSymlinks 的 ENOENT/EEXIST 竞态
            val tmpLink = File(dir, ".${cmd.name}.${System.nanoTime()}.tmp")
            runCatching {
                Os.symlink(fgCmd.absolutePath, tmpLink.absolutePath)
                Os.rename(tmpLink.absolutePath, link.absolutePath)
            }.onFailure { err ->
                runCatching { tmpLink.delete() }
                LogManager.logWarn(TAG, "创建命令链接 [${cmd.name}] 失败: ${err.message}")
            }
        }
    }

    internal fun clearSymlinks(context: Context) {
        val dir = File(context.filesDir, "shell/bin")
        if (!dir.isDirectory) return
        // 保留内置 zsh 符号链接入口，避免未安装 CLI 插件时误删终端 Shell
        dir.listFiles()?.forEach { f ->
            if (f.name != "zsh") {
                runCatching { f.delete() }
            }
        }
    }

    private fun stopAndWaitProcessExitLocked(appCtx: Context) {
        val persisted = readState(appCtx)
        val oldPid = persisted?.pid ?: 0
        val sock = socketFile(appCtx)
        val pidAlive = oldPid > 0 && isCliProcessAlive(oldPid, appCtx.packageName)
        val sockAlive = isSocketAlive(sock)

        unbind(appCtx)
        if (pidAlive || sockAlive) {
            runCatching {
                appCtx.startService(
                    Intent(appCtx, CliPluginService::class.java).apply {
                        action = CliPluginService.ACTION_STOP
                    },
                )
            }
        }
        runCatching { appCtx.stopService(Intent(appCtx, CliPluginService::class.java)) }

        if (pidAlive) {
            val deadline = System.currentTimeMillis() + STOP_WAIT_MS
            while (System.currentTimeMillis() < deadline) {
                if (!isCliProcessAlive(oldPid, appCtx.packageName)) break
                Thread.sleep(60)
            }
            if (isCliProcessAlive(oldPid, appCtx.packageName)) {
                runCatching { Process.killProcess(oldPid) }
                val killDeadline = System.currentTimeMillis() + 800L
                while (System.currentTimeMillis() < killDeadline) {
                    if (!isCliProcessAlive(oldPid, appCtx.packageName)) break
                    Thread.sleep(40)
                }
            }
        } else if (sockAlive) {
            // cacheDir 中 cli_state.json 被清理导致 oldPid 未知时，按 socket 消失轮询等待旧进程退出
            val deadline = System.currentTimeMillis() + STOP_WAIT_MS
            while (System.currentTimeMillis() < deadline) {
                if (!isSocketAlive(sock)) break
                Thread.sleep(60)
            }
        }
        if (sock.exists() && !isSocketAlive(sock)) {
            runCatching { sock.delete() }
        }
    }

    private fun isCliProcessAlive(pid: Int, packageName: String): Boolean {
        if (pid <= 0) return false
        val cmdline = File("/proc/$pid/cmdline")
        if (!cmdline.exists()) return false
        return runCatching {
            cmdline.readText(Charsets.UTF_8).replace('\u0000', ' ').trim().startsWith("$packageName:cli")
        }.getOrDefault(false)
    }

    private fun bind(context: Context, intent: Intent) {
        val appCtx = context.applicationContext
        synchronized(bindGuard) {
            if (serviceBound) return
            runCatching {
                val ok = appCtx.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
                if (ok) {
                    serviceBound = true
                    boundContext = appCtx
                } else {
                    runCatching { appCtx.unbindService(serviceConnection) }
                }
            }.onFailure { e ->
                LogManager.logWarn(TAG, "bindService(:cli) 失败: ${e.message}")
            }
        }
    }

    private fun unbind(context: Context) {
        synchronized(bindGuard) {
            if (!serviceBound) return
            serviceBound = false
            val targetCtx = boundContext ?: context.applicationContext
            boundContext = null
            runCatching { targetCtx.unbindService(serviceConnection) }
        }
    }

    private fun unbindIfBound() {
        synchronized(bindGuard) {
            val ctx = boundContext
            if (!serviceBound && ctx == null) return
            serviceBound = false
            boundContext = null
            if (ctx != null) {
                runCatching { ctx.unbindService(serviceConnection) }
            }
        }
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
        val pid: Int,
        val loaded: Boolean,
        val running: Boolean,
        val version: String?,
        val commands: List<CliCommandSpec>,
        val error: String?,
        val updatedAtMs: Long = 0L,
    )

    private fun readState(context: Context): PersistedState? {
        val file = stateFile(context)
        if (!file.exists()) return null
        return try {
            val obj = JSONObject(file.readText())
            val cmdsArr = obj.optJSONArray("commands")?.toString() ?: "[]"
            PersistedState(
                pid = obj.optInt("pid", 0),
                loaded = obj.optBoolean("loaded", false),
                running = obj.optBoolean("running", false),
                version = obj.optString("version", "").takeIf { it.isNotBlank() && it != "null" },
                commands = parseCommandsJson(cmdsArr),
                error = obj.optString("error", "").takeIf { it.isNotBlank() && it != "null" },
                updatedAtMs = obj.optLong("updatedAtMs", 0L),
            )
        } catch (_: Exception) {
            null
        }
    }
}
