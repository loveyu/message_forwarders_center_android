package info.loveyu.mfca.syncthing

import info.loveyu.mfca.util.SensitiveRedactor
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** Syncthing 运行模式（自动跟随主配置条件 / 手动强制开启 / 手动强制停止）。 */
internal enum class SyncthingControlMode(val key: String, val label: String) {
    AUTO("auto", "跟随配置/条件"),
    FORCE_START("force_start", "手动常开"),
    FORCE_STOP("force_stop", "手动停止"),
    ;

    companion object {
        fun fromKey(raw: String?): SyncthingControlMode {
            val normalized = raw?.trim()?.lowercase()
            return entries.firstOrNull { it.key == normalized } ?: AUTO
        }
    }
}

/** Syncthing 代理地址解析与运行环境变量合并纯逻辑（无 Android 依赖，便于单元测试）。 */
internal object SyncthingEnvHelper {
    const val M2M_PROXY_KEYWORD = "m2m"
    private const val DEFAULT_NO_PROXY = "127.0.0.1,localhost"
    private val PROXY_ENV_KEYS = listOf("all_proxy", "ALL_PROXY", "http_proxy", "HTTP_PROXY", "https_proxy", "HTTPS_PROXY")
    private val HOST_MANAGED_ENV_KEYS = setOf("STGUIADDRESS", "STGUIAPIKEY", "STGUIAUTH", "STHOMEDIR", "STNOUPGRADE", "STMONITORED")
    private val CLEAR_HOST_OVERRIDE_KEYS = listOf("STGUIADDRESS", "STGUIAPIKEY", "STGUIAUTH")

    /** 判断配置中的代理目标是否为动态跟随本机 m2m 代理。 */
    fun isM2mProxyTarget(configuredProxy: String): Boolean =
        configuredProxy.trim().equals(M2M_PROXY_KEYWORD, ignoreCase = true)

    /**
     * 解析最终生效的代理 URL（空字符串表示直连物理网络）。
     * `configuredProxy` 仅定义代理目标，必须配合持久化开关 `proxyEnabled=true` 才生效。
     */
    fun resolveEffectiveProxy(
        proxyEnabled: Boolean,
        configuredProxy: String,
        m2mLocalProxyPort: Int,
    ): String {
        if (!proxyEnabled) return ""
        val trimmed = configuredProxy.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.equals(M2M_PROXY_KEYWORD, ignoreCase = true)) {
            return if (m2mLocalProxyPort in 1024..65535) "socks5://127.0.0.1:$m2mLocalProxyPort" else ""
        }
        return trimmed
    }

    /** 对外展示与日志输出的代理 URL 脱敏。 */
    fun redactProxy(proxy: String): String = SensitiveRedactor.redactUrl(proxy.trim())

    /**
     * 计算运行参数不可逆摘要（SHA-256）：
     * 覆盖 `guiPort`、`localDiscovery`、`proxy`、`forceDirectProxy` 与有序 `customEnv`，
     * 既用于主进程重建后精准检测全参数变更，也避免在 `state.json` 明文落盘凭据或环境变量。
     */
    fun computeLaunchHash(
        guiPort: Int,
        localDiscovery: Boolean,
        proxy: String,
        forceDirectProxy: Boolean,
        customEnv: Map<String, String>,
    ): String {
        val canonical =
            buildString {
                append(guiPort).append('\u0000')
                append(localDiscovery).append('\u0000')
                append(proxy.trim()).append('\u0000')
                append(forceDirectProxy)
                customEnv.entries
                    .mapNotNull { (k, v) -> k.trim().takeIf { it.isNotEmpty() }?.let { it to v } }
                    .sortedBy { it.first }
                    .forEach { (k, v) ->
                        append('\u0000').append(k).append('=').append(v)
                    }
            }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            for (b in digest) {
                append(String.format("%02x", b))
            }
        }
    }

    /**
     * 合并最终传给 Syncthing Go 运行时的环境变量：
     * 内置默认值 -> 用户自定义 `syncthing.env`（忽略宿主托管保留键）-> 代理开关（同步处理大小写代理变量，并为自定义 `NO_PROXY` 兜底本机回环）。
     */
    fun buildEnvMap(
        sqliteTmpDir: String,
        gatewayIpv4: String?,
        proxy: String,
        forceDirectProxy: Boolean,
        customEnv: Map<String, String>,
    ): LinkedHashMap<String, String> {
        val env = linkedMapOf<String, String>()
        env["SQLITE_TMPDIR"] = sqliteTmpDir
        env["TMPDIR"] = sqliteTmpDir
        // Go 插件侧在 applyEnv() 中通过 runtime/debug 显式应用 GOGC / GOMEMLIMIT
        env["GOGC"] = "50"
        env["GOMEMLIMIT"] = "48MiB"
        if (!gatewayIpv4.isNullOrBlank()) {
            env["FALLBACK_NET_GATEWAY_IPV4"] = gatewayIpv4
        }

        customEnv.forEach { (rawKey, value) ->
            val key = rawKey.trim()
            if (key.isNotEmpty() && key !in HOST_MANAGED_ENV_KEYS) {
                env[key] = value
            }
        }

        // 显式清空 GUI 覆盖键，防止自定义 env 劫持宿主管理的监听地址或 API Key
        CLEAR_HOST_OVERRIDE_KEYS.forEach { env[it] = "" }

        val trimmedProxy = proxy.trim()
        if (forceDirectProxy || trimmedProxy.isEmpty()) {
            PROXY_ENV_KEYS.forEach { env[it] = "" }
        } else {
            env["all_proxy"] = trimmedProxy
            env["ALL_PROXY"] = ""
            if (trimmedProxy.startsWith("http://", ignoreCase = true) ||
                trimmedProxy.startsWith("https://", ignoreCase = true)
            ) {
                env["http_proxy"] = trimmedProxy
                env["https_proxy"] = trimmedProxy
                env["HTTP_PROXY"] = ""
                env["HTTPS_PROXY"] = ""
            } else {
                env["http_proxy"] = ""
                env["https_proxy"] = ""
                env["HTTP_PROXY"] = ""
                env["HTTPS_PROXY"] = ""
            }
            val mergedNoProxy = mergeLoopbackNoProxy(env["NO_PROXY"], env["no_proxy"])
            env["NO_PROXY"] = mergedNoProxy
            env["no_proxy"] = mergedNoProxy
        }
        return env
    }

    private fun mergeLoopbackNoProxy(upper: String?, lower: String?): String {
        val raw = upper?.takeIf { it.isNotBlank() } ?: lower?.takeIf { it.isNotBlank() }
        if (raw == null) return DEFAULT_NO_PROXY
        val items = linkedSetOf("127.0.0.1", "localhost")
        raw.split(',').forEach { part ->
            val item = part.trim()
            if (item.isNotEmpty()) items.add(item)
        }
        return items.joinToString(",")
    }
}

/**
 * 稳定值变化防抖器（无 Android 依赖，供动态 m2m 代理端口变化防抖使用）：
 * 仅当目标值持续偏离当前已应用值且保持不变达到 [delayMs] 时才允许触发联动重启；
 * 期间目标值回退为已应用值立即取消，若切换为另一新值则重新计时。
 */
internal class SyncthingValueChangeDebouncer<T>(
    private val delayMs: Long,
) {
    private var hasPending: Boolean = false
    private var pendingValue: T? = null
    private var pendingSinceMs: Long = 0L

    fun reset(): Boolean {
        val had = hasPending
        hasPending = false
        pendingValue = null
        pendingSinceMs = 0L
        return had
    }

    fun evaluate(currentValue: T, targetValue: T, nowMs: Long): Decision {
        if (targetValue == currentValue) {
            reset()
            return Decision(shouldApply = false, justChanged = false, elapsedMs = 0L)
        }
        if (!hasPending || pendingValue != targetValue) {
            hasPending = true
            pendingValue = targetValue
            pendingSinceMs = nowMs
            return Decision(shouldApply = false, justChanged = true, elapsedMs = 0L)
        }
        val elapsed = (nowMs - pendingSinceMs).coerceAtLeast(0L)
        return Decision(shouldApply = elapsed >= delayMs, justChanged = false, elapsedMs = elapsed)
    }

    data class Decision(
        val shouldApply: Boolean,
        val justChanged: Boolean,
        val elapsedMs: Long,
    )
}

/** 单个同步目录的轻量状态摘要。 */
internal data class SyncthingFolderSummary(
    val id: String,
    val label: String,
    val path: String,
    val paused: Boolean,
    val state: String,
    val needItems: Long,
    val globalFiles: Long,
) {
    fun toJsonObject(): JSONObject =
        JSONObject().apply {
            put("id", id)
            put("label", label)
            put("path", path)
            put("paused", paused)
            put("state", state)
            put("needItems", needItems)
            put("globalFiles", globalFiles)
        }
}

/** Syncthing 插件运行状态快照（由独立进程快照文件 + 可选本地 REST API 组合而成）。 */
internal data class SyncthingStatus(
    val installed: Boolean,
    val hasBackupSo: Boolean,
    val loaded: Boolean,
    val running: Boolean,
    val pid: Int,
    val version: String?,
    val deviceId: String?,
    val guiPort: Int,
    val guiUrl: String,
    val soPath: String,
    val soSizeBytes: Long,
    val homeDir: String,
    val logFile: String,
    val controlMode: SyncthingControlMode,
    val proxyEnabled: Boolean,
    val configuredProxy: String,
    val effectiveProxy: String,
    val conditionMatched: Boolean,
    val conditionReason: String?,
    val connectedDevices: Int,
    val totalDevices: Int,
    val folders: List<SyncthingFolderSummary>,
    val error: String?,
    val updatedAtMs: Long,
) {
    fun toJsonObject(): JSONObject =
        JSONObject().apply {
            put("installed", installed)
            put("hasBackupSo", hasBackupSo)
            put("loaded", loaded)
            put("running", running)
            put("pid", pid)
            put("version", version ?: JSONObject.NULL)
            put("deviceId", deviceId ?: JSONObject.NULL)
            put("guiPort", guiPort)
            put("guiUrl", guiUrl)
            put("soPath", soPath)
            put("soSizeBytes", soSizeBytes)
            put("homeDir", homeDir)
            put("logFile", logFile)
            put("controlMode", controlMode.key)
            put("proxyEnabled", proxyEnabled)
            put("configuredProxy", configuredProxy)
            put("effectiveProxy", effectiveProxy)
            put("conditionMatched", conditionMatched)
            put("conditionReason", conditionReason ?: JSONObject.NULL)
            put("connectedDevices", connectedDevices)
            put("totalDevices", totalDevices)
            put("folderCount", folders.size)
            put("folders", JSONArray(folders.map { it.toJsonObject() }))
            put("error", error ?: JSONObject.NULL)
            put("updatedAtMs", updatedAtMs)
        }
}

/** 备份导出结果。 */
internal data class SyncthingBackupExportResult(
    val outputPath: String,
    val sizeBytes: Long,
    val encrypted: Boolean,
    val includedIndexDb: Boolean,
    val fileCount: Int,
) {
    fun toJsonObject(): JSONObject =
        JSONObject().apply {
            put("outputPath", outputPath)
            put("sizeBytes", sizeBytes)
            put("encrypted", encrypted)
            put("includedIndexDb", includedIndexDb)
            put("fileCount", fileCount)
        }
}

/** 备份导入结果。 */
internal data class SyncthingBackupImportResult(
    val sourcePath: String,
    val encrypted: Boolean,
    val restoredIndexDb: Boolean,
    val guiPort: Int,
    val backupDir: String?,
) {
    fun toJsonObject(): JSONObject =
        JSONObject().apply {
            put("sourcePath", sourcePath)
            put("encrypted", encrypted)
            put("restoredIndexDb", restoredIndexDb)
            put("guiPort", guiPort)
            put("backupDir", backupDir ?: JSONObject.NULL)
        }
}
