package info.loveyu.mfca.tools

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import info.loveyu.mfca.util.LogManager
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 蓝牙扫描会话管理器：
 * - 瞬时读取已连接/已配对设备（仅需 BLUETOOTH_CONNECT）
 * - 异步执行 BLE / 经典蓝牙主动发现，按超时自动收尾释放资源（需 BLUETOOTH_SCAN）
 * - 通过递增会话代次与容量上限隔离跨会话残余回调和高密度 BLE 内存膨胀
 */
internal object BluetoothScanTool {

    private const val TAG = "BT_TOOL"
    private const val DEFAULT_DURATION_MS = 8_000L
    private const val MIN_DURATION_MS = 2_000L
    private const val MAX_DURATION_MS = 30_000L
    internal const val MAX_DISCOVERED_DEVICES = 500

    private val lock = Any()
    private val scheduler =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "bt-scan-timer").apply { isDaemon = true }
        }
    private val discovered = ConcurrentHashMap<String, BluetoothDeviceItem>()

    @Volatile private var scanGeneration: Long = 0L
    @Volatile private var scanning: Boolean = false
    @Volatile private var activeMode: String = "all"
    @Volatile private var startedAtMs: Long = 0L
    @Volatile private var updatedAtMs: Long = 0L
    @Volatile private var durationMs: Long = DEFAULT_DURATION_MS
    @Volatile private var lastError: String? = null

    private var activeContext: Context? = null
    private var bleCallback: ScanCallback? = null
    private var classicReceiver: BroadcastReceiver? = null
    private var stopFuture: ScheduledFuture<*>? = null

    /** 获取当前蓝牙状态与最近一次/进行中的扫描快照。 */
    fun getSnapshot(context: Context): BluetoothScanSnapshot {
        val appCtx = context.applicationContext
        val nowMs = System.currentTimeMillis()
        val manager = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter
        val btEnabled = adapter?.isEnabled == true
        val connectPerm = hasPermission(appCtx, Manifest.permission.BLUETOOTH_CONNECT)
        val scanPerm = hasPermission(appCtx, Manifest.permission.BLUETOOTH_SCAN)

        val (connectedList, bondedList) =
            if (btEnabled && connectPerm) {
                readPairedAndConnected(manager!!, adapter!!, nowMs)
            } else {
                emptyList<BluetoothDeviceItem>() to emptyList()
            }

        val discoveredList =
            discovered.values.sortedWith(
                compareBy<BluetoothDeviceItem> { it.name.isNullOrBlank() }
                    .thenByDescending { it.rssi ?: Int.MIN_VALUE }
                    .thenBy { it.address },
            )
        val elapsed = if (scanning && startedAtMs > 0L) (nowMs - startedAtMs).coerceAtLeast(0L) else 0L

        return BluetoothScanSnapshot(
            bluetoothEnabled = btEnabled,
            connectPermissionGranted = connectPerm,
            scanPermissionGranted = scanPerm,
            scanning = scanning,
            mode = activeMode,
            startedAtMs = startedAtMs,
            updatedAtMs = if (updatedAtMs > 0L) updatedAtMs else nowMs,
            elapsedMs = elapsed,
            durationMs = durationMs,
            connectedDevices = connectedList,
            bondedDevices = bondedList,
            discoveredDevices = discoveredList,
            error = lastError,
        )
    }

    /** 启动一次异步蓝牙扫描会话；若已有扫描在运行会先停止并重置发现列表。 */
    @SuppressLint("MissingPermission")
    fun startScan(
        context: Context,
        mode: String = "all",
        requestedDurationMs: Long = DEFAULT_DURATION_MS,
    ): BluetoothScanSnapshot {
        val appCtx = context.applicationContext
        val normalizedMode = normalizeMode(mode)
        val boundedDuration = requestedDurationMs.coerceIn(MIN_DURATION_MS, MAX_DURATION_MS)
        val manager = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter

        synchronized(lock) {
            stopLocked()
            val gen = ++scanGeneration
            discovered.clear()
            activeMode = normalizedMode
            durationMs = boundedDuration
            lastError = null

            if (adapter == null || !adapter.isEnabled) {
                lastError = "系统蓝牙未开启"
                return getSnapshot(appCtx)
            }
            if (!hasPermission(appCtx, Manifest.permission.BLUETOOTH_SCAN)) {
                lastError = "缺少附近蓝牙扫描权限（BLUETOOTH_SCAN）"
                return getSnapshot(appCtx)
            }

            val nowMs = System.currentTimeMillis()
            activeContext = appCtx
            startedAtMs = nowMs
            updatedAtMs = nowMs
            scanning = true

            val errors = mutableListOf<String>()
            if (normalizedMode == "all" || normalizedMode == "ble") {
                startBleScanLocked(adapter, gen)?.let { errors.add(it) }
            }
            if (normalizedMode == "all" || normalizedMode == "classic") {
                startClassicDiscoveryLocked(appCtx, adapter, gen)?.let { errors.add(it) }
            }
            if (errors.isNotEmpty() && bleCallback == null && classicReceiver == null) {
                scanning = false
                lastError = errors.joinToString("；")
            } else {
                if (errors.isNotEmpty()) {
                    lastError = errors.joinToString("；")
                }
                stopFuture =
                    scheduler.schedule(
                        {
                            synchronized(lock) {
                                if (scanGeneration == gen) {
                                    stopLocked()
                                }
                            }
                        },
                        boundedDuration,
                        TimeUnit.MILLISECONDS,
                    )
            }
        }
        return getSnapshot(appCtx)
    }

    /** 立即停止当前蓝牙扫描会话并释放回调与广播接收器。 */
    fun stopScan(context: Context): BluetoothScanSnapshot {
        synchronized(lock) {
            scanGeneration++
            stopLocked()
        }
        return getSnapshot(context)
    }

    internal fun normalizeMode(mode: String?): String =
        when (mode?.trim()?.lowercase()) {
            "ble" -> "ble"
            "classic" -> "classic"
            else -> "all"
        }

    // ── 内部扫描与设备读取 ──

    @SuppressLint("MissingPermission")
    private fun startBleScanLocked(adapter: BluetoothAdapter, gen: Long): String? {
        val scanner = adapter.bluetoothLeScanner ?: return "当前设备不支持 BLE 扫描"
        val cb =
            object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult?) {
                    result?.let { recordBleResult(gen, it) }
                }

                override fun onBatchScanResults(results: MutableList<ScanResult>?) {
                    results?.forEach { recordBleResult(gen, it) }
                }

                override fun onScanFailed(errorCode: Int) {
                    if (scanGeneration != gen) return
                    lastError = "BLE 扫描失败 (code=$errorCode)"
                    LogManager.logWarn(TAG, "BLE scan failed: code=$errorCode")
                    if (activeMode == "ble") {
                        synchronized(lock) {
                            if (scanGeneration == gen) stopLocked()
                        }
                    }
                }
            }
        return try {
            val settings =
                ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build()
            scanner.startScan(null, settings, cb)
            bleCallback = cb
            null
        } catch (e: Exception) {
            "BLE 扫描启动失败: ${e.message}"
        }
    }

    @SuppressLint("MissingPermission")
    private fun startClassicDiscoveryLocked(appCtx: Context, adapter: BluetoothAdapter, gen: Long): String? {
        // 先取消残余的旧发现再注册接收器，并等待本轮 ACTION_DISCOVERY_STARTED 后才响应 FINISHED，避免旧 cancelDiscovery 广播误杀新扫描
        if (adapter.isDiscovering) {
            runCatching { adapter.cancelDiscovery() }
        }
        var discoveryStarted = false
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (scanGeneration != gen) return
                    when (intent?.action) {
                        BluetoothAdapter.ACTION_DISCOVERY_STARTED -> discoveryStarted = true
                        BluetoothDevice.ACTION_FOUND -> {
                            discoveryStarted = true
                            val dev =
                                intent.getParcelableExtra(
                                    BluetoothDevice.EXTRA_DEVICE,
                                    BluetoothDevice::class.java,
                                ) ?: return
                            val rssi =
                                intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE)
                                    .toInt()
                                    .takeIf { it != Short.MIN_VALUE.toInt() }
                            recordClassicDevice(gen, dev, rssi)
                        }
                        BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                            if (discoveryStarted && activeMode == "classic") {
                                synchronized(lock) {
                                    if (scanGeneration == gen) stopLocked()
                                }
                            }
                        }
                    }
                }
            }
        var registered = false
        return try {
            val filter =
                IntentFilter().apply {
                    addAction(BluetoothAdapter.ACTION_DISCOVERY_STARTED)
                    addAction(BluetoothDevice.ACTION_FOUND)
                    addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
                }
            ContextCompat.registerReceiver(appCtx, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
            registered = true
            if (!adapter.startDiscovery()) {
                runCatching { appCtx.unregisterReceiver(receiver) }
                "经典蓝牙发现未启动（可能被系统限制）"
            } else {
                classicReceiver = receiver
                null
            }
        } catch (e: Exception) {
            if (registered) {
                runCatching { appCtx.unregisterReceiver(receiver) }
            }
            "经典蓝牙发现启动失败: ${e.message}"
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopLocked() {
        stopFuture?.cancel(false)
        stopFuture = null

        val ctx = activeContext
        val adapter =
            (ctx?.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

        bleCallback?.let { cb ->
            runCatching { adapter?.bluetoothLeScanner?.stopScan(cb) }
        }
        bleCallback = null

        classicReceiver?.let { receiver ->
            runCatching { ctx?.unregisterReceiver(receiver) }
        }
        classicReceiver = null

        if (adapter != null && hasPermission(ctx!!, Manifest.permission.BLUETOOTH_SCAN)) {
            runCatching {
                if (adapter.isDiscovering) adapter.cancelDiscovery()
            }
        }

        if (scanning) {
            scanning = false
            updatedAtMs = System.currentTimeMillis()
        }
    }

    @SuppressLint("MissingPermission")
    private fun recordBleResult(gen: Long, result: ScanResult) {
        if (scanGeneration != gen) return
        val device = result.device ?: return
        val address = device.address ?: return
        val ctx = activeContext
        val canConnect = ctx != null && hasPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT)
        val name =
            result.scanRecord?.deviceName?.trim()?.takeIf { it.isNotEmpty() }
                ?: if (canConnect) runCatching { device.name }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() } else null
        val bonded = canConnect && runCatching { device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
        val type = if (canConnect) mapDeviceType(runCatching { device.type }.getOrDefault(BluetoothDevice.DEVICE_TYPE_LE)) else "BLE"
        recordDiscoveredEntry(
            gen = gen,
            address = address,
            name = name,
            type = type,
            rssi = result.rssi,
            bonded = bonded,
            incomingSource = "BLE_SCAN",
            nowMs = System.currentTimeMillis(),
        )
    }

    @SuppressLint("MissingPermission")
    private fun recordClassicDevice(gen: Long, device: BluetoothDevice, rssi: Int?) {
        if (scanGeneration != gen) return
        val address = device.address ?: return
        val ctx = activeContext
        val canConnect = ctx != null && hasPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT)
        val name = if (canConnect) runCatching { device.name }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() } else null
        val bonded = canConnect && runCatching { device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
        val type = if (canConnect) mapDeviceType(runCatching { device.type }.getOrDefault(BluetoothDevice.DEVICE_TYPE_CLASSIC)) else "CLASSIC"
        recordDiscoveredEntry(
            gen = gen,
            address = address,
            name = name,
            type = type,
            rssi = rssi,
            bonded = bonded,
            incomingSource = "CLASSIC_SCAN",
            nowMs = System.currentTimeMillis(),
        )
    }

    /** 原子写入发现表并强制执行会话代次校验与容量上限（单测可直接验证）。 */
    internal fun recordDiscoveredEntry(
        gen: Long,
        address: String,
        name: String?,
        type: String,
        rssi: Int?,
        bonded: Boolean,
        incomingSource: String,
        nowMs: Long,
        maxEntries: Int = MAX_DISCOVERED_DEVICES,
    ): Boolean {
        if (scanGeneration != gen) return false
        if (!discovered.containsKey(address) && discovered.size >= maxEntries) {
            if (name.isNullOrBlank()) return false
            val victim = discovered.values.filter { it.name.isNullOrBlank() }.minByOrNull { it.lastSeenMs }
            if (victim != null) {
                discovered.remove(victim.address, victim)
            } else {
                return false
            }
        }
        var updated = false
        discovered.compute(address) { _, prev ->
            if (scanGeneration != gen) {
                prev
            } else {
                updated = true
                val mergedSource = mergeDiscoverySource(prev?.source, incomingSource)
                BluetoothDeviceItem(
                    name = name ?: prev?.name,
                    address = address,
                    type = if (mergedSource == "BLE+CLASSIC") "DUAL" else type,
                    rssi = rssi ?: prev?.rssi,
                    bonded = bonded,
                    connected = prev?.connected == true,
                    source = mergedSource,
                    lastSeenMs = nowMs,
                )
            }
        }
        if (updated) {
            updatedAtMs = nowMs
        }
        return updated
    }

    internal fun resetForTest(gen: Long = 1L) {
        synchronized(lock) {
            scanGeneration = gen
            discovered.clear()
            scanning = false
            lastError = null
        }
    }

    internal fun discoveredSizeForTest(): Int = discovered.size

    internal fun mergeDiscoverySource(previous: String?, incoming: String): String =
        when {
            previous.isNullOrBlank() || previous == incoming -> incoming
            previous == "BLE+CLASSIC" -> "BLE+CLASSIC"
            (previous == "BLE_SCAN" && incoming == "CLASSIC_SCAN") ||
                (previous == "CLASSIC_SCAN" && incoming == "BLE_SCAN") -> "BLE+CLASSIC"
            else -> incoming
        }

    @SuppressLint("MissingPermission")
    private fun readPairedAndConnected(
        manager: BluetoothManager,
        adapter: BluetoothAdapter,
        nowMs: Long,
    ): Pair<List<BluetoothDeviceItem>, List<BluetoothDeviceItem>> {
        val connectedMap = linkedMapOf<String, BluetoothDeviceItem>()
        val gattConnected =
            runCatching { manager.getConnectedDevices(BluetoothProfile.GATT) }.getOrDefault(emptyList()) +
                runCatching { manager.getConnectedDevices(BluetoothProfile.GATT_SERVER) }.getOrDefault(emptyList())
        for (dev in gattConnected) {
            val addr = dev.address ?: continue
            connectedMap[addr] = toDeviceItem(dev, connected = true, source = "CONNECTED", nowMs = nowMs)
        }

        val bondedList = mutableListOf<BluetoothDeviceItem>()
        val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        for (dev in bonded) {
            val addr = dev.address ?: continue
            val isConn = connectedMap.containsKey(addr) || isDeviceConnectedReflect(dev)
            val item = toDeviceItem(dev, connected = isConn, source = "BONDED", nowMs = nowMs)
            bondedList.add(item)
            if (isConn && !connectedMap.containsKey(addr)) {
                connectedMap[addr] = item.copy(source = "CONNECTED")
            }
        }

        bondedList.sortWith(
            compareByDescending<BluetoothDeviceItem> { it.connected }
                .thenBy { it.name ?: it.address },
        )
        return connectedMap.values.toList() to bondedList
    }

    @SuppressLint("MissingPermission")
    private fun toDeviceItem(
        device: BluetoothDevice,
        connected: Boolean,
        source: String,
        nowMs: Long,
    ): BluetoothDeviceItem {
        val name = runCatching { device.name }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        val bonded = runCatching { device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)
        val type = mapDeviceType(runCatching { device.type }.getOrDefault(BluetoothDevice.DEVICE_TYPE_UNKNOWN))
        return BluetoothDeviceItem(
            name = name,
            address = device.address ?: "unknown",
            type = type,
            rssi = null,
            bonded = bonded,
            connected = connected,
            source = source,
            lastSeenMs = nowMs,
        )
    }

    /** 检查经典蓝牙配对设备当前连接态（公开 API 无直接同步方法，反射失败安全回退 false）。 */
    private fun isDeviceConnectedReflect(device: BluetoothDevice): Boolean =
        runCatching { device.javaClass.getMethod("isConnected").invoke(device) as? Boolean ?: false }.getOrDefault(false)

    private fun mapDeviceType(rawType: Int): String =
        when (rawType) {
            BluetoothDevice.DEVICE_TYPE_CLASSIC -> "CLASSIC"
            BluetoothDevice.DEVICE_TYPE_LE -> "BLE"
            BluetoothDevice.DEVICE_TYPE_DUAL -> "DUAL"
            else -> "UNKNOWN"
        }

    private fun hasPermission(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
