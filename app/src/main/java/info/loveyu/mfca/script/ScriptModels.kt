package info.loveyu.mfca.script

/**
 * 脚本执行结果。
 */
data class ScriptResult(
    val ok: Boolean,
    val output: String? = null,
    val logs: List<String> = emptyList(),
    val error: String? = null,
    val durationMs: Long = 0L,
)

/**
 * 单次脚本执行的上下文信息。
 */
data class ScriptExecutionContext(
    val scriptName: String,
    val eventJson: String? = null,
    val configJson: String? = null,
    val networkHandle: Long? = null,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
) {
    companion object {
        const val DEFAULT_TIMEOUT_MS = 10_000L
    }
}

/**
 * 独立脚本元信息与轻量触发规则。
 */
data class ScriptRule(
    val name: String,
    val enabled: Boolean = true,
    val events: List<String> = emptyList(),
    val ssids: List<String> = emptyList(),
    val wifiGroups: List<String> = emptyList(),
    val captivePortalOnly: Boolean = false,
    val timeoutMs: Long? = null,
)

/**
 * 合并后的脚本轻量元数据视图（列表展示与事件预过滤使用，不读取本地 `.js` 全文）。
 */
internal data class EffectiveScriptSummary(
    val name: String,
    /** "config"（仅主配置）、"local"（仅本地文件）或 "override"（本地覆盖主配置） */
    val source: String,
    val enabled: Boolean,
    val events: List<String>,
    val ssids: List<String>,
    val wifiGroups: List<String>,
    val captivePortalOnly: Boolean,
    val timeoutMs: Long,
    val hasConfig: Boolean,
    val sizeBytes: Long,
    val contentUrl: String? = null,
    val remoteCached: Boolean = false,
    val remoteUpdatedMs: Long = 0L,
    val remoteError: String? = null,
)

/**
 * 合并后的有效脚本完整视图（含源码与配置 JSON）。
 */
internal data class EffectiveScript(
    val name: String,
    /** "config"（仅主配置）、"local"（仅本地文件）或 "override"（本地覆盖主配置） */
    val source: String,
    val enabled: Boolean,
    val events: List<String>,
    val ssids: List<String>,
    val wifiGroups: List<String>,
    val captivePortalOnly: Boolean,
    val timeoutMs: Long,
    val configJson: String?,
    val content: String,
    val contentUrl: String? = null,
    val remoteCached: Boolean = false,
    val remoteUpdatedMs: Long = 0L,
    val remoteError: String? = null,
)

/**
 * 单条远端脚本拉取刷新结果。
 */
internal data class ScriptRemoteRefreshResult(
    val name: String,
    val success: Boolean,
    val sizeBytes: Long = 0L,
    val updatedMs: Long = 0L,
    val error: String? = null,
)
