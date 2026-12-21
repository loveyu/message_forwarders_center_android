package info.loveyu.mfca.ui.component

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.DataObject
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Http
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Route
import androidx.compose.material.icons.filled.VpnLock
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import info.loveyu.mfca.ui.theme.HttpInputChipBgDark
import info.loveyu.mfca.ui.theme.HttpInputChipBgLight
import info.loveyu.mfca.ui.theme.HttpInputChipBorderDark
import info.loveyu.mfca.ui.theme.HttpInputChipBorderLight
import info.loveyu.mfca.ui.theme.LinkChipBgDark
import info.loveyu.mfca.ui.theme.LinkChipBgLight
import info.loveyu.mfca.ui.theme.LinkChipBorderDark
import info.loveyu.mfca.ui.theme.LinkChipBorderLight
import info.loveyu.mfca.ui.theme.LinkInputChipBgDark
import info.loveyu.mfca.ui.theme.LinkInputChipBgLight
import info.loveyu.mfca.ui.theme.LinkInputChipBorderDark
import info.loveyu.mfca.ui.theme.LinkInputChipBorderLight
import info.loveyu.mfca.ui.theme.OutputChipBgDark
import info.loveyu.mfca.ui.theme.OutputChipBgLight
import info.loveyu.mfca.ui.theme.OutputChipBorderDark
import info.loveyu.mfca.ui.theme.OutputChipBorderLight
import info.loveyu.mfca.ui.theme.PluginChipBgDark
import info.loveyu.mfca.ui.theme.PluginChipBgLight
import info.loveyu.mfca.ui.theme.PluginChipBorderDark
import info.loveyu.mfca.ui.theme.PluginChipBorderLight
import info.loveyu.mfca.ui.theme.QueueChipBgDark
import info.loveyu.mfca.ui.theme.QueueChipBgLight
import info.loveyu.mfca.ui.theme.QueueChipBorderDark
import info.loveyu.mfca.ui.theme.QueueChipBorderLight
import info.loveyu.mfca.ui.theme.RuleChipBgDark
import info.loveyu.mfca.ui.theme.RuleChipBgLight
import info.loveyu.mfca.ui.theme.RuleChipBorderDark
import info.loveyu.mfca.ui.theme.RuleChipBorderLight
import info.loveyu.mfca.ui.theme.ScriptChipBgDark
import info.loveyu.mfca.ui.theme.ScriptChipBgLight
import info.loveyu.mfca.ui.theme.ScriptChipBorderDark
import info.loveyu.mfca.ui.theme.ScriptChipBorderLight
import info.loveyu.mfca.ui.theme.StatusDisabledDark
import info.loveyu.mfca.ui.theme.StatusDisabledLight
import info.loveyu.mfca.ui.theme.StatusErrorDark
import info.loveyu.mfca.ui.theme.StatusErrorLight
import info.loveyu.mfca.ui.theme.StatusRunningDark
import info.loveyu.mfca.ui.theme.StatusRunningLight
import info.loveyu.mfca.ui.theme.StatusWarningDark
import info.loveyu.mfca.ui.theme.StatusWarningLight
import info.loveyu.mfca.ui.theme.SystemInputChipBgDark
import info.loveyu.mfca.ui.theme.SystemInputChipBgLight
import info.loveyu.mfca.ui.theme.SystemInputChipBorderDark
import info.loveyu.mfca.ui.theme.SystemInputChipBorderLight
import info.loveyu.mfca.ui.theme.Udp2RawChipBgDark
import info.loveyu.mfca.ui.theme.Udp2RawChipBgLight
import info.loveyu.mfca.ui.theme.Udp2RawChipBorderDark
import info.loveyu.mfca.ui.theme.Udp2RawChipBorderLight

enum class ComponentType {
    LINK,
    HTTP_INPUT,
    LINK_INPUT,
    SYSTEM_INPUT,
    UDP2RAW,
    RULE,
    OUTPUT,
    QUEUE,
    PLUGIN,
    SCRIPT,
}

/** 面向首页总览与顶部快速筛选的逻辑大类分组。 */
enum class ComponentCategory(val label: String) {
    LINK("链接"),
    INPUT("输入"),
    RULE("规则"),
    OUTPUT("输出"),
    QUEUE("队列"),
    EXTENSION("扩展"),
}

/** 统一四态健康模型，避免“禁用 + 已停止”双标签语义混淆。 */
enum class ComponentHealth(val label: String, val sortOrder: Int) {
    ERROR("异常", 0),
    DEGRADED("未就绪", 1),
    RUNNING("运行中", 2),
    DISABLED("未启用", 3),
}

/** 全部组件页健康状态筛选器。 */
enum class ComponentHealthFilter(val label: String) {
    ALL("全部"),
    RUNNING("运行中"),
    PROBLEM("异常/未就绪"),
    DISABLED("未启用"),
}

data class UpstreamLinkStatus(
    val linkId: String,
    val isConnected: Boolean,
    val isNetworkEnabled: Boolean,
    val typeLabel: String,
)

data class ComponentStatus(
    val id: String,
    val name: String,
    val type: ComponentType,
    val isEnabled: Boolean,
    val isRunning: Boolean,
    val notEnabledReason: String? = null,
    val details: String = "",
    val error: String? = null,
    val copyableLinks: List<String> = emptyList(),
    val upstreamLinks: List<UpstreamLinkStatus> = emptyList(),
) {
    val key: String
        get() = "${type.name}:$id"

    val health: ComponentHealth
        get() =
            when {
                !error.isNullOrBlank() -> ComponentHealth.ERROR
                !isEnabled -> ComponentHealth.DISABLED
                isRunning -> ComponentHealth.RUNNING
                else -> ComponentHealth.DEGRADED
            }

    val category: ComponentCategory
        get() = getComponentCategory(type)

    val isLink: Boolean
        get() = type == ComponentType.LINK

    val isInput: Boolean
        get() =
            type == ComponentType.HTTP_INPUT ||
                type == ComponentType.LINK_INPUT ||
                type == ComponentType.SYSTEM_INPUT ||
                type == ComponentType.UDP2RAW
}

// ── 元数据与展示映射 ──

fun getComponentCategory(type: ComponentType): ComponentCategory =
    when (type) {
        ComponentType.LINK -> ComponentCategory.LINK
        ComponentType.HTTP_INPUT,
        ComponentType.LINK_INPUT,
        ComponentType.SYSTEM_INPUT,
        ComponentType.UDP2RAW -> ComponentCategory.INPUT
        ComponentType.RULE -> ComponentCategory.RULE
        ComponentType.OUTPUT -> ComponentCategory.OUTPUT
        ComponentType.QUEUE -> ComponentCategory.QUEUE
        ComponentType.PLUGIN,
        ComponentType.SCRIPT -> ComponentCategory.EXTENSION
    }

fun getComponentCategoryIcon(category: ComponentCategory): ImageVector =
    when (category) {
        ComponentCategory.LINK -> Icons.Default.Link
        ComponentCategory.INPUT -> Icons.Default.Inbox
        ComponentCategory.RULE -> Icons.Default.Route
        ComponentCategory.OUTPUT -> Icons.AutoMirrored.Filled.Send
        ComponentCategory.QUEUE -> Icons.Default.Dns
        ComponentCategory.EXTENSION -> Icons.Default.Extension
    }

fun getComponentTypeOrder(type: ComponentType): Int =
    when (type) {
        ComponentType.LINK -> 0
        ComponentType.HTTP_INPUT -> 1
        ComponentType.LINK_INPUT -> 2
        ComponentType.SYSTEM_INPUT -> 3
        ComponentType.UDP2RAW -> 4
        ComponentType.RULE -> 5
        ComponentType.OUTPUT -> 6
        ComponentType.QUEUE -> 7
        ComponentType.PLUGIN -> 8
        ComponentType.SCRIPT -> 9
    }

fun getComponentIcon(type: ComponentType): ImageVector =
    when (type) {
        ComponentType.LINK -> Icons.Default.Link
        ComponentType.HTTP_INPUT -> Icons.Default.Http
        ComponentType.LINK_INPUT -> Icons.Default.Inbox
        ComponentType.SYSTEM_INPUT -> Icons.Default.NotificationsActive
        ComponentType.UDP2RAW -> Icons.Default.VpnLock
        ComponentType.RULE -> Icons.Default.Route
        ComponentType.OUTPUT -> Icons.AutoMirrored.Filled.Send
        ComponentType.QUEUE -> Icons.Default.Dns
        ComponentType.PLUGIN -> Icons.Default.Extension
        ComponentType.SCRIPT -> Icons.Default.DataObject
    }

fun getComponentTypeName(type: ComponentType): String =
    when (type) {
        ComponentType.LINK -> "Link"
        ComponentType.HTTP_INPUT -> "HTTP Input"
        ComponentType.LINK_INPUT -> "Link Input"
        ComponentType.SYSTEM_INPUT -> "系统输入"
        ComponentType.UDP2RAW -> "UDP2RAW"
        ComponentType.RULE -> "Rule"
        ComponentType.OUTPUT -> "Output"
        ComponentType.QUEUE -> "Queue"
        ComponentType.PLUGIN -> "原生插件"
        ComponentType.SCRIPT -> "脚本规则"
    }

fun getComponentTypeAccentColor(type: ComponentType, isDark: Boolean): Color =
    when (type) {
        ComponentType.LINK -> if (isDark) LinkChipBorderDark else LinkChipBorderLight
        ComponentType.HTTP_INPUT -> if (isDark) HttpInputChipBorderDark else HttpInputChipBorderLight
        ComponentType.LINK_INPUT -> if (isDark) LinkInputChipBorderDark else LinkInputChipBorderLight
        ComponentType.SYSTEM_INPUT ->
            if (isDark) SystemInputChipBorderDark else SystemInputChipBorderLight
        ComponentType.UDP2RAW -> if (isDark) Udp2RawChipBorderDark else Udp2RawChipBorderLight
        ComponentType.RULE -> if (isDark) RuleChipBorderDark else RuleChipBorderLight
        ComponentType.OUTPUT -> if (isDark) OutputChipBorderDark else OutputChipBorderLight
        ComponentType.QUEUE -> if (isDark) QueueChipBorderDark else QueueChipBorderLight
        ComponentType.PLUGIN -> if (isDark) PluginChipBorderDark else PluginChipBorderLight
        ComponentType.SCRIPT -> if (isDark) ScriptChipBorderDark else ScriptChipBorderLight
    }

fun getComponentTypeContainerColor(type: ComponentType, isDark: Boolean): Color =
    when (type) {
        ComponentType.LINK -> if (isDark) LinkChipBgDark else LinkChipBgLight
        ComponentType.HTTP_INPUT -> if (isDark) HttpInputChipBgDark else HttpInputChipBgLight
        ComponentType.LINK_INPUT -> if (isDark) LinkInputChipBgDark else LinkInputChipBgLight
        ComponentType.SYSTEM_INPUT -> if (isDark) SystemInputChipBgDark else SystemInputChipBgLight
        ComponentType.UDP2RAW -> if (isDark) Udp2RawChipBgDark else Udp2RawChipBgLight
        ComponentType.RULE -> if (isDark) RuleChipBgDark else RuleChipBgLight
        ComponentType.OUTPUT -> if (isDark) OutputChipBgDark else OutputChipBgLight
        ComponentType.QUEUE -> if (isDark) QueueChipBgDark else QueueChipBgLight
        ComponentType.PLUGIN -> if (isDark) PluginChipBgDark else PluginChipBgLight
        ComponentType.SCRIPT -> if (isDark) ScriptChipBgDark else ScriptChipBgLight
    }

fun getComponentCategoryAccentColor(category: ComponentCategory, isDark: Boolean): Color =
    when (category) {
        ComponentCategory.LINK -> getComponentTypeAccentColor(ComponentType.LINK, isDark)
        ComponentCategory.INPUT -> getComponentTypeAccentColor(ComponentType.HTTP_INPUT, isDark)
        ComponentCategory.RULE -> getComponentTypeAccentColor(ComponentType.RULE, isDark)
        ComponentCategory.OUTPUT -> getComponentTypeAccentColor(ComponentType.OUTPUT, isDark)
        ComponentCategory.QUEUE -> getComponentTypeAccentColor(ComponentType.QUEUE, isDark)
        ComponentCategory.EXTENSION -> getComponentTypeAccentColor(ComponentType.PLUGIN, isDark)
    }

fun getHealthColor(health: ComponentHealth, isDark: Boolean): Color =
    when (health) {
        ComponentHealth.ERROR -> if (isDark) StatusErrorDark else StatusErrorLight
        ComponentHealth.DEGRADED -> if (isDark) StatusWarningDark else StatusWarningLight
        ComponentHealth.RUNNING -> if (isDark) StatusRunningDark else StatusRunningLight
        ComponentHealth.DISABLED -> if (isDark) StatusDisabledDark else StatusDisabledLight
    }
