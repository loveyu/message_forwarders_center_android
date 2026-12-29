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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DataObject
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.notification.CapturedNotificationRecord
import info.loveyu.mfca.notification.TimeRange
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val CAPTURED_STATUS_OPTIONS: List<Pair<String?, String>> =
    listOf(
        null to "全部",
        CapturedNotificationRecord.STATUS_FORWARDED to "已转发",
        CapturedNotificationRecord.STATUS_IGNORED to "已忽略",
        CapturedNotificationRecord.STATUS_DEDUPED to "已去重",
        CapturedNotificationRecord.STATUS_DROPPED to "已拦截",
    )

internal fun capturedStatusLabel(status: String): String =
    when (status) {
        CapturedNotificationRecord.STATUS_IGNORED -> "已忽略"
        CapturedNotificationRecord.STATUS_DEDUPED -> "已去重"
        CapturedNotificationRecord.STATUS_DROPPED -> "已拦截"
        else -> "已转发"
    }

/**
 * 捕获通知筛选底部弹窗：支持时间范围、处理状态与来源应用筛选。
 */
@Composable
internal fun CapturedFilterBottomSheet(
    selectedStatus: String?,
    onStatusSelect: (String?) -> Unit,
    appOptions: List<Pair<String, String>>,
    selectedPackage: String?,
    onPackageSelect: (String?) -> Unit,
    selectedTimeRange: TimeRange,
    onTimeRangeSelect: (TimeRange) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(text = "筛选捕获通知", style = MaterialTheme.typography.titleMedium)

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

                HorizontalDivider()

                FilterChipSection(
                    title = "处理状态",
                    options = CAPTURED_STATUS_OPTIONS,
                    selected = selectedStatus,
                    onSelect = onStatusSelect,
                )

                if (appOptions.isNotEmpty()) {
                    HorizontalDivider()
                    FilterChipSection(
                        title = "来源应用",
                        options = listOf(null to "全部") + appOptions.map { it.first to it.second },
                        selected = selectedPackage,
                        onSelect = onPackageSelect,
                    )
                }
            }

            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedButton(onClick = onReset, modifier = Modifier.weight(1f)) {
                    Text("重置")
                }
                Button(onClick = onDismiss, modifier = Modifier.weight(1f)) {
                    Text("完成")
                }
            }
        }
    }
}

/**
 * 捕获通知详情底部弹窗：展示完整内容与元信息，并提供复制、打开应用及系统通知屏蔽跳转。
 */
@Composable
internal fun CapturedDetailBottomSheet(
    record: CapturedNotificationRecord,
    onCopyText: () -> Unit,
    onCopyJson: () -> Unit,
    onLaunchApp: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onFilterByApp: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val timeText =
        remember(record.postTime) {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(record.postTime))
        }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                AppIconBadge(packageName = record.packageName, appName = record.appName)
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = record.appName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "${capturedStatusLabel(record.status)} · $timeText",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            SelectionContainer {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (record.title.isNotBlank()) {
                        Text(
                            text = record.title,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }

                    if (record.content.isNotBlank()) {
                        Text(
                            text = record.content,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }

                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "包名: ${record.packageName}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "NotifyId: ${record.notifyId}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(onClick = onCopyText, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(4.dp))
                    Text("复制文本")
                }
                OutlinedButton(onClick = onCopyJson, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Default.DataObject, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(4.dp))
                    Text("复制 JSON")
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(onClick = onLaunchApp, modifier = Modifier.weight(1f)) {
                    Icon(
                        Icons.AutoMirrored.Filled.OpenInNew,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.size(4.dp))
                    Text("打开应用")
                }
                OutlinedButton(onClick = onOpenAppSettings, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Default.Tune, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(4.dp))
                    Text("系统通知设置")
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                TextButton(onClick = onFilterByApp) {
                    Icon(Icons.Default.FilterList, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(4.dp))
                    Text("只看此应用")
                }
                TextButton(onClick = onDelete) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.error,
                    )
                    Spacer(Modifier.size(4.dp))
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}
