package info.loveyu.mfca.tools

import info.loveyu.mfca.util.network.CellTowerInfo
import org.json.JSONArray

/** 剪贴板导出格式项。 */
internal data class ToolExportFormat(
    val id: String,
    val label: String,
    val description: String,
    val buildContent: () -> String,
)

/** 实用工具统一剪贴板导出格式化器：按工具类型生成多格式文本，尊重当前筛选视图。 */
internal object ToolExportFormatter {

    // ── Wi-Fi ──

    fun buildWifiExports(
        result: WifiScanResult,
        filteredItems: List<WifiScanItem>,
        groups: List<WifiScanGroup>,
        groupMode: String,
    ): List<ToolExportFormat> {
        val countHint = "${filteredItems.size} 条热点"
        val formats = mutableListOf<ToolExportFormat>()

        formats +=
            ToolExportFormat(
                id = "wifi_text",
                label = "纯文本清单",
                description = "每行一条可读摘要（$countHint）",
                buildContent = {
                    filteredItems.joinToString("\n") { item ->
                        val name = item.ssid ?: "<隐藏网络>"
                        val ch = item.channel?.let { "CH$it" } ?: "${item.frequencyMhz}MHz"
                        val conn = if (item.connected) " [已连接]" else ""
                        "$name$conn | ${item.bssid} | ${item.levelDbm} dBm | ${item.band} $ch | ${item.security}"
                    }
                },
            )

        if (groups.isNotEmpty() && groupMode != "flat") {
            val modeName = if (groupMode == "radio") "按路由器" else "按 SSID"
            formats +=
                ToolExportFormat(
                    id = "wifi_grouped",
                    label = "分组汇总（$modeName）",
                    description = "${groups.size} 组聚合视图，含各频段 BSSID",
                    buildContent = {
                        groups.joinToString("\n") { g ->
                            val details =
                                g.items.joinToString(", ") { sub ->
                                    val prefix =
                                        if (groupMode == "radio" && !sub.ssid.isNullOrBlank()) "${sub.ssid}@" else ""
                                    "$prefix${sub.bssid}(${sub.levelDbm}dBm,${sub.band})"
                                }
                            val multi = if (g.items.size > 1) " ×${g.items.size}" else ""
                            "${g.title}$multi: $details"
                        }
                    },
                )
        }

        formats +=
            ToolExportFormat(
                id = "wifi_markdown",
                label = "Markdown 表格",
                description = "适合粘贴至文档、工单或 AI 对话（$countHint）",
                buildContent = {
                    buildString {
                        appendLine("| SSID | BSSID | 信号 | 频段/信道 | 加密 | 已连接 |")
                        appendLine("| --- | --- | --- | --- | --- | --- |")
                        filteredItems.forEach { item ->
                            val ch = item.channel?.let { "CH$it" } ?: "${item.frequencyMhz}MHz"
                            append("| ${md(item.ssid ?: "<隐藏网络>")} ")
                            append("| `${item.bssid}` ")
                            append("| ${item.levelDbm} dBm ")
                            append("| ${item.band} $ch ")
                            append("| ${md(item.security)} ")
                            appendLine("| ${if (item.connected) "是" else ""} |")
                        }
                    }.trimEnd()
                },
            )

        formats +=
            ToolExportFormat(
                id = "wifi_csv",
                label = "CSV 表格",
                description = "逗号分隔，可直接导入 Excel 或脚本处理（$countHint）",
                buildContent = {
                    buildString {
                        appendLine("ssid,bssid,levelDbm,band,channel,frequencyMhz,security,connected")
                        filteredItems.forEach { item ->
                            appendLine(
                                listOf(
                                    csv(item.ssid.orEmpty()),
                                    csv(item.bssid),
                                    item.levelDbm.toString(),
                                    csv(item.band),
                                    item.channel?.toString().orEmpty(),
                                    item.frequencyMhz.toString(),
                                    csv(item.security),
                                    item.connected.toString(),
                                ).joinToString(","),
                            )
                        }
                    }.trimEnd()
                },
            )

        formats +=
            ToolExportFormat(
                id = "wifi_json",
                label = "JSON（结构化）",
                description = "含扫描元数据与当前 $countHint",
                buildContent = {
                    val obj = result.toJson()
                    if (filteredItems.size != result.items.size) {
                        obj.put("filteredCount", filteredItems.size)
                        obj.put("items", JSONArray().apply { filteredItems.forEach { put(it.toJson()) } })
                    }
                    obj.toString(2)
                },
            )

        val uniqueSsids = filteredItems.mapNotNull { it.ssid?.takeIf { s -> s.isNotBlank() } }.distinct()
        formats +=
            ToolExportFormat(
                id = "wifi_ssids",
                label = "仅 SSID 列表",
                description = "去重后每行一个名称（${uniqueSsids.size} 个）",
                buildContent = { uniqueSsids.joinToString("\n") },
            )

        formats +=
            ToolExportFormat(
                id = "wifi_bssids",
                label = "仅 BSSID 列表",
                description = "每行一个 MAC，适合写入规则条件（$countHint）",
                buildContent = { filteredItems.joinToString("\n") { it.bssid } },
            )

        return formats
    }

    // ── Bluetooth ──

    fun buildBluetoothExports(
        snapshot: BluetoothScanSnapshot,
        filteredDiscovered: List<BluetoothDeviceItem>,
        filteredBonded: List<BluetoothDeviceItem>,
    ): List<ToolExportFormat> {
        val sections =
            listOf(
                "已连接" to snapshot.connectedDevices,
                "主动发现" to filteredDiscovered,
                "已配对" to filteredBonded,
            ).filter { it.second.isNotEmpty() }
        val total = sections.sumOf { it.second.size }
        val uniqueMacs = sections.flatMap { it.second }.map { it.address }.distinct()

        return listOf(
            ToolExportFormat(
                id = "bt_text",
                label = "纯文本清单",
                description = "按分类输出可读设备列表（共 $total 条）",
                buildContent = {
                    sections.joinToString("\n\n") { (title, list) ->
                        buildString {
                            appendLine("[$title (${list.size})]")
                            list.forEach { d ->
                                val rssi = d.rssi?.let { "$it dBm" } ?: "-"
                                appendLine("${d.name ?: "<未命名设备>"} | ${d.address} | $rssi | ${d.type} | ${d.source}")
                            }
                        }.trimEnd()
                    }
                },
            ),
            ToolExportFormat(
                id = "bt_markdown",
                label = "Markdown 表格",
                description = "含分类、名称、MAC、信号与来源（共 $total 条）",
                buildContent = {
                    buildString {
                        appendLine("| 分类 | 设备名称 | MAC 地址 | 信号 | 类型 | 来源 |")
                        appendLine("| --- | --- | --- | --- | --- | --- |")
                        sections.forEach { (sec, list) ->
                            list.forEach { d ->
                                val rssi = d.rssi?.let { "$it dBm" } ?: "-"
                                appendLine(
                                    "| $sec | ${md(d.name ?: "<未命名设备>")} | `${d.address}` | $rssi | ${d.type} | ${d.source} |",
                                )
                            }
                        }
                    }.trimEnd()
                },
            ),
            ToolExportFormat(
                id = "bt_csv",
                label = "CSV 表格",
                description = "逗号分隔，适合表格软件或脚本（共 $total 条）",
                buildContent = {
                    buildString {
                        appendLine("section,name,address,rssi,type,source,connected,bonded")
                        sections.forEach { (sec, list) ->
                            list.forEach { d ->
                                appendLine(
                                    listOf(
                                        csv(sec),
                                        csv(d.name.orEmpty()),
                                        csv(d.address),
                                        d.rssi?.toString().orEmpty(),
                                        csv(d.type),
                                        csv(d.source),
                                        d.connected.toString(),
                                        d.bonded.toString(),
                                    ).joinToString(","),
                                )
                            }
                        }
                    }.trimEnd()
                },
            ),
            ToolExportFormat(
                id = "bt_json",
                label = "JSON（完整快照）",
                description = "完整蓝牙状态与全部原始设备 JSON",
                buildContent = { snapshot.toJson().toString(2) },
            ),
            ToolExportFormat(
                id = "bt_macs",
                label = "仅 MAC 地址列表",
                description = "去重后每行一个地址（${uniqueMacs.size} 个）",
                buildContent = { uniqueMacs.joinToString("\n") },
            ),
        )
    }

    // ── Cell Tower ──

    fun buildCellExports(result: CellScanResult): List<ToolExportFormat> {
        val items = result.items
        val countHint = "${items.size} 个基站"
        return listOf(
            ToolExportFormat(
                id = "cell_text",
                label = "纯文本清单",
                description = "主/邻区制式、ID、信号与物理参数（$countHint）",
                buildContent = { items.joinToString("\n") { formatCellLine(it) } },
            ),
            ToolExportFormat(
                id = "cell_compact",
                label = "紧凑格式（id:dbm）",
                description = "每行一条，兼容 Automate / 规则快速比对（$countHint）",
                buildContent = { items.joinToString("\n") { "${it.id}:${it.dbm ?: ""}" } },
            ),
            ToolExportFormat(
                id = "cell_ids",
                label = "仅基站 ID 列表",
                description = "每行一个标准基站 ID（$countHint）",
                buildContent = { items.joinToString("\n") { it.id } },
            ),
            ToolExportFormat(
                id = "cell_markdown",
                label = "Markdown 表格",
                description = "含角色、制式、CI/TAC/PCI 与运营商（$countHint）",
                buildContent = {
                    buildString {
                        appendLine("| 角色 | 制式 | 基站 ID | 信号 | CI | TAC/LAC | PCI | 运营商 |")
                        appendLine("| --- | --- | --- | --- | --- | --- | --- | --- |")
                        items.forEach { c ->
                            val role = if (c.registered) "主小区" else "邻区"
                            val dbm = c.dbm?.let { "$it dBm" } ?: "-"
                            val plmn =
                                if (!c.mcc.isNullOrBlank() && !c.mnc.isNullOrBlank()) "${c.mcc}-${c.mnc}" else ""
                            val op = listOfNotNull(c.operatorName, plmn.takeIf { it.isNotEmpty() }).joinToString(" ")
                            appendLine(
                                "| $role | ${c.type} | `${c.id}` | $dbm | ${c.cellId.takeIf { it > 0L } ?: "-"} | ${c.tacOrLac ?: "-"} | ${c.pciOrPsc ?: "-"} | ${md(op.ifEmpty { "-" })} |",
                            )
                        }
                    }.trimEnd()
                },
            ),
            ToolExportFormat(
                id = "cell_csv",
                label = "CSV 表格",
                description = "逗号分隔，含完整基站字段（$countHint）",
                buildContent = {
                    buildString {
                        appendLine("role,type,id,dbm,cellId,tacOrLac,pciOrPsc,mcc,mnc,operatorName")
                        items.forEach { c ->
                            appendLine(
                                listOf(
                                    if (c.registered) "registered" else "neighbor",
                                    csv(c.type),
                                    csv(c.id),
                                    c.dbm?.toString().orEmpty(),
                                    c.cellId.toString(),
                                    c.tacOrLac?.toString().orEmpty(),
                                    c.pciOrPsc?.toString().orEmpty(),
                                    csv(c.mcc.orEmpty()),
                                    csv(c.mnc.orEmpty()),
                                    csv(c.operatorName.orEmpty()),
                                ).joinToString(","),
                            )
                        }
                    }.trimEnd()
                },
            ),
            ToolExportFormat(
                id = "cell_json",
                label = "JSON（完整快照）",
                description = "完整基站扫描 JSON",
                buildContent = { result.toJson().toString(2) },
            ),
        )
    }

    // ── App Runtime Check ──

    fun buildAppCheckExports(
        runResult: AppCheckRunResult,
        visibleOngoing: List<OngoingAppItem>,
    ): List<ToolExportFormat> {
        val results = runResult.results
        val packages =
            buildList {
                results.mapNotNullTo(this) { it.target.packageName.takeIf { p -> p.isNotBlank() } }
                visibleOngoing.mapTo(this) { it.packageName }
            }.distinct()

        return listOf(
            ToolExportFormat(
                id = "app_text",
                label = "纯文本报告",
                description = "检查项结果（${results.size}）+ 常驻应用（${visibleOngoing.size}）",
                buildContent = {
                    buildString {
                        if (results.isNotEmpty()) {
                            appendLine("[检查清单 (${results.size})]")
                            results.forEach { r ->
                                val pkg = r.target.packageName.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
                                appendLine("- [${statusLabel(r.status)}] ${r.target.name}$pkg: ${r.summary}")
                            }
                        }
                        if (visibleOngoing.isNotEmpty()) {
                            if (isNotEmpty()) appendLine()
                            appendLine("[常驻通知应用 (${visibleOngoing.size})]")
                            visibleOngoing.forEach { app ->
                                val titles = app.titles.takeIf { it.isNotEmpty() }?.joinToString(" | ").orEmpty()
                                val suffix = if (titles.isNotEmpty()) " | $titles" else ""
                                appendLine("- ${app.appName} (${app.packageName}) ×${app.ongoingCount}$suffix")
                            }
                        }
                    }.trimEnd()
                },
            ),
            ToolExportFormat(
                id = "app_markdown",
                label = "Markdown 表格",
                description = "检查清单与常驻应用双表格式",
                buildContent = {
                    buildString {
                        if (results.isNotEmpty()) {
                            appendLine("### 检查清单")
                            appendLine("| 检查项 | 包名 | 状态 | 结论 |")
                            appendLine("| --- | --- | --- | --- |")
                            results.forEach { r ->
                                appendLine(
                                    "| ${md(r.target.name)} | `${r.target.packageName.ifEmpty { "-" }}` | ${statusLabel(r.status)} | ${md(r.summary)} |",
                                )
                            }
                        }
                        if (visibleOngoing.isNotEmpty()) {
                            if (isNotEmpty()) appendLine()
                            appendLine("### 常驻通知应用")
                            appendLine("| 应用 | 包名 | 常驻数 | 通知摘要 |")
                            appendLine("| --- | --- | --- | --- |")
                            visibleOngoing.forEach { app ->
                                appendLine(
                                    "| ${md(app.appName)} | `${app.packageName}` | ${app.ongoingCount} | ${md(app.titles.joinToString(" / ").ifEmpty { "-" })} |",
                                )
                            }
                        }
                    }.trimEnd()
                },
            ),
            ToolExportFormat(
                id = "app_csv",
                label = "CSV 表格",
                description = "检查项与常驻应用合并表格（共 ${results.size + visibleOngoing.size} 行）",
                buildContent = {
                    buildString {
                        appendLine("kind,name,packageName,status,ongoingCount,summary")
                        results.forEach { r ->
                            appendLine(
                                listOf(
                                    "check",
                                    csv(r.target.name),
                                    csv(r.target.packageName),
                                    csv(r.status),
                                    r.ongoingNotificationCount.toString(),
                                    csv(r.summary),
                                ).joinToString(","),
                            )
                        }
                        visibleOngoing.forEach { app ->
                            appendLine(
                                listOf(
                                    if (app.systemApp) "ongoing_system" else "ongoing_user",
                                    csv(app.appName),
                                    csv(app.packageName),
                                    "ongoing",
                                    app.ongoingCount.toString(),
                                    csv(app.titles.joinToString(" | ")),
                                ).joinToString(","),
                            )
                        }
                    }.trimEnd()
                },
            ),
            ToolExportFormat(
                id = "app_json",
                label = "JSON（完整报告）",
                description = "完整探针结果与常驻应用 JSON",
                buildContent = { runResult.toJson().toString(2) },
            ),
            ToolExportFormat(
                id = "app_packages",
                label = "仅包名列表",
                description = "去重后每行一个 packageName（${packages.size} 个）",
                buildContent = { packages.joinToString("\n") },
            ),
            ToolExportFormat(
                id = "app_monitor_yaml",
                label = "主配置 appMonitor YAML",
                description = "转为可直接粘贴到主配置的后台监控片段（${results.size} 项）",
                buildContent = { AppCheckTargetStore.buildAppMonitorYamlSnippet(results.map { it.target }) },
            ),
        )
    }

    // ── helpers ──

    private fun formatCellLine(c: CellTowerInfo): String {
        val role = if (c.registered) "[主]" else "[邻]"
        val dbm = c.dbm?.let { "$it dBm" } ?: "? dBm"
        val extras =
            buildList {
                if (c.cellId > 0L) add("CI=${c.cellId}")
                c.tacOrLac?.let { add("TAC=$it") }
                c.pciOrPsc?.let { add("PCI=$it") }
                val plmn = if (!c.mcc.isNullOrBlank() && !c.mnc.isNullOrBlank()) "${c.mcc}-${c.mnc}" else null
                val op = listOfNotNull(c.operatorName, plmn?.let { "($it)" }).joinToString(" ")
                if (op.isNotEmpty()) add(op)
            }.joinToString(" ")
        return "$role ${c.type} ${c.id} | $dbm" + if (extras.isNotEmpty()) " | $extras" else ""
    }

    private fun statusLabel(status: String): String =
        when (status) {
            "healthy" -> "正常"
            "warning" -> "告警"
            else -> "异常"
        }

    private fun csv(value: String): String {
        val cleaned = value.replace("\r", " ").replace("\n", " ")
        return if (cleaned.contains(',') || cleaned.contains('"')) {
            "\"${cleaned.replace("\"", "\"\"")}\""
        } else {
            cleaned
        }
    }

    private fun md(value: String): String =
        value.replace("\r", " ").replace("\n", " ").replace("|", "\\|")
}
