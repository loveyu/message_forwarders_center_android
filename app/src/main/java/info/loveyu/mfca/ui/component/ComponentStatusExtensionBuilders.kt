package info.loveyu.mfca.ui.component

import android.content.Context
import info.loveyu.mfca.config.models.AppConfig
import info.loveyu.mfca.config.models.PluginSlotConfig
import info.loveyu.mfca.input.InputManager
import info.loveyu.mfca.output.OutputManager
import info.loveyu.mfca.plugin.PluginManager
import info.loveyu.mfca.plugin.core.PluginBase
import info.loveyu.mfca.plugin.core.PluginEngine
import info.loveyu.mfca.script.EffectiveScriptSummary
import info.loveyu.mfca.script.ScriptRuntime
import info.loveyu.mfca.util.SensitiveRedactor
import kotlin.math.roundToInt

/** 构建原生插件槽位（Input / Output Slot 0-9）组件状态列表。 */
internal fun buildPluginStatuses(context: Context, config: AppConfig?): List<ComponentStatus> {
    val result = mutableListOf<ComponentStatus>()
    val inputBindings = collectInputSlotBindings(config)
    val outputBindings = collectOutputSlotBindings(config)

    result.addAll(
        buildSlotStatuses(
            context = context,
            direction = "Input",
            prefix = "Input",
            engine = InputManager.getInputPluginEngine(),
            slotConfigs = config?.plugin?.input.orEmpty(),
            bindings = inputBindings,
        ),
    )
    result.addAll(
        buildSlotStatuses(
            context = context,
            direction = "Output",
            prefix = "Output",
            engine = OutputManager.getOutputPluginEngine(),
            slotConfigs = config?.plugin?.output.orEmpty(),
            bindings = outputBindings,
        ),
    )
    return result
}

private fun buildSlotStatuses(
    context: Context,
    direction: String,
    prefix: String,
    engine: PluginEngine?,
    slotConfigs: List<PluginSlotConfig>,
    bindings: Map<Int, List<String>>,
): List<ComponentStatus> {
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

    return slots
        .filter { it in 0 until PluginEngine.MAX_SLOTS }
        .sorted()
        .map { slot ->
            val pluginName = "${prefix}_plugin_slot_$slot"
            val slotConfig = configBySlot[slot]
            val boundComponents = bindings[slot].orEmpty()
            val soFile =
                engine?.getInstalledPath(slot)
                    ?: PluginManager.getInstalledPath(context, pluginName)
            val installed = soFile.exists()
            val loaded = engine?.isLoaded(slot) == true
            val configFile = PluginManager.getConfigPath(context, pluginName)
            val configCached = configFile.exists() && configFile.length() > 0L

            val caps = engine?.getSlotCapabilities(slot) ?: 0
            val capLabels = buildList {
                if (caps and PluginBase.CAP_FRONT != 0) add("FRONT")
                if (caps and PluginBase.CAP_REAR != 0) add("REAR")
            }

            val stats = engine?.slotStats?.getOrNull(slot)
            val callCount = stats?.callCount?.coerceAtLeast(0L) ?: 0L
            val passCount = stats?.passCount?.coerceAtLeast(0L) ?: 0L
            val modifyCount = stats?.modifyCount?.coerceAtLeast(0L) ?: 0L
            val dropCount = stats?.dropCount?.coerceAtLeast(0L) ?: 0L
            val errorCount = stats?.errorCount?.coerceAtLeast(0L) ?: 0L
            val totalTimeMs = stats?.totalTimeMs?.coerceAtLeast(0L) ?: 0L
            val avgMs =
                if (callCount > 0L) {
                    (((totalTimeMs.toDouble() / callCount) * 10.0).roundToInt() / 10.0)
                        .coerceAtLeast(0.0)
                } else {
                    0.0
                }

            val errors =
                listOfNotNull(
                        engine?.getSlotError(slot)?.takeIf { it.isNotBlank() },
                        engine?.getSlotConfigError(slot)?.takeIf { it.isNotBlank() },
                    )
                    .distinct()
            val error = errors.takeIf { it.isNotEmpty() }?.joinToString("\n")

            val isEnabled = slotConfig != null || boundComponents.isNotEmpty() || loaded
            val notEnabledReason =
                when {
                    !isEnabled -> "已安装但未配置或绑定"
                    !loaded && !installed -> "插件二进制尚未安装"
                    !loaded -> "插件尚未加载"
                    else -> null
                }

            val details = buildString {
                append("Direction: $direction")
                append("\nSlot: $slot")
                if (capLabels.isNotEmpty()) {
                    append("\nCapabilities: ${capLabels.joinToString(", ")}")
                }
                if (boundComponents.isNotEmpty()) {
                    append("\nBound: ${boundComponents.joinToString(", ")}")
                }
                append("\nInstalled: ${if (installed) formatBytes(soFile.length()) else "No"}")
                if (callCount > 0L) {
                    append(
                        "\nCalls: $callCount (pass $passCount, mod $modifyCount, drop $dropCount, err $errorCount, avg ${avgMs}ms)",
                    )
                } else {
                    append("\nCalls: 0")
                }
                slotConfig?.configUrl?.takeIf { it.isNotBlank() }?.let { configUrl ->
                    append(
                        "\nConfig: ${if (configCached) "cached (${formatBytes(configFile.length())})" else "not cached"}",
                    )
                    append("\nConfig URL: ${SensitiveRedactor.redactUrl(configUrl)}")
                }
                slotConfig?.url?.takeIf { it.isNotBlank() }?.let { pluginUrl ->
                    append("\nPlugin URL: ${SensitiveRedactor.redactUrl(pluginUrl)}")
                }
            }

            ComponentStatus(
                id = "${direction.lowercase()}_slot_$slot",
                name = "$direction Slot $slot",
                type = ComponentType.PLUGIN,
                isEnabled = isEnabled,
                isRunning = loaded,
                notEnabledReason = notEnabledReason,
                details = details,
                error = error,
            )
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
    config.inputs.notification.forEach {
        it.plugins?.let { p -> add(it.name, p.front.slots + p.rear.slots) }
    }
    config.inputs.action.forEach {
        it.plugins?.let { p -> add(it.name, p.front.slots + p.rear.slots) }
    }
    config.inputs.system.forEach {
        it.plugins?.let { p -> add(it.name, p.front.slots + p.rear.slots) }
    }
    config.inputs.appMonitor.forEach {
        it.plugins?.let { p -> add(it.name, p.front.slots + p.rear.slots) }
    }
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

/** 构建 QuickJS 脚本组件状态列表。 */
internal fun buildScriptStatuses(context: Context): List<ComponentStatus> {
    val summaries =
        runCatching { ScriptRuntime.getInstance(context).listEffectiveScriptSummaries() }
            .getOrDefault(emptyList())
    return summaries.map(::toScriptComponentStatus)
}

private fun toScriptComponentStatus(item: EffectiveScriptSummary): ComponentStatus {
    val hasRemote = !item.contentUrl.isNullOrBlank()
    val error = item.remoteError?.takeIf { it.isNotBlank() }
    val isRunning = item.enabled && error == null && (!hasRemote || item.remoteCached)
    val notEnabledReason =
        when {
            !item.enabled -> "脚本规则已禁用"
            hasRemote && !item.remoteCached && error == null -> "远端脚本尚未缓存"
            else -> null
        }

    val details = buildString {
        append("Source: ${item.source}")
        append("\nEvents: ${item.events.joinToString(", ").ifEmpty { "manual" }}")
        if (item.ssids.isNotEmpty()) {
            append("\nSSIDs: ${item.ssids.joinToString(", ")}")
        }
        if (item.wifiGroups.isNotEmpty()) {
            append("\nWiFi Groups: ${item.wifiGroups.joinToString(", ")}")
        }
        if (item.captivePortalOnly) {
            append("\nPortal Only: true")
        }
        append("\nTimeout: ${item.timeoutMs}ms")
        append("\nSize: ${formatBytes(item.sizeBytes)}")
        if (item.hasConfig) {
            append("\nConfig: configured")
        }
        item.contentUrl?.takeIf { it.isNotBlank() }?.let { contentUrl ->
            append("\nRemote Cached: ${if (item.remoteCached) "yes" else "no"}")
            append("\nContent URL: ${SensitiveRedactor.redactUrl(contentUrl)}")
        }
    }

    return ComponentStatus(
        id = "script:${item.name}",
        name = item.name,
        type = ComponentType.SCRIPT,
        isEnabled = item.enabled,
        isRunning = isRunning,
        notEnabledReason = notEnabledReason,
        details = details,
        error = error,
    )
}

private fun formatBytes(bytes: Long): String =
    when {
        bytes < 1024L -> "${bytes}B"
        bytes < 1024L * 1024L -> "${(bytes / 102.4).roundToInt() / 10.0}KB"
        else -> "${(bytes / (1024.0 * 102.4)).roundToInt() / 10.0}MB"
    }
