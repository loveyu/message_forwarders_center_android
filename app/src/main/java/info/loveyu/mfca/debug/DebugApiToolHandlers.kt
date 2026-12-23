package info.loveyu.mfca.debug

import android.content.Context
import fi.iki.elonen.NanoHTTPD.Response.Status
import info.loveyu.mfca.input.appmonitor.AppMonitorPopupKind
import info.loveyu.mfca.input.appmonitor.AppMonitorRegistry
import info.loveyu.mfca.tools.AppCheckTarget
import info.loveyu.mfca.tools.AppRuntimeCheckTool
import info.loveyu.mfca.tools.BluetoothScanTool
import info.loveyu.mfca.tools.CellTowerScanTool
import info.loveyu.mfca.tools.WifiScanTool
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * 实用工具箱远程调试 API 处理器：
 * 统一复用 `tools/` 核心实现，供 Web 控制台与 CLI 调用 Wi-Fi/蓝牙/基站扫描及程序运行状态检查。
 */
internal class DebugApiToolHandlers(private val context: Context) {

    // ── Wi-Fi 与基站扫描 ──

    fun handleWifiScan(query: Map<String, String>): ApiResult {
        val refresh = parseBoolFlag(query["refresh"], defaultValue = true)
        val result = WifiScanTool.scan(context, triggerActiveScan = refresh)
        return ApiResult.ok(result.toJson())
    }

    fun handleCellScan(query: Map<String, String>): ApiResult {
        val refresh = parseBoolFlag(query["refresh"], defaultValue = true)
        val result = CellTowerScanTool.scan(context, activeRefresh = refresh)
        return ApiResult.ok(result.toJson())
    }

    // ── 蓝牙异步扫描会话 ──

    fun handleBluetoothStatus(): ApiResult {
        return ApiResult.ok(BluetoothScanTool.getSnapshot(context).toJson())
    }

    fun handleBluetoothStart(body: String): ApiResult {
        val json = parseOptionalJson(body) ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是合法 JSON")
        val mode = json.optString("mode", "all")
        val durationMs = json.optLong("durationMs", 8_000L)
        val snap = BluetoothScanTool.startScan(context, mode = mode, requestedDurationMs = durationMs)
        return ApiResult.ok(snap.toJson())
    }

    fun handleBluetoothStop(): ApiResult {
        return ApiResult.ok(BluetoothScanTool.stopScan(context).toJson())
    }

    // ── 程序运行状态检查清单与执行 ──

    fun handleListAppCheckTargets(): ApiResult {
        val targets = AppRuntimeCheckTool.listTargets(context)
        val data =
            JSONObject().apply {
                put("count", targets.size)
                put("targets", JSONArray().apply { targets.forEach { put(it.toJson()) } })
            }
        return ApiResult.ok(data)
    }

    fun handleListInstalledApps(query: Map<String, String>): ApiResult {
        val includeSystem = parseBoolFlag(query["includeSystem"], defaultValue = false)
        val q = query["q"].orEmpty()
        val apps = AppRuntimeCheckTool.listInstalledApps(context, includeSystem = includeSystem, query = q)
        val data =
            JSONObject().apply {
                put("count", apps.size)
                put("apps", JSONArray().apply { apps.forEach { put(it.toJson()) } })
            }
        return ApiResult.ok(data)
    }

    fun handleUpsertAppCheckTarget(body: String): ApiResult {
        val json = parseOptionalJson(body) ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是合法 JSON")
        val target =
            AppCheckTarget.fromJson(json)
                ?: return ApiResult.error(Status.BAD_REQUEST, "请至少填写名称或应用包名（packageName）")
        val updated =
            try {
                AppRuntimeCheckTool.upsertTarget(context, target)
            } catch (e: IllegalArgumentException) {
                return ApiResult.error(Status.BAD_REQUEST, e.message ?: "检查项参数非法")
            } catch (e: Exception) {
                return ApiResult.error(Status.INTERNAL_ERROR, e.message ?: "保存检查项失败")
            }
        val data =
            JSONObject().apply {
                put("target", target.toJson())
                put("count", updated.size)
                put("targets", JSONArray().apply { updated.forEach { put(it.toJson()) } })
            }
        return ApiResult.ok(data)
    }

    fun handleDeleteAppCheckTarget(body: String): ApiResult {
        val json = parseOptionalJson(body) ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是合法 JSON")
        val id = json.optString("id", "").trim()
        if (id.isEmpty()) {
            return ApiResult.error(Status.BAD_REQUEST, "缺少检查项 id")
        }
        val (deleted, remaining) =
            try {
                AppRuntimeCheckTool.deleteTarget(context, id)
            } catch (e: Exception) {
                return ApiResult.error(Status.INTERNAL_ERROR, e.message ?: "删除检查项失败")
            }
        val data =
            JSONObject().apply {
                put("deleted", deleted)
                put("id", id)
                put("count", remaining.size)
                put("targets", JSONArray().apply { remaining.forEach { put(it.toJson()) } })
            }
        return ApiResult.ok(data)
    }

    /**
     * 执行程序状态检查：
     * - 未传临时目标参数时，检查全部已启用的持久化清单（`includeDisabled=true` 时含已禁用项）
     * - 传入 `packageName` / `filePathTemplate` / `tcpPort` 时，执行一次即时检查，不落盘
     */
    fun handleRunAppCheck(body: String): ApiResult {
        val json = parseOptionalJson(body) ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是合法 JSON")
        val includeDisabled = json.optBoolean("includeDisabled", false)
        val hasAdhoc =
            json.optString("packageName", "").isNotBlank() ||
                json.optString("filePathTemplate", "").isNotBlank() ||
                json.optInt("tcpPort", 0) > 0

        val customTargets =
            if (hasAdhoc) {
                val pkg = json.optString("packageName", "").trim()
                val name = json.optString("name", "").trim().ifEmpty { pkg.ifEmpty { "临时检查" } }
                listOf(
                    AppCheckTarget(
                        id = "adhoc-${UUID.randomUUID()}",
                        name = name,
                        packageName = pkg,
                        checkNotification = json.optBoolean("checkNotification", true),
                        filePathTemplate = json.optString("filePathTemplate", "").trim(),
                        maxFileAgeSeconds = json.optLong("maxFileAgeSeconds", 0L).coerceAtLeast(0L),
                        tcpHost = json.optString("tcpHost", "").trim(),
                        tcpPort = json.optInt("tcpPort", 0).coerceIn(0, 65535),
                        enabled = true,
                    ),
                )
            } else {
                null
            }

        val result = AppRuntimeCheckTool.runChecks(context, customTargets = customTargets, includeDisabled = includeDisabled)
        return ApiResult.ok(result.toJson())
    }

    // ── 主配置托管的程序运行状态监控（只读状态 + 手动测试动作） ──

    fun handleListAppMonitors(): ApiResult {
        return ApiResult.ok(AppMonitorRegistry.buildAllSnapshotsJson())
    }

    fun handleAppMonitorAction(body: String): ApiResult {
        val json = parseOptionalJson(body) ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是合法 JSON")
        val inputName = json.optString("inputName", "").trim()
        val targetId = json.optString("targetId", "").trim()
        val action = json.optString("action", "recheck").trim().lowercase()
        if (inputName.isEmpty() || targetId.isEmpty()) {
            return ApiResult.error(Status.BAD_REQUEST, "缺少 inputName 或 targetId")
        }
        val monitor =
            AppMonitorRegistry.findInput(inputName)
                ?: return ApiResult.error(Status.NOT_FOUND, "未找到运行中的 appMonitor: $inputName")

        return when (action) {
            "recheck" -> {
                val forcePopup = json.optBoolean("forcePopup", false)
                val res =
                    monitor.triggerManualRecheck(targetId, forcePopup = forcePopup)
                        ?: return ApiResult.error(Status.NOT_FOUND, "未找到监控目标: $targetId")
                ApiResult.ok(
                    JSONObject().apply {
                        put("action", action)
                        put("inputName", inputName)
                        put("targetId", targetId)
                        put("result", res.toJson())
                        put("monitors", AppMonitorRegistry.buildAllSnapshotsJson())
                    },
                )
            }
            "test_warning_popup", "test_online_popup" -> {
                val kind =
                    if (action == "test_warning_popup") {
                        AppMonitorPopupKind.WARNING
                    } else {
                        AppMonitorPopupKind.ONLINE
                    }
                val res =
                    monitor.triggerTestPopup(targetId, kind)
                        ?: return ApiResult.error(Status.NOT_FOUND, "未找到监控目标: $targetId")
                ApiResult.ok(
                    JSONObject().apply {
                        put("action", action)
                        put("inputName", inputName)
                        put("targetId", targetId)
                        put("popupKind", kind.wireValue)
                        put("result", res.toJson())
                    },
                )
            }
            "clear_snooze" -> {
                val ok = monitor.clearSnooze(targetId)
                if (!ok) return ApiResult.error(Status.NOT_FOUND, "未找到监控目标: $targetId")
                ApiResult.ok(
                    JSONObject().apply {
                        put("action", action)
                        put("inputName", inputName)
                        put("targetId", targetId)
                        put("cleared", true)
                        put("monitors", AppMonitorRegistry.buildAllSnapshotsJson())
                    },
                )
            }
            else ->
                ApiResult.error(
                    Status.BAD_REQUEST,
                    "不支持的 action: $action（支持 recheck / test_warning_popup / test_online_popup / clear_snooze）",
                )
        }
    }

    // ── helpers ──

    private fun parseOptionalJson(body: String): JSONObject? {
        if (body.isBlank()) return JSONObject()
        return try {
            JSONObject(body)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseBoolFlag(raw: String?, defaultValue: Boolean): Boolean {
        if (raw.isNullOrBlank()) return defaultValue
        return when (raw.trim().lowercase()) {
            "1", "true", "yes", "on" -> true
            "0", "false", "no", "off" -> false
            else -> defaultValue
        }
    }
}
