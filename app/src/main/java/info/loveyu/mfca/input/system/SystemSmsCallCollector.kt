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
import androidx.core.content.ContextCompat
import info.loveyu.mfca.config.models.SystemCallConfig
import info.loveyu.mfca.config.models.SystemSmsConfig
import info.loveyu.mfca.util.LogManager
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 短信与通话系统事件采集器（收短信 / 发短信 / 来电 / 去电）。
 */
internal class SystemSmsCallCollector(
    private val context: Context,
    private val smsConfig: SystemSmsConfig,
    private val callConfig: SystemCallConfig,
    private val onEvent: (JSONObject) -> Unit,
) {
    private val observerLock = Any()
    private val sessionGen = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var started: Boolean = false
    private var contactHelper: SystemCallContactHelper? = null
    private var contactExecutor: ExecutorService? = null
    private var smsEventExecutor: ExecutorService? = null
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    private var smsReceiver: BroadcastReceiver? = null
    private var sentSmsObserver: ContentObserver? = null
    private var lastSentSmsId: Long = -1L

    private var callLogObserver: ContentObserver? = null
    private var lastCallLogId: Long = -1L

    fun start() {
        synchronized(observerLock) {
            stopLocked()
            val needSmsReceived = smsConfig.received
            val needSmsSent = smsConfig.sent
            val needCall = callConfig.incoming || callConfig.outgoing
            if (!needSmsReceived && !needSmsSent && !needCall) return

            val myGen = sessionGen.incrementAndGet()
            started = true
            val handler =
                if (needSmsSent || needCall) {
                    val thread = HandlerThread("SystemSmsCallCollector").apply { start() }
                    workerThread = thread
                    Handler(thread.looper).also { workerHandler = it }
                } else {
                    null
                }
            if (needCall) {
                contactHelper = SystemCallContactHelper(context)
                contactExecutor =
                    ThreadPoolExecutor(
                        1,
                        1,
                        60L,
                        TimeUnit.SECONDS,
                        LinkedBlockingQueue(64),
                        { r -> Thread(r, "SystemCallContactLookup").apply { isDaemon = true } },
                        ThreadPoolExecutor.DiscardOldestPolicy(),
                    ).apply { allowCoreThreadTimeOut(true) }
            }
            if (needSmsReceived) {
                smsEventExecutor =
                    ThreadPoolExecutor(
                        1,
                        1,
                        60L,
                        TimeUnit.SECONDS,
                        LinkedBlockingQueue(64),
                        { r -> Thread(r, "SystemSmsEventWorker").apply { isDaemon = true } },
                        ThreadPoolExecutor.DiscardOldestPolicy(),
                    ).apply { allowCoreThreadTimeOut(true) }
                registerSmsReceived()
            }
            if (needSmsSent && handler != null) registerSmsSentObserver(handler, myGen)
            if (needCall && handler != null) registerCallLogObserver(handler, myGen)
        }
    }

    fun stop() {
        synchronized(observerLock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        sessionGen.incrementAndGet()
        started = false
        val handler = workerHandler
        val thread = workerThread
        workerHandler = null
        workerThread = null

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

        callLogObserver?.let {
            try {
                context.contentResolver.unregisterContentObserver(it)
            } catch (_: Exception) {
            }
        }
        callLogObserver = null

        thread?.quitSafely()
        smsEventExecutor?.shutdownNow()
        smsEventExecutor = null
        contactExecutor?.shutdownNow()
        contactExecutor = null
        contactHelper?.shutdown()
        contactHelper = null
        lastSentSmsId = -1L
        lastCallLogId = -1L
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
                    // 广播回调卸载至有界后台单线程执行，避免主线程触发规则引擎阻塞
                    val exec = smsEventExecutor
                    if (exec != null && !exec.isShutdown) {
                        try {
                            exec.execute {
                                if (started) onEvent(json)
                            }
                        } catch (_: Exception) {
                        }
                    }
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

    private fun registerSmsSentObserver(handler: Handler, myGen: Long) {
        if (!hasPermission(Manifest.permission.READ_SMS)) {
            LogManager.logWarn("SYS_INPUT", "缺少 READ_SMS 权限，跳过发短信监听")
            return
        }
        handler.post {
            if (!started || sessionGen.get() != myGen) return@post
            val latestId = queryLatestSentSmsId()
            val observer =
                object : ContentObserver(handler) {
                    override fun onChange(selfChange: Boolean) {
                        if (!started || sessionGen.get() != myGen) return
                        checkNewSentSms()
                    }
                }
            try {
                context.contentResolver.registerContentObserver(Uri.parse("content://sms"), true, observer)
                val stale =
                    synchronized(observerLock) {
                        if (!started || sessionGen.get() != myGen) {
                            true
                        } else {
                            lastSentSmsId = latestId
                            sentSmsObserver = observer
                            false
                        }
                    }
                if (stale) {
                    runCatching { context.contentResolver.unregisterContentObserver(observer) }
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
            -1L
        }
    }

    private fun checkNewSentSms() {
        if (lastSentSmsId < 0L) {
            lastSentSmsId = queryLatestSentSmsId()
            return
        }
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

    private fun registerCallLogObserver(handler: Handler, myGen: Long) {
        if (!hasPermission(Manifest.permission.READ_CALL_LOG)) {
            LogManager.logWarn("SYS_INPUT", "缺少 READ_CALL_LOG 权限，跳过通话监听")
            return
        }
        handler.post {
            if (!started || sessionGen.get() != myGen) return@post
            // Android 15 对动态注册的 ACTION_PHONE_STATE_CHANGED 广播施加 READ_PRIVILEGED_PHONE_STATE 拦截，
            // 直接监听 CallLog 内容变化可在无特权权限下可靠获取来/去电号码与发生时间。
            val latestId = queryLatestCallLogId()
            val observer =
                object : ContentObserver(handler) {
                    override fun onChange(selfChange: Boolean) {
                        if (!started || sessionGen.get() != myGen) return
                        checkNewCallLogs()
                    }
                }
            try {
                context.contentResolver.registerContentObserver(CallLog.Calls.CONTENT_URI, true, observer)
                val stale =
                    synchronized(observerLock) {
                        if (!started || sessionGen.get() != myGen) {
                            true
                        } else {
                            lastCallLogId = latestId
                            callLogObserver = observer
                            false
                        }
                    }
                if (stale) {
                    runCatching { context.contentResolver.unregisterContentObserver(observer) }
                }
            } catch (e: Exception) {
                LogManager.logWarn("SYS_INPUT", "Register CallLog observer failed: ${e.message}")
            }
        }
    }

    private fun queryLatestCallLogId(): Long {
        return try {
            val queryArgs =
                Bundle().apply {
                    putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(CallLog.Calls._ID))
                    putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
                    putInt(ContentResolver.QUERY_ARG_LIMIT, 1)
                }
            context.contentResolver
                .query(
                    CallLog.Calls.CONTENT_URI,
                    arrayOf(CallLog.Calls._ID),
                    queryArgs,
                    null,
                )
                ?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L } ?: 0L
        } catch (e: Exception) {
            LogManager.logWarn("SYS_INPUT", "Query latest call log id failed: ${e.message}")
            -1L
        }
    }

    private fun checkNewCallLogs() {
        if (lastCallLogId < 0L) {
            lastCallLogId = queryLatestCallLogId()
            return
        }
        try {
            val queryArgs =
                Bundle().apply {
                    putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${CallLog.Calls._ID} > ?")
                    putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(lastCallLogId.toString()))
                    putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(CallLog.Calls._ID))
                    putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_ASCENDING)
                }
            context.contentResolver
                .query(
                    CallLog.Calls.CONTENT_URI,
                    arrayOf(
                        CallLog.Calls._ID,
                        CallLog.Calls.NUMBER,
                        CallLog.Calls.TYPE,
                        CallLog.Calls.DATE,
                        CallLog.Calls.DURATION,
                    ),
                    queryArgs,
                    null,
                )
                ?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        if (id <= lastCallLogId) continue
                        lastCallLogId = id
                        val number = c.getString(1)?.trim().orEmpty()
                        val callType = c.getInt(2)
                        val dateMs = c.getLong(3)
                        val durationSec = c.getLong(4).coerceAtLeast(0L)
                        if (number.isEmpty()) continue
                        val eventType =
                            when {
                                callType == CallLog.Calls.OUTGOING_TYPE && callConfig.outgoing -> "out-call"
                                callType != CallLog.Calls.OUTGOING_TYPE && callConfig.incoming -> "in-call"
                                else -> continue
                            }
                        val callStatus = mapCallStatus(callType)
                        emitCallEvent(
                            type = eventType,
                            phone = number,
                            slotId = -1,
                            timestampSec = dateMs / 1000.0,
                            callStatus = callStatus,
                            durationSec = durationSec,
                        )
                    }
                }
        } catch (e: Exception) {
            LogManager.logWarn("SYS_INPUT", "Query new call logs failed: ${e.message}")
        }
    }

    private fun mapCallStatus(callType: Int): String =
        when (callType) {
            CallLog.Calls.INCOMING_TYPE -> "answered"
            CallLog.Calls.OUTGOING_TYPE -> "outgoing"
            CallLog.Calls.MISSED_TYPE -> "missed"
            CallLog.Calls.VOICEMAIL_TYPE -> "voicemail"
            CallLog.Calls.REJECTED_TYPE -> "rejected"
            CallLog.Calls.BLOCKED_TYPE -> "blocked"
            CallLog.Calls.ANSWERED_EXTERNALLY_TYPE -> "answered_externally"
            else -> "unknown"
        }

    private fun emitCallEvent(
        type: String,
        phone: String,
        slotId: Int,
        timestampSec: Double,
        callStatus: String,
        durationSec: Long,
    ) {
        val helper = contactHelper
        val executor = contactExecutor
        val dispatch = {
            if (started) {
                val contact = helper?.lookup(phone)
                val json =
                    JSONObject().apply {
                        put("type", type)
                        put("phone", phone)
                        put("slot_id", slotId)
                        put("call_status", callStatus)
                        put("duration", durationSec)
                        if (timestampSec > 0.0) put("t", timestampSec)
                        if (contact != null) {
                            if (contact.name.isNotEmpty()) put("contact_name", contact.name)
                            if (contact.avatarUrl.isNotEmpty()) put("contact_avatar", contact.avatarUrl)
                        }
                    }
                onEvent(json)
            }
        }
        // 将联系人查询与头像 HTTP 上传异步卸载，避免阻塞 SMS / CallLog 监听线程。
        if (executor != null && !executor.isShutdown) {
            try {
                executor.execute { dispatch() }
            } catch (_: Exception) {
            }
        }
    }

    private fun hasPermission(perm: String): Boolean =
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
}
