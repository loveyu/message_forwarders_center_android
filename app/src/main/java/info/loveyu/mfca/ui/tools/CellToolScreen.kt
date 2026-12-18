@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.tools

import android.Manifest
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
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.tools.CellScanResult
import info.loveyu.mfca.tools.CellTowerScanTool
import info.loveyu.mfca.tools.ToolExportFormat
import info.loveyu.mfca.tools.ToolExportFormatter
import info.loveyu.mfca.tools.ToolItemCopyFormatter
import info.loveyu.mfca.util.network.CellTowerInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun CellToolScreen(
    permissionRefreshTick: Int,
    onBack: () -> Unit,
    onRequestPermissions: (Array<String>) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var result by remember { mutableStateOf<CellScanResult?>(null) }
    var loading by remember { mutableStateOf(false) }
    var copySheet by remember { mutableStateOf<Pair<String, List<ToolExportFormat>>?>(null) }

    fun triggerScan(active: Boolean) {
        if (loading) return
        scope.launch {
            loading = true
            result = withContext(Dispatchers.IO) { CellTowerScanTool.scan(context, activeRefresh = active) }
            loading = false
        }
    }

    LaunchedEffect(permissionRefreshTick) { triggerScan(active = true) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("基站扫描")
                        result?.let {
                            Text(
                                text = "主 ${it.registeredCount} / 共 ${it.totalCount} · ${formatToolTime(it.scannedAtMs)}",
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
                    enabled = result?.items?.isNotEmpty() == true,
                    onClick = {
                        result?.let { snap ->
                            copySheet = "导出基站扫描结果" to ToolExportFormatter.buildCellExports(snap)
                        }
                    },
                    contentPadding = PaddingValues(horizontal = 12.dp),
                ) {
                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("导出")
                }
                OutlinedButton(
                    onClick = { triggerScan(false) },
                    enabled = !loading,
                    contentPadding = PaddingValues(horizontal = 12.dp),
                ) { Text("读缓存") }
                Button(
                    onClick = { triggerScan(true) },
                    enabled = !loading,
                    modifier = Modifier.weight(1f),
                ) {
                    if (loading) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(6.dp))
                    }
                    Text("扫描基站")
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
                            text = "需要精确位置与电话状态权限才能读取基站信息",
                            onGrant = {
                                onRequestPermissions(
                                    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.READ_PHONE_STATE),
                                )
                            },
                        )
                    }
                } else if (!snap.note.isNullOrBlank()) {
                    item {
                        Text(snap.note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
                    }
                }
            }
            items(result?.items.orEmpty()) { tower ->
                CellTowerCard(
                    tower = tower,
                    onClick = {
                        copySheet = "复制基站 ${tower.id}" to ToolItemCopyFormatter.buildCellItemCopies(tower)
                    },
                )
            }
        }
    }

    copySheet?.let { (title, formats) ->
        ToolExportBottomSheet(title = title, formats = formats, onDismiss = { copySheet = null })
    }
}

@Composable
private fun CellTowerCard(tower: CellTowerInfo, onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = if (tower.registered) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
            else MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                SmallBadge(tower.type, highlight = tower.registered)
                Spacer(Modifier.width(6.dp))
                Text(
                    text = tower.id,
                    style = MaterialTheme.typography.titleSmall,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                SmallBadge(if (tower.registered) "主小区" else "邻区", highlight = tower.registered)
                Spacer(Modifier.width(4.dp))
                SmallBadge("${tower.dbm ?: "?"} dBm")
            }
            val meta =
                buildList {
                    if (tower.cellId > 0L) add("CI=${tower.cellId}")
                    tower.tacOrLac?.let { add("TAC/LAC=$it") }
                    tower.pciOrPsc?.let { add("PCI=$it") }
                    val plmn = if (!tower.mcc.isNullOrBlank() && !tower.mnc.isNullOrBlank()) "${tower.mcc}-${tower.mnc}" else null
                    val op = listOfNotNull(tower.operatorName, plmn?.let { "($it)" }).joinToString(" ")
                    if (op.isNotEmpty()) add(op)
                }.joinToString(" · ")
            if (meta.isNotEmpty()) {
                Text(meta, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
