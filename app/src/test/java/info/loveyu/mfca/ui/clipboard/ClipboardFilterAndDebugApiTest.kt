package info.loveyu.mfca.ui.clipboard

import info.loveyu.mfca.clipboard.isStrictJson
import info.loveyu.mfca.debug.DebugApiClipboardHandlers
import info.loveyu.mfca.pipeline.core.tryParseJson
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardFilterAndDebugApiTest {

    @Test
    fun clipboardFilter_parsesKnownKeysAndContentTypes() {
        assertEquals(ClipboardFilter.ALL, ClipboardFilter.parseOrNull("all"))
        assertEquals(ClipboardFilter.PINNED, ClipboardFilter.parseOrNull("PINNED"))
        assertEquals(ClipboardFilter.JSON, ClipboardFilter.parseOrNull("json"))
        assertEquals(ClipboardFilter.YAML, ClipboardFilter.parseOrNull("yaml"))
        assertNull(ClipboardFilter.parseOrNull("unknown"))

        assertNull(ClipboardFilter.ALL.contentTypeParam)
        assertNull(ClipboardFilter.PINNED.contentTypeParam)
        assertEquals("json", ClipboardFilter.JSON.contentTypeParam)
    }

    @Test
    fun debugApiClipboard_parseContentTypeValidatesAllowedSet() {
        assertEquals("", DebugApiClipboardHandlers.parseContentType(null))
        assertEquals("", DebugApiClipboardHandlers.parseContentType("all"))
        assertEquals("json", DebugApiClipboardHandlers.parseContentType(" JSON "))
        assertEquals("yaml", DebugApiClipboardHandlers.parseContentType("yaml"))
        assertEquals("markdown", DebugApiClipboardHandlers.parseContentType("markdown"))
        assertEquals("html", DebugApiClipboardHandlers.parseContentType("html"))
        assertEquals("text", DebugApiClipboardHandlers.parseContentType("text"))
        assertNull(DebugApiClipboardHandlers.parseContentType("xml"))
    }

    @Test
    fun isStrictJson_rejectsBracketPrefixedLogAndPreservesOriginalInPrettifyJson() {
        val logText = "[PROD]信息: json_decode() expects parameter 1 to be string\nURL: https://a.b/c"
        val bashAssoc = """["claude"]="@anthropic-ai/claude-code""""
        val jsObj = """{ handler: "aliyun-oss" }"""

        assertFalse(isStrictJson(logText))
        assertFalse(isStrictJson(bashAssoc))
        assertFalse(isStrictJson(jsObj))
        assertEquals(logText, prettifyJson(logText))

        assertTrue(isStrictJson("""{"view":"list","keys":[1,2]}"""))
        assertTrue(isStrictJson("""["a", 1, true, null]"""))

        // 规则引擎 tryParseJson 不应将方括号开头的日志误截断为 JSONArray
        assertNull(tryParseJson(logText))
        assertNull(tryParseJson("[OK] done"))
        assertNull(tryParseJson(bashAssoc))
        assertTrue(tryParseJson("""{"ok":true}""") is JSONObject)
        assertTrue(tryParseJson("""[1, 2, 3]""") is JSONArray)

        // 列表卡片预览前缀识别同步排除误标非 JSON 文本
        assertFalse(isLikelyJsonContent(logText))
        assertFalse(isLikelyJsonContent(bashAssoc))
        assertFalse(isLikelyJsonContent(jsObj))
        assertTrue(isLikelyJsonContent("""{"view":"list","keys":["""))
        assertTrue(isLikelyJsonContent("""["a","b"""))
    }
}
