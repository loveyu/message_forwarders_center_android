package info.loveyu.mfca.m2m.traffic

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import info.loveyu.mfca.m2m.core.M2mBridgeProcessManager
import info.loveyu.mfca.m2m.models.M2mTrafficStats
import info.loveyu.mfca.m2m.process.M2mProcessManager
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.MonotonicClock
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

internal class M2mTrafficStatsCollector {
    @Volatile var tunInterfaceName: String? = null
    @Volatile var apiPort: Int = 0
    @Volatile var apiSecret: String = ""

    private val stateLock = Any()
    private var baselineRxBytes: Long = 0L
    private var baselineTxBytes: Long = 0L
    private var prevRxBytes: Long = 0L
    private var prevTxBytes: Long = 0L
    private var prevTimestampMs: Long = 0L
    private var nativeBaselineInitialized: Boolean = false
    private var rateBaselineStale: Boolean = false
    @Volatile private var trafficPollJob: Job? = null
    private val trafficStatsFlow = MutableStateFlow<M2mTrafficStats?>(null)
    val trafficStats: StateFlow<M2mTrafficStats?> = trafficStatsFlow.asStateFlow()

    fun onTunEstablished(ifaceName: String?) {
        val pair = ifaceName?.let { readTrafficFromProcNetDev(it) }
        synchronized(stateLock) {
            tunInterfaceName = ifaceName
            if (pair != null) {
                baselineRxBytes = pair.first
                baselineTxBytes = pair.second
                prevTimestampMs = MonotonicClock.elapsedRealtimeMs()
                LogManager.logInfo("VPN", "TUN established: $ifaceName, baseline rx=${formatBytes(baselineRxBytes)} tx=${formatBytes(baselineTxBytes)}")
            } else {
                baselineRxBytes = 0L
                baselineTxBytes = 0L
                prevTimestampMs = 0L
                LogManager.logDebug("VPN", "TUN established: $ifaceName, /proc/net/dev not readable (expected on API 34+), bridge stats will be used")
            }
            prevRxBytes = baselineRxBytes
            prevTxBytes = baselineTxBytes
            nativeBaselineInitialized = false
            rateBaselineStale = false
            trafficStatsFlow.value = null
        }
    }

    fun onApiReady(port: Int, secret: String, scope: CoroutineScope) {
        apiPort = port
        apiSecret = secret
        LogManager.logInfo("VPN", "API ready for traffic stats: port=$port")
        startPollingLoop(scope)
    }

    internal fun startPollingLoop(
        scope: CoroutineScope,
        pollIntervalMs: Long = 1000L,
        refresher: () -> Unit = ::refreshTrafficStats,
    ) {
        stopTrafficPolling()
        trafficPollJob = scope.launch {
            // 按需轮询：仅在有前台 UI 订阅时按秒采集，订阅进入立即唤醒、离开自动停采并清零瞬时速率
            trafficStatsFlow.subscriptionCount
                .map { it > 0 }
                .distinctUntilChanged()
                .collectLatest { hasSubscribers ->
                    if (hasSubscribers) {
                        while (isActive) {
                            refresher()
                            delay(pollIntervalMs)
                        }
                    } else {
                        onSubscribersCleared()
                    }
                }
        }
    }

    internal fun onSubscribersCleared() {
        synchronized(stateLock) {
            // 长静默后切回时避免回退路径按跨小时差值算出失真速率，并清零残留瞬时速度
            rateBaselineStale = true
            trafficStatsFlow.value?.let { cur ->
                if (cur.rxSpeed != 0L || cur.txSpeed != 0L) {
                    trafficStatsFlow.value = cur.copy(rxSpeed = 0L, txSpeed = 0L)
                }
            }
        }
    }

    /** 供 Debug API 等单次按需读取入口获取最新流量快照；无前台订阅时自动触发一次轻量采样。 */
    fun getFreshTrafficStats(): M2mTrafficStats? {
        if (trafficStatsFlow.subscriptionCount.value <= 0 && (apiPort > 0 || tunInterfaceName != null)) {
            refreshTrafficStats()
        }
        return trafficStatsFlow.value
    }

    fun stopTrafficPolling() {
        trafficPollJob?.cancel()
        trafficPollJob = null
    }

    fun onTunDestroyed() {
        stopTrafficPolling()
        synchronized(stateLock) {
            tunInterfaceName = null
            apiPort = 0
            apiSecret = ""
            baselineRxBytes = 0L
            baselineTxBytes = 0L
            prevRxBytes = 0L
            prevTxBytes = 0L
            prevTimestampMs = 0L
            nativeBaselineInitialized = false
            rateBaselineStale = false
            trafficStatsFlow.value = null
        }
    }

    fun refreshTrafficStats() {
        val now = MonotonicClock.elapsedRealtimeMs()

        // 优先走 JNI 无锁原子读取（统一覆盖 VPN 与 proxyOnly 模式，微秒级且零 Socket/JSON 开销）
        val nativeStats = M2mProcessManager.queryTrafficStats()
        if (nativeStats != null && nativeStats.size >= 4) {
            applyNativeTrafficStats(
                upRate = nativeStats[0],
                downRate = nativeStats[1],
                upTotal = nativeStats[2],
                downTotal = nativeStats[3],
                now = now,
            )
            return
        }

        // 兼容旧版 .so：回退到 vpnbridge 32 字节本地 Socket 统计或本地 REST API
        val bridgeStats = M2mBridgeProcessManager.queryStats()
        if (bridgeStats != null) {
            computeTrafficStats(bridgeStats.rxBytes, bridgeStats.txBytes, now)
            return
        }

        val apiPair = fetchTrafficFromApi()
        if (apiPair != null) {
            computeTrafficStats(apiPair.first, apiPair.second, now)
            return
        }

        val iface = tunInterfaceName ?: return
        val pair = readTrafficFromProcNetDev(iface) ?: return
        computeTrafficStats(pair.first, pair.second, now)
    }

    internal fun applyNativeTrafficStats(
        upRate: Long,
        downRate: Long,
        upTotal: Long,
        downTotal: Long,
        now: Long = MonotonicClock.elapsedRealtimeMs(),
    ): Unit = synchronized(stateLock) {
        if (!nativeBaselineInitialized) {
            nativeBaselineInitialized = true
            baselineRxBytes = downTotal.coerceAtLeast(0L)
            baselineTxBytes = upTotal.coerceAtLeast(0L)
            prevRxBytes = baselineRxBytes
            prevTxBytes = baselineTxBytes
            prevTimestampMs = now
            trafficStatsFlow.value =
                M2mTrafficStats(
                    totalRxBytes = 0L,
                    totalTxBytes = 0L,
                    rxSpeed = downRate.coerceAtLeast(0L),
                    txSpeed = upRate.coerceAtLeast(0L),
                )
            return
        }
        val safeDown = downTotal.coerceAtLeast(0L)
        val safeUp = upTotal.coerceAtLeast(0L)
        // 若核心重启导致累计值回零，自动重设基线避免总计归零后一直为 0
        if (safeDown < baselineRxBytes) baselineRxBytes = 0L
        if (safeUp < baselineTxBytes) baselineTxBytes = 0L
        trafficStatsFlow.value =
            M2mTrafficStats(
                totalRxBytes = (safeDown - baselineRxBytes).coerceAtLeast(0L),
                totalTxBytes = (safeUp - baselineTxBytes).coerceAtLeast(0L),
                rxSpeed = downRate.coerceAtLeast(0L),
                txSpeed = upRate.coerceAtLeast(0L),
            )
        prevRxBytes = safeDown
        prevTxBytes = safeUp
        prevTimestampMs = now
        rateBaselineStale = false
    }

    internal fun computeTrafficStats(rx: Long, tx: Long, now: Long): Unit = synchronized(stateLock) {
        if (prevTimestampMs == 0L) {
            baselineRxBytes = rx
            baselineTxBytes = tx
            prevRxBytes = rx
            prevTxBytes = tx
            prevTimestampMs = now
            rateBaselineStale = false
            trafficStatsFlow.value = M2mTrafficStats(
                totalRxBytes = 0L,
                totalTxBytes = 0L,
            )
            return
        }
        val elapsed = now - prevTimestampMs
        val rxDelta = (rx - prevRxBytes).coerceAtLeast(0)
        val txDelta = (tx - prevTxBytes).coerceAtLeast(0)
        val canComputeRate = !rateBaselineStale && elapsed in 1L..MAX_RATE_WINDOW_MS
        val rxSpeed = if (canComputeRate) rxDelta * 1000 / elapsed else 0L
        val txSpeed = if (canComputeRate) txDelta * 1000 / elapsed else 0L
        trafficStatsFlow.value = M2mTrafficStats(
            totalRxBytes = (rx - baselineRxBytes).coerceAtLeast(0),
            totalTxBytes = (tx - baselineTxBytes).coerceAtLeast(0),
            rxSpeed = rxSpeed,
            txSpeed = txSpeed,
        )
        prevRxBytes = rx
        prevTxBytes = tx
        prevTimestampMs = now
        rateBaselineStale = false
    }

    fun logTrafficStats() {
        val iface = tunInterfaceName ?: return
        val pair = readTrafficFromProcNetDev(iface) ?: return
        val (rx, tx) = pair
        LogManager.logDebug(
            "VPN",
            "Traffic: ↓${formatBytes(rx)} ↑${formatBytes(tx)} | Session: ↓${formatBytes((rx - baselineRxBytes).coerceAtLeast(0))} ↑${formatBytes((tx - baselineTxBytes).coerceAtLeast(0))}",
        )
    }

    private fun fetchTrafficFromApi(): Pair<Long, Long>? {
        val port = apiPort
        if (port == 0) return null
        // 优先从轻量 /traffic 流式接口读取首行汇总字段，避免 proxyOnly 模式下每秒全量序列化 /connections
        fetchTrafficFromStreamEndpoint(port)?.let { return it }
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("http://127.0.0.1:$port/connections")
            conn = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 2000
            conn.readTimeout = 2000
            if (apiSecret.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer $apiSecret")
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val down = json.optLong("downloadTotal", -1)
            val up = json.optLong("uploadTotal", -1)
            if (down >= 0 && up >= 0) Pair(down, up) else null
        } catch (e: Exception) {
            Log.w("VPN", "API traffic fetch failed: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun fetchTrafficFromStreamEndpoint(port: Int): Pair<Long, Long>? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("http://127.0.0.1:$port/traffic")
            conn = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 1500
            conn.readTimeout = 2500
            if (apiSecret.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer $apiSecret")
            }
            val line = conn.inputStream.bufferedReader().use { it.readLine() } ?: return null
            parseTrafficStreamLine(line)
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    companion object {
        private const val MAX_RATE_WINDOW_MS = 10_000L

        internal fun parseTrafficStreamLine(line: String): Pair<Long, Long>? {
            return runCatching {
                val json = JSONObject(line)
                val down = json.optLong("downTotal", -1L)
                val up = json.optLong("upTotal", -1L)
                if (down >= 0L && up >= 0L) Pair(down, up) else null
            }.getOrNull()
        }

        internal fun parseProcNetDevLine(line: String, iface: String): Pair<Long, Long>? {
            val trimmed = line.trim()
            val prefix = "$iface:"
            if (!trimmed.startsWith(prefix)) return null
            // 先按冒号切分再按空白分词，兼容大流量时 "tun0:1234567890 ..." 冒号后无空格格式
            val fields = trimmed.substring(prefix.length).trim().split(Regex("\\s+"))
            if (fields.size <= 8) return null
            val rxBytes = fields[0].toLongOrNull() ?: return null
            val txBytes = fields[8].toLongOrNull() ?: return null
            return Pair(rxBytes, txBytes)
        }

        fun readTrafficFromProcNetDev(iface: String): Pair<Long, Long>? {
            return try {
                val file = File("/proc/net/dev")
                if (!file.exists() || !file.canRead()) return null
                val content = BufferedReader(FileReader(file)).use { it.readText() }
                for (line in content.lines()) {
                    parseProcNetDevLine(line, iface)?.let { return it }
                }
                null
            } catch (e: Exception) {
                LogManager.logWarn("VPN", "Failed to read /proc/net/dev: ${e.message}")
                null
            }
        }

        fun formatBytes(bytes: Long): String {
            return when {
                bytes < 1024 -> "$bytes B"
                bytes < 1024 * 1024 -> String.format("%.1f KB", bytes / 1024.0)
                bytes < 1024 * 1024 * 1024 -> String.format("%.1f MB", bytes / (1024.0 * 1024))
                else -> String.format("%.1f GB", bytes / (1024.0 * 1024 * 1024))
            }
        }
    }
}
