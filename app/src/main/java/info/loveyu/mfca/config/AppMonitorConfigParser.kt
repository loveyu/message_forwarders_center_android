package info.loveyu.mfca.config

import info.loveyu.mfca.config.models.AppMonitorEmitEvent
import info.loveyu.mfca.config.models.AppMonitorInputConfig
import info.loveyu.mfca.config.models.AppMonitorPopupConfig
import info.loveyu.mfca.config.models.AppMonitorPopupFieldConfig
import info.loveyu.mfca.config.models.AppMonitorPopupMode
import info.loveyu.mfca.config.models.AppMonitorTargetConfig
import info.loveyu.mfca.config.models.Duration

/** 解析 `inputs.appMonitor` 配置段。 */
internal fun parseAppMonitorInputs(raw: Any?): List<AppMonitorInputConfig> {
    if (raw == null) return emptyList()
    return (raw as List<*>).mapNotNull { item ->
        val map = item as? Map<String, Any> ?: return@mapNotNull null
        val name = (map["name"] as? String)?.trim().orEmpty()
        if (name.isEmpty()) return@mapNotNull null
        val defaultIntervalMs =
            parseDurationMillisOrNull(map["checkInterval"])
                ?.coerceAtLeast(AppMonitorInputConfig.MIN_CHECK_INTERVAL_MS)
                ?: AppMonitorInputConfig.DEFAULT_CHECK_INTERVAL_MS
        val targets = parseAppMonitorTargets(map["targets"])
        AppMonitorInputConfig(
            name = name,
            deviceName = (map["deviceName"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
            enabled = map["enabled"] as? Boolean ?: true,
            checkIntervalMs = defaultIntervalMs,
            targets = targets,
            whenCondition = map["when"] as? String,
            deny = map["deny"] as? String,
            plugins = parseInputPluginConfig(map["plugins"] as? Map<String, Any>),
        )
    }
}

private fun parseAppMonitorTargets(raw: Any?): List<AppMonitorTargetConfig> {
    val list = raw as? List<*> ?: return emptyList()
    val usedIds = hashSetOf<String>()
    return list.mapIndexedNotNull { idx, item ->
        val map = item as? Map<*, *> ?: return@mapIndexedNotNull null
        val pkg = (map["packageName"] as? String)?.trim().orEmpty()
        val name = (map["name"] as? String)?.trim().orEmpty().ifEmpty { pkg }
        if (name.isEmpty() && pkg.isEmpty()) return@mapIndexedNotNull null
        val rawId =
            (map["id"] as? String)?.trim().orEmpty()
                .ifEmpty { pkg.ifEmpty { name } }
        val uniqueId = if (usedIds.add(rawId)) rawId else "${rawId}#${idx + 1}"
        AppMonitorTargetConfig(
            id = uniqueId,
            name = name,
            packageName = pkg,
            enabled = map["enabled"] as? Boolean ?: true,
            checkIntervalMs = parseDurationMillisOrNull(map["checkInterval"]),
            checkNotification = map["checkNotification"] as? Boolean ?: true,
            filePathTemplate = (map["filePathTemplate"] as? String)?.trim().orEmpty(),
            maxFileAgeSeconds = parseDurationSecondsOrZero(map["maxFileAgeSeconds"]),
            tcpHost = (map["tcpHost"] as? String)?.trim().orEmpty(),
            tcpPort = (map["tcpPort"] as? Number)?.toInt()?.coerceIn(0, 65535) ?: 0,
            emitEvent = parseEmitEvent(map["emitEvent"] as? String),
            failureThreshold = (map["failureThreshold"] as? Number)?.toInt()?.coerceIn(1, 20) ?: 1,
            notifyOnError = map["notifyOnError"] as? Boolean ?: true,
            popup = parseAppMonitorPopup(map["popup"]),
        )
    }
}

private fun parseAppMonitorPopup(raw: Any?): AppMonitorPopupConfig? {
    val map = raw as? Map<*, *> ?: return null
    val defaults = AppMonitorPopupConfig()
    val fields =
        (map["fields"] as? List<*>)?.mapNotNull { entry ->
            val f = entry as? Map<*, *> ?: return@mapNotNull null
            val key = (f["key"] as? String)?.trim().orEmpty()
            val value = (f["value"] as? String)?.trim().orEmpty()
            if (key.isEmpty()) return@mapNotNull null
            AppMonitorPopupFieldConfig(key = key, value = value)
        } ?: emptyList()

    return AppMonitorPopupConfig(
        enabled = map["enabled"] as? Boolean ?: defaults.enabled,
        mode = parsePopupMode(map["mode"] as? String),
        repeatIntervalMs =
            parseDurationMillisOrNull(map["repeatInterval"])
                ?.coerceAtLeast(AppMonitorPopupConfig.MIN_REPEAT_INTERVAL_MS)
                ?: defaults.repeatIntervalMs,
        notifyOnRecover = map["notifyOnRecover"] as? Boolean ?: defaults.notifyOnRecover,
        snoozeDurationMs =
            parseDurationMillisOrNull(map["snoozeDuration"])
                ?.coerceAtLeast(AppMonitorPopupConfig.MIN_SNOOZE_DURATION_MS)
                ?: defaults.snoozeDurationMs,
        showOpenApp = map["showOpenApp"] as? Boolean ?: defaults.showOpenApp,
        showRecheck = map["showRecheck"] as? Boolean ?: defaults.showRecheck,
        showSnooze = map["showSnooze"] as? Boolean ?: defaults.showSnooze,
        openAppLabel = (map["openAppLabel"] as? String)?.takeIf { it.isNotBlank() } ?: defaults.openAppLabel,
        recheckLabel = (map["recheckLabel"] as? String)?.takeIf { it.isNotBlank() } ?: defaults.recheckLabel,
        snoozeLabel = (map["snoozeLabel"] as? String)?.takeIf { it.isNotBlank() } ?: defaults.snoozeLabel,
        dismissLabel = (map["dismissLabel"] as? String)?.takeIf { it.isNotBlank() } ?: defaults.dismissLabel,
        onlineTitle = (map["onlineTitle"] as? String)?.takeIf { it.isNotBlank() } ?: defaults.onlineTitle,
        onlineMessage = (map["onlineMessage"] as? String)?.takeIf { it.isNotBlank() } ?: defaults.onlineMessage,
        warningTitle = (map["warningTitle"] as? String)?.takeIf { it.isNotBlank() } ?: defaults.warningTitle,
        warningMessage = (map["warningMessage"] as? String)?.takeIf { it.isNotBlank() } ?: defaults.warningMessage,
        fields = fields,
    )
}

private fun parsePopupMode(raw: String?): AppMonitorPopupMode =
    when (raw?.trim()?.lowercase()) {
        "periodic" -> AppMonitorPopupMode.PERIODIC
        else -> AppMonitorPopupMode.ON_ERROR
    }

private fun parseEmitEvent(raw: String?): AppMonitorEmitEvent =
    when (raw?.trim()?.lowercase()) {
        "onerror", "on_error" -> AppMonitorEmitEvent.ON_ERROR
        "always" -> AppMonitorEmitEvent.ALWAYS
        "never" -> AppMonitorEmitEvent.NEVER
        else -> AppMonitorEmitEvent.ON_CHANGE
    }

private fun parseDurationMillisOrNull(raw: Any?): Long? =
    when (raw) {
        is Number -> raw.toLong().takeIf { it > 0L }?.let { it * 1000L }
        is String -> {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                null
            } else {
                val asLong = trimmed.toLongOrNull()
                if (asLong != null) {
                    asLong.takeIf { it > 0L }?.let { it * 1000L }
                } else {
                    runCatching { Duration(trimmed).millis }.getOrNull()?.takeIf { it > 0L }
                }
            }
        }
        else -> null
    }

private fun parseDurationSecondsOrZero(raw: Any?): Long =
    when (raw) {
        is Number -> raw.toLong().coerceAtLeast(0L)
        is String -> {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) {
                0L
            } else {
                trimmed.toLongOrNull()?.coerceAtLeast(0L)
                    ?: runCatching { (Duration(trimmed).millis / 1000L).coerceAtLeast(0L) }.getOrDefault(0L)
            }
        }
        else -> 0L
    }
