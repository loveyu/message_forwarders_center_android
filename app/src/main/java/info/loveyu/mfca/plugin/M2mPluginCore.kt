package info.loveyu.mfca.plugin

import java.io.File

/**
 * Plugin core for m2m.
 *
 * Loads libm2m_plugin.so from the app private plugin directory and calls the JNI entry points
 * exported by the c-shared m2m build. No executable process is spawned.
 */
class M2mPluginCore : PluginCore {
    override val name: String = "m2m"

    @Volatile private var loaded = false
    @Volatile private var trafficStatsNativeSupported = true

    override fun load(soPath: String) {
        runCatching { File(soPath).setWritable(false, false) }
        System.load(soPath)
        loaded = true
        everLoadedInProcess = true
    }

    override fun isLoaded(): Boolean = loaded

    override fun version(): String? = if (loaded) runCatching { nativeGetVersion() }.getOrNull() else null

    override fun start(args: List<String>, logFile: String?): Int {
        check(loaded) { "Plugin not loaded; call load() first" }
        return nativeStart(args.toTypedArray(), logFile)
    }

    override fun stop() {
        if (loaded) runCatching { nativeStop() }
    }

    override fun isRunning(): Boolean = loaded && runCatching { nativeIsRunning() }.getOrDefault(false)

    /**
     * Enable or disable socket protection via VpnService.protect().
     * Must be called before [start] when running inside a VPN context.
     * When enabled, the native side calls [notifyMarkSocket] on every outbound socket.
     */
    fun setSocketProtector(enabled: Boolean) {
        if (loaded) {
            runCatching { nativeSetSocketProtector(enabled) }
        }
    }

    /**
     * 通过 JNI 无锁读取 mihomo 进程内流量原子计数（微秒级，零 Socket/JSON）。
     * 返回长度为 4 的数组 `[upRate, downRate, upTotal, downTotal]`；
     * 若当前加载的是未导出该符号的旧版 .so，则自动降级返回 null 并跳过后续尝试。
     */
    fun getTrafficStats(): LongArray? {
        if (!loaded || !trafficStatsNativeSupported) return null
        return try {
            val stats = nativeGetTrafficStats()
            if (stats != null && stats.size >= 4) stats else null
        } catch (_: UnsatisfiedLinkError) {
            trafficStatsNativeSupported = false
            null
        }
    }

    private external fun nativeGetVersion(): String
    private external fun nativeStart(args: Array<String>, logFile: String?): Int
    private external fun nativeStop()
    private external fun nativeIsRunning(): Boolean
    private external fun nativeSetSocketProtector(enabled: Boolean)
    private external fun nativeGetTrafficStats(): LongArray?

    /**
     * Callback invoked from native code on an arbitrary goroutine thread
     * to protect a socket file descriptor via VpnService.protect().
     */
    companion object {
        @Volatile
        var socketProtector: SocketProtector? = null

        /** 标识当前主进程是否已执行过 `System.load(libm2m_plugin.so)`（已 dlopen 后原地替换磁盘文件需重启进程才生效）。 */
        @Volatile
        var everLoadedInProcess: Boolean = false
            private set

        @JvmStatic
        fun notifyMarkSocket(fd: Int) {
            socketProtector?.protect(fd)
        }
    }

    /**
     * Interface for protecting socket file descriptors.
     * Typically backed by [android.net.VpnService.protect].
     */
    fun interface SocketProtector {
        fun protect(fd: Int): Boolean
    }
}
