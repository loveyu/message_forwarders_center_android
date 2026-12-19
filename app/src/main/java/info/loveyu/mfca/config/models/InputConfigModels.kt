package info.loveyu.mfca.config.models

data class InputsConfig(
    val http: List<HttpInputConfig> = emptyList(),
    val link: List<LinkInputConfig> = emptyList(),
    val udp2raw: List<Udp2RawInputConfig> = emptyList(),
    val m2m: List<M2mInputConfig> = emptyList(),
    val notification: List<NotificationInputConfig> = emptyList(),
    val action: List<ActionInputConfig> = emptyList(),
    val system: List<SystemInputConfig> = emptyList(),
)

data class HttpInputConfig(
    val name: String,
    val dsn: String,
    val paths: List<String> = emptyList(),
    val linkId: String? = null,
    val whenCondition: String? = null,
    val deny: String? = null,
    val plugins: InputPluginConfig? = null,
)

data class HttpInputParsedConfig(
    val listen: String,
    val port: Int,
    val methods: List<String> = emptyList(),
    val basicAuth: BasicAuth? = null,
    val bearerAuth: BearerAuth? = null,
    val queryAuth: QueryAuth? = null,
    val cookieAuth: CookieAuth? = null,
    val allowIps: List<String> = emptyList(),
    val denyIps: List<String> = emptyList()
)

data class BasicAuth(
    val username: String,
    val password: String
)

data class BearerAuth(
    val token: String
)

data class QueryAuth(
    val key: String,
    val value: String
)

data class CookieAuth(
    val key: String,
    val value: String
)

data class LinkInputConfig(
    val name: String,
    val linkIds: List<String>,
    val role: LinkRole,
    val topic: String? = null,
    val topics: List<String>? = null,
    val excludeTopics: List<String>? = null,
    val qos: Int? = null,
    val replay: ReplayConfig? = null,
    val whenCondition: String? = null,
    val deny: String? = null,
    val plugins: InputPluginConfig? = null,
) {
    val linkId: String get() = linkIds.firstOrNull() ?: ""
}

enum class LinkRole {
    consumer, producer
}

data class M2mInputConfig(
    val name: String,
    val configUrl: String,
    val refreshIntervalMs: Long = 0L,
    val whenCondition: String? = null,
    val deny: String? = null,
    val enabled: Boolean = true,
    val priority: Int = 0,
    val insecure: Boolean = false,
    val appMatchProfile: String? = null,
    val accessControlMode: M2mAccessControlMode = M2mAccessControlMode.acceptAll,
    val packages: List<String> = emptyList(),
)

data class Udp2RawInputConfig(
    val name: String,
    val dsn: String? = null,
    val args: List<String> = emptyList(),
    val enabled: Boolean = true,
    val whenCondition: String? = null,
    val deny: String? = null,
)

enum class M2mAccessControlMode {
    acceptAll,
    include,
    exclude,
    proxyOnly,
}

data class ReplayConfig(
    val enabled: Boolean = false,
    val provider: ReplayProvider = ReplayProvider.gotifyApi,
    val messageIdPath: String = "id",
    val pageSize: Int = 50,
    val maxPages: Int = 20,
    val maxMessages: Int = 500,
    val persistState: Boolean = true,
    val baseUrl: String? = null,
    val token: String? = null,
    val applicationId: Int? = null
)

enum class ReplayProvider {
    gotifyApi
}

data class InputPluginConfig(
    val enabled: Boolean = true,
    val front: PluginModeConfig = PluginModeConfig(),
    val rear: PluginModeConfig = PluginModeConfig(),
)

data class PluginModeConfig(
    val mode: PluginMode = PluginMode.SERIAL,
    val slots: List<Int> = emptyList(),
)

enum class PluginMode {
    SERIAL,
    PARALLEL,
}

data class NotificationInputConfig(
    val name: String,
    val deviceName: String? = null,
    val extractIcon: Boolean = true,
    val iconCornerRadius: Int = 20,
    val historyLimit: Int = 500,
    val includeSelf: Boolean = false,
    val iconUpload: IconUploadConfig? = null,
    val ignoreFilter: List<NotificationIgnoreRule> = emptyList(),
    val dedupFilter: NotificationDedupConfig = NotificationDedupConfig(),
    val whenCondition: String? = null,
    val deny: String? = null,
    val plugins: InputPluginConfig? = null,
)

data class NotificationIgnoreRule(
    val appName: String,
    val regex: List<String> = emptyList(),
    val text: List<String> = emptyList(),
)

data class NotificationDedupConfig(
    val enabled: Boolean = false,
    val onlyApps: Boolean = false,
    val strategy: NotificationDedupStrategy = NotificationDedupStrategy.EXACT,
    val timeWindowSec: Int = 20,
    val apps: List<NotificationDedupAppRule> = emptyList(),
)

enum class NotificationDedupStrategy {
    EXACT,
    TITLE_ONLY,
    CONTENT_ONLY,
}

data class NotificationDedupAppRule(
    val packageName: String,
    val strategy: NotificationDedupStrategy? = null,
    val timeWindowSec: Int? = null,
)

data class IconUploadConfig(
    val enabled: Boolean = true,
    val baseUrl: String,
    val token: String = "",
    val tag: String = "phone-notify-icon",
    val checkEndpoint: String = "/tools/resource/check",
    val uploadEndpoint: String = "/tools/resource/upload-raw",
    val headerAuthToken: String = "x-auth-token",
    val source: String = "flowgate",
)

data class ActionInputConfig(
    val name: String,
    val deviceName: String? = null,
    val whenCondition: String? = null,
    val deny: String? = null,
    val plugins: InputPluginConfig? = null,
)

data class SystemInputConfig(
    val name: String,
    val deviceName: String? = null,
    val sms: SystemSmsConfig = SystemSmsConfig(),
    val call: SystemCallConfig = SystemCallConfig(),
    val network: SystemNetworkConfig = SystemNetworkConfig(),
    val wifiScan: SystemWifiScanConfig = SystemWifiScanConfig(),
    val cellTower: SystemCellTowerConfig = SystemCellTowerConfig(),
    val whenCondition: String? = null,
    val deny: String? = null,
    val plugins: InputPluginConfig? = null,
)

data class SystemSmsConfig(
    val received: Boolean = false,
    val sent: Boolean = false,
)

data class SystemCallConfig(
    val incoming: Boolean = false,
    val outgoing: Boolean = false,
)

data class SystemNetworkConfig(
    val wifi: Boolean = false,
    val bluetooth: Boolean = false,
)

data class SystemWifiScanConfig(
    val enabled: Boolean = false,
    val intervalMs: Long = 300_000L,
)

data class SystemCellTowerConfig(
    val enabled: Boolean = false,
    val minIntervalMs: Long = 15_000L,
    val minSignalDelta: Int = 5,
)
