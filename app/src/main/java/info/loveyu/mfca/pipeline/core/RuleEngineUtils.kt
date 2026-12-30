package info.loveyu.mfca.pipeline.core

import info.loveyu.mfca.input.InputMessage
import info.loveyu.mfca.util.isStrictJson
import info.loveyu.mfca.util.parseStrictJsonOrNull
import org.json.JSONObject

private fun firstNonWhitespaceByte(data: ByteArray): Byte? {
    for (b in data) {
        if (b != 0x20.toByte() && b != 0x09.toByte() && b != 0x0A.toByte() && b != 0x0D.toByte()) {
            return b
        }
    }
    return null
}

internal fun parseJson(data: ByteArray): JSONObject? {
    if (firstNonWhitespaceByte(data) != '{'.code.toByte()) return null
    return parseStrictJsonOrNull(String(data)) as? JSONObject
}

internal fun buildRuleContext(ruleName: String, inputMessage: InputMessage): Map<String, String> =
    mapOf(
        "rule" to ruleName,
        "source" to inputMessage.source,
        "timestamp" to (System.currentTimeMillis() / 1000).toString(),
        "unix" to System.currentTimeMillis().toString(),
        "receivedAt" to (inputMessage.headers["X-ReceivedAt"] ?: System.currentTimeMillis().toString())
    )

internal fun detectMedia(data: ByteArray, type: String): Boolean {
    return when (type.lowercase()) {
        "image" -> isImage(data)
        "json" -> isJson(data)
        "text" -> isText(data)
        else -> true
    }
}

internal fun isImage(data: ByteArray): Boolean {
    if (data.size < 4) return false

    if (data[0] == 0x89.toByte() && data[1] == 0x50.toByte() &&
        data[2] == 0x4E.toByte() && data[3] == 0x47.toByte()
    ) {
        return true
    }

    if (data[0] == 0xFF.toByte() && data[1] == 0xD8.toByte()) {
        return true
    }

    if (data[0] == 0x47.toByte() && data[1] == 0x49.toByte() &&
        data[2] == 0x46.toByte()
    ) {
        return true
    }

    if (data[0] == 0x42.toByte() && data[1] == 0x4D.toByte()) {
        return true
    }

    if (data.size >= 12 &&
        data[0] == 0x52.toByte() && data[1] == 0x49.toByte() &&
        data[2] == 0x46.toByte() && data[3] == 0x46.toByte() &&
        data[8] == 0x57.toByte() && data[9] == 0x45.toByte() &&
        data[10] == 0x42.toByte() && data[11] == 0x50.toByte()
    ) {
        return true
    }

    return false
}

internal fun isJson(data: ByteArray): Boolean {
    val first = firstNonWhitespaceByte(data) ?: return false
    if (first != '{'.code.toByte() && first != '['.code.toByte()) return false
    return isStrictJson(String(data))
}

internal fun isText(data: ByteArray): Boolean {
    if (data.isEmpty()) return true
    val sampleLen = data.size.coerceAtMost(512)
    // 含 NUL 字节直接视为二进制
    for (i in 0 until sampleLen) {
        if (data[i].toInt() == 0) return false
    }
    // 使用严格 UTF-8 解码校验（支持中文等多字节 UTF-8 文本，同时避开截断末尾残缺多字节序列）
    val decoder =
        Charsets.UTF_8
            .newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
    val endIdx =
        if (sampleLen < data.size) {
            // 回退掉末尾可能被截断的 UTF-8 续字节
            var idx = sampleLen
            while (idx > 0 && (data[idx - 1].toInt() and 0xC0) == 0x80) idx--
            if (idx > 0 && (data[idx - 1].toInt() and 0x80) != 0) idx - 1 else idx
        } else {
            sampleLen
        }
    if (endIdx <= 0) return true
    val text =
        try {
            decoder.decode(java.nio.ByteBuffer.wrap(data, 0, endIdx)).toString()
        } catch (_: Exception) {
            return false
        }
    if (text.isEmpty()) return true
    var printable = 0
    for (ch in text) {
        if (ch == '\t' || ch == '\n' || ch == '\r' || !Character.isISOControl(ch)) {
            printable++
        }
    }
    return printable > text.length * 0.85
}

internal fun resolveCallArgs(
    argNames: List<String>,
    data: ByteArray,
    headers: Map<String, String>,
    callVars: Map<String, Any?>
): List<Any?> =
    argNames.map { name ->
        when {
            name == "data" -> String(data)
            name == "headers" -> headers
            callVars.containsKey(name) -> callVars[name]
            else -> name
        }
    }

internal fun tryParseJson(str: String): Any? = parseStrictJsonOrNull(str)

internal fun toMap(value: Any?): Map<String, Any?>? {
    if (value == null) return null
    if (value is JSONObject) {
        return value.keys().asSequence().associateWith { key -> value.opt(key) }
    }
    if (value is Map<*, *>) {
        @Suppress("UNCHECKED_CAST")
        return value as? Map<String, Any?>
    }
    return null
}
