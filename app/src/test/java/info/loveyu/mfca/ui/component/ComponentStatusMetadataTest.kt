package info.loveyu.mfca.ui.component

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ComponentStatusMetadataTest {

    @Test
    fun `health stats and category summaries classify four states accurately`() {
        val items =
            listOf(
                ComponentStatus("mqtt_main", "mqtt_main", ComponentType.LINK, isEnabled = true, isRunning = true),
                ComponentStatus("mqtt_bak", "mqtt_bak", ComponentType.LINK, isEnabled = false, isRunning = false, notEnabledReason = "WiFi 不匹配"),
                ComponentStatus("http_in", "http_in", ComponentType.HTTP_INPUT, isEnabled = true, isRunning = false, notEnabledReason = "等待启动"),
                ComponentStatus("rule_1", "rule_1", ComponentType.RULE, isEnabled = true, isRunning = true),
                ComponentStatus("out_1", "out_1", ComponentType.OUTPUT, isEnabled = true, isRunning = false, error = "connect refused"),
                ComponentStatus("script:portal", "portal", ComponentType.SCRIPT, isEnabled = true, isRunning = true),
            )

        val stats = computeHealthStats(items)
        assertEquals(6, stats.total)
        assertEquals(3, stats.running)
        assertEquals(1, stats.error)
        assertEquals(1, stats.degraded)
        assertEquals(1, stats.disabled)
        assertEquals(2, stats.problem)

        val categories = computeCategorySummaries(items).associateBy { it.category }
        assertEquals(2, categories[ComponentCategory.LINK]?.total)
        assertEquals(1, categories[ComponentCategory.LINK]?.running)
        assertEquals(1, categories[ComponentCategory.INPUT]?.degraded)
        assertEquals(1, categories[ComponentCategory.OUTPUT]?.error)
        assertEquals(1, categories[ComponentCategory.EXTENSION]?.running)
    }

    @Test
    fun `extractComponentSummary formats rule output plugin and script concisely`() {
        val rule =
            ComponentStatus(
                id = "r1",
                name = "r1",
                type = ComponentType.RULE,
                isEnabled = true,
                isRunning = true,
                details = "From: http_in\nSteps: 2\nOutputs: notify_out, mqtt_out",
            )
        val ruleSummary = extractComponentSummary(rule)
        assertEquals(listOf("2 步"), ruleSummary.badges)
        assertEquals("http_in → notify_out, mqtt_out", ruleSummary.primaryText)

        val plugin =
            ComponentStatus(
                id = "input_slot_0",
                name = "Input Slot 0",
                type = ComponentType.PLUGIN,
                isEnabled = true,
                isRunning = true,
                details = "Direction: Input\nSlot: 0\nCapabilities: FRONT\nBound: http_in\nCalls: 12 (pass 10)",
            )
        val pluginSummary = extractComponentSummary(plugin)
        assertEquals(listOf("Input", "FRONT"), pluginSummary.badges)
        assertEquals("绑定: http_in", pluginSummary.primaryText)
        assertEquals("调用 12 (pass 10)", pluginSummary.secondaryText)

        val script =
            ComponentStatus(
                id = "script:wsw",
                name = "wsw",
                type = ComponentType.SCRIPT,
                isEnabled = true,
                isRunning = true,
                details = "Source: config\nEvents: wifi_connected\nWiFi Groups: office\nPortal Only: true",
            )
        val scriptSummary = extractComponentSummary(script)
        assertEquals(listOf("config", "Portal"), scriptSummary.badges)
        assertEquals("事件: wifi_connected", scriptSummary.primaryText)
        assertEquals("WiFi 组: office", scriptSummary.secondaryText)

        val localCheck =
            ComponentStatus(
                id = "local_app_check",
                name = "程序状态检查",
                type = ComponentType.SYSTEM_INPUT,
                isEnabled = true,
                isRunning = true,
                details = "Type: localAppCheck\nTargets: 2/2 (GPSLogger, Syncthing-Fork)\nInterval: 300s",
            )
        val localSummary = extractComponentSummary(localCheck)
        assertEquals(listOf("localAppCheck"), localSummary.badges)
        assertEquals("目标 2/2 (GPSLogger, Syncthing-Fork)", localSummary.primaryText)
        assertEquals("巡检间隔 300s", localSummary.secondaryText)

        val syncthing =
            ComponentStatus(
                id = "syncthing_core",
                name = "Syncthing",
                type = ComponentType.PLUGIN,
                isEnabled = true,
                isRunning = true,
                details = "Type: syncthing\nMode: auto\nGUI Port: 18384\nVersion: v2.2.0",
            )
        val syncSummary = extractComponentSummary(syncthing)
        assertEquals(listOf("auto", "v2.2.0"), syncSummary.badges)
        assertEquals("GUI :18384", syncSummary.primaryText)
    }

    @Test
    fun `parseDetailSections splits kv steps network and tls blocks`() {
        val details =
            """
            From: http_in
            Steps: 1
            Outputs: out_1

            Step 1:
            Filter: title != ""
            To: out_1

            Network: WIFI (office)
            When: network=wifi ✓

            TLS Info:
              Protocol: TLSv1.3
            """.trimIndent()

        val sections = parseDetailSections(details)
        assertEquals(4, sections.size)
        assertEquals(DetailSectionKind.KV, sections[0].kind)
        assertEquals(3, sections[0].entries.size)
        assertEquals(DetailSectionKind.STEP, sections[1].kind)
        assertEquals("Step 1", sections[1].title)
        assertEquals(DetailSectionKind.NETWORK, sections[2].kind)
        assertEquals(DetailSectionKind.TLS, sections[3].kind)
    }

    @Test
    fun `findRelatedComponents resolves forward and reverse relations including plugins`() {
        val link = ComponentStatus("http_srv", "http_srv", ComponentType.LINK, true, true, details = "Type: HTTP")
        val input =
            ComponentStatus(
                id = "hook@http_srv",
                name = "hook",
                type = ComponentType.HTTP_INPUT,
                isEnabled = true,
                isRunning = true,
                details = "Shared Server: http_srv\nPaths: /hook",
            )
        val rule =
            ComponentStatus(
                id = "r_hook",
                name = "r_hook",
                type = ComponentType.RULE,
                isEnabled = true,
                isRunning = true,
                details = "From: hook\nSteps: 1\nOutputs: out_notify",
            )
        val output =
            ComponentStatus(
                id = "out_notify",
                name = "out_notify",
                type = ComponentType.OUTPUT,
                isEnabled = true,
                isRunning = true,
                details = "Type: HTTP\nQueue: retry_q",
            )
        val queue =
            ComponentStatus(
                id = "queue:retry_q",
                name = "retry_q",
                type = ComponentType.QUEUE,
                isEnabled = true,
                isRunning = true,
                details = "Type: SQLite Queue\nPending: 2 item(s)",
            )
        val plugin =
            ComponentStatus(
                id = "input_slot_0",
                name = "Input Slot 0",
                type = ComponentType.PLUGIN,
                isEnabled = true,
                isRunning = true,
                details = "Direction: Input\nSlot: 0\nBound: hook",
            )
        val all = listOf(link, input, rule, output, queue, plugin)

        val inputRelated = findRelatedComponents(input, all)
        assertTrue(inputRelated.any { it.relation == "所属服务" && it.item.key == link.key })
        assertTrue(inputRelated.any { it.relation == "关联规则" && it.item.key == rule.key })
        assertTrue(inputRelated.any { it.relation == "挂载插件" && it.item.key == plugin.key })

        val ruleRelated = findRelatedComponents(rule, all)
        assertTrue(ruleRelated.any { it.relation == "输入源" && it.item.key == input.key })
        assertTrue(ruleRelated.any { it.relation == "下游输出" && it.item.key == output.key })

        val queueRelated = findRelatedComponents(queue, all)
        assertTrue(queueRelated.any { it.relation == "使用此队列" && it.item.key == output.key })

        val pluginRelated = findRelatedComponents(plugin, all)
        assertTrue(pluginRelated.any { it.relation == "绑定组件" && it.item.key == input.key })
    }

    @Test
    fun `resolveBackNavigationTarget skips removed entries on reload`() {
        val history = listOf("LINK:a", "RULE:removed", "OUTPUT:gone")
        val existing = setOf("LINK:a", "OUTPUT:current")

        val (target, remaining) = resolveBackNavigationTarget(history, existing)
        assertEquals("LINK:a", target)
        assertTrue(remaining.isEmpty())

        val (noneTarget, emptyRemaining) =
            resolveBackNavigationTarget(listOf("RULE:removed"), existing)
        assertEquals(null, noneTarget)
        assertTrue(emptyRemaining.isEmpty())
    }
}
