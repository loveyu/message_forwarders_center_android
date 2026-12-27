package info.loveyu.mfca.link

import info.loveyu.mfca.util.LogManager

/**
 * [LinkManager] 的心跳保活、唤醒预算计算与切网探活逻辑，拆分以控制 [LinkManager] 文件规模。
 */
internal fun runMqttKeepAliveTick(links: Collection<Link>): Long? {
    val mqttLinks = links.filterIsInstance<MqttLink>()
    val pingSentIds = mutableSetOf<String>()
    mqttLinks.forEach { link ->
        if (link.onTick()) pingSentIds.add(link.id)
    }
    if (pingSentIds.isNotEmpty()) {
        mqttLinks.forEach { link ->
            if (link.id !in pingSentIds) link.coalesceKeepAliveIfWithinWindow()
        }
    }
    mqttLinks.forEach { link ->
        link.collectHeartbeatStatus()?.let { LogManager.logDebug("MQTT", it) }
    }
    return computeNextLinkWakeupDelayMs(links)
}

/** 计算所有已连接 MQTT/WS 链路距离下次保活唤醒的最短延迟（不触发实际 PINGREQ）。 */
internal fun computeNextLinkWakeupDelayMs(links: Collection<Link>): Long? {
    var nextDelayMs: Long? = null
    links.forEach { link ->
        val delayMs =
            when (link) {
                is MqttLink -> link.getDelayUntilNextKeepAliveCheck()
                is WebSocketLink -> link.getKeepAliveWakeupDelayMs()
                else -> null
            }
        if (delayMs != null) {
            nextDelayMs = nextDelayMs?.let { minOf(it, delayMs) } ?: delayMs
        }
    }
    return nextDelayMs
}

/** 切网时主动探活 MQTT 并断开非 MQTT 半开长连接以便立即重连。 */
internal fun handleActiveLinksOnNetworkSwitch(links: Collection<Link>) {
    links.forEach { link ->
        if (!link.isConnected()) return@forEach
        if (link is MqttLink) {
            link.triggerImmediateKeepAliveProbe("network_switched")
        } else {
            runCatching { link.disconnect() }
        }
    }
}

internal fun disconnectLinkCollection(targetLinks: Collection<Link>) {
    targetLinks.forEach { link ->
        try {
            link.disconnect()
        } catch (e: Exception) {
            LogManager.logError("LINK", "Error disconnecting ${link.id}: ${e.message}")
        }
    }
}
