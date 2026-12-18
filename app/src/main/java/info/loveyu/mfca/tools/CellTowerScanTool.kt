package info.loveyu.mfca.tools

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.CellIdentityGsm
import android.telephony.CellIdentityLte
import android.telephony.CellIdentityNr
import android.telephony.CellIdentityWcdma
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import info.loveyu.mfca.util.network.CellTowerInfo
import info.loveyu.mfca.util.network.CellTowerInspector
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject

/** 基站扫描完整响应快照（包含主服务小区与可见邻区）。 */
internal data class CellScanResult(
    val locationPermissionGranted: Boolean,
    val phonePermissionGranted: Boolean,
    val activeRefreshTriggered: Boolean,
    val scannedAtMs: Long,
    val operatorName: String?,
    val registeredCount: Int,
    val totalCount: Int,
    val items: List<CellTowerInfo>,
    val note: String?,
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("locationPermissionGranted", locationPermissionGranted)
            put("phonePermissionGranted", phonePermissionGranted)
            put("activeRefreshTriggered", activeRefreshTriggered)
            put("scannedAtMs", scannedAtMs)
            put("operatorName", operatorName ?: JSONObject.NULL)
            put("registeredCount", registeredCount)
            put("totalCount", totalCount)
            put("items", JSONArray().apply { items.forEach { put(cellTowerToJson(it)) } })
            put("note", note ?: JSONObject.NULL)
        }
}

/** 序列化单条基站信息（兼容调试网络接口字段，同时标注是否为主服务小区）。 */
internal fun cellTowerToJson(tower: CellTowerInfo): JSONObject =
    JSONObject().apply {
        put("type", tower.type)
        put("id", tower.id)
        put("cellId", tower.cellId)
        put("tacOrLac", tower.tacOrLac ?: JSONObject.NULL)
        put("pciOrPsc", tower.pciOrPsc ?: JSONObject.NULL)
        put("dbm", tower.dbm ?: JSONObject.NULL)
        put("operatorName", tower.operatorName ?: JSONObject.NULL)
        put("mcc", tower.mcc ?: JSONObject.NULL)
        put("mnc", tower.mnc ?: JSONObject.NULL)
        put("registered", tower.registered)
    }

/** 基站扫描工具：支持主动触发基站列表刷新并返回已注册主小区及物理邻区。 */
internal object CellTowerScanTool {

    private const val ACTIVE_REFRESH_TIMEOUT_MS = 2_500L
    private val refreshExecutor =
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "cell-scan-refresh").apply { isDaemon = true }
        }

    @SuppressLint("MissingPermission")
    fun scan(context: Context, activeRefresh: Boolean = true): CellScanResult {
        val appCtx = context.applicationContext
        val nowMs = System.currentTimeMillis()
        val locPerm = CellTowerInspector.hasLocationPermission(appCtx)
        val phonePerm =
            ContextCompat.checkSelfPermission(appCtx, Manifest.permission.READ_PHONE_STATE) ==
                PackageManager.PERMISSION_GRANTED
        val tm = appCtx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val operatorName = runCatching { tm?.networkOperatorName?.takeIf { it.isNotBlank() } }.getOrNull()

        if (!locPerm) {
            return CellScanResult(
                locationPermissionGranted = false,
                phonePermissionGranted = phonePerm,
                activeRefreshTriggered = false,
                scannedAtMs = nowMs,
                operatorName = operatorName,
                registeredCount = 0,
                totalCount = 0,
                items = emptyList(),
                note = "缺少精确位置权限（ACCESS_FINE_LOCATION），无法读取基站信息",
            )
        }
        if (tm == null) {
            return CellScanResult(
                locationPermissionGranted = true,
                phonePermissionGranted = phonePerm,
                activeRefreshTriggered = false,
                scannedAtMs = nowMs,
                operatorName = null,
                registeredCount = 0,
                totalCount = 0,
                items = emptyList(),
                note = "当前设备不支持蜂窝网络服务",
            )
        }

        var refreshed = false
        var rawCells: List<CellInfo>? = null
        var note: String? = null

        if (activeRefresh) {
            val fresh = requestFreshCellInfos(tm)
            if (fresh != null) {
                rawCells = fresh
                refreshed = true
            } else {
                note = "主动刷新基站超时或被系统限制，已回退至系统缓存列表"
            }
        }
        if (rawCells == null) {
            rawCells = runCatching { tm.allCellInfo.orEmpty() }.getOrDefault(emptyList())
        }

        val items = extractVisibleCellTowers(rawCells, operatorName)
        if (items.isEmpty() && note == null) {
            note = "未检测到可见基站（请检查 SIM 卡状态与系统定位总开关）"
        }
        return CellScanResult(
            locationPermissionGranted = true,
            phonePermissionGranted = phonePerm,
            activeRefreshTriggered = refreshed,
            scannedAtMs = nowMs,
            operatorName = operatorName,
            registeredCount = items.count { it.registered },
            totalCount = items.size,
            items = items,
            note = note,
        )
    }

    /** 提取全部可见基站（含仅广播 PCI/PSC 的未注册物理邻区）。 */
    internal fun extractVisibleCellTowers(
        cellInfos: List<CellInfo>,
        fallbackOperator: String? = null,
    ): List<CellTowerInfo> {
        val byKey = linkedMapOf<String, CellTowerInfo>()
        for (info in cellInfos) {
            val item = parseVisibleCellInfo(info, fallbackOperator) ?: continue
            val key = "${item.type}:${item.id}:${item.pciOrPsc ?: -1}:${item.registered}"
            val existing = byKey[key]
            if (existing == null || (item.dbm ?: Int.MIN_VALUE) > (existing.dbm ?: Int.MIN_VALUE)) {
                byKey[key] = item
            }
        }
        return byKey.values.sortedWith(
            compareByDescending<CellTowerInfo> { it.registered }
                .thenByDescending { it.dbm ?: Int.MIN_VALUE }
                .thenBy { it.id },
        )
    }

    @SuppressLint("MissingPermission")
    private fun requestFreshCellInfos(tm: TelephonyManager): List<CellInfo>? {
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<List<CellInfo>?>(null)
        return try {
            tm.requestCellInfoUpdate(
                refreshExecutor,
                object : TelephonyManager.CellInfoCallback() {
                    override fun onCellInfo(cellInfo: MutableList<CellInfo>) {
                        resultRef.set(cellInfo.toList())
                        latch.countDown()
                    }

                    override fun onError(errorCode: Int, detail: Throwable?) {
                        latch.countDown()
                    }
                },
            )
            if (latch.await(ACTIVE_REFRESH_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                resultRef.get()
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun parseVisibleCellInfo(info: CellInfo, fallbackOperator: String?): CellTowerInfo? {
        val rawDbm = info.cellSignalStrength.dbm
        val dbm = rawDbm.takeIf { it != CellInfo.UNAVAILABLE && it in -160..0 }
        return when (info) {
            is CellInfoNr -> {
                val id = info.cellIdentity as? CellIdentityNr ?: return null
                val nci = id.nci.takeIf { it > 0L && it != CellInfo.UNAVAILABLE_LONG }
                val pci = id.pci.takeIf { it >= 0 && it != CellInfo.UNAVAILABLE }
                if (nci == null && pci == null) return null
                CellTowerInfo(
                    type = "NR",
                    id = nci?.let { "nr:${it.toString(16)}" } ?: "nr:pci-$pci",
                    cellId = nci ?: -1L,
                    tacOrLac = id.tac.takeIf { it >= 0 && it != CellInfo.UNAVAILABLE },
                    pciOrPsc = pci,
                    dbm = dbm,
                    operatorName = resolveOperator(id.operatorAlphaShort, id.operatorAlphaLong, fallbackOperator),
                    mcc = id.mccString?.takeIf { it.isNotBlank() },
                    mnc = id.mncString?.takeIf { it.isNotBlank() },
                    registered = info.isRegistered,
                )
            }
            is CellInfoLte -> {
                val id: CellIdentityLte = info.cellIdentity
                val ci = id.ci.takeIf { it > 0 && it != CellInfo.UNAVAILABLE }
                val pci = id.pci.takeIf { it >= 0 && it != CellInfo.UNAVAILABLE }
                if (ci == null && pci == null) return null
                CellTowerInfo(
                    type = "LTE",
                    id = ci?.let { "lte:${it.toString(16)}" } ?: "lte:pci-$pci",
                    cellId = ci?.toLong() ?: -1L,
                    tacOrLac = id.tac.takeIf { it >= 0 && it != CellInfo.UNAVAILABLE },
                    pciOrPsc = pci,
                    dbm = dbm,
                    operatorName = resolveOperator(id.operatorAlphaShort, id.operatorAlphaLong, fallbackOperator),
                    mcc = id.mccString?.takeIf { it.isNotBlank() },
                    mnc = id.mncString?.takeIf { it.isNotBlank() },
                    registered = info.isRegistered,
                )
            }
            is CellInfoWcdma -> {
                val id: CellIdentityWcdma = info.cellIdentity
                val cid = id.cid.takeIf { it > 0 && it != CellInfo.UNAVAILABLE }
                val psc = id.psc.takeIf { it >= 0 && it != CellInfo.UNAVAILABLE }
                if (cid == null && psc == null) return null
                CellTowerInfo(
                    type = "WCDMA",
                    id = cid?.let { "wcdma:${it.toString(16)}" } ?: "wcdma:psc-$psc",
                    cellId = cid?.toLong() ?: -1L,
                    tacOrLac = id.lac.takeIf { it >= 0 && it != CellInfo.UNAVAILABLE },
                    pciOrPsc = psc,
                    dbm = dbm,
                    operatorName = resolveOperator(id.operatorAlphaShort, id.operatorAlphaLong, fallbackOperator),
                    mcc = id.mccString?.takeIf { it.isNotBlank() },
                    mnc = id.mncString?.takeIf { it.isNotBlank() },
                    registered = info.isRegistered,
                )
            }
            is CellInfoGsm -> {
                val id: CellIdentityGsm = info.cellIdentity
                val cid = id.cid.takeIf { it > 0 && it != CellInfo.UNAVAILABLE } ?: return null
                CellTowerInfo(
                    type = "GSM",
                    id = "gsm:${cid.toString(16)}",
                    cellId = cid.toLong(),
                    tacOrLac = id.lac.takeIf { it >= 0 && it != CellInfo.UNAVAILABLE },
                    pciOrPsc = null,
                    dbm = dbm,
                    operatorName = resolveOperator(id.operatorAlphaShort, id.operatorAlphaLong, fallbackOperator),
                    mcc = id.mccString?.takeIf { it.isNotBlank() },
                    mnc = id.mncString?.takeIf { it.isNotBlank() },
                    registered = info.isRegistered,
                )
            }
            else -> null
        }
    }

    private fun resolveOperator(shortName: CharSequence?, longName: CharSequence?, fallback: String?): String? =
        shortName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: longName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallback
}
