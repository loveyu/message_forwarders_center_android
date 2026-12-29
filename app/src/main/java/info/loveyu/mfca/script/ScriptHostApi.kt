package info.loveyu.mfca.script

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Uri
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.define
import info.loveyu.mfca.ui.popup.PopupManager
import info.loveyu.mfca.ui.popup.PopupRequest
import info.loveyu.mfca.ui.popup.PopupResult
import info.loveyu.mfca.ui.popup.PopupResultBus
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.network.WifiEventMonitor
import org.json.JSONObject

/**
 * 向 QuickJS Context 注入 5 组宿主能力：`net` / `http` / `storage` / `ui` / `log`。
 *
 * 为保证类型序列化零歧义，复杂参数与返回值在桥接层统一走 JSON 字符串，并在 JS 侧用薄封装返回对象。
 */
internal class ScriptHostApi(
    private val context: Context,
) {
    private val storage = ScriptStorage(context)

    suspend fun install(
        quickJs: QuickJs,
        execCtx: ScriptExecutionContext,
        logs: MutableList<String>,
        control: ScriptExecutionControl,
    ) {
        installNativeBridge(quickJs, execCtx, logs, control)
        // 在 JS 侧挂出符合人体工学的 5 组同步 API 对象
        val bootstrapJs =
            """
            globalThis.net = {
              getCurrentWifi: () => {
                const raw = __fgHost.getCurrentWifi();
                return raw ? JSON.parse(raw) : null;
              },
              reportConnectivity: (networkHandle, hasConnectivity = true) =>
                Boolean(__fgHost.reportConnectivity(
                  networkHandle == null ? null : String(networkHandle),
                  Boolean(hasConnectivity),
                )),
            };
            globalThis.http = {
              request: (opts) => JSON.parse(__fgHost.httpRequest(JSON.stringify(opts || {}))),
              get: (url, opts) => JSON.parse(__fgHost.httpRequest(JSON.stringify({ ...(opts || {}), method: "GET", url }))),
              post: (url, body, opts) => JSON.parse(__fgHost.httpRequest(JSON.stringify({
                ...(opts || {}),
                method: "POST",
                url,
                body: typeof body === "string" ? body : JSON.stringify(body ?? ""),
              }))),
            };
            globalThis.storage = {
              get: (key, opts) => __fgHost.storageGet(String(key), Boolean(opts && opts.shared)),
              set: (key, val, opts) => __fgHost.storageSet(String(key), val == null ? null : String(val), Boolean(opts && opts.shared)),
              remove: (key, opts) => __fgHost.storageRemove(String(key), Boolean(opts && opts.shared)),
              keys: (prefix = "", opts) => JSON.parse(__fgHost.storageKeys(String(prefix), Boolean(opts && opts.shared))),
            };
            globalThis.ui = {
              showPopup: (opts) => JSON.parse(__fgHost.showPopup(JSON.stringify(opts || {}))),
              notify: (opts) => __fgHost.notify(JSON.stringify(opts || {})),
              openUrl: (url) => __fgHost.openUrl(String(url)),
            };
            globalThis.log = {
              debug: (...args) => __fgHost.log("DEBUG", args.map(String).join(" ")),
              info: (...args) => __fgHost.log("INFO", args.map(String).join(" ")),
              warn: (...args) => __fgHost.log("WARN", args.map(String).join(" ")),
              error: (...args) => __fgHost.log("ERROR", args.map(String).join(" ")),
            };
            """.trimIndent()

        quickJs.evaluate<Any?>(bootstrapJs)
    }

    private fun installNativeBridge(
        quickJs: QuickJs,
        execCtx: ScriptExecutionContext,
        logs: MutableList<String>,
        control: ScriptExecutionControl,
    ) {
        quickJs.define("__fgHost") {
            function("getCurrentWifi") {
                WifiEventMonitor.getCurrentWifi(context)?.toJsonString()
            }
            function("reportConnectivity") { args ->
                val handle = args.getOrNull(0)?.toString()?.toLongOrNull() ?: execCtx.networkHandle
                val hasConnectivity = args.getOrNull(1) as? Boolean ?: true
                val net = handle?.let { WifiEventMonitor.getNetwork(it) } ?: return@function false
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return@function false
                runCatching {
                    // 通知系统重新探测该网络，使 Portal 认证通过后尽快解除 CAPTIVE_PORTAL 标记
                    cm.reportNetworkConnectivity(net, hasConnectivity)
                    true
                }.getOrDefault(false)
            }
            function("httpRequest") { args ->
                val optsJson = args.firstOrNull()?.toString() ?: "{}"
                ScriptHttpClient.request(
                    optionsJson = optsJson,
                    fallbackNetworkHandle = execCtx.networkHandle,
                    maxTimeoutMs = control.remainingMs(),
                    onCallCreated = { call -> control.registerCancelHook { call.cancel() } },
                )
            }
            function("storageGet") { args ->
                val key = args.getOrNull(0)?.toString().orEmpty()
                val shared = args.getOrNull(1) as? Boolean ?: false
                storage.get(execCtx.scriptName, key, shared)
            }
            function("storageSet") { args ->
                val key = args.getOrNull(0)?.toString().orEmpty()
                val value = args.getOrNull(1)?.toString()
                val shared = args.getOrNull(2) as? Boolean ?: false
                storage.set(execCtx.scriptName, key, value, shared)
            }
            function("storageRemove") { args ->
                val key = args.getOrNull(0)?.toString().orEmpty()
                val shared = args.getOrNull(1) as? Boolean ?: false
                storage.remove(execCtx.scriptName, key, shared)
            }
            function("storageKeys") { args ->
                val prefix = args.getOrNull(0)?.toString().orEmpty()
                val shared = args.getOrNull(1) as? Boolean ?: false
                storage.keys(execCtx.scriptName, prefix, shared)
            }
            function("showPopup") { args ->
                val json = args.firstOrNull()?.toString() ?: "{}"
                val obj = JSONObject(json)
                if (!obj.has("networkHandle") && execCtx.networkHandle != null) {
                    obj.put("networkHandle", execCtx.networkHandle)
                }
                var req = PopupRequest.fromJsonObject(obj)
                if (req.waitForResult) {
                    val remaining = control.remainingMs()
                    if (control.isCancelled() || remaining <= 0L) {
                        return@function PopupResult(
                            requestId = req.requestId,
                            dismissed = true,
                            timedOut = true,
                            shown = false,
                        ).toJsonString()
                    }
                    req = req.copy(timeoutMs = req.timeoutMs.coerceAtMost(remaining).coerceAtLeast(1L))
                    val unregister =
                        control.registerCancelHook {
                            PopupResultBus.complete(
                                PopupResult(requestId = req.requestId, dismissed = true, timedOut = true),
                            )
                        }
                    try {
                        PopupManager.show(context, req).toJsonString()
                    } finally {
                        unregister()
                    }
                } else {
                    PopupManager.show(context, req).toJsonString()
                }
            }
            function("notify") { args ->
                val opts = parseOptionsJson(args.firstOrNull())
                PopupManager.notify(
                    context = context,
                    title = opts.optString("title"),
                    message = opts.optString("message"),
                    url = opts.optString("url").takeIf { it.isNotBlank() },
                    tag = opts.optString("tag").takeIf { it.isNotBlank() },
                )
            }
            function("openUrl") { args ->
                val rawUrl = args.firstOrNull()?.toString().orEmpty()
                val safeUrl = info.loveyu.mfca.ui.component.sanitizeHttpUrl(rawUrl) ?: return@function false
                runCatching {
                    val intent =
                        Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl)).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                    context.startActivity(intent)
                    true
                }.getOrDefault(false)
            }
            function("log") { args ->
                val level = args.getOrNull(0)?.toString() ?: "INFO"
                val msg = args.getOrNull(1)?.toString().orEmpty()
                logs += "[$level] $msg"
                when (level) {
                    "DEBUG" -> LogManager.logDebug("SCRIPT", "[${execCtx.scriptName}] $msg")
                    "WARN" -> LogManager.logWarn("SCRIPT", "[${execCtx.scriptName}] $msg")
                    "ERROR" -> LogManager.logError("SCRIPT", "[${execCtx.scriptName}] $msg")
                    else -> LogManager.logInfo("SCRIPT", "[${execCtx.scriptName}] $msg")
                }
            }
        }
    }
}
