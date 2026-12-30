package info.loveyu.mfca.config

import info.loveyu.mfca.config.models.AppMatchProfileConfig
import info.loveyu.mfca.config.models.BackoffConfig
import info.loveyu.mfca.config.models.BackoffType
import info.loveyu.mfca.config.models.CallConfig
import info.loveyu.mfca.config.models.CallType
import info.loveyu.mfca.config.models.CleanupConfig
import info.loveyu.mfca.config.models.DeadLetterConfig
import info.loveyu.mfca.config.models.Duration
import info.loveyu.mfca.config.models.GeoConfig
import info.loveyu.mfca.config.models.HttpOutputConfig
import info.loveyu.mfca.config.models.InternalOutputConfig
import info.loveyu.mfca.config.models.InternalOutputType
import info.loveyu.mfca.config.models.LinkConfig
import info.loveyu.mfca.config.models.LinkOutputConfig
import info.loveyu.mfca.config.models.M2mAccessControlMode
import info.loveyu.mfca.config.models.MemoryQueueConfig
import info.loveyu.mfca.config.models.NetworkGroupConfig
import info.loveyu.mfca.config.models.OutputFormatStep
import info.loveyu.mfca.config.models.OutputsConfig
import info.loveyu.mfca.config.models.OverflowStrategy
import info.loveyu.mfca.config.models.PipelineStep
import info.loveyu.mfca.config.models.InputPluginConfig
import info.loveyu.mfca.config.models.OutputPluginConfig
import info.loveyu.mfca.config.models.PluginConfig
import info.loveyu.mfca.config.models.PluginMode
import info.loveyu.mfca.config.models.PluginModeConfig
import info.loveyu.mfca.config.models.PluginSlotConfig
import info.loveyu.mfca.config.models.QueueRefConfig
import info.loveyu.mfca.config.models.QueuesConfig
import info.loveyu.mfca.config.models.QuickSettingsConfig
import info.loveyu.mfca.config.models.ReconnectConfig
import info.loveyu.mfca.config.models.RetryConfig
import info.loveyu.mfca.config.models.RuleConfig
import info.loveyu.mfca.config.models.SchedulerConfig
import info.loveyu.mfca.config.models.ScriptItemConfig
import info.loveyu.mfca.config.models.SqliteQueueConfig
import info.loveyu.mfca.config.models.SyncthingConfig
import info.loveyu.mfca.config.models.TlsConfig
import info.loveyu.mfca.config.models.TransformConfig
import info.loveyu.mfca.util.LogManager

internal fun parseNetworkGroups(raw: Any?): Map<String, NetworkGroupConfig> {
    val map = raw as? Map<*, *> ?: return emptyMap()
    return buildMap {
        map.forEach { (key, value) ->
            val groupName = key?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: return@forEach
            if (groupName.contains(",")) {
                LogManager.logWarn("CONFIG", "networkGroups 组名 '$groupName' 包含逗号，无法被 wifiGroup 条件正确匹配，已忽略")
                return@forEach
            }
            val body = value as? Map<*, *>
            if (body == null) {
                LogManager.logWarn("CONFIG", "networkGroups.$groupName 结构非法（需为映射对象），已忽略")
                return@forEach
            }
            val ssid = parseStringListFlexible(body["ssid"])
            val bssid = parseStringListFlexible(body["bssid"])
            if (ssid.isEmpty() && bssid.isEmpty()) {
                LogManager.logWarn("CONFIG", "networkGroups.$groupName 的 ssid 与 bssid 均为空，将不会匹配任何网络")
            }
            put(groupName, NetworkGroupConfig(ssid = ssid, bssid = bssid))
        }
    }
}

internal fun parseAppMatchProfiles(raw: Any?): Map<String, AppMatchProfileConfig> {
    val map = raw as? Map<*, *> ?: return emptyMap()
    return buildMap {
        map.forEach { (key, value) ->
            val profileName = key?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: return@forEach
            val body = value as? Map<*, *>
            if (body == null) {
                LogManager.logWarn("CONFIG", "appMatchProfiles.$profileName 结构非法（需为映射对象），已忽略")
                return@forEach
            }
            val modeRaw = (body["mode"] as? String)?.trim()?.lowercase()
            val mode =
                when (modeRaw) {
                    "include" -> M2mAccessControlMode.include
                    "exclude" -> M2mAccessControlMode.exclude
                    "proxyonly" -> M2mAccessControlMode.proxyOnly
                    "acceptall", null, "" -> M2mAccessControlMode.acceptAll
                    else -> {
                        LogManager.logWarn(
                            "CONFIG",
                            "appMatchProfiles.$profileName.mode '$modeRaw' 非法，已回退为 acceptAll",
                        )
                        M2mAccessControlMode.acceptAll
                    }
                }
            val packages = parseStringListFlexible(body["packages"])
            put(profileName, AppMatchProfileConfig(mode = mode, packages = packages))
        }
    }
}

private fun parseStringListFlexible(raw: Any?): List<String> =
    when (raw) {
        is String -> raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
        is List<*> -> raw.mapNotNull { it?.toString()?.trim()?.takeIf { s -> s.isNotEmpty() } }
        else -> emptyList()
    }

internal fun parsePlugin(plugin: Any?): PluginConfig {
    if (plugin == null) return PluginConfig()
    val map = plugin as Map<String, Any>
    return PluginConfig(
        udp2rawCore = map["udp2rawCore"] as? String ?: "",
        m2mCore = map["m2mCore"] as? String ?: "",
        cliCore = map["cliCore"] as? String ?: "",
        syncthingCore = map["syncthingCore"] as? String ?: "",
        downloadProxy = map["downloadProxy"] as? String ?: "",
        input = parsePluginSlotList(map["input"], "input"),
        output = parsePluginSlotList(map["output"], "output"),
    )
}

internal fun parseSyncthing(raw: Any?): SyncthingConfig {
    val map = raw as? Map<*, *> ?: return SyncthingConfig()
    val port = (map["guiPort"] as? Number)?.toInt()?.takeIf { it in 1024..65535 } ?: 18384
    val envMap = linkedMapOf<String, String>()
    (map["env"] as? Map<*, *>)?.forEach { (k, v) ->
        val key = k?.toString()?.trim().orEmpty()
        if (key.isNotEmpty() && v != null) {
            require(v is String || v is Number || v is Boolean) {
                "syncthing.env.$key 仅支持标量值（字符串/数字/布尔），不支持集合或对象"
            }
            envMap[key] = v.toString()
        }
    }
    return SyncthingConfig(
        enabled = map["enabled"] as? Boolean ?: false,
        guiPort = port,
        whenCondition = (map["when"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
        denyCondition = (map["deny"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
        localDiscovery = map["localDiscovery"] as? Boolean ?: true,
        proxy = (map["proxy"] as? String)?.trim().orEmpty(),
        env = envMap,
    )
}

private fun parsePluginSlotList(list: Any?, kind: String): List<PluginSlotConfig> {
    if (list == null) return emptyList()
    val seenSlots = hashSetOf<Int>()
    return (list as List<*>).mapNotNull { item ->
        (item as? Map<String, Any>)?.let { map ->
            val slot = (map["slot"] as? Number)?.toInt() ?: return@mapNotNull null
            require(seenSlots.add(slot)) { "plugin.$kind 存在重复 slot: $slot" }
            val url = (map["url"] as? String)?.trim() ?: return@mapNotNull null
            require(url.isNotEmpty()) { "plugin.$kind slot $slot 的 url 不能为空" }
            val configUrl = (map["configUrl"] as? String)?.trim() ?: ""
            val configHeaders =
                (map["configHeaders"] as? Map<*, *>)
                    ?.entries
                    ?.mapNotNull { (k, v) ->
                        val key = k?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                        val value = v?.toString() ?: return@mapNotNull null
                        key to value
                    }
                    ?.toMap()
                    ?: emptyMap()
            PluginSlotConfig(
                slot = slot,
                url = url,
                configUrl = configUrl,
                configHeaders = configHeaders,
            )
        }
    }
}

internal fun parseInputPluginConfig(map: Map<String, Any>?): InputPluginConfig? {
    if (map == null) return null
    return InputPluginConfig(
        enabled = map["enabled"] as? Boolean ?: true,
        front = parsePluginModeConfig(map["front"]),
        rear = parsePluginModeConfig(map["rear"]),
    )
}

internal fun parseOutputPluginConfig(map: Map<String, Any>?): OutputPluginConfig? {
    if (map == null) return null
    return OutputPluginConfig(
        enabled = map["enabled"] as? Boolean ?: true,
        front = parsePluginModeConfig(map["front"]),
    )
}

private fun parsePluginModeConfig(raw: Any?): PluginModeConfig {
    if (raw == null) return PluginModeConfig()
    val map = raw as? Map<String, Any> ?: return PluginModeConfig()
    return PluginModeConfig(
        mode = when ((map["mode"] as? String)?.lowercase()) {
            "parallel" -> PluginMode.PARALLEL
            else -> PluginMode.SERIAL
        },
        slots = (map["slots"] as? List<*>)?.mapNotNull { (it as? Number)?.toInt() } ?: emptyList(),
    )
}

internal fun parseScheduler(scheduler: Any?): SchedulerConfig {
    if (scheduler == null) return SchedulerConfig()
    val map = scheduler as Map<String, Any>
    return SchedulerConfig(
        tickInterval = Duration(map["tickInterval"] as? String ?: "40s"),
        chargingTickInterval = (map["chargingTickInterval"] as? String)?.let { Duration(it) },
        wakeLockTimeout = Duration(map["wakeLockTimeout"] as? String ?: "1h"),
        wifiLockTimeout = Duration(map["wifiLockTimeout"] as? String ?: "1h")
    )
}

internal fun parseGeo(geo: Any?): GeoConfig {
    if (geo == null) return GeoConfig()
    val map = geo as Map<String, Any>
    return GeoConfig(
        geoip = map["geoip"] as? String ?: "",
        geosite = map["geosite"] as? String ?: "",
        country = map["country"] as? String ?: "",
        asn = map["asn"] as? String ?: "",
    )
}

internal fun parseLinks(links: Any?): List<LinkConfig> {
    if (links == null) return emptyList()
    return (links as List<*>).mapNotNull { link ->
        (link as? Map<String, Any>)?.let { map ->
            LinkConfig(
                id = map["id"] as? String ?: return@mapNotNull null,
                dsn = map["dsn"] as? String,
                clientId = (map["clientId"] as? String),
                host = map["host"] as? String,
                port = (map["port"] as? Number)?.toInt(),
                reconnect = parseReconnect(map["reconnect"]),
                tls = parseTls(map["tls"]),
                whenCondition = map["when"] as? String,
                deny = map["deny"] as? String
            )
        }
    }
}

internal fun parseTls(tls: Any?): TlsConfig? {
    if (tls == null) return null
    val map = tls as Map<String, Any>
    return TlsConfig(
        ca = map["ca"] as? String,
        cert = map["cert"] as? String,
        key = map["key"] as? String,
        insecure = map["insecure"] as? Boolean ?: false
    )
}

internal fun parseReconnect(reconnect: Any?): ReconnectConfig? {
    if (reconnect == null) return null
    val map = reconnect as Map<String, Any>
    return ReconnectConfig(
        enabled = map["enabled"] as? Boolean ?: true,
        interval = Duration(map["interval"] as? String ?: "10s"),
        maxInterval = Duration(map["maxInterval"] as? String ?: "60s")
    )
}

internal fun parseQueues(queues: Any?): QueuesConfig {
    if (queues == null) return QueuesConfig()
    val map = queues as Map<String, Any>
    return QueuesConfig(
        memory = parseMemoryQueues(map["memory"]),
        sqlite = parseSqliteQueues(map["sqlite"])
    )
}

internal fun parseMemoryQueues(memory: Any?): Map<String, MemoryQueueConfig> {
    if (memory == null) return emptyMap()
    val result = mutableMapOf<String, MemoryQueueConfig>()
    (memory as Map<String, Any>).forEach { (name, config) ->
        (config as? Map<String, Any>)?.let { map ->
            result[name] = MemoryQueueConfig(
                capacity = (map["capacity"] as? Number)?.toInt() ?: 1000,
                workers = (map["workers"] as? Number)?.toInt() ?: 1,
                overflow = parseOverflowStrategy(map["overflow"] as? String),
                retryInterval = Duration(map["retryInterval"] as? String ?: "5s"),
                maxRetry = (map["maxRetry"] as? Number)?.toInt() ?: 10,
                backoff = parseBackoff(map["backoff"])
            )
        }
    }
    return result
}

internal fun parseOverflowStrategy(strategy: String?): OverflowStrategy {
    return when (strategy?.lowercase()?.replace("_", "")) {
        "dropoldest" -> OverflowStrategy.dropOldest
        "dropnew" -> OverflowStrategy.dropNew
        "block" -> OverflowStrategy.block
        else -> OverflowStrategy.dropOldest
    }
}

internal fun parseSqliteQueues(sqlite: Any?): Map<String, SqliteQueueConfig> {
    if (sqlite == null) return emptyMap()
    val result = mutableMapOf<String, SqliteQueueConfig>()
    (sqlite as Map<String, Any>).forEach { (name, config) ->
        (config as? Map<String, Any>)?.let { map ->
            result[name] = SqliteQueueConfig(
                path = map["path"] as? String ?: "",
                batchSize = (map["batchSize"] as? Number)?.toInt() ?: 20,
                retryInterval = Duration(map["retryInterval"] as? String ?: "5s"),
                maxRetry = (map["maxRetry"] as? Number)?.toInt() ?: 10,
                backoff = parseBackoff(map["backoff"]),
                cleanup = parseCleanup(map["cleanup"])
            )
        }
    }
    return result
}

internal fun parseBackoff(backoff: Any?): BackoffConfig? {
    if (backoff == null) return null
    val map = backoff as Map<String, Any>
    return BackoffConfig(
        type = when ((map["type"] as? String)?.lowercase()) {
            "exponential" -> BackoffType.exponential
            "linear" -> BackoffType.linear
            else -> BackoffType.exponential
        },
        initial = Duration(map["initial"] as? String ?: "2s"),
        max = Duration(map["max"] as? String ?: "5m")
    )
}

internal fun parseCleanup(cleanup: Any?): CleanupConfig? {
    if (cleanup == null) return null
    val map = cleanup as Map<String, Any>
    return CleanupConfig(maxAge = Duration(map["maxAge"] as? String ?: "7d"))
}

internal fun parseOutputs(outputs: Any?): OutputsConfig {
    if (outputs == null) return OutputsConfig()
    val map = outputs as Map<String, Any>
    return OutputsConfig(
        http = parseHttpOutputs(map["http"]),
        link = parseLinkOutputs(map["link"]),
        internal = parseInternalOutputs(map["internal"])
    )
}

internal fun parseFormatSteps(format: Any?): List<OutputFormatStep>? {
    if (format == null) return null
    return when (format) {
        is String -> listOf(OutputFormatStep(target = "\$data", template = format, raw = null))
        is List<*> ->
            format.mapNotNull { item ->
                (item as? Map<*, *>)?.entries?.firstOrNull()?.let { (k, v) ->
                    if (v is String) {
                        OutputFormatStep(target = k.toString(), template = v, raw = null)
                    } else {
                        OutputFormatStep(target = k.toString(), template = v.toString(), raw = v)
                    }
                }
            }
        else -> null
    }
}

internal fun parseHttpOutputs(http: Any?): List<HttpOutputConfig> {
    if (http == null) return emptyList()
    return (http as List<*>).mapNotNull { output ->
        (output as? Map<String, Any>)?.let { map ->
            HttpOutputConfig(
                name = map["name"] as? String ?: return@mapNotNull null,
                url = map["url"] as? String ?: "",
                method = map["method"] as? String ?: "POST",
                headers = parseStringMap(map["headers"]),
                body = map["body"]?.toString(),
                timeout = Duration(map["timeout"] as? String ?: "5s"),
                retry = parseRetry(map["retry"]),
                onFailureQueue = parseQueueRef(map["onFailureQueue"]),
                queue = parseQueueRef(map["queue"]),
                whenCondition = map["when"] as? String,
                deny = map["deny"] as? String,
                format = parseFormatSteps(map["format"]),
                plugins = parseOutputPluginConfig(map["plugins"] as? Map<String, Any>),
                successExpr = map["successExpr"] as? String,
            )
        }
    }
}

internal fun parseRetry(retry: Any?): RetryConfig? {
    if (retry == null) return null
    val map = retry as Map<String, Any>
    return RetryConfig(
        maxAttempts = (map["maxAttempts"] as? Number)?.toInt() ?: 1,
        interval = Duration(map["interval"] as? String ?: "1s")
    )
}

internal fun parseQueueRef(queue: Any?): QueueRefConfig? {
    if (queue == null) return null
    val map = queue as? Map<String, Any> ?: return null
    val name = map["name"] as? String ?: return null
    val delayRaw = map["delay"]
    val delayStr = when (delayRaw) {
        is String -> delayRaw
        is Number -> "${delayRaw.toLong()}ms"
        else -> "0s"
    }
    return QueueRefConfig(name = name, delay = Duration(delayStr))
}

internal fun parseLinkOutputs(link: Any?): List<LinkOutputConfig> {
    if (link == null) return emptyList()
    return (link as List<*>).mapNotNull { output ->
        (output as? Map<String, Any>)?.let { map ->
            LinkOutputConfig(
                name = map["name"] as? String ?: return@mapNotNull null,
                linkIds = parseStringOrList(map["linkId"]).also { if (it.isEmpty()) return@mapNotNull null },
                role = parseLinkRole(map["role"] as? String, default = info.loveyu.mfca.config.models.LinkRole.producer),
                topic = map["topic"] as? String,
                qos = (map["qos"] as? Number)?.toInt(),
                retain = map["retain"] as? Boolean ?: false,
                retry = parseRetry(map["retry"]),
                onFailureQueue = parseQueueRef(map["onFailureQueue"]),
                queue = parseQueueRef(map["queue"]),
                whenCondition = map["when"] as? String,
                deny = map["deny"] as? String,
                format = parseFormatSteps(map["format"]),
                plugins = parseOutputPluginConfig(map["plugins"] as? Map<String, Any>),
            )
        }
    }
}

internal fun parseInternalOutputs(internal: Any?): List<InternalOutputConfig> {
    if (internal == null) return emptyList()
    return (internal as List<*>).mapNotNull { output ->
        (output as? Map<String, Any>)?.let { map ->
            InternalOutputConfig(
                name = map["name"] as? String ?: return@mapNotNull null,
                type = parseInternalOutputType(map["type"] as? String) ?: return@mapNotNull null,
                basePath = map["basePath"] as? String,
                fileName = map["fileName"] as? String,
                options = map["options"] as? Map<String, Any>,
                channel = map["channel"] as? String,
                queue = parseQueueRef(map["queue"]),
                whenCondition = map["when"] as? String,
                deny = map["deny"] as? String,
                format = parseFormatSteps(map["format"]),
                plugins = parseOutputPluginConfig(map["plugins"] as? Map<String, Any>),
            )
        }
    }
}

internal fun parseInternalOutputType(type: String?): InternalOutputType? {
    return when (type?.lowercase()) {
        "clipboard" -> InternalOutputType.clipboard
        "file" -> InternalOutputType.file
        "broadcast" -> InternalOutputType.broadcast
        "notify" -> InternalOutputType.notify
        "clipboardhistory" -> InternalOutputType.clipboardHistory
        "shell" -> InternalOutputType.shell
        "syncthing" -> InternalOutputType.syncthing
        else -> {
            LogManager.logError("CONFIG", "Unknown internal output type: $type")
            LogManager.showToast("未知的输出类型: $type")
            null
        }
    }
}

internal fun parseRules(rules: Any?): List<RuleConfig> {
    if (rules == null) return emptyList()
    return (rules as List<*>).mapNotNull { rule ->
        (rule as? Map<String, Any>)?.let { map ->
            val froms = parseStringOrList(map["from"]).ifEmpty { parseStringOrList(map["froms"]) }
            if (froms.isEmpty()) return@mapNotNull null
            RuleConfig(
                name = map["name"] as? String ?: return@mapNotNull null,
                froms = froms,
                pipeline = parsePipeline(map["pipeline"]),
                onError = parsePipeline(map["onError"]),
                whenCondition = map["when"] as? String,
                deny = map["deny"] as? String
            )
        }
    }
}

internal fun parsePipeline(pipeline: Any?): List<PipelineStep> {
    if (pipeline == null) return emptyList()
    return (pipeline as List<*>).mapNotNull { step ->
        (step as? Map<String, Any>)?.let { map ->
            PipelineStep(
                transform = parseTransform(map["transform"]),
                to = parseStringOrList(map["to"]),
            )
        }
    }
}

internal fun parseTransform(transform: Any?): TransformConfig? {
    if (transform == null) return null
    val map = transform as Map<String, Any>
    val rawFormat = map["format"]
    val rawFormatSteps = map["formatSteps"]
    val formatSteps =
        when {
            rawFormat is List<*> -> parseFormatSteps(rawFormat)
            rawFormatSteps is List<*> -> parseFormatSteps(rawFormatSteps)
            else -> null
        }
    val formatStr = if (rawFormat is String) rawFormat else null
    val callSteps = parseCallSteps(map["call"])
    return TransformConfig(
        decode = map["decode"] as? String,
        extract = map["extract"] as? String,
        filter = map["filter"] as? String,
        detect = map["detect"] as? String,
        format = formatStr,
        enrich = map["enrich"] as? String,
        formatSteps = formatSteps,
        call = callSteps,
        breakOnReject = map["breakOnReject"] as? Boolean ?: false
    )
}

@Suppress("UNCHECKED_CAST")
internal fun parseCallSteps(raw: Any?): List<Map<String, String>>? {
    if (raw == null) return null
    val list = raw as? List<*> ?: return null
    return list.mapNotNull { item ->
        val m = item as? Map<*, *> ?: return@mapNotNull null
        m.entries
            .filter { it.key is String && it.value is String }
            .associate { it.key as String to it.value as String }
            .takeIf { it.isNotEmpty() }
    }
}

@Suppress("UNCHECKED_CAST")
internal fun parseCalls(calls: Any?): List<CallConfig> {
    if (calls == null) return emptyList()
    val list = calls as? List<*> ?: return emptyList()
    return list.mapNotNull { item ->
        val m = item as? Map<*, *> ?: return@mapNotNull null
        val map = m as Map<String, Any>
        val name = map["name"] as? String ?: return@mapNotNull null
        val typeStr = map["type"] as? String ?: "http"
        val type =
            try {
                CallType.valueOf(typeStr)
            } catch (_: IllegalArgumentException) {
                CallType.http
            }
        val headers =
            (map["headers"] as? Map<*, *>)
                ?.entries
                ?.mapNotNull { e ->
                    val k = e.key as? String ?: return@mapNotNull null
                    val v = e.value?.toString() ?: return@mapNotNull null
                    k to v
                }
                ?.toMap() ?: emptyMap()
        val env =
            (map["env"] as? Map<*, *>)
                ?.entries
                ?.mapNotNull { e ->
                    val k = e.key as? String ?: return@mapNotNull null
                    val v = e.value?.toString() ?: return@mapNotNull null
                    k to v
                }
                ?.toMap() ?: emptyMap()
        val args = parseStringOrList(map["args"])
        val retryMap = map["retry"] as? Map<*, *>
        val retry =
            if (retryMap != null) {
                val rm = retryMap as Map<String, Any>
                RetryConfig(
                    maxAttempts = (rm["maxAttempts"] as? Number)?.toInt() ?: 3,
                    interval = Duration(rm["interval"] as? String ?: "1s"),
                )
            } else null
        CallConfig(
            name = name,
            type = type,
            url = map["url"] as? String ?: "",
            method = (map["method"] as? String)?.uppercase() ?: "POST",
            headers = headers,
            body = map["body"] as? String,
            response = map["response"] as? String,
            timeout = Duration(map["timeout"] as? String ?: "15s"),
            retry = retry,
            runtime = (map["runtime"] as? String)?.trim()?.ifEmpty { "local" } ?: "local",
            command = map["command"] as? String,
            args = args,
            workingDir = map["workingDir"] as? String,
            stdin = map["stdin"] as? String,
            env = env,
            background = map["background"] as? Boolean ?: true,
        )
    }
}

internal fun parseDeadLetter(deadLetter: Any?): DeadLetterConfig {
    if (deadLetter == null) return DeadLetterConfig()
    val map = deadLetter as Map<String, Any>
    return DeadLetterConfig(
        enabled = map["enabled"] as? Boolean ?: false,
        maxRetry = (map["maxRetry"] as? Number)?.toInt() ?: 10,
        pipeline = parsePipeline(map["pipeline"])
    )
}

internal fun parseQuickSettings(quickSettings: Any?): QuickSettingsConfig {
    if (quickSettings == null) return QuickSettingsConfig()
    val map = quickSettings as Map<String, Any>
    return QuickSettingsConfig(
        sendClipboard = map["sendClipboard"] as? Boolean ?: true,
        sendImage = map["sendImage"] as? Boolean ?: true,
        status = map["status"] as? Boolean ?: false,
        inputMethodSwitcher = map["inputMethodSwitcher"] as? Boolean ?: false,
    )
}

internal fun parseScripts(raw: Any?): List<ScriptItemConfig> {
    val list = raw as? List<*> ?: return emptyList()
    return list.mapNotNull { item ->
        val map = item as? Map<*, *> ?: return@mapNotNull null
        val name = (map["name"] as? String)?.trim()?.removeSuffix(".js").orEmpty()
        if (!name.matches(SCRIPT_SAFE_NAME_REGEX)) {
            LogManager.logWarn("CONFIG", "scripts 中存在非法脚本名称 '$name'，已忽略")
            return@mapNotNull null
        }
        val content = map["content"] as? String ?: ""
        val contentUrl = (map["contentUrl"] as? String)?.trim().orEmpty()
        val contentHeaders =
            (map["contentHeaders"] as? Map<*, *>)
                ?.entries
                ?.mapNotNull { (k, v) ->
                    val key = k?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    val value = v?.toString() ?: return@mapNotNull null
                    key to value
                }
                ?.toMap()
                ?: emptyMap()
        val events = parseStringListFlexible(map["events"])
        val ssids = (parseStringListFlexible(map["ssids"]) + parseStringListFlexible(map["ssid"])).distinct()
        val wifiGroups =
            (parseStringListFlexible(map["wifiGroups"]) + parseStringListFlexible(map["wifiGroup"])).distinct()
        val timeout = Duration(map["timeout"] as? String ?: "10s")
        val rawConfig = map["config"] as? Map<*, *>
        val configMap =
            rawConfig
                ?.entries
                ?.mapNotNull { (k, v) ->
                    val key = k?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    key to v
                }
                ?.toMap()
                ?: emptyMap()
        ScriptItemConfig(
            name = name,
            enabled = map["enabled"] as? Boolean ?: true,
            events = events,
            ssids = ssids,
            wifiGroups = wifiGroups,
            captivePortalOnly = map["captivePortalOnly"] as? Boolean ?: false,
            timeout = timeout,
            config = configMap,
            content = content,
            contentUrl = contentUrl,
            contentHeaders = contentHeaders,
            insecure = map["insecure"] as? Boolean ?: false,
        )
    }
}

private val SCRIPT_SAFE_NAME_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")
