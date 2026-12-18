package info.loveyu.mfca.ui.floating

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
                Toast.makeText(this, "需要相册读取权限才能发送最新图片", Toast.LENGTH_SHORT).show()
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

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !handled) {
            handled = true
            dispatchClipboard()
        }
    }

    private fun isLatestImageMode(): Boolean =
        intent?.action == ACTION_SEND_IMAGE || intent?.getStringExtra(EXTRA_MODE) == MODE_LATEST_IMAGE

    private fun ensureMediaPermissionAndDispatch() {
        val perm =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_IMAGES
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
        if (ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED) {
            dispatchLatestImage()
        } else {
            mediaPermissionLauncher.launch(perm)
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
                Toast.makeText(this@ClipboardCaptureActivity, getString(R.string.clipboard_action_empty), Toast.LENGTH_SHORT).show()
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
                val encoded = withContext(Dispatchers.IO) { readUriImageAsBase64(uri) }
                if (encoded != null) {
                    val sent = ActionInput.emitAction(ActionInput.TYPE_CLIPBOARD_IMAGE, encoded.first, encoded.second)
                    val tip = if (sent > 0) getString(R.string.clipboard_action_sent) else "未配置 action 输入源"
                    Toast.makeText(this@ClipboardCaptureActivity, tip, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@ClipboardCaptureActivity, getString(R.string.clipboard_action_empty), Toast.LENGTH_SHORT).show()
                }
                finish()
            }
            return
        }

        val text = item.coerceToText(this)?.toString()
        if (text.isNullOrEmpty()) {
            Toast.makeText(this, getString(R.string.clipboard_action_empty), Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val sent = ActionInput.emitAction(ActionInput.TYPE_CLIPBOARD_TEXT, text)
        val tip = if (sent > 0) getString(R.string.clipboard_action_sent) else "未配置 action 输入源"
        Toast.makeText(this, tip, Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun dispatchLatestImage() {
        lifecycleScope.launch {
            val img = withContext(Dispatchers.IO) { readLatestGalleryImage() }
            if (img != null) {
                val sent = ActionInput.emitAction(ActionInput.TYPE_LATEST_IMAGE, img.base64, img.mimeType, img.fileName)
                val tip = if (sent > 0) getString(R.string.image_action_sent) else "未配置 action 输入源"
                Toast.makeText(this@ClipboardCaptureActivity, tip, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@ClipboardCaptureActivity, getString(R.string.image_action_empty), Toast.LENGTH_SHORT).show()
            }
            finish()
        }
    }

    private data class GalleryImage(val base64: String, val mimeType: String, val fileName: String?)

    private fun readLatestGalleryImage(): GalleryImage? {
        return try {
            val projection =
                arrayOf(
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.DISPLAY_NAME,
                    MediaStore.Images.Media.MIME_TYPE,
                )
            contentResolver
                .query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    null,
                    null,
                    "${MediaStore.Images.Media.DATE_ADDED} DESC",
                )
                ?.use { cursor ->
                    if (!cursor.moveToFirst()) return null
                    val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID))
                    val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME))
                    val uri = Uri.withAppendedPath(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id.toString())
                    val encoded = readUriImageAsBase64(uri) ?: return null
                    GalleryImage(encoded.first, encoded.second, name)
                }
        } catch (e: Exception) {
            LogManager.logWarn("ACTION_INPUT", "Read latest image failed: ${e.message}")
            null
        }
    }

    private fun readUriImageAsBase64(uri: Uri): Pair<String, String>? {
        var decoded: Bitmap? = null
        var scaled: Bitmap? = null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                ?: return null
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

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
                } ?: return null
            scaled = scaleIfNeeded(decoded)
            val baos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 85, baos)
            Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP) to "image/jpeg"
        } catch (e: Exception) {
            LogManager.logWarn("ACTION_INPUT", "Decode image uri failed: ${e.message}")
            null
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
