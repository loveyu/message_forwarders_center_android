package info.loveyu.mfca.input

import android.content.Context
import info.loveyu.mfca.config.models.ActionInputConfig
import info.loveyu.mfca.config.models.AppConfig
import info.loveyu.mfca.config.models.AppMonitorInputConfig
import info.loveyu.mfca.config.models.InputPluginConfig
import info.loveyu.mfca.config.models.NotificationInputConfig
import info.loveyu.mfca.config.models.SystemInputConfig
import info.loveyu.mfca.config.models.Udp2RawInputConfig
import info.loveyu.mfca.input.action.ActionInput
import info.loveyu.mfca.input.appmonitor.AppMonitorInput
import info.loveyu.mfca.input.notification.NotificationInput
import info.loveyu.mfca.input.plugin.InputPluginDispatcher
import info.loveyu.mfca.input.plugin.InputSlot0
import info.loveyu.mfca.input.plugin.InputSlot1
import info.loveyu.mfca.input.plugin.InputSlot2
import info.loveyu.mfca.input.plugin.InputSlot3
import info.loveyu.mfca.input.plugin.InputSlot4
import info.loveyu.mfca.input.plugin.InputSlot5
import info.loveyu.mfca.input.plugin.InputSlot6
import info.loveyu.mfca.input.plugin.InputSlot7
import info.loveyu.mfca.input.plugin.InputSlot8
import info.loveyu.mfca.input.plugin.InputSlot9
import info.loveyu.mfca.input.system.SystemInput
import info.loveyu.mfca.plugin.core.PluginEngine
import info.loveyu.mfca.util.LogManager

/**
 * InputManager 注册辅助与输入插件装配器。
 */
internal fun createInputPluginEngine(ctx: Context, config: AppConfig): PluginEngine {
    val engine =
        PluginEngine(ctx, "Input") { slot ->
            when (slot) {
                0 -> InputSlot0()
                1 -> InputSlot1()
                2 -> InputSlot2()
                3 -> InputSlot3()
                4 -> InputSlot4()
                5 -> InputSlot5()
                6 -> InputSlot6()
                7 -> InputSlot7()
                8 -> InputSlot8()
                else -> InputSlot9()
            }
        }
    val allSlots =
        (config.inputs.http.mapNotNull { it.plugins }.flatMap { it.front.slots + it.rear.slots } +
            config.inputs.link.mapNotNull { it.plugins }.flatMap { it.front.slots + it.rear.slots } +
            config.inputs.notification.mapNotNull { it.plugins }.flatMap { it.front.slots + it.rear.slots } +
            config.inputs.action.mapNotNull { it.plugins }.flatMap { it.front.slots + it.rear.slots } +
            config.inputs.system.mapNotNull { it.plugins }.flatMap { it.front.slots + it.rear.slots } +
            config.inputs.appMonitor.mapNotNull { it.plugins }.flatMap { it.front.slots + it.rear.slots } +
            config.plugin.input.map { it.slot })
            .distinct()
    engine.installConfiguredSlots(config.plugin.input, config.plugin.downloadProxy)
    engine.loadConfiguredSlots(allSlots)
    engine.applyConfiguredSlotConfigs(config.plugin.input, config.plugin.downloadProxy)
    return engine
}

internal fun createInputDispatcher(
    engine: PluginEngine?,
    pluginConfig: InputPluginConfig?,
): InputPluginDispatcher? {
    if (engine == null || pluginConfig == null || !pluginConfig.enabled) return null
    if (pluginConfig.front.slots.isEmpty() && pluginConfig.rear.slots.isEmpty()) return null
    return InputPluginDispatcher(engine, pluginConfig)
}

internal fun wrapWithInputPlugin(
    inputName: String,
    dispatcher: InputPluginDispatcher?,
    handler: (InputMessage) -> Unit,
): (InputMessage) -> Unit {
    if (dispatcher == null) return handler
    return { msg ->
        dispatcher.interceptFront(msg)?.let(handler)
            ?: run {
                LogManager.logDebug("INPUT", "Message dropped by input plugin: $inputName")
                info.loveyu.mfca.debug.RuleTraceRecorder.recordShortCircuit(
                    inputMessage = msg,
                    status = info.loveyu.mfca.debug.RuleTraceRecord.STATUS_DROPPED,
                    stage = "input_plugin",
                    summary = "被输入前置插件拦截丢弃 ($inputName)",
                )
            }
    }
}

internal fun registerUdp2RawInputs(
    ctx: Context?,
    configs: List<Udp2RawInputConfig>,
    pluginUrl: String?,
    downloadProxy: String?,
    targetEntries: MutableList<InputManager.InputEntry>,
) {
    if (configs.isNotEmpty() && ctx == null) {
        LogManager.logError("INPUT", "Skipping udp2raw inputs: application context not set")
        return
    }
    configs.forEach { udp2rawConfig ->
        val input = Udp2RawInput(requireNotNull(ctx), udp2rawConfig, pluginUrl, downloadProxy)
        targetEntries.add(
            InputManager.InputEntry(
                input = input,
                config =
                    InputManager.InputSourceConfig(
                        name = udp2rawConfig.name,
                        enabled = udp2rawConfig.enabled,
                        whenCondition = udp2rawConfig.whenCondition,
                        deny = udp2rawConfig.deny,
                    ),
            ),
        )
        LogManager.logDebug("INPUT", "Registered udp2raw input: ${udp2rawConfig.name}")
    }
}

internal fun registerNotificationInputs(
    ctx: Context?,
    configs: List<NotificationInputConfig>,
    pluginEngine: PluginEngine?,
    timestampedHandler: (InputMessage) -> Unit,
    targetEntries: MutableList<InputManager.InputEntry>,
) {
    if (configs.isNotEmpty() && ctx == null) {
        LogManager.logError("INPUT", "Skipping notification inputs: application context not set")
        return
    }
    configs.forEach { cfg ->
        val input = NotificationInput(requireNotNull(ctx), cfg)
        val dispatcher = createInputDispatcher(pluginEngine, cfg.plugins)
        input.setOnMessageListener(wrapWithInputPlugin(cfg.name, dispatcher, timestampedHandler))
        targetEntries.add(
            InputManager.InputEntry(
                input = input,
                config =
                    InputManager.InputSourceConfig(
                        name = cfg.name,
                        whenCondition = cfg.whenCondition,
                        deny = cfg.deny,
                    ),
            ),
        )
        LogManager.logDebug("INPUT", "Registered notification input: ${cfg.name}")
    }
}

internal fun registerActionInputs(
    configs: List<ActionInputConfig>,
    pluginEngine: PluginEngine?,
    timestampedHandler: (InputMessage) -> Unit,
    targetEntries: MutableList<InputManager.InputEntry>,
) {
    configs.forEach { cfg ->
        val input = ActionInput(cfg)
        val dispatcher = createInputDispatcher(pluginEngine, cfg.plugins)
        input.setOnMessageListener(wrapWithInputPlugin(cfg.name, dispatcher, timestampedHandler))
        targetEntries.add(
            InputManager.InputEntry(
                input = input,
                config =
                    InputManager.InputSourceConfig(
                        name = cfg.name,
                        whenCondition = cfg.whenCondition,
                        deny = cfg.deny,
                    ),
            ),
        )
        LogManager.logDebug("INPUT", "Registered action input: ${cfg.name}")
    }
}

internal fun registerSystemInputs(
    ctx: Context?,
    configs: List<SystemInputConfig>,
    pluginEngine: PluginEngine?,
    timestampedHandler: (InputMessage) -> Unit,
    targetEntries: MutableList<InputManager.InputEntry>,
) {
    if (configs.isNotEmpty() && ctx == null) {
        LogManager.logError("INPUT", "Skipping system inputs: application context not set")
        return
    }
    configs.forEach { cfg ->
        val input = SystemInput(requireNotNull(ctx), cfg)
        val dispatcher = createInputDispatcher(pluginEngine, cfg.plugins)
        input.setOnMessageListener(wrapWithInputPlugin(cfg.name, dispatcher, timestampedHandler))
        targetEntries.add(
            InputManager.InputEntry(
                input = input,
                config =
                    InputManager.InputSourceConfig(
                        name = cfg.name,
                        whenCondition = cfg.whenCondition,
                        deny = cfg.deny,
                    ),
            ),
        )
        LogManager.logDebug("INPUT", "Registered system input: ${cfg.name}")
    }
}

internal fun registerAppMonitorInputs(
    ctx: Context?,
    configs: List<AppMonitorInputConfig>,
    pluginEngine: PluginEngine?,
    timestampedHandler: (InputMessage) -> Unit,
    targetEntries: MutableList<InputManager.InputEntry>,
) {
    if (configs.isNotEmpty() && ctx == null) {
        LogManager.logError("INPUT", "Skipping appMonitor inputs: application context not set")
        return
    }
    configs.forEach { cfg ->
        val input = AppMonitorInput(requireNotNull(ctx), cfg)
        val dispatcher = createInputDispatcher(pluginEngine, cfg.plugins)
        input.setOnMessageListener(wrapWithInputPlugin(cfg.name, dispatcher, timestampedHandler))
        targetEntries.add(
            InputManager.InputEntry(
                input = input,
                config =
                    InputManager.InputSourceConfig(
                        name = cfg.name,
                        enabled = cfg.enabled,
                        whenCondition = cfg.whenCondition,
                        deny = cfg.deny,
                    ),
            ),
        )
        LogManager.logDebug("INPUT", "Registered appMonitor input: ${cfg.name} (${cfg.targets.size} targets)")
    }
}
