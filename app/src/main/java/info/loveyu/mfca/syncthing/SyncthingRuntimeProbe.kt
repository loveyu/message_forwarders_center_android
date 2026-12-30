package info.loveyu.mfca.syncthing

import android.app.ActivityManager
import android.content.Context
import info.loveyu.mfca.plugin.PluginManager
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.NetworkChecker
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException
import org.json.JSONObject

/**
 * Syncthing 独立进程运行态探针：封装状态快照读取/标记停止、`/proc/<pid>/cmdline` 存活检查与 `flock` 文件锁探测。
 */
internal object SyncthingRuntimeProbe {
    /** 只读轻量插件状态摘要（无磁盘写入、无 XML 解析、无 HTTP 探活，专供高频 `/api/debug/plugins` 轮询）。 */
    data class LightweightPluginSummary(
        val installed: Boolean,
        val loaded: Boolean,
        val running: Boolean,
        val guiPort: Int,
        val controlMode: SyncthingControlMode,
        val version: String?,
        val deviceId: String?,
        val soSizeBytes: Long,
        val error: String?,
    )

    fun readStateJson(context: Context): JSONObject? {
        val file = File(File(context.applicationContext.cacheDir, "syncthing"), "state.json")
        if (!file.exists() || !file.isFile) return null
        return runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    /** 将状态快照原子标记为 `running=false`（供停机确认或 REST shutdown 兜底收尾时同步状态）。 */
    fun markStateStopped(context: Context) {
        val stateFile = SyncthingPaths.stateFile(context)
        val existing = readStateJson(context) ?: JSONObject()
        existing.put("running", false)
        existing.put("updatedAtMs", System.currentTimeMillis())
        val tmp = File(stateFile.parentFile, ".${stateFile.name}.${System.nanoTime()}.tmp")
        runCatching {
            tmp.writeText(existing.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(stateFile)) {
                tmp.copyTo(stateFile, overwrite = true)
                tmp.delete()
            }
        }.onFailure { runCatching { tmp.delete() } }
    }

    fun isProcessAlive(pid: Int, packageName: String): Boolean {
        if (pid <= 0) return false
        val cmdline = File("/proc/$pid/cmdline")
        if (!cmdline.exists()) return false
        return runCatching {
            val text = cmdline.readText(Charsets.UTF_8).replace('\u0000', ' ').trim()
            text.startsWith("$packageName:syncthing")
        }.getOrDefault(false)
    }

    fun isFileLockHeld(lockFile: File): Boolean {
        if (!lockFile.exists() || !lockFile.isFile) return false
        return try {
            RandomAccessFile(lockFile, "rw").use { raf ->
                val fl = raf.channel.tryLock()
                if (fl == null) {
                    true
                } else {
                    fl.release()
                    false
                }
            }
        } catch (_: OverlappingFileLockException) {
            true
        } catch (e: Exception) {
            // 无法安全获取或检测锁文件时 Fail-Closed，避免在持锁/建库窗口放行破坏性 SQLite 操作
            LogManager.logWarn("SYNCTHING_PROBE", "检测文件锁异常，按已占用处理: ${e.message}")
            true
        }
    }

    /** 综合状态快照 PID 与本应用运行进程表判断 `:syncthing` 独立进程是否仍存活。 */
    fun isSyncthingProcessRunning(context: Context, snapshotPid: Int = 0): Boolean {
        val appCtx = context.applicationContext
        if (snapshotPid > 0 && isProcessAlive(snapshotPid, appCtx.packageName)) {
            return true
        }
        val expectedProcess = "${appCtx.packageName}:syncthing"
        val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        return runCatching {
            am.runningAppProcesses?.any { it.processName == expectedProcess } == true
        }.getOrDefault(false)
    }

    /** 返回当前 `:syncthing` 实际监听端口（进程存活且快照端口有效时优先取快照，否则回退配置端口）。 */
    fun resolveRunningGuiPort(context: Context, fallbackGuiPort: Int): Int {
        val appCtx = context.applicationContext
        val snap = readStateJson(appCtx) ?: return fallbackGuiPort
        val pid = snap.optInt("pid", 0)
        if (pid > 0 && isProcessAlive(pid, appCtx.packageName)) {
            val snapPort = snap.optInt("guiPort", 0)
            if (snapPort in 1024..65535) return snapPort
        }
        return fallbackGuiPort
    }

    /**
     * 判断 Syncthing 核心当前是否真正处于运行中：
     * 以本地 GUI 端口响应或 `syncthing.lock` 文件锁真实占用为权威依据，避免后台 REST shutdown 后陈旧 `state.json` 造成误判。
     */
    fun isCoreRunning(context: Context, fallbackGuiPort: Int): Boolean {
        val snap = readStateJson(context)
        val guiPort = snap?.optInt("guiPort", fallbackGuiPort)?.takeIf { it in 1024..65535 } ?: fallbackGuiPort
        val apiKey = SyncthingConfigHelper.getOrCreateApiKey(context)
        if (SyncthingRestClient.isAlive(guiPort, apiKey)) {
            return true
        }
        return isFileLockHeld(SyncthingPaths.lockFile(context))
    }

    /**
     * 导出/导入/索引重置前的硬性停机确认：
     * 通过“`:syncthing` 进程存活 + 本地 GUI 端口探活 + syncthing.lock 文件锁（Fail-Closed）”多重核验，
     * 任一条件表明仍在运行即抛出异常，绝不在运行中读写 SQLite 数据库。
     */
    fun assertStoppedForDataOp(context: Context, fallbackGuiPort: Int) {
        val appCtx = context.applicationContext
        val snapshot = readStateJson(appCtx)
        val pid = snapshot?.optInt("pid", 0) ?: 0
        val guiPort = snapshot?.optInt("guiPort", fallbackGuiPort)?.takeIf { it in 1024..65535 } ?: fallbackGuiPort
        val apiKey = SyncthingConfigHelper.getOrCreateApiKey(appCtx)

        if (isSyncthingProcessRunning(appCtx, pid)) {
            throw IllegalStateException("检测到 Syncthing 独立进程仍在运行（pid=$pid），请先停止服务并等待进程退出后再执行数据操作")
        }

        if (SyncthingRestClient.isAlive(guiPort, apiKey)) {
            throw IllegalStateException("检测到 Syncthing 仍在监听 127.0.0.1:$guiPort，请先停止服务后再执行数据操作")
        }

        val lockFile = SyncthingPaths.lockFile(appCtx)
        if (isFileLockHeld(lockFile)) {
            throw IllegalStateException("Syncthing 数据目录文件锁仍被占用（pid=$pid），请确认服务已完全停止")
        }
    }

    /**
     * 轻量只读运行态探测（供 1s/2s 日志轮询使用）：
     * 仅读取 `state.json` 并校验 `:syncthing` PID 存活，避免每轮解析 `config.xml`、写盘或发本地 HTTP ping。
     * 返回 `running to loaded`。
     */
    fun getLightweightRuntimeState(context: Context): Pair<Boolean, Boolean> {
        val appCtx = context.applicationContext
        val snapshot = readStateJson(appCtx) ?: return false to false
        val pid = snapshot.optInt("pid", 0)
        val pidAlive = pid > 0 && isProcessAlive(pid, appCtx.packageName)
        val loaded = snapshot.optBoolean("loaded", false) && pidAlive
        val running = snapshot.optBoolean("running", false) && pidAlive
        return running to loaded
    }

    /** 只读轻量插件摘要：仅查 `.so` 文件元信息、`state.json` 与 `/proc/<pid>/cmdline`，不写盘、不解析 XML、不发 HTTP 探活。 */
    fun collectLightweightSummary(
        context: Context,
        fallbackGuiPort: Int,
        controlMode: SyncthingControlMode,
    ): LightweightPluginSummary {
        val appCtx = context.applicationContext
        val soFile = PluginManager.getInstalledPath(appCtx, SyncthingPaths.PLUGIN_NAME)
        val installed = soFile.exists() && soFile.length() > 0L
        val snapshot = readStateJson(appCtx)
        val pid = snapshot?.optInt("pid", 0) ?: 0
        val pidAlive = pid > 0 && isProcessAlive(pid, appCtx.packageName)
        val loaded = (snapshot?.optBoolean("loaded", false) == true) && pidAlive
        val running = (snapshot?.optBoolean("running", false) == true) && pidAlive
        val guiPort =
            if (pidAlive) {
                snapshot?.optInt("guiPort", fallbackGuiPort)?.takeIf { it in 1024..65535 } ?: fallbackGuiPort
            } else {
                fallbackGuiPort
            }
        val error = snapshot?.optString("error")?.takeIf { it.isNotBlank() && it != "null" }
        return LightweightPluginSummary(
            installed = installed,
            loaded = loaded,
            running = running,
            guiPort = guiPort,
            controlMode = controlMode,
            version = snapshot?.optString("version")?.takeIf { it.isNotBlank() && it != "null" },
            deviceId = snapshot?.optString("deviceId")?.takeIf { it.isNotBlank() && it != "null" },
            soSizeBytes = if (installed) soFile.length() else 0L,
            error = error,
        )
    }

    /** 采集完整状态快照（可选通过本地 REST API 补全设备连接数和同步目录状态）。 */
    fun collectStatus(
        context: Context,
        fallbackGuiPort: Int,
        controlMode: SyncthingControlMode,
        proxyEnabled: Boolean,
        configuredProxy: String,
        targetEffectiveProxy: String,
        condition: NetworkChecker.EnableResult,
        includeRestSummary: Boolean,
    ): SyncthingStatus {
        val appCtx = context.applicationContext
        val soFile = PluginManager.getInstalledPath(appCtx, SyncthingPaths.PLUGIN_NAME)
        val installed = soFile.exists() && soFile.length() > 0L
        val snapshot = readStateJson(appCtx)
        val pid = snapshot?.optInt("pid", 0) ?: 0
        val pidAlive = pid > 0 && isProcessAlive(pid, appCtx.packageName)
        val guiPort = snapshot?.optInt("guiPort", fallbackGuiPort)?.takeIf { it in 1024..65535 } ?: fallbackGuiPort
        val apiKey = SyncthingConfigHelper.getOrCreateApiKey(appCtx)

        val restAlive = SyncthingRestClient.isAlive(guiPort, apiKey)
        val running = restAlive && (pidAlive || isFileLockHeld(SyncthingPaths.lockFile(appCtx)))
        val runningFromSnapshot = (snapshot?.optBoolean("running", false) == true) && pidAlive

        var deviceId = snapshot?.optString("deviceId")?.takeIf { it.isNotBlank() && it != "null" }
        var connected = 0
        var totalDevices = 0
        var folders = emptyList<SyncthingFolderSummary>()

        if (running && includeRestSummary) {
            if (deviceId.isNullOrBlank()) {
                deviceId = SyncthingRestClient.fetchDeviceId(guiPort, apiKey)
            }
            val counts = SyncthingRestClient.fetchConnectionCounts(guiPort, apiKey)
            connected = counts.first
            totalDevices = counts.second
            folders = SyncthingRestClient.fetchFolderSummaries(guiPort, apiKey)
        }

        val error =
            snapshot?.optString("error")?.takeIf { it.isNotBlank() && it != "null" }
                ?: if (runningFromSnapshot && !restAlive) "进程存活但本地 Web GUI 未就绪" else null

        val snapshotProxy =
            if (running && snapshot != null && snapshot.has("proxy") && !snapshot.isNull("proxy")) {
                SyncthingEnvHelper.redactProxy(snapshot.optString("proxy", ""))
            } else {
                targetEffectiveProxy
            }

        return SyncthingStatus(
            installed = installed,
            hasBackupSo = PluginManager.hasBackup(appCtx, SyncthingPaths.PLUGIN_NAME),
            loaded = (snapshot?.optBoolean("loaded", false) == true) && pidAlive,
            running = running,
            pid = if (pidAlive) pid else 0,
            version = snapshot?.optString("version")?.takeIf { it.isNotBlank() && it != "null" },
            deviceId = deviceId,
            guiPort = guiPort,
            guiUrl = "http://127.0.0.1:$guiPort",
            soPath = soFile.absolutePath,
            soSizeBytes = if (installed) soFile.length() else 0L,
            homeDir = SyncthingPaths.homeDir(appCtx).absolutePath,
            logFile = SyncthingPaths.logFile(appCtx).absolutePath,
            controlMode = controlMode,
            proxyEnabled = proxyEnabled,
            configuredProxy = configuredProxy,
            effectiveProxy = snapshotProxy,
            conditionMatched = condition.enabled,
            conditionReason = condition.reason,
            connectedDevices = connected,
            totalDevices = totalDevices,
            folders = folders,
            error = error,
            updatedAtMs = snapshot?.optLong("updatedAtMs", 0L) ?: 0L,
        )
    }
}
