package info.loveyu.mfca.syncthing

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import org.json.JSONObject

/**
 * Syncthing 独立进程运行态探针：封装状态快照读取/标记停止、`/proc/<pid>/cmdline` 存活检查与 `flock` 文件锁探测。
 */
internal object SyncthingRuntimeProbe {
    fun readStateJson(context: Context): JSONObject? {
        val file = SyncthingPaths.stateFile(context)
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
        return runCatching {
            RandomAccessFile(lockFile, "rw").use { raf ->
                val fl = raf.channel.tryLock()
                if (fl == null) {
                    true
                } else {
                    fl.release()
                    false
                }
            }
        }.getOrDefault(false)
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
}
