package info.loveyu.mfca.ui.syncthing

import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel

/** Syncthing Device ID 二维码生成与 CameraX YUV 帧解码辅助。 */
internal object SyncthingQrHelper {
    private val decodeHints =
        mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.CHARACTER_SET to "UTF-8",
            DecodeHintType.TRY_HARDER to true,
        )

    /** 将文本编码为黑白二维码 Bitmap（含标准 2 格静区）。 */
    fun generateQrBitmap(content: String, sizePx: Int = 560): Bitmap? {
        val text = content.trim()
        if (text.isEmpty()) return null
        return runCatching {
            val hints =
                mapOf(
                    EncodeHintType.CHARACTER_SET to "UTF-8",
                    EncodeHintType.MARGIN to 2,
                    EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
                )
            val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
            val width = matrix.width
            val height = matrix.height
            val pixels = IntArray(width * height)
            for (y in 0 until height) {
                val rowOffset = y * width
                for (x in 0 until width) {
                    pixels[rowOffset + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
                }
            }
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
                setPixels(pixels, 0, width, 0, 0, width, height)
            }
        }.getOrNull()
    }

    /** 从 CameraX `ImageProxy` 的 Y 平面（灰度亮度通道）解码二维码文本（可复用外部 reader 减少帧分配）。 */
    fun decodeYPlane(
        yBytes: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int,
        reader: QRCodeReader = QRCodeReader(),
    ): String? {
        if (width <= 0 || height <= 0 || rowStride < width) return null
        val normalized =
            if (rowStride == width) {
                yBytes
            } else {
                ByteArray(width * height).also { dst ->
                    for (row in 0 until height) {
                        val srcPos = row * rowStride
                        if (srcPos + width <= yBytes.size) {
                            System.arraycopy(yBytes, srcPos, dst, row * width, width)
                        }
                    }
                }
            }
        return runCatching {
            val source = PlanarYUVLuminanceSource(normalized, width, height, 0, 0, width, height, false)
            reader.decode(BinaryBitmap(HybridBinarizer(source)), decodeHints).text?.trim()
        }.also {
            reader.reset()
        }.getOrNull()
    }
}
