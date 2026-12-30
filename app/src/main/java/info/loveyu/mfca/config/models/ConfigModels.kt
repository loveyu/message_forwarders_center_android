package info.loveyu.mfca.config.models

import java.util.concurrent.TimeUnit

data class QuickSettingsConfig(
    val sendClipboard: Boolean = true,
    val sendImage: Boolean = true,
    val status: Boolean = false,
    val inputMethodSwitcher: Boolean = false,
)

data class NetworkGroupConfig(
    val ssid: List<String> = emptyList(),
    val bssid: List<String> = emptyList(),
)

data class AppMatchProfileConfig(
    val mode: M2mAccessControlMode = M2mAccessControlMode.acceptAll,
    val packages: List<String> = emptyList(),
)

/** 按网络条件生效的 m2m 域名固定 IP（hosts）与上游 DNS（nameserverPolicy）规则；m2m 未启用或未使用时自动忽略。 */
data class M2mDnsRuleConfig(
    val name: String = "",
    val enabled: Boolean = true,
    val whenCondition: String? = null,
    val deny: String? = null,
    val direct: Boolean = false,
    val hosts: Map<String, List<String>> = emptyMap(),
    val nameserverPolicy: Map<String, List<String>> = emptyMap(),
)

data class ScriptItemConfig(
    val name: String,
    val enabled: Boolean = true,
    val events: List<String> = emptyList(),
    val ssids: List<String> = emptyList(),
    val wifiGroups: List<String> = emptyList(),
    val captivePortalOnly: Boolean = false,
    val timeout: Duration = Duration("10s"),
    val config: Map<String, Any?> = emptyMap(),
    val content: String = "",
    val contentUrl: String = "",
    val contentHeaders: Map<String, String> = emptyMap(),
    val insecure: Boolean = false,
)

data class AppConfig(
    val version: String = "",
    val networkGroups: Map<String, NetworkGroupConfig> = emptyMap(),
    val appMatchProfiles: Map<String, AppMatchProfileConfig> = emptyMap(),
    val m2mDns: List<M2mDnsRuleConfig> = emptyList(),
    val plugin: PluginConfig = PluginConfig(),
    val scheduler: SchedulerConfig = SchedulerConfig(),
    val geo: GeoConfig = GeoConfig(),
    val links: List<LinkConfig> = emptyList(),
    val inputs: InputsConfig = InputsConfig(),
    val queues: QueuesConfig = QueuesConfig(),
    val outputs: OutputsConfig = OutputsConfig(),
    val calls: List<CallConfig> = emptyList(),
    val rules: List<RuleConfig> = emptyList(),
    val deadLetter: DeadLetterConfig = DeadLetterConfig(),
    val quickSettings: QuickSettingsConfig = QuickSettingsConfig(),
    val scripts: List<ScriptItemConfig> = emptyList(),
    val syncthing: SyncthingConfig = SyncthingConfig(),
)

data class SyncthingConfig(
    val enabled: Boolean = false,
    val guiPort: Int = 18384,
    val whenCondition: String? = null,
    val denyCondition: String? = null,
    val localDiscovery: Boolean = true,
    val proxy: String = "",
    val env: Map<String, String> = emptyMap(),
)

data class PluginConfig(
    val udp2rawCore: String = "",
    val m2mCore: String = "",
    val cliCore: String = "",
    val syncthingCore: String = "",
    val downloadProxy: String = "",
    val input: List<PluginSlotConfig> = emptyList(),
    val output: List<PluginSlotConfig> = emptyList(),
)

data class PluginSlotConfig(
    val slot: Int,
    val url: String,
    val configUrl: String = "",
    val configHeaders: Map<String, String> = emptyMap(),
)

data class GeoConfig(
    val geoip: String = "",
    val geosite: String = "",
    val country: String = "",
    val asn: String = "",
)

data class SchedulerConfig(
    val tickInterval: Duration = Duration("40s"),
    val chargingTickInterval: Duration? = null,
    val wakeLockTimeout: Duration = Duration("1h"),
    val wifiLockTimeout: Duration = Duration("1h")
) {
    val effectiveTickInterval: Duration
        get() = if (tickInterval.millis >= 20_000) tickInterval else Duration("20s")

    val effectiveChargingTickInterval: Duration
        get() {
            val interval = chargingTickInterval ?: tickInterval
            return if (interval.millis >= 20_000) interval else Duration("20s")
        }
}

data class DeadLetterConfig(
    val enabled: Boolean = false,
    val maxRetry: Int = 10,
    val pipeline: List<PipelineStep> = emptyList()
)

data class Duration(
    val value: String
) {
    val millis: Long
        get() = parseDuration(value)

    val timeUnit: TimeUnit
        get() = when {
            value.endsWith("ms") -> TimeUnit.MILLISECONDS
            value.endsWith("s") -> TimeUnit.SECONDS
            value.endsWith("m") -> TimeUnit.MINUTES
            value.endsWith("h") -> TimeUnit.HOURS
            value.endsWith("d") -> TimeUnit.DAYS
            else -> TimeUnit.SECONDS
        }

    private fun parseDuration(d: String): Long {
        val trimmed = d.trim()
        if (trimmed.isEmpty()) return 0L
        if (trimmed == "0") return 0L
        return try {
            val isMillis = trimmed.endsWith("ms")
            val lastChar = trimmed.last()
            val hasUnit = isMillis || lastChar in charArrayOf('s', 'm', 'h', 'd')
            val numStr =
                when {
                    isMillis -> trimmed.dropLast(2)
                    hasUnit -> trimmed.dropLast(1)
                    else -> trimmed
                }
            val num = numStr.toDoubleOrNull()?.coerceAtLeast(0.0) ?: return 0L
            val unit =
                when {
                    isMillis -> "ms"
                    hasUnit -> lastChar.toString()
                    else -> "s"
                }
            when (unit) {
                "ms" -> num.toLong()
                "s" -> (num * 1_000).toLong()
                "m" -> (num * 60_000).toLong()
                "h" -> (num * 3_600_000).toLong()
                "d" -> (num * 86_400_000).toLong()
                else -> (num * 1_000).toLong()
            }
        } catch (_: Exception) {
            5000L
        }
    }
}
