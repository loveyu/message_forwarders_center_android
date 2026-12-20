package info.loveyu.mfca.m2m.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.m2m.models.M2mProxyInfo

/** 策略组与代理节点状态 Tab。 */
@Composable
internal fun M2mProxiesTab(
    proxies: List<M2mProxyInfo>,
    isLoading: Boolean,
    testingNames: Map<String, Boolean>,
    onSelectProxy: (group: String, node: String) -> Unit,
    onTestDelay: (name: String) -> Unit,
) {
    val proxyByName = remember(proxies) { proxies.associateBy { it.name } }
    val groups = remember(proxies) { proxies.filter { it.isGroup }.sortedBy { it.name.lowercase() } }
    val expandedMap = remember { mutableStateMapOf<String, Boolean>() }

    Column(modifier = Modifier.fillMaxSize()) {
        if (isLoading) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (groups.isEmpty() && !isLoading) {
                item {
                    Text(
                        text = "暂无策略组信息",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(groups, key = { it.name }) { group ->
                val expanded = expandedMap[group.name] ?: false
                ElevatedCard(shape = RoundedCornerShape(12.dp)) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier =
                                Modifier.fillMaxWidth()
                                    .clickable { expandedMap[group.name] = !expanded }
                                    .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = group.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Surface(
                                        color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                        shape = RoundedCornerShape(6.dp),
                                    ) {
                                        Text(
                                            text = group.type,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier =
                                                Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                        )
                                    }
                                }
                                Text(
                                    text =
                                        buildString {
                                            append("当前: ${group.now.ifBlank { "-" }}")
                                            append(" · ${group.all.size} 项")
                                        },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(
                                onClick = { onTestDelay(group.name) },
                                modifier = Modifier.size(32.dp),
                            ) {
                                if (testingNames[group.name] == true) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                    )
                                } else {
                                    Icon(
                                        Icons.Default.Speed,
                                        contentDescription = "测速",
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                            Icon(
                                imageVector =
                                    if (expanded) Icons.Default.ExpandLess
                                    else Icons.Default.ExpandMore,
                                contentDescription = if (expanded) "收起" else "展开",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (expanded && group.all.isNotEmpty()) {
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                            )
                            Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                                group.all.forEach { memberName ->
                                    val member = proxyByName[memberName]
                                    val isCurrent = group.now == memberName
                                    ProxyNodeRow(
                                        name = memberName,
                                        type = member?.type ?: "",
                                        alive = member?.alive ?: true,
                                        delayMs = member?.lastDelay,
                                        isSelected = isCurrent,
                                        isTesting = testingNames[memberName] == true,
                                        onClick =
                                            if (group.isSelectable && !isCurrent) {
                                                { onSelectProxy(group.name, memberName) }
                                            } else {
                                                null
                                            },
                                        onTestDelay = { onTestDelay(memberName) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun ProxyNodeRow(
    name: String,
    type: String,
    alive: Boolean,
    delayMs: Int?,
    isSelected: Boolean,
    isTesting: Boolean,
    onClick: (() -> Unit)?,
    onTestDelay: () -> Unit,
) {
    val dotColor =
        when {
            !alive -> MaterialTheme.colorScheme.error
            delayMs != null && delayMs < 300 -> MaterialTheme.colorScheme.primary
            delayMs != null && delayMs < 800 -> MaterialTheme.colorScheme.tertiary
            delayMs != null -> MaterialTheme.colorScheme.error
            else -> MaterialTheme.colorScheme.outline
        }
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(modifier = Modifier.size(8.dp).clip(CircleShape).background(dotColor))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                color =
                    if (isSelected) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (type.isNotBlank() || isSelected) {
                Text(
                    text =
                        buildString {
                            if (type.isNotBlank()) append(type)
                            if (isSelected) {
                                if (isNotEmpty()) append(" · ")
                                append("当前选中")
                            }
                        },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(
            text =
                when {
                    delayMs != null -> "${delayMs}ms"
                    !alive -> "不可用"
                    else -> "-"
                },
            style = MaterialTheme.typography.labelSmall,
            fontFamily = FontFamily.Monospace,
            color = dotColor,
        )
        IconButton(onClick = onTestDelay, modifier = Modifier.size(28.dp)) {
            if (isTesting) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            } else {
                Icon(
                    Icons.Default.Speed,
                    contentDescription = "测速",
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}
