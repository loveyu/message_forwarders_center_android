package info.loveyu.mfca.input.system

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.telephony.CellIdentityGsm
import android.telephony.CellIdentityLte
import android.telephony.CellIdentityNr
import android.telephony.CellIdentityWcdma
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import info.loveyu.mfca.config.models.SystemCellTowerConfig
import info.loveyu.mfca.config.models.SystemNetworkConfig
import info.loveyu.mfca.config.models.SystemWifiScanConfig
import info.loveyu.mfca.util.LogManager
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * 网络 / 蓝牙 / WiFi 扫描 / 基站变化采集器（替代 Automate 对应监听 Fiber）。
 *
 * 基站回调内置变化去重与最小时间/信号差节流，大幅压降无效高频上报。
 */
internal class SystemNetworkTowerCollector(
    private val context: Context,
    private val networkConfig: SystemNetworkConfig,
    private val wifiScanConfig: SystemWifiScanConfig,
    private val cellTowerConfig: SystemCellTowerConfig,
    private val onEvent: (JSONObject) -> Unit,
) {
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var stateReceiver: BroadcastReceiver? = null
    private var telephonyManager: TelephonyManager? = null
    private var cellCallback: TelephonyCallback? = null
    private var scheduler: ScheduledExecutorService? = null
    private var scanFuture: ScheduledFuture<*>? = null
    private var eventExecutor: ExecutorService? = null
    private val wifiNetworks = ConcurrentHashMap.newKeySet<Network>()

    @Volatile
    private var running: Boolean = false

    @Volatile
    private var currentBtName: String? = null
    @Volatile
    private var currentBtAddress: String? = null
    @Volatile
    private var currentBtConnected: Boolean = false

    private var lastTowerSignature: List<String> = emptyList()
    private var lastTowerSignals: List<Int> = emptyList()
    private var lastTowerEmitAtMs: Long = 0L

    fun start() {
        running = true
        wifiNetworks.clear()
        eventExecutor =
            ThreadPoolExecutor(
                1,
                1,
                60L,
                TimeUnit.SECONDS,
                LinkedBlockingQueue(64),
                { r -> Thread(r, "sys-network-collector").apply { isDaemon = true } },
                ThreadPoolExecutor.DiscardOldestPolicy(),
            ).apply { allowCoreThreadTimeOut(true) }
        if (networkConfig.wifi) registerWifiCallback()
        if (networkConfig.wifi || networkConfig.bluetooth) registerBroadcastReceiver()
        if (cellTowerConfig.enabled) registerCellInfoListener()
        if (wifiScanConfig.enabled) startWifiScanTimer()

        if (networkConfig.wifi || networkConfig.bluetooth) {
            postEventTask { emitNetworkEvent(change = "init", status = 0) }
        }
    }

    fun stop() {
        running = false
        scanFuture?.cancel(true)
        scanFuture = null
        scheduler?.shutdownNow()
        scheduler = null

        networkCallback?.let { cb ->
            try {
                connectivityManager?.unregisterNetworkCallback(cb)
            } catch (_: Exception) {
            }
        }
        networkCallback = null
        connectivityManager = null
        wifiNetworks.clear()

        stateReceiver?.let {
            try {
                context.unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }
        stateReceiver = null

        cellCallback?.let { cb ->
            try {
                telephonyManager?.unregisterTelephonyCallback(cb)
            } catch (_: Exception) {
            }
        }
        cellCallback = null
        telephonyManager = null

        eventExecutor?.shutdownNow()
        eventExecutor = null
    }

    private fun postEventTask(task: () -> Unit) {
        val exec = eventExecutor ?: return
        if (!running || exec.isShutdown) return
        try {
            exec.execute {
                if (!running) return@execute
                runCatching { task() }
                    .onFailure { e -> LogManager.logWarn("SYS_INPUT", "Network collector task failed: ${e.message}") }
            }
        } catch (_: Exception) {
        }
    }

    // ── WiFi & Bluetooth ──

    private fun registerWifiCallback() {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val caps = cm.getNetworkCapabilities(network)
                    if (
                        caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                    ) {
                        wifiNetworks.add(network)
                        postEventTask { emitNetworkEvent(change = "wifi-connect", status = 1) }
                    }
                }

                override fun onLost(network: Network) {
                    if (wifiNetworks.remove(network)) {
                        postEventTask { emitNetworkEvent(change = "wifi-connect", status = 0) }
                    }
                }
            }
        try {
            cm.registerDefaultNetworkCallback(cb)
            connectivityManager = cm
            networkCallback = cb
        } catch (e: Exception) {
            LogManager.logWarn("SYS_INPUT", "Register NetworkCallback failed: ${e.message}")
        }
    }

    @SuppressLint("MissingPermission")
    private fun registerBroadcastReceiver() {
        val filter =
            IntentFilter().apply {
                if (networkConfig.wifi) addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
                if (networkConfig.bluetooth) {
                    addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                    addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                    addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                }
            }
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    when (intent?.action) {
                        WifiManager.WIFI_STATE_CHANGED_ACTION -> {
                            val state = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN)
                            if (state == WifiManager.WIFI_STATE_ENABLED) {
                                postEventTask { emitNetworkEvent("wifi-enable", 1) }
                            } else if (state == WifiManager.WIFI_STATE_DISABLED) {
                                postEventTask { emitNetworkEvent("wifi-enable", 0) }
                            }
                        }
                        BluetoothAdapter.ACTION_STATE_CHANGED -> {
                            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                            if (state == BluetoothAdapter.STATE_ON) {
                                postEventTask { emitNetworkEvent("bt-enable", 1) }
                            } else if (state == BluetoothAdapter.STATE_OFF) {
                                currentBtConnected = false
                                currentBtName = null
                                currentBtAddress = null
                                postEventTask { emitNetworkEvent("bt-enable", 0) }
                            }
                        }
                        BluetoothDevice.ACTION_ACL_CONNECTED -> {
                            val device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                            currentBtConnected = true
                            currentBtAddress = device?.address
                            currentBtName =
                                if (hasPermission(Manifest.permission.BLUETOOTH_CONNECT)) {
                                    device?.name
                                } else {
                                    null
                                }
                            postEventTask { emitNetworkEvent("bt-connect", 1) }
                        }
                        BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                            currentBtConnected = false
                            currentBtAddress = null
                            currentBtName = null
                            postEventTask { emitNetworkEvent("bt-connect", 0) }
                        }
                    }
                }
            }
        try {
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            stateReceiver = receiver
        } catch (e: Exception) {
            LogManager.logWarn("SYS_INPUT", "Register wifi/bt receiver failed: ${e.message}")
        }
    }

    private fun emitNetworkEvent(change: String, status: Int) {
        val wifiSnap = readWifiSnapshot()
        val (towers, signals) = readNearbyTowers()
        val json =
            JSONObject().apply {
                put("type", "network")
                put("change", change)
                put("status", status)
                put("bluetooth_address", currentBtAddress ?: JSONObject.NULL)
                put("bluetooth_name", currentBtName ?: JSONObject.NULL)
                put("bluetooth_type", JSONObject.NULL)
                put("wifi_ssid", wifiSnap.ssid ?: JSONObject.NULL)
                put("wifi_bssid", wifiSnap.bssid ?: JSONObject.NULL)
                put("wifi_ip", JSONObject.NULL)
                put("wifi_security", JSONObject.NULL)
                put("wifi_speed", wifiSnap.speed ?: JSONObject.NULL)
                put("wifi_frequency", wifiSnap.frequency ?: JSONObject.NULL)
                put("nearby_towers", JSONArray(towers))
                put("nearby_towers_signal", JSONArray(signals))
                put("wifi_status", if (wifiSnap.connected) 1 else 0)
                put("bt_status", if (currentBtConnected) 1 else 0)
                put("tower_status", if (towers.isNotEmpty()) 1 else 0)
            }
        onEvent(json)
    }

    // ── WiFi Scan ──

    private fun startWifiScanTimer() {
        val exec =
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "sys-wifi-scan").apply { isDaemon = true }
            }
        scheduler = exec
        val intervalMs = wifiScanConfig.intervalMs.coerceAtLeast(30_000L)
        scanFuture =
            exec.scheduleWithFixedDelay(
                { emitWifiScanSnapshot() },
                15_000L,
                intervalMs,
                TimeUnit.MILLISECONDS,
            )
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun emitWifiScanSnapshot() {
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val wifiEnabled = wm.isWifiEnabled
            val ssids = JSONArray()
            val bssids = JSONArray()
            val signals = JSONArray()
            if (wifiEnabled && hasLocationPermission()) {
                if (hasPermission(Manifest.permission.CHANGE_WIFI_STATE)) {
                    runCatching { wm.startScan() }
                }
                val results = runCatching { wm.scanResults }.getOrNull().orEmpty()
                for (r in results) {
                    val ssid = r.wifiSsid?.toString()?.trim('"') ?: r.SSID?.trim('"')
                    ssids.put(if (ssid.isNullOrBlank()) JSONObject.NULL else ssid)
                    bssids.put(r.BSSID ?: JSONObject.NULL)
                    signals.put(r.level)
                }
            }
            val (towers, towerSignals) = readNearbyTowers()
            val json =
                JSONObject().apply {
                    put("type", "scan")
                    put("nearby_towers", JSONArray(towers))
                    put("nearby_towers_signal", JSONArray(towerSignals))
                    put("tower_status", if (towers.isNotEmpty()) 1 else 0)
                    put("wifi_status", if (wifiEnabled) 1 else 0)
                    put("list_ssid", ssids)
                    put("list_bssid", bssids)
                    put("list_security", JSONArray())
                    put("list_signal_strength", signals)
                }
            onEvent(json)
        } catch (e: Exception) {
            LogManager.logWarn("SYS_INPUT", "WiFi scan snapshot failed: ${e.message}")
        }
    }

    // ── Cell Tower ──

    @SuppressLint("MissingPermission")
    private fun registerCellInfoListener() {
        if (!hasLocationPermission()) {
            LogManager.logWarn("SYS_INPUT", "缺少定位权限，跳过基站监听")
            return
        }
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return
        val cbExecutor = eventExecutor ?: return
        val cb =
            object : TelephonyCallback(), TelephonyCallback.CellInfoListener {
                override fun onCellInfoChanged(cellInfo: MutableList<CellInfo>) {
                    if (!running) return
                    handleCellInfoUpdate(cellInfo)
                }
            }
        try {
            tm.registerTelephonyCallback(cbExecutor, cb)
            telephonyManager = tm
            cellCallback = cb
        } catch (e: Exception) {
            LogManager.logWarn("SYS_INPUT", "Register CellInfoListener failed: ${e.message}")
        }
    }

    internal fun handleCellInfoUpdate(cellInfoList: List<CellInfo>) {
        val (towers, signals) = extractTowerLists(cellInfoList)
        if (towers.isEmpty()) return
        val now = System.currentTimeMillis()
        if (!shouldEmitTower(towers, signals, now)) return

        lastTowerSignature = towers
        lastTowerSignals = signals
        lastTowerEmitAtMs = now

        val json =
            JSONObject().apply {
                put("type", "tower")
                put("status", 1)
                put("nearby_towers", JSONArray(towers))
                put("nearby_towers_signal", JSONArray(signals))
            }
        onEvent(json)
    }

    internal fun shouldEmitTower(towers: List<String>, signals: List<Int>, nowMs: Long): Boolean {
        if (lastTowerSignature != towers) return true
        if (nowMs - lastTowerEmitAtMs < cellTowerConfig.minIntervalMs) return false
        if (signals.size != lastTowerSignals.size) return true
        val maxDelta = signals.indices.maxOfOrNull { i -> abs(signals[i] - lastTowerSignals[i]) } ?: 0
        return maxDelta >= cellTowerConfig.minSignalDelta
    }

    @SuppressLint("MissingPermission")
    private fun readNearbyTowers(): Pair<List<String>, List<Int>> {
        if (!hasLocationPermission()) return emptyList<String>() to emptyList()
        return try {
            val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return emptyList<String>() to emptyList()
            extractTowerLists(tm.allCellInfo.orEmpty())
        } catch (_: Exception) {
            emptyList<String>() to emptyList()
        }
    }

    private fun extractTowerLists(cellInfos: List<CellInfo>): Pair<List<String>, List<Int>> {
        val towers = mutableListOf<String>()
        val signals = mutableListOf<Int>()
        for (info in cellInfos) {
            if (!info.isRegistered) continue
            val pair =
                when (info) {
                    is CellInfoNr -> {
                        val id = info.cellIdentity as? CellIdentityNr
                        val nci = id?.nci ?: CellInfo.UNAVAILABLE_LONG
                        if (nci > 0 && nci != CellInfo.UNAVAILABLE_LONG) {
                            "nr:${nci.toString(16)}" to info.cellSignalStrength.dbm
                        } else null
                    }
                    is CellInfoLte -> {
                        val id: CellIdentityLte = info.cellIdentity
                        if (id.ci > 0 && id.ci != CellInfo.UNAVAILABLE) {
                            "lte:${id.ci.toString(16)}" to info.cellSignalStrength.dbm
                        } else null
                    }
                    is CellInfoWcdma -> {
                        val id: CellIdentityWcdma = info.cellIdentity
                        if (id.cid > 0 && id.cid != CellInfo.UNAVAILABLE) {
                            "wcdma:${id.cid.toString(16)}" to info.cellSignalStrength.dbm
                        } else null
                    }
                    is CellInfoGsm -> {
                        val id: CellIdentityGsm = info.cellIdentity
                        if (id.cid > 0 && id.cid != CellInfo.UNAVAILABLE) {
                            "gsm:${id.cid.toString(16)}" to info.cellSignalStrength.dbm
                        } else null
                    }
                    else -> null
                }
            if (pair != null && !towers.contains(pair.first)) {
                towers.add(pair.first)
                signals.add(pair.second)
            }
        }
        return towers to signals
    }

    private data class WifiSnapshot(
        val connected: Boolean,
        val ssid: String?,
        val bssid: String?,
        val speed: Int?,
        val frequency: Int?,
    )

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun readWifiSnapshot(): WifiSnapshot {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val (_, caps) = cm?.let { info.loveyu.mfca.util.network.NetworkChecker.resolveEffectivePhysicalNetwork(it) } ?: (null to null)
            val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            if (!isWifi) return WifiSnapshot(false, null, null, null, null)
            val transportInfo = caps.transportInfo as? WifiInfo
            val transportSsid = info.loveyu.mfca.util.network.NetworkChecker.normalizeSsid(transportInfo?.ssid)
            val transportBssid = info.loveyu.mfca.util.network.NetworkChecker.normalizeBssid(transportInfo?.bssid)
            val fallbackInfo =
                if (transportSsid == null || transportBssid == null) {
                    (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.connectionInfo
                } else {
                    null
                }
            val ssid = transportSsid ?: info.loveyu.mfca.util.network.NetworkChecker.normalizeSsid(fallbackInfo?.ssid)
            val bssid = transportBssid ?: info.loveyu.mfca.util.network.NetworkChecker.normalizeBssid(fallbackInfo?.bssid)
            val speed =
                transportInfo?.linkSpeed?.takeIf { it > 0 }
                    ?: fallbackInfo?.linkSpeed?.takeIf { it > 0 }
            val freq =
                transportInfo?.frequency?.takeIf { it > 0 }
                    ?: fallbackInfo?.frequency?.takeIf { it > 0 }
            WifiSnapshot(
                connected = true,
                ssid = ssid,
                bssid = bssid,
                speed = speed?.times(1_000_000),
                frequency = freq?.times(1_000_000),
            )
        } catch (_: Exception) {
            WifiSnapshot(false, null, null, null, null)
        }
    }

    private fun hasLocationPermission(): Boolean =
        hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasPermission(perm: String): Boolean =
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
}
