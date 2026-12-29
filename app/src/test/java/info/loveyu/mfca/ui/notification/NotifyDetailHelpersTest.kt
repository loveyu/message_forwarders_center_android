package info.loveyu.mfca.ui.notification

import info.loveyu.mfca.ui.clipboard.prettifyJson
import info.loveyu.mfca.ui.component.extractUrls
import info.loveyu.mfca.ui.component.truncateUtf8Safely
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotifyDetailHelpersTest {

    @Test
    fun extractUrls_stopsBeforeAdjacentCjkText() {
        val content =
            "MSG: API Error: https://maps.mail.ru/osm/tools/overpass/api/interpreterOSM-Overpass-API异常: JSON 返回解析失败"
        val urls = extractUrls(content)
        assertEquals(
            listOf("https://maps.mail.ru/osm/tools/overpass/api/interpreterOSM-Overpass-API"),
            urls,
        )
    }

    @Test
    fun extractUrls_trimsTrailingPunctuationAndDeduplicates() {
        val content =
            """
            URL: http://forgejo:3000/website/tools-v2-api/actions/runs/88,
            Duplicate: (http://forgejo:3000/website/tools-v2-api/actions/runs/88).
            Second: https://t2.loveyu.info/api/log/vector-collect/bulk?type=symfony&token=abc123
            """.trimIndent()
        val urls = extractUrls(content)
        assertEquals(
            listOf(
                "http://forgejo:3000/website/tools-v2-api/actions/runs/88",
                "https://t2.loveyu.info/api/log/vector-collect/bulk?type=symfony&token=abc123",
            ),
            urls,
        )
    }

    @Test
    fun formatRawData_unescapesForwardSlashesInPrettyJson() {
        val raw = """{"icon":"https:\/\/gotify.loveyu.info\/static\/defaultapp.png","path":"\/data\/opt-d2"}"""
        val formatted = formatRawData(raw)
        assertTrue(formatted.contains("https://gotify.loveyu.info/static/defaultapp.png"))
        assertTrue(formatted.contains("/data/opt-d2"))
        assertTrue(formatted.contains("\n"))
    }

    @Test
    fun formatRawData_keepsPlainTextUntouched() {
        val raw = "plain text payload"
        assertEquals(raw, formatRawData(raw))
    }

    @Test
    fun prettifyJson_unescapesForwardSlashes() {
        val formatted = prettifyJson("""{"url":"https:\/\/example.com\/a\/b"}""")
        assertTrue(formatted.contains("https://example.com/a/b"))
    }

    @Test
    fun truncateUtf8Safely_preservesUtf8CharBoundaries() {
        // 每个中文字符占 3 字节，10 字节上限应精准截为 3 个完整汉字（9 字节）而非乱码
        val (headClipped, headTruncated) = truncateUtf8Safely("你好世界测试", maxBytes = 10, keepTail = false)
        assertTrue(headTruncated)
        assertEquals("你好世", headClipped)

        val (tailClipped, tailTruncated) = truncateUtf8Safely("你好世界测试", maxBytes = 10, keepTail = true)
        assertTrue(tailTruncated)
        assertEquals("界测试", tailClipped)

        val (unchanged, notTruncated) = truncateUtf8Safely("abc", maxBytes = 10)
        assertFalse(notTruncated)
        assertEquals("abc", unchanged)
    }
}
