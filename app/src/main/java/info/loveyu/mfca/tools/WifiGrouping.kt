package info.loveyu.mfca.tools

/** Wi-Fi 聚合分组（支持按 SSID 聚合与按物理路由器 MAC 族聚合）。 */
internal data class WifiScanGroup(
    val key: String,
    val title: String,
    val subtitle: String,
    val bestLevelDbm: Int,
    val connected: Boolean,
    val bands: List<String>,
    val securities: List<String>,
    val items: List<WifiScanItem>,
)

/** Wi-Fi 聚合辅助工具：消除企业多 AP 同 SSID 或单路由器多虚拟 SSID 刷屏。 */
internal object WifiGrouping {

    /** 按 SSID 聚合（同 SSID 多 BSSID / 双频合一合并为一组）。 */
    fun groupBySsid(items: List<WifiScanItem>): List<WifiScanGroup> {
        val buckets = linkedMapOf<String, MutableList<WifiScanItem>>()
        for (item in items) {
            val key = item.ssid?.takeIf { it.isNotBlank() } ?: "<隐藏网络>"
            buckets.getOrPut(key) { mutableListOf() }.add(item)
        }
        return buckets.entries
            .map { (ssid, list) ->
                val sorted = sortItems(list)
                val best = sorted.first()
                WifiScanGroup(
                    key = "ssid:$ssid",
                    title = ssid,
                    subtitle = if (sorted.size > 1) "${sorted.size} 个 AP · 最强 ${best.bssid}" else best.bssid,
                    bestLevelDbm = best.levelDbm,
                    connected = sorted.any { it.connected },
                    bands = sorted.map { it.band }.distinct(),
                    securities = sorted.map { it.security }.distinct(),
                    items = sorted,
                )
            }
            .sortedWith(
                compareByDescending<WifiScanGroup> { it.connected }
                    .thenByDescending { it.bestLevelDbm }
                    .thenBy { it.title },
            )
    }

    /**
     * 按物理路由器（MAC 族）聚合：
     * - 本地管理位首字节递增、后 5 字节相同（常见 OpenWrt 多虚拟 SSID，如 `*:da:1d:33:07:7b`）
     * - 前 5 字节相同且末字节高 4 位相同（常见双频/多 VAP 路由器，如 `90:fb:5d:9d:cb:96/97`）
     */
    fun groupByRadio(items: List<WifiScanItem>): List<WifiScanGroup> {
        val buckets = linkedMapOf<String, MutableList<WifiScanItem>>()
        for (item in items) {
            val key = computeRadioClusterKey(item.bssid)
            buckets.getOrPut(key) { mutableListOf() }.add(item)
        }
        return buckets.entries
            .map { (clusterKey, list) ->
                val sorted = sortItems(list)
                val best = sorted.first()
                val distinctSsids = sorted.map { it.ssid ?: "<隐藏网络>" }.distinct()
                val title =
                    when {
                        distinctSsids.size == 1 -> distinctSsids.first()
                        distinctSsids.size <= 3 -> distinctSsids.joinToString(" / ")
                        else -> "${distinctSsids.take(2).joinToString(" / ")} 等 ${distinctSsids.size} 个 SSID"
                    }
                WifiScanGroup(
                    key = "radio:$clusterKey",
                    title = title,
                    subtitle = "MAC族 $clusterKey · ${sorted.size} 个射频",
                    bestLevelDbm = best.levelDbm,
                    connected = sorted.any { it.connected },
                    bands = sorted.map { it.band }.distinct(),
                    securities = sorted.map { it.security }.distinct(),
                    items = sorted,
                )
            }
            .sortedWith(
                compareByDescending<WifiScanGroup> { it.connected }
                    .thenByDescending { it.bestLevelDbm }
                    .thenBy { it.title },
            )
    }

    internal fun computeRadioClusterKey(bssid: String): String {
        val parts = bssid.lowercase().split(":")
        if (parts.size != 6) return bssid.lowercase()
        val b0 = parts[0].toIntOrNull(16) ?: return bssid.lowercase()
        val b5 = parts[5].toIntOrNull(16) ?: return bssid.lowercase()
        // 本地管理 MAC（bit 1 置位）在 OpenWrt 等设备上常以后 5 字节固定、首字节递增区分多虚拟 SSID
        val isLocallyAdministered = (b0 and 0x02) != 0
        return if (isLocallyAdministered) {
            "xx:${parts.drop(1).joinToString(":")}"
        } else {
            val highNibble = (b5 ushr 4).toString(16)
            "${parts.take(5).joinToString(":")}:${highNibble}x"
        }
    }

    private fun sortItems(items: List<WifiScanItem>): List<WifiScanItem> =
        items.sortedWith(
            compareByDescending<WifiScanItem> { it.connected }
                .thenByDescending { it.levelDbm }
                .thenBy { it.bssid },
        )
}
