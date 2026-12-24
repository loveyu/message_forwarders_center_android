package info.loveyu.mfca.ui.notification

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.notification.NotifyRecord

/** 通知记录卡片图标位（有图展示圆角图标，无图展示占位徽章）。 */
@Composable
internal fun NotifyRecordCardIcon(iconBitmap: Bitmap?) {
    if (iconBitmap != null) {
        Image(
            bitmap = iconBitmap.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier.padding(top = 2.dp).size(40.dp).clip(RoundedCornerShape(8.dp)),
        )
    } else {
        Box(
            modifier =
                Modifier.padding(top = 2.dp)
                    .size(40.dp)
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Default.Notifications,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** 通知记录卡片长按菜单与删除确认弹窗。 */
@Composable
internal fun NotifyRecordCardMenus(
    record: NotifyRecord,
    urls: List<String>,
    showMenu: Boolean,
    showDeleteDialog: Boolean,
    onDismissMenu: () -> Unit,
    onRequestDelete: () -> Unit,
    onDismissDeleteDialog: () -> Unit,
    onCopy: () -> Unit,
    onOpenLink: () -> Unit,
    onFilterByRule: ((String) -> Unit)?,
    onFilterByOutput: ((String) -> Unit)?,
    onDelete: () -> Unit,
) {
    DropdownMenu(
        expanded = showMenu,
        onDismissRequest = onDismissMenu,
    ) {
        DropdownMenuItem(
            text = { Text("复制内容") },
            onClick = {
                onDismissMenu()
                onCopy()
            },
            leadingIcon = {
                Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
            },
        )
        if (urls.isNotEmpty()) {
            DropdownMenuItem(
                text = { Text(if (urls.size == 1) "打开链接" else "打开链接 (${urls.size})") },
                onClick = {
                    onDismissMenu()
                    onOpenLink()
                },
                leadingIcon = {
                    Icon(Icons.Default.Link, contentDescription = null, modifier = Modifier.size(18.dp))
                },
            )
        }
        val rule = record.sourceRule?.takeIf { it.isNotBlank() }
        if (rule != null && onFilterByRule != null) {
            DropdownMenuItem(
                text = { Text("只看此规则") },
                onClick = {
                    onDismissMenu()
                    onFilterByRule(rule)
                },
                leadingIcon = {
                    Icon(Icons.Default.FilterList, contentDescription = null, modifier = Modifier.size(18.dp))
                },
            )
        }
        if (record.outputName.isNotBlank() && onFilterByOutput != null) {
            DropdownMenuItem(
                text = { Text("只看此输出") },
                onClick = {
                    onDismissMenu()
                    onFilterByOutput(record.outputName)
                },
                leadingIcon = {
                    Icon(Icons.Default.FilterList, contentDescription = null, modifier = Modifier.size(18.dp))
                },
            )
        }
        DropdownMenuItem(
            text = { Text("删除", color = MaterialTheme.colorScheme.error) },
            onClick = {
                onDismissMenu()
                onRequestDelete()
            },
            leadingIcon = {
                Icon(
                    Icons.Default.Delete,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.error,
                )
            },
        )
    }

    if (showDeleteDialog) {
        AlertDialog(
            onDismissRequest = onDismissDeleteDialog,
            title = { Text("删除通知") },
            text = { Text("确定要删除这条通知记录吗？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDismissDeleteDialog()
                        onDelete()
                    },
                ) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissDeleteDialog) { Text("取消") }
            },
        )
    }
}
