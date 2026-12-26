package info.loveyu.mfca.shell

/**
 * 原生 PTY JNI 封装（对应 `app/src/main/c/fgpty/fgpty.c` 编译产物 `libfgpty.so`）。
 *
 * 在 JVM 单元测试环境下可能无法加载 Android 原生库，因此通过 [isAvailable] 安全探测。
 */
internal object PtyNative {
    @Volatile private var loaded = false
    @Volatile private var loadError: String? = null

    init {
        try {
            System.loadLibrary("fgpty")
            loaded = true
        } catch (t: Throwable) {
            loaded = false
            loadError = t.message ?: t::class.java.simpleName
        }
    }

    fun isAvailable(): Boolean = loaded

    fun getLoadError(): String? = loadError

    @JvmStatic
    external fun nativeCreateSubprocess(
        cmd: String,
        args: Array<String>,
        envp: Array<String>,
        cwd: String,
        rows: Int,
        cols: Int,
        pidOut: IntArray,
    ): Int

    @JvmStatic
    external fun nativeSetPtyWindowSize(fd: Int, rows: Int, cols: Int): Int

    @JvmStatic
    external fun nativeWaitFor(pid: Int): Int

    @JvmStatic
    external fun nativeKillProcessGroup(pid: Int, signal: Int): Int

    @JvmStatic
    external fun nativeCreateWakePipe(fdsOut: IntArray): Int

    @JvmStatic
    external fun nativeWakePipe(writeFd: Int): Int

    @JvmStatic
    external fun nativeRead(fd: Int, buffer: ByteArray, maxLen: Int): Int

    @JvmStatic
    external fun nativeReadWithWake(masterFd: Int, wakeFd: Int, buffer: ByteArray, maxLen: Int): Int

    @JvmStatic
    external fun nativeWrite(fd: Int, data: ByteArray, offset: Int, length: Int): Int

    @JvmStatic
    external fun nativeClose(fd: Int)
}
