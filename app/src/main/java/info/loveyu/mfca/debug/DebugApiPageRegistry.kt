package info.loveyu.mfca.debug

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.ui.GeoManageActivity
import info.loveyu.mfca.m2m.ui.M2mAppSelectActivity
import info.loveyu.mfca.m2m.ui.M2mCandidateSettingsActivity
import info.loveyu.mfca.m2m.ui.M2mProvidersActivity
import info.loveyu.mfca.m2m.ui.M2mRuntimeDetailActivity
import info.loveyu.mfca.m2m.ui.M2mSwitchHistoryActivity
import info.loveyu.mfca.m2m.ui.M2mYamlViewerActivity
import info.loveyu.mfca.notification.NotifyHistoryDbHelper
import info.loveyu.mfca.test.TestHubActivity
import info.loveyu.mfca.test.input_plugin.InputPluginTestActivity
import info.loveyu.mfca.test.m2m.M2mFullTestActivity
import info.loveyu.mfca.test.m2m.M2mTestActivity
import info.loveyu.mfca.test.output_plugin.OutputPluginTestActivity
import info.loveyu.mfca.test.udp2raw.Udp2RawTestActivity
import info.loveyu.mfca.ui.allcomponents.AllComponentsActivity
import info.loveyu.mfca.ui.clipboard.ClipboardDetailActivity
import info.loveyu.mfca.ui.clipboard.ClipboardPreviewActivity
import info.loveyu.mfca.ui.component.ComponentCategory
import info.loveyu.mfca.ui.component.ComponentHealthFilter
import info.loveyu.mfca.ui.config.ConfigActivity
import info.loveyu.mfca.ui.help.HelpActivity
import info.loveyu.mfca.ui.license.LicenseActivity
import info.loveyu.mfca.ui.log.UnifiedLogActivity
import info.loveyu.mfca.ui.log.UnifiedLogSource
import info.loveyu.mfca.ui.main.MainActivity
import info.loveyu.mfca.ui.notification.CapturedNotificationsActivity
import info.loveyu.mfca.ui.notification.NotifyDetailActivity
import info.loveyu.mfca.ui.settings.SettingsActivity
import info.loveyu.mfca.ui.terminal.TerminalActivity
import info.loveyu.mfca.ui.tools.SyncthingWebGuiActivity
import info.loveyu.mfca.ui.tools.ToolsActivity
import org.json.JSONObject

/**
 * 调试导航页面目录与 Intent 构造器：集中维护所有预置页面元信息，
 * 并支持按本应用已注册 Activity 类名兜底打开任意页面。
 */
internal class DebugApiPageRegistry(private val context: Context) {

    private val notifyDb by lazy { NotifyHistoryDbHelper.getInstance(context) }
    private val clipboardDb by lazy { ClipboardHistoryDbHelper.getInstance(context) }

    internal data class PageSpec(
        val key: String,
        val activityClass: Class<out Activity>,
        val description: String,
        val paramsHint: String = "",
        val aliases: List<String> = emptyList(),
    )

    companion object {
        private val TOOL_ROUTES =
            setOf("SYNCTHING", "WIFI", "BLUETOOTH", "CELL", "APP_CHECK", "DNS", "PING", "TRACEROUTE", "MTR", "CURL")

        internal val PAGE_SPECS: List<PageSpec> =
            listOf(
                PageSpec("main", MainActivity::class.java, "主页面（底部 Tab 导航）", "tab=home|notify|clipboard|vpn, notifyId, highlight, clipboardFilter, clipboardQuery", listOf("home")),
                PageSpec("notify-detail", NotifyDetailActivity::class.java, "推送通知详情", "recordId | notifyId | latest=true, monospace, expandMeta, expandRaw"),
                PageSpec("captured-notifications", CapturedNotificationsActivity::class.java, "系统捕获通知列表", aliases = listOf("captured")),
                PageSpec("clipboard-detail", ClipboardDetailActivity::class.java, "剪贴板记录详情", "recordId | contentType | pinned=true | latest=true, monospace, formatted, expandMeta"),
                PageSpec("clipboard-preview", ClipboardPreviewActivity::class.java, "剪贴板内容预览", "recordId | contentType=json|yaml|markdown|html | latest=true"),
                PageSpec("config", ConfigActivity::class.java, "YAML 配置编辑与管理"),
                PageSpec("settings", SettingsActivity::class.java, "系统设置"),
                PageSpec("help", HelpActivity::class.java, "示例配置与帮助文档"),
                PageSpec("license", LicenseActivity::class.java, "开源许可信息"),
                PageSpec("tools", ToolsActivity::class.java, "实用工具箱（可直达子工具）", "route=SYNCTHING|WIFI|BLUETOOTH|CELL|APP_CHECK|DNS|PING|TRACEROUTE|MTR|CURL, tab=folders|devices|changes|status"),
                PageSpec("terminal", TerminalActivity::class.java, "本地交互式终端"),
                PageSpec("syncthing-web", SyncthingWebGuiActivity::class.java, "Syncthing 内嵌 Web GUI", "guiPort"),
                PageSpec("all-components", AllComponentsActivity::class.java, "全部组件状态总览", "category=LINK|INPUT|RULE|OUTPUT|QUEUE|EXTENSION, health=ALL|RUNNING|PROBLEM|DISABLED", listOf("components")),
                PageSpec("logs", UnifiedLogActivity::class.java, "统一全屏日志中心", "source=SYSTEM|M2M|BRIDGE|SYNCTHING|UDP2RAW, onlyDns, udp2rawName"),
                PageSpec("m2m-runtime", M2mRuntimeDetailActivity::class.java, "M2M 代理/Provider/连接/DNS 详情", "tab=proxies|providers|connections|dns|0..3"),
                PageSpec("m2m-providers", M2mProvidersActivity::class.java, "M2M Provider 节点管理"),
                PageSpec("m2m-switch-history", M2mSwitchHistoryActivity::class.java, "M2M 配置切换历史"),
                PageSpec("m2m-yaml", M2mYamlViewerActivity::class.java, "M2M 候选配置 YAML 查看", "candidateName"),
                PageSpec("m2m-candidate-settings", M2mCandidateSettingsActivity::class.java, "M2M 候选配置设置", "candidateName"),
                PageSpec("m2m-app-select", M2mAppSelectActivity::class.java, "M2M 分流应用选择", "profileName | globalExclude=true"),
                PageSpec("m2m-geo", GeoManageActivity::class.java, "M2M Geo 数据库管理"),
                PageSpec("test-hub", TestHubActivity::class.java, "内置调试测试中心"),
                PageSpec("test-udp2raw", Udp2RawTestActivity::class.java, "udp2raw 测试页"),
                PageSpec("test-m2m", M2mTestActivity::class.java, "m2m 测试页"),
                PageSpec("test-m2m-full", M2mFullTestActivity::class.java, "m2m 全链路 VPN 测试页"),
                PageSpec("test-input-plugin", InputPluginTestActivity::class.java, "Input 插件测试页"),
                PageSpec("test-output-plugin", OutputPluginTestActivity::class.java, "Output 插件测试页"),
            )

        internal fun findPageSpec(rawName: String?): PageSpec? {
            val key = rawName?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
            return PAGE_SPECS.firstOrNull { spec ->
                spec.key == key ||
                    spec.aliases.any { it == key } ||
                    spec.activityClass.simpleName.equals(key, ignoreCase = true) ||
                    spec.activityClass.name.equals(key, ignoreCase = true)
            }
        }
    }

    /** 解析目标页面名或已注册 Activity 类名，构建对应 Intent。 */
    fun buildTargetIntent(
        targetName: String,
        params: JSONObject,
        extras: JSONObject?,
    ): Result<Triple<String, String, Intent>> {
        val spec = findPageSpec(targetName)
        if (spec != null) {
            val intent = buildKnownPageIntent(spec, params).getOrElse { return Result.failure(it) }
            applyGenericExtras(intent, extras)
            return Result.success(Triple(spec.key, spec.activityClass.name, intent))
        }
        val resolvedClassName =
            resolveRegisteredActivityClass(targetName)
                ?: return Result.failure(
                    IllegalArgumentException("未找到页面或已注册 Activity: $targetName（可调用 GET /api/debug/ui/pages 查看）"),
                )
        val intent = Intent().setClassName(context.packageName, resolvedClassName)
        applyGenericExtras(intent, extras)
        return Result.success(Triple(resolvedClassName.substringAfterLast('.'), resolvedClassName, intent))
    }

    // ── 预置页面 Intent 构造 ──

    private fun buildKnownPageIntent(spec: PageSpec, params: JSONObject): Result<Intent> =
        runCatching {
            when (spec.key) {
                "main" -> buildMainIntent(params)
                "notify-detail" -> buildNotifyDetailIntent(params)
                "clipboard-detail", "clipboard-preview" -> buildClipboardIntent(spec.activityClass, params)
                "tools" -> buildToolsIntent(params)
                "syncthing-web" -> {
                    val port = params.optInt("guiPort", 0)
                    if (port > 0) SyncthingWebGuiActivity.createIntent(context, port)
                    else Intent(context, SyncthingWebGuiActivity::class.java)
                }
                "all-components" -> buildAllComponentsIntent(params)
                "logs" -> buildLogsIntent(params)
                "m2m-runtime" -> buildM2mRuntimeIntent(params)
                "m2m-yaml" -> {
                    val name =
                        params.optNavString("candidateName")
                            ?: M2mManager.state.value.activeCandidateName
                            ?: M2mManager.state.value.candidates.firstOrNull()?.config?.name
                            ?: throw IllegalArgumentException("缺少 candidateName 且当前无可用候选配置")
                    M2mYamlViewerActivity.intent(context, name)
                }
                "m2m-candidate-settings" -> {
                    val name =
                        params.optNavString("candidateName")
                            ?: M2mManager.state.value.activeCandidateName
                            ?: M2mManager.state.value.candidates.firstOrNull()?.config?.name
                            ?: throw IllegalArgumentException("缺少 candidateName 且当前无可用候选配置")
                    M2mCandidateSettingsActivity.intent(context, name)
                }
                "m2m-app-select" -> {
                    val globalExclude = params.optBoolean("globalExclude", false)
                    val profile = params.optNavString("profileName")
                    when {
                        globalExclude -> M2mAppSelectActivity.globalExcludeIntent(context)
                        profile != null -> M2mAppSelectActivity.profileIntent(context, profile)
                        else -> M2mAppSelectActivity.globalExcludeIntent(context)
                    }
                }
                else -> Intent(context, spec.activityClass)
            }
        }

    private fun buildMainIntent(params: JSONObject): Intent {
        val intent = Intent(context, MainActivity::class.java)
        params.optNavString("tab")?.let { raw ->
            val tab = MainActivity.parseTab(raw)
                ?: throw IllegalArgumentException("不支持的 tab: $raw（可选: home/notify/clipboard/vpn）")
            intent.putExtra(MainActivity.EXTRA_INITIAL_TAB, tab.name)
        }
        val notifyId = params.optInt("notifyId", -1)
        if (notifyId != -1) {
            intent.putExtra("notify_id", notifyId)
            intent.putExtra("highlight", params.optBoolean("highlight", true))
        }
        params.optNavString("clipboardFilter")?.let { filter ->
            intent.putExtra(MainActivity.EXTRA_CLIPBOARD_FILTER, filter)
            if (!intent.hasExtra(MainActivity.EXTRA_INITIAL_TAB)) {
                intent.putExtra(MainActivity.EXTRA_INITIAL_TAB, "CLIPBOARD_HISTORY")
            }
        }
        if (params.has("clipboardQuery")) {
            intent.putExtra(MainActivity.EXTRA_CLIPBOARD_QUERY, params.optString("clipboardQuery", ""))
            if (!intent.hasExtra(MainActivity.EXTRA_INITIAL_TAB)) {
                intent.putExtra(MainActivity.EXTRA_INITIAL_TAB, "CLIPBOARD_HISTORY")
            }
        }
        return intent
    }

    private fun buildNotifyDetailIntent(params: JSONObject): Intent {
        val explicitId = params.optLong("recordId", -1L)
        val notifyId = params.optInt("notifyId", -1)
        val recordId =
            when {
                explicitId > 0L -> explicitId
                notifyId != -1 ->
                    notifyDb.queryByNotifyId(notifyId)?.id
                        ?: throw IllegalArgumentException("未找到 notifyId=$notifyId 对应的通知记录")
                else ->
                    notifyDb.query(limit = 1, includeRawData = false).firstOrNull()?.id
                        ?: throw IllegalArgumentException("通知历史为空，无法打开最新通知详情")
            }
        return Intent(context, NotifyDetailActivity::class.java).apply {
            putExtra(NotifyDetailActivity.EXTRA_RECORD_ID, recordId)
            if (params.has("monospace")) putExtra(NotifyDetailActivity.EXTRA_MONOSPACE, params.optBoolean("monospace"))
            if (params.has("expandMeta")) putExtra(NotifyDetailActivity.EXTRA_EXPAND_META, params.optBoolean("expandMeta"))
            if (params.has("expandRaw")) putExtra(NotifyDetailActivity.EXTRA_EXPAND_RAW, params.optBoolean("expandRaw"))
        }
    }

    private fun buildClipboardIntent(cls: Class<out Activity>, params: JSONObject): Intent {
        val explicitId = params.optLong("recordId", -1L)
        val contentType = params.optNavString("contentType")?.lowercase()
        val pinnedOnly = params.optBoolean("pinned", false)
        val recordId =
            when {
                explicitId > 0L -> explicitId
                cls == ClipboardPreviewActivity::class.java -> {
                    val candidates =
                        clipboardDb.query(
                            contentType = contentType,
                            pinnedOnly = pinnedOnly,
                            limit = 200,
                            previewOnly = true,
                        )
                    candidates.firstOrNull { ClipboardPreviewActivity.hasPreview(it.contentType) }?.id
                        ?: throw IllegalArgumentException(
                            "剪贴板历史中暂无可预览的 ${contentType ?: "HTML/Markdown/JSON/YAML"} 记录",
                        )
                }
                else ->
                    clipboardDb
                        .query(contentType = contentType, pinnedOnly = pinnedOnly, limit = 1, previewOnly = true)
                        .firstOrNull()
                        ?.id
                        ?: throw IllegalArgumentException("未找到符合条件的剪贴板记录")
            }
        return Intent(context, cls).apply {
            putExtra("record_id", recordId)
            if (cls == ClipboardDetailActivity::class.java) {
                if (params.has("monospace")) putExtra(ClipboardDetailActivity.EXTRA_MONOSPACE, params.optBoolean("monospace"))
                if (params.has("formatted")) putExtra(ClipboardDetailActivity.EXTRA_FORMATTED, params.optBoolean("formatted"))
                if (params.has("expandMeta")) putExtra(ClipboardDetailActivity.EXTRA_EXPAND_META, params.optBoolean("expandMeta"))
            }
        }
    }

    private fun buildToolsIntent(params: JSONObject): Intent {
        val route = params.optNavString("route")?.uppercase()
        if (route != null && route !in TOOL_ROUTES) {
            throw IllegalArgumentException("不支持的工具路由: $route（可选: ${TOOL_ROUTES.joinToString("/")}）")
        }
        return Intent(context, ToolsActivity::class.java).apply {
            // 无 route 时显式传 ROUTE_HUB，确保已在子工具页时通过 onNewIntent 复位回工具箱首页
            putExtra(ToolsActivity.EXTRA_INITIAL_ROUTE, route ?: ToolsActivity.ROUTE_HUB)
            params.optNavString("tab")?.let { putExtra(ToolsActivity.EXTRA_SYNCTHING_TAB, it) }
        }
    }

    private fun buildAllComponentsIntent(params: JSONObject): Intent {
        val category =
            params.optNavString("category")?.let { raw ->
                ComponentCategory.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                    ?: throw IllegalArgumentException("不支持的 category: $raw")
            }
        val health =
            params.optNavString("health")?.let { raw ->
                ComponentHealthFilter.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                    ?: throw IllegalArgumentException("不支持的 health: $raw")
            }
        return AllComponentsActivity.intent(context, category, health)
    }

    private fun buildLogsIntent(params: JSONObject): Intent {
        val sourceRaw = params.optNavString("source")
        val source =
            if (sourceRaw == null) UnifiedLogSource.SYSTEM
            else UnifiedLogSource.entries.firstOrNull { it.name.equals(sourceRaw, ignoreCase = true) }
                ?: throw IllegalArgumentException("不支持的日志源: $sourceRaw（可选: ${UnifiedLogSource.entries.joinToString("/") { it.name }}）")
        return UnifiedLogActivity.intent(
            context = context,
            source = source,
            onlyDns = params.optBoolean("onlyDns", false),
            udp2rawName = params.optNavString("udp2rawName"),
        )
    }

    private fun buildM2mRuntimeIntent(params: JSONObject): Intent {
        val tabRaw = params.optNavString("tab")
        if (tabRaw != null && M2mRuntimeDetailActivity.parseTabIndex(tabRaw) == null) {
            throw IllegalArgumentException("不支持的 m2m-runtime tab: $tabRaw（可选: proxies/providers/connections/dns/0..3）")
        }
        return Intent(context, M2mRuntimeDetailActivity::class.java).apply {
            if (tabRaw != null) putExtra(M2mRuntimeDetailActivity.EXTRA_INITIAL_TAB, tabRaw)
        }
    }

    // ── 通用 Activity 兜底与 Extras 透传 ──

    private fun resolveRegisteredActivityClass(raw: String): String? {
        val trimmed = raw.trim()
        val pkg = context.packageName
        val pkgInfo =
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.packageManager.getPackageInfo(
                        pkg,
                        PackageManager.PackageInfoFlags.of(PackageManager.GET_ACTIVITIES.toLong()),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    context.packageManager.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES)
                }
            }.getOrNull() ?: return null
        val activities = pkgInfo.activities?.map { it.name }.orEmpty()
        val candidate = if (trimmed.startsWith(".")) "$pkg$trimmed" else trimmed
        return activities.firstOrNull {
            it == candidate || it.substringAfterLast('.').equals(trimmed, ignoreCase = true)
        }
    }

    private fun applyGenericExtras(intent: Intent, extras: JSONObject?) {
        if (extras == null) return
        val keys = extras.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            putTypedExtra(intent, k, extras.opt(k))
        }
    }

    internal fun putTypedExtra(intent: Intent, key: String, value: Any?) {
        when (value) {
            null, JSONObject.NULL -> Unit
            is Boolean -> intent.putExtra(key, value)
            is Int -> intent.putExtra(key, value)
            is Long -> intent.putExtra(key, value)
            is Double -> intent.putExtra(key, value)
            is String -> {
                when {
                    value.startsWith("long:") ->
                        value.removePrefix("long:").toLongOrNull()?.let { intent.putExtra(key, it) }
                            ?: intent.putExtra(key, value)
                    value.startsWith("int:") ->
                        value.removePrefix("int:").toIntOrNull()?.let { intent.putExtra(key, it) }
                            ?: intent.putExtra(key, value)
                    value.startsWith("bool:") ->
                        intent.putExtra(key, value.removePrefix("bool:").equals("true", ignoreCase = true))
                    value.startsWith("double:") ->
                        value.removePrefix("double:").toDoubleOrNull()?.let { intent.putExtra(key, it) }
                            ?: intent.putExtra(key, value)
                    value.startsWith("str:") -> intent.putExtra(key, value.removePrefix("str:"))
                    else -> intent.putExtra(key, value)
                }
            }
            else -> intent.putExtra(key, value.toString())
        }
    }
}

internal fun JSONObject.optNavString(key: String): String? {
    if (!has(key) || isNull(key)) return null
    return optString(key).trim().takeIf { it.isNotEmpty() }
}
