package info.loveyu.mfca.debug

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.PixelCopy
import android.view.View
import android.view.WindowManager
import android.view.inspector.WindowInspector
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt
import org.json.JSONObject

internal enum class ScreenshotSize(
    val key: String,
    val maxWidth: Int,
    val defaultFormat: String,
    val defaultQuality: Int,
) {
    SMALL("small", 480, "jpeg", 75),
    MEDIUM("medium", 720, "jpeg", 80),
    LARGE("large", 1080, "jpeg", 85),
    ORIGINAL("original", 0, "png", 100),
    ;

    companion object {
        val allowedKeysText: String = entries.joinToString(", ") { it.key }

        fun parseOrNull(raw: String?): ScreenshotSize? {
            if (raw.isNullOrBlank()) return null
            val normalized = raw.trim().lowercase()
            return entries.firstOrNull { it.key == normalized }
        }
    }
}

/**
 * App 内前台页面截图工具（供远程调试 API 调用）。
 *
 * 优先使用 PixelCopy 捕获当前 Activity Window（完整支持 Compose 硬件渲染与 WebView），
 * 必要时回退到 DecorView Canvas 绘制，避免依赖 ADB screencap。
 */
internal object DebugScreenshotHelper {

    private const val CAPTURE_TIMEOUT_MS = 5_000L

    @Volatile private var resumedActivityRef: WeakReference<Activity>? = null
    @Volatile private var lastAliveActivityRef: WeakReference<Activity>? = null
    private val resumeLock = Object()
    @Volatile private var resumeSeq = 0L

    private val pixelCopyHandler: Handler by lazy {
        val thread = HandlerThread("debug-screenshot-copy").apply { start() }
        Handler(thread.looper)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val captureLock = Any()

    data class ScreenshotData(
        val activityName: String,
        val isResumed: Boolean,
        val size: ScreenshotSize,
        val format: String,
        val mimeType: String,
        val originalWidth: Int,
        val originalHeight: Int,
        val width: Int,
        val height: Int,
        val bytes: ByteArray,
        val elapsedMs: Long,
    ) {
        fun toJson(): JSONObject =
            JSONObject().apply {
                put("activity", activityName)
                put("resumed", isResumed)
                put("size", size.key)
                put("format", format)
                put("mimeType", mimeType)
                put("originalWidth", originalWidth)
                put("originalHeight", originalHeight)
                put("width", width)
                put("height", height)
                put("sizeBytes", bytes.size)
                put("elapsedMs", elapsedMs)
                put("base64", Base64.getEncoder().encodeToString(bytes))
            }
    }

    /** 按预设尺寸计算等比缩放后的目标宽高。 */
    internal fun computeTargetDimensions(
        srcWidth: Int,
        srcHeight: Int,
        size: ScreenshotSize,
    ): Pair<Int, Int> {
        if (size.maxWidth <= 0 || srcWidth <= size.maxWidth) {
            return srcWidth to srcHeight
        }
        val scale = size.maxWidth.toFloat() / srcWidth.toFloat()
        val targetHeight = (srcHeight * scale).roundToInt().coerceAtLeast(1)
        return size.maxWidth to targetHeight
    }

    fun onActivityStarted(activity: Activity) {
        lastAliveActivityRef = WeakReference(activity)
    }

    fun onActivityResumed(activity: Activity) {
        resumedActivityRef = WeakReference(activity)
        lastAliveActivityRef = WeakReference(activity)
        synchronized(resumeLock) {
            resumeSeq++
            resumeLock.notifyAll()
        }
    }

    fun onActivityPaused(activity: Activity) {
        if (resumedActivityRef?.get() === activity) {
            resumedActivityRef = null
        }
    }

    fun onActivityDestroyed(activity: Activity) {
        if (resumedActivityRef?.get() === activity) {
            resumedActivityRef = null
        }
        if (lastAliveActivityRef?.get() === activity) {
            lastAliveActivityRef = null
        }
    }

    fun currentActivityName(): String? {
        val act = resolveTargetActivity()?.first ?: return null
        return act::class.java.simpleName
    }

    /** 返回当前活跃 Activity 及其是否处于 resumed 状态。 */
    fun currentActivity(): Pair<Activity, Boolean>? = resolveTargetActivity()

    /** 返回当前 resume 版本号，配合 [waitForResume] 同步等待页面切换就绪。 */
    fun currentResumeSeq(): Long = resumeSeq

    /** 等待页面进入 onResume（满足 seq > sinceSeq 且可选匹配目标类名），返回最终是否命中。 */
    fun waitForResume(
        sinceSeq: Long,
        expectedClassName: String? = null,
        timeoutMs: Long = 1_500L,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(0L)
        synchronized(resumeLock) {
            while (true) {
                val act = resumedActivityRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
                val seqMatched = resumeSeq > sinceSeq
                val nameMatched = expectedClassName == null || act?.javaClass?.name == expectedClassName
                if (seqMatched && act != null && nameMatched) return true
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) return false
                runCatching { resumeLock.wait(remaining) }
            }
        }
    }

    private fun resolveTargetActivity(): Pair<Activity, Boolean>? {
        resumedActivityRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }?.let {
            return it to true
        }
        lastAliveActivityRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }?.let {
            return it to false
        }
        return null
    }

    /**
     * 捕获当前活跃 Activity 的界面截图并按指定分辨率预设压缩编码。
     *
     * @param size 必填预设分辨率档位（small/medium/large/original）
     * @param format 可选编码格式（null 时使用档位默认格式：压缩档默认 jpeg，original 默认 png）
     * @param quality 可选压缩质量 `1..100`（null 时使用档位默认质量）
     */
    fun captureCurrentActivity(
        size: ScreenshotSize,
        format: String? = null,
        quality: Int? = null,
    ): Result<ScreenshotData> {
        val startNs = System.nanoTime()
        val resolved = resolveTargetActivity()
        if (resolved == null) {
            return Result.failure(
                IllegalStateException("当前没有活跃的 App 页面可截图（请先打开 App 界面）"),
            )
        }
        val (activity, isResumed) = resolved

        val effectiveFormat = (format?.takeIf { it.isNotBlank() } ?: size.defaultFormat).trim().lowercase()
        val (compressFormat, mimeType) =
            when (effectiveFormat) {
                "png" -> Bitmap.CompressFormat.PNG to "image/png"
                "jpg",
                "jpeg" -> Bitmap.CompressFormat.JPEG to "image/jpeg"
                "webp" -> {
                    val fmt =
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            Bitmap.CompressFormat.WEBP_LOSSY
                        } else {
                            @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP
                        }
                    fmt to "image/webp"
                }
                else ->
                    return Result.failure(
                        IllegalArgumentException("不支持的图片格式: $effectiveFormat（可选: png, jpeg, webp）"),
                    )
            }
        val clampedQuality = (quality ?: size.defaultQuality).coerceIn(1, 100)

        var rawBitmap: Bitmap? = null
        var finalBitmap: Bitmap? = null
        return synchronized(captureLock) {
            try {
                rawBitmap = captureBitmapFromActivity(activity)
                val originalWidth = rawBitmap.width
                val originalHeight = rawBitmap.height
                val (targetWidth, targetHeight) =
                    computeTargetDimensions(originalWidth, originalHeight, size)
                finalBitmap =
                    if (targetWidth != originalWidth || targetHeight != originalHeight) {
                        Bitmap.createScaledBitmap(rawBitmap, targetWidth, targetHeight, true)
                    } else {
                        rawBitmap
                    }

                val out = ByteArrayOutputStream()
                if (!finalBitmap.compress(compressFormat, clampedQuality, out)) {
                    return@synchronized Result.failure(IllegalStateException("图片编码失败"))
                }
                val bytes = out.toByteArray()
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                Result.success(
                    ScreenshotData(
                        activityName = activity::class.java.simpleName,
                        isResumed = isResumed,
                        size = size,
                        format = if (effectiveFormat == "jpg") "jpeg" else effectiveFormat,
                        mimeType = mimeType,
                        originalWidth = originalWidth,
                        originalHeight = originalHeight,
                        width = finalBitmap.width,
                        height = finalBitmap.height,
                        bytes = bytes,
                        elapsedMs = elapsedMs,
                    ),
                )
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                if (finalBitmap != null && finalBitmap !== rawBitmap && !finalBitmap.isRecycled) {
                    finalBitmap.recycle()
                }
                if (rawBitmap != null && !rawBitmap.isRecycled) {
                    rawBitmap.recycle()
                }
            }
        }
    }

    private fun captureBitmapFromActivity(activity: Activity): Bitmap {
        val latch = CountDownLatch(1)
        val timedOut = AtomicBoolean(false)
        val capturedRef = AtomicReference<Bitmap?>(null)
        val errorRef = AtomicReference<Throwable?>(null)

        fun publishBitmap(bmp: Bitmap) {
            capturedRef.set(bmp)
            if (timedOut.get()) {
                capturedRef.getAndSet(null)?.let { if (!it.isRecycled) it.recycle() }
            }
        }

        mainHandler.post {
            try {
                if (timedOut.get()) {
                    latch.countDown()
                    return@post
                }
                if (activity.isFinishing || activity.isDestroyed) {
                    errorRef.set(IllegalStateException("页面正在关闭，无法截图"))
                    latch.countDown()
                    return@post
                }
                val window = activity.window
                val decorView = window?.decorView
                if (window == null || decorView == null || decorView.width <= 0 || decorView.height <= 0) {
                    errorRef.set(IllegalStateException("页面尚未完成布局，无法截图"))
                    latch.countDown()
                    return@post
                }

                val bitmap =
                    Bitmap.createBitmap(decorView.width, decorView.height, Bitmap.Config.ARGB_8888)
                try {
                    PixelCopy.request(
                        window,
                        bitmap,
                        { copyResult ->
                            if (timedOut.get()) {
                                if (!bitmap.isRecycled) bitmap.recycle()
                                latch.countDown()
                                return@request
                            }
                            if (copyResult == PixelCopy.SUCCESS) {
                                // 切回主线程将上层弹窗/BottomSheet/菜单窗口合成到截图中
                                mainHandler.post {
                                    try {
                                        if (timedOut.get()) {
                                            if (!bitmap.isRecycled) bitmap.recycle()
                                        } else {
                                            compositeOverlayWindows(bitmap, decorView)
                                            publishBitmap(bitmap)
                                        }
                                    } catch (_: Throwable) {
                                        if (timedOut.get()) {
                                            if (!bitmap.isRecycled) bitmap.recycle()
                                        } else if (!bitmap.isRecycled) {
                                            publishBitmap(bitmap)
                                        }
                                    } finally {
                                        latch.countDown()
                                    }
                                }
                            } else {
                                // 回退到主线程 DecorView 绘制
                                mainHandler.post {
                                    try {
                                        if (timedOut.get() || activity.isFinishing || activity.isDestroyed) {
                                            if (!bitmap.isRecycled) bitmap.recycle()
                                            errorRef.set(IllegalStateException("页面正在关闭，无法截图"))
                                        } else {
                                            decorView.draw(Canvas(bitmap))
                                            compositeOverlayWindows(bitmap, decorView)
                                            publishBitmap(bitmap)
                                        }
                                    } catch (drawErr: Throwable) {
                                        if (!bitmap.isRecycled) bitmap.recycle()
                                        errorRef.set(
                                            IllegalStateException(
                                                "PixelCopy 失败 (code=$copyResult)，Canvas 回退也失败: ${drawErr.message}",
                                            ),
                                        )
                                    } finally {
                                        latch.countDown()
                                    }
                                }
                            }
                        },
                        pixelCopyHandler,
                    )
                } catch (e: Throwable) {
                    // 部分窗口 Surface 尚未就绪时直接回退 Canvas
                    try {
                        if (timedOut.get() || activity.isFinishing || activity.isDestroyed) {
                            if (!bitmap.isRecycled) bitmap.recycle()
                            errorRef.set(IllegalStateException("页面正在关闭，无法截图"))
                        } else {
                            decorView.draw(Canvas(bitmap))
                            compositeOverlayWindows(bitmap, decorView)
                            publishBitmap(bitmap)
                        }
                    } catch (drawErr: Throwable) {
                        if (!bitmap.isRecycled) bitmap.recycle()
                        errorRef.set(e)
                    } finally {
                        latch.countDown()
                    }
                }
            } catch (e: Throwable) {
                errorRef.set(e)
                latch.countDown()
            }
        }

        if (!latch.await(CAPTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            timedOut.set(true)
            capturedRef.getAndSet(null)?.let { bmp -> if (!bmp.isRecycled) bmp.recycle() }
            throw IllegalStateException("页面截图超时 (${CAPTURE_TIMEOUT_MS}ms)")
        }
        errorRef.get()?.let { throw it }
        return capturedRef.get() ?: throw IllegalStateException("未获取到截图位图")
    }

    /**
     * 将位于当前 Activity 之上的同进程浮层窗口（AlertDialog / ModalBottomSheet / DropdownMenu 等）
     * 按 Z 序合成到底层截图中；单浮层绘制失败时安全跳过，不影响主画面输出。
     */
    private fun compositeOverlayWindows(baseBitmap: Bitmap, baseDecorView: View) {
        val views = runCatching { WindowInspector.getGlobalWindowViews() }.getOrNull() ?: return
        val baseIndex = views.indexOf(baseDecorView)
        if (baseIndex < 0 || baseIndex >= views.lastIndex) return

        val baseLoc = IntArray(2).also { baseDecorView.getLocationOnScreen(it) }
        val overlayLoc = IntArray(2)
        val canvas = Canvas(baseBitmap)

        for (i in (baseIndex + 1) until views.size) {
            val overlay = views[i]
            if (!overlay.isShown || overlay.width <= 0 || overlay.height <= 0) continue
            val lp = overlay.layoutParams as? WindowManager.LayoutParams
            if (lp != null && lp.type == WindowManager.LayoutParams.TYPE_BASE_APPLICATION) continue

            runCatching {
                if (lp != null && (lp.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND) != 0 && lp.dimAmount > 0f) {
                    val alpha = (lp.dimAmount.coerceIn(0f, 1f) * 255f).roundToInt()
                    canvas.drawColor(Color.argb(alpha, 0, 0, 0))
                }
                overlay.getLocationOnScreen(overlayLoc)
                val dx = (overlayLoc[0] - baseLoc[0]).toFloat()
                val dy = (overlayLoc[1] - baseLoc[1]).toFloat()
                val saveCount = canvas.save()
                try {
                    canvas.translate(dx, dy)
                    overlay.draw(canvas)
                } finally {
                    canvas.restoreToCount(saveCount)
                }
            }
        }
    }
}
