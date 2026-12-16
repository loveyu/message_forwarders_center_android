package info.loveyu.mfca.input

import android.content.Context
import info.loveyu.mfca.config.models.AppConfig
import info.loveyu.mfca.config.models.HttpInputConfig
import info.loveyu.mfca.config.models.LinkConfig
import info.loveyu.mfca.config.models.LinkInputConfig
import info.loveyu.mfca.config.models.LinkType
import info.loveyu.mfca.config.models.Udp2RawInputConfig
import info.loveyu.mfca.input.http.HttpInput
import info.loveyu.mfca.input.http.HttpVirtualInput
import info.loveyu.mfca.input.http.SharedHttpInput
import info.loveyu.mfca.input.mqtt.MqttInput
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
import info.loveyu.mfca.input.tcp.TcpInput
import info.loveyu.mfca.input.tcp.WebSocketInput
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.plugin.core.PluginBase
import info.loveyu.mfca.plugin.core.PluginEngine
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.NetworkChecker

/**
 * 输入源管理器 - Service 常驻架构
 *
 * 特性:
 * - 定时检查输入源健康状态
 * - 自动重启断开的输入源
 * - 支持链接状态联动
 * - 支持单个输入绑定多个 link_id
 */
object InputManager {

    private data class InputEntry(
        val input: InputSource,
        val config: InputSourceConfig
    )

    @Volatile
    private var entries: List<InputEntry> = emptyList()

    @Volatile
    private var linkInputConfigs: List<LinkInputConfig> = emptyList()
    private var globalMessageListener: ((InputMessage) -> Unit)? = null
    private var applicationContext: Context? = null
    private var inputPluginEngine: PluginEngine? = null

    /**
     * 输入源配置信息
     */
    private data class InputSourceConfig(
        val name: String,
        val enabled: Boolean = true,
        val isLinkBased: Boolean = false,
        val linkId: String? = null,
        val isSharedServer: Boolean = false,
        val whenCondition: String? = null,
        val deny: String? = null
    ) {
        fun uniqueKey(): String = if (linkId.isNullOrBlank()) name else "$name@$linkId"
    }

    fun setContext(context: Context) {
        applicationContext = context.applicationContext
    }

    fun initialize(config: AppConfig, messageHandler: (InputMessage) -> Unit) {
        clear()
        globalMessageListener = messageHandler
        val newEntries = mutableListOf<InputEntry>()
        val newLinkInputConfigs = config.inputs.link.toList()
        LogManager.logDebug(
            "INPUT",
            "Initializing InputManager with ${config.inputs.http.size} HTTP inputs, ${config.inputs.link.size} link inputs, ${config.inputs.udp2raw.size} udp2raw inputs",
        )

        val ctx = applicationContext
        val timestampedHandler: (InputMessage) -> Unit = { msg ->
            val enriched =
                if ("X-ReceivedAt" in msg.headers) msg
                else msg.copy(headers = msg.headers + ("X-ReceivedAt" to System.currentTimeMillis().toString()))
            messageHandler(enriched)
        }

        // ── Init input plugin engine ──
        val inputPluginEngine = ctx?.let { createInputPluginEngine(it, config) }
        this.inputPluginEngine = inputPluginEngine

        // HTTP inputs - group by linkId for shared mode
        val standaloneInputs = mutableListOf<HttpInputConfig>()
        val sharedGroups = mutableMapOf<String, MutableList<HttpInputConfig>>()

        config.inputs.http.forEach { httpConfig ->
            if (httpConfig.linkId != null) {
                sharedGroups.getOrPut(httpConfig.linkId) { mutableListOf() }.add(httpConfig)
            } else {
                standaloneInputs.add(httpConfig)
            }
        }

        // Standalone HTTP inputs (no link_id → independent server)
        standaloneInputs.forEach { httpConfig ->
            val input = HttpInput(httpConfig)
            input.setPluginDispatcher(createInputDispatcher(inputPluginEngine, httpConfig.plugins))
            newEntries.add(InputEntry(
                input = input,
                config = InputSourceConfig(
                    name = httpConfig.name,
                    enabled = true,
                    isLinkBased = false,
                    linkId = null,
                    whenCondition = httpConfig.whenCondition,
                    deny = httpConfig.deny
                )
            ))
            input.setOnMessageListener { msg -> timestampedHandler(msg) }
        }

        // Shared HTTP inputs (with link_id → SharedHttpInput + HttpVirtualInputs)
        sharedGroups.forEach { (linkId, httpConfigs) ->
            val linkConfig = config.links.find { it.id == linkId }
            if (linkConfig == null) {
                LogManager.logWarn("INPUT", "Shared HTTP group skipped: link_id '$linkId' not found in links")
                httpConfigs.forEach { httpConfig ->
                    LogManager.logWarn("INPUT", "  -> skipping HTTP input: ${httpConfig.name}")
                }
                return@forEach
            }

            val sharedInput = SharedHttpInput(linkConfig)

            httpConfigs.forEach { httpConfig ->
                val virtualInput = HttpVirtualInput(httpConfig)
                virtualInput.setPluginDispatcher(createInputDispatcher(inputPluginEngine, httpConfig.plugins))
                sharedInput.addVirtualInput(virtualInput)

                newEntries.add(InputEntry(
                    input = virtualInput,
                    config = InputSourceConfig(
                        name = httpConfig.name,
                        enabled = true,
                        isLinkBased = false,
                        linkId = linkId,
                        whenCondition = httpConfig.whenCondition,
                        deny = httpConfig.deny
                    )
                ))
                virtualInput.setOnMessageListener { msg -> timestampedHandler(msg) }
                LogManager.logDebug("INPUT", "Registered shared HTTP input: ${httpConfig.name} (link: $linkId)")
            }

            newEntries.add(InputEntry(
                input = sharedInput,
                config = InputSourceConfig(
                    name = sharedInput.inputName,
                    enabled = true,
                    isLinkBased = false,
                    linkId = linkId,
                    isSharedServer = true,
                    whenCondition = linkConfig.whenCondition,
                    deny = linkConfig.deny
                )
            ))
            LogManager.logDebug("INPUT", "Registered shared HTTP server for link: $linkId with ${httpConfigs.size} virtual inputs")
        }

        // Link-based inputs (MQTT, WebSocket, TCP)
        config.inputs.link.forEach { linkConfig ->
            val ids = linkConfig.linkIds
            ids.forEach { linkId ->
                val perLinkConfig = linkConfig.copy(linkIds = listOf(linkId))
                val input = createLinkInput(perLinkConfig, config.links)
                newEntries.add(InputEntry(
                    input = input,
                    config = InputSourceConfig(
                        name = linkConfig.name,
                        enabled = true,
                        isLinkBased = true,
                        linkId = linkId,
                        whenCondition = linkConfig.whenCondition,
                        deny = linkConfig.deny
                    )
                ))
                val pluginDispatcher = createInputDispatcher(inputPluginEngine, perLinkConfig.plugins)
                val wrappedListener: (InputMessage) -> Unit = if (pluginDispatcher != null) {
                    { msg -> timestampedHandler(pluginDispatcher.interceptFront(msg)) }
                } else {
                    timestampedHandler
                }
                input.setOnMessageListener(wrappedListener)
                LogManager.logDebug("INPUT", "Registered ${linkConfig.role} input: ${linkConfig.name} (link: $linkId)")
            }
        }

        registerUdp2RawInputs(config.inputs.udp2raw, config.plugin.udp2rawCore, newEntries)

        linkInputConfigs = newLinkInputConfigs
        entries = newEntries.toList()
        LogManager.logDebug("INPUT", "InputManager initialized: ${newEntries.size} inputs registered")
    }

    private fun createInputPluginEngine(ctx: Context, config: AppConfig): PluginEngine {
        val engine = PluginEngine(ctx, "Input") { slot ->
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
        val allSlots = (config.inputs.http.flatMap { listOfNotNull(it.plugins) }.flatMap {
            it.front.slots + it.rear.slots
        } + config.inputs.link.flatMap { listOfNotNull(it.plugins) }.flatMap {
            it.front.slots + it.rear.slots
        }).distinct()
        engine.loadConfiguredSlots(allSlots)
        return engine
    }

    private fun createInputDispatcher(
        engine: PluginEngine?,
        pluginConfig: info.loveyu.mfca.config.models.InputPluginConfig?,
    ): InputPluginDispatcher? {
        if (engine == null || pluginConfig == null || !pluginConfig.enabled) return null
        if (pluginConfig.front.slots.isEmpty() && pluginConfig.rear.slots.isEmpty()) return null
        return InputPluginDispatcher(engine, pluginConfig)
    }

    /**
     * 统一 Ticker 调用：执行输入源健康检查
     */
    fun onTick() {
        val ctx = applicationContext ?: return
        if (!LinkManager.isNetworkAvailable()) return
        checkAllInputConditions()
    }

    /**
     * 检查所有输入源的网络条件，不符合的停止，符合但停止的重新启动
     */
    fun checkAllInputConditions() {
        val ctx = applicationContext ?: return
        if (!LinkManager.isNetworkAvailable()) return

        entries.forEach { entry ->
            val input = entry.input
            val config = entry.config

            if (!config.enabled) {
                if (input.isRunning()) {
                    LogManager.logDebug("INPUT", "Stopping ${config.name}: input disabled")
                    input.stop()
                }
                return@forEach
            }

            // SharedHttpInput server entries manage a shared NanoHTTPD lifecycle
            // Virtual inputs (HttpVirtualInput) always report running, skip health check
            if (config.isSharedServer || input is HttpVirtualInput) {
                if (config.isSharedServer) {
                    // Check network conditions from link's when/deny
                    if (!NetworkChecker.shouldEnable(ctx, config.whenCondition, config.deny)) {
                        if (input.isRunning()) {
                            LogManager.logDebug("INPUT", "Stopping shared HTTP server ${config.name}: network conditions not met")
                            input.stop()
                        }
                    } else if (!input.isRunning() && !input.hasFatalError()) {
                        LogManager.logDebug("INPUT", "Restarting shared HTTP server: ${config.name}")
                        try {
                            input.start()
                        } catch (e: Exception) {
                            LogManager.logError("INPUT", "Restart failed for shared HTTP server ${config.name}: ${e.message}")
                        }
                    }
                }
                return@forEach
            }

            // Check network conditions (when/deny)
            if (!NetworkChecker.shouldEnable(ctx, config.whenCondition, config.deny)) {
                if (input.isRunning()) {
                    LogManager.logDebug("INPUT", "Stopping ${config.name}: network conditions not met")
                    input.stop()
                }
                return@forEach
            }

            // For link-based inputs, check if the associated link is connected
            if (config.isLinkBased && config.linkId != null) {
                // Check link's network conditions (when/deny)
                if (!LinkManager.shouldEnableLink(config.linkId)) {
                    if (input.isRunning()) {
                        LogManager.logDebug("INPUT", "Stopping ${config.name}: link ${config.linkId} network conditions not met")
                        input.stop()
                    }
                    return@forEach
                }
                val link = LinkManager.getLink(config.linkId)
                if (link == null || !link.isConnected()) {
                    // Skip stopping if link is still connecting (startup phase)
                    if (link?.isConnecting() == true) return@forEach
                    if (input.isRunning()) {
                        LogManager.logDebug("INPUT", "Stopping ${config.name}: link ${config.linkId} not connected")
                        input.stop()
                    }
                    return@forEach
                }
            }

            // Try to restart if not running (skip inputs with permanent errors)
            if (!input.isRunning()) {
                // Skip inputs with permanent errors (e.g. DSN parse failure)
                if (input.hasFatalError()) {
                    return@forEach
                }
                LogManager.logDebug("INPUT", "Restarting ${config.name} (link: ${config.linkId})...")
                try {
                    input.start()
                } catch (e: Exception) {
                    LogManager.logError("INPUT", "Restart failed for ${config.name}: ${e.message}")
                }
            }
        }
    }

    fun startAll() {
        val ctx = applicationContext
        LogManager.logDebug("INPUT", "Starting all inputs (${entries.size} entries)")
        entries.forEach { entry ->
            try {
                // Check input's own network conditions (when/deny)
                if (!entry.config.enabled) {
                    LogManager.logDebug("INPUT", "Skipping ${entry.config.name}: input disabled")
                    return@forEach
                }
                if (ctx != null && !NetworkChecker.shouldEnable(ctx, entry.config.whenCondition, entry.config.deny)) {
                    LogManager.logDebug("INPUT", "Skipping ${entry.config.name}: network conditions not met")
                    return@forEach
                }
                // For link-based inputs, also check the link's conditions
                if (ctx != null && entry.config.isLinkBased && entry.config.linkId != null) {
                    val linkConfig = LinkManager.getLinkConfig(entry.config.linkId)
                    if (linkConfig != null && !NetworkChecker.shouldEnable(ctx, linkConfig.whenCondition, linkConfig.deny)) {
                        LogManager.logDebug("INPUT", "Skipping ${entry.config.name}: link ${entry.config.linkId} network conditions not met")
                        return@forEach
                    }
                }
                if (!entry.input.isRunning()) {
                    entry.input.start()
                }
            } catch (e: Exception) {
                LogManager.logError("INPUT", "Failed to start ${entry.config.name}: ${e.message}")
            }
        }
    }

    fun stopAll() {
        stopEntries(entries)
    }

    private fun stopEntries(targetEntries: List<InputEntry>) {
        targetEntries.forEach { entry ->
            try {
                entry.input.stop()
            } catch (e: Exception) {
                LogManager.logError("INPUT", "Error stopping ${entry.config.name}: ${e.message}")
            }
        }
    }

    /**
     * 仅停止 link-based 输入源（MQTT/WS/TCP 订阅类）。
     * 网络真正断开时调用，HTTP Server 类输入不受影响。
     */
    fun stopAllLinkBased() {
        entries.forEach { entry ->
            if (!entry.config.isLinkBased) return@forEach
            try {
                if (entry.input.isRunning()) {
                    LogManager.logDebug("INPUT", "Stopping link-based input on network loss: ${entry.config.name}")
                    entry.input.stop()
                }
            } catch (e: Exception) {
                LogManager.logError("INPUT", "Error stopping ${entry.config.name}: ${e.message}")
            }
        }
    }

    /**
     * 停止所有 udp2raw 进程。
     * 网络丢失或网络类型切换时调用，使进程在下次 tick 重启时重新解析 DNS。
     */
    fun stopAllUdp2Raw() {
        entries.forEach { entry ->
            if (entry.input !is Udp2RawInput) return@forEach
            try {
                if (entry.input.isRunning()) {
                    LogManager.logDebug("INPUT", "Stopping udp2raw on network change: ${entry.config.name}")
                    entry.input.stop()
                }
            } catch (e: Exception) {
                LogManager.logError("INPUT", "Error stopping udp2raw ${entry.config.name}: ${e.message}")
            }
        }
    }

    fun clear() {
        val oldEntries = entries
        entries = emptyList()
        linkInputConfigs = emptyList()
        globalMessageListener = null
        stopEntries(oldEntries)
        inputPluginEngine?.unloadAll()
        inputPluginEngine = null
    }

    fun getInput(name: String, linkId: String? = null): InputSource? =
        entries.find {
            it.config.name == name &&
                !it.config.isSharedServer &&
                (linkId == null || it.config.linkId == linkId)
        }?.input

    fun getAllInputs(): Map<String, InputSource> =
        entries
            .filter { !it.config.isSharedServer }
            .associate { it.config.uniqueKey() to it.input }

    fun getInputState(name: String, linkId: String? = null): Boolean =
        entries.any {
            it.config.name == name &&
                !it.config.isSharedServer &&
                (linkId == null || it.config.linkId == linkId) &&
                it.input.isRunning()
        }

    /**
     * 查找指定名称的 link input 配置。
     * 供 GotifyIconEnricher 判断参数是 inputId 还是 linkId 时使用。
     */
    fun getLinkInputConfigByName(name: String): LinkInputConfig? =
        linkInputConfigs.firstOrNull { it.name == name }

    /**
     * 获取指定 linkId 对应的 SharedHttpInput 的运行状态
     */
    fun getSharedHttpInputState(linkId: String): Boolean {
        return entries.any {
            it.config.isSharedServer && it.config.linkId == linkId && it.input.isRunning()
        }
    }

    /**
     * 获取指定 linkId 对应的 SharedHttpInput 的错误信息
     */
    fun getSharedHttpInputError(linkId: String): String? {
        return entries.find {
            it.config.isSharedServer && it.config.linkId == linkId
        }?.input?.getError()
    }

    private fun createLinkInput(config: LinkInputConfig, links: List<LinkConfig>): InputSource {
        val linkConfig = links.find { it.id == config.linkId }
        val linkType = linkConfig?.let { LinkType.fromDsn(it.dsn) } ?: LinkType.mqtt
        return when (linkType) {
            LinkType.mqtt -> MqttInput(config)
            LinkType.websocket -> WebSocketInput(config)
            else -> TcpInput(config)
        }
    }

    private fun registerUdp2RawInputs(
        configs: List<Udp2RawInputConfig>,
        pluginUrl: String?,
        targetEntries: MutableList<InputEntry>,
    ) {
        val ctx = applicationContext
        if (configs.isNotEmpty() && ctx == null) {
            LogManager.logError("INPUT", "Skipping udp2raw inputs: application context not set")
            return
        }
        configs.forEach { udp2rawConfig ->
            val input = Udp2RawInput(requireNotNull(ctx), udp2rawConfig, pluginUrl)
            targetEntries.add(
                InputEntry(
                    input = input,
                    config =
                        InputSourceConfig(
                            name = udp2rawConfig.name,
                            enabled = udp2rawConfig.enabled,
                            isLinkBased = false,
                            linkId = null,
                            whenCondition = udp2rawConfig.whenCondition,
                            deny = udp2rawConfig.deny,
                        ),
                ),
            )
            LogManager.logDebug("INPUT", "Registered udp2raw input: ${udp2rawConfig.name}")
        }
    }
}
