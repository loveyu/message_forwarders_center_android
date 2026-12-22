package info.loveyu.mfca.shell

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import info.loveyu.mfca.util.LogManager
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap

/** 外部 Termux / 专用包通过 PendingIntent 回传的原始执行结果。 */
internal data class TermuxCommandCallbackResult(
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
    val err: Int,
    val errmsg: String?,
)

/**
 * 接收外部 Termux / 兼容专用包 `RUN_COMMAND` 异步回传结果的静态广播接收器。
 *
 * 在 `AndroidManifest.xml` 中注册为 `exported="false"`，并由 [ShellCommandExecutor]
 * 以显式 `ComponentName` + `FLAG_MUTABLE` 创建 `PendingIntent`，满足 Android 14+ 安全限制。
 */
internal class TermuxCommandResultReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "SHELL_TERMUX"
        const val EXTRA_REQUEST_ID = "info.loveyu.mfca.shell.EXTRA_REQUEST_ID"
        const val EXTRA_RESULT_BUNDLE = "result"

        private val pendingRequests =
            ConcurrentHashMap<String, CompletableFuture<TermuxCommandCallbackResult>>()

        fun registerRequest(requestId: String): CompletableFuture<TermuxCommandCallbackResult> {
            val future = CompletableFuture<TermuxCommandCallbackResult>()
            pendingRequests[requestId] = future
            return future
        }

        fun unregisterRequest(requestId: String) {
            pendingRequests.remove(requestId)
        }
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        if (intent == null) return
        val requestId = intent.getStringExtra(EXTRA_REQUEST_ID)
        if (requestId.isNullOrBlank()) {
            LogManager.logWarn(TAG, "收到缺少 requestId 的 Termux 结果回调，已忽略")
            return
        }
        val future = pendingRequests.remove(requestId) ?: return
        val resultBundle = intent.getBundleExtra(EXTRA_RESULT_BUNDLE)
        val callbackResult =
            if (resultBundle != null) {
                TermuxCommandCallbackResult(
                    stdout = resultBundle.getString("stdout") ?: "",
                    stderr = resultBundle.getString("stderr") ?: "",
                    exitCode = resultBundle.getInt("exitCode", -1),
                    err = resultBundle.getInt("err", 0),
                    errmsg = resultBundle.getString("errmsg"),
                )
            } else {
                TermuxCommandCallbackResult(
                    stdout = "",
                    stderr = "",
                    exitCode = -1,
                    err = -1,
                    errmsg = "目标包回调缺少 result Bundle",
                )
            }
        future.complete(callbackResult)
    }
}
