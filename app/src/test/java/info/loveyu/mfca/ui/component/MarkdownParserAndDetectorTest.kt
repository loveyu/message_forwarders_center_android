package info.loveyu.mfca.ui.component

import info.loveyu.mfca.clipboard.detectContentType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownParserAndDetectorTest {

    // ── 类型识别边界 ──

    @Test
    fun `detectContentType recognizes non-first-line headings and fenced code blocks`() {
        val withLaterHeading = "前面一段说明文字\n\n## 二级标题\n- 项目一\n- 项目二"
        assertEquals("markdown", detectContentType(withLaterHeading))

        val pureCodeBlock = "部署命令如下：\n```bash\necho hello\n```"
        assertEquals("markdown", detectContentType(pureCodeBlock))
    }

    @Test
    fun `detectContentType recognizes standalone GFM table exported by tools`() {
        val tableOnly =
            """
            | SSID | 信号 | 频段 |
            | --- | --- | --- |
            | HomeWiFi | -52 dBm | 5 GHz |
            """
                .trimIndent()
        assertEquals("markdown", detectContentType(tableOnly))
    }

    @Test
    fun `detectContentType does not misclassify plain text or strict json as markdown`() {
        assertEquals("text", detectContentType("普通文本 **** 不应误判"))
        assertEquals("json", detectContentType("""{"title":"**hello**","items":["- a"]}"""))
    }

    // ── 块级解析：标题、引用、多级列表、任务列表、代码块与 GFM 表格 ──

    @Test
    fun `parse handles headings blockquotes nested lists task lists and divider`() {
        val md =
            """
            # 主标题
            
            > 第一行引用
            > 第二行引用
            
            - 顶层项
              - 缩进子项
            - [x] 已完成任务
            - [ ] 待办任务
            1. 有序一项
            
            ---
            """
                .trimIndent()

        val blocks = MarkdownParser.parse(md)
        assertTrue(blocks[0] is MarkdownBlock.Heading)
        assertEquals(1, (blocks[0] as MarkdownBlock.Heading).level)

        val quote = blocks[1] as MarkdownBlock.BlockQuote
        assertEquals(
            "第一行引用\n第二行引用",
            (quote.inlines.single() as MarkdownInline.Text).text,
        )

        val ul0 = blocks[2] as MarkdownBlock.ListItem
        val ul1 = blocks[3] as MarkdownBlock.ListItem
        assertEquals(0, ul0.depth)
        assertEquals(1, ul1.depth)
        assertEquals("◦", ul1.marker)

        val taskDone = blocks[4] as MarkdownBlock.ListItem
        val taskTodo = blocks[5] as MarkdownBlock.ListItem
        assertEquals(true, taskDone.checked)
        assertEquals(false, taskTodo.checked)

        val ol = blocks[6] as MarkdownBlock.ListItem
        assertEquals("1.", ol.marker)

        assertEquals(MarkdownBlock.Divider, blocks[7])
    }

    @Test
    fun `parse handles GFM table with alignments escaped pipes and inline code`() {
        val md =
            """
            | 编号 | 说明 | 状态 |
            | :--- | :---: | ---: |
            | TC-01 | 包含 `a|b` 与 \| 转义 | ✅ 通过 |
            | TC-02 | [证据1](/api/e/1) | - |
            """
                .trimIndent()

        val blocks = MarkdownParser.parse(md)
        assertEquals(1, blocks.size)
        val table = blocks[0] as MarkdownBlock.Table
        assertEquals(3, table.headers.size)
        assertEquals(
            listOf(TableAlignment.LEFT, TableAlignment.CENTER, TableAlignment.RIGHT),
            table.alignments,
        )
        assertEquals(2, table.rows.size)

        val row0Col1 = table.rows[0][1]
        assertTrue(row0Col1.any { it is MarkdownInline.Code && it.code == "a|b" })
        assertTrue(row0Col1.any { it is MarkdownInline.Text && it.text.contains("| 转义") })

        val row1Col1 = table.rows[1][1]
        val relLink = row1Col1.single() as MarkdownInline.Link
        assertNull(relLink.url)
    }

    @Test
    fun `parse handles fenced code blocks with CRLF and unclosed fences`() {
        val md = "说明\r\n```json\r\n{\"a\": 1}\r\n```\r\n```yaml\r\nkey: val"
        val blocks = MarkdownParser.parse(md)
        assertEquals(3, blocks.size)
        val jsonBlock = blocks[1] as MarkdownBlock.CodeBlock
        assertEquals("json", jsonBlock.language)
        assertEquals("{\"a\": 1}", jsonBlock.code)
        val yamlBlock = blocks[2] as MarkdownBlock.CodeBlock
        assertEquals("yaml", yamlBlock.language)
        assertEquals("key: val", yamlBlock.code)
    }

    // ── 行内解析：代码保护、嵌套方括号链接、裸 URL 与蛇形标识符 ──

    @Test
    fun `parseInlines protects inline code nested brackets snake_case and CJK URL boundary`() {
        val inlines =
            MarkdownParser.parseInlines(
                "**[低]** `a*b*c` pickup_region [[GJZZC-20152] 标题](/path/1) 地址：https://a.example.com/x；中文",
            )

        assertTrue(inlines[0] is MarkdownInline.Bold)
        assertTrue(inlines.any { it is MarkdownInline.Code && it.code == "a*b*c" })
        assertTrue(inlines.any { it is MarkdownInline.Text && it.text.contains("pickup_region") })

        val nestedLink = inlines.filterIsInstance<MarkdownInline.Link>().first()
        assertNull(nestedLink.url)
        val nestedLabel = (nestedLink.children.single() as MarkdownInline.Text).text
        assertEquals("[GJZZC-20152] 标题", nestedLabel)

        val autoLink = inlines.filterIsInstance<MarkdownInline.Link>().last()
        assertEquals("https://a.example.com/x", autoLink.url)
        assertTrue((inlines.last() as MarkdownInline.Text).text.startsWith("；中文"))
    }

    @Test
    fun `toPlainSummary strips markdown syntax noise for list card preview`() {
        val summary =
            MarkdownParser.toPlainSummary(
                "# 小Q测试报告\n\n- **人工裁定**：`通过` [[GJZZC-20152] 标题](/path/1) [链接](https://a.com)",
            )
        assertEquals("小Q测试报告\n• 人工裁定：通过 [GJZZC-20152] 标题 链接", summary)
    }

    @Test
    fun `detectContentType avoids ReDoS on 50KB pipe-heavy non-table text`() {
        val payload = "a|b|c|d|e|".repeat(5_000) + "\nnot a markdown table"
        val startNs = System.nanoTime()
        assertEquals("text", detectContentType(payload))
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertTrue("detectContentType took too long: ${elapsedMs}ms", elapsedMs < 500L)
    }

    @Test
    fun `sanitizeLinkUrl rejects empty host and whitespace while allowing valid port and userinfo`() {
        assertNull(MarkdownParser.sanitizeLinkUrl("https://"))
        assertNull(MarkdownParser.sanitizeLinkUrl("http:///path"))
        assertNull(MarkdownParser.sanitizeLinkUrl("https://example.com/a b"))
        assertEquals(
            "http://git.example.com:10081/repo",
            MarkdownParser.sanitizeLinkUrl("http://git.example.com:10081/repo"),
        )
        assertEquals(
            "https://trusted.com@evil.example/login",
            MarkdownParser.sanitizeLinkUrl("https://trusted.com@evil.example/login"),
        )
    }

    @Test
    fun `parse caps oversized GFM table rows and records truncatedRows`() {
        val sb = StringBuilder("| A | B |\n| --- | --- |\n")
        for (idx in 1..250) {
            sb.append("| r").append(idx).append(" | v").append(idx).append(" |\n")
        }
        val blocks = MarkdownParser.parse(sb.toString())
        val table = blocks.single() as MarkdownBlock.Table
        assertEquals(MarkdownParser.MAX_TABLE_ROWS, table.rows.size)
        assertEquals(50, table.truncatedRows)
    }

    @Test
    fun `parseInlines handles uppercase HTTPS auto-link and URLs containing s and k without truncation`() {
        val inlines =
            MarkdownParser.parseInlines(
                "访问 HTTPS://EXAMPLE.COM/tasks/keep 与 http://topic-api-zzc-branx-master.devx.zuzuche.net/social-post-activity/can-join-by-order-info；https://m-book-branx-gjzzc20152.devx.zuzuche.net/ 与 **包含 ``a`b`` 加粗**",
            )
        val urls = inlines.filterIsInstance<MarkdownInline.Link>().map { it.url }
        assertEquals(
            listOf(
                "HTTPS://EXAMPLE.COM/tasks/keep",
                "http://topic-api-zzc-branx-master.devx.zuzuche.net/social-post-activity/can-join-by-order-info",
                "https://m-book-branx-gjzzc20152.devx.zuzuche.net/",
            ),
            urls,
        )
        val bold = inlines.filterIsInstance<MarkdownInline.Bold>().single()
        assertTrue(bold.children.any { it is MarkdownInline.Code && it.code == "a`b" })
    }

    @Test
    fun `sanitizeHttpUrl blocks dangerous schemes and utf8ByteLength matches exact UTF-8 byte count`() {
        assertNull(sanitizeHttpUrl("intent://scan/#Intent;end"))
        assertNull(sanitizeHttpUrl("tel:10086"))
        assertNull(sanitizeHttpUrl("content://settings/system"))
        assertEquals("https://example.com/ok", sanitizeHttpUrl("https://example.com/ok"))

        val samples = listOf("", "ascii-123", "中文测试", "混合⚠️🚀🎉test")
        for (s in samples) {
            assertEquals(s.toByteArray(Charsets.UTF_8).size, utf8ByteLength(s))
        }
    }

    @Test
    fun `extractUrls caps extracted count on link-heavy text`() {
        val text = (1..80).joinToString(" ") { "https://example.com/item/$it" }
        assertEquals(50, extractUrls(text).size)
    }
}
