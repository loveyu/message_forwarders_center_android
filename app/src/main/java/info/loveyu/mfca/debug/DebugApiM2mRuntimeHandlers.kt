package info.loveyu.mfca.debug

import android.content.Context
import fi.iki.elonen.NanoHTTPD.Response.Status
import info.loveyu.mfca.m2m.config.M2mConfigCacheManager
import info.loveyu.mfca.m2m.config.M2mProfileManager
import info.loveyu.mfca.m2m.config.M2mRuntimeApiClient
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mEffectiveDnsConfig
import info.loveyu.mfca.m2m.models.M2mLogLevel
import info.loveyu.mfca.m2m.models.M2mProviderType
import info.loveyu.mfca.m2m.models.M2mProxyInfo
import info.loveyu.mfca.util.SensitiveRedactor
import org.json.JSONArray
import org.json.JSONObject

/**
 * 远程调试 API：m2m 运行时代理节点、策略组、Provider 明细与活跃连接处理器。
 */
internal class DebugApiM2mRuntimeHandlers(private val context: Context) {
    private fun ensureApiReady(): ApiResult? =
        if (!M2mManager.isApiReady()) {
            ApiResult.error(Status.CONFLICT, "m2m 核心未运行或本地 API 尚未就绪")
        } else {
            null
        }

    private fun parseJsonBody(body: String): JSONObject? =
        runCatching { if (body.isBlank()) JSONObject() else JSONObject(body) }.getOrNull()

    private fun proxyToJson(p: M2mProxyInfo): JSONObject =
        JSONObject().apply {
            put("name", p.name)
            put("type", p.type)
            put("alive", p.alive)
            put("now", p.now)
            put("all", JSONArray(p.all))
            put("udp", p.udp)
            put("isGroup", p.isGroup)
            put("isSelectable", p.isSelectable)
            put("lastDelay", p.lastDelay ?: JSONObject.NULL)
            put(
                "history",
                JSONArray().apply {
                    p.history.forEach { h ->
                        put(
                            JSONObject().apply {
                                put("time", h.time)
                                put("delay", h.delay)
                            },
                        )
                    }
                },
            )
        }

    // ── Proxies ──

    fun handleGetProxies(): ApiResult {
        ensureApiReady()?.let { return it }
        val list =
            M2mManager.fetchProxies().getOrElse { e ->
                return ApiResult.error(Status.INTERNAL_ERROR, e.message ?: "读取代理列表失败")
            }
        val groups = list.filter { it.isGroup }
        val nodes = list.filterNot { it.isGroup }
        val data =
            JSONObject().apply {
                put("apiReady", true)
                put("groups", JSONArray(groups.map(::proxyToJson)))
                put("nodes", JSONArray(nodes.map(::proxyToJson)))
            }
        return ApiResult.ok(data)
    }

    fun handleSelectProxy(body: String): ApiResult {
        ensureApiReady()?.let { return it }
        val json = parseJsonBody(body) ?: return ApiResult.error(Status.BAD_REQUEST, "JSON 格式无效")
        val group = json.optString("group", "").trim()
        val name = json.optString("name", "").trim()
        if (group.isEmpty() || name.isEmpty()) {
            return ApiResult.error(Status.BAD_REQUEST, "group 与 name 参数不能为空")
        }
        M2mManager.selectProxy(group, name).getOrElse { e ->
            return ApiResult.error(Status.INTERNAL_ERROR, e.message ?: "切换节点失败")
        }
        return ApiResult.ok(
            JSONObject().apply {
                put("group", group)
                put("name", name)
            },
        )
    }

    fun handleTestProxyDelay(body: String): ApiResult {
        ensureApiReady()?.let { return it }
        val json = parseJsonBody(body) ?: return ApiResult.error(Status.BAD_REQUEST, "JSON 格式无效")
        val name = json.optString("name", "").trim()
        if (name.isEmpty()) {
            return ApiResult.error(Status.BAD_REQUEST, "name 参数不能为空")
        }
        val url =
            json.optString("url", "").trim().ifEmpty { M2mRuntimeApiClient.DEFAULT_DELAY_TEST_URL }
        val timeoutMs =
            json.optInt("timeoutMs", M2mRuntimeApiClient.DEFAULT_DELAY_TIMEOUT_MS)
                .coerceIn(1000, 15000)
        val delay =
            M2mManager.testProxyDelay(name, url, timeoutMs).getOrElse { e ->
                return ApiResult.error(Status.INTERNAL_ERROR, e.message ?: "测速失败")
            }
        return ApiResult.ok(
            JSONObject().apply {
                put("name", name)
                put("delay", delay)
            },
        )
    }

    // ── Providers ──

    fun handleGetProviders(): ApiResult {
        ensureApiReady()?.let { return it }
        val list =
            M2mManager.fetchProviderDetails().getOrElse { e ->
                return ApiResult.error(Status.INTERNAL_ERROR, e.message ?: "读取 Provider 失败")
            }
        val items =
            JSONArray(
                list.map { p ->
                    JSONObject().apply {
                        put("name", p.name)
                        put("type", p.type.name)
                        put("vehicleType", p.vehicleType.name)
                        put("updatedAt", p.updatedAt)
                        put("proxyCount", p.proxyCount)
                        put("ruleCount", p.ruleCount)
                        put("subscriptionUrl", info.loveyu.mfca.util.SensitiveRedactor.redactUrl(p.subscriptionUrl))
                        put(
                            "subscriptionInfo",
                            p.subscriptionInfo?.let { s ->
                                JSONObject().apply {
                                    put("upload", s.upload)
                                    put("download", s.download)
                                    put("total", s.total)
                                    put("expire", s.expire)
                                }
                            } ?: JSONObject.NULL,
                        )
                        put("proxies", JSONArray(p.proxies.map(::proxyToJson)))
                    }
                },
            )
        return ApiResult.ok(
            JSONObject().apply {
                put("apiReady", true)
                put("providers", items)
            },
        )
    }

    fun handleUpdateProvider(body: String): ApiResult {
        ensureApiReady()?.let { return it }
        val json = parseJsonBody(body) ?: return ApiResult.error(Status.BAD_REQUEST, "JSON 格式无效")
        val name = json.optString("name", "").trim()
        val typeRaw = json.optString("type", "Proxy").trim()
        if (name.isEmpty()) {
            return ApiResult.error(Status.BAD_REQUEST, "name 参数不能为空")
        }
        val type =
            if (typeRaw.equals("Rule", ignoreCase = true)) M2mProviderType.Rule
            else M2mProviderType.Proxy
        M2mManager.updateProvider(name, type).getOrElse { e ->
            return ApiResult.error(Status.INTERNAL_ERROR, e.message ?: "更新 Provider 失败")
        }
        return ApiResult.ok(
            JSONObject().apply {
                put("name", name)
                put("type", type.name)
            },
        )
    }

    fun handleHealthcheckProvider(body: String): ApiResult {
        ensureApiReady()?.let { return it }
        val json = parseJsonBody(body) ?: return ApiResult.error(Status.BAD_REQUEST, "JSON 格式无效")
        val name = json.optString("name", "").trim()
        if (name.isEmpty()) {
            return ApiResult.error(Status.BAD_REQUEST, "name 参数不能为空")
        }
        M2mManager.healthcheckProvider(name).getOrElse { e ->
            return ApiResult.error(Status.INTERNAL_ERROR, e.message ?: "Provider 测速失败")
        }
        return ApiResult.ok(JSONObject().put("name", name))
    }

    // ── Connections ──

    fun handleGetConnections(): ApiResult {
        ensureApiReady()?.let { return it }
        val snapshot =
            M2mManager.fetchConnections().getOrElse { e ->
                return ApiResult.error(Status.INTERNAL_ERROR, e.message ?: "读取连接列表失败")
            }
        val data =
            JSONObject().apply {
                put("apiReady", true)
                put("downloadTotal", snapshot.downloadTotal)
                put("uploadTotal", snapshot.uploadTotal)
                put("memory", snapshot.memory)
                put(
                    "connections",
                    JSONArray(
                        snapshot.connections.map { c ->
                            JSONObject().apply {
                                put("id", c.id)
                                put("host", c.host)
                                put("destinationIp", c.destinationIp)
                                put("destinationPort", c.destinationPort)
                                put("sourceIp", c.sourceIp)
                                put("sourcePort", c.sourcePort)
                                put("network", c.network)
                                put("type", c.type)
                                put("rule", c.rule)
                                put("rulePayload", c.rulePayload)
                                put("chains", JSONArray(c.chains))
                                put("upload", c.upload)
                                put("download", c.download)
                                put("start", c.start)
                                put("process", c.process)
                            }
                        },
                    ),
                )
            }
        return ApiResult.ok(data)
    }

    fun handleCloseConnections(body: String): ApiResult {
        ensureApiReady()?.let { return it }
        val json = parseJsonBody(body) ?: return ApiResult.error(Status.BAD_REQUEST, "JSON 格式无效")
        val id = json.optString("id", "").trim()
        val closeAll = json.optBoolean("all", false)
        if (closeAll) {
            M2mManager.closeAllConnections().getOrElse { e ->
                return ApiResult.error(Status.INTERNAL_ERROR, e.message ?: "关闭全部连接失败")
            }
            return ApiResult.ok(JSONObject().put("closedAll", true))
        }
        if (id.isEmpty()) {
            return ApiResult.error(Status.BAD_REQUEST, "请提供 id 参数，或显式传 all: true 关闭全部连接")
        }
        M2mManager.closeConnection(id).getOrElse { e ->
            return ApiResult.error(Status.INTERNAL_ERROR, e.message ?: "关闭连接失败")
        }
        return ApiResult.ok(JSONObject().put("closedId", id))
    }

    // ── Candidate YAML Config ──

    fun handleGetCandidateConfig(query: Map<String, String>): ApiResult {
        val state = M2mManager.state.value
        val name =
            query["name"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: state.runningCandidateName
                ?: state.activeCandidateName
                ?: return ApiResult.error(Status.BAD_REQUEST, "请提供 name 参数")
        val variantRaw = query["variant"]?.trim()?.lowercase().orEmpty()
        val variant = if (variantRaw == "runtime") "runtime" else "source"
        val candidate = state.candidates.firstOrNull { it.config.name == name }
        val file =
            if (variant == "runtime") {
                M2mProfileManager.getRuntimeProfileFile(context, name)
                    ?: return ApiResult.error(Status.NOT_FOUND, "配置 $name 尚未生成运行时配置，请先启动一次 m2m")
            } else {
                M2mConfigCacheManager.getCachedSourceFile(context, name)
                    ?: return ApiResult.error(Status.NOT_FOUND, "配置 $name 尚未下载缓存")
            }
        val maxReadBytes = 8L * 1024L * 1024L
        if (file.length() > maxReadBytes) {
            return ApiResult.error(
                Status.PAYLOAD_TOO_LARGE,
                "配置文件体积过大（${file.length() / (1024 * 1024)}MB > 8MB），请通过文件管理下载查看",
            )
        }
        val rawContent =
            runCatching { file.readText(Charsets.UTF_8) }.getOrElse { e ->
                return ApiResult.error(Status.INTERNAL_ERROR, e.message ?: "读取配置文件失败")
            }
        // 只读查看订阅或运行时 profile 时统一脱敏，避免代理密钥与本地 API secret 明文暴露
        val content = SensitiveRedactor.redactYamlSecrets(rawContent)
        val lineCount = if (content.isEmpty()) 0 else content.count { it == '\n' } + 1
        return ApiResult.ok(
            JSONObject().apply {
                put("name", name)
                put("variant", variant)
                put("fileName", file.name)
                put("filePath", file.absolutePath)
                put("sizeBytes", file.length())
                put("lineCount", lineCount)
                put("lastUpdatedMs", if (variant == "runtime") file.lastModified() else candidate?.configCacheState?.lastUpdatedMs ?: JSONObject.NULL)
                put("configUrl", SensitiveRedactor.redactUrl(candidate?.config?.configUrl ?: ""))
                put("content", content)
            },
        )
    }

    // ── DNS Query & Log Level ──

    fun handleQueryDns(query: Map<String, String>): ApiResult {
        ensureApiReady()?.let { return it }
        val name = query["name"]?.trim().orEmpty()
        if (name.isEmpty()) {
            return ApiResult.error(Status.BAD_REQUEST, "请提供 name 参数")
        }
        val type = query["type"]?.trim()?.ifEmpty { "A" }?.uppercase() ?: "A"
        val res =
            M2mManager.queryDns(name, type).getOrElse { e ->
                return ApiResult.error(Status.INTERNAL_ERROR, e.message ?: "DNS 查询失败")
            }
        return ApiResult.ok(
            JSONObject().apply {
                put("status", res.status)
                put("questionName", res.questionName)
                put("questionType", res.questionType)
                put(
                    "answers",
                    JSONArray(
                        res.answers.map { a ->
                            JSONObject().apply {
                                put("name", a.name)
                                put("type", a.type)
                                put("ttl", a.ttl)
                                put("data", a.data)
                            }
                        },
                    ),
                )
            },
        )
    }

    fun handleSetLogLevel(body: String): ApiResult {
        ensureApiReady()?.let { return it }
        val json = parseJsonBody(body) ?: return ApiResult.error(Status.BAD_REQUEST, "JSON 格式无效")
        val raw = json.optString("level", "").trim().lowercase()
        val level =
            M2mLogLevel.entries.firstOrNull { it.name == raw }
                ?: return ApiResult.error(Status.BAD_REQUEST, "无效的日志等级: $raw")
        M2mManager.applyRuntimeLogLevel(level).getOrElse { e ->
            return ApiResult.error(Status.INTERNAL_ERROR, e.message ?: "切换日志等级失败")
        }
        return ApiResult.ok(JSONObject().put("level", level.name))
    }

    companion object {
        /** 将当前生效的 m2mDns 覆盖结果与规则评估状态序列化为调试 API JSON 对象。 */
        fun buildEffectiveDnsJson(
            effectiveDns: M2mEffectiveDnsConfig,
            isDnsOutOfSync: Boolean,
        ): JSONObject {
            val hostsObj = JSONObject()
            effectiveDns.hosts.forEach { (domain, values) -> hostsObj.put(domain, JSONArray(values)) }
            val policyObj = JSONObject()
            effectiveDns.nameserverPolicy.forEach { (pattern, values) ->
                policyObj.put(pattern, JSONArray(values.map(SensitiveRedactor::redactUrl)))
            }
            val rulesArr = JSONArray()
            effectiveDns.ruleStatuses.forEach { r ->
                rulesArr.put(
                    JSONObject().apply {
                        put("name", r.name)
                        put("enabled", r.enabled)
                        put("when", r.whenCondition ?: JSONObject.NULL)
                        put("deny", r.deny ?: JSONObject.NULL)
                        put("direct", r.direct)
                        put("matched", r.matched)
                        put("reason", r.reason ?: JSONObject.NULL)
                        put("hostsCount", r.hostsCount)
                        put("nameserverPolicyCount", r.nameserverPolicyCount)
                    },
                )
            }
            return JSONObject().apply {
                put("configuredCount", effectiveDns.ruleStatuses.size)
                put("matchedRuleCount", effectiveDns.ruleStatuses.count { it.matched })
                put("fingerprint", effectiveDns.fingerprint)
                put("outOfSync", isDnsOutOfSync)
                put("hosts", hostsObj)
                put("nameserverPolicy", policyObj)
                put("directRules", JSONArray(effectiveDns.directRules))
                put("rules", rulesArr)
            }
        }
    }
}
