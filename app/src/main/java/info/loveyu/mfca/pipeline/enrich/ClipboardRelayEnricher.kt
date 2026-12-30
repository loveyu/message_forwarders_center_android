package info.loveyu.mfca.pipeline.enrich

import android.content.Context
import info.loveyu.mfca.config.models.ActionInputConfig
import info.loveyu.mfca.config.models.ClipboardRelayConfig
import info.loveyu.mfca.config.models.ClipboardRelayEndpointConfig
import info.loveyu.mfca.input.InputManager
import info.loveyu.mfca.output.http.HttpOutput
import info.loveyu.mfca.tools.NetProxyResolver
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.SensitiveRedactor
import info.loveyu.mfca.util.network.NetworkChecker
import java.net.Proxy
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * 剪贴板大内容 HTTP 中继 Enricher（`enrich: "clipboardRelay:<actionInputName>"`）。
 *
 * - 原始字节数不超过 `relay.thresholdKb`（默认 50KB，上限 256KB；建议图片场景设为 100KB）时，
 *   小图与小文本直接原样透传走 MQTT（`relayType` 置为 `image` / `text`）；
 * - 超过阈值时，按当前网络条件匹配 HTTP 中转服务上传并将 `content` 替换为 V2 消息 ID（`image-v2` / `text-v2`）；
 * - 超限但当前网络无匹配 endpoint 或上传失败时，抛出 [EnrichAbortException] 阻断当前步骤，
 *   禁止大包直接发往 MQTT 触发 Broker 包体上限并踢断长连接。
 */
class ClipboardRelayEnricher(
    private val context: Context?,
    private val configLookup: (String) -> ActionInputConfig? = InputManager::getActionInputConfigByName,
) : Enricher {

    override val type: String = "clipboardRelay"
    override val hasWriteSideEffect: Boolean = true

    companion object {
        // 按目标槽位分片串行化并发上传，防止快速连点互相覆盖服务端同一 (url, client, msgId) 槽位导致下游 sha1 校验失败
        private val slotMutexes = Array(8) { Mutex() }
        private val CENTER_ID_UNSAFE_REGEX = Regex("[,:\\s]+")
        private const val FALLBACK_UNCONFIGURED_IMAGE_B64_CHARS = 140_000

        private fun slotMutexFor(endpointUrl: String, clientName: String, msgId: String): Mutex {
            val key = "$endpointUrl|$clientName|$msgId"
            return slotMutexes[(key.hashCode() and Int.MAX_VALUE) % slotMutexes.size]
        }
    }

    // 按需从 HttpOutput 共享连接池派生并显式直连（绕过 Wi-Fi 系统 HTTP 代理），切网时随共享池统一驱逐
    private val client: OkHttpClient by lazy {
        HttpOutput.newSharedClientBuilder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(45, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    override suspend fun enrich(json: JSONObject, parameter: String): JSONObject? {
        val actionType = json.optString("type", "")
        val isImage = actionType == "clipboardImage" || actionType == "latestImage"
        val isText = actionType == "clipboardText"
        val baseType = if (isImage) "image" else if (isText) "text" else return null

        val content = json.optString("content", "")
        if (content.isEmpty()) {
            json.put("relayType", baseType)
            return json
        }

        val actionCfg = configLookup(parameter)
        val relayCfg = actionCfg?.relay
        if (actionCfg == null || relayCfg == null) {
            if (isImage && content.length > FALLBACK_UNCONFIGURED_IMAGE_B64_CHARS) {
                val msg =
                    "clipboardRelay config missing for [$parameter], blocking oversized image (${content.length} base64 chars)"
                LogManager.logWarn("ENRICH", msg)
                throw EnrichAbortException(msg)
            }
            json.put("relayType", baseType)
            return json
        }

        val thresholdBytes = relayCfg.thresholdBytes
        val rawBytes =
            withContext(Dispatchers.Default) {
                if (isImage) {
                    try {
                        Base64.getMimeDecoder().decode(content)
                    } catch (e: IllegalArgumentException) {
                        LogManager.logWarn("ENRICH", "clipboardRelay invalid base64: ${e.message}")
                        throw EnrichAbortException("clipboardRelay invalid base64: ${e.message}")
                    }
                } else {
                    content.toByteArray(Charsets.UTF_8)
                }
            }

        val rawSize = rawBytes.size
        if (rawSize <= thresholdBytes) {
            json.put("relayType", baseType)
            return json
        }

        val endpoint = selectEndpoint(relayCfg)
        if (endpoint == null) {
            val msg = "clipboardRelay payload=${rawSize}B > ${thresholdBytes}B ($baseType), no matching endpoint for current network"
            LogManager.logWarn("ENRICH", msg)
            throw EnrichAbortException(msg)
        }

        val clientName = sanitizeSegment(endpoint.client.ifBlank { actionCfg.deviceName.orEmpty().ifBlank { "android" } }, "android")
        val msgId = sanitizeSegment(if (isImage) endpoint.imageMsgId else endpoint.textMsgId, "clipboard")
        val safeCenterId = endpoint.centerId.trim().replace(CENTER_ID_UNSAFE_REGEX, "_")
        val mimeType =
            json.optString("mimeType", "").ifBlank {
                if (isImage) "image/png" else "text/plain"
            }
        // 在 CPU 线程池计算 sha1 与编码，避免在单线程 RuleEngine workerPool 阻塞全量规则，同时避免上传期双份持有大图
        val (sha1, uploadBytes) =
            withContext(Dispatchers.Default) {
                val digestHex = computeSha1Hex(rawBytes)
                val bytesToSend =
                    if (endpoint.encoding == "raw") {
                        rawBytes
                    } else if (isImage) {
                        content.toByteArray(Charsets.UTF_8)
                    } else {
                        Base64.getEncoder().encodeToString(rawBytes).toByteArray(Charsets.UTF_8)
                    }
                digestHex to bytesToSend
            }

        val uploaded =
            slotMutexFor(endpoint.url, clientName, msgId).withLock {
                withContext(Dispatchers.IO) { putToCenter(endpoint, clientName, msgId, uploadBytes, mimeType) }
            }
        if (!uploaded) {
            // 超限且上传失败时阻断当前步骤，避免大包打爆 MQTT broker 上限
            throw EnrichAbortException("clipboardRelay upload failed for payload=${rawSize}B")
        }

        val v2Type = "$baseType-v2"
        val v2Content =
            "$clientName/$msgId,centerId:$safeCenterId,sha1:$sha1,length:$rawSize,encoding:${endpoint.encoding}"
        json.put("content", v2Content)
        json.put("relayType", v2Type)
        LogManager.logInfo(
            "ENRICH",
            "clipboardRelay uploaded ${rawSize}B (${endpoint.encoding}) -> ${SensitiveRedactor.redactUrl(endpoint.url)}/client/$clientName/$msgId ($v2Type)",
        )
        return json
    }

    private fun sanitizeSegment(raw: String, fallback: String): String =
        SensitiveRedactor.sanitizeSafeFileName(raw, fallback)

    private fun selectEndpoint(relayCfg: ClipboardRelayConfig): ClipboardRelayEndpointConfig? {
        val ctx = context ?: return relayCfg.endpoints.firstOrNull()
        return relayCfg.endpoints.firstOrNull { ep ->
            NetworkChecker.shouldEnable(ctx, ep.whenCondition, ep.deny)
        }
    }

    private fun putToCenter(
        endpoint: ClipboardRelayEndpointConfig,
        clientName: String,
        msgId: String,
        bodyBytes: ByteArray,
        mimeType: String,
    ): Boolean {
        val baseUrl = endpoint.url.trim().toHttpUrlOrNull()
        if (baseUrl == null) {
            LogManager.logWarn("ENRICH", "clipboardRelay invalid endpoint url: ${SensitiveRedactor.redactUrl(endpoint.url)}")
            return false
        }
        val targetUrl =
            baseUrl
                .newBuilder()
                .addPathSegment("client")
                .addPathSegment(clientName)
                .addPathSegment(msgId)
                .build()
        val redactedUrl = SensitiveRedactor.redactUrl(targetUrl.toString())
        return try {
            val mediaType = mimeType.toMediaTypeOrNull() ?: "application/octet-stream".toMediaType()
            val reqBuilder =
                Request.Builder()
                    .url(targetUrl)
                    .put(bodyBytes.toRequestBody(mediaType))
            if (endpoint.token.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${endpoint.token}")
            }
            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val errBody =
                        resp.body.byteStream().use { stream ->
                            NetProxyResolver.readCappedBytes(stream, 4 * 1024).first.toString(Charsets.UTF_8).take(200)
                        }
                    LogManager.logWarn(
                        "ENRICH",
                        "clipboardRelay PUT failed: HTTP ${resp.code} $redactedUrl ${SensitiveRedactor.redactText(errBody)}",
                    )
                    false
                } else {
                    true
                }
            }
        } catch (e: Exception) {
            LogManager.logWarn(
                "ENRICH",
                "clipboardRelay PUT error: $redactedUrl ${SensitiveRedactor.redactText(e.message.orEmpty())}",
            )
            false
        }
    }

    fun shutdown() {
        // 共享 HttpOutput 连接池与 Dispatcher 由全局管理，此处不再销毁共享线程池
    }

    private fun computeSha1Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format("%02x", b))
        }
        return sb.toString()
    }
}
