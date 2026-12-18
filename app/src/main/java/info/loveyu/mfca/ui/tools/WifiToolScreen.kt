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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.tools.ToolExportFormat
import info.loveyu.mfca.tools.ToolExportFormatter
import info.loveyu.mfca.tools.ToolItemCopyFormatter
import info.loveyu.mfca.tools.WifiGrouping
import info.loveyu.mfca.tools.WifiScanResult
import info.loveyu.mfca.tools.WifiScanTool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun WifiToolScreen(
    permissionRefreshTick: Int,
    onBack: () -> Unit,
    onRequestPermissions: (Array<String>) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var result by remember { mutableStateOf<WifiScanResult?>(null) }
    var loading by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var groupMode by remember { mutableStateOf("ssid") }
    var bandFilter by remember { mutableStateOf("all") }
    var showFilterSheet by remember { mutableStateOf(false) }
    var copySheet by remember { mutableStateOf<Pair<String, List<ToolExportFormat>>?>(null) }
    val expandedMap = remember { mutableStateMapOf<String, Boolean>() }

    fun triggerScan(active: Boolean) {
        if (loading) return
        scope.launch {
            loading = true
            result = withContext(Dispatchers.IO) { WifiScanTool.scan(context, triggerActiveScan = active) }
            loading = false
        }
    }

    LaunchedEffect(permissionRefreshTick) { triggerScan(active = false) }

    val filtered =
        remember(result, query, bandFilter) {
            val q = query.trim().lowercase()
            result?.items.orEmpty().filter { item ->
                (bandFilter == "all" || item.band == bandFilter) &&
                    (
                        q.isEmpty() ||
                            (item.ssid?.lowercase()?.contains(q) == true) ||
                            item.bssid.lowercase().contains(q) ||
                            item.band.lowercase().contains(q) ||
                            (item.channel != null && "ch${item.channel}".contains(q))
                    )
            }
        }
    val groups =
        remember(filtered, groupMode) {
            when (groupMode) {
                "ssid" -> WifiGrouping.groupBySsid(filtered)
                "radio" -> WifiGrouping.groupByRadio(filtered)
                else -> emptyList()
            }
        }
    val hasActiveFilter = query.isNotBlank() || bandFilter != "all" || groupMode != "ssid"

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Wi-Fi 扫描")
                        result?.let { snap ->
                            val cnt = if (groupMode == "flat") "${filtered.size}/${snap.items.size}" else "${groups.size}组/${filtered.size} AP"
                            Text(
                                text = "$cnt · ${formatToolTime(snap.scannedAtMs)}",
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
                    enabled = result != null && filtered.isNotEmpty(),
                    onClick = {
                        result?.let { snap ->
                            copySheet =
                                "导出 Wi-Fi 扫描结果" to
                                    ToolExportFormatter.buildWifiExports(snap, filtered, groups, groupMode)
                        }
                    },
                )
                OutlinedButton(
                    onClick = { triggerScan(false) },
                    enabled = !loading,
                    contentPadding = PaddingValues(horizontal = 10.dp),
                ) {
                    Text("读缓存")
                }
                Button(
                    onClick = { triggerScan(true) },
                    enabled = !loading,
                    modifier = Modifier.weight(1f),
                ) {
                    if (loading) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(6.dp))
                    }
                    Text("扫描")
                }
            }
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            result?.let { snap ->
                if (!snap.locationPermissionGranted) {
                    item {
                        PermissionHintBanner(
                            text = "需要精确位置权限才能扫描周边 Wi-Fi",
                            onGrant = {
                                onRequestPermissions(
                                    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.NEARBY_WIFI_DEVICES),
                                )
                            },
                        )
                    }
                } else {
                    val ageMins = snap.latestSeenAtMs?.let { ((snap.scannedAtMs - it) / 60_000L).takeIf { m -> m >= 2L } }
                    val tip = listOfNotNull(snap.note, ageMins?.let { "缓存距今约 $it 分钟" }).joinToString(" · ")
                    if (tip.isNotEmpty()) {
                        item {
                            Text(tip, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                        }
                    }
                }
            }
            if (groupMode == "flat") {
                items(filtered, key = { it.bssid }) { item ->
                    WifiFlatCard(item) {
                        copySheet = "复制 ${item.ssid ?: item.bssid}" to ToolItemCopyFormatter.buildWifiItemCopies(item)
                    }
                }
            } else {
                items(groups, key = { it.key }) { group ->
                    val expanded = expandedMap[group.key] == true
                    WifiGroupCard(
                        group = group,
                        showSubSsid = groupMode == "radio",
                        expanded = expanded,
                        onToggle = { expandedMap[group.key] = !expanded },
                        onCopyGroup = { g ->
                            copySheet = "复制分组 ${g.title}" to ToolItemCopyFormatter.buildWifiGroupCopies(g, groupMode)
                        },
                        onCopyItem = { item ->
                            copySheet = "复制 ${item.ssid ?: item.bssid}" to ToolItemCopyFormatter.buildWifiItemCopies(item)
                        },
                    )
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
                    Text("Wi-Fi 筛选与分组", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    TextButton(
                        onClick = {
                            query = ""
                            groupMode = "ssid"
                            bandFilter = "all"
                        },
                    ) { Text("重置") }
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    label = { Text("关键字（SSID / BSSID / 信道）") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text("分组方式", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("ssid" to "按 SSID", "radio" to "按路由器", "flat" to "平铺").forEach { (m, label) ->
                        FilterChip(selected = groupMode == m, onClick = { groupMode = m }, label = { Text(label) })
                    }
                }
                Text("频段筛选", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("all" to "全部频段", "2.4G" to "2.4G", "5G" to "5G").forEach { (b, label) ->
                        FilterChip(selected = bandFilter == b, onClick = { bandFilter = b }, label = { Text(label) })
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

@Composable
internal fun ToolBottomActionBar(content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    Surface(tonalElevation = 3.dp, shadowElevation = 4.dp) {
        Row(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
        )
    }
}
