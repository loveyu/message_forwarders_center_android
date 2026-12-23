package info.loveyu.mfca.debug

import android.content.Context
import info.loveyu.mfca.config.models.AppConfig
import info.loveyu.mfca.config.models.PluginSlotConfig
import info.loveyu.mfca.input.InputManager
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.process.M2mProcessManager
import info.loveyu.mfca.output.OutputManager
import info.loveyu.mfca.plugin.PluginManager
import info.loveyu.mfca.plugin.core.PluginBase
import info.loveyu.mfca.plugin.core.PluginEngine
import info.loveyu.mfca.plugin.core.SlotConfigRefreshResult
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.shell.CliPluginManager
import info.loveyu.mfca.syncthing.SyncthingPaths
import info.loveyu.mfca.syncthing.SyncthingPluginManager
import info.loveyu.mfca.util.SensitiveRedactor
import fi.iki.elonen.NanoHTTPD.Response.Status
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.round

/**
 * 远程调试 API：原生插件槽位状态、能力与运行统计处理器。
 */
internal class DebugApiPluginHandlers(
    private val context: Context,
) {
    fun handlePlugins(): ApiResult {
        val config = ForwardService.currentConfig
        val inputEngine = InputManager.getInputPluginEngine()
        val outputEngine = OutputManager.getOutputPluginEngine()

        val inputBindings = collectInputSlotBindings(config)
        val outputBindings = collectOutputSlotBindings(config)

        val inputItems =
            buildPluginSlotArray("input", "Input", inputEngine, config?.plugin?.input.orEmpty(), inputBindings)
        val outputItems =
            buildPluginSlotArray("output", "Output", outputEngine, config?.plugin?.output.orEmpty(), outputBindings)
        val coreItems = buildCorePluginArray(config)

        var totalSlots = 0
        var loadedSlots = 0
        var totalCalls = 0L
        var totalModify = 0L
        var totalDrop = 0L
        var totalPass = 0L
        var totalErrors = 0L

        fun accumulate(arr: JSONArray) {
            for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i)
                totalSlots++
                if (item.optBoolean("loaded")) loadedSlots++
                val stats = item.getJSONObject("stats")
                totalCalls += stats.optLong("callCount")
                totalModify += stats.optLong("modifyCount")
                totalDrop += stats.optLong("dropCount")
                totalPass += stats.optLong("passCount")
                totalErrors += stats.optLong("errorCount")
            }
        }
        accumulate(inputItems)
        accumulate(outputItems)

        val data =
            JSONObject().apply {
                put("abi", PluginManager.deviceAbi)
                put("downloadProxy", SensitiveRedactor.redactUrl(config?.plugin?.downloadProxy ?: ""))
                put(
                    "summary",
                    JSONObject().apply {
                        put("totalSlots", totalSlots)
                        put("loadedSlots", loadedSlots)
                        put("totalCalls", totalCalls)
                        put("totalModify", totalModify)
                        put("totalDrop", totalDrop)
                        put("totalPass", totalPass)
                        put("totalErrors", totalErrors)
                    },
                )
                put("input", inputItems)
                put("output", outputItems)
                put("core", coreItems)
            }
        return ApiResult.ok(data)
    }

    private fun buildCorePluginArray(config: AppConfig?): JSONArray {
        val result = JSONArray()

        // m2m 核心插件：已安装、配置了 plugin.m2mCore 或存在 inputs.m2m 时展示
        val m2mFile = PluginManager.getInstalledPath(context, "m2m")
        val m2mInstalled = m2mFile.exists() && m2mFile.length() > 0L
        val m2mConfiguredUrl = config?.plugin?.m2mCore?.trim().orEmpty()
        val m2mCandidates = config?.inputs?.m2m.orEmpty().map { it.name }
        val m2mState = M2mManager.state.value
        val runningCore = M2mProcessManager.current()
        if (m2mInstalled || m2mConfiguredUrl.isNotEmpty() || m2mCandidates.isNotEmpty()) {
            val running = runningCore != null || m2mState.runtimeStatus == M2mRuntimeStatus.running
            val loaded = runningCore?.core?.isLoaded() == true || running
            val version = runningCore?.core?.version()
            val errorMsg =
                if (m2mState.runtimeStatus == M2mRuntimeStatus.error) {
                    m2mState.statusMessage.takeIf { it.isNotBlank() }
                } else {
                    null
                }
            result.put(
                JSONObject().apply {
                    put("name", "m2m")
                    put("pluginName", m2mFile.name)
                    put("installed", m2mInstalled)
                    put("loaded", loaded)
                    put("running", running)
                    put("runtimeStatus", m2mState.runtimeStatus.name)
                    put("statusMessage", m2mState.statusMessage)
                    put("activeCandidate", m2mState.runningCandidateName ?: m2mState.activeCandidateName ?: JSONObject.NULL)
                    put("version", version ?: JSONObject.NULL)
                    put(
                        "configuredUrl",
                        m2mConfiguredUrl.takeIf { it.isNotEmpty() }?.let { SensitiveRedactor.redactUrl(it) } ?: "",
                    )
                    put("installedPath", m2mFile.absolutePath)
                    put("installedSizeBytes", if (m2mInstalled) m2mFile.length() else 0L)
                    put("installedModifiedMs", if (m2mInstalled) m2mFile.lastModified() else 0L)
                    put("boundComponents", JSONArray(m2mCandidates))
                    put("error", errorMsg ?: JSONObject.NULL)
                },
            )
        }

        // udp2raw 核心插件：已安装、配置了 plugin.udp2rawCore 或存在 inputs.udp2raw 时展示
        val udp2rawFile = PluginManager.getInstalledPath(context, "udp2raw")
        val udp2rawInstalled = udp2rawFile.exists() && udp2rawFile.length() > 0L
        val udp2rawConfiguredUrl = config?.plugin?.udp2rawCore?.trim().orEmpty()
        val udp2rawInputs = config?.inputs?.udp2raw.orEmpty().map { it.name }
        if (udp2rawInstalled || udp2rawConfiguredUrl.isNotEmpty() || udp2rawInputs.isNotEmpty()) {
            val runningInput = udp2rawInputs.firstOrNull { InputManager.getInputState(it) }
            val udp2rawRunning = runningInput != null
            val udp2rawError =
                udp2rawInputs.firstNotNullOfOrNull { name ->
                    InputManager.getInput(name)?.getError()?.takeIf { it.isNotBlank() }
                }
            val runtimeStatus =
                when {
                    udp2rawRunning -> "running"
                    udp2rawError != null -> "error"
                    udp2rawInstalled -> "installed"
                    else -> "missing"
                }
            result.put(
                JSONObject().apply {
                    put("name", "udp2raw")
                    put("pluginName", udp2rawFile.name)
                    put("installed", udp2rawInstalled)
                    put("loaded", udp2rawRunning)
                    put("running", udp2rawRunning)
                    put("runtimeStatus", runtimeStatus)
                    put("statusMessage", udp2rawError ?: "")
                    put("activeCandidate", runningInput ?: JSONObject.NULL)
                    put("version", JSONObject.NULL)
                    put(
                        "configuredUrl",
                        udp2rawConfiguredUrl.takeIf { it.isNotEmpty() }?.let { SensitiveRedactor.redactUrl(it) } ?: "",
                    )
                    put("installedPath", udp2rawFile.absolutePath)
                    put("installedSizeBytes", if (udp2rawInstalled) udp2rawFile.length() else 0L)
                    put("installedModifiedMs", if (udp2rawInstalled) udp2rawFile.lastModified() else 0L)
                    put("boundComponents", JSONArray(udp2rawInputs))
                    put("error", udp2rawError ?: JSONObject.NULL)
                },
            )
        }

        // cli 核心插件：提供 jq / ssh / git / sqlite3 / yq / dig 等终端扩展命令
        val cliFile = PluginManager.getInstalledPath(context, CliPluginManager.PLUGIN_NAME)
        val cliConfiguredUrl = config?.plugin?.cliCore?.trim().orEmpty()
        val cliStatus = CliPluginManager.getStatus(context)
        val cliRuntimeStatus =
            when {
                cliStatus.running -> "running"
                !cliStatus.error.isNullOrBlank() -> "error"
                cliStatus.installed -> "installed"
                else -> "missing"
            }
        result.put(
            JSONObject().apply {
                put("name", "cli")
                put("pluginName", cliFile.name)
                put("installed", cliStatus.installed)
                put("loaded", cliStatus.loaded)
                put("running", cliStatus.running)
                put("runtimeStatus", cliRuntimeStatus)
                put(
                    "statusMessage",
                    when {
                        cliStatus.running -> "已提供 ${cliStatus.commands.size} 条终端扩展命令"
                        !cliStatus.error.isNullOrBlank() -> cliStatus.error
                        else -> ""
                    },
                )
                put("activeCandidate", JSONObject.NULL)
                put("version", cliStatus.version ?: JSONObject.NULL)
                put(
                    "configuredUrl",
                    cliConfiguredUrl.takeIf { it.isNotEmpty() }?.let { SensitiveRedactor.redactUrl(it) } ?: "",
                )
                put("installedPath", cliFile.absolutePath)
                put("installedSizeBytes", cliStatus.soSizeBytes)
                put("installedModifiedMs", if (cliStatus.installed) cliFile.lastModified() else 0L)
                put("boundComponents", JSONArray(cliStatus.commands.map { it.name }))
                put("error", cliStatus.error ?: JSONObject.NULL)
            },
        )

        // syncthing 核心插件：独立进程 :syncthing 文件同步服务（高频轮询使用只读轻量探针，避免写盘/XML解析/HTTP ping）
        val stFile = PluginManager.getInstalledPath(context, SyncthingPaths.PLUGIN_NAME)
        val stConfiguredUrl = config?.plugin?.syncthingCore?.trim().orEmpty()
        val stStatus = SyncthingPluginManager.getLightweightPluginSummary(context)
        val stRuntimeStatus =
            when {
                stStatus.running -> "running"
                !stStatus.error.isNullOrBlank() -> "error"
                stStatus.installed -> "installed"
                else -> "missing"
            }
        result.put(
            JSONObject().apply {
                put("name", "syncthing")
                put("pluginName", stFile.name)
                put("installed", stStatus.installed)
                put("loaded", stStatus.loaded)
                put("running", stStatus.running)
                put("runtimeStatus", stRuntimeStatus)
                put(
                    "statusMessage",
                    when {
                        stStatus.running -> "Web GUI: 127.0.0.1:${stStatus.guiPort}"
                        !stStatus.error.isNullOrBlank() -> stStatus.error
                        else -> ""
                    },
                )
                put("activeCandidate", stStatus.deviceId ?: JSONObject.NULL)
                put("version", stStatus.version ?: JSONObject.NULL)
                put(
                    "configuredUrl",
                    stConfiguredUrl.takeIf { it.isNotEmpty() }?.let { SensitiveRedactor.redactUrl(it) } ?: "",
                )
                put("installedPath", stFile.absolutePath)
                put("installedSizeBytes", stStatus.soSizeBytes)
                put("installedModifiedMs", if (stStatus.installed) stFile.lastModified() else 0L)
                put("boundComponents", JSONArray(listOf("gui:${stStatus.guiPort}", "mode:${stStatus.controlMode.key}")))
                put("error", stStatus.error ?: JSONObject.NULL)
            },
        )

        return result
    }

    /**
     * 读取指定插件槽位当前缓存的配置文件内容与元信息。
     */
    fun handleGetPluginConfig(query: Map<String, String>): ApiResult {
        val kind = query["kind"]?.trim()?.lowercase()
        if (kind != "input" && kind != "output") {
            return ApiResult.error(Status.BAD_REQUEST, "参数 kind 必须为 input 或 output")
        }
        val slot = query["slot"]?.trim()?.toIntOrNull()
        if (slot == null || slot !in 0 until PluginEngine.MAX_SLOTS) {
            return ApiResult.error(Status.BAD_REQUEST, "参数 slot 必须在 0..9 之间")
        }

        val prefix = if (kind == "input") "Input" else "Output"
        val pluginName = "${prefix}_plugin_slot_$slot"
        val config = ForwardService.currentConfig
        val slotConfigs = if (kind == "input") config?.plugin?.input.orEmpty() else config?.plugin?.output.orEmpty()
        val slotConfig = slotConfigs.firstOrNull { it.slot == slot }
        val engine = if (kind == "input") InputManager.getInputPluginEngine() else OutputManager.getOutputPluginEngine()

        val configFile = PluginManager.getConfigPath(context, pluginName)
        val content = PluginManager.readCachedConfig(context, pluginName)
        val cached = content != null && configFile.exists()

        val data =
            JSONObject().apply {
                put("kind", kind)
                put("slot", slot)
                put("pluginName", pluginName)
                put("loaded", engine?.isLoaded(slot) == true)
                put(
                    "configUrl",
                    slotConfig?.configUrl?.takeIf { it.isNotBlank() }?.let { SensitiveRedactor.redactUrl(it) } ?: "",
                )
                put("hasConfigHeaders", slotConfig?.configHeaders?.isNotEmpty() == true)
                put("cached", cached)
                put("cachePath", configFile.absolutePath)
                put("sizeBytes", if (cached) configFile.length() else 0L)
                put("updatedMs", if (cached) configFile.lastModified() else 0L)
                put("error", engine?.getSlotConfigError(slot) ?: JSONObject.NULL)
                put("content", content ?: JSONObject.NULL)
            }
        return ApiResult.ok(data)
    }

    /**
     * 手动刷新已配置 configUrl 的插件远程配置并热下发到已加载槽位。
     */
    fun refreshPluginConfigs(kind: String? = null, slot: Int? = null): JSONObject {
        val items = JSONArray()
        var refreshedCount = 0
        var failedCount = 0

        fun collect(targetKind: String, results: List<SlotConfigRefreshResult>) {
            results.forEach { res ->
                if (res.success) refreshedCount++ else failedCount++
                items.put(
                    JSONObject().apply {
                        put("kind", targetKind)
                        put("slot", res.slot)
                        put("pluginName", res.pluginName)
                        put("success", res.success)
                        put("pushed", res.pushed)
                        put("sizeBytes", res.sizeBytes)
                        put("updatedMs", res.updatedMs)
                        put("error", res.error ?: JSONObject.NULL)
                    },
                )
            }
        }

        if (kind == null || kind == "input") {
            InputManager.getInputPluginEngine()?.refreshConfiguredSlotConfigs(slot)?.let {
                collect("input", it)
            }
        }
        if (kind == null || kind == "output") {
            OutputManager.getOutputPluginEngine()?.refreshConfiguredSlotConfigs(slot)?.let {
                collect("output", it)
            }
        }

        return JSONObject().apply {
            put("refreshedCount", refreshedCount)
            put("failedCount", failedCount)
            put("totalCount", refreshedCount + failedCount)
            put("items", items)
        }
    }

    private fun buildPluginSlotArray(
        kind: String,
        prefix: String,
        engine: PluginEngine?,
        slotConfigs: List<PluginSlotConfig>,
        bindings: Map<Int, List<String>>,
    ): JSONArray {
        val configBySlot = slotConfigs.associateBy { it.slot }
        val slots = linkedSetOf<Int>()
        slots.addAll(configBySlot.keys)
        slots.addAll(bindings.keys)
        for (slot in 0 until PluginEngine.MAX_SLOTS) {
            if (engine?.isLoaded(slot) == true) {
                slots.add(slot)
            } else {
                val installed = PluginManager.getInstalledPath(context, "${prefix}_plugin_slot_$slot")
                if (installed.exists()) slots.add(slot)
            }
        }

        return JSONArray().apply {
            slots.filter { it in 0 until PluginEngine.MAX_SLOTS }.sorted().forEach { slot ->
                val pluginName = "${prefix}_plugin_slot_$slot"
                val slotConfig = configBySlot[slot]
                val soFile = engine?.getInstalledPath(slot) ?: PluginManager.getInstalledPath(context, pluginName)
                val configFile = PluginManager.getConfigPath(context, pluginName)
                val configCached = configFile.exists() && configFile.length() > 0L
                val loaded = engine?.isLoaded(slot) == true
                val caps = engine?.getSlotCapabilities(slot) ?: 0
                val stats = engine?.slotStats?.getOrNull(slot)
                val callCount = stats?.callCount ?: 0L
                val totalTimeMs = stats?.totalTimeMs ?: 0L
                val avgTimeMs = if (callCount > 0L) round((totalTimeMs.toDouble() / callCount) * 100.0) / 100.0 else 0.0

                val capList =
                    JSONArray().apply {
                        if (caps and PluginBase.CAP_FRONT != 0) put("FRONT")
                        if (caps and PluginBase.CAP_REAR != 0) put("REAR")
                    }

                put(
                    JSONObject().apply {
                        put("kind", kind)
                        put("slot", slot)
                        put("pluginName", pluginName)
                        put("loaded", loaded)
                        put("installed", soFile.exists())
                        put("configuredUrl", slotConfig?.url?.let { SensitiveRedactor.redactUrl(it) } ?: "")
                        put("configUrl", slotConfig?.configUrl?.takeIf { it.isNotBlank() }?.let { SensitiveRedactor.redactUrl(it) } ?: "")
                        put("configCached", configCached)
                        put("configSizeBytes", if (configCached) configFile.length() else 0L)
                        put("configUpdatedMs", if (configCached) configFile.lastModified() else 0L)
                        put("configError", engine?.getSlotConfigError(slot) ?: JSONObject.NULL)
                        put("installedPath", soFile.absolutePath)
                        put("installedSizeBytes", if (soFile.exists()) soFile.length() else 0L)
                        put("installedModifiedMs", if (soFile.exists()) soFile.lastModified() else 0L)
                        put("capabilities", capList)
                        put("boundComponents", JSONArray(bindings[slot].orEmpty()))
                        put("error", engine?.getSlotError(slot) ?: JSONObject.NULL)
                        put(
                            "stats",
                            JSONObject().apply {
                                put("callCount", callCount)
                                put("modifyCount", stats?.modifyCount ?: 0L)
                                put("passCount", stats?.passCount ?: 0L)
                                put("dropCount", stats?.dropCount ?: 0L)
                                put("errorCount", stats?.errorCount ?: 0L)
                                put("totalTimeMs", totalTimeMs)
                                put("avgTimeMs", avgTimeMs)
                            },
                        )
                    },
                )
            }
        }
    }

    private fun collectInputSlotBindings(config: AppConfig?): Map<Int, List<String>> {
        if (config == null) return emptyMap()
        val result = linkedMapOf<Int, MutableSet<String>>()
        fun add(name: String, slots: List<Int>) {
            slots.forEach { slot -> result.getOrPut(slot) { linkedSetOf() }.add(name) }
        }
        config.inputs.http.forEach { it.plugins?.let { p -> add(it.name, p.front.slots + p.rear.slots) } }
        config.inputs.link.forEach { it.plugins?.let { p -> add(it.name, p.front.slots + p.rear.slots) } }
        config.inputs.notification.forEach { it.plugins?.let { p -> add(it.name, p.front.slots + p.rear.slots) } }
        config.inputs.action.forEach { it.plugins?.let { p -> add(it.name, p.front.slots + p.rear.slots) } }
        config.inputs.system.forEach { it.plugins?.let { p -> add(it.name, p.front.slots + p.rear.slots) } }
        config.inputs.appMonitor.forEach { it.plugins?.let { p -> add(it.name, p.front.slots + p.rear.slots) } }
        return result.mapValues { it.value.toList() }
    }

    private fun collectOutputSlotBindings(config: AppConfig?): Map<Int, List<String>> {
        if (config == null) return emptyMap()
        val result = linkedMapOf<Int, MutableSet<String>>()
        fun add(name: String, slots: List<Int>) {
            slots.forEach { slot -> result.getOrPut(slot) { linkedSetOf() }.add(name) }
        }
        config.outputs.http.forEach { it.plugins?.let { p -> add(it.name, p.front.slots) } }
        config.outputs.link.forEach { it.plugins?.let { p -> add(it.name, p.front.slots) } }
        config.outputs.internal.forEach { it.plugins?.let { p -> add(it.name, p.front.slots) } }
        return result.mapValues { it.value.toList() }
    }
}
