package info.loveyu.mfca.m2m.ui

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mConnectionsSnapshot
import info.loveyu.mfca.m2m.models.M2mProviderDetail
import info.loveyu.mfca.m2m.models.M2mProviderType
import info.loveyu.mfca.m2m.models.M2mProxyInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 代理与连接详情页状态控制器：集中管理策略组、Provider 与连接列表的单飞取消加载与交互动作。
 */
@Stable
internal class M2mRuntimeDetailController(
    private val scope: CoroutineScope,
    private val snackbarHostState: SnackbarHostState,
) {
    var proxies by mutableStateOf<List<M2mProxyInfo>>(emptyList())
        private set
    var proxiesLoading by mutableStateOf(false)
        private set
    val testingNames = mutableStateMapOf<String, Boolean>()

    var providers by mutableStateOf<List<M2mProviderDetail>>(emptyList())
        private set
    var providersLoading by mutableStateOf(false)
        private set
    val providerBusy = mutableStateMapOf<String, Boolean>()

    var connections by mutableStateOf<M2mConnectionsSnapshot?>(null)
        private set
    var connectionsLoading by mutableStateOf(false)
        private set
    var connectionsPolling by mutableStateOf(true)

    private var proxiesJob: Job? = null
    private var providersJob: Job? = null
    private var connectionsJob: Job? = null

    fun loadProxies() {
        if (!M2mManager.isApiReady()) return
        proxiesJob?.cancel()
        proxiesJob =
            scope.launch {
                val self = coroutineContext[Job]
                proxiesLoading = true
                try {
                    withContext(Dispatchers.IO) { M2mManager.fetchProxies() }
                        .onSuccess { proxies = it }
                        .onFailure { snackbarHostState.showSnackbar(it.message ?: "读取策略组失败") }
                } finally {
                    if (proxiesJob === self) proxiesLoading = false
                }
            }
    }

    fun loadProviders() {
        if (!M2mManager.isApiReady()) return
        providersJob?.cancel()
        providersJob =
            scope.launch {
                val self = coroutineContext[Job]
                providersLoading = true
                try {
                    withContext(Dispatchers.IO) { M2mManager.fetchProviderDetails() }
                        .onSuccess { providers = it }
                        .onFailure { snackbarHostState.showSnackbar(it.message ?: "读取 Provider 失败") }
                } finally {
                    if (providersJob === self) providersLoading = false
                }
            }
    }

    fun loadConnections(showSpinner: Boolean = false, reportError: Boolean = false) {
        if (!M2mManager.isApiReady()) return
        connectionsJob?.cancel()
        connectionsJob =
            scope.launch {
                val self = coroutineContext[Job]
                if (showSpinner) connectionsLoading = true
                try {
                    withContext(Dispatchers.IO) { M2mManager.fetchConnections() }
                        .onSuccess { connections = it }
                        .onFailure {
                            if (reportError) snackbarHostState.showSnackbar(it.message ?: "读取连接列表失败")
                        }
                } finally {
                    if (showSpinner && connectionsJob === self) connectionsLoading = false
                }
            }
    }

    suspend fun pollConnectionsOnce() {
        if (!M2mManager.isApiReady()) return
        withContext(Dispatchers.IO) { M2mManager.fetchConnections() }
            .onSuccess { connections = it }
    }

    fun selectProxy(group: String, node: String) {
        scope.launch {
            withContext(Dispatchers.IO) { M2mManager.selectProxy(group, node) }
                .onSuccess {
                    snackbarHostState.showSnackbar("已切换 $group -> $node")
                    loadProxies()
                }
                .onFailure { snackbarHostState.showSnackbar(it.message ?: "切换失败") }
        }
    }

    fun runDelayTest(name: String, onSuccess: () -> Unit) {
        if (testingNames[name] == true) return
        testingNames[name] = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { M2mManager.testProxyDelay(name) }
                    .onSuccess { delayMs ->
                        snackbarHostState.showSnackbar("$name: ${delayMs}ms")
                        onSuccess()
                    }
                    .onFailure { snackbarHostState.showSnackbar("$name 测速失败: ${it.message ?: ""}") }
            } finally {
                testingNames.remove(name)
            }
        }
    }

    fun updateProvider(name: String, type: M2mProviderType) {
        if (providerBusy[name] == true) return
        providerBusy[name] = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { M2mManager.updateProvider(name, type) }
                    .onSuccess {
                        snackbarHostState.showSnackbar("已更新 $name")
                        loadProviders()
                    }
                    .onFailure { snackbarHostState.showSnackbar(it.message ?: "更新失败") }
            } finally {
                providerBusy.remove(name)
            }
        }
    }

    fun healthcheckProvider(name: String) {
        if (providerBusy[name] == true) return
        providerBusy[name] = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { M2mManager.healthcheckProvider(name) }
                    .onSuccess {
                        snackbarHostState.showSnackbar("$name 测速完成")
                        loadProviders()
                    }
                    .onFailure { snackbarHostState.showSnackbar(it.message ?: "测速失败") }
            } finally {
                providerBusy.remove(name)
            }
        }
    }

    fun closeConnection(id: String) {
        scope.launch {
            withContext(Dispatchers.IO) { M2mManager.closeConnection(id) }
                .onSuccess { loadConnections() }
                .onFailure { snackbarHostState.showSnackbar(it.message ?: "关闭失败") }
        }
    }

    fun closeAllConnections() {
        scope.launch {
            withContext(Dispatchers.IO) { M2mManager.closeAllConnections() }
                .onSuccess {
                    snackbarHostState.showSnackbar("已关闭全部连接")
                    loadConnections()
                }
                .onFailure { snackbarHostState.showSnackbar(it.message ?: "关闭失败") }
        }
    }

    fun showMessage(msg: String) {
        scope.launch { snackbarHostState.showSnackbar(msg) }
    }
}

@Composable
internal fun rememberM2mRuntimeDetailController(
    scope: CoroutineScope,
    snackbarHostState: SnackbarHostState,
): M2mRuntimeDetailController =
    remember(scope, snackbarHostState) { M2mRuntimeDetailController(scope, snackbarHostState) }
