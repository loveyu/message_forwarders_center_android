package info.loveyu.mfca.m2m.config

import android.content.Context
import info.loveyu.mfca.m2m.core.M2mDnsResolver
import info.loveyu.mfca.m2m.models.M2mEffectiveDnsConfig
import info.loveyu.mfca.m2m.models.M2mLogLevel
import info.loveyu.mfca.m2m.models.M2mRuleMode
import info.loveyu.mfca.m2m.service.MfcaM2mService
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.SensitiveRedactor
import org.snakeyaml.engine.v2.api.Dump
import org.snakeyaml.engine.v2.api.DumpSettings
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import java.io.File

object M2mProfileManager {
    private val loadSettings = LoadSettings.builder().build()
    private val dumpSettings = DumpSettings.builder().build()

    /** 返回指定候选生成的运行时 `.runtime.yaml` 文件（不存在时返回 null）。 */
    fun getRuntimeProfileFile(context: Context, candidateName: String): File? {
        val safeName = SensitiveRedactor.sanitizeSafeFileName(candidateName)
        val file = File(File(context.filesDir, "vpn/profiles"), "$safeName.runtime.yaml")
        return file.takeIf { it.exists() && it.isFile }
    }

    fun buildRuntimeProfile(
        context: Context,
        candidateName: String,
        sourceContent: String,
        localProxyPort: Int,
        apiPort: Int,
        apiSecret: String,
        ruleMode: M2mRuleMode? = null,
        logLevel: M2mLogLevel? = null,
        externalProxyPorts: List<Int> = emptyList(),
        dnsListenPort: Int = MfcaM2mService.M2M_DNS_PORT,
        effectiveDns: M2mEffectiveDnsConfig = M2mEffectiveDnsConfig.EMPTY,
    ): Result<File> {
        return runCatching {
            val targetDir = File(context.filesDir, "vpn/profiles")
            val safeName = SensitiveRedactor.sanitizeSafeFileName(candidateName)
            val targetFile = File(targetDir, "$safeName.runtime.yaml")
            targetDir.mkdirs()
            val content =
                buildRuntimeProfileContent(
                    sourceContent,
                    localProxyPort,
                    apiPort,
                    apiSecret,
                    ruleMode,
                    logLevel,
                    externalProxyPorts,
                    dnsListenPort,
                    effectiveDns,
                )
            val tmpFile = File(targetDir, ".$safeName.runtime.${System.nanoTime()}.tmp")
            try {
                tmpFile.writeText(content)
                if (!tmpFile.renameTo(targetFile)) {
                    tmpFile.copyTo(targetFile, overwrite = true)
                    tmpFile.delete()
                }
            } catch (e: Exception) {
                runCatching { tmpFile.delete() }
                throw e
            }
            LogManager.logDebug("VPN", "Runtime profile written to ${targetFile.absolutePath} (${content.length} chars)")
            targetFile
        }
    }

    internal fun buildRuntimeProfileContent(
        source: String,
        localProxyPort: Int,
        apiPort: Int,
        apiSecret: String,
        ruleMode: M2mRuleMode? = null,
        logLevel: M2mLogLevel? = null,
        externalProxyPorts: List<Int> = emptyList(),
        dnsListenPort: Int = MfcaM2mService.M2M_DNS_PORT,
        effectiveDns: M2mEffectiveDnsConfig = M2mEffectiveDnsConfig.EMPTY,
    ): String {
        val root =
            Load(loadSettings).loadFromString(source) as? Map<*, *>
                ?: throw IllegalStateException("m2m profile must be a YAML mapping")
        val normalized = LinkedHashMap<String, Any?>()
        root.forEach { (key, value) ->
            if (key != null) {
                normalized[key.toString()] = normalizeYamlValue(value)
            }
        }

        if (localProxyPort > 0) {
            normalized["mixed-port"] = localProxyPort
        } else {
            normalized.remove("mixed-port")
        }
        normalized["allow-lan"] = false
        normalized["bind-address"] = "127.0.0.1"
        // External controller: localhost-only with auto-detected port
        normalized["external-controller"] = "127.0.0.1:$apiPort"
        normalized.remove("external-ui")
        // 强制覆盖本机控制器 secret，确保与 PreparedM2mArtifacts.apiSecret 始终一致（避免源配置自带 secret 导致控制 API 401）
        normalized["secret"] = apiSecret
        // mixed-port / listeners handles both HTTP and SOCKS5, making these redundant
        normalized.remove("port")
        normalized.remove("socks-port")
        normalized.remove("redir-port")
        normalized.remove("tproxy-port")
        val extraPorts = externalProxyPorts.filter { it in 1024..65535 && it != localProxyPort }.distinct()
        if (normalized.containsKey("listeners") || extraPorts.isNotEmpty()) {
            val preservedListeners =
                (normalized["listeners"] as? List<*>)
                    ?.mapNotNull { item ->
                        val map = item as? Map<*, *> ?: return@mapNotNull null
                        val name = map["name"]?.toString().orEmpty()
                        if (name.startsWith("fg-proxy-")) null else map
                    }
                    ?.toMutableList()
                    ?: mutableListOf()
            extraPorts.forEach { port ->
                preservedListeners.add(
                    linkedMapOf(
                        "name" to "fg-proxy-$port",
                        "type" to "mixed",
                        "listen" to "127.0.0.1",
                        "port" to port,
                    ),
                )
            }
            if (preservedListeners.isEmpty()) {
                normalized.remove("listeners")
            } else {
                normalized["listeners"] = preservedListeners
            }
        }
        if (ruleMode != null) normalized["mode"] = ruleMode.name
        if (logLevel != null) normalized["log-level"] = logLevel.name
        val tun =
            (normalized["tun"] as? Map<*, *>)?.let { existing ->
                LinkedHashMap<String, Any?>().apply {
                    existing.forEach { (key, value) ->
                        if (key != null) {
                            put(key.toString(), normalizeYamlValue(value))
                        }
                    }
                }
            } ?: LinkedHashMap()
        tun["enable"] = false
        normalized["tun"] = tun

        val dns =
            (normalized["dns"] as? Map<*, *>)?.let { existing ->
                LinkedHashMap<String, Any?>().apply {
                    existing.forEach { (key, value) ->
                        if (key != null) {
                            put(key.toString(), normalizeYamlValue(value))
                        }
                    }
                }
            } ?: linkedMapOf<String, Any?>()
        dns["enable"] = true
        dns["listen"] = "127.0.0.1:$dnsListenPort"
        dns["enhanced-mode"] = "fake-ip"
        if (!dns.containsKey("fake-ip-range")) {
            dns["fake-ip-range"] = "28.0.0.1/8"
        }
        if (!dns.containsKey("fake-ip-filter")) {
            @Suppress("ktlint:standard:argument-list-wrapping")
            dns["fake-ip-filter"] = listOf(
                "*.lan", "*.local", "*.localhost",
                "*.mshome.net",
                "dns.msftncsi.com", "www.msftncsi.com", "www.msftconnecttest.com",
                "dl.google.com", "dl.l.google.com",
            )
        }
        if (!dns.containsKey("default-nameserver")) {
            dns["default-nameserver"] = listOf("223.5.5.5", "119.29.29.29")
        }
        if (!dns.containsKey("nameserver")) {
            dns["nameserver"] = listOf(
                "223.5.5.5", "119.29.29.29",
                "https://doh.pub/dns-query",
                "https://dns.alidns.com/dns-query",
            )
        }
        applyEffectiveDnsOverrides(normalized, dns, effectiveDns)
        normalized["dns"] = dns

        // Fallback: inject default relative paths if source config has no geoip/geosite
        if (!normalized.containsKey("geoip")) {
            normalized["geoip"] = listOf("./country.mmdb", "./geoip.dat")
        }
        if (!normalized.containsKey("geosite")) {
            normalized["geosite"] = listOf("./geosite.dat")
        }

        return Dump(dumpSettings).dumpToString(normalized)
    }

    private fun applyEffectiveDnsOverrides(
        normalized: LinkedHashMap<String, Any?>,
        dns: LinkedHashMap<String, Any?>,
        effectiveDns: M2mEffectiveDnsConfig,
    ) {
        if (effectiveDns.isEmpty) return

        if (effectiveDns.hosts.isNotEmpty()) {
            val overrideHostKeys = effectiveDns.hosts.keys.map(M2mDnsResolver::normalizeHostKey).toSet()
            val mergedHosts = LinkedHashMap<String, Any?>()
            copyYamlMap(normalized["hosts"]).forEach { (k, v) ->
                if (M2mDnsResolver.normalizeHostKey(k) !in overrideHostKeys) {
                    mergedHosts[k] = v
                }
            }
            effectiveDns.hosts.forEach { (domain, values) ->
                if (values.isNotEmpty()) {
                    mergedHosts[domain] = if (values.size == 1) values.first() else values
                }
            }
            normalized["hosts"] = mergedHosts
            // 显式开启 use-hosts，避免源配置显式设置 use-hosts: false 导致注入的 hosts 静默不生效
            dns["use-hosts"] = true
        }

        if (effectiveDns.nameserverPolicy.isNotEmpty()) {
            // mihomo 按声明顺序匹配 nameserver-policy，须将 FlowGate 规则前置于源订阅之前并去重大小写变体
            val overridePolicyKeys = effectiveDns.nameserverPolicy.keys.map(M2mDnsResolver::normalizePolicyKey).toSet()
            val mergedPolicy = LinkedHashMap<String, Any?>()
            effectiveDns.nameserverPolicy.forEach { (pattern, values) ->
                if (values.isNotEmpty()) {
                    mergedPolicy[pattern] = if (values.size == 1) values.first() else values
                }
            }
            copyYamlMap(dns["nameserver-policy"]).forEach { (k, v) ->
                if (M2mDnsResolver.normalizePolicyKey(k) !in overridePolicyKeys) {
                    mergedPolicy[k] = v
                }
            }
            dns["nameserver-policy"] = mergedPolicy
            // 避免源订阅配置 direct-nameserver 后，直连流量绕过 nameserver-policy
            dns["direct-nameserver-follow-policy"] = true
        }

        if (effectiveDns.directRules.isNotEmpty()) {
            val directSetLower = effectiveDns.directRules.map { it.lowercase() }.toSet()
            val existingRules =
                (normalized["rules"] as? List<*>)
                    ?.filterNot { it is String && it.trim().lowercase() in directSetLower }
                    .orEmpty()
            normalized["rules"] = effectiveDns.directRules + existingRules
        }
    }

    private fun copyYamlMap(raw: Any?): LinkedHashMap<String, Any?> {
        val result = LinkedHashMap<String, Any?>()
        (raw as? Map<*, *>)?.forEach { (key, value) ->
            if (key != null) {
                result[key.toString()] = normalizeYamlValue(value)
            }
        }
        return result
    }

    private fun normalizeYamlValue(value: Any?): Any? {
        return when (value) {
            is Map<*, *> ->
                LinkedHashMap<String, Any?>().apply {
                    value.forEach { (key, nestedValue) ->
                        if (key != null) {
                            put(key.toString(), normalizeYamlValue(nestedValue))
                        }
                    }
                }
            is List<*> -> value.map { normalizeYamlValue(it) }
            else -> value
        }
    }
}

