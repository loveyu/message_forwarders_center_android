package info.loveyu.mfca.input.system

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.provider.CallLog
import android.provider.Telephony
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
    @Volatile private var started: Boolean = false
    private var contactHelper: SystemCallContactHelper? = null
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    private var smsReceiver: BroadcastReceiver? = null
    private var sentSmsObserver: ContentObserver? = null
    private var lastSentSmsId: Long = -1L

    private var phoneStateReceiver: BroadcastReceiver? = null
    private var lastCallState: Int = TelephonyManager.CALL_STATE_IDLE
    private var pendingFallbackType: String? = null
    private var pendingFallbackSlotId: Int = -1
    private var incomingEmittedForRing: Boolean = false
    private var outgoingEmittedForCall: Boolean = false
    private var lastKnownCallLogDate: Long = 0L
    private var pendingFallbackRunnable: Runnable? = null

    fun start() {
        stop()
        started = true
        val thread = HandlerThread("SystemSmsCallCollector").apply { start() }
        val handler = Handler(thread.looper)
        workerThread = thread
        workerHandler = handler
        contactHelper = SystemCallContactHelper(context)

        if (smsConfig.received) registerSmsReceived()
        if (smsConfig.sent) registerSmsSentObserver(handler)
        if (callConfig.incoming || callConfig.outgoing) registerCallStateReceiver(handler)
    }

    fun stop() {
        started = false
        val handler = workerHandler
        val thread = workerThread
        workerHandler = null
        workerThread = null

        pendingFallbackRunnable?.let { handler?.removeCallbacks(it) }
        pendingFallbackRunnable = null
        handler?.removeCallbacksAndMessages(null)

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

        phoneStateReceiver?.let {
            try {
                context.unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }
        phoneStateReceiver = null

        thread?.quitSafely()
        contactHelper?.shutdown()
        contactHelper = null
        lastCallState = TelephonyManager.CALL_STATE_IDLE
        pendingFallbackType = null
        pendingFallbackSlotId = -1
        incomingEmittedForRing = false
        outgoingEmittedForCall = false
        lastKnownCallLogDate = 0L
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

    private fun registerSmsSentObserver(handler: Handler) {
        if (!hasPermission(Manifest.permission.READ_SMS)) {
            LogManager.logWarn("SYS_INPUT", "缺少 READ_SMS 权限，跳过发短信监听")
            return
        }
        handler.post {
            if (!started) return@post
            lastSentSmsId = queryLatestSentSmsId()
            if (!started) return@post
            val observer =
                object : ContentObserver(handler) {
                    override fun onChange(selfChange: Boolean) {
                        if (!started) return
                        checkNewSentSms()
                    }
                }
            try {
                context.contentResolver.registerContentObserver(Uri.parse("content://sms"), true, observer)
                if (!started) {
                    context.contentResolver.unregisterContentObserver(observer)
                } else {
                    sentSmsObserver = observer
                }
            } catch (e: Exception) {
                LogManager.logWarn("SYS_INPUT", "Register sent SMS observer failed: ${e.message}")
            }
        }
    }

    private fun queryLatestSentSmsId(): Long {
        return try {
            val queryArgs =
                Bundle().apply {
                    putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf("_id"))
                    putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
                    putInt(ContentResolver.QUERY_ARG_LIMIT, 1)
                }
            context.contentResolver
                .query(
                    Uri.parse("content://sms/sent"),
                    arrayOf("_id"),
                    queryArgs,
                    null,
                )
                ?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L } ?: 0L
        } catch (e: Exception) {
            LogManager.logWarn("SYS_INPUT", "Query latest sent SMS id failed: ${e.message}")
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

    private fun registerCallStateReceiver(handler: Handler) {
        if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) {
            LogManager.logWarn("SYS_INPUT", "缺少 READ_PHONE_STATE 权限，跳过通话监听")
            return
        }
        handler.post {
            if (!started) return@post
            lastKnownCallLogDate = queryLatestCall()?.second ?: 0L
            if (!started) return@post
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context?, intent: Intent?) {
                        if (!started || intent?.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
                        val stateStr = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
                        @Suppress("DEPRECATION")
                        val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)?.trim().orEmpty()
                        val slotId =
                            intent.getIntExtra(
                                "subscription",
                                intent.getIntExtra("android.telephony.extra.SUBSCRIPTION_INDEX", -1),
                            )
                        handler.post {
                            if (!started) return@post
                            handlePhoneStateChanged(handler, stateStr, number, slotId)
                        }
                    }
                }
            try {
                ContextCompat.registerReceiver(
                    context,
                    receiver,
                    IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED),
                    ContextCompat.RECEIVER_EXPORTED,
                )
                if (!started) {
                    try {
                        context.unregisterReceiver(receiver)
                    } catch (_: Exception) {
                    }
                } else {
                    phoneStateReceiver = receiver
                }
            } catch (e: Exception) {
                LogManager.logWarn("SYS_INPUT", "Register ACTION_PHONE_STATE_CHANGED receiver failed: ${e.message}")
            }
        }
    }

    private fun handlePhoneStateChanged(handler: Handler, stateStr: String, number: String, slotId: Int) {
        when (stateStr) {
            TelephonyManager.EXTRA_STATE_RINGING -> {
                cancelPendingFallback(handler)
                val enteringRing = lastCallState != TelephonyManager.CALL_STATE_RINGING
                if (enteringRing) {
                    // 同时覆盖 IDLE->RINGING 与通话中来电等待 OFFHOOK->RINGING。
                    incomingEmittedForRing = false
                    lastKnownCallLogDate = queryLatestCall()?.second ?: lastKnownCallLogDate
                    if (callConfig.incoming) {
                        pendingFallbackType = "in-call"
                        pendingFallbackSlotId = slotId
                    }
                }
                lastCallState = TelephonyManager.CALL_STATE_RINGING
                if (callConfig.incoming && !incomingEmittedForRing && number.isNotEmpty()) {
                    incomingEmittedForRing = true
                    pendingFallbackType = null
                    pendingFallbackSlotId = -1
                    emitCallEvent("in-call", number, slotId)
                }
            }
            TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                cancelPendingFallback(handler)
                val fromIdle = lastCallState == TelephonyManager.CALL_STATE_IDLE
                if (fromIdle) {
                    outgoingEmittedForCall = false
                    lastKnownCallLogDate = queryLatestCall()?.second ?: lastKnownCallLogDate
                    if (callConfig.outgoing) {
                        pendingFallbackType = "out-call"
                        pendingFallbackSlotId = slotId
                    }
                }
                lastCallState = TelephonyManager.CALL_STATE_OFFHOOK
                if (callConfig.outgoing && pendingFallbackType == "out-call" && !outgoingEmittedForCall && number.isNotEmpty()) {
                    outgoingEmittedForCall = true
                    pendingFallbackType = null
                    pendingFallbackSlotId = -1
                    emitCallEvent("out-call", number, slotId)
                }
            }
            TelephonyManager.EXTRA_STATE_IDLE -> {
                val typeToFallback = pendingFallbackType
                val fallbackSlotId = pendingFallbackSlotId
                val baselineDate = lastKnownCallLogDate
                lastCallState = TelephonyManager.CALL_STATE_IDLE
                pendingFallbackType = null
                pendingFallbackSlotId = -1
                incomingEmittedForRing = false
                outgoingEmittedForCall = false
                if (typeToFallback != null) {
                    scheduleCallLogFallback(handler, typeToFallback, fallbackSlotId, baselineDate, attempt = 0)
                }
            }
        }
    }

    private fun scheduleCallLogFallback(
        handler: Handler,
        type: String,
        slotId: Int,
        baselineDate: Long,
        attempt: Int,
    ) {
        val delayMs = CALL_LOG_FALLBACK_DELAYS_MS[attempt]
        val runnable = Runnable {
            pendingFallbackRunnable = null
            if (!started) return@Runnable
            val latest = queryLatestCall()
            if (latest != null && latest.second > baselineDate && latest.first.isNotEmpty()) {
                lastKnownCallLogDate = latest.second
                emitCallEvent(type, latest.first, slotId)
            } else if (attempt + 1 < CALL_LOG_FALLBACK_DELAYS_MS.size) {
                scheduleCallLogFallback(handler, type, slotId, baselineDate, attempt + 1)
            } else {
                LogManager.logWarn("SYS_INPUT", "通话结束兜底未获取到新号码 (type=$type)")
            }
        }
        pendingFallbackRunnable = runnable
        handler.postDelayed(runnable, delayMs)
    }

    private fun cancelPendingFallback(handler: Handler) {
        pendingFallbackRunnable?.let { handler.removeCallbacks(it) }
        pendingFallbackRunnable = null
    }

    private fun emitCallEvent(type: String, phone: String, slotId: Int) {
        val contact = contactHelper?.lookup(phone)
        val json =
            JSONObject().apply {
                put("type", type)
                put("phone", phone)
                put("slot_id", slotId)
                if (contact != null) {
                    if (contact.name.isNotEmpty()) put("contact_name", contact.name)
                    if (contact.avatarUrl.isNotEmpty()) put("contact_avatar", contact.avatarUrl)
                }
            }
        onEvent(json)
    }

    private fun queryLatestCall(): Pair<String, Long>? {
        if (!hasPermission(Manifest.permission.READ_CALL_LOG)) return null
        return try {
            val queryArgs =
                Bundle().apply {
                    putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(CallLog.Calls.DATE))
                    putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
                    putInt(ContentResolver.QUERY_ARG_LIMIT, 1)
                }
            context.contentResolver
                .query(
                    CallLog.Calls.CONTENT_URI,
                    arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE),
                    queryArgs,
                    null,
                )
                ?.use { c ->
                    if (c.moveToFirst()) {
                        (c.getString(0)?.trim().orEmpty()) to c.getLong(1)
                    } else {
                        null
                    }
                }
        } catch (e: Exception) {
            LogManager.logWarn("SYS_INPUT", "Query latest call log failed: ${e.message}")
            null
        }
    }

    private fun hasPermission(perm: String): Boolean =
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED

    private companion object {
        // 首次 1.5s，若未写入 CallLog 再追加等待 2.5s 重试一次（共 4s 窗口）。
        val CALL_LOG_FALLBACK_DELAYS_MS = longArrayOf(1500L, 2500L)
    }
}
