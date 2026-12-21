package info.loveyu.mfca.debug

import android.content.Context
import android.content.Intent
import android.net.VpnService
import androidx.core.content.ContextCompat
import fi.iki.elonen.NanoHTTPD.Response.Status
import info.loveyu.mfca.config.ConfigLoadException
import info.loveyu.mfca.config.ConfigLoader
import info.loveyu.mfca.config.models.M2mAccessControlMode
import info.loveyu.mfca.config.models.AppConfig
import info.loveyu.mfca.config.schema.AppConfigSchema
import info.loveyu.mfca.config.schema.SchemaError
import info.loveyu.mfca.config.schema.SchemaProcessor
import info.loveyu.mfca.config.schema.SchemaValidationException
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.service.MfcaM2mService
import info.loveyu.mfca.pipeline.core.RuleEngine
import info.loveyu.mfca.pipeline.core.traceMessage
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.ui.component.getAllComponentStatuses
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.Preferences
import info.loveyu.mfca.util.cache.IconCacheManager
import info.loveyu.mfca.util.config.ConfigBackupManager
import info.loveyu.mfca.util.network.NetworkChecker
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings

/**
 * 远程调试 API 控制面处理器（配置校验与热加载、服务控制动作、消息注入与规则管道追踪）。
 */
internal class DebugApiControlHandlers(private val context: Context) {

    private val preferences = Preferences(context)
    private val loadSettings = LoadSettings.builder().build()

    // ── 配置校验与热加载 ──

    fun handleGetConfig(): ApiResult {
        val savedYaml = preferences.loadFullConfig()
        val data =
            JSONObject().apply {
                put("hasConfig", !savedYaml.isNullOrBlank())
                put("configUrl", ForwardService.currentConfigUrl)
                put("yaml", savedYaml ?: "")
            }
        return ApiResult.ok(data)
    }

    fun handleValidateConfig(body: String): ApiResult {
        val yamlText = extractYamlPayload(body).yaml
        if (yamlText.isBlank()) {
            return ApiResult.error(Status.BAD_REQUEST, "请求体缺少 YAML 配置内容")
        }
        val validation = validateYamlDetailed(yamlText)
        return ApiResult.ok(validation.toJson())
    }

    fun handleApplyConfig(query: Map<String, String>, body: String): ApiResult {
        val payload = extractYamlPayload(body)
        val yamlText = payload.yaml
        if (yamlText.isBlank()) {
            return ApiResult.error(Status.BAD_REQUEST, "请求体缺少 YAML 配置内容")
        }
        val persist = query["persist"]?.toBooleanStrictOrNull() ?: payload.persist ?: false
        val configUrl = query["configUrl"]?.takeIf { it.isNotBlank() } ?: payload.configUrl

        val validation = validateYamlDetailed(yamlText)
        val parsedConfig = validation.config
        if (!validation.valid || parsedConfig == null) {
            return ApiResult.error(Status.BAD_REQUEST, "配置校验失败", validation.toJson())
        }

        val startNs = System.nanoTime()
        val service =
            ensureForwardServiceAlive()
                ?: return ApiResult.error(
                    Status.INTERNAL_ERROR,
                    "无法启动 ForwardService（请确认应用前台服务权限正常）",
                )
        val applyError = service.applyConfigAndAwait(parsedConfig)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        val persisted = applyError == null && persist
        if (applyError == null) {
            if (persist) {
                preferences.saveFullConfig(yamlText)
                if (!configUrl.isNullOrBlank()) {
                    preferences.configFilePath = configUrl
                }
            }
            if (!configUrl.isNullOrBlank()) {
                ForwardService.currentConfigUrl = configUrl
            }
        }

        val components = getAllComponentStatuses(context)
        val errorComponents = components.filter { !it.error.isNullOrBlank() }

        val data =
            JSONObject().apply {
                put("applied", applyError == null)
                if (applyError != null) put("applyError", applyError)
                put("persisted", persisted)
                put("isRunning", ForwardService.isRunning)
                put("elapsedMs", elapsedMs)
                put("warnings", JSONArray(validation.warnings))
                put("componentTotal", components.size)
                put("componentRunning", components.count { it.isRunning })
                put("componentErrors", JSONArray(errorComponents.map { it.toJson() }))
            }
        return if (applyError == null) {
            ApiResult.ok(data)
        } else {
            ApiResult.error(Status.INTERNAL_ERROR, "应用配置失败: $applyError", data)
        }
    }

    // ── 服务控制动作 ──

    fun handleAction(query: Map<String, String>, body: String): ApiResult {
        val json = parseJsonObjectOrNull(body)
        val action =
            query["action"]?.takeIf { it.isNotBlank() }
                ?: json?.optString("action")?.takeIf { it.isNotBlank() }
                ?: return ApiResult.error(Status.BAD_REQUEST, "缺少参数 action")

        val extra = JSONObject()
        when (action) {
            "start" -> sendServiceAction(ForwardService.ACTION_START)
            "stop" -> sendServiceAction(ForwardService.ACTION_STOP)
            "reload" -> {
                val savedYaml = preferences.loadFullConfig()
                if (savedYaml.isNullOrBlank()) {
                    return ApiResult.error(Status.BAD_REQUEST, "本地无已保存配置，无法 reload")
                }
                return handleApplyConfig(mapOf("persist" to "false"), savedYaml)
            }
            "tick" -> ForwardService.triggerTick()
            "toggleReceive" -> sendServiceAction(ForwardService.ACTION_TOGGLE_RECEIVE)
            "toggleForward" -> sendServiceAction(ForwardService.ACTION_TOGGLE_FORWARD)
            "toggleWakeLock" -> sendServiceAction(ForwardService.ACTION_TOGGLE_WAKELOCK)
            "toggleWifiLock" -> sendServiceAction(ForwardService.ACTION_TOGGLE_WIFILOCK)
            "clearLogs" -> LogManager.clearLogs()
            "clearAllLogs" -> LogManager.clearAllLogs(context)
            "clearIconCache" -> {
                IconCacheManager.getInstance(context).clearAll()
                ForwardService.clearIconCaches()
            }
            "clearBackups" -> {
                val ok = ConfigBackupManager.clearAllBackups(context)
                extra.put("cleared", ok)
            }
            "refreshNetwork" -> NetworkChecker.refreshCache(context)
            "refreshPluginConfigs" -> {
                val kind =
                    (query["kind"]?.takeIf { it.isNotBlank() }
                        ?: json?.optString("kind")?.takeIf { it.isNotBlank() })
                        ?.lowercase()
                if (kind != null && kind != "input" && kind != "output") {
                    return ApiResult.error(Status.BAD_REQUEST, "kind 仅支持 input 或 output")
                }
                val slot =
                    query["slot"]?.toIntOrNull()
                        ?: json?.takeIf { it.has("slot") && !it.isNull("slot") }?.optInt("slot", -1)
                if (slot != null && slot !in 0..9) {
                    return ApiResult.error(Status.BAD_REQUEST, "slot 必须在 0..9 之间")
                }
                val result = DebugApiPluginHandlers(context).refreshPluginConfigs(kind, slot)
                result.keys().forEach { k -> extra.put(k, result.get(k)) }
            }
            "extendDebugApi" -> {
                val minutes =
                    query["minutes"]?.toIntOrNull()
                        ?: json?.takeIf { it.has("minutes") }?.optInt("minutes", -1)
                        ?: 60
                if (minutes !in 1..(24 * 60)) {
                    return ApiResult.error(Status.BAD_REQUEST, "minutes 必须在 1..1440 之间")
                }
                val updated = DebugApiManager.extend(minutes * 60_000L)
                extra.put("minutes", minutes)
                extra.put("expiresAtMs", updated.expiresAtMs)
                extra.put("remainingSec", updated.remainingMs() / 1000L)
            }
            "disableDebugApi" -> {
                DebugApiManager.disableAsync(reason = "api_request")
                extra.put("closing", true)
            }
            "m2mStart" -> {
                handleM2mStartOrRestart(query, json, restart = false, extra = extra)?.let {
                    return it
                }
            }
            "m2mRestart" -> {
                handleM2mStartOrRestart(query, json, restart = true, extra = extra)?.let {
                    return it
                }
            }
            "m2mStop" -> {
                M2mManager.setEnabled(false)
                // 使用 stopService 避免 Android 8+ 后台/未启动时 startService 抛 IllegalStateException
                context.stopService(Intent(context, MfcaM2mService::class.java))
                putM2mSnapshot(extra)
            }
            "m2mSetAuto" -> {
                M2mManager.switchToAutoMode()
                if (M2mManager.state.value.isEnabled) {
                    MfcaM2mService.sync(context)
                }
                putM2mSnapshot(extra)
            }
            "m2mBatchDownload" -> {
                putBatchResults(extra, M2mManager.downloadAllConfigs(context))
                putM2mSnapshot(extra)
            }
            "m2mBatchValidate" -> {
                putBatchResults(extra, M2mManager.validateAllCachedConfigs(context))
                putM2mSnapshot(extra)
            }
            "m2mBatchTest" -> {
                putBatchResults(extra, M2mManager.testAllConfigUrls(context))
                putM2mSnapshot(extra)
            }
            else -> return ApiResult.error(Status.BAD_REQUEST, "未知 action: $action")
        }

        val data =
            JSONObject().apply {
                put("action", action)
                put("serviceAlive", ForwardService.isServiceAlive())
                put("serviceRunning", ForwardService.isRunning)
                extra.keys().forEach { key -> put(key, extra.get(key)) }
            }
        return ApiResult.ok(data)
    }

    // ── 消息注入与规则管道追踪 ──

    fun handleInject(body: String): ApiResult {
        val json =
            parseJsonObjectOrNull(body)
                ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是 JSON 对象")

        val source = json.optString("source", "").trim()
        val ruleName = json.optString("ruleName", "").trim().takeIf { it.isNotEmpty() }
        if (source.isEmpty() && ruleName == null) {
            return ApiResult.error(Status.BAD_REQUEST, "缺少 source 或 ruleName 参数")
        }

        val dryRun = json.optBoolean("dryRun", true)
        val executeCalls = json.optBoolean("executeCalls", false)
        val inlineYaml = json.optString("yaml", "").takeIf { it.isNotBlank() }

        val dataBytes: ByteArray =
            if (json.has("dataBase64") && !json.isNull("dataBase64")) {
                try {
                    Base64.getDecoder().decode(json.getString("dataBase64"))
                } catch (e: Exception) {
                    return ApiResult.error(Status.BAD_REQUEST, "dataBase64 解码失败: ${e.message}")
                }
            } else {
                json.optString("data", "").toByteArray(Charsets.UTF_8)
            }

        val headers = linkedMapOf<String, String>()
        json.optJSONObject("headers")?.let { hdrObj ->
            hdrObj.keys().forEach { key -> headers[key] = hdrObj.optString(key, "") }
        }
        headers.putIfAbsent("X-ReceivedAt", System.currentTimeMillis().toString())

        val message = InputMessage(source = source, data = dataBytes, headers = headers)

        if (inlineYaml != null) {
            // 传入临时 YAML 时强制 dryRun，仅用于规则演练，不触发现网输出
            val parsedConfig =
                try {
                    ConfigLoader.loadConfig(inlineYaml)
                } catch (e: Exception) {
                    return ApiResult.error(Status.BAD_REQUEST, "临时 YAML 解析失败: ${e.message}")
                }
            val tempEngine = RuleEngine(parsedConfig, context)
            return try {
                val trace =
                    tempEngine.traceMessage(
                        inputMessage = message,
                        dryRun = true,
                        executeCalls = executeCalls,
                        targetRuleName = ruleName,
                    )
                ApiResult.ok(trace.toJson().put("temporaryConfig", true))
            } finally {
                tempEngine.shutdown()
            }
        }

        val liveEngine =
            ForwardService.serviceInstance?.ruleEngineRef
                ?: return ApiResult.error(
                    Status.CONFLICT,
                    "ForwardService 未运行或 RuleEngine 未初始化（也可传入 yaml 字段进行离线演练）",
                )

        // 若目标输入源挂载了前置 Input SO 插件，注入演练同样经过插件链路，便于端到端验证
        val pluginDispatcher =
            if (source.isNotEmpty()) {
                info.loveyu.mfca.input.InputManager.getInputPluginDispatcherForSource(source)
            } else {
                null
            }
        val effectiveMessage =
            if (pluginDispatcher != null) {
                pluginDispatcher.interceptFront(message)
                    ?: return ApiResult.ok(
                        JSONObject().apply {
                            put("temporaryConfig", false)
                            put("source", source)
                            put("dryRun", dryRun)
                            put("executeCalls", executeCalls)
                            put("elapsedMs", 0L)
                            put("droppedByInputPlugin", true)
                            put("matchedRuleCount", 0)
                            put("rules", JSONArray())
                        },
                    )
            } else {
                message
            }

        val trace =
            liveEngine.traceMessage(
                inputMessage = effectiveMessage,
                dryRun = dryRun,
                executeCalls = executeCalls,
                targetRuleName = ruleName,
            )
        val resultJson = trace.toJson().put("temporaryConfig", false)
        if (pluginDispatcher != null) {
            resultJson.put("inputPluginApplied", true)
            resultJson.put("afterInputPluginData", String(effectiveMessage.data, Charsets.UTF_8))
        }
        return ApiResult.ok(resultJson)
    }

    // ── 辅助方法 ──

    private fun handleM2mStartOrRestart(
        query: Map<String, String>,
        json: JSONObject?,
        restart: Boolean,
        extra: JSONObject,
    ): ApiResult? {
        val state = M2mManager.state.value
        if (!state.hasVpnConfig) {
            return ApiResult.error(Status.BAD_REQUEST, "当前配置未包含 M2M / VPN 配置，无法启动")
        }
        val candidate =
            query["candidate"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: json?.optString("candidate")?.trim()?.takeIf { it.isNotEmpty() }
        if (candidate != null) {
            if (state.candidates.none { it.config.name == candidate }) {
                return ApiResult.error(Status.BAD_REQUEST, "未找到 M2M 候选配置: $candidate")
            }
            val selectResult = M2mManager.selectManualCandidate(candidate)
            if (selectResult.isFailure) {
                return ApiResult.error(
                    Status.CONFLICT,
                    selectResult.exceptionOrNull()?.message ?: "候选在当前环境不可用",
                )
            }
        }
        // 非纯代理模式下未授予系统 VPN 权限时直接返回 409，避免前台服务静默失败
        val isProxyOnly = M2mManager.state.value.activeAccessControlMode == M2mAccessControlMode.proxyOnly
        if (!isProxyOnly && VpnService.prepare(context) != null) {
            return ApiResult.error(
                Status.CONFLICT,
                "尚未授予系统 VPN 权限，请先在手机 App 内手动开启一次并允许授权",
            )
        }
        if (restart && M2mManager.state.value.isEnabled) {
            MfcaM2mService.sync(context, forceRestart = true)
        } else {
            ContextCompat.startForegroundService(context, MfcaM2mService.enableIntent(context))
        }
        extra.put("dispatched", true)
        putM2mSnapshot(extra)
        return null
    }

    private fun putBatchResults(target: JSONObject, results: List<M2mManager.M2mBatchResult>) {
        val arr = JSONArray()
        results.forEach { item ->
            arr.put(
                JSONObject().apply {
                    put("name", item.name)
                    put("success", item.success)
                    put("message", item.message)
                },
            )
        }
        val okCount = results.count { it.success }
        target.put("results", arr)
        target.put(
            "summary",
            JSONObject().apply {
                put("total", results.size)
                put("succeeded", okCount)
                put("failed", results.size - okCount)
            },
        )
    }

    private fun putM2mSnapshot(target: JSONObject) {
        val state = M2mManager.state.value
        target.put(
            "m2m",
            JSONObject().apply {
                put("hasVpnConfig", state.hasVpnConfig)
                put("enabled", state.isEnabled)
                put("runtimeStatus", state.runtimeStatus.name)
                put("statusMessage", state.statusMessage)
                put("activeCandidateName", state.activeCandidateName ?: JSONObject.NULL)
                put("runningCandidateName", state.runningCandidateName ?: JSONObject.NULL)
                put("switchMode", state.switchMode.name)
                put("manualCandidateName", state.manualCandidateName ?: JSONObject.NULL)
                put("pendingSwitchCandidateName", state.pendingSwitchCandidateName ?: JSONObject.NULL)
                put("lastSwitchReason", state.lastSwitchReason ?: JSONObject.NULL)
            },
        )
    }

    internal fun sendServiceAction(serviceAction: String) {
        val intent = Intent(context, ForwardService::class.java).apply { action = serviceAction }
        if (serviceAction == ForwardService.ACTION_STOP) {
            context.startService(intent)
        } else {
            context.startForegroundService(intent)
        }
    }

    private fun ensureForwardServiceAlive(timeoutMs: Long = 3_000L): ForwardService? {
        ForwardService.serviceInstance?.let { return it }
        try {
            val intent =
                Intent(context, ForwardService::class.java).apply {
                    action = ForwardService.ACTION_INIT
                }
            context.startForegroundService(intent)
        } catch (e: Exception) {
            LogManager.logWarn("DEBUG_API", "启动 ForwardService 失败: ${e.message}")
            return null
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            ForwardService.serviceInstance?.let { return it }
            Thread.sleep(50L)
        }
        return ForwardService.serviceInstance
    }

    private data class YamlPayload(
        val yaml: String,
        val persist: Boolean? = null,
        val configUrl: String? = null,
    )

    private fun extractYamlPayload(body: String): YamlPayload {
        val trimmed = body.trim()
        if (trimmed.startsWith("{")) {
            val json = parseJsonObjectOrNull(trimmed)
            if (json != null && json.has("yaml")) {
                return YamlPayload(
                    yaml = json.optString("yaml", ""),
                    persist = if (json.has("persist")) json.optBoolean("persist") else null,
                    configUrl = json.optString("configUrl", "").takeIf { it.isNotBlank() },
                )
            }
        }
        return YamlPayload(yaml = body)
    }

    internal data class ValidationReport(
        val valid: Boolean,
        val errors: List<String>,
        val warnings: List<String>,
        val config: AppConfig? = null,
    ) {
        fun toJson(): JSONObject =
            JSONObject().apply {
                put("valid", valid)
                put("errors", JSONArray(errors))
                put("warnings", JSONArray(warnings))
                config?.let { cfg ->
                    put(
                        "summary",
                        JSONObject().apply {
                            put("version", cfg.version)
                            put("links", cfg.links.size)
                            put("httpInputs", cfg.inputs.http.size)
                            put("linkInputs", cfg.inputs.link.size)
                            put("udp2rawInputs", cfg.inputs.udp2raw.size)
                            put("m2mInputs", cfg.inputs.m2m.size)
                            put("memoryQueues", cfg.queues.memory.size)
                            put("sqliteQueues", cfg.queues.sqlite.size)
                            put("httpOutputs", cfg.outputs.http.size)
                            put("linkOutputs", cfg.outputs.link.size)
                            put("internalOutputs", cfg.outputs.internal.size)
                            put("calls", cfg.calls.size)
                            put("rules", cfg.rules.size)
                            put("scripts", cfg.scripts.size)
                        },
                    )
                }
            }
    }

    internal fun validateYamlDetailed(yamlText: String): ValidationReport {
        val warnings = mutableListOf<String>()
        val rawMap =
            try {
                @Suppress("UNCHECKED_CAST")
                Load(loadSettings).loadFromString(yamlText) as? Map<String, Any>
                    ?: return ValidationReport(
                        valid = false,
                        errors = listOf("YAML 根节点必须是对象映射"),
                        warnings = emptyList(),
                    )
            } catch (e: Exception) {
                return ValidationReport(
                    valid = false,
                    errors = listOf("YAML 语法错误: ${e.message}"),
                    warnings = emptyList(),
                )
            }

        try {
            SchemaProcessor.process(AppConfigSchema.schema, rawMap) { warning: SchemaError ->
                warnings.add(warning.toString())
            }
        } catch (e: SchemaValidationException) {
            return ValidationReport(
                valid = false,
                errors = e.errors.map { it.toString() },
                warnings = warnings,
            )
        }

        return try {
            val config = ConfigLoader.loadConfig(yamlText)
            ValidationReport(valid = true, errors = emptyList(), warnings = warnings, config = config)
        } catch (e: ConfigLoadException) {
            ValidationReport(
                valid = false,
                errors = listOf(e.message ?: "配置解析失败"),
                warnings = warnings,
            )
        } catch (e: Exception) {
            ValidationReport(
                valid = false,
                errors = listOf(e.message ?: e::class.java.simpleName),
                warnings = warnings,
            )
        }
    }
}
