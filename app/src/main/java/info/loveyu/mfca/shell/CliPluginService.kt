package info.loveyu.mfca.shell

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process
import info.loveyu.mfca.plugin.CliPluginCore
import info.loveyu.mfca.plugin.PluginManager
import info.loveyu.mfca.util.LogManager
import java.io.File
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
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopPlugin()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESTART_KILL -> {
                stopPlugin()
                stopSelf()
                Process.killProcess(Process.myPid())
                return START_NOT_STICKY
            }
            else -> {
                startPlugin()
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        stopPlugin()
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
                LogManager.logInfo(
                    TAG,
                    "独立进程 :cli 已启动插件: pid=${Process.myPid()}, version=${core.version()}, commands=${cmds.size}",
                )
            } catch (t: Throwable) {
                val err = t.message ?: t::class.java.simpleName
                writeState(running = false, version = core.version(), commands = emptyList(), error = err)
                LogManager.logError(TAG, ":cli 启动插件失败: $err")
            }
        }
    }

    private fun stopPlugin() {
        synchronized(lock) {
            core.stop()
            runCatching { CliPluginManager.socketFile(applicationContext).delete() }
            writeState(running = false, version = core.version(), commands = emptyList(), error = null)
        }
    }

    private fun writeState(
        running: Boolean,
        version: String?,
        commands: List<CliCommandSpec>,
        error: String?,
    ) {
        val stateFile = CliPluginManager.stateFile(applicationContext)
        val tmp = File(stateFile.parentFile, ".${stateFile.name}.tmp")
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
        }
    }
}
