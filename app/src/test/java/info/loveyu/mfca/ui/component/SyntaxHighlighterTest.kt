package info.loveyu.mfca.ui.component

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyntaxHighlighterTest {

    @Test
    fun detectLanguage_recognizesJsonYamlAndPlain() {
        assertEquals(SyntaxLanguage.JSON, SyntaxHighlighter.detectLanguage("""{"id": 1, "ok": true}"""))
        assertEquals(SyntaxLanguage.JSON, SyntaxHighlighter.detectLanguage("""[1, 2, 3]"""))
        assertEquals(
            SyntaxLanguage.YAML,
            SyntaxHighlighter.detectLanguage("port: 7890\nmode: rule\n"),
        )
        assertEquals(SyntaxLanguage.PLAIN, SyntaxHighlighter.detectLanguage("just a plain message"))
    }

    @Test
    fun highlightJson_distinguishesKeysStringsNumbersKeywordsAndEscapes() {
        val json = """{"url": "https://a.b/\"x\":1", "count": 42, "ok": true, "err": null}"""
        val light = SyntaxHighlighter.highlight(json, SyntaxLanguage.JSON, isDark = false)
        val dark = SyntaxHighlighter.highlight(json, SyntaxLanguage.JSON, isDark = true)

        assertEquals(json, light.text)
        assertTrue(light.spanStyles.size >= 10)
        val keySpanLight = light.spanStyles.first { json.substring(it.start, it.end) == "\"url\"" }
        val strSpanLight =
            light.spanStyles.first { json.substring(it.start, it.end) == "\"https://a.b/\\\"x\\\":1\"" }
        val numSpanLight = light.spanStyles.first { json.substring(it.start, it.end) == "42" }
        val kwSpanLight = light.spanStyles.first { json.substring(it.start, it.end) == "true" }
        val keySpanDark = dark.spanStyles.first { json.substring(it.start, it.end) == "\"url\"" }

        assertNotEquals(keySpanLight.item.color, strSpanLight.item.color)
        assertNotEquals(strSpanLight.item.color, numSpanLight.item.color)
        assertNotEquals(numSpanLight.item.color, kwSpanLight.item.color)
        assertNotEquals(keySpanLight.item.color, keySpanDark.item.color)
    }

    @Test
    fun highlightYaml_handlesCommentsKeysUrlsNumbersAndBooleans() {
        val yaml =
            """
            # m2m config
            mixed-port: 17890 # inline comment
            allow-lan: false
            proxies:
              - https://example.com:8443/sub
            """.trimIndent()
        val highlighted = SyntaxHighlighter.highlight(yaml, SyntaxLanguage.YAML, isDark = true)
        assertEquals(yaml, highlighted.text)
        val spans = highlighted.spanStyles.associate { yaml.substring(it.start, it.end) to it.item.color }

        assertTrue(spans.containsKey("# m2m config"))
        assertTrue(spans.containsKey("mixed-port"))
        assertTrue(spans.containsKey("17890"))
        assertTrue(spans.containsKey("# inline comment"))
        assertTrue(spans.containsKey("false"))
        // URL 中的冒号不应把 https://example.com 误切为 YAML 键
        assertTrue(spans.containsKey("https://example.com:8443/sub"))
        assertNotEquals(spans["mixed-port"], spans["17890"])
        assertNotEquals(spans["17890"], spans["false"])
    }

    @Test
    fun highlightYaml_handlesCrlfLineEndingsWithoutBreakingDelimiters() {
        val yaml = "---\r\nproxies:\r\n  -\r\n    name: demo\r\n"
        val highlighted = SyntaxHighlighter.highlight(yaml, SyntaxLanguage.YAML, isDark = false)
        assertEquals(yaml, highlighted.text)
        val spans = highlighted.spanStyles.associate { yaml.substring(it.start, it.end) to it.item.color }
        assertTrue(spans.containsKey("---"))
        assertTrue(spans.containsKey("-"))
        assertTrue(spans.containsKey("name"))
        assertTrue(spans.containsKey("demo"))
        // 独立列表符 - 与文档头 --- 应同属标点色，而不是字符串色
        assertEquals(spans["---"], spans["-"])
        assertNotEquals(spans["-"], spans["demo"])
    }

    @Test
    fun highlight_skipsSpanGenerationForOversizedText() {
        val huge = "{\"a\":\"" + "x".repeat(SyntaxHighlighter.MAX_HIGHLIGHT_CHARS + 10) + "\"}"
        val result = SyntaxHighlighter.highlight(huge, SyntaxLanguage.JSON, isDark = false)
        assertEquals(huge, result.text)
        assertTrue(result.spanStyles.isEmpty())
    }
}
