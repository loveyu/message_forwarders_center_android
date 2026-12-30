@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.m2m.ui

import android.app.Activity
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mSwitchMode
import info.loveyu.mfca.m2m.models.M2mSwitchRecord
import info.loveyu.mfca.ui.theme.MfcaTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** m2m 网络与候选切换记录独立页面（由首页「更多 → 切换记录」进入）。 */
class M2mSwitchHistoryActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MfcaTheme { M2mSwitchHistoryScreen() } }
    }
}

@Composable
private fun M2mSwitchHistoryScreen() {
    val context = LocalContext.current
    val uiState by M2mManager.state.collectAsStateWithLifecycle()
    val records = uiState.switchHistory
    val formatter = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }
    val formatTime: (Long) -> String =
        remember(formatter) {
            { ts: Long -> synchronized(formatter) { formatter.format(Date(ts)) } }
        }

    fun formatRecordLine(record: M2mSwitchRecord): String {
        val modeLabel = if (record.mode == M2mSwitchMode.manual) "手动" else "自动"
        val ts = formatTime(record.timestampMs)
        return "[$ts][$modeLabel] ${record.fromCandidate ?: "无"} → ${record.toCandidate ?: "无"} | ${record.reason} | ${record.networkSummary}"
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("网络切换记录") },
                navigationIcon = {
                    IconButton(onClick = { (context as? Activity)?.finish() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    if (records.isNotEmpty()) {
                        TextButton(
                            onClick = {
                                val text = records.joinToString("\n") { formatRecordLine(it) }
                                M2mConnectionCopyHelper.copyText(context, "全部切换记录", text)
                            },
                        ) {
                            Text("复制全部")
                        }
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (!uiState.lastSwitchReason.isNullOrBlank() || uiState.currentNetworkSummary.isNotBlank()) {
                item(key = "current_summary") {
                    ElevatedCard(shape = RoundedCornerShape(12.dp)) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "当前决策状态",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (!uiState.lastSwitchReason.isNullOrBlank()) {
                                Text(
                                    text = uiState.lastSwitchReason.orEmpty(),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                            if (uiState.currentNetworkSummary.isNotBlank()) {
                                Text(
                                    text = "当前网络：${uiState.currentNetworkSummary}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            if (records.isEmpty()) {
                item(key = "empty") {
                    Text(
                        text = "暂无网络与候选切换记录",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp),
                    )
                }
            } else {
                item(key = "copy_hint") {
                    Text(
                        text = "历史记录（${records.size} 条，点击任意行复制）",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
                }
                itemsIndexed(
                    items = records,
                    key = { idx, item -> "${idx}_${item.timestampMs}_${item.fromCandidate}_${item.toCandidate}" },
                ) { _, item ->
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = RoundedCornerShape(12.dp),
                        modifier =
                            Modifier.fillMaxWidth().clickable {
                                M2mConnectionCopyHelper.copyText(context, "切换记录", formatRecordLine(item))
                            },
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = "${item.fromCandidate ?: "无"} → ${item.toCandidate ?: "无"}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = if (item.mode == M2mSwitchMode.manual) "手动" else "自动",
                                    style = MaterialTheme.typography.labelSmall,
                                    color =
                                        if (item.mode == M2mSwitchMode.manual) {
                                            MaterialTheme.colorScheme.tertiary
                                        } else {
                                            MaterialTheme.colorScheme.primary
                                        },
                                    modifier = Modifier.padding(start = 8.dp),
                                )
                            }
                            Text(
                                text = item.reason,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "${formatTime(item.timestampMs)} · ${item.networkSummary}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}
