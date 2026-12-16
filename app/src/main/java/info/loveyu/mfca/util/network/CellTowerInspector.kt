package info.loveyu.mfca.util.network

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

/** 已注册基站快照，供远程调试 API 与状态面板展示。 */
internal data class CellTowerInfo(
    val type: String,
    val id: String,
    val cellId: Long,
    val tacOrLac: Int?,
    val pciOrPsc: Int?,
    val dbm: Int?,
    val operatorName: String?,
    val mcc: String?,
    val mnc: String?,
    val registered: Boolean,
)

/** 蜂窝基站状态读取器，负责权限检查与当前已注册基站提取。 */
internal object CellTowerInspector {

    fun hasLocationPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
    }

    /** 读取当前已注册的蜂窝基站信息（需精确位置权限）。 */
    @SuppressLint("MissingPermission")
    fun getRegisteredCellTowers(context: Context): List<CellTowerInfo> {
        if (!hasLocationPermission(context)) return emptyList()
        return try {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return emptyList()
            val fallbackOperator = tm.networkOperatorName?.takeIf { it.isNotBlank() }
            extractRegisteredCellTowers(tm.allCellInfo.orEmpty(), fallbackOperator)
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun extractRegisteredCellTowers(
        cellInfos: List<CellInfo>,
        fallbackOperator: String? = null,
    ): List<CellTowerInfo> {
        val seenIds = mutableSetOf<String>()
        val results = mutableListOf<CellTowerInfo>()
        for (info in cellInfos) {
            if (!info.isRegistered) continue
            val item = parseCellInfo(info, fallbackOperator) ?: continue
            if (seenIds.add(item.id)) {
                results.add(item)
            }
        }
        return results
    }

    private fun parseCellInfo(info: CellInfo, fallbackOperator: String?): CellTowerInfo? {
        val rawDbm = info.cellSignalStrength.dbm
        val dbm = rawDbm.takeIf { it != CellInfo.UNAVAILABLE && it in -160..0 }
        return when (info) {
            is CellInfoNr -> {
                val id = info.cellIdentity as? CellIdentityNr ?: return null
                val nci = id.nci
                if (nci <= 0L || nci == CellInfo.UNAVAILABLE_LONG) return null
                CellTowerInfo(
                    type = "NR",
                    id = "nr:${nci.toString(16)}",
                    cellId = nci,
                    tacOrLac = id.tac.takeIf { it >= 0 && it != CellInfo.UNAVAILABLE },
                    pciOrPsc = id.pci.takeIf { it >= 0 && it != CellInfo.UNAVAILABLE },
                    dbm = dbm,
                    operatorName = resolveOperatorName(id.operatorAlphaShort, id.operatorAlphaLong, fallbackOperator),
                    mcc = id.mccString?.takeIf { it.isNotBlank() },
                    mnc = id.mncString?.takeIf { it.isNotBlank() },
                    registered = info.isRegistered,
                )
            }
            is CellInfoLte -> {
                val id: CellIdentityLte = info.cellIdentity
                if (id.ci <= 0 || id.ci == CellInfo.UNAVAILABLE) return null
                CellTowerInfo(
                    type = "LTE",
                    id = "lte:${id.ci.toString(16)}",
                    cellId = id.ci.toLong(),
                    tacOrLac = id.tac.takeIf { it >= 0 && it != CellInfo.UNAVAILABLE },
                    pciOrPsc = id.pci.takeIf { it >= 0 && it != CellInfo.UNAVAILABLE },
                    dbm = dbm,
                    operatorName = resolveOperatorName(id.operatorAlphaShort, id.operatorAlphaLong, fallbackOperator),
                    mcc = id.mccString?.takeIf { it.isNotBlank() },
                    mnc = id.mncString?.takeIf { it.isNotBlank() },
                    registered = info.isRegistered,
                )
            }
            is CellInfoWcdma -> {
                val id: CellIdentityWcdma = info.cellIdentity
                if (id.cid <= 0 || id.cid == CellInfo.UNAVAILABLE) return null
                CellTowerInfo(
                    type = "WCDMA",
                    id = "wcdma:${id.cid.toString(16)}",
                    cellId = id.cid.toLong(),
                    tacOrLac = id.lac.takeIf { it >= 0 && it != CellInfo.UNAVAILABLE },
                    pciOrPsc = id.psc.takeIf { it >= 0 && it != CellInfo.UNAVAILABLE },
                    dbm = dbm,
                    operatorName = resolveOperatorName(id.operatorAlphaShort, id.operatorAlphaLong, fallbackOperator),
                    mcc = id.mccString?.takeIf { it.isNotBlank() },
                    mnc = id.mncString?.takeIf { it.isNotBlank() },
                    registered = info.isRegistered,
                )
            }
            is CellInfoGsm -> {
                val id: CellIdentityGsm = info.cellIdentity
                if (id.cid <= 0 || id.cid == CellInfo.UNAVAILABLE) return null
                CellTowerInfo(
                    type = "GSM",
                    id = "gsm:${id.cid.toString(16)}",
                    cellId = id.cid.toLong(),
                    tacOrLac = id.lac.takeIf { it >= 0 && it != CellInfo.UNAVAILABLE },
                    pciOrPsc = null,
                    dbm = dbm,
                    operatorName = resolveOperatorName(id.operatorAlphaShort, id.operatorAlphaLong, fallbackOperator),
                    mcc = id.mccString?.takeIf { it.isNotBlank() },
                    mnc = id.mncString?.takeIf { it.isNotBlank() },
                    registered = info.isRegistered,
                )
            }
            else -> null
        }
    }

    private fun resolveOperatorName(
        shortName: CharSequence?,
        longName: CharSequence?,
        fallback: String?,
    ): String? {
        return shortName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: longName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallback
    }
}
