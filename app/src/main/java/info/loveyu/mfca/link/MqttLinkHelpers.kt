package info.loveyu.mfca.link

import android.os.Build
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.cert.X509Certificate

/**
 * 将 `mqtt://` / `mqtts://` DSN 协议头转换为 Paho 要求的 `tcp://` / `ssl://`。
 */
internal fun toPahoBrokerUri(rawBroker: String): String {
    return when {
        rawBroker.startsWith("mqtts://") -> rawBroker.replaceFirst("mqtts://", "ssl://")
        rawBroker.startsWith("mqtt://") -> rawBroker.replaceFirst("mqtt://", "tcp://")
        else -> rawBroker
    }
}

/**
 * 解析 Broker DSN，提取基础地址、查询参数与 userinfo 凭据。
 *
 * 示例：`mqtt://admin:123456@10.4.125.53:1883?connectTimeout=3`
 */
internal fun parseMqttBrokerUrl(broker: String): Pair<String, Map<String, String>> {
    val params = mutableMapOf<String, String>()

    val queryStart = broker.indexOf('?')
    val urlWithoutQuery = if (queryStart == -1) broker else broker.substring(0, queryStart)

    if (queryStart != -1) {
        val queryString = broker.substring(queryStart + 1)
        queryString.split('&').forEach { param ->
            val kv = param.split('=', limit = 2)
            if (kv.size == 2) {
                val key = URLDecoder.decode(kv[0], "UTF-8")
                val value = URLDecoder.decode(kv[1], "UTF-8")
                params[key] = value
            }
        }
    }

    val schemeEnd = urlWithoutQuery.indexOf("://")
    if (schemeEnd != -1) {
        val scheme = urlWithoutQuery.substring(0, schemeEnd + 3)
        val rest = urlWithoutQuery.substring(schemeEnd + 3)

        val atIndex = rest.lastIndexOf('@')
        if (atIndex != -1) {
            val userInfo = rest.substring(0, atIndex)
            val hostPort = rest.substring(atIndex + 1)

            val colonIndex = userInfo.indexOf(':')
            if (colonIndex != -1) {
                if (!params.containsKey("username")) {
                    params["username"] = URLDecoder.decode(userInfo.substring(0, colonIndex), "UTF-8")
                }
                if (!params.containsKey("password")) {
                    params["password"] = URLDecoder.decode(userInfo.substring(colonIndex + 1), "UTF-8")
                }
            }

            return Pair(scheme + hostPort, params)
        }
    }

    return Pair(urlWithoutQuery, params)
}

/** 从 MQTT DSN 与解析后的 IP 组装展示用连接信息。 */
internal fun buildMqttConnectionDetails(dsn: String?, resolvedIp: String?): Map<String, String> {
    val details = mutableMapOf<String, String>()
    val broker = dsn ?: return details
    details["protocol"] = if (broker.startsWith("mqtts://")) "MQTTS" else "MQTT"
    try {
        val (cleanBroker, _) = parseMqttBrokerUrl(broker)
        val uri = URI(toPahoBrokerUri(cleanBroker))
        uri.host?.let { h ->
            details["host"] = h
            if (uri.port != -1) details["port"] = uri.port.toString()
            resolvedIp?.let { if (it != h) details["resolved_ip"] = it }
        }
    } catch (_: Exception) {}
    return details
}

/** 将对端 X509 证书链转换为 [TlsConnectionInfo]。 */
internal fun buildMqttTlsInfo(peerCertificates: List<X509Certificate>?): TlsConnectionInfo? {
    val certs = peerCertificates ?: return null
    val certInfos =
        certs.map { cert ->
            CertInfo(
                subject = cert.subjectX500Principal.name,
                issuer = cert.issuerX500Principal.name,
                validFrom = cert.notBefore.toString(),
                validTo = cert.notAfter.toString(),
                serialNumber = cert.serialNumber.toString(16),
                fingerprintSha256 =
                    cert.encoded?.let {
                        val md = MessageDigest.getInstance("SHA-256")
                        md.digest(it).joinToString(":") { "%02x".format(it) }
                    },
            )
        }
    return TlsConnectionInfo(
        protocol = "TLS",
        peerCertificates = certInfos,
    )
}

/** 基于设备 Build 属性生成默认 MQTT ClientId。 */
internal fun buildMqttDeviceId(): String {
    return "mfca_${Build.BOARD}_${Build.BRAND}_${Build.DEVICE}_${Build.MODEL}_${Build.PRODUCT}"
        .hashCode()
        .toString(16)
}
