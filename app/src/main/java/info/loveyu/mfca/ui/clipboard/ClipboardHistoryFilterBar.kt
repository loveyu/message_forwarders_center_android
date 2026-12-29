package info.loveyu.mfca.ui.clipboard

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.clipboard.ClipboardHistoryDbHelper
import info.loveyu.mfca.clipboard.ClipboardNotificationHelper
import info.loveyu.mfca.clipboard.ClipboardRecord
import info.loveyu.mfca.ui.component.LinkPickerSheet
import info.loveyu.mfca.ui.component.openUrl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 剪贴板历史列表筛选维度。 */
internal enum class ClipboardFilter(val key: String, val label: String) {
    ALL("all", "全部"),
    PINNED("pinned", "置顶"),
    JSON("json", "JSON"),
    YAML("yaml", "YAML"),
    MARKDOWN("markdown", "Markdown"),
    HTML("html", "HTML"),
    TEXT("text", "文本"),
    ;

    val contentTypeParam: String?
        get() = if (this in setOf(JSON, YAML, MARKDOWN, HTML, TEXT)) key else null

    companion object {
        fun parseOrNull(raw: String?): ClipboardFilter? {
            val normalized = raw?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.key == normalized }
        }
    }
}

/** 顶部横向可滚动筛选 Chip 栏，仅展示存在记录的分类与当前匹配计数。 */
@Composable
internal fun ClipboardHistoryFilterBar(
    selectedFilter: ClipboardFilter,
    typeCounts: Map<String, Int>,
    pinnedCount: Int,
    totalCount: Int,
    searchKeyword: String,
    onSelectFilter: (ClipboardFilter) -> Unit,
    onClearSearch: () -> Unit,
) {
    val visibleFilters =
        remember(typeCounts, pinnedCount, selectedFilter) {
            buildList {
                add(ClipboardFilter.ALL to null)
                if (pinnedCount > 0 || selectedFilter == ClipboardFilter.PINNED) {
                    add(ClipboardFilter.PINNED to pinnedCount)
                }
                listOf(
                        ClipboardFilter.JSON,
                        ClipboardFilter.YAML,
                        ClipboardFilter.MARKDOWN,
                        ClipboardFilter.HTML,
                        ClipboardFilter.TEXT,
                    )
                    .forEach { filter ->
                        val cnt = typeCounts[filter.key] ?: 0
                        if (cnt > 0 || selectedFilter == filter) {
                            add(filter to cnt)
                        }
                    }
            }
        }

    // 仅存在单一纯文本分类且无置顶/无搜索时无需额外占位，保持列表极致紧凑
    if (visibleFilters.size <= 2 && searchKeyword.isBlank() && selectedFilter == ClipboardFilter.ALL) {
        return
    }

    Row(
        modifier =
            Modifier.fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        visibleFilters.forEach { (filter, count) ->
            val selected = filter == selectedFilter
            val text =
                when {
                    filter == ClipboardFilter.ALL -> "全部 ($totalCount)"
                    count != null && count > 0 -> "${filter.label} ($count)"
                    else -> filter.label
                }
            FilterPill(
                label = text,
                selected = selected,
                onClick = { onSelectFilter(if (selected && filter != ClipboardFilter.ALL) ClipboardFilter.ALL else filter) },
            )
        }
        if (searchKeyword.isNotBlank()) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.tertiaryContainer,
                modifier = Modifier.clip(RoundedCornerShape(16.dp)).clickable(onClick = onClearSearch),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = "搜索: $searchKeyword",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                    Icon(
                        Icons.Default.Close,
                        contentDescription = "清除搜索",
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                }
            }
        }
    }
}

@Composable
private fun FilterPill(label: String, selected: Boolean, onClick: () -> Unit) {
    val bg =
        if (selected) MaterialTheme.colorScheme.primaryContainer
        else MaterialTheme.colorScheme.surfaceContainerHigh
    val fg =
        if (selected) MaterialTheme.colorScheme.onPrimaryContainer
        else MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = bg,
        modifier = Modifier.clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = fg,
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
        )
    }
}

/** 剪贴板历史页弹窗与链接选择器集中托管，保持主列表文件精简。 */
@Composable
internal fun ClipboardHistoryOverlays(
    context: Context,
    dbHelper: ClipboardHistoryDbHelper,
    scope: CoroutineScope,
    linkPickerUrls: List<String>,
    pendingDeleteRecord: ClipboardRecord?,
    showTimeCleanDialog: Boolean,
    showPasswordCleanDialog: Boolean,
    showVerificationCodeCleanDialog: Boolean,
    onDismissLinks: () -> Unit,
    onDismissDelete: () -> Unit,
    onDismissTimeClean: () -> Unit,
    onDismissPasswordClean: () -> Unit,
    onDismissVerificationClean: () -> Unit,
) {
    if (linkPickerUrls.isNotEmpty()) {
        LinkPickerSheet(
            urls = linkPickerUrls,
            onUrlClick = { url ->
                onDismissLinks()
                openUrl(context, url)
            },
            onDismiss = onDismissLinks,
        )
    }
    pendingDeleteRecord?.let { target ->
        AlertDialog(
            onDismissRequest = onDismissDelete,
            title = { Text("确认删除") },
            text = { Text("确定要删除这条剪贴板历史记录吗？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDismissDelete()
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                if (target.notificationPinned) {
                                    target.notificationId?.let { nid ->
                                        ClipboardNotificationHelper.unpinNotification(context, nid)
                                    }
                                }
                                dbHelper.deleteById(target.id)
                            }
                        }
                    },
                ) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = onDismissDelete) { Text("取消") } },
        )
    }
    val onCleaned: (Int) -> Unit = { deleted ->
        Toast.makeText(context, "已清理 $deleted 条记录", Toast.LENGTH_SHORT).show()
    }
    if (showTimeCleanDialog) TimeCleanDialog(dbHelper, scope, onDismissTimeClean, onCleaned)
    if (showPasswordCleanDialog) PasswordCleanDialog(dbHelper, scope, onDismissPasswordClean, onCleaned)
    if (showVerificationCodeCleanDialog) {
        VerificationCodeCleanDialog(dbHelper, scope, onDismissVerificationClean, onCleaned)
    }
}
