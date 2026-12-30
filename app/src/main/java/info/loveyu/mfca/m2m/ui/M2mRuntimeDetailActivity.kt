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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.ui.theme.MfcaTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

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
    val controller = rememberM2mRuntimeDetailController(scope, snackbarHostState)
    val tabs = listOf("策略组", "Provider", "连接", "DNS")
    var selectedTab by remember { mutableIntStateOf(if (requestedTabIndex in 0..3) requestedTabIndex else 0) }
    LaunchedEffect(requestedTabIndex) {
        if (requestedTabIndex in 0..3) {
            selectedTab = requestedTabIndex
            onConsumeRequestedTab()
        }
    }
    val m2mState by M2mManager.state.collectAsStateWithLifecycle()
    val apiReady = remember(m2mState.runtimeStatus, m2mState.runningCandidateName) { M2mManager.isApiReady() }

    LaunchedEffect(selectedTab, apiReady) {
        if (!apiReady) return@LaunchedEffect
        when (selectedTab) {
            0 -> controller.loadProxies()
            1 -> controller.loadProviders()
            2 -> controller.loadConnections(showSpinner = controller.connections == null, reportError = true)
        }
    }

    LaunchedEffect(selectedTab, controller.connectionsPolling, lifecycleOwner) {
        if (selectedTab != 2 || !controller.connectionsPolling) return@LaunchedEffect
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                delay(2000)
                controller.pollConnectionsOnce()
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
                        IconButton(onClick = { controller.connectionsPolling = !controller.connectionsPolling }) {
                            Icon(
                                imageVector = if (controller.connectionsPolling) Icons.Default.Pause else Icons.Default.PlayArrow,
                                contentDescription = if (controller.connectionsPolling) "暂停轮询" else "恢复轮询",
                            )
                        }
                    }
                    if (selectedTab != 3) {
                        IconButton(
                            onClick = {
                                when (selectedTab) {
                                    0 -> controller.loadProxies()
                                    1 -> controller.loadProviders()
                                    2 -> controller.loadConnections(showSpinner = true, reportError = true)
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
                    Tab(selected = selectedTab == index, onClick = { selectedTab = index }, text = { Text(title) })
                }
            }
            if (!apiReady && selectedTab != 3) {
                Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Text(
                        text = "m2m 核心未运行或本地 API 尚未就绪",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                return@Column
            }
            when (selectedTab) {
                0 -> M2mProxiesTab(
                    proxies = controller.proxies,
                    isLoading = controller.proxiesLoading,
                    testingNames = controller.testingNames,
                    onSelectProxy = controller::selectProxy,
                    onTestDelay = { name -> controller.runDelayTest(name, controller::loadProxies) },
                )
                1 -> M2mProvidersDetailTab(
                    providers = controller.providers,
                    isLoading = controller.providersLoading,
                    busyMap = controller.providerBusy,
                    testingNames = controller.testingNames,
                    onUpdateProvider = controller::updateProvider,
                    onHealthcheck = controller::healthcheckProvider,
                    onTestNode = { name -> controller.runDelayTest(name, controller::loadProviders) },
                )
                2 -> M2mConnectionsTab(
                    snapshot = controller.connections,
                    isLoading = controller.connectionsLoading,
                    onCloseOne = controller::closeConnection,
                    onCloseAll = controller::closeAllConnections,
                )
                3 -> M2mDnsTab(apiReady = apiReady, onShowMessage = controller::showMessage)
            }
        }
    }
}
