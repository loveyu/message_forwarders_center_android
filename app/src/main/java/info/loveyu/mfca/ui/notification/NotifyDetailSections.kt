package info.loveyu.mfca.ui.notification

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import info.loveyu.mfca.notification.NotifyRecord
import info.loveyu.mfca.ui.component.SyntaxLanguage
import info.loveyu.mfca.ui.component.formatAbsoluteTime
import info.loveyu.mfca.ui.component.rememberAsyncHighlightedCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// ── 可折叠详细信息卡片 ──

/** 可折叠的通知元信息卡片，完整展示路由、渠道与标识字段并支持选中复制。 */
@Composable
internal fun NotifyMetadataCard(
    record: NotifyRecord,
    expanded: Boolean,
    onToggle: () -> Unit,
    onOpenChannelSettings: () -> Unit,
) {
    val rows =
        remember(record) {
            buildList {
                add("创建时间" to formatAbsoluteTime(record.createdAt))
                add("通知渠道" to record.channel)
                add("输出名称" to record.outputName)
                record.sourceRule?.takeIf { it.isNotBlank() }?.let { add("来源规则" to it) }
                record.sourceInput?.takeIf { it.isNotBlank() }?.let { add("来源输入" to it) }
                record.tag?.takeIf { it.isNotBlank() }?.let { add("Tag" to it) }
                record.group?.takeIf { it.isNotBlank() }?.let { add("Group" to it) }
                val flags =
                    listOfNotNull(
                            if (record.popup) "弹窗提醒" else null,
                            if (record.persistent) "常驻通知" else null,
                        )
                        .joinToString(" / ")
                if (flags.isNotEmpty()) add("提醒方式" to flags)
                add("记录 ID" to "#${record.id} (NotifyId: ${record.notifyId})")
                record.iconUrl?.takeIf { it.isNotBlank() }?.let { add("图标地址" to it) }
            }
        }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            CollapsibleSectionHeader(title = "详细信息", expanded = expanded, onToggle = onToggle)
            if (expanded) {
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = 14.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                )
                SelectionContainer {
                    Column(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        rows.forEach { (label, value) ->
                            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.width(74.dp),
                                )
                                Text(
                                    text = value,
                                    style = MaterialTheme.typography.bodySmall.copy(lineHeight = 18.sp),
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, bottom = 6.dp),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onOpenChannelSettings) { Text("打开系统渠道设置") }
                }
            }
        }
    }
}

// ── 可折叠原始数据卡片 ──

/** 可折叠的原始数据卡片，仅在展开时按需格式化并异步高亮，避免首帧主线程解析大 JSON 卡顿。 */
@Composable
internal fun NotifyRawDataCard(
    rawData: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    onCopyRawData: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            CollapsibleSectionHeader(
                title = "原始数据",
                expanded = expanded,
                onToggle = onToggle,
                trailing = {
                    if (expanded) {
                        TextButton(onClick = onCopyRawData) {
                            Icon(
                                Icons.Default.ContentCopy,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                            )
                            Spacer(Modifier.size(4.dp))
                            Text("复制", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                },
            )
            if (expanded) {
                val formatted by
                    produceState(
                        initialValue = if (rawData.length <= 16_384) formatRawData(rawData) else rawData,
                        rawData,
                    ) {
                        if (rawData.length > 16_384) {
                            value = withContext(Dispatchers.Default) { formatRawData(rawData) }
                        }
                    }
                val highlighted = rememberAsyncHighlightedCode(formatted, SyntaxLanguage.AUTO)
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier =
                        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                ) {
                    SelectionContainer {
                        Text(
                            text = highlighted,
                            style =
                                MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 12.sp,
                                    lineHeight = 18.sp,
                                ),
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CollapsibleSectionHeader(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .clickable(onClick = onToggle)
                .padding(horizontal = 14.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            trailing?.invoke()
            Icon(
                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = if (expanded) "收起" else "展开",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
