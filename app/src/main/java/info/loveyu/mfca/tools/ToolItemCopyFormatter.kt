package info.loveyu.mfca.tools

import info.loveyu.mfca.util.network.CellTowerInfo
import org.json.JSONArray

/** 单条扫描项/检查项的剪贴板多格式复制构建器（复用 ToolExportFormat 与底部选择面板）。 */
internal object ToolItemCopyFormatter {

    fun buildWifiItemCopies(item: WifiScanItem): List<ToolExportFormat> {
        val name = item.ssid?.takeIf { it.isNotBlank() }
        val ch = item.channel?.let { "CH$it" } ?: "${item.frequencyMhz}MHz"
        val conn = if (item.connected) " [已连接]" else ""
        val summary = "${name ?: "<隐藏网络>"}$conn | ${item.bssid} | ${item.levelDbm} dBm | ${item.band} $ch | ${item.security}"

        return buildList {
            add(ToolExportFormat("wifi_item_bssid", "复制 BSSID", item.bssid) { item.bssid })
            if (name != null) {
                add(ToolExportFormat("wifi_item_ssid", "复制 SSID", name) { name })
                add(ToolExportFormat("wifi_item_pair", "复制 SSID + BSSID", "$name (${item.bssid})") { "$name (${item.bssid})" })
            }
            add(ToolExportFormat("wifi_item_text", "复制完整文本", summary) { summary })
            add(ToolExportFormat("wifi_item_json", "复制 JSON", "完整热点 JSON 字段") { item.toJson().toString(2) })
        }
    }

    fun buildWifiGroupCopies(group: WifiScanGroup, groupMode: String): List<ToolExportFormat> {
        if (group.items.size <= 1) {
            return group.items.firstOrNull()?.let { buildWifiItemCopies(it) }.orEmpty()
        }
        val bssids = group.items.joinToString("\n") { it.bssid }
        val ssids = group.items.mapNotNull { it.ssid?.takeIf { s -> s.isNotBlank() } }.distinct()
        val summary =
            buildString {
                append("${group.title} ×${group.items.size}: ")
                append(
                    group.items.joinToString(", ") { sub ->
                        val prefix = if (groupMode == "radio" && !sub.ssid.isNullOrBlank()) "${sub.ssid}@" else ""
                        "$prefix${sub.bssid}(${sub.levelDbm}dBm,${sub.band})"
                    },
                )
            }

        return buildList {
            add(ToolExportFormat("wifi_grp_bssids", "复制全部 BSSID", "共 ${group.items.size} 条，每行一个") { bssids })
            if (ssids.isNotEmpty()) {
                add(
                    ToolExportFormat(
                        "wifi_grp_ssids",
                        if (ssids.size == 1) "复制 SSID" else "复制全部 SSID",
                        ssids.joinToString(" / "),
                    ) { ssids.joinToString("\n") },
                )
            }
            add(ToolExportFormat("wifi_grp_text", "复制分组汇总文本", summary) { summary })
            add(
                ToolExportFormat("wifi_grp_json", "复制该组 JSON", "${group.items.size} 条热点 JSON 数组") {
                    JSONArray().apply { group.items.forEach { put(it.toJson()) } }.toString(2)
                },
            )
        }
    }

    fun buildBluetoothItemCopies(dev: BluetoothDeviceItem): List<ToolExportFormat> {
        val name = dev.name?.takeIf { it.isNotBlank() }
        val rssi = dev.rssi?.let { "$it dBm" } ?: "-"
        val summary = "${name ?: "<未命名设备>"} | ${dev.address} | $rssi | ${dev.type} | ${dev.source}"

        return buildList {
            add(ToolExportFormat("bt_item_mac", "复制 MAC 地址", dev.address) { dev.address })
            if (name != null) {
                add(ToolExportFormat("bt_item_name", "复制设备名称", name) { name })
                add(ToolExportFormat("bt_item_pair", "复制名称 + MAC", "$name (${dev.address})") { "$name (${dev.address})" })
            }
            add(ToolExportFormat("bt_item_text", "复制完整文本", summary) { summary })
            add(ToolExportFormat("bt_item_json", "复制 JSON", "完整蓝牙设备 JSON") { dev.toJson().toString(2) })
        }
    }

    fun buildCellItemCopies(tower: CellTowerInfo): List<ToolExportFormat> {
        val compact = "${tower.id}:${tower.dbm ?: ""}"
        val role = if (tower.registered) "[主]" else "[邻]"
        val dbm = tower.dbm?.let { "$it dBm" } ?: "? dBm"
        val extras =
            buildList {
                if (tower.cellId > 0L) add("CI=${tower.cellId}")
                tower.tacOrLac?.let { add("TAC=$it") }
                tower.pciOrPsc?.let { add("PCI=$it") }
                val plmn = if (!tower.mcc.isNullOrBlank() && !tower.mnc.isNullOrBlank()) "${tower.mcc}-${tower.mnc}" else null
                val op = listOfNotNull(tower.operatorName, plmn?.let { "($it)" }).joinToString(" ")
                if (op.isNotEmpty()) add(op)
            }.joinToString(" ")
        val summary = "$role ${tower.type} ${tower.id} | $dbm" + if (extras.isNotEmpty()) " | $extras" else ""

        return buildList {
            add(ToolExportFormat("cell_item_id", "复制基站 ID", tower.id) { tower.id })
            add(ToolExportFormat("cell_item_compact", "复制紧凑格式（id:dbm）", compact) { compact })
            if (tower.cellId > 0L) {
                add(ToolExportFormat("cell_item_ci", "复制 Cell ID 数字", tower.cellId.toString()) { tower.cellId.toString() })
            }
            add(ToolExportFormat("cell_item_text", "复制完整文本", summary) { summary })
            add(ToolExportFormat("cell_item_json", "复制 JSON", "完整基站信息 JSON") { cellTowerToJson(tower).toString(2) })
        }
    }

    fun buildAppCheckResultCopies(item: AppCheckTargetResult): List<ToolExportFormat> {
        val pkg = item.target.packageName.trim()
        val statusText =
            when (item.status) {
                "healthy" -> "正常"
                "warning" -> "告警"
                else -> "异常"
            }
        val summary = "[$statusText] ${item.target.name}" + (if (pkg.isNotEmpty()) " ($pkg)" else "") + ": ${item.summary}"

        return buildList {
            if (pkg.isNotEmpty()) {
                add(ToolExportFormat("app_res_pkg", "复制包名", pkg) { pkg })
            }
            add(ToolExportFormat("app_res_summary", "复制状态结论", summary) { summary })
            item.resolvedFilePath?.takeIf { it.isNotBlank() }?.let { path ->
                add(ToolExportFormat("app_res_file", "复制文件路径", path) { path })
            }
            if (item.target.tcpPort > 0) {
                val addr = "${item.target.tcpHost.ifBlank { "127.0.0.1" }}:${item.target.tcpPort}"
                add(ToolExportFormat("app_res_tcp", "复制 TCP 地址", addr) { addr })
            }
            if (item.notificationTitles.isNotEmpty()) {
                val titles = item.notificationTitles.joinToString("\n")
                add(
                    ToolExportFormat(
                        "app_res_notif",
                        "复制通知内容",
                        item.notificationTitles.joinToString(" | "),
                    ) { titles },
                )
            }
            add(ToolExportFormat("app_res_json", "复制 JSON", "完整检查结果 JSON") { item.toJson().toString(2) })
        }
    }

    fun buildOngoingAppCopies(app: OngoingAppItem): List<ToolExportFormat> {
        val pair = "${app.appName} (${app.packageName})"
        return buildList {
            add(ToolExportFormat("ongoing_pkg", "复制包名", app.packageName) { app.packageName })
            add(ToolExportFormat("ongoing_name", "复制应用名称", app.appName) { app.appName })
            add(ToolExportFormat("ongoing_pair", "复制名称 + 包名", pair) { pair })
            if (app.titles.isNotEmpty()) {
                add(
                    ToolExportFormat(
                        "ongoing_notif",
                        "复制通知摘要",
                        app.titles.joinToString(" | "),
                    ) { app.titles.joinToString("\n") },
                )
            }
            add(ToolExportFormat("ongoing_json", "复制 JSON", "完整常驻应用 JSON") { app.toJson().toString(2) })
        }
    }
}
