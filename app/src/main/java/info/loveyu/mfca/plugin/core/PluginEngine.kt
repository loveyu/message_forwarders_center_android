package info.loveyu.mfca.plugin.core

import android.content.Context
import info.loveyu.mfca.config.models.PluginSlotConfig
import info.loveyu.mfca.plugin.PluginManager
import info.loveyu.mfca.util.LogManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.File

class PluginEngine(
    private val context: Context,
    private val prefix: String,
    private val slotFactory: (Int) -> PluginBase,
) {
    companion object {
        const val MAX_SLOTS = 10
    }

    private val plugins = arrayOfNulls<PluginBase?>(MAX_SLOTS)
    private val slotCaps = IntArray(MAX_SLOTS)
    private val slotErrors = arrayOfNulls<String?>(MAX_SLOTS)
    val slotStats = Array(MAX_SLOTS) { SlotStats() }

    private val logScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val pendingLogs = mutableListOf<Pair<Int, PluginLogEntry>>()
    private val logLock = Any()

    fun pluginNameForSlot(slot: Int): String = "${prefix}_plugin_slot_$slot"

    fun getInstalledPath(slot: Int): File {
        val canonical = PluginManager.getInstalledPath(context, pluginNameForSlot(slot))
        if (canonical.exists()) return canonical
        // 向后兼容旧命名（无 _plugin 后缀）
        val abi = PluginManager.deviceAbi
        val legacy =
            File(context.filesDir, "plugins/${prefix}_plugin_slot_$slot/$abi")
                .resolve("lib${prefix}_plugin_slot_$slot.so")
        return if (legacy.exists()) legacy else canonical
    }

    /**
     * 按配置自动安装/更新插件 .so（仅在未安装或 URL 变更时执行下载/复制）。
     */
    fun installConfiguredSlots(
        slotConfigs: List<PluginSlotConfig>,
        downloadProxy: String? = null,
    ) {
        if (slotConfigs.isEmpty()) return
        for (cfg in slotConfigs) {
            if (cfg.slot !in 0 until MAX_SLOTS || cfg.url.isBlank()) continue
            val pluginName = pluginNameForSlot(cfg.slot)
            if (PluginManager.isInstalledFrom(context, pluginName, cfg.url)) {
                continue
            }
            val alreadyLoaded = plugins[cfg.slot] != null
            try {
                runBlocking(Dispatchers.IO) {
                    PluginManager.installPlugin(
                        context = context,
                        pluginName = pluginName,
                        url = cfg.url,
                        proxyAddress = downloadProxy,
                    )
                }
                if (alreadyLoaded) {
                    LogManager.logWarn(
                        "$prefix.Plugin",
                        "Slot ${cfg.slot} .so updated on disk; restart service process to reload native library",
                    )
                }
            } catch (e: Exception) {
                slotErrors[cfg.slot] = "安装失败: ${e.message}"
                LogManager.logError(
                    "$prefix.Plugin",
                    "Failed to install slot ${cfg.slot} from ${cfg.url}: ${e.message}",
                )
            }
        }
    }

    private val slotLocks = Array(MAX_SLOTS) { java.util.concurrent.locks.ReentrantLock() }

    fun loadPlugin(slot: Int): Boolean {
        if (slot !in 0 until MAX_SLOTS) return false
        val soFile = getInstalledPath(slot)
        if (!soFile.exists()) {
            slotErrors[slot] = "插件文件不存在: ${soFile.name}"
            return false
        }
        val lock = slotLocks[slot]
        lock.lock()
        return try {
            if (plugins[slot] != null) return true
            val plugin = slotFactory(slot)
            plugin.load(soFile.absolutePath)
            slotCaps[slot] = plugin.getCapabilities()
            plugins[slot] = plugin
            slotErrors[slot] = null
            LogManager.logDebug("$prefix.Plugin", "Loaded slot $slot: caps=${slotCaps[slot]}")
            true
        } catch (e: LinkageError) {
            slotErrors[slot] = "原生库加载失败: ${e.message}"
            LogManager.logError("$prefix.Plugin", "LinkageError loading slot $slot: ${e.message}")
            false
        } catch (e: Exception) {
            slotErrors[slot] = "加载失败: ${e.message}"
            LogManager.logError("$prefix.Plugin", "Failed to load slot $slot: ${e.message}")
            false
        } finally {
            lock.unlock()
        }
    }

    fun loadConfiguredSlots(slots: List<Int>) {
        slots.distinct().sorted().forEach { loadPlugin(it) }
    }

    fun processSerial(
        inputJsonBuilder: (Int) -> String,
        slots: List<Int>,
    ): PluginAppliedResult? {
        var result: PluginAppliedResult? = null
        for (slot in slots.sorted()) {
            if (slot !in 0 until MAX_SLOTS) continue
            val plugin = plugins[slot] ?: continue
            if (slotCaps[slot] and PluginBase.CAP_FRONT == 0) {
                LogManager.logWarn("$prefix.Plugin", "Slot $slot CAP_FRONT not set")
                continue
            }
            val inputJson = inputJsonBuilder(slot)
            val output = processSlot(slot, inputJson) ?: continue
            collectLogs(slot, output)
            when (parseAction(output)) {
                PluginAction.MODIFY -> {
                    slotStats[slot].modifyCount++
                    result = applyResult(result, output)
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

    fun processParallel(
        baseJson: String,
        slots: List<Int>,
    ): PluginAppliedResult? {
        var result: PluginAppliedResult? = null
        for (slot in slots.sorted()) {
            if (slot !in 0 until MAX_SLOTS) continue
            val plugin = plugins[slot] ?: continue
            if (slotCaps[slot] and PluginBase.CAP_FRONT == 0) {
                LogManager.logWarn("$prefix.Plugin", "Slot $slot CAP_FRONT not set")
                continue
            }
            val output = processSlot(slot, baseJson) ?: continue
            collectLogs(slot, output)
            when (parseAction(output)) {
                PluginAction.MODIFY -> {
                    slotStats[slot].modifyCount++
                    result = applyResult(null, output)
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

    fun processRearSerial(
        inputJsonBuilder: (Int) -> String,
        slots: List<Int>,
    ): PluginAppliedResult? {
        var result: PluginAppliedResult? = null
        for (slot in slots.sorted()) {
            if (slot !in 0 until MAX_SLOTS) continue
            val plugin = plugins[slot] ?: continue
            if (slotCaps[slot] and PluginBase.CAP_REAR == 0) {
                LogManager.logWarn("$prefix.Plugin", "Slot $slot CAP_REAR not set")
                continue
            }
            val inputJson = inputJsonBuilder(slot)
            val output = processSlot(slot, inputJson) ?: continue
            collectLogs(slot, output)
            when (parseAction(output)) {
                PluginAction.MODIFY -> {
                    slotStats[slot].modifyCount++
                    result = applyResult(result, output)
                }
                PluginAction.PASS, PluginAction.DROP -> {
                    slotStats[slot].passCount++
                }
            }
        }
        flushLogs()
        return result
    }

    fun processRearParallel(
        baseJson: String,
        slots: List<Int>,
    ): PluginAppliedResult? {
        var result: PluginAppliedResult? = null
        for (slot in slots.sorted()) {
            if (slot !in 0 until MAX_SLOTS) continue
            val plugin = plugins[slot] ?: continue
            if (slotCaps[slot] and PluginBase.CAP_REAR == 0) {
                LogManager.logWarn("$prefix.Plugin", "Slot $slot CAP_REAR not set")
                continue
            }
            val output = processSlot(slot, baseJson) ?: continue
            collectLogs(slot, output)
            when (parseAction(output)) {
                PluginAction.MODIFY -> {
                    slotStats[slot].modifyCount++
                    result = applyResult(null, output)
                }
                PluginAction.PASS, PluginAction.DROP -> {
                    slotStats[slot].passCount++
                }
            }
        }
        flushLogs()
        return result
    }

    fun isLoaded(slot: Int): Boolean = slot in 0 until MAX_SLOTS && plugins[slot] != null

    fun getSlotCapabilities(slot: Int): Int = if (slot in 0 until MAX_SLOTS) slotCaps[slot] else 0

    fun getSlotError(slot: Int): String? = if (slot in 0 until MAX_SLOTS) slotErrors[slot] else null

    fun unloadAll() {
        for (i in 0 until MAX_SLOTS) {
            val lock = slotLocks[i]
            lock.lock()
            try {
                plugins[i] = null
                slotCaps[i] = 0
                slotErrors[i] = null
                slotStats[i] = SlotStats()
            } finally {
                lock.unlock()
            }
        }
        synchronized(logLock) { pendingLogs.clear() }
        logScope.cancel()
    }

    // ── internal ──

    private fun processSlot(slot: Int, json: String): String? {
        if (slot !in 0 until MAX_SLOTS) return null
        val lock = slotLocks[slot]
        lock.lock()
        try {
            val plugin = plugins[slot] ?: return null
            val st = slotStats[slot]
            st.callCount++
            val t0 = System.currentTimeMillis()
            val result =
                try {
                    plugin.process(json)
                } catch (e: LinkageError) {
                    st.errorCount++
                    LogManager.logError("$prefix.Plugin", "Slot $slot linkage error: ${e.message}")
                    null
                } catch (e: Exception) {
                    st.errorCount++
                    LogManager.logWarn("$prefix.Plugin", "Slot $slot error: ${e.message}")
                    null
                }
            st.totalTimeMs += System.currentTimeMillis() - t0
            return result
        } finally {
            lock.unlock()
        }
    }

    private fun collectLogs(slot: Int, output: String) {
        val entries = extractLogs(output) ?: return
        synchronized(logLock) {
            pendingLogs.addAll(entries.map { slot to it })
        }
    }

    private fun flushLogs() {
        val batch: List<Pair<Int, PluginLogEntry>>
        synchronized(logLock) {
            if (pendingLogs.isEmpty()) return
            batch = pendingLogs.toList()
            pendingLogs.clear()
        }
        logScope.launch {
            batch.forEach { (slot, entry) ->
                val tag = "$prefix.Plugin.$slot"
                when (entry.level.lowercase()) {
                    "error" -> LogManager.logError(tag, entry.message)
                    "warn" -> LogManager.logWarn(tag, entry.message)
                    "info" -> LogManager.logInfo(tag, entry.message)
                    else -> LogManager.logDebug(tag, entry.message)
                }
            }
        }
    }

    private fun parseAction(output: String): PluginAction {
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

    private fun extractLogs(output: String): List<PluginLogEntry>? {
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

    private fun applyResult(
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
