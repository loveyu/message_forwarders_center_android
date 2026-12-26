package info.loveyu.mfca.shell

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Process
import android.util.Log
import info.loveyu.mfca.plugin.CliPluginCore
import info.loveyu.mfca.plugin.PluginManager
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/**
 * 独立进程 `:cli` 承载 `libcli_plugin.so`（Go c-shared 运行时）。
 *
 * 与主进程中的 `libm2m_plugin.so`（mihomo Go 运行时）彻底进程隔离，
 * 避免同一进程内加载两个 Go runtime 引发信号处理器冲突（SIGSEGV），
 * 同时支持插件故障隔离与进程级热更新。
 */
internal class CliPluginService : Service() {
    companion object {
        private const val TAG = "CLI_SERVICE"
        const val ACTION_START = "info.loveyu.mfca.shell.CLI_START"
        const val ACTION_STOP = "info.loveyu.mfca.shell.CLI_STOP"
        const val ACTION_RESTART_KILL = "info.loveyu.mfca.shell.CLI_RESTART_KILL"

        private val lock = Any()
        private val core = CliPluginCore()
        private val startSeq = AtomicLong(0L)
        private val worker =
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "cli-service-worker").apply { isDaemon = true }
            }
    }

    private val localBinder = Binder()

    override fun onBind(intent: Intent?): IBinder {
        // 绑定即可触发启动，绕过 Android 8+ 后台 startService 限制并继承宿主前台保活优先级
        if (intent?.action == ACTION_START) {
            startSeq.incrementAndGet()
            worker.execute { startPlugin() }
        }
        return localBinder
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                startSeq.incrementAndGet()
                worker.execute { startPlugin() }
            }
            ACTION_STOP, ACTION_RESTART_KILL -> {
                val expectedSeq = startSeq.get()
                worker.execute { stopPluginAndExitProcess(expectedSeq) }
            }
            else -> stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val expectedSeq = startSeq.get()
        worker.execute { stopPluginAndExitProcess(expectedSeq) }
        super.onDestroy()
    }

    private fun startPlugin() {
        synchronized(lock) {
            val soFile = PluginManager.getInstalledPath(applicationContext, CliPluginManager.PLUGIN_NAME)
            val sock = CliPluginManager.socketFile(applicationContext)
            if (!soFile.exists() || soFile.length() == 0L) {
                CliPluginManager.clearSymlinks(applicationContext)
                writeState(running = false, version = null, commands = emptyList(), error = null)
                return
            }
            if (core.isRunning() && sock.exists()) {
                val cmds = CliPluginManager.parseCommandsJson(core.listCommandsJson())
                CliPluginManager.syncCommandSymlinks(applicationContext, cmds)
                writeState(running = true, version = core.version(), commands = cmds, error = null)
                return
            }

            // 加载 .so 前先落盘本进程 PID，确保主进程热更新或停服能准确识别并等待进程退出
            writeState(running = false, version = core.version(), commands = emptyList(), error = null)

            try {
                if (!core.isLoaded()) {
                    core.load(soFile.absolutePath)
                }
                if (sock.exists()) sock.delete()
                val rc = core.start(listOf(sock.absolutePath))
                if (rc != 0) {
                    throw IllegalStateException("CLI 插件服务启动失败 (code=$rc)")
                }
                val cmds = CliPluginManager.parseCommandsJson(core.listCommandsJson())
                CliPluginManager.syncCommandSymlinks(applicationContext, cmds)
                writeState(running = true, version = core.version(), commands = cmds, error = null)
                Log.i(
                    TAG,
                    "独立进程 :cli 已启动插件: pid=${Process.myPid()}, version=${core.version()}, commands=${cmds.size}",
                )
            } catch (t: Throwable) {
                val err = t.message ?: t::class.java.simpleName
                writeState(running = false, version = core.version(), commands = emptyList(), error = err)
                Log.e(TAG, ":cli 启动插件失败: $err")
            }
        }
    }

    /** 优雅停机并退出 `:cli` 进程释放 Go 运行时内存；若期间收到新启动代次则放弃退出防误杀。 */
    private fun stopPluginAndExitProcess(expectedSeq: Long) {
        synchronized(lock) {
            if (startSeq.get() != expectedSeq) {
                Log.i(TAG, ":cli 忽略过期停机任务 (expectedSeq=$expectedSeq, currentSeq=${startSeq.get()})")
                return
            }
            stopPluginLocked()
            if (startSeq.get() != expectedSeq) {
                Log.i(
                    TAG,
                    ":cli 停机后检测到新启动请求，取消退出进程 (expectedSeq=$expectedSeq, currentSeq=${startSeq.get()})",
                )
                return
            }
            stopSelf()
            Log.i(TAG, ":cli 退出独立进程释放内存 (pid=${Process.myPid()})")
            Process.killProcess(Process.myPid())
        }
    }

    private fun stopPluginLocked() {
        runCatching { core.stop() }
        runCatching { CliPluginManager.socketFile(applicationContext).delete() }
        writeState(running = false, version = core.version(), commands = emptyList(), error = null)
    }

    private fun writeState(
        running: Boolean,
        version: String?,
        commands: List<CliCommandSpec>,
        error: String?,
    ) {
        val stateFile = CliPluginManager.stateFile(applicationContext)
        val tmp = File(stateFile.parentFile, ".${stateFile.name}.${System.nanoTime()}.tmp")
        val json =
            JSONObject().apply {
                put("pid", Process.myPid())
                put("running", running)
                put("loaded", core.isLoaded())
                if (!version.isNullOrBlank()) put("version", version) else put("version", JSONObject.NULL)
                put("commands", JSONArray(commands.map { it.toJsonObject() }))
                if (!error.isNullOrBlank()) put("error", error) else put("error", JSONObject.NULL)
                put("updatedAtMs", System.currentTimeMillis())
            }
        runCatching {
            tmp.writeText(json.toString())
            if (!tmp.renameTo(stateFile)) {
                tmp.copyTo(stateFile, overwrite = true)
                tmp.delete()
            }
        }.onFailure { runCatching { tmp.delete() } }
    }
}
