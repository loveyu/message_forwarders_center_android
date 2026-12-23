package info.loveyu.mfca.ui.component

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import info.loveyu.mfca.input.appmonitor.AppMonitorRegistry
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.syncthing.SyncthingPluginManager
import info.loveyu.mfca.tools.LocalAppCheckScheduler
import info.loveyu.mfca.util.network.NetworkChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** 组件与网络摘要异步快照结果。 */
data class ComponentSnapshotData(
    val components: List<ComponentStatus> = emptyList(),
    val networkSubtitle: String = "",
    val isServiceRunning: Boolean = false,
)

private const val STATS_DEBOUNCE_MS = 300L

/**
 * 在后台 [Dispatchers.IO] 异步采集组件状态与网络摘要，避免 Compose 主线程同步磁盘与网卡枚举。
 *
 * - 首次加载、配置变更、网络状态变化或手动刷新时立即采集；
 * - 仅由消息收发触发的高频 [ForwardService.statsVersion] 变化会做 300ms 合并节流。
 */
@Composable
fun rememberComponentSnapshotState(
    includeExtensions: Boolean = true,
    loadNetworkSubtitle: Boolean = false,
    manualRefreshTick: Int = 0,
): ComponentSnapshotData {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }

    val networkStateVersion by LinkManager.networkStateVersion.collectAsState()
    val statsVersion by ForwardService.statsVersion.collectAsState()
    val loadedConfig by ForwardService.configFlow.collectAsState()
    val localAppCheckVersion by LocalAppCheckScheduler.stateVersion.collectAsState()
    val appMonitorVersion by AppMonitorRegistry.stateVersion.collectAsState()
    val syncthingVersion by SyncthingPluginManager.stateVersion.collectAsState()

    var snapshot by remember { mutableStateOf(ComponentSnapshotData()) }
    var hasLoadedOnce by remember { mutableStateOf(false) }
    var lastImmediateKey by remember { mutableStateOf<List<Any?>?>(null) }

    LaunchedEffect(
        networkStateVersion,
        loadedConfig,
        statsVersion,
        localAppCheckVersion,
        appMonitorVersion,
        syncthingVersion,
        manualRefreshTick,
        includeExtensions,
        loadNetworkSubtitle,
    ) {
        val currentImmediateKey =
            listOf(
                networkStateVersion,
                loadedConfig,
                localAppCheckVersion,
                appMonitorVersion,
                syncthingVersion,
                manualRefreshTick,
            )
        val isStatsOnlyUpdate = hasLoadedOnce && currentImmediateKey == lastImmediateKey
        if (isStatsOnlyUpdate) {
            delay(STATS_DEBOUNCE_MS)
        }

        val loaded =
            withContext(Dispatchers.IO) {
                val running = ForwardService.isRunning
                val shouldQueryComponents =
                    running || loadedConfig != null || includeExtensions
                val components =
                    if (shouldQueryComponents) {
                        getAllComponentStatuses(appContext, includeExtensions = includeExtensions)
                    } else {
                        emptyList()
                    }
                val subtitle =
                    if (loadNetworkSubtitle) {
                        buildNetworkSubtitle(appContext)
                    } else {
                        ""
                    }
                ComponentSnapshotData(
                    components = components,
                    networkSubtitle = subtitle,
                    isServiceRunning = running,
                )
            }

        snapshot = loaded
        hasLoadedOnce = true
        lastImmediateKey = currentImmediateKey
    }

    return snapshot
}

private fun buildNetworkSubtitle(context: Context): String {
    val snap = NetworkChecker.getCurrentSnapshot(context)
    return buildString {
        append(snap.networkType ?: "无网络")
        snap.ssid?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
        snap.ipAddress?.takeIf { it.isNotBlank() }?.let { append(" ($it)") }
    }
}

// ── 详情弹窗关联跳转导航栈（自动跳过热重载失效的历史项） ──

/** 从历史栈末尾回溯第一个仍存在于 [existingKeys] 的目标键，避免悬空历史直接关闭弹窗。 */
internal fun resolveBackNavigationTarget(
    history: List<String>,
    existingKeys: Set<String>,
): Pair<String?, List<String>> {
    for (idx in history.indices.reversed()) {
        val candidate = history[idx]
        if (candidate in existingKeys) {
            return candidate to history.subList(0, idx)
        }
    }
    return null to emptyList()
}

@Stable
class ComponentDetailNavigator {
    var selectedKey by mutableStateOf<String?>(null)
        private set

    var history by mutableStateOf<List<String>>(emptyList())
        private set

    fun openRoot(key: String) {
        history = emptyList()
        selectedKey = key
    }

    fun navigateTo(targetKey: String) {
        if (targetKey == selectedKey) return
        selectedKey?.let { current -> history = history + current }
        selectedKey = targetKey
    }

    fun navigateBack(allComponents: List<ComponentStatus>) {
        val existingKeys = allComponents.mapTo(HashSet(allComponents.size)) { it.key }
        val (target, remaining) = resolveBackNavigationTarget(history, existingKeys)
        selectedKey = target
        history = remaining
    }

    fun canNavigateBack(allComponents: List<ComponentStatus>): Boolean {
        if (history.isEmpty()) return false
        val existingKeys = allComponents.mapTo(HashSet(allComponents.size)) { it.key }
        return history.any { it in existingKeys }
    }

    fun dismiss() {
        selectedKey = null
        history = emptyList()
    }
}

@Composable
fun rememberComponentDetailNavigator(): ComponentDetailNavigator =
    remember { ComponentDetailNavigator() }
