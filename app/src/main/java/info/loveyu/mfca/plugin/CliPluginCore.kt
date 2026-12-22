package info.loveyu.mfca.plugin

import java.io.File

/**
 * CLI 工具集核心插件封装（对应 `<filesDir>/plugins/cli/<abi>/libcli_plugin.so`）。
 *
 * 通过 `System.load()` 进程内加载 Go c-shared 动态库，由库内部监听 Unix Domain Socket
 * 并接收 `libfgcmd.so` 经由 `SCM_RIGHTS` 透传的 stdin/stdout/stderr 文件描述符执行命令。
 */
internal class CliPluginCore : PluginCore {
    override val name: String = "cli"

    @Volatile private var loaded = false

    override fun load(soPath: String) {
        // Android 14+ SAFER_DYNAMIC_CODE_LOADING 要求动态加载的 .so 不可写
        runCatching { File(soPath).setWritable(false, false) }
        System.load(soPath)
        loaded = true
    }

    override fun isLoaded(): Boolean = loaded

    override fun version(): String? = if (loaded) runCatching { nativeGetVersion() }.getOrNull() else null

    /** 返回插件导出的命令清单 JSON 字符串（数组元素含 `name`、`summary`）。 */
    fun listCommandsJson(): String {
        if (!loaded) return "[]"
        return runCatching { nativeListCommands() }.getOrDefault("[]")
    }

    /** `args.first()` 为 Unix Socket 路径。 */
    override fun start(args: List<String>, logFile: String?): Int {
        check(loaded) { "CLI plugin not loaded; call load() first" }
        val sockPath = args.firstOrNull()?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Missing socket path for CLI plugin")
        return nativeStartServer(sockPath)
    }

    override fun stop() {
        if (loaded) {
            runCatching { nativeStopServer() }
        }
    }

    override fun isRunning(): Boolean = loaded && runCatching { nativeIsRunning() }.getOrDefault(false)

    private external fun nativeGetVersion(): String
    private external fun nativeListCommands(): String
    private external fun nativeStartServer(sockPath: String): Int
    private external fun nativeStopServer()
    private external fun nativeIsRunning(): Boolean
}
