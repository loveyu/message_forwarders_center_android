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
    val ssid: String? = null,
    val captivePortalOnly: Boolean = false,
)

/**
 * 合并后的有效脚本视图（兼容主 YAML 配置托管与本地调试覆盖）。
 */
internal data class EffectiveScript(
    val name: String,
    /** "config"（仅主配置）、"local"（仅本地文件）或 "override"（本地覆盖主配置） */
    val source: String,
    val enabled: Boolean,
    val events: List<String>,
    val ssid: String?,
    val captivePortalOnly: Boolean,
    val timeoutMs: Long,
    val configJson: String?,
    val content: String,
)
