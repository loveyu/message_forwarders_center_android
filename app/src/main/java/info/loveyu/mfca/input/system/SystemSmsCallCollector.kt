package info.loveyu.mfca.input.system

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.provider.Telephony
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import info.loveyu.mfca.config.models.SystemCallConfig
import info.loveyu.mfca.config.models.SystemSmsConfig
import info.loveyu.mfca.util.LogManager
import org.json.JSONObject

/**
 * 短信与通话系统事件采集器（收短信 / 发短信 / 来电 / 去电）。
 */
internal class SystemSmsCallCollector(
    private val context: Context,
    private val smsConfig: SystemSmsConfig,
    private val callConfig: SystemCallConfig,
    private val onEvent: (JSONObject) -> Unit,
) {
    private var smsReceiver: BroadcastReceiver? = null
    private var sentSmsObserver: ContentObserver? = null
    private var lastSentSmsId: Long = -1L

    private var telephonyManager: TelephonyManager? = null
    private var callCallback: TelephonyCallback? = null
    private var lastCallState: Int = TelephonyManager.CALL_STATE_IDLE

    fun start() {
        if (smsConfig.received) registerSmsReceived()
        if (smsConfig.sent) registerSmsSentObserver()
        if (callConfig.incoming || callConfig.outgoing) registerCallStateListener()
    }

    fun stop() {
        smsReceiver?.let {
            try {
                context.unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }
        smsReceiver = null

        sentSmsObserver?.let {
            try {
                context.contentResolver.unregisterContentObserver(it)
            } catch (_: Exception) {
            }
        }
        sentSmsObserver = null

        callCallback?.let { cb ->
            try {
                telephonyManager?.unregisterTelephonyCallback(cb)
            } catch (_: Exception) {
            }
        }
        callCallback = null
        telephonyManager = null
        lastCallState = TelephonyManager.CALL_STATE_IDLE
    }

    // ── SMS Received ──

    private fun registerSmsReceived() {
        if (!hasPermission(Manifest.permission.RECEIVE_SMS)) {
            LogManager.logWarn("SYS_INPUT", "缺少 RECEIVE_SMS 权限，跳过收短信监听")
            return
        }
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
                    val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
                    if (messages.isEmpty()) return
                    val phone = messages[0].originatingAddress ?: ""
                    val body = messages.joinToString("") { it.messageBody ?: "" }
                    val sendTime = messages[0].timestampMillis / 1000L
                    val slotId =
                        intent.getIntExtra("subscription", intent.getIntExtra("android.telephony.extra.SUBSCRIPTION_INDEX", -1))

                    val json =
                        JSONObject().apply {
                            put("type", "sms-received")
                            put("phone", phone)
                            put("message", body)
                            put("slot_id", slotId)
                            put("send_time", sendTime)
                        }
                    onEvent(json)
                }
            }
        try {
            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(Telephony.Sms.Intents.SMS_RECEIVED_ACTION),
                ContextCompat.RECEIVER_EXPORTED,
            )
            smsReceiver = receiver
        } catch (e: Exception) {
            LogManager.logWarn("SYS_INPUT", "Register SMS_RECEIVED receiver failed: ${e.message}")
        }
    }

    // ── SMS Sent ──

    private fun registerSmsSentObserver() {
        if (!hasPermission(Manifest.permission.READ_SMS)) {
            LogManager.logWarn("SYS_INPUT", "缺少 READ_SMS 权限，跳过发短信监听")
            return
        }
        lastSentSmsId = queryLatestSentSmsId()
        val observer =
            object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    checkNewSentSms()
                }
            }
        try {
            context.contentResolver.registerContentObserver(Uri.parse("content://sms"), true, observer)
            sentSmsObserver = observer
        } catch (e: Exception) {
            LogManager.logWarn("SYS_INPUT", "Register sent SMS observer failed: ${e.message}")
        }
    }

    private fun queryLatestSentSmsId(): Long {
        return try {
            context.contentResolver
                .query(
                    Uri.parse("content://sms/sent"),
                    arrayOf("_id"),
                    null,
                    null,
                    "_id DESC LIMIT 1",
                )
                ?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L } ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    private fun checkNewSentSms() {
        try {
            context.contentResolver
                .query(
                    Uri.parse("content://sms/sent"),
                    arrayOf("_id", "address", "body", "date", "sub_id"),
                    "_id > ?",
                    arrayOf(lastSentSmsId.toString()),
                    "_id ASC",
                )
                ?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        if (id <= lastSentSmsId) continue
                        lastSentSmsId = id
                        val phone = c.getString(1) ?: ""
                        val body = c.getString(2) ?: ""
                        val sendTime = c.getLong(3) / 1000L
                        val subId = c.getInt(4)
                        val json =
                            JSONObject().apply {
                                put("type", "sms-send")
                                put("phone", phone)
                                put("message", body)
                                put("slot_id", subId)
                                put("send_time", sendTime)
                            }
                        onEvent(json)
                    }
                }
        } catch (e: Exception) {
            LogManager.logWarn("SYS_INPUT", "Query sent SMS failed: ${e.message}")
        }
    }

    // ── Calls ──

    private fun registerCallStateListener() {
        if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) {
            LogManager.logWarn("SYS_INPUT", "缺少 READ_PHONE_STATE 权限，跳过通话监听")
            return
        }
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return
        val cb =
            object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    val prev = lastCallState
                    lastCallState = state
                    when {
                        state == TelephonyManager.CALL_STATE_RINGING &&
                            prev == TelephonyManager.CALL_STATE_IDLE &&
                            callConfig.incoming -> {
                            emitCallEvent("in-call")
                        }
                        state == TelephonyManager.CALL_STATE_OFFHOOK &&
                            prev == TelephonyManager.CALL_STATE_IDLE &&
                            callConfig.outgoing -> {
                            emitCallEvent("out-call")
                        }
                    }
                }
            }
        try {
            tm.registerTelephonyCallback(context.mainExecutor, cb)
            telephonyManager = tm
            callCallback = cb
        } catch (e: Exception) {
            LogManager.logWarn("SYS_INPUT", "Register CallStateListener failed: ${e.message}")
        }
    }

    private fun emitCallEvent(type: String) {
        val phone = queryLatestCallNumber()
        val json =
            JSONObject().apply {
                put("type", type)
                put("phone", phone)
                put("slot_id", -1)
            }
        onEvent(json)
    }

    private fun queryLatestCallNumber(): String {
        if (!hasPermission(Manifest.permission.READ_CALL_LOG)) return ""
        return try {
            context.contentResolver
                .query(
                    CallLog.Calls.CONTENT_URI,
                    arrayOf(CallLog.Calls.NUMBER),
                    null,
                    null,
                    "${CallLog.Calls.DATE} DESC LIMIT 1",
                )
                ?.use { c -> if (c.moveToFirst()) c.getString(0) ?: "" else "" } ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun hasPermission(perm: String): Boolean =
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
}
