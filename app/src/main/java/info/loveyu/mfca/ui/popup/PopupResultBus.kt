package info.loveyu.mfca.ui.popup

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * 弹窗结果回传总线。
 *
 * 主进程弹窗直接完成 [CompletableFuture]；独立 `:popup` 进程弹窗通过显式内部广播回传。
 */
internal object PopupResultBus {
    const val ACTION_POPUP_RESULT = "info.loveyu.mfca.action.POPUP_RESULT"
    const val EXTRA_RESULT_JSON = "popup_result_json"

    private val pending = ConcurrentHashMap<String, CompletableFuture<PopupResult>>()

    @Volatile
    private var receiverRegistered = false

    fun ensureReceiverRegistered(context: Context) {
        if (receiverRegistered) return
        synchronized(this) {
            if (receiverRegistered) return
            val appCtx = context.applicationContext
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(
                        ctx: Context?,
                        intent: Intent?,
                    ) {
                        val json = intent?.getStringExtra(EXTRA_RESULT_JSON) ?: return
                        runCatching { PopupResult.fromJsonString(json) }
                            .getOrNull()
                            ?.let(::complete)
                    }
                }
            ContextCompat.registerReceiver(
                appCtx,
                receiver,
                IntentFilter(ACTION_POPUP_RESULT),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }
    }

    private const val MAX_BROADCAST_RESULT_BYTES = 256 * 1024

    /** 发送结果到主进程（兼容同进程与 `:popup` 独立进程）。 */
    fun emitResult(
        context: Context,
        result: PopupResult,
    ) {
        complete(result)
        val rawJson = result.toJsonString()
        val safeJson =
            if (rawJson.toByteArray(Charsets.UTF_8).size > MAX_BROADCAST_RESULT_BYTES) {
                result.copy(data = result.data?.take(64 * 1024)?.plus("...(truncated)")).toJsonString()
            } else {
                rawJson
            }
        val intent =
            Intent(ACTION_POPUP_RESULT).apply {
                setPackage(context.packageName)
                putExtra(EXTRA_RESULT_JSON, safeJson)
            }
        runCatching { context.sendBroadcast(intent) }.onFailure { e ->
            info.loveyu.mfca.util.LogManager.logWarn("POPUP", "emitResult broadcast failed: ${e.message}")
        }
    }

    fun register(requestId: String): CompletableFuture<PopupResult> {
        val future = CompletableFuture<PopupResult>()
        pending[requestId] = future
        return future
    }

    fun awaitResult(
        requestId: String,
        future: CompletableFuture<PopupResult>,
        timeoutMs: Long,
    ): PopupResult =
        try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            PopupResult(requestId = requestId, dismissed = true, timedOut = true)
        } finally {
            pending.remove(requestId)
        }

    fun complete(result: PopupResult) {
        pending.remove(result.requestId)?.complete(result)
    }
}
