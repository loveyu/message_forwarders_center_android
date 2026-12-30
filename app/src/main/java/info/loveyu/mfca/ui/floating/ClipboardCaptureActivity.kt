package info.loveyu.mfca.ui.floating

import android.content.ClipData
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import info.loveyu.mfca.R
import info.loveyu.mfca.input.InputManager
import info.loveyu.mfca.input.action.ActionInput
import info.loveyu.mfca.util.LogManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 透明浮动快捷捕获 Activity（整合原 NotiHub ClipboardFloatingActivity 与最新相册图发送）。
 *
 * 通过短暂获得窗口焦点绕过 Android 10+ 后台剪贴板读取限制（含焦点延迟重试），投递到 [ActionInput] 后立即销毁。
 */
class ClipboardCaptureActivity : ComponentActivity() {

    companion object {
        const val ACTION_SEND_CLIPBOARD = "info.loveyu.mfca.ACTION_SEND_CLIPBOARD"
        const val ACTION_SEND_IMAGE = "info.loveyu.mfca.ACTION_SEND_IMAGE"
        const val EXTRA_MODE = "mode"
        const val MODE_CLIPBOARD = "clipboard"
        const val MODE_LATEST_IMAGE = "latest_image"
        private const val CLIPBOARD_RETRY_COUNT = 3
        private const val MAX_CLIPBOARD_TEXT_CHARS = 512 * 1024
    }

    private var handled = false
    private var activeJob: Job? = null

    private val mediaPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            if (results.values.any { it } || ClipboardImageEncoder.hasMediaReadAccess(this)) {
                dispatchLatestImage()
            } else {
                showToastAndLog("需要相册读取权限才能发送最新图片", "permission denied")
                finish()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(View(this).apply { setBackgroundColor(Color.TRANSPARENT) })
        if (isLatestImageMode()) {
            handled = true
            ensureMediaPermissionAndDispatch()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        activeJob?.cancel()
        activeJob = null
        handled = false
        if (isLatestImageMode()) {
            handled = true
            ensureMediaPermissionAndDispatch()
        } else if (hasWindowFocus()) {
            handled = true
            dispatchClipboard()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !handled) {
            handled = true
            dispatchClipboard()
        }
    }

    /** 统一弹出 Toast 并记录对应的 INFO 日志，避免用户看到提示但日志无迹可寻。 */
    private fun showToastAndLog(message: String, detail: String? = null) {
        val logMsg = if (detail.isNullOrBlank()) message else "$message ($detail)"
        LogManager.logInfo("ACTION_INPUT", logMsg)
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun isLatestImageMode(): Boolean =
        intent?.action == ACTION_SEND_IMAGE || intent?.getStringExtra(EXTRA_MODE) == MODE_LATEST_IMAGE

    private fun ensureMediaPermissionAndDispatch() {
        if (ClipboardImageEncoder.hasMediaReadAccess(this)) {
            dispatchLatestImage()
        } else {
            mediaPermissionLauncher.launch(ClipboardImageEncoder.mediaPermissionsToRequest())
        }
    }

    private fun dispatchClipboard() {
        ClipboardImageEncoder.readPrimaryClipItem(this)?.let {
            handleClipItem(it)
            return
        }
        // MIUI / Android 14+ 透明 Activity 首帧可能尚未拿到剪贴板权限，短暂延迟重试
        activeJob?.cancel()
        activeJob =
            lifecycleScope.launch {
            var item: ClipData.Item? = null
            for (attempt in 1..CLIPBOARD_RETRY_COUNT) {
                delay(150L * attempt)
                item = ClipboardImageEncoder.readPrimaryClipItem(this@ClipboardCaptureActivity)
                if (item != null) break
            }
            if (item == null) {
                showToastAndLog(getString(R.string.clipboard_action_empty), "primaryClip empty after retry")
                finish()
            } else {
                handleClipItem(item)
            }
        }
    }

    private fun noActiveActionMessage(): String =
        if (InputManager.hasConfiguredActionInputs()) {
            "当前网络条件未启用 action 输入源"
        } else {
            "未配置 action 输入源"
        }

    private fun handleClipItem(item: ClipData.Item) {
        activeJob?.cancel()
        activeJob =
            lifecycleScope.launch {
            val uri = item.uri
            val isImageUri =
                uri != null &&
                    withContext(Dispatchers.IO) {
                        runCatching { contentResolver.getType(uri)?.startsWith("image/") == true }.getOrDefault(false)
                    }
            if (uri != null && isImageUri) {
                val result = withContext(Dispatchers.IO) { ClipboardImageEncoder.readUriImageAsBase64(contentResolver, uri) }
                when (result) {
                    is EncodeResult.Success -> {
                        val sent =
                            withContext(Dispatchers.IO) {
                                ActionInput.emitAction(ActionInput.TYPE_CLIPBOARD_IMAGE, result.base64, result.mimeType)
                            }
                        if (sent > 0) {
                            showToastAndLog(getString(R.string.clipboard_action_sent), "clipboardImage, inputs=$sent")
                        } else {
                            showToastAndLog(noActiveActionMessage(), "clipboardImage, no active ActionInput")
                        }
                    }
                    is EncodeResult.Failure -> {
                        showToastAndLog(getString(R.string.clipboard_action_empty), "clipboardImage uri=$uri: ${result.reason}")
                    }
                }
                finish()
                return@launch
            }

            // coerceToText 在剪贴板为非图片 content:// URI 时会同步打开内容流，放 IO 线程并限制长度防 ANR/OOM
            val text =
                withContext(Dispatchers.IO) {
                    runCatching { item.coerceToText(this@ClipboardCaptureActivity)?.toString() }.getOrNull()
                }?.let { raw ->
                    if (raw.length > MAX_CLIPBOARD_TEXT_CHARS) raw.substring(0, MAX_CLIPBOARD_TEXT_CHARS) else raw
                }
            if (text.isNullOrEmpty()) {
                showToastAndLog(getString(R.string.clipboard_action_empty), "clipboard text empty")
                finish()
                return@launch
            }
            val sent = withContext(Dispatchers.IO) { ActionInput.emitAction(ActionInput.TYPE_CLIPBOARD_TEXT, text) }
            if (sent > 0) {
                showToastAndLog(getString(R.string.clipboard_action_sent), "clipboardText len=${text.length}, inputs=$sent")
            } else {
                showToastAndLog(noActiveActionMessage(), "clipboardText, no active ActionInput")
            }
            finish()
        }
    }

    private fun dispatchLatestImage() {
        activeJob?.cancel()
        activeJob =
            lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { ClipboardImageEncoder.readLatestGalleryImage(contentResolver) }
            when (result) {
                is GalleryResult.Success -> {
                    val img = result.image
                    val sent =
                        withContext(Dispatchers.IO) {
                            ActionInput.emitAction(ActionInput.TYPE_LATEST_IMAGE, img.base64, img.mimeType, img.fileName)
                        }
                    if (sent > 0) {
                        showToastAndLog(
                            getString(R.string.image_action_sent),
                            "latestImage file=${img.fileName}, b64Len=${img.base64.length}, inputs=$sent",
                        )
                    } else {
                        showToastAndLog(noActiveActionMessage(), "latestImage, no active ActionInput")
                    }
                }
                is GalleryResult.Failure -> {
                    showToastAndLog(getString(R.string.image_action_empty), result.reason)
                }
            }
            finish()
        }
    }
}
