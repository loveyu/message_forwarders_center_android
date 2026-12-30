package info.loveyu.mfca.output.internal

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import info.loveyu.mfca.config.models.InternalOutputConfig
import info.loveyu.mfca.output.InternalOutput
import info.loveyu.mfca.output.OutputType
import info.loveyu.mfca.queue.QueueItem
import info.loveyu.mfca.util.LogManager
import org.json.JSONObject

/**
 * 广播输出
 *
 * 支持两种模式：
 * 1. 默认通道模式：发送 action 为 `info.loveyu.mfca.broadcast.<channel>` 的广播
 * 2. 显式第三方模式（`options.mode == "explicit"` 或配置了 `options.action`）：
 *    从消息 JSON（优先）与 `options`（回退）读取 `action`、`package`、`receiver`、`extras`，
 *    向第三方应用发送显式或指定 Action 广播（例如切换 GPSLogger Profile）。
 */
class BroadcastOutput(
    private val context: Context,
    override val name: String,
    private val config: InternalOutputConfig
) : InternalOutput {
    override val internalContext: Context get() = context
    override val internalConfig: InternalOutputConfig get() = config
    override val type: OutputType = OutputType.internal
    override val formatSteps get() = config.format
    override val queueRef get() = config.queue

    companion object {
        private val broadcastReceivers = java.util.concurrent.ConcurrentHashMap<String, (Intent) -> Unit>()

        fun registerBroadcastReceiver(channel: String, callback: (Intent) -> Unit) {
            broadcastReceivers[channel] = callback
        }

        fun unregisterBroadcastReceiver(channel: String) {
            broadcastReceivers.remove(channel)
        }

        private const val MAX_BINDER_BROADCAST_BYTES = 256 * 1024

        fun sendBroadcast(channel: String, intent: Intent) {
            broadcastReceivers[channel]?.let { receiver ->
                runCatching { receiver(intent) }
                    .onFailure { e -> LogManager.logWarn("BROADCAST", "Local receiver failed on $channel: ${e.message}") }
            }
        }

        /**
         * 解析显式广播规格，便于在纯 JVM 单测中直接验证字段解析与优先级。
         */
        internal fun parseExplicitSpec(
            item: QueueItem,
            options: Map<String, Any>?,
        ): ExplicitBroadcastSpec? {
            val json =
                try {
                    val text = String(item.data, Charsets.UTF_8).trim()
                    if (text.startsWith("{")) JSONObject(text) else null
                } catch (_: Exception) {
                    null
                }

            val action =
                json?.optString("action")?.takeIf { it.isNotBlank() }
                    ?: (options?.get("action") as? String)?.takeIf { it.isNotBlank() }
                    ?: return null

            val pkg =
                json?.optString("package")?.takeIf { it.isNotBlank() }
                    ?: (options?.get("package") as? String)?.takeIf { it.isNotBlank() }

            val receiver =
                json?.optString("receiver")?.takeIf { it.isNotBlank() }
                    ?: (options?.get("receiver") as? String)?.takeIf { it.isNotBlank() }

            val extras = linkedMapOf<String, Any>()
            // 先合并静态 options.extras，再用动态 JSON extras 覆盖
            val staticExtras = options?.get("extras") as? Map<*, *>
            staticExtras?.forEach { (k, v) ->
                if (k != null && v != null) extras[k.toString()] = v
            }
            val dynamicExtras = json?.optJSONObject("extras")
            if (dynamicExtras != null) {
                val keys = dynamicExtras.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (!dynamicExtras.isNull(k)) {
                        extras[k] = dynamicExtras.get(k)
                    }
                }
            }

            return ExplicitBroadcastSpec(
                action = action,
                packageName = pkg,
                receiver = receiver,
                extras = extras,
            )
        }
    }

    internal data class ExplicitBroadcastSpec(
        val action: String,
        val packageName: String?,
        val receiver: String?,
        val extras: Map<String, Any>,
    )

    private fun isExplicitMode(): Boolean {
        val opts = config.options ?: return false
        val mode = (opts["mode"] as? String)?.lowercase()
        return mode == "explicit" || opts.containsKey("action")
    }

    override fun send(item: QueueItem, callback: ((Boolean) -> Unit)?) {
        if (!isAvailable()) {
            LogManager.logDebug("BROADCAST", "[$name] Skipping: network conditions not met")
            callback?.invoke(false)
            return
        }
        if (item.data.size > MAX_BINDER_BROADCAST_BYTES) {
            LogManager.logWarn("INTERNAL", "Broadcast rejected ($name): payload ${item.data.size}B > ${MAX_BINDER_BROADCAST_BYTES}B Binder limit")
            callback?.invoke(false)
            return
        }
        try {
            if (isExplicitMode()) {
                val spec = parseExplicitSpec(item, config.options)
                if (spec == null) {
                    LogManager.logWarn("BROADCAST", "Explicit broadcast $name skipped: missing action")
                    callback?.invoke(false)
                    return
                }
                val intent =
                    Intent(spec.action).apply {
                        when {
                            !spec.packageName.isNullOrBlank() && !spec.receiver.isNullOrBlank() ->
                                component = ComponentName(spec.packageName, spec.receiver)
                            !spec.packageName.isNullOrBlank() -> setPackage(spec.packageName)
                        }
                        spec.extras.forEach { (k, v) ->
                            when (v) {
                                is Boolean -> putExtra(k, v)
                                is Int -> putExtra(k, v)
                                is Long -> putExtra(k, v)
                                is Double -> putExtra(k, v)
                                is Float -> putExtra(k, v)
                                else -> putExtra(k, v.toString())
                            }
                        }
                    }
                context.sendBroadcast(intent)
                LogManager.logDebug(
                    "INTERNAL",
                    "Explicit broadcast sent via $name: action=${spec.action}, pkg=${spec.packageName}, receiver=${spec.receiver}, extraKeys=${spec.extras.keys}",
                )
                callback?.invoke(true)
                return
            }

            val channel = config.channel ?: "global"
            val allowExternal = (config.options?.get("allowExternal") as? Boolean) == true

            if (LogManager.isDebugEnabled()) {
                LogManager.logDebug("BROADCAST", "send() - name=$name, channel=$channel, itemId=${item.id}, dataLen=${item.data.size}, allowExternal=$allowExternal")
            }

            val intent = Intent("info.loveyu.mfca.broadcast.$channel").apply {
                // 默认限定仅本应用可接收，防止同机零权限应用静默窃听明文广播；需跨应用时显式配置 options.allowExternal=true 或 explicit 模式
                if (!allowExternal) {
                    setPackage(context.packageName)
                }
                putExtra("data", item.data)
                putExtra("source", name)
                item.metadata.forEach { (key, value) ->
                    putExtra("meta_$key", value)
                }
            }

            // 先发系统广播成功后再通知进程内监听，避免系统广播抛异常重试时重复投递本地接收器
            context.sendBroadcast(intent)
            sendBroadcast(channel, intent)

            LogManager.logDebug("INTERNAL", "Broadcast sent via $name on channel: $channel, action=${intent.action}")
            callback?.invoke(true)
        } catch (e: Exception) {
            LogManager.logError("INTERNAL", "Broadcast failed: $name - ${e.message}")
            callback?.invoke(false)
        }
    }
}
