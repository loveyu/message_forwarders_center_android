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
import org.json.JSONTokener
import java.io.File

class PluginEngine(
    private val context: Context,
    internal val prefix: String,
    private val slotFactory: (Int) -> PluginBase,
) {
    companion object {
        const val MAX_SLOTS = 10
        // 进程级已 dlopen 的 .so 路径集合，配置热重载新建 PluginEngine 时仍可准确识别需重启进程的替换更新
        private val loadedSoPaths = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    }

    private val plugins = arrayOfNulls<PluginBase?>(MAX_SLOTS)
    private val slotCaps = IntArray(MAX_SLOTS)
    private val slotErrors = arrayOfNulls<String?>(MAX_SLOTS)
    private val slotConfigErrors = arrayOfNulls<String?>(MAX_SLOTS)
    @Volatile private var configuredSlots: Map<Int, PluginSlotConfig> = emptyMap()
    @Volatile private var configuredDownloadProxy: String? = null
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
            val installedPath = getInstalledPath(cfg.slot)
            val canonicalInstalledPath = runCatching { installedPath.canonicalPath }.getOrDefault(installedPath.absolutePath)
            val alreadyLoaded = plugins[cfg.slot] != null || canonicalInstalledPath in loadedSoPaths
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
                val safeMsg = info.loveyu.mfca.util.SensitiveRedactor.redactText(e.message.orEmpty())
                slotErrors[cfg.slot] = "安装失败: $safeMsg"
                LogManager.logError(
                    "$prefix.Plugin",
                    "Failed to install slot ${cfg.slot} from ${info.loveyu.mfca.util.SensitiveRedactor.redactUrl(cfg.url)}: $safeMsg",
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
            loadedSoPaths.add(runCatching { soFile.canonicalPath }.getOrDefault(soFile.absolutePath))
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

    /**
     * 在插件加载完成后应用各槽位的 configUrl 配置：
     * - 已有同源本地缓存时直接读缓存并推送（断网秒启、不触发远端请求）；
     * - 无缓存或 configUrl 变更时拉取一次远端配置并缓存；拉取失败时保留旧缓存兜底。
     */
    fun applyConfiguredSlotConfigs(
        slotConfigs: List<PluginSlotConfig>,
        downloadProxy: String? = null,
    ) {
        configuredSlots = slotConfigs.filter { it.slot in 0 until MAX_SLOTS }.associateBy { it.slot }
        configuredDownloadProxy = downloadProxy

        for (cfg in slotConfigs) {
            if (cfg.slot !in 0 until MAX_SLOTS || cfg.configUrl.isBlank()) continue
            val pluginName = pluginNameForSlot(cfg.slot)
            val cachedMatches = PluginManager.isConfigCachedFor(context, pluginName, cfg.configUrl)
            val rawJson =
                if (cachedMatches) {
                    slotConfigErrors[cfg.slot] = null
                    PluginManager.readCachedConfig(context, pluginName)
                } else {
                    val refreshed =
                        runBlocking(Dispatchers.IO) {
                            PluginManager.refreshPluginConfig(
                                context = context,
                                pluginName = pluginName,
                                configUrl = cfg.configUrl,
                                headers = cfg.configHeaders,
                                proxyAddress = downloadProxy,
                            )
                        }
                    refreshed.fold(
                        onSuccess = { text ->
                            slotConfigErrors[cfg.slot] = null
                            text
                        },
                        onFailure = { err ->
                            slotConfigErrors[cfg.slot] = "配置拉取失败: ${err.message}"
                            LogManager.logError(
                                "$prefix.Plugin",
                                "Failed to fetch config for slot ${cfg.slot}: ${err.message}",
                            )
                            // 远端失败时尝试回退旧缓存
                            PluginManager.readCachedConfig(context, pluginName)
                        },
                    )
                }
            if (!rawJson.isNullOrBlank()) {
                pushSlotConfig(cfg.slot, rawJson)
            }
        }
    }

    /**
     * 手动强制刷新指定槽位（或全部已配置 configUrl 的槽位）的远程配置，并热下发到已加载插件。
     */
    fun refreshConfiguredSlotConfigs(targetSlot: Int? = null): List<SlotConfigRefreshResult> {
        val targets =
            configuredSlots.values
                .filter { it.configUrl.isNotBlank() && (targetSlot == null || it.slot == targetSlot) }
                .sortedBy { it.slot }
        if (targets.isEmpty()) return emptyList()

        return targets.map { cfg ->
            val pluginName = pluginNameForSlot(cfg.slot)
            val refreshLock = configRefreshLocks.computeIfAbsent(cfg.slot) { Any() }
            synchronized(refreshLock) {
                val refreshed =
                    runBlocking(Dispatchers.IO) {
                        PluginManager.refreshPluginConfig(
                            context = context,
                            pluginName = pluginName,
                            configUrl = cfg.configUrl,
                            headers = cfg.configHeaders,
                            proxyAddress = configuredDownloadProxy,
                        )
                    }
                refreshed.fold(
                    onSuccess = { text ->
                        val pushed = pushSlotConfig(cfg.slot, text)
                        if (pushed || plugins[cfg.slot] == null) {
                            slotConfigErrors[cfg.slot] = null
                        }
                        val file = PluginManager.getConfigPath(context, pluginName)
                        SlotConfigRefreshResult(
                            slot = cfg.slot,
                            pluginName = pluginName,
                            success = pushed || plugins[cfg.slot] == null,
                            pushed = pushed,
                            sizeBytes = if (file.exists()) file.length() else text.toByteArray(Charsets.UTF_8).size.toLong(),
                            updatedMs = if (file.exists()) file.lastModified() else System.currentTimeMillis(),
                            error = slotConfigErrors[cfg.slot],
                        )
                    },
                    onFailure = { err ->
                        val msg = "配置拉取失败: ${err.message}"
                        slotConfigErrors[cfg.slot] = msg
                        LogManager.logError("$prefix.Plugin", "Manual config refresh failed for slot ${cfg.slot}: ${err.message}")
                        val file = PluginManager.getConfigPath(context, pluginName)
                        SlotConfigRefreshResult(
                            slot = cfg.slot,
                            pluginName = pluginName,
                            success = false,
                            pushed = false,
                            sizeBytes = if (file.exists()) file.length() else 0L,
                            updatedMs = if (file.exists()) file.lastModified() else 0L,
                            error = msg,
                        )
                    },
                )
            }
        }
    }

    private val configRefreshLocks = java.util.concurrent.ConcurrentHashMap<Int, Any>()

    /**
     * 通过统一 JSON 协议向已加载槽位发送 `type: "config"` 控制消息（不计入业务统计）。
     */
    fun pushSlotConfig(slot: Int, rawConfigJson: String): Boolean {
        if (slot !in 0 until MAX_SLOTS) return false
        val payload =
            try {
                val parsed = JSONTokener(rawConfigJson).nextValue()
                JSONObject().apply {
                    put("version", 1)
                    put("type", "config")
                    put("config", parsed)
                }.toString()
            } catch (e: Exception) {
                slotConfigErrors[slot] = "配置 JSON 无效: ${e.message}"
                LogManager.logError("$prefix.Plugin", "Invalid config JSON for slot $slot: ${e.message}")
                return false
            }

        val lock = slotLocks[slot]
        lock.lock()
        val output =
            try {
                val plugin = plugins[slot] ?: return false
                plugin.process(payload)
            } catch (e: LinkageError) {
                slotConfigErrors[slot] = "配置下发失败(LinkageError): ${e.message}"
                LogManager.logError("$prefix.Plugin", "Slot $slot config push linkage error: ${e.message}")
                return false
            } catch (e: Exception) {
                slotConfigErrors[slot] = "配置下发失败: ${e.message}"
                LogManager.logError("$prefix.Plugin", "Slot $slot config push error: ${e.message}")
                return false
            } finally {
                lock.unlock()
            }
        if (output != null) {
            collectLogs(slot, output)
            flushLogs()
        }
        return true
    }

    fun processSerial(
        inputJsonBuilder: (Int, PluginAppliedResult?) -> String,
        slots: List<Int>,
    ): PluginAppliedResult? = runFrontSlots(slots, inputJsonBuilder)

    fun processParallel(
        baseJson: String,
        slots: List<Int>,
    ): PluginAppliedResult? = runFrontSlots(slots) { _, _ -> baseJson }

    fun processRearSerial(
        inputJsonBuilder: (Int, PluginAppliedResult?) -> String,
        slots: List<Int>,
    ): PluginAppliedResult? = runRearSlots(slots, inputJsonBuilder)

    fun processRearParallel(
        baseJson: String,
        slots: List<Int>,
    ): PluginAppliedResult? = runRearSlots(slots) { _, _ -> baseJson }

    fun isLoaded(slot: Int): Boolean = slot in 0 until MAX_SLOTS && plugins[slot] != null

    fun getSlotCapabilities(slot: Int): Int = if (slot in 0 until MAX_SLOTS) slotCaps[slot] else 0

    fun getSlotError(slot: Int): String? = if (slot in 0 until MAX_SLOTS) slotErrors[slot] else null

    fun getSlotConfigError(slot: Int): String? = if (slot in 0 until MAX_SLOTS) slotConfigErrors[slot] else null

    fun unloadAll() {
        for (i in 0 until MAX_SLOTS) {
            val lock = slotLocks[i]
            lock.lock()
            try {
                plugins[i] = null
                slotCaps[i] = 0
                slotErrors[i] = null
                slotConfigErrors[i] = null
                slotStats[i] = SlotStats()
            } finally {
                lock.unlock()
            }
        }
        configuredSlots = emptyMap()
        configuredDownloadProxy = null
        synchronized(logLock) { pendingLogs.clear() }
        logScope.cancel()
    }

    // ── internal ──

    internal fun processSlot(slot: Int, json: String): String? {
        if (slot !in 0 until MAX_SLOTS) return null
        val lock = slotLocks[slot]
        lock.lock()
        try {
            val plugin = plugins[slot] ?: return null
            val st = slotStats[slot]
            st.incCall()
            val t0 = System.currentTimeMillis()
            val result =
                try {
                    plugin.process(json)
                } catch (e: LinkageError) {
                    st.incError()
                    LogManager.logError("$prefix.Plugin", "Slot $slot linkage error: ${e.message}")
                    null
                } catch (e: Exception) {
                    st.incError()
                    LogManager.logWarn("$prefix.Plugin", "Slot $slot error: ${e.message}")
                    null
                }
            st.addTimeMs(System.currentTimeMillis() - t0)
            return result
        } finally {
            lock.unlock()
        }
    }

    internal fun collectLogs(slot: Int, output: String) {
        val entries = PluginEngineCodec.extractLogs(output) ?: return
        synchronized(logLock) {
            pendingLogs.addAll(entries.map { slot to it })
        }
    }

    internal fun flushLogs() {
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
}
