package info.loveyu.mfca.syncthing

import java.net.URLDecoder
import java.security.SecureRandom
import java.util.Locale
import org.json.JSONObject

// ── 目录与设备配置模型 ──────────────────────────────────────────────────────────

internal data class SyncthingFolderDeviceRef(
    val deviceId: String,
    val encryptionPassword: String = "",
    val introducedBy: String = "",
)

internal data class SyncthingFolderConfig(
    val id: String,
    val label: String,
    val path: String,
    val type: String = "sendreceive",
    val paused: Boolean = false,
    val ignorePerms: Boolean = true,
    val ignoreDelete: Boolean = false,
    val rescanIntervalS: Int = 3600,
    val fsWatcherEnabled: Boolean = true,
    val fsWatcherDelayS: Int = 10,
    val order: String = "random",
    val minDiskFreeValue: Double = 1.0,
    val minDiskFreeUnit: String = "%",
    val versioningType: String = "",
    val versioningParams: Map<String, String> = emptyMap(),
    val devices: List<SyncthingFolderDeviceRef> = emptyList(),
)

internal data class SyncthingFolderDetail(
    val config: SyncthingFolderConfig,
    val state: String = "unknown",
    val globalFiles: Long = 0L,
    val globalDirectories: Long = 0L,
    val globalBytes: Long = 0L,
    val localFiles: Long = 0L,
    val localDirectories: Long = 0L,
    val localBytes: Long = 0L,
    val needFiles: Long = 0L,
    val needDirectories: Long = 0L,
    val needDeletes: Long = 0L,
    val needBytes: Long = 0L,
    val needTotalItems: Long = 0L,
    val inSyncBytes: Long = 0L,
    val receiveOnlyTotalItems: Long = 0L,
    val receiveOnlyChangedBytes: Long = 0L,
    val errors: Int = 0,
    val pullErrors: Int = 0,
    val error: String = "",
    val invalid: String = "",
    val watchError: String = "",
    val ignorePatterns: Boolean = false,
    val lastScan: String = "",
    val lastFileAt: String = "",
    val lastFileName: String = "",
    val lastFileDeleted: Boolean = false,
) {
    val displayLabel: String get() = config.label.ifBlank { config.id }

    /** 同步完成度百分比（0..100）。 */
    val completionPercent: Int
        get() =
            when {
                globalBytes > 0L -> ((inSyncBytes * 100L) / globalBytes).toInt().coerceIn(0, 100)
                needTotalItems > 0L -> 0
                else -> 100
            }
}

internal data class SyncthingDeviceConfig(
    val deviceId: String,
    val name: String,
    val addresses: List<String> = listOf("dynamic"),
    val compression: String = "metadata",
    val introducer: Boolean = false,
    val skipIntroductionRemovals: Boolean = false,
    val autoAcceptFolders: Boolean = false,
    val paused: Boolean = false,
    val untrusted: Boolean = false,
    val maxSendKbps: Int = 0,
    val maxRecvKbps: Int = 0,
)

internal data class SyncthingDeviceDetail(
    val config: SyncthingDeviceConfig,
    val connected: Boolean = false,
    val paused: Boolean = false,
    val address: String = "",
    val connectionType: String = "",
    val isLocal: Boolean = false,
    val clientVersion: String = "",
    val inBytesTotal: Long = 0L,
    val outBytesTotal: Long = 0L,
    val inBps: Long = 0L,
    val outBps: Long = 0L,
    val completionPercent: Int = 100,
    val needItems: Long = 0L,
    val needBytes: Long = 0L,
    val lastSeen: String = "",
    val sharedFolderIds: List<String> = emptyList(),
) {
    val displayName: String
        get() = config.name.ifBlank { config.deviceId.take(7) }
}

// ── 待接受请求、最近变更与系统概览 ──────────────────────────────────────────────

internal data class SyncthingPendingDevice(
    val deviceId: String,
    val name: String,
    val address: String,
    val time: String,
)

internal data class SyncthingPendingFolder(
    val folderId: String,
    val label: String,
    val offeredByDeviceId: String,
    val offeredByDeviceName: String,
    val time: String,
    val receiveEncrypted: Boolean,
)

internal data class SyncthingDiskChange(
    val id: Long,
    val time: String,
    val eventType: String,
    val action: String,
    val folderId: String,
    val folderLabel: String,
    val path: String,
    val itemType: String,
    val modifiedBy: String,
)

internal data class SyncthingFolderErrorItem(
    val path: String,
    val error: String,
)

internal data class SyncthingSystemError(
    val whenTime: String,
    val message: String,
)

internal data class SyncthingOptionsConfig(
    val localDeviceName: String = "",
    val globalAnnounceEnabled: Boolean = true,
    val localAnnounceEnabled: Boolean = true,
    val relaysEnabled: Boolean = true,
    val natEnabled: Boolean = true,
    val maxSendKbps: Int = 0,
    val maxRecvKbps: Int = 0,
    val limitBandwidthInLan: Boolean = false,
    val listenAddresses: List<String> = listOf("default"),
    val globalAnnounceServers: List<String> = listOf("default"),
    val reconnectionIntervalS: Int = 60,
    val keepTemporariesH: Int = 24,
)

internal data class SyncthingSystemOverview(
    val myId: String = "",
    val localDeviceName: String = "",
    val uptimeSec: Long = 0L,
    val allocBytes: Long = 0L,
    val sysBytes: Long = 0L,
    val goroutines: Int = 0,
    val discoveryEnabled: Boolean = true,
    val discoveryOk: Int = 0,
    val discoveryTotal: Int = 0,
    val listenersOk: Int = 0,
    val listenersTotal: Int = 0,
    val totalInBytes: Long = 0L,
    val totalOutBytes: Long = 0L,
    val totalInBps: Long = 0L,
    val totalOutBps: Long = 0L,
    val tildePath: String = "/storage/emulated/0",
)

internal data class SyncthingDashboardSnapshot(
    val overview: SyncthingSystemOverview,
    val folders: List<SyncthingFolderDetail>,
    val devices: List<SyncthingDeviceDetail>,
    val pendingDevices: List<SyncthingPendingDevice>,
    val pendingFolders: List<SyncthingPendingFolder>,
    val systemErrors: List<SyncthingSystemError>,
    val options: SyncthingOptionsConfig,
    val fetchedAtMs: Long,
)

// ── 纯逻辑工具函数（无 Android 依赖，便于单元测试） ───────────────────────────────

internal object SyncthingFormatHelper {
    private const val FOLDER_ID_ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"
    private val secureRandom = SecureRandom()
    private val DEVICE_ID_BASE32_REGEX = Regex("^[A-Z2-7]{52,56}$")

    /** 生成标准 Syncthing 目录 ID（格式 `xxxxx-xxxxx`）。 */
    fun generateFolderId(): String {
        fun part(): String = buildString(5) { repeat(5) { append(FOLDER_ID_ALPHABET[secureRandom.nextInt(FOLDER_ID_ALPHABET.length)]) } }
        return "${part()}-${part()}"
    }

    /** 规整粘贴或扫码得到的 Device ID（兼容 `syncthing://` URI、空白与小写）。 */
    fun normalizeDeviceId(raw: String): String {
        val trimmed = raw.trim()
        val stripped =
            when {
                trimmed.startsWith("syncthing://", ignoreCase = true) ->
                    trimmed.substringAfter("://").substringBefore('?').substringBefore('/')
                else -> trimmed
            }
        val clean = stripped.uppercase(Locale.US).replace(Regex("[\\s-]+"), "")
        if (clean.length == 56) {
            return clean.chunked(7).joinToString("-")
        }
        return stripped.uppercase(Locale.US).replace(Regex("\\s+"), "")
    }

    /** 校验是否为合法形态的 Syncthing Device ID（52~56 位 Base32 字符）。 */
    fun isLikelyValidDeviceId(raw: String): Boolean {
        val compact = normalizeDeviceId(raw).replace("-", "")
        return DEVICE_ID_BASE32_REGEX.matches(compact)
    }

    /** 将 Android SAF 目录树 URI（如 `content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FSync`）解析为本地绝对路径。 */
    fun extractPathFromSafTreeUri(uriString: String?): String? {
        if (uriString.isNullOrBlank()) return null
        val treeIdx = uriString.indexOf("/tree/")
        if (treeIdx < 0) return null
        val encodedTreeId = uriString.substring(treeIdx + 6).substringBefore("/document/").substringBefore('?')
        val decoded = runCatching { URLDecoder.decode(encodedTreeId, "UTF-8") }.getOrNull() ?: return null
        val colon = decoded.indexOf(':')
        if (colon < 0) return null
        val volume = decoded.substring(0, colon)
        val rel = decoded.substring(colon + 1).trim('/')
        val base =
            if (volume.equals("primary", ignoreCase = true)) {
                "/storage/emulated/0"
            } else {
                "/storage/$volume"
            }
        return if (rel.isEmpty()) base else "$base/$rel"
    }

    /** 基于前后两次累计字节与时间差计算每秒吞吐率（B/s）。 */
    fun computeRateBps(prevBytes: Long, currBytes: Long, deltaMs: Long): Long {
        if (deltaMs <= 200L || currBytes < prevBytes) return 0L
        return ((currBytes - prevBytes) * 1000L) / deltaMs
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 0L) return "-"
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }

    fun formatRate(bps: Long): String = if (bps <= 0L) "0 B/s" else "${formatBytes(bps)}/s"

    fun formatUptime(seconds: Long): String {
        if (seconds <= 0L) return "-"
        val d = seconds / 86400
        val h = (seconds % 86400) / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return when {
            d > 0 -> "${d}天 ${h}小时"
            h > 0 -> "${h}小时 ${m}分"
            m > 0 -> "${m}分 ${s}秒"
            else -> "${s}秒"
        }
    }

    /** 将 RFC3339 时间戳裁剪为易读短格式（忽略零值 `0001-` / `1970-`）。 */
    fun formatShortIsoTime(raw: String?): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text.startsWith("0001-") || text.startsWith("1970-01-01")) return "-"
        val tIdx = text.indexOf('T')
        if (tIdx < 0) return text
        val datePart = text.substring(0, tIdx)
        val timePart = text.substring(tIdx + 1).take(8)
        return "$datePart $timePart"
    }

    fun folderTypeLabel(type: String): String =
        when (type) {
            "sendreceive" -> "发送与接收"
            "sendonly" -> "仅发送"
            "receiveonly" -> "仅接收"
            "receiveencrypted" -> "接收加密"
            else -> type.ifBlank { "未知" }
        }

    fun folderStateLabel(state: String, paused: Boolean = false): String =
        when {
            paused || state == "paused" -> "已暂停"
            state == "idle" -> "已同步"
            state == "scanning" -> "扫描中"
            state == "scan-waiting" -> "等待扫描"
            state == "sync-preparing" -> "准备同步"
            state == "syncing" -> "同步中"
            state == "sync-waiting" -> "等待同步"
            state == "cleaning" -> "清理中"
            state == "clean-waiting" -> "等待清理"
            state == "error" -> "错误"
            else -> state.ifBlank { "未知" }
        }

    fun compressionLabel(compression: String): String =
        when (compression) {
            "metadata" -> "仅元数据"
            "always" -> "全部数据"
            "never" -> "不压缩"
            else -> compression
        }

    fun pullOrderLabel(order: String): String =
        when (order) {
            "random" -> "随机"
            "alphabetic" -> "按名称"
            "smallestFirst" -> "小文件优先"
            "largestFirst" -> "大文件优先"
            "oldestFirst" -> "最旧优先"
            "newestFirst" -> "最新优先"
            else -> order
        }

    fun versioningTypeLabel(type: String): String =
        when (type) {
            "" -> "不保留版本"
            "trashcan" -> "回收站版本控制"
            "simple" -> "简易版本控制"
            "staggered" -> "阶梯版本控制"
            "external" -> "外部版本控制"
            else -> type
        }

    fun diskActionLabel(action: String): String =
        when (action.lowercase(Locale.US)) {
            "added" -> "新增"
            "modified" -> "修改"
            "deleted" -> "删除"
            else -> action.ifBlank { "变更" }
        }

    fun parseCsvList(raw: String, fallback: List<String>): List<String> =
        raw.split(',', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .ifEmpty { fallback }

    fun optStringSafe(obj: JSONObject?, key: String, fallback: String = ""): String {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return fallback
        return obj.optString(key, fallback)
    }
}
