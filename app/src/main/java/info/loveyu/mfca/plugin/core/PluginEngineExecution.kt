package info.loveyu.mfca.plugin.core

import info.loveyu.mfca.util.LogManager
import org.json.JSONObject

/**
 * 插件引擎 JSON 响应解析与前后置串行/并行管道编排辅助。
 */
internal object PluginEngineCodec {
    internal fun parseAction(output: String): PluginAction {
        return try {
            val obj = JSONObject(output)
            when (obj.optString("action", "modify").lowercase()) {
                "pass" -> PluginAction.PASS
                "drop" -> PluginAction.DROP
                else -> PluginAction.MODIFY
            }
        } catch (_: Exception) {
            PluginAction.MODIFY
        }
    }

    internal fun extractLogs(output: String): List<PluginLogEntry>? {
        return try {
            val obj = JSONObject(output)
            val arr = obj.optJSONArray("logs") ?: return null
            if (arr.length() == 0) return null
            (0 until arr.length()).map { i ->
                val e = arr.getJSONObject(i)
                PluginLogEntry(
                    level = e.optString("level", "info"),
                    message = e.optString("message", ""),
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    internal fun applyResult(
        current: PluginAppliedResult?,
        output: String,
    ): PluginAppliedResult? {
        return try {
            val obj = JSONObject(output)
            val newDataB64 = obj.optString("dataBase64", "").takeIf { it.isNotEmpty() }
            val newRespBody = obj.optString("responseBody", "").takeIf { it.isNotEmpty() }
            PluginAppliedResult(
                dataBase64 = newDataB64 ?: current?.dataBase64,
                headers = obj.optJSONObject("headers")?.let { h ->
                    (current?.headers ?: emptyMap()) + h.keys().asSequence().associateWith { h.optString(it) }
                } ?: current?.headers,
                metadata = obj.optJSONObject("metadata")?.let { m ->
                    (current?.metadata ?: emptyMap()) + m.keys().asSequence().associateWith { m.optString(it) }
                } ?: current?.metadata,
                statusCode = obj.optInt("statusCode", -1).takeIf { it > 0 } ?: current?.statusCode,
                responseBody = newRespBody ?: current?.responseBody,
                responseHeaders = obj.optJSONObject("responseHeaders")?.let { rh ->
                    (current?.responseHeaders ?: emptyMap()) + rh.keys().asSequence().associateWith { rh.optString(it) }
                } ?: current?.responseHeaders,
            )
        } catch (_: Exception) {
            current
        }
    }
}

internal fun PluginEngine.runFrontSlots(
    slots: List<Int>,
    inputJsonProvider: (Int, PluginAppliedResult?) -> String,
): PluginAppliedResult? {
    var result: PluginAppliedResult? = null
    for (slot in slots.sorted()) {
        if (slot !in 0 until PluginEngine.MAX_SLOTS) continue
        if (!isLoaded(slot)) continue
        if (getSlotCapabilities(slot) and PluginBase.CAP_FRONT == 0) {
            LogManager.logWarn("$prefix.Plugin", "Slot $slot CAP_FRONT not set")
            continue
        }
        val inputJson = inputJsonProvider(slot, result)
        val output = processSlot(slot, inputJson) ?: continue
        collectLogs(slot, output)
        when (PluginEngineCodec.parseAction(output)) {
            PluginAction.MODIFY -> {
                slotStats[slot].modifyCount++
                result = PluginEngineCodec.applyResult(result, output)
            }
            PluginAction.DROP -> {
                slotStats[slot].dropCount++
                flushLogs()
                return PluginAppliedResult(dropped = true)
            }
            PluginAction.PASS -> {
                slotStats[slot].passCount++
            }
        }
    }
    flushLogs()
    return result
}

internal fun PluginEngine.runRearSlots(
    slots: List<Int>,
    inputJsonProvider: (Int, PluginAppliedResult?) -> String,
): PluginAppliedResult? {
    var result: PluginAppliedResult? = null
    for (slot in slots.sorted()) {
        if (slot !in 0 until PluginEngine.MAX_SLOTS) continue
        if (!isLoaded(slot)) continue
        if (getSlotCapabilities(slot) and PluginBase.CAP_REAR == 0) {
            LogManager.logWarn("$prefix.Plugin", "Slot $slot CAP_REAR not set")
            continue
        }
        val inputJson = inputJsonProvider(slot, result)
        val output = processSlot(slot, inputJson) ?: continue
        collectLogs(slot, output)
        when (PluginEngineCodec.parseAction(output)) {
            PluginAction.MODIFY -> {
                slotStats[slot].modifyCount++
                result = PluginEngineCodec.applyResult(result, output)
            }
            PluginAction.PASS, PluginAction.DROP -> {
                slotStats[slot].passCount++
            }
        }
    }
    flushLogs()
    return result
}
