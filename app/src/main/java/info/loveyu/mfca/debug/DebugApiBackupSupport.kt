package info.loveyu.mfca.debug

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import info.loveyu.mfca.util.LogManager
import java.io.File
import java.io.FileInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/**
 * 远程调试 API 备份恢复辅助：SharedPreferences XML 解析/缓存同步与 SQLite WAL checkpoint/关闭。
 */
internal object DebugApiBackupSupport {
    private const val TAG = "DEBUG_API"

    /** 解析 Android SharedPreferences XML 文件（`<map>`），供恢复后同步刷新进程内内存缓存。 */
    internal fun parseSharedPrefsXml(file: File): Map<String, Any?> {
        val factory =
            DocumentBuilderFactory.newInstance().apply {
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
                runCatching { isExpandEntityReferences = false }
            }
        val doc = FileInputStream(file).use { factory.newDocumentBuilder().parse(it) }
        val result = linkedMapOf<String, Any?>()
        val children = doc.documentElement?.childNodes ?: return result
        for (i in 0 until children.length) {
            val node = children.item(i) as? Element ?: continue
            val key = node.getAttribute("name").takeIf { it.isNotEmpty() } ?: continue
            when (node.tagName) {
                "string" -> result[key] = node.textContent ?: ""
                "int" -> node.getAttribute("value").toIntOrNull()?.let { result[key] = it }
                "long" -> node.getAttribute("value").toLongOrNull()?.let { result[key] = it }
                "float" -> node.getAttribute("value").toFloatOrNull()?.let { result[key] = it }
                "boolean" -> result[key] = node.getAttribute("value").equals("true", ignoreCase = true)
                "set" -> {
                    val set = linkedSetOf<String>()
                    val setNodes = node.childNodes
                    for (j in 0 until setNodes.length) {
                        val item = setNodes.item(j) as? Element ?: continue
                        if (item.tagName == "string") {
                            set.add(item.textContent ?: "")
                        }
                    }
                    result[key] = set
                }
            }
        }
        return result
    }

    internal fun closeAppDatabasesForRestore(context: Context) {
        RuleTraceRecorder.pauseAndCloseDb()
        runCatching { info.loveyu.mfca.notification.CapturedNotificationDbHelper.getInstance(context).close() }
        runCatching { info.loveyu.mfca.notification.NotifyHistoryDbHelper.getInstance(context).close() }
        runCatching { info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper.getInstance(context).close() }
        runCatching { info.loveyu.mfca.util.cache.IconCacheManager.getInstance(context).closeDb() }
        runCatching { info.loveyu.mfca.pipeline.enrich.IconUploadEnricher.closeCacheDb() }
    }

    @Suppress("UNCHECKED_CAST")
    internal fun syncRestoredSharedPrefs(context: Context, prefsFile: File) {
        val prefsName = prefsFile.name.removeSuffix(".xml")
        if (prefsName.isEmpty()) return
        runCatching {
            val entries = parseSharedPrefsXml(prefsFile)
            val editor = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit().clear()
            entries.forEach { (k, v) ->
                when (v) {
                    is String -> editor.putString(k, v)
                    is Int -> editor.putInt(k, v)
                    is Long -> editor.putLong(k, v)
                    is Float -> editor.putFloat(k, v)
                    is Boolean -> editor.putBoolean(k, v)
                    is Set<*> -> editor.putStringSet(k, (v as Set<String>).toSet())
                }
            }
            editor.commit()
        }.onFailure { e ->
            LogManager.logWarn(TAG, "同步刷新 SharedPreferences($prefsName) 内存缓存失败: ${e.message}")
        }
    }

    internal fun checkpointAppDatabases(context: Context, dataDir: File) {
        RuleTraceRecorder.drainPendingWrites()
        val managedHelpers =
            listOf(
                info.loveyu.mfca.notification.CapturedNotificationDbHelper.DATABASE_NAME to
                    { info.loveyu.mfca.notification.CapturedNotificationDbHelper.getInstance(context).writableDatabase },
                info.loveyu.mfca.notification.NotifyHistoryDbHelper.DATABASE_NAME to
                    { info.loveyu.mfca.notification.NotifyHistoryDbHelper.getInstance(context).writableDatabase },
                info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper.DATABASE_NAME to
                    { info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper.getInstance(context).writableDatabase },
                RuleTraceDbHelper.DATABASE_NAME to { RuleTraceRecorder.getDb(context).writableDatabase },
            )
        val handledNames = hashSetOf<String>()
        managedHelpers.forEach { (dbName, openDb) ->
            handledNames += dbName
            runCatching {
                openDb().rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            }
        }
        val dbDir = File(dataDir, "databases")
        if (dbDir.isDirectory) {
            dbDir.listFiles()
                ?.filter { it.isFile && it.name.endsWith(".db") && it.name !in handledNames }
                ?.forEach { dbFile ->
                    runCatching {
                        SQLiteDatabase.openDatabase(
                            dbFile.absolutePath,
                            null,
                            SQLiteDatabase.OPEN_READWRITE,
                        ).use { db ->
                            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
                        }
                    }
                }
        }
    }
}
