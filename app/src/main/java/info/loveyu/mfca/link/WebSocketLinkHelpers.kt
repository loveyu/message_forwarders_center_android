package info.loveyu.mfca.link

import android.content.Context
import info.loveyu.mfca.config.models.LinkConfig
import info.loveyu.mfca.util.CertResolver
import info.loveyu.mfca.util.LogManager
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import okhttp3.Handshake
import okhttp3.OkHttpClient

/** 解析 WebSocket URL 查询参数。 */
internal fun parseWebSocketUrlParams(url: String): Pair<String, Map<String, String>> {
    val params = mutableMapOf<String, String>()
    val queryStart = url.indexOf('?')
    if (queryStart == -1) {
        return Pair(url, params)
    }
    val queryString = url.substring(queryStart + 1)
    val cleanUrl = url.substring(0, queryStart)
    queryString.split('&').forEach { param ->
        val kv = param.split('=', limit = 2)
        if (kv.size == 2) {
            val key = URLDecoder.decode(kv[0].replace("+", "%2B"), "UTF-8")
            val value = URLDecoder.decode(kv[1].replace("+", "%2B"), "UTF-8")
            params[key] = value
        }
    }
    return Pair(cleanUrl, params)
}

/** 从共享 OkHttpClient 派生 WebSocket 专用客户端（含自定义超时、心跳与 TLS 配置）。 */
internal fun buildWebSocketOkHttpClient(
    id: String,
    sharedClient: OkHttpClient,
    config: LinkConfig,
    params: Map<String, String>,
    context: Context?,
    onPeerCertificates: (List<X509Certificate>) -> Unit,
): OkHttpClient {
    val readTimeout = (params["readTimeout"]?.toLongOrNull() ?: 30L).coerceAtLeast(0L)
    val writeTimeout = (params["writeTimeout"]?.toLongOrNull() ?: 30L).coerceAtLeast(0L)
    val pingInterval = (params["pingInterval"]?.toLongOrNull() ?: 30L).coerceAtLeast(0L)

    val isWss = config.dsn?.startsWith("wss://") == true
    if (isWss || config.tls != null) {
        if (context != null) {
            val isInsecure = params["insecure"]?.toBoolean() ?: (config.tls?.insecure ?: false)
            val sslConfig = CertResolver.createSslConfig(config.tls, context, "WS", isInsecure, onPeerCertificates)
            if (sslConfig != null) {
                return sharedClient
                    .newBuilder()
                    .readTimeout(readTimeout, TimeUnit.SECONDS)
                    .writeTimeout(writeTimeout, TimeUnit.SECONDS)
                    .pingInterval(pingInterval, TimeUnit.SECONDS)
                    .sslSocketFactory(sslConfig.socketFactory, sslConfig.trustManager)
                    .apply {
                        if (isInsecure) {
                            hostnameVerifier { _, _ -> true }
                        }
                    }
                    .build()
            }
        } else {
            LogManager.logWarn("WS", "No context available for TLS configuration for $id, using system defaults")
        }
    }

    return sharedClient
        .newBuilder()
        .readTimeout(readTimeout, TimeUnit.SECONDS)
        .writeTimeout(writeTimeout, TimeUnit.SECONDS)
        .pingInterval(pingInterval, TimeUnit.SECONDS)
        .build()
}

internal fun buildWebSocketConnectionDetails(
    dsn: String?,
    cachedIp: String?,
    onIpResolved: (String) -> Unit,
): Map<String, String> {
    val details = mutableMapOf<String, String>()
    val urlStr = dsn ?: return details
    details["protocol"] = if (urlStr.startsWith("wss://")) "WSS" else "WS"
    try {
        val uri = URI(urlStr)
        uri.host?.let { h ->
            details["host"] = h
            if (uri.port != -1) details["port"] = uri.port.toString()
            val ip =
                cachedIp
                    ?: try {
                        InetAddress.getByName(h).hostAddress?.also(onIpResolved)
                    } catch (_: Exception) {
                        null
                    }
            if (ip != null && ip != h) details["resolved_ip"] = ip
        }
    } catch (_: Exception) {
    }
    return details
}

internal fun buildWebSocketTlsInfo(
    peerCertificates: List<X509Certificate>?,
    lastHandshake: Handshake?,
): TlsConnectionInfo? {
    if (!peerCertificates.isNullOrEmpty()) {
        return TlsConnectionInfo(
            protocol = "TLS",
            peerCertificates = peerCertificates.map(::toWsCertInfo),
        )
    }
    val handshake = lastHandshake ?: return null
    val peerCerts = handshake.peerCertificates.filterIsInstance<X509Certificate>().map(::toWsCertInfo)
    return TlsConnectionInfo(
        protocol = handshake.tlsVersion?.javaName,
        cipherSuite = handshake.cipherSuite?.javaName,
        peerCertificates = peerCerts,
    )
}

private fun toWsCertInfo(cert: X509Certificate): CertInfo =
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
