package info.loveyu.mfca.ui.floating

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Base64
import androidx.core.content.ContextCompat
import info.loveyu.mfca.util.LogManager
import java.io.ByteArrayOutputStream

internal data class GalleryImage(val base64: String, val mimeType: String, val fileName: String?)

internal sealed interface GalleryResult {
    data class Success(val image: GalleryImage) : GalleryResult

    data class Failure(val reason: String) : GalleryResult
}

internal sealed interface EncodeResult {
    data class Success(val base64: String, val mimeType: String) : EncodeResult

    data class Failure(val reason: String) : EncodeResult
}

/** 负责相册最新图片查询与图片等比缩放/PNG Base64 编码，供 [ClipboardCaptureActivity] 在 IO 线程调用。 */
internal object ClipboardImageEncoder {
    private const val MAX_IMAGE_DIM = 1920
    private const val MAX_DECODE_PIXELS = 12_000_000L

    fun hasMediaReadAccess(context: Context): Boolean {
        val fullPerm =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.READ_MEDIA_IMAGES
            } else {
                Manifest.permission.READ_EXTERNAL_STORAGE
            }
        val hasFullAccess =
            ContextCompat.checkSelfPermission(context, fullPerm) == PackageManager.PERMISSION_GRANTED
        val hasPartialAccess =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
                ) == PackageManager.PERMISSION_GRANTED
        return hasFullAccess || hasPartialAccess
    }

    fun mediaPermissionsToRequest(): Array<String> =
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                arrayOf(
                    Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
                )
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
            else ->
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    fun readPrimaryClipItem(context: Context): ClipData.Item? {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
        val clip =
            try {
                cm.primaryClip
            } catch (e: Exception) {
                LogManager.logWarn("ACTION_INPUT", "Read clipboard failed: ${e.message}")
                null
            }
        return if (clip != null && clip.itemCount > 0) clip.getItemAt(0) else null
    }

    fun readLatestGalleryImage(contentResolver: ContentResolver): GalleryResult {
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
                when (val encoded = readUriImageAsBase64(contentResolver, uri)) {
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

    fun readUriImageAsBase64(contentResolver: ContentResolver, uri: Uri): EncodeResult {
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
            // 控制解码后尺寸贴近 MAX_IMAGE_DIM 且总像素不超 12MP，避免 3839×3839 临界退化到 sampleSize=1
            while (
                (bounds.outWidth / sampleSize > MAX_IMAGE_DIM * 3 / 2 ||
                    bounds.outHeight / sampleSize > MAX_IMAGE_DIM * 3 / 2 ||
                    (bounds.outWidth / sampleSize).toLong() * (bounds.outHeight / sampleSize).toLong() >
                        MAX_DECODE_PIXELS) &&
                    (bounds.outWidth / (sampleSize * 2) >= MAX_IMAGE_DIM / 2 ||
                        bounds.outHeight / (sampleSize * 2) >= MAX_IMAGE_DIM / 2)
            ) {
                sampleSize *= 2
            }

            // 强制 ARGB_8888 避免 Android 13+ HDR 照片按 RGBA_F16 翻倍占用堆内存
            val decodeOpts =
                BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
            decoded =
                contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, decodeOpts)
                } ?: return EncodeResult.Failure("decodeStream returned null (sampleSize=$sampleSize)")
            scaled = scaleIfNeeded(decoded)
            if (scaled !== decoded && !decoded.isRecycled) {
                decoded.recycle()
                decoded = null
            }
            val pngBytes =
                ByteArrayOutputStream().use { baos ->
                    // 下游 image_clipboard_mqtt 与默认 image/png 契约一致，避免 JPEG 字节被误标为 PNG
                    scaled.compress(Bitmap.CompressFormat.PNG, 100, baos)
                    baos.toByteArray()
                }
            if (!scaled.isRecycled) {
                scaled.recycle()
            }
            scaled = null
            decoded = null
            EncodeResult.Success(Base64.encodeToString(pngBytes, Base64.NO_WRAP), "image/png")
        } catch (e: OutOfMemoryError) {
            LogManager.logError("ACTION_INPUT", "Decode image OOM: ${e.message}")
            EncodeResult.Failure("Decode image out of memory")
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
