package info.loveyu.mfca.plugin

import java.io.File

/**
 * Syncthing 核心插件封装（对应 `<filesDir>/plugins/syncthing/<abi>/libsyncthing_plugin.so`）。
 *
 * 必须运行在独立进程 `:syncthing` 中（见 `SyncthingPluginService`），
 * 避免与主进程中 `libm2m_plugin.so` 的 Go runtime 发生信号处理器冲突。
 */
internal class SyncthingPluginCore : PluginCore {
    override val name: String = "syncthing"

    @Volatile private var loaded = false

    override fun load(soPath: String) {
        // Android 14+ SAFER_DYNAMIC_CODE_LOADING 要求动态加载的 .so 不可写
        runCatching { File(soPath).setWritable(false, false) }
        System.load(soPath)
        loaded = true
    }

    override fun isLoaded(): Boolean = loaded

    override fun version(): String? = if (loaded) runCatching { nativeGetVersion() }.getOrNull()?.takeIf { it.isNotBlank() } else null

    /** 返回当前加载证书对应的 Syncthing Device ID（未启动时返回 null）。 */
    fun deviceId(): String? = if (loaded) runCatching { nativeGetDeviceId() }.getOrNull()?.takeIf { it.isNotBlank() } else null

    /** 返回最近一次启动或运行的错误信息（无错误返回 null）。 */
    fun lastError(): String? = if (loaded) runCatching { nativeGetLastError() }.getOrNull()?.takeIf { it.isNotBlank() } else null

    /** `args.first()` 为传入 Go 层的启动配置 JSON 字符串。 */
    override fun start(args: List<String>, logFile: String?): Int {
        check(loaded) { "Syncthing plugin not loaded; call load() first" }
        val configJson =
            args.firstOrNull()?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("Missing start config JSON for Syncthing plugin")
        return nativeStart(configJson)
    }

    /** 请求优雅停机并等待 SQLite 数据库关闭与文件锁释放。 */
    override fun stop() {
        if (loaded) {
            runCatching { nativeStop() }
        }
    }

    override fun isRunning(): Boolean = loaded && runCatching { nativeIsRunning() }.getOrDefault(false)

    private external fun nativeGetVersion(): String
    private external fun nativeStart(configJson: String): Int
    private external fun nativeStop()
    private external fun nativeIsRunning(): Boolean
    private external fun nativeGetDeviceId(): String
    private external fun nativeGetLastError(): String
}
