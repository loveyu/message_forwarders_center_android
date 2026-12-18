package info.loveyu.mfca.ui.tools

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.tools.WifiScanGroup
import info.loveyu.mfca.tools.WifiScanItem

@Composable
internal fun WifiFlatCard(item: WifiScanItem, onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = if (item.connected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
            else MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(item.ssid ?: "<隐藏网络>", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                if (item.connected) {
                    SmallBadge("已连接", highlight = true)
                    Spacer(Modifier.width(4.dp))
                }
                SmallBadge("${item.levelDbm} dBm")
            }
            val ch = item.channel?.let { " CH$it" } ?: ""
            Text(
                text = "${item.bssid} · ${item.band}$ch (${item.frequencyMhz}MHz) · ${item.security}",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun WifiGroupCard(
    group: WifiScanGroup,
    showSubSsid: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
    onCopyGroup: (WifiScanGroup) -> Unit,
    onCopyItem: (WifiScanItem) -> Unit,
) {
    val multi = group.items.size > 1
    Card(
        modifier = Modifier.fillMaxWidth().clickable { if (multi) onToggle() else onCopyItem(group.items.first()) },
        colors = CardDefaults.cardColors(
            containerColor = if (group.connected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
            else MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(group.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                if (multi) {
                    SmallBadge("×${group.items.size}", highlight = true)
                    Spacer(Modifier.width(4.dp))
                }
                if (group.connected) {
                    SmallBadge("已连接", highlight = true)
                    Spacer(Modifier.width(4.dp))
                }
                SmallBadge("${group.bestLevelDbm} dBm")
            }
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "${group.subtitle} · ${group.bands.joinToString("/")}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (multi) {
                    TextButton(onClick = { onCopyGroup(group) }) {
                        Text("复制")
                    }
                }
            }
            if (multi && expanded) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                group.items.forEach { sub ->
                    val ch = sub.channel?.let { "CH$it" } ?: "${sub.frequencyMhz}MHz"
                    val prefix = if (showSubSsid) "${sub.ssid ?: "<隐藏>"} · " else ""
                    Row(
                        modifier = Modifier.fillMaxWidth().clickable { onCopyItem(sub) }.padding(vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "$prefix${sub.bssid} · ${sub.band} $ch",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.weight(1f),
                        )
                        SmallBadge("${sub.levelDbm} dBm")
                    }
                }
            }
        }
    }
}
