@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.tools

import android.Manifest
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
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.tools.BluetoothScanSnapshot
import info.loveyu.mfca.tools.BluetoothScanTool
import info.loveyu.mfca.tools.ToolExportFormat
import info.loveyu.mfca.tools.ToolExportFormatter
import info.loveyu.mfca.tools.ToolItemCopyFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun BluetoothToolScreen(
    permissionRefreshTick: Int,
    onBack: () -> Unit,
    onRequestPermissions: (Array<String>) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf<BluetoothScanSnapshot?>(null) }
    var selectedMode by remember { mutableStateOf("all") }
    var hideUnnamed by remember { mutableStateOf(true) }
    var query by remember { mutableStateOf("") }
    var showFilterSheet by remember { mutableStateOf(false) }
    var copySheet by remember { mutableStateOf<Pair<String, List<ToolExportFormat>>?>(null) }

    suspend fun refreshSnapshot() {
        snapshot = withContext(Dispatchers.IO) { BluetoothScanTool.getSnapshot(context) }
    }

    LaunchedEffect(permissionRefreshTick) { refreshSnapshot() }

    LaunchedEffect(snapshot?.scanning) {
        while (snapshot?.scanning == true) {
            delay(1_000L)
            refreshSnapshot()
        }
    }

    val snap = snapshot
    val q = query.trim().lowercase()
    val filteredDiscovered =
        remember(snap, hideUnnamed, q) {
            snap?.discoveredDevices.orEmpty().filter { dev ->
                (!hideUnnamed || !dev.name.isNullOrBlank()) &&
                    (q.isEmpty() || (dev.name?.lowercase()?.contains(q) == true) || dev.address.lowercase().contains(q))
            }
        }
    val filteredBonded =
        remember(snap, q) {
            snap?.bondedDevices.orEmpty().filter { dev ->
                q.isEmpty() || (dev.name?.lowercase()?.contains(q) == true) || dev.address.lowercase().contains(q)
            }
        }
    val hiddenUnnamed = snap?.discoveredDevices.orEmpty().count { it.name.isNullOrBlank() }
    val hasActiveFilter = query.isNotBlank() || !hideUnnamed || selectedMode != "all"

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("蓝牙扫描")
                        snap?.let {
                            Text(
                                text = "发现 ${filteredDiscovered.size}/${it.discoveredDevices.size} · 配对 ${it.bondedDevices.size} · ${formatToolTime(it.updatedAtMs)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
            )
        },
        bottomBar = {
            ToolBottomActionBar {
                OutlinedButton(
                    onClick = { showFilterSheet = true },
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    Icon(Icons.Default.FilterList, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(if (hasActiveFilter) "筛选*" else "筛选")
                }
                ToolExportIconButton(
                    enabled =
                        snap != null &&
                            (snap.connectedDevices.isNotEmpty() || filteredDiscovered.isNotEmpty() || filteredBonded.isNotEmpty()),
                    onClick = {
                        snap?.let { s ->
                            copySheet =
                                "导出蓝牙扫描结果" to
                                    ToolExportFormatter.buildBluetoothExports(s, filteredDiscovered, filteredBonded)
                        }
                    },
                )
                OutlinedButton(
                    onClick = { scope.launch { refreshSnapshot() } },
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) { Text("刷新") }
                if (snap?.scanning == true) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                snapshot = withContext(Dispatchers.IO) { BluetoothScanTool.stopScan(context) }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("停止") }
                } else {
                    Button(
                        onClick = {
                            scope.launch {
                                snapshot =
                                    withContext(Dispatchers.IO) {
                                        BluetoothScanTool.startScan(context, mode = selectedMode, requestedDurationMs = 8_000L)
                                    }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("扫描 (8s)") }
                }
            }
        },
    ) { innerPadding ->
        Column(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            if (snap?.scanning == true) {
                val progress = (snap.elapsedMs.toFloat() / snap.durationMs.coerceAtLeast(1L)).coerceIn(0f, 1f)
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            }
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (snap != null && (!snap.connectPermissionGranted || !snap.scanPermissionGranted)) {
                    item {
                        PermissionHintBanner(
                            text = "需要蓝牙连接与扫描权限（BLUETOOTH_CONNECT / BLUETOOTH_SCAN）",
                            onGrant = {
                                onRequestPermissions(
                                    arrayOf(
                                        Manifest.permission.BLUETOOTH_CONNECT,
                                        Manifest.permission.BLUETOOTH_SCAN,
                                        Manifest.permission.ACCESS_FINE_LOCATION,
                                    ),
                                )
                            },
                        )
                    }
                } else if (!snap?.error.isNullOrBlank()) {
                    item {
                        Text(snap?.error.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
                if (snap != null && snap.connectedDevices.isNotEmpty()) {
                    item { BtSectionHeader("当前已连接 (${snap.connectedDevices.size})") }
                    items(snap.connectedDevices, key = { "conn-${it.address}" }) { dev ->
                        BluetoothDeviceCard(dev) {
                            copySheet = "复制 ${dev.name ?: dev.address}" to ToolItemCopyFormatter.buildBluetoothItemCopies(dev)
                        }
                    }
                }
                if (snap != null && filteredDiscovered.isNotEmpty()) {
                    item { BtSectionHeader("主动扫描发现 (${filteredDiscovered.size}/${snap.discoveredDevices.size})") }
                    items(filteredDiscovered, key = { "disc-${it.address}" }) { dev ->
                        BluetoothDeviceCard(dev) {
                            copySheet = "复制 ${dev.name ?: dev.address}" to ToolItemCopyFormatter.buildBluetoothItemCopies(dev)
                        }
                    }
                }
                if (snap != null && filteredBonded.isNotEmpty()) {
                    item { BtSectionHeader("系统已配对 (${filteredBonded.size})") }
                    items(filteredBonded, key = { "bond-${it.address}" }) { dev ->
                        BluetoothDeviceCard(dev) {
                            copySheet = "复制 ${dev.name ?: dev.address}" to ToolItemCopyFormatter.buildBluetoothItemCopies(dev)
                        }
                    }
                }
            }
        }
    }

    if (showFilterSheet) {
        ModalBottomSheet(onDismissRequest = { showFilterSheet = false }) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("蓝牙筛选与扫描模式", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    TextButton(
                        onClick = {
                            query = ""
                            hideUnnamed = true
                            selectedMode = "all"
                        },
                    ) { Text("重置") }
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    label = { Text("关键字（设备名称 / MAC）") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "隐藏未命名设备" + if (hiddenUnnamed > 0) "（已隐藏 $hiddenUnnamed）" else "",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(checked = hideUnnamed, onCheckedChange = { hideUnnamed = it })
                }
                Text("扫描模式", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("all" to "BLE + 经典", "ble" to "仅 BLE", "classic" to "仅经典").forEach { (m, label) ->
                        FilterChip(selected = selectedMode == m, onClick = { selectedMode = m }, label = { Text(label) })
                    }
                }
                Button(onClick = { showFilterSheet = false }, modifier = Modifier.fillMaxWidth()) { Text("完成") }
            }
        }
    }

    copySheet?.let { (title, formats) ->
        ToolExportBottomSheet(title = title, formats = formats, onDismiss = { copySheet = null })
    }
}
