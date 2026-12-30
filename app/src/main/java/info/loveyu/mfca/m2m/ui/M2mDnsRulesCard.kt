package info.loveyu.mfca.m2m.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.m2m.models.M2mEffectiveDnsConfig
import info.loveyu.mfca.util.SensitiveRedactor

private const val DEFAULT_VISIBLE_LIMIT = 10

/** 展示当前网络下命中的顶层 `m2mDns` 固定 IP、上游 DNS（已脱敏）与自动直连规则。 */
@Composable
internal fun M2mDnsRulesCard(
    effectiveDns: M2mEffectiveDnsConfig,
    isDnsOutOfSync: Boolean,
) {
    ElevatedCard(shape = RoundedCornerShape(12.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val totalRules = effectiveDns.ruleStatuses.size
            val matchedCount = effectiveDns.ruleStatuses.count { it.matched }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "域名解析覆盖 (m2mDns)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                if (totalRules > 0) {
                    Text(
                        text = "命中 $matchedCount / $totalRules",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            if (totalRules == 0) {
                Text(
                    text = "未配置 m2mDns 规则。可在主配置 YAML 顶层按网络条件配置固定 IP（hosts）与上游 DNS（nameserverPolicy）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                return@Column
            }

            if (isDnsOutOfSync) {
                Text(
                    text = "当前网络 DNS 规则已变化，将在网络稳定后自动重启生效。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            effectiveDns.ruleStatuses.forEach { rule ->
                Surface(
                    color =
                        if (rule.matched) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f)
                        else MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.55f),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = rule.name + if (rule.direct) " · DIRECT" else "",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = if (rule.matched) "生效中" else "未命中",
                                style = MaterialTheme.typography.labelSmall,
                                color =
                                    if (rule.matched) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        val countsText = "Hosts ${rule.hostsCount} / DNS ${rule.nameserverPolicyCount}"
                        val detailText =
                            rule.reason?.takeIf { it.isNotBlank() }?.let { "$it · $countsText" } ?: countsText
                        Text(
                            text = detailText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            if (effectiveDns.hosts.isNotEmpty()) {
                HorizontalDivider()
                CollapsibleLinesSection(
                    title = "生效 Hosts",
                    lines = effectiveDns.hosts.entries.map { (d, v) -> "$d -> ${v.joinToString(", ")}" },
                )
            }
            if (effectiveDns.nameserverPolicy.isNotEmpty()) {
                HorizontalDivider()
                val safePolicyLines =
                    remember(effectiveDns.nameserverPolicy) {
                        effectiveDns.nameserverPolicy.entries.map { (pattern, targets) ->
                            "$pattern -> ${targets.joinToString(", ", transform = SensitiveRedactor::redactUrl)}"
                        }
                    }
                CollapsibleLinesSection(title = "生效上游 DNS", lines = safePolicyLines)
            }
            if (effectiveDns.directRules.isNotEmpty()) {
                HorizontalDivider()
                CollapsibleLinesSection(
                    title = "自动注入直连",
                    lines = effectiveDns.directRules,
                    secondaryColor = true,
                )
            }
        }
    }
}

@Composable
private fun CollapsibleLinesSection(
    title: String,
    lines: List<String>,
    secondaryColor: Boolean = false,
) {
    var expanded by remember(lines.size) { mutableStateOf(false) }
    val visible = if (expanded || lines.size <= DEFAULT_VISIBLE_LIMIT) lines else lines.take(DEFAULT_VISIBLE_LIMIT)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "$title (${lines.size})",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Medium,
            )
            if (lines.size > DEFAULT_VISIBLE_LIMIT) {
                TextButton(onClick = { expanded = !expanded }) {
                    Text(if (expanded) "收起" else "展开全部")
                }
            }
        }
        visible.forEach { line ->
            Text(
                text = line,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color =
                    if (secondaryColor) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.onSurface,
            )
        }
    }
}
