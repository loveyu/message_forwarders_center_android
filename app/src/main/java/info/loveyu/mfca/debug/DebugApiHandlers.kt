package info.loveyu.mfca.debug

import android.app.AlarmManager
import android.content.Context
import android.os.PowerManager
import fi.iki.elonen.NanoHTTPD.Response.Status
import info.loveyu.mfca.BuildConfig
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.ui.component.ComponentStatus
import info.loveyu.mfca.ui.component.getAllComponentStatuses
import info.loveyu.mfca.util.LogLevel
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.Preferences
import info.loveyu.mfca.util.ScreenStateTracker
import info.loveyu.mfca.util.network.CellTowerInfo
import info.loveyu.mfca.util.network.CellTowerInspector
import info.loveyu.mfca.util.network.NetworkChecker
import org.json.JSONArray
import org.json.JSONObject

/**
 * 远程调试 API 可观测性处理器（状态、组件全景、网络条件、M2M 与增量日志）。
 *
 * 直接复用项目现有服务状态、ComponentStatusBuilder、LogManager 与 NetworkChecker，
 * 避免维护平行状态副本。
 */
internal class DebugApiHandlers(private val context: Context) {

    private val preferences = Preferences(context)

    // ── 状态与组件诊断 ──

    fun handleStatus(): ApiResult {
        val m2m = M2mManager.state.value
        val debugState = DebugApiManager.state.value
        val logs = LogManager.getLogSnapshot()
        val lastLogId = logs.lastOrNull()?.id ?: 0L

        val data =
            JSONObject().apply {
                put(
                    "app",
                    JSONObject().apply {
                        put("packageName", context.packageName)
                        put("versionName", BuildConfig.VERSION_NAME)
                        put("gitBranch", BuildConfig.GIT_BRANCH)
                        put("buildTime", BuildConfig.BUILD_TIME)
                        put("isDebug", BuildConfig.DEBUG)
                    },
                )
                put(
                    "service",
                    JSONObject().apply {
                        put("alive", ForwardService.isServiceAlive())
                        put("running", ForwardService.isRunning)
                        put("starting", ForwardService.isStarting)
                        put("receivingEnabled", ForwardService.isReceivingEnabled)
                        put("forwardingEnabled", ForwardService.isForwardingEnabled)
                        put("wakeLockEnabled", ForwardService.isWakeLockEnabled)
                        put("wifiLockEnabled", ForwardService.isWifiLockEnabled)
                        put("receivedCount", ForwardService.receivedCount)
                        put("forwardedCount", ForwardService.forwardedCount)
                        put("linkCount", ForwardService.linkCount)
                        put("inputCount", ForwardService.inputCount)
                        put("outputCount", ForwardService.outputCount)
                        put("hasConfig", ForwardService.currentConfig != null)
                        put("configUrl", info.loveyu.mfca.util.SensitiveRedactor.redactUrl(ForwardService.currentConfigUrl))
                    },
                )
                put(
                    "m2m",
                    JSONObject().apply {
                        put("hasVpnConfig", m2m.hasVpnConfig)
                        put("enabled", m2m.isEnabled)
                        put("runtimeStatus", m2m.runtimeStatus.name)
                        put("statusMessage", m2m.statusMessage)
                        put("activeCandidateName", m2m.activeCandidateName ?: JSONObject.NULL)
                        put("runningCandidateName", m2m.runningCandidateName ?: JSONObject.NULL)
                        put("activeVpnInternalPort", m2m.activeVpnInternalPort)
                        put("activeProxyPorts", JSONArray(m2m.activeProxyPorts))
                        if (m2m.portConflictReason != null) {
                            put("failedProxyPort", m2m.failedProxyPort ?: JSONObject.NULL)
                            put("portConflictReason", m2m.portConflictReason)
                            put("suggestedLocalPort", m2m.suggestedLocalPort ?: JSONObject.NULL)
                        }
                    },
                )
                put(
                    "runtime",
                    JSONObject().apply {
                        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                        put("logLevel", LogManager.getLogLevel().name)
                        put("lastLogId", lastLogId)
                        put("bufferedLogCount", logs.size)
                        put("screenOn", ScreenStateTracker.isScreenOn)
                        put("batteryOptimizationIgnored", pm?.isIgnoringBatteryOptimizations(context.packageName) == true)
                        put("exactAlarmAllowed", am?.canScheduleExactAlarms() == true)
                        put(
                            "currentActivity",
                            DebugScreenshotHelper.currentActivityName() ?: JSONObject.NULL,
                        )
                    },
                )
                put(
                    "debugApi",
                    JSONObject().apply {
                        put("port", debugState.port)
                        put("expiresAtMs", debugState.expiresAtMs)
                        put("remainingSec", debugState.remainingMs() / 1000L)
                        put("lanAddresses", JSONArray(debugState.lanAddresses))
                    },
                )
            }
        return ApiResult.ok(data)
    }

    fun handleComponents(query: Map<String, String>): ApiResult {
        val all = getAllComponentStatuses(context)
        val typeFilter =
            query["type"]
                ?.split(",")
                ?.map { it.trim().uppercase() }
                ?.filter { it.isNotEmpty() }
                ?.toSet()
        val enabledFilter = query["enabled"]?.toBooleanStrictOrNull()
        val runningFilter = query["running"]?.toBooleanStrictOrNull()
        val hasErrorFilter = query["hasError"]?.toBooleanStrictOrNull()
        val exactId = query["id"]?.trim()?.takeIf { it.isNotEmpty() }
        val keyword = query["q"]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val summaryOnly = query["summary"].equals("true", ignoreCase = true)

        val filtered =
            all.filter { item ->
                if (typeFilter != null && item.type.name !in typeFilter) return@filter false
                if (enabledFilter != null && item.isEnabled != enabledFilter) return@filter false
                if (runningFilter != null && item.isRunning != runningFilter) return@filter false
                if (hasErrorFilter != null && (!item.error.isNullOrBlank()) != hasErrorFilter) {
                    return@filter false
                }
                if (exactId != null && item.id != exactId && item.name != exactId) {
                    return@filter false
                }
                if (keyword != null) {
                    val hay =
                        "${item.id} ${item.name} ${item.details} ${item.error.orEmpty()} ${item.notEnabledReason.orEmpty()}"
                            .lowercase()
                    if (!hay.contains(keyword)) return@filter false
                }
                true
            }

        val byType = JSONObject()
        all.groupBy { it.type.name }.forEach { (typeName, items) ->
            byType.put(
                typeName,
                JSONObject().apply {
                    put("total", items.size)
                    put("enabled", items.count { it.isEnabled })
                    put("running", items.count { it.isRunning })
                    put("errors", items.count { !it.error.isNullOrBlank() })
                },
            )
        }

        val data =
            JSONObject().apply {
                put("total", all.size)
                put("matched", filtered.size)
                put("enabledCount", all.count { it.isEnabled })
                put("runningCount", all.count { it.isRunning })
                put("errorCount", all.count { !it.error.isNullOrBlank() })
                put("byType", byType)
                if (summaryOnly) {
                    val problemItems =
                        filtered.filter {
                            !it.error.isNullOrBlank() || (it.isEnabled && !it.isRunning)
                        }
                    put("problemItems", JSONArray(problemItems.map { it.toJson() }))
                } else {
                    put("items", JSONArray(filtered.map { it.toJson() }))
                    put("topology", buildComponentTopology(ForwardService.currentConfig).toJson())
                }
            }
        return ApiResult.ok(data)
    }

    fun handleNetwork(query: Map<String, String>): ApiResult {
        val forceRefresh = query["refresh"].equals("true", ignoreCase = true)
        val snapshot = NetworkChecker.getCurrentSnapshot(context, forceRefresh = forceRefresh)
        val whenCond = query["when"]?.takeIf { it.isNotBlank() }
        val denyCond = query["deny"]?.takeIf { it.isNotBlank() }

        val cellPermissionGranted = CellTowerInspector.hasLocationPermission(context)
        val cellTowers = CellTowerInspector.getRegisteredCellTowers(context)

        val data =
            JSONObject().apply {
                put("networkType", snapshot.networkType ?: JSONObject.NULL)
                put("ssid", snapshot.ssid ?: JSONObject.NULL)
                put("bssid", NetworkChecker.normalizeBssid(snapshot.bssid) ?: JSONObject.NULL)
                put("ipAddress", snapshot.ipAddress ?: JSONObject.NULL)
                put("allLocalIpv4", JSONArray(NetworkChecker.getAllLocalIpv4Addresses()))
                put("allLocalIpv6", JSONArray(NetworkChecker.getAllLocalIpv6Addresses()))
                put("cellPermissionGranted", cellPermissionGranted)
                put("cellTowers", JSONArray(cellTowers.map { it.toJson() }))
                put("screenOn", ScreenStateTracker.isScreenOn)
                if (whenCond != null || denyCond != null) {
                    // 入口已按 forceRefresh 刷新过一次快照，此处复用同一快照避免重复 5 次系统查询与快照撕裂
                    val eval =
                        NetworkChecker.getEnableReason(
                            context = context,
                            whenCondition = whenCond,
                            denyCondition = denyCond,
                            forceRefresh = false,
                        )
                    put(
                        "evaluation",
                        JSONObject().apply {
                            if (whenCond != null) put("when", whenCond)
                            if (denyCond != null) put("deny", denyCond)
                            put("enabled", eval.enabled)
                            put("reason", eval.reason ?: JSONObject.NULL)
                            put(
                                "detail",
                                NetworkChecker.getMatchedConditions(
                                    context,
                                    whenCond,
                                    denyCond,
                                    false,
                                ),
                            )
                        },
                    )
                }
            }
        return ApiResult.ok(data)
    }

    fun handleM2m(): ApiResult {
        val state = M2mManager.state.value
        val traffic =
            if (state.runtimeStatus == info.loveyu.mfca.m2m.models.M2mRuntimeStatus.running) {
                M2mManager.getFreshTrafficStats()
            } else {
                M2mManager.trafficStats.value
            }
        val candidates =
            JSONArray(
                state.candidates.map { c ->
                    JSONObject().apply {
                        put("name", c.config.name)
                        put("enabled", c.config.enabled)
                        put("priority", c.effectivePriority)
                        put("when", c.config.whenCondition ?: JSONObject.NULL)
                        put("deny", c.config.deny ?: JSONObject.NULL)
                        put("networkMatched", c.networkMatched)
                        put("matchReason", c.matchReason ?: JSONObject.NULL)
                        put("selected", c.isSelected)
                        put("available", c.isAvailable)
                        put("availabilityReason", c.availabilityReason ?: JSONObject.NULL)
                        put("accessControlMode", c.effectiveAccessControlMode.name)
                        put("packageCount", c.effectivePackages.size)
                        put("boundAppMatchProfile", c.boundAppMatchProfileName ?: JSONObject.NULL)
                        put("effectiveAppMatchProfile", c.effectiveAppMatchProfileName ?: JSONObject.NULL)
                        put("coreReady", c.coreState.isReady)
                        put("coreVersion", c.coreState.pluginVersion ?: JSONObject.NULL)
                        put("configCached", c.configCacheState.isCached)
                        put(
                            "configLastUpdatedMs",
                            c.configCacheState.lastUpdatedMs ?: JSONObject.NULL,
                        )
                    }
                },
            )
        val data =
            JSONObject().apply {
                put("hasVpnConfig", state.hasVpnConfig)
                put("enabled", state.isEnabled)
                put("runtimeStatus", state.runtimeStatus.name)
                put("statusMessage", state.statusMessage)
                put("activeCandidateName", state.activeCandidateName ?: JSONObject.NULL)
                put("runningCandidateName", state.runningCandidateName ?: JSONObject.NULL)
                put("activeRuleMode", state.activeRuleMode?.name ?: JSONObject.NULL)
                put("configuredRuleMode", state.configuredRuleMode?.name ?: JSONObject.NULL)
                put("activeLogLevel", state.activeLogLevel?.name ?: JSONObject.NULL)
                put("activeAccessControlMode", state.activeAccessControlMode?.name ?: JSONObject.NULL)
                put("activeAccessControlPackageCount", state.activeAccessControlPackageCount)
                put("activeAppMatchProfileName", state.activeAppMatchProfileName ?: JSONObject.NULL)
                put("activeAppMatchProfileBound", state.activeAppMatchProfileBound)
                put("selectedAppMatchProfileName", state.selectedAppMatchProfileName ?: JSONObject.NULL)
                put(
                    "appMatchProfiles",
                    JSONArray().apply {
                        state.appMatchProfiles.forEach { p ->
                            put(
                                JSONObject().apply {
                                    put("name", p.name)
                                    put("mode", p.mode.name)
                                    put("packageCount", p.packages.size)
                                    put("overridden", p.isOverridden)
                                    put("selected", p.isSelected)
                                },
                            )
                        }
                    },
                )
                put("appLogLevel", LogManager.getLogLevel().name)
                put("isRuntimeOutOfSync", state.isRuntimeOutOfSync)
                put("needsRestart", state.needsRestart)
                put("restartReason", state.restartReason ?: JSONObject.NULL)
                put("switchMode", state.switchMode.name)
                put("manualCandidateName", state.manualCandidateName ?: JSONObject.NULL)
                put("pendingSwitchCandidateName", state.pendingSwitchCandidateName ?: JSONObject.NULL)
                put("lastSwitchReason", state.lastSwitchReason ?: JSONObject.NULL)
                put("lastSwitchAtMs", state.lastSwitchAtMs ?: JSONObject.NULL)
                put("currentNetworkSummary", state.currentNetworkSummary)
                put("coreReady", state.coreState.isReady)
                put("coreVersion", state.coreState.pluginVersion ?: JSONObject.NULL)
                put("dns", DebugApiM2mRuntimeHandlers.buildEffectiveDnsJson(state.effectiveDns, state.isDnsOutOfSync))
                if (traffic != null) {
                    put(
                        "traffic",
                        JSONObject().apply {
                            put("totalRxBytes", traffic.totalRxBytes)
                            put("totalTxBytes", traffic.totalTxBytes)
                            put("rxSpeed", traffic.rxSpeed)
                            put("txSpeed", traffic.txSpeed)
                        },
                    )
                }
                put("candidates", candidates)
            }
        return ApiResult.ok(data)
    }

    // ── 日志查询与等级切换 ──

    fun handleLogs(query: Map<String, String>): ApiResult {
        val allLogs = LogManager.getLogSnapshot()
        val sinceId = query["sinceId"]?.toLongOrNull() ?: 0L
        val minLevel =
            query["level"]?.trim()?.uppercase()?.let { name ->
                LogLevel.entries.firstOrNull { it.name == name }
            }
        val tags =
            query["tag"]
                ?.split(",")
                ?.map { it.trim().uppercase() }
                ?.filter { it.isNotEmpty() }
                ?.toSet()
        val keyword = query["q"]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val limit = (query["limit"]?.toIntOrNull() ?: 200).coerceIn(1, 1000)

        val matched =
            allLogs.filter { entry ->
                if (entry.id <= sinceId) return@filter false
                if (minLevel != null && entry.level.androidPriority < minLevel.androidPriority) {
                    return@filter false
                }
                if (tags != null && entry.tag.uppercase() !in tags) return@filter false
                if (keyword != null) {
                    val hay =
                        "${entry.tag} ${entry.message} ${entry.contextJson.orEmpty()}".lowercase()
                    if (!hay.contains(keyword)) return@filter false
                }
                true
            }

        val page = if (matched.size > limit) matched.takeLast(limit) else matched
        val items =
            JSONArray(
                page.map { entry ->
                    JSONObject().apply {
                        put("id", entry.id)
                        put("timestamp", entry.timestamp)
                        put("level", entry.level.name)
                        put("tag", entry.tag)
                        put("message", entry.message)
                        if (entry.contextJson != null) put("context", entry.contextJson)
                    }
                },
            )

        val data =
            JSONObject().apply {
                put("logLevel", LogManager.getLogLevel().name)
                put("totalBuffered", allLogs.size)
                put("lastLogId", allLogs.lastOrNull()?.id ?: 0L)
                put("matchedCount", matched.size)
                put("count", page.size)
                put("truncated", matched.size > limit)
                put("items", items)
            }
        return ApiResult.ok(data)
    }

    fun handleSetLogLevel(query: Map<String, String>, body: String): ApiResult {
        val requested =
            query["level"]?.takeIf { it.isNotBlank() }
                ?: parseJsonObjectOrNull(body)?.optString("level")?.takeIf { it.isNotBlank() }
                ?: return ApiResult.error(Status.BAD_REQUEST, "缺少参数 level (DEBUG/INFO/WARN/ERROR)")
        val level =
            LogLevel.entries.firstOrNull { it.name.equals(requested.trim(), ignoreCase = true) }
                ?: return ApiResult.error(Status.BAD_REQUEST, "不支持的日志等级: $requested")
        LogManager.setLogLevel(level, preferences)
        LogManager.appendLog(LogLevel.INFO, "DEBUG_API", "通过调试 API 切换日志等级为 ${level.name}")
        return ApiResult.ok(JSONObject().put("logLevel", level.name))
    }
}

// ── 共享序列化与解析辅助 ──

internal fun parseJsonObjectOrNull(text: String): JSONObject? {
    if (text.isBlank()) return null
    return try {
        JSONObject(text)
    } catch (_: Exception) {
        null
    }
}

internal fun ComponentStatus.toJson(): JSONObject =
    JSONObject().apply {
        put("id", id)
        put("name", name)
        put("type", type.name)
        put("enabled", isEnabled)
        put("running", isRunning)
        if (notEnabledReason != null) put("notEnabledReason", notEnabledReason)
        if (details.isNotBlank()) put("details", details)
        if (error != null) put("error", error)
        if (copyableLinks.isNotEmpty()) put("copyableLinks", JSONArray(copyableLinks))
        if (upstreamLinks.isNotEmpty()) {
            put(
                "upstreamLinks",
                JSONArray(
                    upstreamLinks.map { link ->
                        JSONObject().apply {
                            put("linkId", link.linkId)
                            put("connected", link.isConnected)
                            put("networkEnabled", link.isNetworkEnabled)
                            put("type", link.typeLabel)
                        }
                    },
                ),
            )
        }
    }

internal fun CellTowerInfo.toJson(): JSONObject =
    JSONObject().apply {
        put("type", type)
        put("id", id)
        put("cellId", cellId)
        put("tacOrLac", tacOrLac ?: JSONObject.NULL)
        put("pciOrPsc", pciOrPsc ?: JSONObject.NULL)
        put("dbm", dbm ?: JSONObject.NULL)
        put("operatorName", operatorName ?: JSONObject.NULL)
        put("mcc", mcc ?: JSONObject.NULL)
        put("mnc", mnc ?: JSONObject.NULL)
        put("registered", registered)
    }
