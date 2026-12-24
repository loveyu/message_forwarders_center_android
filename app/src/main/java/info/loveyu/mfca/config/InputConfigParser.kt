package info.loveyu.mfca.config

import info.loveyu.mfca.config.models.ActionInputConfig
import info.loveyu.mfca.config.models.ClipboardRelayConfig
import info.loveyu.mfca.config.models.ClipboardRelayEndpointConfig
import info.loveyu.mfca.config.models.Duration
import info.loveyu.mfca.config.models.HttpInputConfig
import info.loveyu.mfca.config.models.IconUploadConfig
import info.loveyu.mfca.config.models.InputsConfig
import info.loveyu.mfca.config.models.LinkInputConfig
import info.loveyu.mfca.config.models.M2mAccessControlMode
import info.loveyu.mfca.config.models.M2mInputConfig
import info.loveyu.mfca.config.models.NotificationDedupAppRule
import info.loveyu.mfca.config.models.NotificationDedupConfig
import info.loveyu.mfca.config.models.NotificationDedupStrategy
import info.loveyu.mfca.config.models.NotificationIgnoreRule
import info.loveyu.mfca.config.models.NotificationInputConfig
import info.loveyu.mfca.config.models.ReplayConfig
import info.loveyu.mfca.config.models.ReplayProvider
import info.loveyu.mfca.config.models.SystemCallConfig
import info.loveyu.mfca.config.models.SystemCellTowerConfig
import info.loveyu.mfca.config.models.SystemInputConfig
import info.loveyu.mfca.config.models.SystemNetworkConfig
import info.loveyu.mfca.config.models.SystemSmsConfig
import info.loveyu.mfca.config.models.SystemWifiScanConfig
import info.loveyu.mfca.config.models.Udp2RawInputConfig

internal object InputConfigParser {

    fun parse(inputs: Any?): InputsConfig {
        if (inputs == null) return InputsConfig()
        val map = inputs as Map<String, Any>
        return InputsConfig(
            http = parseHttpInputs(map["http"]),
            link = parseLinkInputs(map["link"]),
            udp2raw = parseUdp2RawInputs(map["udp2raw"]),
            m2m = parseM2mInputs(map["m2m"]),
            notification = parseNotificationInputs(map["notification"]),
            action = parseActionInputs(map["action"]),
            system = parseSystemInputs(map["system"]),
            appMonitor = parseAppMonitorInputs(map["appMonitor"]),
        )
    }

    private fun parseHttpInputs(http: Any?): List<HttpInputConfig> {
        if (http == null) return emptyList()
        return (http as List<*>).mapNotNull { input ->
            (input as? Map<String, Any>)?.let { map ->
                HttpInputConfig(
                    name = map["name"] as? String ?: return@mapNotNull null,
                    dsn = map["dsn"] as? String ?: return@mapNotNull null,
                    paths = parseStringOrList(map["paths"]),
                    linkId = map["linkId"] as? String,
                    whenCondition = map["when"] as? String,
                    deny = map["deny"] as? String,
                    plugins = parseInputPluginConfig(map["plugins"] as? Map<String, Any>),
                )
            }
        }
    }

    private fun parseLinkInputs(link: Any?): List<LinkInputConfig> {
        if (link == null) return emptyList()
        return (link as List<*>).mapNotNull { input ->
            (input as? Map<String, Any>)?.let { map ->
                val linkIds = parseStringOrList(map["linkId"])
                if (linkIds.isEmpty()) return@mapNotNull null
                LinkInputConfig(
                    name = map["name"] as? String ?: return@mapNotNull null,
                    linkIds = linkIds,
                    role = parseLinkRole(map["role"] as? String),
                    topic = map["topic"] as? String,
                    topics = map["topics"]?.let { parseStringOrList(it) },
                    excludeTopics = map["excludeTopics"]?.let { parseStringOrList(it) },
                    qos = (map["qos"] as? Number)?.toInt(),
                    replay = parseReplay(map["replay"]),
                    whenCondition = map["when"] as? String,
                    deny = map["deny"] as? String,
                    plugins = parseInputPluginConfig(map["plugins"] as? Map<String, Any>),
                )
            }
        }
    }

    private fun parseM2mInputs(m2m: Any?): List<M2mInputConfig> {
        if (m2m == null) return emptyList()
        return (m2m as List<*>).mapNotNull { input ->
            (input as? Map<String, Any>)?.let { map ->
                M2mInputConfig(
                    name = map["name"] as? String ?: return@mapNotNull null,
                    configUrl = map["configUrl"] as? String ?: return@mapNotNull null,
                    refreshIntervalMs = (map["refreshInterval"] as? String)
                        ?.takeIf { it.isNotBlank() && it != "0" }
                        ?.let { Duration(it).millis }
                        ?: 0L,
                    whenCondition = map["when"] as? String,
                    deny = map["deny"] as? String,
                    enabled = map["enabled"] as? Boolean ?: true,
                    priority = (map["priority"] as? Number)?.toInt() ?: 0,
                    insecure = map["insecure"] as? Boolean ?: false,
                    appMatchProfile = (map["appMatchProfile"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
                    accessControlMode = parseM2mAccessControlMode(map["accessControlMode"] as? String),
                    packages = parseStringOrList(map["packages"]),
                )
            }
        }
    }

    private fun parseUdp2RawInputs(udp2raw: Any?): List<Udp2RawInputConfig> {
        if (udp2raw == null) return emptyList()
        return (udp2raw as List<*>).mapNotNull { input ->
            (input as? Map<String, Any>)?.let { map ->
                Udp2RawInputConfig(
                    name = map["name"] as? String ?: return@mapNotNull null,
                    dsn = map["dsn"] as? String,
                    args = parseStringOrList(map["args"]),
                    enabled = map["enabled"] as? Boolean ?: true,
                    whenCondition = map["when"] as? String,
                    deny = map["deny"] as? String,
                )
            }
        }
    }

    private fun parseM2mAccessControlMode(mode: String?): M2mAccessControlMode {
        return when (mode?.lowercase()) {
            "include" -> M2mAccessControlMode.include
            "exclude" -> M2mAccessControlMode.exclude
            "proxyonly" -> M2mAccessControlMode.proxyOnly
            else -> M2mAccessControlMode.acceptAll
        }
    }

    private fun parseReplay(replay: Any?): ReplayConfig? {
        if (replay == null) return null
        val map = replay as? Map<String, Any> ?: return null
        return ReplayConfig(
            enabled = map["enabled"] as? Boolean ?: false,
            provider = parseReplayProvider(map["provider"] as? String),
            messageIdPath = map["messageIdPath"] as? String ?: "id",
            pageSize = (map["pageSize"] as? Number)?.toInt() ?: 50,
            maxPages = (map["maxPages"] as? Number)?.toInt() ?: 20,
            maxMessages = (map["maxMessages"] as? Number)?.toInt() ?: 500,
            persistState = map["persistState"] as? Boolean ?: true,
            baseUrl = map["baseUrl"] as? String,
            token = map["token"] as? String,
            applicationId = (map["applicationId"] as? Number)?.toInt(),
        )
    }

    private fun parseReplayProvider(provider: String?): ReplayProvider {
        return when (provider?.lowercase()) {
            "gotifyapi", "gotify_api", "gotify-api" -> ReplayProvider.gotifyApi
            else -> ReplayProvider.gotifyApi
        }
    }

    private fun parseNotificationInputs(raw: Any?): List<NotificationInputConfig> {
        if (raw == null) return emptyList()
        return (raw as List<*>).mapNotNull { item ->
            (item as? Map<String, Any>)?.let { map ->
                NotificationInputConfig(
                    name = map["name"] as? String ?: return@mapNotNull null,
                    deviceName = map["deviceName"] as? String,
                    extractIcon = map["extractIcon"] as? Boolean ?: true,
                    iconCornerRadius = (map["iconCornerRadius"] as? Number)?.toInt() ?: 20,
                    historyLimit = (map["historyLimit"] as? Number)?.toInt() ?: 500,
                    includeSelf = map["includeSelf"] as? Boolean ?: false,
                    excludeSelfNotifyOutput = map["excludeSelfNotifyOutput"] as? Boolean ?: false,
                    iconUpload = parseIconUpload(map["iconUpload"]),
                    ignoreFilter = parseNotificationIgnoreFilter(map["ignoreFilter"]),
                    dedupFilter = parseNotificationDedupFilter(map["dedupFilter"]),
                    whenCondition = map["when"] as? String,
                    deny = map["deny"] as? String,
                    plugins = parseInputPluginConfig(map["plugins"] as? Map<String, Any>),
                )
            }
        }
    }

    private fun parseIconUpload(raw: Any?): IconUploadConfig? {
        val map = raw as? Map<String, Any> ?: return null
        val baseUrl = map["baseUrl"] as? String ?: return null
        return IconUploadConfig(
            enabled = map["enabled"] as? Boolean ?: true,
            baseUrl = baseUrl,
            token = map["token"] as? String ?: "",
            tag = map["tag"] as? String ?: "phone-notify-icon",
            checkEndpoint = map["checkEndpoint"] as? String ?: "/tools/resource/check",
            uploadEndpoint = map["uploadEndpoint"] as? String ?: "/tools/resource/upload-raw",
            headerAuthToken = map["headerAuthToken"] as? String ?: "x-auth-token",
            source = map["source"] as? String ?: "flowgate",
        )
    }

    private fun parseNotificationIgnoreFilter(raw: Any?): List<NotificationIgnoreRule> {
        val list = raw as? List<*> ?: return emptyList()
        return list.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            val appName = map["appName"] as? String ?: return@mapNotNull null
            if (appName.isBlank()) return@mapNotNull null
            NotificationIgnoreRule(
                appName = appName,
                regex = parseStringOrList(map["regex"]),
                text = parseStringOrList(map["text"]),
            )
        }
    }

    private fun parseStringOrList(raw: Any?): List<String> =
        when (raw) {
            is String -> listOf(raw)
            is List<*> -> raw.mapNotNull { it?.toString() }
            else -> emptyList()
        }

    private fun parseNotificationDedupFilter(raw: Any?): NotificationDedupConfig {
        val map = raw as? Map<*, *> ?: return NotificationDedupConfig()
        val appsRaw = map["apps"] as? List<*> ?: emptyList<Any>()
        val apps =
            appsRaw.mapNotNull { item ->
                val itemMap = item as? Map<*, *> ?: return@mapNotNull null
                val pkg = itemMap["packageName"] as? String ?: return@mapNotNull null
                if (pkg.isBlank()) return@mapNotNull null
                NotificationDedupAppRule(
                    packageName = pkg,
                    strategy = (itemMap["strategy"] as? String)?.let(::parseDedupStrategy),
                    timeWindowSec = itemMap["timeWindow"]?.let(::parseDurationSeconds),
                )
            }
        return NotificationDedupConfig(
            enabled = map["enabled"] as? Boolean ?: false,
            onlyApps = map["onlyApps"] as? Boolean ?: false,
            strategy = parseDedupStrategy(map["strategy"] as? String),
            timeWindowSec = map["timeWindow"]?.let(::parseDurationSeconds) ?: 20,
            apps = apps,
        )
    }

    private fun parseDedupStrategy(raw: String?): NotificationDedupStrategy =
        when (raw?.trim()?.lowercase()) {
            "titleonly", "title_only", "title" -> NotificationDedupStrategy.TITLE_ONLY
            "contentonly", "content_only", "content" -> NotificationDedupStrategy.CONTENT_ONLY
            else -> NotificationDedupStrategy.EXACT
        }

    private fun parseDurationSeconds(raw: Any): Int =
        when (raw) {
            is Number -> raw.toInt().coerceAtLeast(1)
            is String -> {
                val trimmed = raw.trim()
                val asInt = trimmed.toIntOrNull()
                if (asInt != null) {
                    asInt.coerceAtLeast(1)
                } else {
                    (Duration(trimmed).millis / 1000L).toInt().coerceAtLeast(1)
                }
            }
            else -> 20
        }

    private fun parseActionInputs(raw: Any?): List<ActionInputConfig> {
        if (raw == null) return emptyList()
        return (raw as List<*>).mapNotNull { item ->
            (item as? Map<String, Any>)?.let { map ->
                ActionInputConfig(
                    name = map["name"] as? String ?: return@mapNotNull null,
                    deviceName = map["deviceName"] as? String,
                    relay = parseClipboardRelay(map["relay"]),
                    whenCondition = map["when"] as? String,
                    deny = map["deny"] as? String,
                    plugins = parseInputPluginConfig(map["plugins"] as? Map<String, Any>),
                )
            }
        }
    }

    private fun parseClipboardRelay(raw: Any?): ClipboardRelayConfig? {
        val map = raw as? Map<*, *> ?: return null
        val thresholdKb =
            ((map["thresholdKb"] as? Number)?.toInt() ?: ClipboardRelayConfig.DEFAULT_THRESHOLD_KB)
                .coerceIn(ClipboardRelayConfig.MIN_THRESHOLD_KB, ClipboardRelayConfig.MAX_THRESHOLD_KB)
        val endpoints =
            (map["endpoints"] as? List<*>)?.mapNotNull { item ->
                val ep = item as? Map<*, *> ?: return@mapNotNull null
                val url = (ep["url"] as? String)?.trim().orEmpty()
                if (url.isEmpty()) return@mapNotNull null
                val encoding = if ((ep["encoding"] as? String)?.lowercase() == "raw") "raw" else "base64"
                ClipboardRelayEndpointConfig(
                    url = url,
                    centerId = (ep["centerId"] as? String)?.takeIf { it.isNotBlank() } ?: "home",
                    client = (ep["client"] as? String)?.trim().orEmpty(),
                    token = (ep["token"] as? String)?.trim().orEmpty(),
                    imageMsgId = (ep["imageMsgId"] as? String)?.takeIf { it.isNotBlank() } ?: "clipboard-image",
                    textMsgId = (ep["textMsgId"] as? String)?.takeIf { it.isNotBlank() } ?: "clipboard-text",
                    encoding = encoding,
                    whenCondition = ep["when"] as? String,
                    deny = ep["deny"] as? String,
                )
            } ?: emptyList()
        return ClipboardRelayConfig(thresholdKb = thresholdKb, endpoints = endpoints)
    }

    private fun parseSystemInputs(raw: Any?): List<SystemInputConfig> {
        if (raw == null) return emptyList()
        return (raw as List<*>).mapNotNull { item ->
            (item as? Map<String, Any>)?.let { map ->
                val smsMap = map["sms"] as? Map<String, Any>
                val callMap = map["call"] as? Map<String, Any>
                val netMap = map["network"] as? Map<String, Any>
                val scanMap = map["wifiScan"] as? Map<String, Any>
                val towerMap = map["cellTower"] as? Map<String, Any>
                SystemInputConfig(
                    name = map["name"] as? String ?: return@mapNotNull null,
                    deviceName = map["deviceName"] as? String,
                    sms =
                        SystemSmsConfig(
                            received = smsMap?.get("received") as? Boolean ?: false,
                            sent = smsMap?.get("sent") as? Boolean ?: false,
                        ),
                    call =
                        SystemCallConfig(
                            incoming = callMap?.get("incoming") as? Boolean ?: false,
                            outgoing = callMap?.get("outgoing") as? Boolean ?: false,
                        ),
                    network =
                        SystemNetworkConfig(
                            wifi = netMap?.get("wifi") as? Boolean ?: false,
                            bluetooth = netMap?.get("bluetooth") as? Boolean ?: false,
                        ),
                    wifiScan =
                        SystemWifiScanConfig(
                            enabled = scanMap?.get("enabled") as? Boolean ?: false,
                            intervalMs =
                                (scanMap?.get("interval") as? String)?.let { Duration(it).millis }
                                    ?: 300_000L,
                        ),
                    cellTower =
                        SystemCellTowerConfig(
                            enabled = towerMap?.get("enabled") as? Boolean ?: false,
                            minIntervalMs =
                                (towerMap?.get("minInterval") as? String)?.let { Duration(it).millis }
                                    ?: 15_000L,
                            minSignalDelta = (towerMap?.get("minSignalDelta") as? Number)?.toInt() ?: 5,
                        ),
                    whenCondition = map["when"] as? String,
                    deny = map["deny"] as? String,
                    plugins = parseInputPluginConfig(map["plugins"] as? Map<String, Any>),
                )
            }
        }
    }
}
