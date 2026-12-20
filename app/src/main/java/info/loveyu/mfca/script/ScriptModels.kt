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
