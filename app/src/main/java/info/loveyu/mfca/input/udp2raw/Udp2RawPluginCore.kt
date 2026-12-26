package info.loveyu.mfca.input.udp2raw

import info.loveyu.mfca.plugin.PluginCore
import java.io.File

/**
 * Plugin core for udp2raw.
 *
 * Loads [libudp2raw_plugin.so] from [soPath] via [System.load] and exposes
 * the JNI API declared in [android/jni_bridge.cpp].  The native library runs
 * the libev event loop on a dedicated pthread — no external process is spawned.
 *
 * Lifecycle:
 *   1. [load]       – System.load(soPath); validates the library is accessible.
 *   2. [start]      – launches the native worker thread.
 *   3. [stop]       – sends an ev_async signal; the event loop exits cleanly.
 *   4. [isRunning]  – polls native state.
 *
 * Only one concurrent instance is supported (global C state in the .so).
 */
class Udp2RawPluginCore : PluginCore {
    override val name: String = "udp2raw"

    @Volatile private var loaded = false

    companion object {
        // libudp2raw_plugin.so 在 C 层持有全局单实例状态，跨实例统一串行保护
        internal val nativeInstanceLock = Any()
        @Volatile private var processLoaded = false
        @Volatile private var activeOwner: Udp2RawPluginCore? = null
    }

    override fun load(soPath: String) {
        synchronized(nativeInstanceLock) {
            if (!processLoaded) {
                // Android 14+ 要求动态加载的 .so 不可写
                runCatching { File(soPath).setWritable(false, false) }
                System.load(soPath)
                processLoaded = true
            }
            loaded = true
        }
    }

    override fun isLoaded(): Boolean = loaded || processLoaded

    override fun version(): String? = if (isLoaded()) runCatching { nativeGetVersion() }.getOrNull() else null

    override fun start(args: List<String>, logFile: String?): Int {
        synchronized(nativeInstanceLock) {
            check(isLoaded()) { "Plugin not loaded; call load() first" }
            if (isNativeRunning()) {
                return -2
            }
            activeOwner = null
            val ret = nativeStart(args.toTypedArray(), logFile)
            if (ret == 0) {
                activeOwner = this
            }
            return ret
        }
    }

    override fun stop() {
        synchronized(nativeInstanceLock) {
            if (isLoaded() && activeOwner === this) {
                runCatching { nativeStop() }
                if (!isNativeRunning()) {
                    activeOwner = null
                }
            }
        }
    }

    override fun isRunning(): Boolean {
        synchronized(nativeInstanceLock) {
            if (activeOwner !== this) return false
            val alive = isNativeRunning()
            if (!alive) {
                activeOwner = null
            }
            return alive
        }
    }

    private fun isNativeRunning(): Boolean = isLoaded() && runCatching { nativeIsRunning() }.getOrDefault(false)

    // ── JNI declarations ─────────────────────────────────────────────────────
    // Resolved from libudp2raw_plugin.so after System.load().

    private external fun nativeGetVersion(): String

    private external fun nativeStart(args: Array<String>, logFile: String?): Int

    private external fun nativeStop()

    private external fun nativeIsRunning(): Boolean
}
