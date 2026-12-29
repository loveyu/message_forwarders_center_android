package info.loveyu.mfca.debug

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import fi.iki.elonen.NanoHTTPD.Response.Status
import info.loveyu.mfca.m2m.ui.M2mRuntimeDetailActivity
import info.loveyu.mfca.ui.main.MainActivity
import info.loveyu.mfca.ui.tools.ToolsActivity
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject

/**
 * 远程调试 API：App 页面直达导航与返回处理器。
 *
 * 通过 App 进程内主线程启动目标 Activity（含未导出内部页），替代 ADB 模拟点击，
 * 并同步等待页面进入 onResume 后返回最新前台状态。
 */
internal class DebugApiNavigationHandlers(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val registry = DebugApiPageRegistry(context)

    companion object {
        private const val DEFAULT_WAIT_MS = 1_500
        private const val MAX_WAIT_MS = 5_000
    }

    // ── 页面目录查询 ──

    fun handleListPages(): ApiResult {
        val current = DebugScreenshotHelper.currentActivity()
        val arr = JSONArray()
        DebugApiPageRegistry.PAGE_SPECS.forEach { spec ->
            arr.put(
                JSONObject().apply {
                    put("page", spec.key)
                    put("activity", spec.activityClass.simpleName)
                    put("className", spec.activityClass.name)
                    put("description", spec.description)
                    if (spec.paramsHint.isNotEmpty()) put("params", spec.paramsHint)
                    if (spec.aliases.isNotEmpty()) put("aliases", JSONArray(spec.aliases))
                },
            )
        }
        return ApiResult.ok(
            JSONObject().apply {
                put("currentActivity", current?.first?.javaClass?.simpleName ?: JSONObject.NULL)
                put("resumed", current?.second ?: false)
                put("fallbackSupported", true)
                put(
                    "fallbackHint",
                    "page 或 className 也可直接传本应用任意已注册 Activity 类名（支持简单名、相对名或全限定名）并配合 extras 透传参数",
                )
                put("pages", arr)
            },
        )
    }

    // ── 打开任意页面 ──

    fun handleOpenPage(body: String): ApiResult {
        val obj =
            parseJsonObjectOrNull(body)
                ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是有效的 JSON 对象")
        val targetName =
            obj.optNavString("page")
                ?: obj.optNavString("className")
                ?: return ApiResult.error(
                    Status.BAD_REQUEST,
                    "缺少 page 或 className 参数（可先调用 GET /api/debug/ui/pages 查看页面列表）",
                )
        val params = obj.optJSONObject("params") ?: obj
        val extras = obj.optJSONObject("extras")
        val replace = obj.optBoolean("replace", true)
        val waitMs = obj.optInt("waitMs", DEFAULT_WAIT_MS).coerceIn(0, MAX_WAIT_MS)

        val resolved =
            registry.buildTargetIntent(targetName, params, extras).getOrElse { err ->
                return ApiResult.error(Status.BAD_REQUEST, err.message ?: "无法解析目标页面: $targetName")
            }
        val (pageKey, targetClassName, intent) = resolved

        val startNs = System.nanoTime()
        val prevSeq = DebugScreenshotHelper.currentResumeSeq()
        val prevActivity = DebugScreenshotHelper.currentActivity()?.first
        val sameActivityInPlace =
            prevActivity != null &&
                prevActivity.javaClass.name == targetClassName &&
                (targetClassName == MainActivity::class.java.name ||
                    targetClassName == ToolsActivity::class.java.name ||
                    targetClassName == M2mRuntimeDetailActivity::class.java.name)
        if (sameActivityInPlace || targetClassName == MainActivity::class.java.name) {
            intent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }

        val replacedPrevious =
            replace &&
                prevActivity != null &&
                !sameActivityInPlace &&
                prevActivity !is MainActivity &&
                targetClassName != MainActivity::class.java.name

        val launchErr =
            runOnMainThread {
                if (prevActivity != null && !prevActivity.isFinishing && !prevActivity.isDestroyed) {
                    prevActivity.startActivity(intent)
                    if (replacedPrevious) prevActivity.finish()
                } else {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                }
            }
        if (launchErr != null) {
            return ApiResult.error(Status.INTERNAL_ERROR, "启动页面失败: ${launchErr.message}")
        }

        val waitedHit =
            when {
                waitMs <= 0 -> false
                sameActivityInPlace -> {
                    runOnMainThread {}
                    Thread.sleep(minOf(waitMs.toLong(), 250L))
                    true
                }
                else -> DebugScreenshotHelper.waitForResume(prevSeq, targetClassName, waitMs.toLong())
            }
        val after = DebugScreenshotHelper.currentActivity()
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
        return ApiResult.ok(
            JSONObject().apply {
                put("page", pageKey)
                put("targetActivity", targetClassName.substringAfterLast('.'))
                put("targetClassName", targetClassName)
                put("currentActivity", after?.first?.javaClass?.simpleName ?: JSONObject.NULL)
                put("resumed", after?.second ?: false)
                put("matched", waitedHit || after?.first?.javaClass?.name == targetClassName)
                put("replacedPrevious", replacedPrevious)
                put("elapsedMs", elapsedMs)
                if (after == null || !after.second) {
                    put("warning", "页面已发起启动但尚未回到前台，若 App 在后台可能受 Android 后台启动限制")
                }
            },
        )
    }

    // ── 返回上一页或回到主页 ──

    fun handleBack(body: String): ApiResult {
        val obj =
            if (body.isBlank()) {
                JSONObject()
            } else {
                parseJsonObjectOrNull(body)
                    ?: return ApiResult.error(Status.BAD_REQUEST, "请求体必须是有效的 JSON 对象")
            }
        val toHome = obj.optBoolean("home", false)
        val tabRaw = obj.optNavString("tab")
        val waitMs = obj.optInt("waitMs", DEFAULT_WAIT_MS).coerceIn(0, MAX_WAIT_MS)
        val prevSeq = DebugScreenshotHelper.currentResumeSeq()
        val current = DebugScreenshotHelper.currentActivity()?.first

        if (toHome) {
            val intent =
                Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    if (tabRaw != null) {
                        val tab =
                            MainActivity.parseTab(tabRaw)
                                ?: return ApiResult.error(
                                    Status.BAD_REQUEST,
                                    "不支持的 tab: $tabRaw（可选: home/notify/clipboard/vpn）",
                                )
                        putExtra(MainActivity.EXTRA_INITIAL_TAB, tab.name)
                    }
                }
            val err =
                runOnMainThread {
                    if (current != null && !current.isFinishing && !current.isDestroyed) {
                        current.startActivity(intent)
                    } else {
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                    }
                }
            if (err != null) return ApiResult.error(Status.INTERNAL_ERROR, "返回主页失败: ${err.message}")
            if (current !is MainActivity && waitMs > 0) {
                DebugScreenshotHelper.waitForResume(prevSeq, MainActivity::class.java.name, waitMs.toLong())
            } else {
                Thread.sleep(minOf(waitMs.toLong(), 200L))
            }
        } else {
            if (current == null) {
                return ApiResult.error(Status.CONFLICT, "当前没有活跃页面可返回")
            }
            if (current is MainActivity) {
                return ApiResult.ok(
                    JSONObject().apply {
                        put("closed", false)
                        put("currentActivity", "MainActivity")
                        put("message", "当前已在主页")
                    },
                )
            }
            val err = runOnMainThread { current.finish() }
            if (err != null) return ApiResult.error(Status.INTERNAL_ERROR, "关闭页面失败: ${err.message}")
            if (waitMs > 0) {
                DebugScreenshotHelper.waitForResume(prevSeq, null, waitMs.toLong())
            }
        }

        val after = DebugScreenshotHelper.currentActivity()
        return ApiResult.ok(
            JSONObject().apply {
                put("closed", !toHome)
                put("home", toHome)
                put("currentActivity", after?.first?.javaClass?.simpleName ?: JSONObject.NULL)
                put("resumed", after?.second ?: false)
            },
        )
    }

    private fun runOnMainThread(block: () -> Unit): Throwable? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return runCatching(block).exceptionOrNull()
        }
        val err = AtomicReference<Throwable?>(null)
        val latch = CountDownLatch(1)
        mainHandler.post {
            try {
                block()
            } catch (t: Throwable) {
                err.set(t)
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(3, TimeUnit.SECONDS)) {
            return IllegalStateException("主线程页面切换超时")
        }
        return err.get()
    }
}
