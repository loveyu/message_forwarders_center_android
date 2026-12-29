@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.m2m.ui

import android.app.Activity
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mConnectionsSnapshot
import info.loveyu.mfca.m2m.models.M2mProviderDetail
import info.loveyu.mfca.m2m.models.M2mProviderType
import info.loveyu.mfca.m2m.models.M2mProxyInfo
import info.loveyu.mfca.ui.theme.MfcaTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** m2m 运行时代理、Provider 节点明细与活跃连接管理页面。 */
class M2mRuntimeDetailActivity : ComponentActivity() {
    companion object {
        const val EXTRA_INITIAL_TAB = "initial_tab"

        fun parseTabIndex(raw: String?): Int? {
            val normalized = raw?.trim()?.lowercase() ?: return null
            normalized.toIntOrNull()?.takeIf { it in 0..3 }?.let { return it }
            return when (normalized) {
                "proxies", "proxy", "groups" -> 0
                "providers", "provider" -> 1
                "connections", "connection", "conn" -> 2
                "dns" -> 3
                else -> null
            }
        }
    }

    private var requestedTabIndex by mutableIntStateOf(-1)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedTabIndex = parseTabIndex(intent?.getStringExtra(EXTRA_INITIAL_TAB)) ?: -1
        setContent {
            MfcaTheme {
                M2mRuntimeDetailScreen(
                    requestedTabIndex = requestedTabIndex,
                    onConsumeRequestedTab = { requestedTabIndex = -1 },
                )
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        parseTabIndex(intent.getStringExtra(EXTRA_INITIAL_TAB))?.let { requestedTabIndex = it }
    }
}

@Composable
private fun M2mRuntimeDetailScreen(
    requestedTabIndex: Int = -1,
    onConsumeRequestedTab: () -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val tabs = listOf("策略组", "Provider", "连接", "DNS")
    var selectedTab by remember { mutableIntStateOf(if (requestedTabIndex in 0..3) requestedTabIndex else 0) }
    LaunchedEffect(requestedTabIndex) {
        if (requestedTabIndex in 0..3) {
            selectedTab = requestedTabIndex
            onConsumeRequestedTab()
        }
    }
    var apiReady by remember { mutableStateOf(M2mManager.isApiReady()) }

    var proxies by remember { mutableStateOf<List<M2mProxyInfo>>(emptyList()) }
    var proxiesLoading by remember { mutableStateOf(false) }
    val testingNames = remember { mutableStateMapOf<String, Boolean>() }

    var providers by remember { mutableStateOf<List<M2mProviderDetail>>(emptyList()) }
    var providersLoading by remember { mutableStateOf(false) }
    val providerBusy = remember { mutableStateMapOf<String, Boolean>() }

    var connections by remember { mutableStateOf<M2mConnectionsSnapshot?>(null) }
    var connectionsLoading by remember { mutableStateOf(false) }
    var connectionsPolling by remember { mutableStateOf(true) }

    fun loadProxies() {
        apiReady = M2mManager.isApiReady()
        if (!apiReady) return
        scope.launch {
            proxiesLoading = true
            val res = withContext(Dispatchers.IO) { M2mManager.fetchProxies() }
            res.onSuccess { proxies = it }
                .onFailure { snackbarHostState.showSnackbar(it.message ?: "读取策略组失败") }
            proxiesLoading = false
        }
    }

    fun loadProviders() {
        apiReady = M2mManager.isApiReady()
        if (!apiReady) return
        scope.launch {
            providersLoading = true
            val res = withContext(Dispatchers.IO) { M2mManager.fetchProviderDetails() }
            res.onSuccess { providers = it }
                .onFailure { snackbarHostState.showSnackbar(it.message ?: "读取 Provider 失败") }
            providersLoading = false
        }
    }

    fun loadConnections(showSpinner: Boolean = false, reportError: Boolean = false) {
        apiReady = M2mManager.isApiReady()
        if (!apiReady) return
        scope.launch {
            if (showSpinner) connectionsLoading = true
            val res = withContext(Dispatchers.IO) { M2mManager.fetchConnections() }
            res.onSuccess { connections = it }
                .onFailure {
                    if (reportError) snackbarHostState.showSnackbar(it.message ?: "读取连接列表失败")
                }
            if (showSpinner) connectionsLoading = false
        }
    }

    fun runDelayTest(name: String, onSuccess: () -> Unit) {
        if (testingNames[name] == true) return
        testingNames[name] = true
        scope.launch {
            val res = withContext(Dispatchers.IO) { M2mManager.testProxyDelay(name) }
            testingNames.remove(name)
            res.onSuccess { delayMs ->
                    snackbarHostState.showSnackbar("$name: ${delayMs}ms")
                    onSuccess()
                }
                .onFailure {
                    snackbarHostState.showSnackbar("$name 测速失败: ${it.message ?: ""}")
                }
        }
    }

    // 切换 Tab 时按需拉取
    LaunchedEffect(selectedTab) {
        apiReady = M2mManager.isApiReady()
        if (!apiReady) return@LaunchedEffect
        when (selectedTab) {
            0 -> loadProxies()
            1 -> loadProviders()
            2 -> loadConnections(showSpinner = connections == null, reportError = true)
        }
    }

    // 仅连接 Tab、页面处于前台且未暂停时 2s 轮询
    LaunchedEffect(selectedTab, connectionsPolling, lifecycleOwner) {
        if (selectedTab != 2 || !connectionsPolling) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                delay(2000)
                if (M2mManager.isApiReady()) {
                    val res = withContext(Dispatchers.IO) { M2mManager.fetchConnections() }
                    res.onSuccess { connections = it }
                }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("代理与连接") },
                navigationIcon = {
                    IconButton(onClick = { (context as? Activity)?.finish() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    if (selectedTab == 2) {
                        IconButton(onClick = { connectionsPolling = !connectionsPolling }) {
                            Icon(
                                imageVector =
                                    if (connectionsPolling) Icons.Default.Pause
                                    else Icons.Default.PlayArrow,
                                contentDescription = if (connectionsPolling) "暂停轮询" else "恢复轮询",
                            )
                        }
                    }
                    if (selectedTab != 3) {
                        IconButton(
                            onClick = {
                                when (selectedTab) {
                                    0 -> loadProxies()
                                    1 -> loadProviders()
                                    2 -> loadConnections(showSpinner = true, reportError = true)
                                }
                            },
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = "刷新")
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            PrimaryTabRow(selectedTabIndex = selectedTab) {
                tabs.forEachIndexed { index, title ->
                    Tab(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        text = { Text(title) },
                    )
                }
            }

            if (!apiReady) {
                Box(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "m2m 核心未运行或本地 API 尚未就绪",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                return@Column
            }

            when (selectedTab) {
                0 ->
                    M2mProxiesTab(
                        proxies = proxies,
                        isLoading = proxiesLoading,
                        testingNames = testingNames,
                        onSelectProxy = { group, node ->
                            scope.launch {
                                val res =
                                    withContext(Dispatchers.IO) {
                                        M2mManager.selectProxy(group, node)
                                    }
                                res.onSuccess {
                                        snackbarHostState.showSnackbar("已切换 $group -> $node")
                                        loadProxies()
                                    }
                                    .onFailure {
                                        snackbarHostState.showSnackbar(it.message ?: "切换失败")
                                    }
                            }
                        },
                        onTestDelay = { name -> runDelayTest(name, ::loadProxies) },
                    )
                1 ->
                    M2mProvidersDetailTab(
                        providers = providers,
                        isLoading = providersLoading,
                        busyMap = providerBusy,
                        testingNames = testingNames,
                        onUpdateProvider = { name, type: M2mProviderType ->
                            providerBusy[name] = true
                            scope.launch {
                                val res =
                                    withContext(Dispatchers.IO) {
                                        M2mManager.updateProvider(name, type)
                                    }
                                providerBusy.remove(name)
                                res.onSuccess {
                                        snackbarHostState.showSnackbar("已更新 $name")
                                        loadProviders()
                                    }
                                    .onFailure {
                                        snackbarHostState.showSnackbar(it.message ?: "更新失败")
                                    }
                            }
                        },
                        onHealthcheck = { name ->
                            providerBusy[name] = true
                            scope.launch {
                                val res =
                                    withContext(Dispatchers.IO) {
                                        M2mManager.healthcheckProvider(name)
                                    }
                                providerBusy.remove(name)
                                res.onSuccess {
                                        snackbarHostState.showSnackbar("$name 测速完成")
                                        loadProviders()
                                    }
                                    .onFailure {
                                        snackbarHostState.showSnackbar(it.message ?: "测速失败")
                                    }
                            }
                        },
                        onTestNode = { name -> runDelayTest(name, ::loadProviders) },
                    )
                2 ->
                    M2mConnectionsTab(
                        snapshot = connections,
                        isLoading = connectionsLoading,
                        onCloseOne = { id ->
                            scope.launch {
                                val res =
                                    withContext(Dispatchers.IO) { M2mManager.closeConnection(id) }
                                res.onSuccess { loadConnections() }
                                    .onFailure {
                                        snackbarHostState.showSnackbar(it.message ?: "关闭失败")
                                    }
                            }
                        },
                        onCloseAll = {
                            scope.launch {
                                val res =
                                    withContext(Dispatchers.IO) {
                                        M2mManager.closeAllConnections()
                                    }
                                res.onSuccess {
                                        snackbarHostState.showSnackbar("已关闭全部连接")
                                        loadConnections()
                                    }
                                    .onFailure {
                                        snackbarHostState.showSnackbar(it.message ?: "关闭失败")
                                    }
                            }
                        },
                    )
                3 ->
                    M2mDnsTab(
                        onShowMessage = { msg ->
                            scope.launch { snackbarHostState.showSnackbar(msg) }
                        },
                    )
            }
        }
    }
}
