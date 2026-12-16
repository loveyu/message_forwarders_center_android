@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.notification

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Inbox
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.notification.TimeRange

/**
 * 通知管理主页面顶栏：提供筛选入口、捕获通知跳转、系统通知设置与清空操作。
 */
@Composable
fun NotifyHistoryTopBar(
    activeFilterCount: Int = 0,
    onFilterClick: () -> Unit,
    onOpenCaptured: () -> Unit,
    onOpenListenerSettings: () -> Unit,
    onOpenSystemSettings: () -> Unit,
    onClearClick: () -> Unit,
) {
    var showMenu by remember { mutableStateOf(false) }

    TopAppBar(
        title = { Text("通知管理") },
        actions = {
            IconButton(onClick = onFilterClick) {
                BadgedBox(
                    badge = {
                        if (activeFilterCount > 0) {
                            Badge { Text(activeFilterCount.toString()) }
                        }
                    },
                ) {
                    Icon(
                        imageVector = Icons.Default.FilterList,
                        contentDescription = "筛选",
                    )
                }
            }
            IconButton(onClick = { showMenu = true }) {
                Icon(
                    imageVector = Icons.Default.MoreVert,
                    contentDescription = "更多",
                )
            }
            DropdownMenu(
                expanded = showMenu,
                onDismissRequest = { showMenu = false },
            ) {
                DropdownMenuItem(
                    text = { Text("捕获通知") },
                    onClick = {
                        showMenu = false
                        onOpenCaptured()
                    },
                    leadingIcon = { Icon(Icons.Default.Inbox, contentDescription = null) },
                )
                DropdownMenuItem(
                    text = { Text("通知读取与屏蔽设置") },
                    onClick = {
                        showMenu = false
                        onOpenListenerSettings()
                    },
                    leadingIcon = {
                        Icon(Icons.Default.NotificationsActive, contentDescription = null)
                    },
                )
                DropdownMenuItem(
                    text = { Text("本应用通知设置") },
                    onClick = {
                        showMenu = false
                        onOpenSystemSettings()
                    },
                    leadingIcon = { Icon(Icons.Default.Tune, contentDescription = null) },
                )
                HorizontalDivider()
                DropdownMenuItem(
                    text = { Text("清空当前记录", color = MaterialTheme.colorScheme.error) },
                    onClick = {
                        showMenu = false
                        onClearClick()
                    },
                    leadingIcon = {
                        Icon(
                            Icons.Default.DeleteSweep,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                        )
                    },
                )
            }
        },
    )
}

/**
 * 推送通知筛选底部弹窗，支持时间范围、来源规则与输出名称筛选。
 */
@Composable
internal fun NotifyFilterBottomSheet(
    sourceRuleOptions: List<String>,
    selectedSourceRule: String?,
    onSourceRuleSelect: (String?) -> Unit,
    outputNameOptions: List<String>,
    selectedOutputName: String?,
    onOutputNameSelect: (String?) -> Unit,
    selectedTimeRange: TimeRange,
    onTimeRangeSelect: (TimeRange) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(text = "筛选通知", style = MaterialTheme.typography.titleMedium)

            Column(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                FilterChipSection(
                    title = "时间范围",
                    options = TimeRange.entries.map { it to it.label },
                    selected = selectedTimeRange,
                    onSelect = onTimeRangeSelect,
                )

                if (sourceRuleOptions.isNotEmpty()) {
                    HorizontalDivider()
                    FilterChipSection(
                        title = "来源规则",
                        options = listOf(null to "全部") + sourceRuleOptions.map { it to it },
                        selected = selectedSourceRule,
                        onSelect = onSourceRuleSelect,
                    )
                }

                if (outputNameOptions.isNotEmpty()) {
                    HorizontalDivider()
                    FilterChipSection(
                        title = "输出名称",
                        options = listOf(null to "全部") + outputNameOptions.map { it to it },
                        selected = selectedOutputName,
                        onSelect = onOutputNameSelect,
                    )
                }
            }

            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(
                    onClick = onReset,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("重置")
                }
                Button(
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                ) {
                    Text("完成")
                }
            }
        }
    }
}

/**
 * 通知历史清空确认弹窗。
 */
@Composable
internal fun ClearNotifyHistoryDialog(
    hasActiveFilter: Boolean,
    count: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val title = if (hasActiveFilter) "清空筛选记录" else "清空全部记录"
    val message =
        if (hasActiveFilter) {
            "确定要清空当前筛选条件下的 $count 条记录吗？此操作不可撤销。"
        } else {
            "确定要清空全部 $count 条通知记录吗？此操作不可撤销。"
        }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("清空", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消")
            }
        },
    )
}
