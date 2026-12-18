package info.loveyu.mfca.tools

import org.json.JSONArray
import org.json.JSONObject

/** 蓝牙设备条目（覆盖已连接、已配对及 BLE/经典主动扫描结果）。 */
internal data class BluetoothDeviceItem(
    val name: String?,
    val address: String,
    val type: String,
    val rssi: Int?,
    val bonded: Boolean,
    val connected: Boolean,
    val source: String,
    val lastSeenMs: Long,
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("name", name ?: JSONObject.NULL)
            put("address", address)
            put("type", type)
            put("rssi", rssi ?: JSONObject.NULL)
            put("bonded", bonded)
            put("connected", connected)
            put("source", source)
            put("lastSeenMs", lastSeenMs)
        }
}

/** 蓝牙扫描异步会话快照。 */
internal data class BluetoothScanSnapshot(
    val bluetoothEnabled: Boolean,
    val connectPermissionGranted: Boolean,
    val scanPermissionGranted: Boolean,
    val scanning: Boolean,
    val mode: String,
    val startedAtMs: Long,
    val updatedAtMs: Long,
    val elapsedMs: Long,
    val durationMs: Long,
    val connectedDevices: List<BluetoothDeviceItem>,
    val bondedDevices: List<BluetoothDeviceItem>,
    val discoveredDevices: List<BluetoothDeviceItem>,
    val error: String?,
) {
    fun toJson(): JSONObject =
        JSONObject().apply {
            put("bluetoothEnabled", bluetoothEnabled)
            put("connectPermissionGranted", connectPermissionGranted)
            put("scanPermissionGranted", scanPermissionGranted)
            put("scanning", scanning)
            put("mode", mode)
            put("startedAtMs", startedAtMs)
            put("updatedAtMs", updatedAtMs)
            put("elapsedMs", elapsedMs)
            put("durationMs", durationMs)
            put("connectedCount", connectedDevices.size)
            put("bondedCount", bondedDevices.size)
            put("discoveredCount", discoveredDevices.size)
            put("connectedDevices", JSONArray().apply { connectedDevices.forEach { put(it.toJson()) } })
            put("bondedDevices", JSONArray().apply { bondedDevices.forEach { put(it.toJson()) } })
            put("discoveredDevices", JSONArray().apply { discoveredDevices.forEach { put(it.toJson()) } })
            put("error", error ?: JSONObject.NULL)
        }
}
