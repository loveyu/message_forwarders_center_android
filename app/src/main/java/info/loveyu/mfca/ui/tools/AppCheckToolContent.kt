@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.tools.AppCheckRunResult
import info.loveyu.mfca.tools.AppCheckTarget
import info.loveyu.mfca.tools.AppCheckTargetResult
import info.loveyu.mfca.tools.OngoingAppItem

/** 程序运行状态工具页顶栏。 */
@Composable
internal fun AppCheckTopBar(
    runResult: AppCheckRunResult?,
    visibleOngoingCount: Int,
    allOngoingCount: Int,
    onBack: () -> Unit,
) {
    TopAppBar(
        title = {
            Column {
                Text("程序运行状态")
                runResult?.let {
                    Text(
                        text = "清单 ${it.results.size} · 常驻 $visibleOngoingCount/$allOngoingCount · ${formatToolTime(it.checkedAtMs)}",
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
}

/** 程序运行状态工具页底栏操作条。 */
@Composable
internal fun AppCheckBottomBar(
    hasActiveFilter: Boolean,
    canExport: Boolean,
    loading: Boolean,
    onOpenFilter: () -> Unit,
    onExport: () -> Unit,
    onCreate: () -> Unit,
    onExecuteCheck: () -> Unit,
) {
    ToolBottomActionBar {
        OutlinedButton(
            onClick = onOpenFilter,
            contentPadding = PaddingValues(horizontal = 10.dp),
        ) {
            Icon(Icons.Default.FilterList, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text(if (hasActiveFilter) "筛选*" else "筛选")
        }
        ToolExportIconButton(enabled = canExport, onClick = onExport)
        OutlinedButton(
            onClick = onCreate,
            contentPadding = PaddingValues(horizontal = 10.dp),
        ) { Text("新增") }
        Button(
            onClick = onExecuteCheck,
            enabled = !loading,
            modifier = Modifier.weight(1f),
        ) {
            if (loading) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(6.dp))
            }
            Text("执行检查")
        }
    }
}

/** 程序运行状态工具页主体列表：权限提示、配置托管监控、本地检查结果、当前常驻应用。 */
@Composable
internal fun AppCheckToolContentList(
    runResult: AppCheckRunResult?,
    monitorItems: List<AppMonitorItemView>,
    visibleOngoing: List<OngoingAppItem>,
    allOngoingCount: Int,
    existingPackages: Set<String>,
    loading: Boolean,
    modifier: Modifier = Modifier,
    onGrantNotificationAccess: () -> Unit,
    onGrantStorageAccess: () -> Unit,
    onMonitorAction: (AppMonitorItemView, String) -> Unit,
    onCopyTargetResult: (AppCheckTargetResult) -> Unit,
    onToggleTargetEnabled: (AppCheckTarget) -> Unit,
    onEditTarget: (AppCheckTarget) -> Unit,
    onDeleteTarget: (AppCheckTarget) -> Unit,
    onCopyOngoingApp: (OngoingAppItem) -> Unit,
    onQuickAddOngoingApp: (OngoingAppItem) -> Unit,
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (runResult != null && !runResult.notificationAccessEnabled) {
            item {
                PermissionHintBanner(
                    text = "未开启通知使用权，无法检测常驻前台通知（仍可检测安装/强停/文件/端口）",
                    onGrant = onGrantNotificationAccess,
                )
            }
        }
        val needsStorage =
            runResult != null &&
                !runResult.storagePermissionGranted &&
                runResult.results.any { it.target.filePathTemplate.isNotBlank() }
        if (needsStorage) {
            item {
                PermissionHintBanner(
                    text = "未开启所有文件访问权限，无法检测外部存储中的目标文件",
                    onGrant = onGrantStorageAccess,
                )
            }
        }
        if (monitorItems.isNotEmpty()) {
            item {
                Text(
                    text = "配置托管监控 (${monitorItems.size} · YAML 只读)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            items(monitorItems, key = { "mon-${it.inputName}-${it.id}" }) { mon ->
                AppMonitorTargetCard(
                    item = mon,
                    onRecheck = { onMonitorAction(mon, "recheck") },
                    onTestWarning = { onMonitorAction(mon, "warning") },
                    onTestOnline = { onMonitorAction(mon, "online") },
                    onClearSnooze = { onMonitorAction(mon, "clear_snooze") },
                )
            }
        }
        val results = runResult?.results.orEmpty()
        if (results.isNotEmpty()) {
            item {
                Text(
                    text = "本地检查清单 (${results.size} · 后台每 5m 自动巡检并通知异常/失效)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        if (results.isEmpty() && monitorItems.isEmpty() && !loading) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "暂无检查项。点击底部「新增」自定义监控，或从下方常驻应用中一键加入。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(14.dp),
                    )
                }
            }
        }
        items(results, key = { it.target.id }) { item ->
            AppCheckResultCard(
                item = item,
                onClick = { onCopyTargetResult(item) },
                onToggleEnabled = { onToggleTargetEnabled(item.target) },
                onEdit = { onEditTarget(item.target) },
                onDelete = { onDeleteTarget(item.target) },
            )
        }
        if (visibleOngoing.isNotEmpty()) {
            item {
                Text(
                    text = "当前常驻应用 (${visibleOngoing.size}/$allOngoingCount)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
            items(visibleOngoing, key = { "ongoing-${it.packageName}" }) { app ->
                OngoingAppCard(
                    item = app,
                    alreadyAdded = app.packageName in existingPackages,
                    onClick = { onCopyOngoingApp(app) },
                    onAdd = { onQuickAddOngoingApp(app) },
                )
            }
        }
    }
}
