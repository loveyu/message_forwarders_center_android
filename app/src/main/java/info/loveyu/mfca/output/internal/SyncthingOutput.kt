package info.loveyu.mfca.output.internal

import android.content.Context
import info.loveyu.mfca.config.models.Duration
import info.loveyu.mfca.config.models.InternalOutputConfig
import info.loveyu.mfca.output.InternalOutput
import info.loveyu.mfca.output.OutputType
import info.loveyu.mfca.queue.QueueItem
import info.loveyu.mfca.syncthing.SyncthingPluginManager
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.NetworkChecker
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * Syncthing 内部规则动作输出目标：
 * 允许通过规则引擎触发 Syncthing 代理开关（持久化生效并走联动防抖重启）或服务启停控制。
 */
internal class SyncthingOutput(
    private val context: Context,
    override val name: String,
    private val config: InternalOutputConfig,
) : InternalOutput {
    override val internalContext: Context get() = context
    override val internalConfig: InternalOutputConfig get() = config
    override val type: OutputType = OutputType.internal
    override val formatSteps get() = config.format
    override val queueRef get() = config.queue

    internal enum class Action {
        PROXY_ENABLE,
        PROXY_DISABLE,
        PROXY_TOGGLE,
        START,
        STOP,
        RESTART,
    }

    internal data class Spec(
        val action: Action?,
        val debounceMs: Long,
    )

    companion object {
        private const val TAG = "SYNCTHING_OUT"

        // 单线程顺序执行规则动作，配合 SyncthingPluginManager 内部锁与防抖调度器消除并发乱序与频繁重启
        private val worker =
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "fg-syncthing-output").apply { isDaemon = true }
            }

        /** 解析 `options` 中的动作名与防抖时长。 */
        internal fun parseOptions(options: Map<String, Any>?): Spec {
            val action = parseAction(options?.get("action") as? String)
            val debounceMs =
                when (val raw = options?.get("debounceMs")) {
                    is Number -> raw.toLong().coerceAtLeast(0L)
                    is String -> raw.trim().toLongOrNull()?.coerceAtLeast(0L) ?: Duration(raw).millis.coerceAtLeast(0L)
                    else -> SyncthingPluginManager.ACTION_SYNC_DEBOUNCE_MS
                }
            return Spec(action = action, debounceMs = debounceMs)
        }

        /** 标准化解析动作名（支持 camelCase、snake_case 与常见同义写法）。 */
        internal fun parseAction(raw: String?): Action? {
            val normalized = raw?.trim()?.lowercase()?.replace("_", "")?.replace("-", "") ?: return null
            return when (normalized) {
                "proxyenable", "enableproxy", "proxyon" -> Action.PROXY_ENABLE
                "proxydisable", "disableproxy", "proxyoff" -> Action.PROXY_DISABLE
                "proxytoggle", "toggleproxy" -> Action.PROXY_TOGGLE
                "start" -> Action.START
                "stop" -> Action.STOP
                "restart" -> Action.RESTART
                else -> null
            }
        }

        /** 当 `options.action` 未固定指定时，尝试从消息体（JSON `action` 字段或纯文本）提取动作。 */
        internal fun resolveAction(spec: Spec, data: ByteArray): Action? {
            if (spec.action != null) return spec.action
            val text = String(data, Charsets.UTF_8).trim()
            if (text.isEmpty()) return null
            parseAction(text)?.let { return it }
            if (text.startsWith("{")) {
                val fromJson = runCatching { JSONObject(text).optString("action") }.getOrNull()
                parseAction(fromJson)?.let { return it }
            }
            return null
        }
    }

    override fun isAvailable(): Boolean = unavailableReason() == null

    override fun unavailableReason(): String? {
        val eval = NetworkChecker.getEnableReason(context, config.whenCondition, config.deny)
        if (!eval.enabled) {
            return "output 网络条件不满足: ${eval.reason ?: "disabled"}"
        }
        val rawAction = config.options?.get("action") as? String
        if (!rawAction.isNullOrBlank() && parseAction(rawAction) == null) {
            return "syncthing output [$name] 不支持的 action: $rawAction"
        }
        return null
    }

    override fun send(item: QueueItem, callback: ((Boolean) -> Unit)?) {
        val reason = unavailableReason()
        if (reason != null) {
            LogManager.logWarn(TAG, "[$name] 跳过执行: $reason")
            callback?.invoke(false)
            return
        }
        val spec = parseOptions(config.options)
        val action = resolveAction(spec, item.data)
        if (action == null) {
            LogManager.logWarn(TAG, "[$name] 未指定有效的 Syncthing 动作（options.action 或消息体）")
            callback?.invoke(false)
            return
        }

        val appCtx = context.applicationContext
        worker.execute {
            val result =
                when (action) {
                    Action.PROXY_ENABLE ->
                        SyncthingPluginManager.setProxyEnabled(
                            context = appCtx,
                            enabled = true,
                            debounced = spec.debounceMs > 0L,
                            debounceMs = spec.debounceMs,
                        )
                    Action.PROXY_DISABLE ->
                        SyncthingPluginManager.setProxyEnabled(
                            context = appCtx,
                            enabled = false,
                            debounced = spec.debounceMs > 0L,
                            debounceMs = spec.debounceMs,
                        )
                    Action.PROXY_TOGGLE ->
                        SyncthingPluginManager.toggleProxyEnabled(
                            context = appCtx,
                            debounced = spec.debounceMs > 0L,
                            debounceMs = spec.debounceMs,
                        )
                    Action.START -> SyncthingPluginManager.start(appCtx, updateModeToManual = true)
                    Action.STOP -> SyncthingPluginManager.stopAndWait(appCtx, updateModeToManual = true)
                    Action.RESTART -> SyncthingPluginManager.restart(appCtx)
                }
            result.onSuccess { status ->
                val isDebouncedProxyAction =
                    spec.debounceMs > 0L &&
                        action in setOf(Action.PROXY_ENABLE, Action.PROXY_DISABLE, Action.PROXY_TOGGLE)
                val proxyDesc =
                    if (isDebouncedProxyAction) {
                        "target=${status.configuredProxy.ifEmpty { "direct" }} (防抖 ${spec.debounceMs}ms 后生效)"
                    } else {
                        "effectiveProxy=${status.effectiveProxy.ifEmpty { "direct" }}"
                    }
                LogManager.logInfo(
                    TAG,
                    "[$name] 规则动作 $action 已执行 (proxyEnabled=${status.proxyEnabled}, $proxyDesc)",
                )
            }.onFailure { e ->
                LogManager.logWarn(TAG, "[$name] 规则动作 $action 失败: ${e.message}")
            }
            callback?.invoke(result.isSuccess)
        }
    }
}
