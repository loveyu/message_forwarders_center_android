package info.loveyu.mfca.util

import android.content.Context
import info.loveyu.mfca.config.models.TlsConfig
import info.loveyu.mfca.util.http.HttpDownloader
import java.io.File
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * TLS 证书解析器
 *
 * 支持协议:
 * - file:///path/to/cert.pem     - 文件系统绝对路径
 * - sdcard://path/to/cert.pem    - 外部存储卡路径
 * - data://path/to/cert.pem      - 应用私有数据目录
 * - https://example.com/cert.pem - 网络下载（缓存到应用内部私有目录 `filesDir/certs`）
 * - http://example.com/cert.pem  - 网络下载（仅允许公开证书，禁止下载私钥）
 *
 * 网络证书下载后存储在应用内部私有目录，以 hash 值命名，仅下载一次
 */
object CertResolver {

    private const val TAG = "CERT"
    private const val CERT_DIR = "certs"
    private const val MAX_CERT_BYTES = 2L * 1024L * 1024L // 2MB
    private val downloadedCerts = ConcurrentHashMap<String, String>() // url -> localPath
    private val downloadLocks = Array(16) { ReentrantLock() }

    private fun lockFor(key: String): ReentrantLock =
        downloadLocks[(key.hashCode() and Int.MAX_VALUE) % downloadLocks.size]

    /**
     * 解析证书路径
     * @param certPath 证书路径，支持 file://, sdcard://, data://, https://, http://
     * @param context Android Context
     * @param allowHttp 是否允许明文 http:// 下载（私钥场景为 false）
     * @return 本地文件路径
     */
    fun resolveCertPath(certPath: String?, context: Context, allowHttp: Boolean = true): String? {
        if (certPath == null) return null

        return when {
            certPath.startsWith("file://") -> {
                val file = StoragePathResolver.resolveFile(context, certPath)
                if (file.exists() && file.canRead()) file.absolutePath else null
            }
            certPath.startsWith("sdcard://") -> {
                val file = StoragePathResolver.resolveFile(context, certPath)
                if (file.exists() && file.canRead()) file.absolutePath else null
            }
            certPath.startsWith("data://") -> {
                val file = StoragePathResolver.resolveFile(context, certPath)
                if (file.exists() && file.canRead()) file.absolutePath else null
            }
            certPath.startsWith("cache://") -> {
                val file = StoragePathResolver.resolveFile(context, certPath)
                if (file.exists() && file.canRead()) file.absolutePath else null
            }
            certPath.startsWith("https://", ignoreCase = true) -> {
                downloadAndCacheCert(certPath, context)
            }
            certPath.startsWith("http://", ignoreCase = true) -> {
                if (!allowHttp) {
                    LogManager.logWarn(TAG, "安全限制：禁止通过明文 http:// 下载私钥，请使用 https:// 或本地路径")
                    return null
                }
                downloadAndCacheCert(certPath, context)
            }
            else -> {
                LogManager.logWarn(TAG, "不支持的证书路径协议: $certPath，需使用 file://, sdcard://, data://, cache:// 或 http(s)://")
                null
            }
        }
    }

    /**
     * 解析完整的 TLS 配置
     * @param tls TLS 配置
     * @param context Android Context
     * @return 解析后的本地路径 TLS 配置，如果证书无法解析则返回 null
     */
    fun resolveTlsConfig(tls: TlsConfig?, context: Context): TlsConfig? {
        if (tls == null) return null

        val resolvedCa = resolveCertPath(tls.ca, context, allowHttp = true)
        val resolvedCert = resolveCertPath(tls.cert, context, allowHttp = true)
        val resolvedKey = resolveCertPath(tls.key, context, allowHttp = false)

        if (resolvedCa == null && resolvedCert == null && resolvedKey == null) {
            return null
        }

        return TlsConfig(
            ca = resolvedCa,
            cert = resolvedCert,
            key = resolvedKey
        )
    }

    /**
     * 下载并缓存证书
     * 缓存路径: 应用外部扩展目录/certs/<hash>
     * 仅在 hash 不匹配时重新下载
     */
    private fun downloadAndCacheCert(url: String, context: Context): String? {
        // 检查内存缓存
        downloadedCerts[url]?.let { cachedPath ->
            val cachedFile = File(cachedPath)
            if (cachedFile.exists()) {
                LogManager.logDebug(TAG, "使用缓存证书: $cachedPath")
                return cachedPath
            }
        }

        // 创建证书目录
        val certDir = getCertDir(context)
        if (certDir == null) {
            LogManager.logError(TAG, "无法创建证书目录")
            return null
        }

        val lock = lockFor(url)
        lock.lock()
        return try {
            // 锁内双重检查
            val urlHash = hashString(url)
            val certFile = File(certDir, urlHash)

            if (certFile.exists() && certFile.length() > 0L) {
                LogManager.logDebug(TAG, "证书已存在（hash匹配）: ${certFile.absolutePath}")
                downloadedCerts[url] = certFile.absolutePath
                return certFile.absolutePath
            }

            // 下载证书（始终严格 TLS 校验，且限制最大体积）
            LogManager.logDebug(TAG, "开始下载证书: ${SensitiveRedactor.redactUrl(url)}")
            val certContent = HttpDownloader.downloadString(
                url,
                HttpDownloader.Config(
                    connectTimeoutMs = 15_000L,
                    readTimeoutMs = 15_000L,
                    writeTimeoutMs = 15_000L,
                    callTimeoutMs = 30_000L,
                    tag = TAG,
                    maxSizeBytes = MAX_CERT_BYTES,
                ),
            )

            // 临时文件原子写，避免并发读取半截证书
            val tmpFile = File(certDir, ".$urlHash.${System.nanoTime()}.tmp")
            try {
                tmpFile.writeBytes(certContent.toByteArray(Charsets.UTF_8))
                if (!tmpFile.renameTo(certFile)) {
                    tmpFile.copyTo(certFile, overwrite = true)
                    tmpFile.delete()
                }
            } catch (e: Exception) {
                runCatching { tmpFile.delete() }
                throw e
            }

            LogManager.logDebug(TAG, "证书下载完成: ${certFile.absolutePath}")
            downloadedCerts[url] = certFile.absolutePath
            certFile.absolutePath
        } catch (e: Exception) {
            LogManager.logError(TAG, "证书下载失败: ${e.message}")
            null
        } finally {
            lock.unlock()
        }
    }

    /**
     * 获取内部私有证书存储目录（`filesDir/certs`），避免私钥落入外部共享存储。
     */
    private fun getCertDir(context: Context): File? {
        val certDir = File(context.filesDir, CERT_DIR)
        if (!certDir.exists()) {
            certDir.mkdirs()
        }
        return if (certDir.exists()) certDir else null
    }

    /**
     * 计算字符串的 MD5 hash
     */
    private fun hashString(input: String): String {
        val md = MessageDigest.getInstance("MD5")
        val digest = md.digest(input.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    /**
     * 创建自定义 SSL 配置（含自定义 CA 证书）
     *
     * 当配置了自定义 CA 时，创建基于该 CA 的 SSLContext；
     * 未配置自定义 CA 时返回 null，表示应使用系统默认信任库。
     *
     * @param tls TLS 配置，可为 null
     * @param context Android Context
     * @param tag 日志标签
     * @param insecure 跳过证书校验（仅开发调试）
     * @param onPeerCerts 服务端证书链回调，用于 TLS 信息采集
     * @return SslResult 或 null（无自定义 CA 且非 insecure，使用系统默认）
     */
    fun createSslConfig(
        tls: TlsConfig?,
        context: Context,
        tag: String,
        insecure: Boolean = false,
        onPeerCerts: ((List<X509Certificate>) -> Unit)? = null
    ): SslResult? {
        try {
            // Insecure mode: trust all certificates (development only)
            if (insecure) {
                val permissiveTm = object : X509TrustManager {
                    override fun checkClientTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) {}
                    override fun checkServerTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) {
                        chain?.let { onPeerCerts?.invoke(it.toList()) }
                    }
                    override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
                }
                val sslContext = SSLContext.getInstance("TLSv1.2")
                sslContext.init(null, arrayOf(permissiveTm), null)
                LogManager.logWarn(tag, "TLS certificate verification DISABLED (insecure mode)")
                return SslResult(sslContext.socketFactory, permissiveTm as X509TrustManager)
            }

            val resolvedTls = resolveTlsConfig(tls, context)

            val certFactory = CertificateFactory.getInstance("X.509")
            val trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            val keyStore = KeyStore.getInstance(KeyStore.getDefaultType())
            keyStore.load(null, null)

            var caLoaded = false
            resolvedTls?.ca?.let { caPath ->
                val caFile = File(caPath)
                if (caFile.exists()) {
                    val caCerts = caFile.inputStream().use { certFactory.generateCertificates(it) }
                    var idx = 0
                    caCerts.forEach { cert ->
                        if (cert is X509Certificate) {
                            keyStore.setCertificateEntry("ca_$idx", cert)
                            idx++
                        }
                    }
                    if (idx > 0) {
                        caLoaded = true
                        LogManager.logDebug(tag, "Loaded $idx CA cert(s) from: $caPath")
                    }
                } else {
                    LogManager.logWarn(tag, "CA cert file not found: $caPath")
                }
            }

            // Load client certificate and key for mTLS
            var keyManagers: Array<KeyManager>? = null
            if (resolvedTls?.cert != null && resolvedTls.key != null) {
                try {
                    val certFile = File(resolvedTls.cert!!)
                    val keyFile = File(resolvedTls.key!!)
                    if (certFile.exists() && keyFile.exists()) {
                        val certChain =
                            certFile.inputStream().use { certFactory.generateCertificates(it) }
                                .filterIsInstance<X509Certificate>()
                                .toTypedArray()
                        val leafCert = certChain.firstOrNull()
                        if (leafCert == null) {
                            LogManager.logWarn(tag, "No X.509 certificate found in: ${resolvedTls.cert}")
                        } else {
                            val privateKey = loadPrivateKeyFromPem(keyFile.readText(), leafCert.publicKey.algorithm)
                            if (privateKey != null) {
                                val clientKeyStore = KeyStore.getInstance(KeyStore.getDefaultType())
                                clientKeyStore.load(null, null)
                                clientKeyStore.setKeyEntry("client", privateKey, charArrayOf(), certChain)
                                val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
                                kmf.init(clientKeyStore, charArrayOf())
                                keyManagers = kmf.keyManagers
                                LogManager.logDebug(tag, "Loaded client cert for mTLS from: ${resolvedTls.cert}")
                            } else {
                                LogManager.logWarn(tag, "Private key format not supported (requires PKCS#8 or PKCS#1 RSA PEM)")
                            }
                        }
                    } else {
                        if (!certFile.exists()) LogManager.logWarn(tag, "Client cert file not found: ${resolvedTls.cert}")
                        if (!keyFile.exists()) LogManager.logWarn(tag, "Client key file not found: ${resolvedTls.key}")
                    }
                } catch (e: Exception) {
                    LogManager.logError(tag, "Failed to load client cert/key for mTLS: ${e.message}")
                }
            }

            if (!caLoaded && keyManagers == null) {
                return null
            }

            if (caLoaded) {
                trustManagerFactory.init(keyStore)
            } else {
                // 纯 mTLS（仅配置客户端证书与私钥、未配置自定义 CA）时回退系统默认信任库
                val systemStore = runCatching { KeyStore.getInstance("AndroidCAStore").apply { load(null, null) } }.getOrNull()
                trustManagerFactory.init(systemStore)
            }

            val wrappedTms = trustManagerFactory.trustManagers.map { tm ->
                if (tm is X509TrustManager) {
                    object : X509TrustManager {
                        override fun checkClientTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) {
                            tm.checkClientTrusted(chain, authType)
                        }
                        override fun checkServerTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) {
                            chain?.let { certs ->
                                onPeerCerts?.invoke(certs.toList())
                            }
                            tm.checkServerTrusted(chain, authType)
                        }
                        override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = tm.acceptedIssuers
                    }
                } else tm
            }.toTypedArray()

            val x509Tm = wrappedTms.firstOrNull { it is X509TrustManager } as? X509TrustManager
                ?: return null

            val sslContext = SSLContext.getInstance("TLSv1.2")
            sslContext.init(keyManagers, wrappedTms, null)

            return SslResult(sslContext.socketFactory, x509Tm)
        } catch (e: Exception) {
            LogManager.logError(tag, "SSL config error: ${e.message}")
            return null
        }
    }

    /** 解析 PKCS#8 或 PKCS#1 RSA PEM 私钥（PKCS#1 自动包装 PKCS#8 ASN.1 头）。 */
    internal fun loadPrivateKeyFromPem(pemContent: String, keyAlgorithm: String): PrivateKey? {
        extractPemBody(pemContent, "-----BEGIN PRIVATE KEY-----", "-----END PRIVATE KEY-----")?.let { pkcs8 ->
            return KeyFactory.getInstance(keyAlgorithm).generatePrivate(PKCS8EncodedKeySpec(pkcs8))
        }
        extractPemBody(pemContent, "-----BEGIN RSA PRIVATE KEY-----", "-----END RSA PRIVATE KEY-----")?.let { pkcs1 ->
            val pkcs8 = wrapPkcs1RsaToPkcs8(pkcs1)
            return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8))
        }
        return null
    }

    private fun wrapPkcs1RsaToPkcs8(pkcs1: ByteArray): ByteArray {
        val rsaAlgId =
            byteArrayOf(
                0x30, 0x0D,
                0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x01,
                0x05, 0x00,
            )
        val version = byteArrayOf(0x02, 0x01, 0x00)
        val octetHeader = encodeDerLength(0x04, pkcs1.size)
        val innerSize = version.size + rsaAlgId.size + octetHeader.size + pkcs1.size
        val seqHeader = encodeDerLength(0x30, innerSize)
        return ByteArray(seqHeader.size + innerSize).apply {
            var pos = 0
            seqHeader.copyInto(this, pos)
            pos += seqHeader.size
            version.copyInto(this, pos)
            pos += version.size
            rsaAlgId.copyInto(this, pos)
            pos += rsaAlgId.size
            octetHeader.copyInto(this, pos)
            pos += octetHeader.size
            pkcs1.copyInto(this, pos)
        }
    }

    private fun encodeDerLength(tag: Int, length: Int): ByteArray =
        when {
            length < 0x80 -> byteArrayOf(tag.toByte(), length.toByte())
            length <= 0xFF -> byteArrayOf(tag.toByte(), 0x81.toByte(), length.toByte())
            length <= 0xFFFF -> byteArrayOf(tag.toByte(), 0x82.toByte(), (length shr 8).toByte(), length.toByte())
            else ->
                byteArrayOf(
                    tag.toByte(),
                    0x83.toByte(),
                    (length shr 16).toByte(),
                    (length shr 8).toByte(),
                    length.toByte(),
                )
        }

    private val PEM_WHITESPACE_REGEX = Regex("\\s+")

    /**
     * 从 PEM 文件内容提取 Base64 编码的证书/密钥数据块
     */
    private fun extractPemBody(pemContent: String, beginMarker: String, endMarker: String): ByteArray? {
        val start = pemContent.indexOf(beginMarker)
        val end = pemContent.indexOf(endMarker)
        if (start == -1 || end == -1 || end <= start) return null
        val base64 = pemContent.substring(start + beginMarker.length, end)
            .replace(PEM_WHITESPACE_REGEX, "")
        return Base64.getDecoder().decode(base64)
    }

    data class SslResult(
        val socketFactory: javax.net.ssl.SSLSocketFactory,
        val trustManager: X509TrustManager
    )

    /**
     */
    fun clearCache() {
        downloadedCerts.clear()
    }
}
