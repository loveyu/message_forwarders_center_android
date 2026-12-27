package info.loveyu.mfca.ui.floating

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Base64
import android.view.View
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import info.loveyu.mfca.R
import info.loveyu.mfca.input.action.ActionInput
import info.loveyu.mfca.util.LogManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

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
        private const val MAX_IMAGE_DIM = 1920
        private const val CLIPBOARD_RETRY_COUNT = 3
    }

    private var handled = false

    private val mediaPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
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
        val fullPerm =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_IMAGES
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
        val hasFullAccess = ContextCompat.checkSelfPermission(this, fullPerm) == PackageManager.PERMISSION_GRANTED
        val hasPartialAccess =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) ==
                PackageManager.PERMISSION_GRANTED
        if (hasFullAccess || hasPartialAccess) {
            dispatchLatestImage()
        } else {
            mediaPermissionLauncher.launch(fullPerm)
        }
    }

    private fun dispatchClipboard() {
        val immediateItem = readPrimaryClipItem()
        if (immediateItem != null) {
            handleClipItem(immediateItem)
            return
        }
        // MIUI / Android 14+ 透明 Activity 首帧可能尚未拿到剪贴板权限，短暂延迟重试
        lifecycleScope.launch {
            var item: ClipData.Item? = null
            for (attempt in 1..CLIPBOARD_RETRY_COUNT) {
                delay(150L * attempt)
                item = readPrimaryClipItem()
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

    private fun readPrimaryClipItem(): ClipData.Item? {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        val clip =
            try {
                cm.primaryClip
            } catch (e: Exception) {
                LogManager.logWarn("ACTION_INPUT", "Read clipboard failed: ${e.message}")
                null
            }
        return if (clip != null && clip.itemCount > 0) clip.getItemAt(0) else null
    }

    private fun handleClipItem(item: ClipData.Item) {
        val uri = item.uri
        if (uri != null && (contentResolver.getType(uri)?.startsWith("image/") == true)) {
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) { readUriImageAsBase64(uri) }
                when (result) {
                    is EncodeResult.Success -> {
                        val sent =
                            withContext(Dispatchers.IO) {
                                ActionInput.emitAction(ActionInput.TYPE_CLIPBOARD_IMAGE, result.base64, result.mimeType)
                            }
                        if (sent > 0) {
                            showToastAndLog(getString(R.string.clipboard_action_sent), "clipboardImage, inputs=$sent")
                        } else {
                            showToastAndLog("未配置 action 输入源", "clipboardImage, no active ActionInput")
                        }
                    }
                    is EncodeResult.Failure -> {
                        showToastAndLog(getString(R.string.clipboard_action_empty), "clipboardImage uri=$uri: ${result.reason}")
                    }
                }
                finish()
            }
            return
        }

        val text = item.coerceToText(this)?.toString()
        if (text.isNullOrEmpty()) {
            showToastAndLog(getString(R.string.clipboard_action_empty), "clipboard text empty")
            finish()
            return
        }
        lifecycleScope.launch {
            val sent = withContext(Dispatchers.IO) { ActionInput.emitAction(ActionInput.TYPE_CLIPBOARD_TEXT, text) }
            if (sent > 0) {
                showToastAndLog(getString(R.string.clipboard_action_sent), "clipboardText len=${text.length}, inputs=$sent")
            } else {
                showToastAndLog("未配置 action 输入源", "clipboardText, no active ActionInput")
            }
            finish()
        }
    }

    private fun dispatchLatestImage() {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { readLatestGalleryImage() }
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
                        showToastAndLog("未配置 action 输入源", "latestImage, no active ActionInput")
                    }
                }
                is GalleryResult.Failure -> {
                    showToastAndLog(getString(R.string.image_action_empty), result.reason)
                }
            }
            finish()
        }
    }

    private data class GalleryImage(val base64: String, val mimeType: String, val fileName: String?)

    private sealed interface GalleryResult {
        data class Success(val image: GalleryImage) : GalleryResult

        data class Failure(val reason: String) : GalleryResult
    }

    private sealed interface EncodeResult {
        data class Success(val base64: String, val mimeType: String) : EncodeResult

        data class Failure(val reason: String) : EncodeResult
    }

    private fun readLatestGalleryImage(): GalleryResult {
        return try {
            val projection =
                arrayOf(
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.MIME_TYPE,
                )
            val selection =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    "${MediaStore.Images.Media.IS_PENDING} = 0"
                } else {
                    null
                }
            val cursor =
                contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    null,
                    "${MediaStore.Images.Media.DATE_ADDED} DESC",
                ) ?: return GalleryResult.Failure("MediaStore query returned null")

            cursor.use { c ->
                if (!c.moveToFirst()) return GalleryResult.Failure("MediaStore cursor empty (count=0)")
                val id = c.getLong(c.getColumnIndexOrThrow(MediaStore.Images.Media._ID))
                val name = c.getString(c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME))
                val mime = c.getString(c.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE))
                val uri = Uri.withAppendedPath(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id.toString())
                when (val encoded = readUriImageAsBase64(uri)) {
                    is EncodeResult.Success ->
                        GalleryResult.Success(GalleryImage(encoded.base64, encoded.mimeType, name))
                    is EncodeResult.Failure ->
                        GalleryResult.Failure("id=$id, name=$name, mime=$mime: ${encoded.reason}")
                }
            }
        } catch (e: Exception) {
            GalleryResult.Failure("Read latest image exception: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun readUriImageAsBase64(uri: Uri): EncodeResult {
        var decoded: Bitmap? = null
        var scaled: Bitmap? = null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            // decodeStream 在 inJustDecodeBounds=true 时固定返回 null，需先判空流本身
            val boundsStream =
                contentResolver.openInputStream(uri)
                    ?: return EncodeResult.Failure("openInputStream returned null (bounds)")
            boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return EncodeResult.Failure("invalid bounds: ${bounds.outWidth}x${bounds.outHeight}")
            }

            var sampleSize = 1
            while (
                bounds.outWidth / (sampleSize * 2) >= MAX_IMAGE_DIM ||
                    bounds.outHeight / (sampleSize * 2) >= MAX_IMAGE_DIM
            ) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            decoded =
                contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, decodeOpts)
                } ?: return EncodeResult.Failure("decodeStream returned null (sampleSize=$sampleSize)")
            scaled = scaleIfNeeded(decoded)
            val baos = ByteArrayOutputStream()
            // 下游 image_clipboard_mqtt 与默认 image/png 契约一致，避免 JPEG 字节被误标为 PNG
            scaled.compress(Bitmap.CompressFormat.PNG, 100, baos)
            EncodeResult.Success(Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP), "image/png")
        } catch (e: Exception) {
            EncodeResult.Failure("Decode image exception: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            if (scaled != null && scaled !== decoded && !scaled.isRecycled) {
                scaled.recycle()
            }
            if (decoded != null && !decoded.isRecycled) {
                decoded.recycle()
            }
        }
    }

    private fun scaleIfNeeded(bmp: Bitmap): Bitmap {
        val maxSide = maxOf(bmp.width, bmp.height)
        if (maxSide <= MAX_IMAGE_DIM) return bmp
        val ratio = MAX_IMAGE_DIM.toFloat() / maxSide
        return Bitmap.createScaledBitmap(
            bmp,
            (bmp.width * ratio).toInt().coerceAtLeast(1),
            (bmp.height * ratio).toInt().coerceAtLeast(1),
            true,
        )
    }
}
