package info.loveyu.mfca.tools

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import info.loveyu.mfca.util.network.NetworkChecker
import org.json.JSONArray
import org.json.JSONObject

/** 单条 Wi-Fi 扫描结果项。 */
internal data class WifiScanItem(
    val ssid: String?,
    val bssid: String,
    val levelDbm: Int,
    val frequencyMhz: Int,
    val channel: Int?,
    val band: String,
    val security: String,
    val capabilities: String,
    val connected: Boolean,
    val seenAtMs: Long?,
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("ssid", ssid ?: JSONObject.NULL)
            put("bssid", bssid)
            put("levelDbm", levelDbm)
            put("frequencyMhz", frequencyMhz)
            put("channel", channel ?: JSONObject.NULL)
            put("band", band)
            put("security", security)
            put("capabilities", capabilities)
            put("connected", connected)
            put("seenAtMs", seenAtMs ?: JSONObject.NULL)
        }
}

/** Wi-Fi 扫描完整响应快照。 */
internal data class WifiScanResult(
    val wifiEnabled: Boolean,
    val locationPermissionGranted: Boolean,
    val nearbyWifiPermissionGranted: Boolean,
    val locationServiceEnabled: Boolean,
    val activeScanTriggered: Boolean,
    val scannedAtMs: Long,
    val latestSeenAtMs: Long?,
    val connectedSsid: String?,
    val connectedBssid: String?,
    val items: List<WifiScanItem>,
    val note: String?,
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("wifiEnabled", wifiEnabled)
            put("locationPermissionGranted", locationPermissionGranted)
            put("nearbyWifiPermissionGranted", nearbyWifiPermissionGranted)
            put("locationServiceEnabled", locationServiceEnabled)
            put("activeScanTriggered", activeScanTriggered)
            put("scannedAtMs", scannedAtMs)
            put("latestSeenAtMs", latestSeenAtMs ?: JSONObject.NULL)
            put("connectedSsid", connectedSsid ?: JSONObject.NULL)
            put("connectedBssid", connectedBssid ?: JSONObject.NULL)
            put("count", items.size)
            put("items", JSONArray().apply { items.forEach { put(it.toJson()) } })
            put("note", note ?: JSONObject.NULL)
        }
}

/** Wi-Fi 扫描工具：统一供 App 实用工具页与远程调试 API 调用。 */
internal object WifiScanTool {

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun scan(context: Context, triggerActiveScan: Boolean = true): WifiScanResult {
        val appCtx = context.applicationContext
        val nowMs = System.currentTimeMillis()
        val wm = appCtx.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lm = appCtx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        val wifiEnabled = wm?.isWifiEnabled == true
        val locPerm = hasPermission(appCtx, Manifest.permission.ACCESS_FINE_LOCATION)
        val nearbyPerm = hasPermission(appCtx, Manifest.permission.NEARBY_WIFI_DEVICES)
        val locEnabled = runCatching { lm?.isLocationEnabled == true }.getOrDefault(false)

        val netSnap = NetworkChecker.getCurrentSnapshot(appCtx, forceRefresh = triggerActiveScan)
        val connectedSsid = netSnap.ssid?.takeIf { it.isNotBlank() }
        val connectedBssid = netSnap.bssid?.takeIf { it.isNotBlank() }

        var activeTriggered = false
        var note: String? = null
        val items = mutableListOf<WifiScanItem>()

        if (!wifiEnabled) {
            note = "系统 Wi-Fi 未开启"
        } else if (!locPerm) {
            note = "缺少精确位置权限（ACCESS_FINE_LOCATION），无法读取周边 Wi-Fi 列表"
        } else {
            val wifiManager = wm!!
            if (!locEnabled) {
                note = "系统定位总开关未开启，扫描结果可能为空或陈旧"
            }
            if (triggerActiveScan && hasPermission(appCtx, Manifest.permission.CHANGE_WIFI_STATE)) {
                activeTriggered = runCatching { wifiManager.startScan() }.getOrDefault(false)
                if (!activeTriggered && note == null) {
                    note = "系统节流限制了主动扫描（前台 2 分钟最多 4 次），当前返回系统缓存结果"
                }
            }
            val rawResults = runCatching { wifiManager.scanResults }.getOrNull().orEmpty()
            val elapsedMs = SystemClock.elapsedRealtime()
            val dedup = linkedMapOf<String, WifiScanItem>()
            for (result in rawResults) {
                val item = mapScanResult(result, connectedBssid, nowMs, elapsedMs) ?: continue
                val existing = dedup[item.bssid]
                if (existing == null || item.levelDbm > existing.levelDbm) {
                    dedup[item.bssid] = item
                }
            }
            items.addAll(
                dedup.values.sortedWith(
                    compareByDescending<WifiScanItem> { it.connected }
                        .thenByDescending { it.levelDbm }
                        .thenBy { it.ssid ?: "" },
                ),
            )
        }

        return WifiScanResult(
            wifiEnabled = wifiEnabled,
            locationPermissionGranted = locPerm,
            nearbyWifiPermissionGranted = nearbyPerm,
            locationServiceEnabled = locEnabled,
            activeScanTriggered = activeTriggered,
            scannedAtMs = nowMs,
            latestSeenAtMs = items.mapNotNull { it.seenAtMs }.maxOrNull(),
            connectedSsid = connectedSsid,
            connectedBssid = connectedBssid,
            items = items,
            note = note,
        )
    }

    internal fun resolveChannel(frequencyMhz: Int): Int? =
        when {
            frequencyMhz == 2484 -> 14
            frequencyMhz in 2412..2472 && (frequencyMhz - 2407) % 5 == 0 -> (frequencyMhz - 2407) / 5
            frequencyMhz in 5180..5885 && (frequencyMhz - 5000) % 5 == 0 -> (frequencyMhz - 5000) / 5
            frequencyMhz in 5955..7115 && (frequencyMhz - 5950) % 5 == 0 -> (frequencyMhz - 5950) / 5
            else -> null
        }

    internal fun resolveBand(frequencyMhz: Int): String =
        when (frequencyMhz) {
            in 2400..2500 -> "2.4G"
            in 4900..5900 -> "5G"
            in 5925..7125 -> "6G"
            else -> if (frequencyMhz > 0) "${frequencyMhz}MHz" else "未知"
        }

    internal fun parseSecurityLabel(capabilities: String?): String {
        val upper = capabilities?.uppercase().orEmpty()
        if (upper.isBlank()) return "OPEN"
        return when {
            upper.contains("SAE") || upper.contains("WPA3") -> "WPA3"
            upper.contains("WPA2") || upper.contains("RSN") -> "WPA2"
            upper.contains("WPA") -> "WPA"
            upper.contains("WEP") -> "WEP"
            upper.contains("OWE") -> "OWE"
            else -> "OPEN"
        }
    }

    @Suppress("DEPRECATION")
    private fun mapScanResult(
        result: ScanResult,
        connectedBssid: String?,
        nowMs: Long,
        elapsedMs: Long,
    ): WifiScanItem? {
        val bssid = NetworkChecker.normalizeBssid(result.BSSID) ?: return null
        val rawSsid =
            runCatching { result.wifiSsid?.toString() }.getOrNull()
                ?: result.SSID
        val ssid = NetworkChecker.normalizeSsid(rawSsid)
        val ageMs = (elapsedMs - result.timestamp / 1000L).coerceAtLeast(0L)
        val seenAt = (nowMs - ageMs).takeIf { result.timestamp > 0L }
        val caps = result.capabilities.orEmpty()
        return WifiScanItem(
            ssid = ssid,
            bssid = bssid,
            levelDbm = result.level,
            frequencyMhz = result.frequency,
            channel = resolveChannel(result.frequency),
            band = resolveBand(result.frequency),
            security = parseSecurityLabel(caps),
            capabilities = caps,
            connected = connectedBssid != null && bssid.equals(connectedBssid, ignoreCase = true),
            seenAtMs = seenAt,
        )
    }

    private fun hasPermission(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
