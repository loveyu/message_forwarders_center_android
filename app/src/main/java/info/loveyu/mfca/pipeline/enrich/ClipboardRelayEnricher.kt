package info.loveyu.mfca.pipeline.enrich

import android.content.Context
import android.util.Base64
import info.loveyu.mfca.config.models.ActionInputConfig
import info.loveyu.mfca.config.models.ClipboardRelayConfig
import info.loveyu.mfca.config.models.ClipboardRelayEndpointConfig
import info.loveyu.mfca.input.InputManager
import info.loveyu.mfca.tools.NetProxyResolver
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.SensitiveRedactor
import info.loveyu.mfca.util.network.NetworkChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * 剪贴板大内容 HTTP 中继 Enricher（`enrich: "clipboardRelay:<actionInputName>"`）。
 *
 * 超过 `relay.thresholdKb`（默认 50KB，上限 256KB）时，按当前网络条件匹配 endpoint 执行 HTTP PUT 上传，
 * 并将 `content` 替换为 V2 引用字符串、`relayType` 置为 `image-v2` / `text-v2`；未超限则原样透传。
 */
class ClipboardRelayEnricher(
    private val context: Context?,
    private val configLookup: (String) -> ActionInputConfig? = InputManager::getActionInputConfigByName,
) : Enricher {

    override val type: String = "clipboardRelay"

    private val client =
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()

    override suspend fun enrich(json: JSONObject, parameter: String): JSONObject? {
        val actionType = json.optString("type", "")
        val isImage = actionType == "clipboardImage" || actionType == "latestImage"
        val isText = actionType == "clipboardText"
        val baseType = if (isImage) "image" else if (isText) "text" else return json

        val content = json.optString("content", "")
        if (content.isEmpty()) {
            json.put("relayType", baseType)
            return json
        }

        val actionCfg = configLookup(parameter)
        val relayCfg = actionCfg?.relay
        if (actionCfg == null || relayCfg == null) {
            json.put("relayType", baseType)
            return json
        }
        val thresholdBytes = relayCfg.thresholdBytes

        val rawBytes =
            if (isImage) {
                try {
                    Base64.decode(content, Base64.DEFAULT)
                } catch (e: IllegalArgumentException) {
                    LogManager.logWarn("ENRICH", "clipboardRelay invalid base64: ${e.message}")
                    throw EnrichAbortException("clipboardRelay invalid base64: ${e.message}")
                }
            } else {
                content.toByteArray(Charsets.UTF_8)
            }

        if (rawBytes.size <= thresholdBytes) {
            json.put("relayType", baseType)
            return json
        }

        val endpoint = selectEndpoint(relayCfg)
        if (endpoint == null) {
            val msg = "clipboardRelay payload=${rawBytes.size}B > ${thresholdBytes}B, no matching endpoint for current network"
            LogManager.logWarn("ENRICH", msg)
            throw EnrichAbortException(msg)
        }

        val clientName = endpoint.client.ifBlank { actionCfg.deviceName.orEmpty().ifBlank { "android" } }
        val msgId = if (isImage) endpoint.imageMsgId else endpoint.textMsgId
        val mimeType =
            json.optString("mimeType", "").ifBlank {
                if (isImage) "image/png" else "text/plain"
            }
        val uploadBytes =
            if (endpoint.encoding == "raw") {
                rawBytes
            } else if (isImage) {
                content.toByteArray(Charsets.UTF_8)
            } else {
                Base64.encodeToString(rawBytes, Base64.NO_WRAP).toByteArray(Charsets.UTF_8)
            }

        val uploaded = withContext(Dispatchers.IO) { putToCenter(endpoint, clientName, msgId, uploadBytes, mimeType) }
        if (!uploaded) {
            // 超限且上传失败时阻断当前步骤，避免大包打爆 MQTT broker 上限
            throw EnrichAbortException("clipboardRelay upload failed for payload=${rawBytes.size}B")
        }

        val sha1 = computeSha1Hex(rawBytes)
        val v2Type = "$baseType-v2"
        val v2Content =
            "$clientName/$msgId,centerId:${endpoint.centerId},sha1:$sha1,length:${rawBytes.size},encoding:${endpoint.encoding}"
        json.put("content", v2Content)
        json.put("relayType", v2Type)
        LogManager.logInfo(
            "ENRICH",
            "clipboardRelay uploaded ${rawBytes.size}B (${endpoint.encoding}) -> ${SensitiveRedactor.redactUrl(endpoint.url)}/client/$clientName/$msgId ($v2Type)",
        )
        return json
    }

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
        val url = "${endpoint.url.trimEnd('/')}/client/$clientName/$msgId"
        val redactedUrl = SensitiveRedactor.redactUrl(url)
        return try {
            val mediaType = mimeType.toMediaTypeOrNull() ?: "application/octet-stream".toMediaType()
            val reqBuilder =
                Request.Builder()
                    .url(url)
                    .put(bodyBytes.toRequestBody(mediaType))
            if (endpoint.token.isNotBlank()) {
                reqBuilder.header("Authorization", "Bearer ${endpoint.token}")
            }
            client.newCall(reqBuilder.build()).execute().use { resp ->
                if (!resp.isSuccessful) {
                    val errBody =
                        resp.body?.byteStream()?.use { stream ->
                            NetProxyResolver.readCappedBytes(stream, 4 * 1024).first.toString(Charsets.UTF_8).take(200)
                        }.orEmpty()
                    LogManager.logWarn("ENRICH", "clipboardRelay PUT failed: HTTP ${resp.code} $redactedUrl $errBody")
                    false
                } else {
                    true
                }
            }
        } catch (e: Exception) {
            LogManager.logWarn("ENRICH", "clipboardRelay PUT error: $redactedUrl ${e.message}")
            false
        }
    }

    fun shutdown() {
        runCatching {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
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
