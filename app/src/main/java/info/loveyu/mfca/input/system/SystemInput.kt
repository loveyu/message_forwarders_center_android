package info.loveyu.mfca.input.system

import android.content.Context
import android.os.Build
import info.loveyu.mfca.config.models.SystemInputConfig
import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.input.InputSource
import info.loveyu.mfca.input.InputType
import info.loveyu.mfca.util.LogManager
import org.json.JSONObject
import java.util.TimeZone

/**
 * 原生系统事件输入源（整合原 Automate `01 消息转发` 全部 7 类系统事件）。
 */
class SystemInput(
    private val context: Context,
    private val config: SystemInputConfig,
) : InputSource {

    override val inputName: String = config.name
    override val inputType: InputType = InputType.system

    private val lifecycleLock = Any()
    @Volatile
    private var running = false
    private var messageListener: ((InputMessage) -> Unit)? = null
    private var smsCallCollector: SystemSmsCallCollector? = null
    private var netTowerCollector: SystemNetworkTowerCollector? = null

    override fun start() {
        synchronized(lifecycleLock) {
            if (running) return
            running = true
            val appCtx = context.applicationContext
            smsCallCollector =
                SystemSmsCallCollector(appCtx, config.sms, config.call) { event ->
                    emitSystemEvent(event)
                }.also { it.start() }

            netTowerCollector =
                SystemNetworkTowerCollector(appCtx, config.network, config.wifiScan, config.cellTower) { event ->
                    emitSystemEvent(event)
                }.also { it.start() }

            LogManager.logDebug("SYS_INPUT", "[$inputName] SystemInput started")
        }
    }

    override fun stop() {
        synchronized(lifecycleLock) {
            if (!running) return
            running = false
            smsCallCollector?.stop()
            smsCallCollector = null
            netTowerCollector?.stop()
            netTowerCollector = null
            LogManager.logDebug("SYS_INPUT", "[$inputName] SystemInput stopped")
        }
    }

    override fun isRunning(): Boolean = running

    override fun setOnMessageListener(listener: (InputMessage) -> Unit) {
        messageListener = listener
    }

    private fun emitSystemEvent(payload: JSONObject) {
        if (!running) return
        val listener = messageListener ?: return
        val deviceName = config.deviceName?.takeIf { it.isNotBlank() } ?: (Build.MODEL ?: "android")
        val tz = TimeZone.getDefault().getDisplayName(false, TimeZone.SHORT)
        if (!payload.has("t")) {
            payload.put("t", System.currentTimeMillis() / 1000.0)
        }
        if (!payload.has("device")) {
            payload.put("device", deviceName)
        }
        if (!payload.has("tz")) {
            payload.put("tz", tz)
        }
        val eventType = payload.optString("type", "unknown")
        listener.invoke(
            InputMessage(
                source = inputName,
                data = payload.toString().toByteArray(Charsets.UTF_8),
                headers = mapOf("content-type" to "application/json"),
                metadata = mapOf("eventType" to eventType),
            ),
        )
    }
}
