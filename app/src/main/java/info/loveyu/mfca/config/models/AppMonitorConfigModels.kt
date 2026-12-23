package info.loveyu.mfca.config.models

import info.loveyu.mfca.tools.AppCheckTarget

/** 后台程序运行状态监控输入源配置（`inputs.appMonitor`）。 */
data class AppMonitorInputConfig(
    val name: String,
    val deviceName: String? = null,
    val enabled: Boolean = true,
    val checkIntervalMs: Long = DEFAULT_CHECK_INTERVAL_MS,
    val targets: List<AppMonitorTargetConfig> = emptyList(),
    val whenCondition: String? = null,
    val deny: String? = null,
    val plugins: InputPluginConfig? = null,
) {
    companion object {
        const val MIN_CHECK_INTERVAL_MS = 10_000L
        const val DEFAULT_CHECK_INTERVAL_MS = 300_000L
    }
}

/** 单个受监控程序目标配置。 */
data class AppMonitorTargetConfig(
    val id: String,
    val name: String,
    val packageName: String = "",
    val enabled: Boolean = true,
    val checkIntervalMs: Long? = null,
    val checkNotification: Boolean = true,
    val filePathTemplate: String = "",
    val maxFileAgeSeconds: Long = 0L,
    val tcpHost: String = "",
    val tcpPort: Int = 0,
    val emitEvent: AppMonitorEmitEvent = AppMonitorEmitEvent.ON_CHANGE,
    val failureThreshold: Int = 1,
    val notifyOnError: Boolean = true,
    val popup: AppMonitorPopupConfig? = null,
) {
    /** 解析该目标实际生效的巡检周期（受最小值保护）。 */
    fun effectiveCheckIntervalMs(defaultIntervalMs: Long): Long =
        (checkIntervalMs ?: defaultIntervalMs).coerceAtLeast(AppMonitorInputConfig.MIN_CHECK_INTERVAL_MS)

    /** 转换为通用探针使用的 [AppCheckTarget]。 */
    internal fun toAppCheckTarget(): AppCheckTarget =
        AppCheckTarget(
            id = id,
            name = name,
            packageName = packageName,
            checkNotification = checkNotification,
            filePathTemplate = filePathTemplate,
            maxFileAgeSeconds = maxFileAgeSeconds,
            tcpHost = tcpHost,
            tcpPort = tcpPort,
            enabled = enabled,
        )
}

/** 监控事件推送到规则引擎的触发策略。 */
enum class AppMonitorEmitEvent {
    ON_CHANGE,
    ON_ERROR,
    ALWAYS,
    NEVER,
}

/** 弹窗触发模式。 */
enum class AppMonitorPopupMode {
    /** 仅异常时立即弹窗并按 repeatIntervalMs 复弹；恢复时可选弹一次。 */
    ON_ERROR,

    /** 按 repeatIntervalMs 定期弹窗：在线展示在线文案，异常展示警告文案（刚掉线立即弹）。 */
    PERIODIC,
}

/** 弹窗卡片自定义信息行配置。 */
data class AppMonitorPopupFieldConfig(
    val key: String,
    val value: String,
)

/** 后台弹窗规则与文案全量可配置项。 */
data class AppMonitorPopupConfig(
    val enabled: Boolean = true,
    val mode: AppMonitorPopupMode = AppMonitorPopupMode.ON_ERROR,
    val repeatIntervalMs: Long = DEFAULT_REPEAT_INTERVAL_MS,
    val notifyOnRecover: Boolean = false,
    val snoozeDurationMs: Long = DEFAULT_SNOOZE_DURATION_MS,
    val showOpenApp: Boolean = true,
    val showRecheck: Boolean = true,
    val showSnooze: Boolean = true,
    val openAppLabel: String = "打开应用",
    val recheckLabel: String = "立即重检",
    val snoozeLabel: String = "暂缓 {snoozeMinutes} 分钟",
    val dismissLabel: String = "知道了",
    val onlineTitle: String = "{name} 运行正常",
    val onlineMessage: String = "{name} 当前在线：{summary}",
    val warningTitle: String = "{name} 运行异常",
    val warningMessage: String = "检测到 {name} 异常：{summary}",
    val fields: List<AppMonitorPopupFieldConfig> = emptyList(),
) {
    companion object {
        const val MIN_REPEAT_INTERVAL_MS = 60_000L
        const val DEFAULT_REPEAT_INTERVAL_MS = 600_000L
        const val MIN_SNOOZE_DURATION_MS = 60_000L
        const val DEFAULT_SNOOZE_DURATION_MS = 1_800_000L
    }
}
