@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.tools

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.FactCheck
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CellTower
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Http
import androidx.compose.material.icons.filled.NetworkPing
import androidx.compose.material.icons.filled.Route
import androidx.compose.material.icons.filled.Timeline
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.R
import info.loveyu.mfca.tools.BluetoothScanTool
import info.loveyu.mfca.ui.main.ConfigPermissionHelper
import info.loveyu.mfca.ui.terminal.TerminalActivity
import info.loveyu.mfca.ui.theme.MfcaTheme

/** 实用工具箱：首页展示工具列表，点选后进入对应工具全屏页面，把屏幕空间留给内容展示。 */
class ToolsActivity : ComponentActivity() {
    companion object {
        const val EXTRA_INITIAL_ROUTE = "initial_route"
        const val EXTRA_SYNCTHING_TAB = "syncthing_tab"
        const val ROUTE_HUB = "__HUB__"
        const val ROUTE_APP_CHECK = "APP_CHECK"
        const val ROUTE_SYNCTHING = "SYNCTHING"
    }

    private var requestedRoute by mutableStateOf<String?>(null)
    private var requestedSyncthingTab by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestedRoute = intent?.getStringExtra(EXTRA_INITIAL_ROUTE)
        requestedSyncthingTab = intent?.getStringExtra(EXTRA_SYNCTHING_TAB)
        setContent {
            MfcaTheme {
                ToolsHubHost(
                    activity = this,
                    requestedRouteName = requestedRoute,
                    requestedSyncthingTab = requestedSyncthingTab,
                    onConsumeRequestedRoute = { requestedRoute = null },
                    onFinish = { finish() },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra(EXTRA_SYNCTHING_TAB)?.let { requestedSyncthingTab = it }
        intent.getStringExtra(EXTRA_INITIAL_ROUTE)?.let { requestedRoute = it }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
            BluetoothScanTool.stopScan(this)
        }
    }
}

private enum class ToolRoute(
    val title: String,
    val description: String,
    val icon: ImageVector,
) {
    TERMINAL("本地终端", "交互式 Shell（PTY + xterm）及 Termux 专用包命令调用", Icons.Default.Build),
    SYNCTHING("Syncthing 同步", "独立进程文件同步服务、内嵌 Web GUI 与备份导入导出", SyncthingSyncIcon),
    WIFI("Wi-Fi 扫描", "扫描周边热点，支持按 SSID / 路由器聚合、频段与信道查看", Icons.Default.Wifi),
    BLUETOOTH("蓝牙扫描", "查看已连接/已配对设备，异步扫描 BLE 与经典蓝牙", Icons.Default.Bluetooth),
    CELL("基站扫描", "主动刷新主服务小区与可见物理邻区（NR / LTE / WCDMA / GSM）", Icons.Default.CellTower),
    APP_CHECK("程序运行状态", "检查应用强停态、常驻通知、文件更新与本地 TCP 端口", Icons.AutoMirrored.Filled.FactCheck),
    DNS("DNS 工具", "支持系统 DNS、UDP 服务器、DoH（可选代理）及 M2M 本地 API 查询", Icons.Default.Dns),
    PING("Ping 工具", "支持 ICMP Ping 与 TCPing（可选 HTTP/SOCKS5 代理）", Icons.Default.NetworkPing),
    TRACEROUTE("Traceroute 工具", "逐跳追踪目标路由路径与每跳耗时", Icons.Default.Route),
    MTR("MTR 工具", "持续逐跳统计丢包率与延迟（Last / Avg / Best / Wrst）", Icons.Default.Timeline),
    CURL("curl 工具", "HTTP/HTTPS 请求调试，支持自定义头/Body 与可选代理访问", Icons.Default.Http),
}

@Composable
private fun ToolsHubHost(
    activity: ComponentActivity,
    requestedRouteName: String?,
    requestedSyncthingTab: String?,
    onConsumeRequestedRoute: () -> Unit,
    onFinish: () -> Unit,
) {
    var activeRouteName by rememberSaveable {
        mutableStateOf(
            requestedRouteName?.takeIf { name -> ToolRoute.entries.any { it.name == name } },
        )
    }
    var openedDirectly by rememberSaveable {
        mutableStateOf(requestedRouteName?.let { name -> ToolRoute.entries.any { it.name == name } } == true)
    }
    androidx.compose.runtime.LaunchedEffect(requestedRouteName) {
        if (requestedRouteName == ToolsActivity.ROUTE_HUB) {
            activeRouteName = null
            openedDirectly = false
            onConsumeRequestedRoute()
            return@LaunchedEffect
        }
        val valid = requestedRouteName?.takeIf { name -> ToolRoute.entries.any { it.name == name } }
        if (valid != null) {
            activeRouteName = valid
            openedDirectly = true
            onConsumeRequestedRoute()
        }
    }
    val activeRoute = activeRouteName?.let { name -> ToolRoute.entries.firstOrNull { it.name == name } }
    var permissionRefreshTick by remember { mutableIntStateOf(0) }

    val permLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            permissionRefreshTick++
            val denied = results.filterValues { !it }.keys.toList()
            if (denied.isNotEmpty()) {
                ConfigPermissionHelper.showSettingsGuideIfPermanentlyDenied(activity, denied)
            }
        }

    val backToList: () -> Unit = {
        if (activeRoute == ToolRoute.BLUETOOTH) {
            BluetoothScanTool.stopScan(activity)
        }
        if (openedDirectly) {
            onFinish()
        } else {
            activeRouteName = null
        }
    }

    BackHandler(enabled = activeRoute != null) { backToList() }

    when (activeRoute) {
        null ->
            ToolsListScreen(
                onBack = onFinish,
                onOpen = { route ->
                    if (route == ToolRoute.TERMINAL) {
                        activity.startActivity(Intent(activity, TerminalActivity::class.java))
                    } else {
                        openedDirectly = false
                        activeRouteName = route.name
                    }
                },
            )
        ToolRoute.TERMINAL -> Unit
        ToolRoute.SYNCTHING -> SyncthingToolScreen(onBack = backToList, initialTab = requestedSyncthingTab)
        ToolRoute.WIFI ->
            WifiToolScreen(
                permissionRefreshTick = permissionRefreshTick,
                onBack = backToList,
                onRequestPermissions = { permLauncher.launch(it) },
            )
        ToolRoute.BLUETOOTH ->
            BluetoothToolScreen(
                permissionRefreshTick = permissionRefreshTick,
                onBack = backToList,
                onRequestPermissions = { permLauncher.launch(it) },
            )
        ToolRoute.CELL ->
            CellToolScreen(
                permissionRefreshTick = permissionRefreshTick,
                onBack = backToList,
                onRequestPermissions = { permLauncher.launch(it) },
            )
        ToolRoute.APP_CHECK -> AppCheckToolScreen(onBack = backToList)
        ToolRoute.DNS -> DnsToolScreen(onBack = backToList)
        ToolRoute.PING -> PingToolScreen(onBack = backToList)
        ToolRoute.TRACEROUTE -> TracerouteToolScreen(onBack = backToList)
        ToolRoute.MTR -> MtrToolScreen(onBack = backToList)
        ToolRoute.CURL -> CurlToolScreen(onBack = backToList)
    }
}

@Composable
private fun ToolsListScreen(onBack: () -> Unit, onOpen: (ToolRoute) -> Unit) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.tools_hub_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(ToolRoute.entries) { route ->
                Card(
                    modifier = Modifier.fillMaxWidth().clickable { onOpen(route) },
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = route.icon,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(28.dp),
                        )
                        Spacer(Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(route.title, style = MaterialTheme.typography.titleMedium)
                            Text(
                                text = route.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}
