package info.loveyu.mfca.syncthing

import android.content.Context
import android.os.Environment
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Syncthing 插件数据目录、缓存、日志与默认备份路径约定。
 */
internal object SyncthingPaths {
    const val PLUGIN_NAME = "syncthing"
    const val DEFAULT_GUI_PORT = 18384
    const val DEFAULT_BACKUP_DIR_REL = "backups/syncthing"
    const val LEGACY_IMPORT_REL_PATH = "backups/syncthing/config.zip"

    /** `<filesDir>/plugins/syncthing` 插件根目录。 */
    fun rootDir(context: Context): File =
        File(context.applicationContext.filesDir, "plugins/$PLUGIN_NAME").apply { mkdirs() }

    /** `STHOMEDIR`：存放 `config.xml`、`cert.pem`、`key.pem`、`index-v2/` 等全部核心数据。 */
    fun homeDir(context: Context): File = File(rootDir(context), "home").apply { mkdirs() }

    /** 导入覆盖前保留的旧数据目录。 */
    fun homeBackupDir(context: Context): File = File(rootDir(context), "home.bak")

    /** `SQLITE_TMPDIR`：Syncthing v2 SQLite 必需的临时目录（Android 无 `/tmp`）。 */
    fun sqliteTmpDir(context: Context): File =
        File(context.applicationContext.cacheDir, "syncthing-sqlite-tmp").apply { mkdirs() }

    /** 跨进程状态快照文件（`:syncthing` 写入，主进程读取）。 */
    fun stateFile(context: Context): File {
        val dir = File(context.applicationContext.cacheDir, "syncthing").apply { mkdirs() }
        return File(dir, "state.json")
    }

    /** Syncthing 运行日志落盘文件。 */
    fun logFile(context: Context): File = File(rootDir(context), "syncthing.log")

    /** 持久化 GUI API Key 文件（保证主进程与 `:syncthing` 一致）。 */
    fun apiKeyFile(context: Context): File = File(rootDir(context), ".api_key")

    /** Syncthing 单实例锁文件路径（位于 `STHOMEDIR` 下）。 */
    fun lockFile(context: Context): File = File(homeDir(context), "syncthing.lock")

    /** `HOME` 环境变量路径（Web GUI 目录选择器默认 `~` 位置）。 */
    fun userHomePath(): String =
        runCatching { Environment.getExternalStorageDirectory().absolutePath }
            .getOrDefault("/storage/emulated/0")

    /** 默认备份导出文件路径（`/storage/emulated/0/backups/syncthing/flowgate-syncthing-<ts>.zip`）。 */
    fun defaultExportPath(): String {
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        return "sdcard://$DEFAULT_BACKUP_DIR_REL/flowgate-syncthing-$ts.zip"
    }

    /** 默认兼容 `syncthing-android` 的导入路径。 */
    fun defaultImportPath(): String = "sdcard://$LEGACY_IMPORT_REL_PATH"
}
