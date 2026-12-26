package info.loveyu.mfca.m2m.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.R
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.core.M2mStateStore
import info.loveyu.mfca.m2m.models.M2mCandidateState
import info.loveyu.mfca.m2m.models.M2mLogLevel
import info.loveyu.mfca.m2m.models.M2mRuleMode
import info.loveyu.mfca.ui.component.copyTextSafely
import info.loveyu.mfca.ui.theme.MfcaTheme
import info.loveyu.mfca.util.network.NetworkChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class M2mCandidateSettingsActivity : ComponentActivity() {

    companion object {
        private const val EXTRA_CANDIDATE_NAME = "candidate_name"

        fun intent(context: Context, candidateName: String): Intent =
            Intent(context, M2mCandidateSettingsActivity::class.java)
                .putExtra(EXTRA_CANDIDATE_NAME, candidateName)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val candidateName = intent.getStringExtra(EXTRA_CANDIDATE_NAME) ?: run { finish(); return }
        val store = M2mStateStore(this)

        setContent {
            MfcaTheme {
                val uiState by M2mManager.state.collectAsState()
                val candidateState = uiState.candidates.firstOrNull { it.config.name == candidateName }
                val profileNames = remember(uiState.appMatchProfiles) { uiState.appMatchProfiles.map { it.name } }
                val initialBindingOverride = remember { M2mManager.getCandidateAppMatchProfileOverride(candidateName) }
                VpnCandidateSettingsScreen(
                    candidateName = candidateName,
                    candidateState = candidateState,
                    availableAppMatchProfiles = profileNames,
                    initialAppMatchProfileOverride = initialBindingOverride,
                    initialRuleMode = store.getRuleMode(candidateName),
                    initialLogLevel = store.getLogLevel(candidateName),
                    initialUdpRelay = store.getUdpRelay(candidateName),
                    initialIpv6 = store.getIpv6(candidateName),
                    initialDnsHijack = store.getDnsHijack(candidateName),
                    onSave = { appMatchProfileOverride, ruleMode, logLevel, udpRelay, ipv6, dnsHijack ->
                        M2mManager.setCandidateAppMatchProfileOverride(candidateName, appMatchProfileOverride)
                        M2mManager.setOverrideRuleMode(candidateName, ruleMode)
                        M2mManager.setOverrideLogLevel(candidateName, logLevel)
                        M2mManager.setUdpRelay(candidateName, udpRelay)
                        M2mManager.setIpv6(candidateName, ipv6)
                        M2mManager.setDnsHijack(candidateName, dnsHijack)
                        finish()
                    },
                    onBack = { finish() },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VpnCandidateSettingsScreen(
    candidateName: String,
    candidateState: M2mCandidateState?,
    availableAppMatchProfiles: List<String>,
    initialAppMatchProfileOverride: String?,
    initialRuleMode: M2mRuleMode?,
    initialLogLevel: M2mLogLevel?,
    initialUdpRelay: Boolean,
    initialIpv6: Boolean,
    initialDnsHijack: Boolean,
    onSave: (String?, M2mRuleMode?, M2mLogLevel?, Boolean, Boolean, Boolean) -> Unit,
    onBack: () -> Unit,
) {
    var appMatchProfileOverride by remember { mutableStateOf(initialAppMatchProfileOverride) }
    var ruleMode by remember { mutableStateOf(initialRuleMode) }
    var logLevel by remember { mutableStateOf(initialLogLevel) }
    var udpRelay by remember { mutableStateOf(initialUdpRelay) }
    var ipv6 by remember { mutableStateOf(initialIpv6) }
    var dnsHijack by remember { mutableStateOf(initialDnsHijack) }

    fun saveAndFinish() {
        onSave(appMatchProfileOverride, ruleMode, logLevel, udpRelay, ipv6, dnsHijack)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.vpn_candidate_settings_title, candidateName)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
                actions = {
                    TextButton(onClick = { saveAndFinish() }) {
                        Text(stringResource(R.string.vpn_save))
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier =
                Modifier
                    .padding(innerPadding)
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (candidateState != null) {
                CandidateConfigPreviewCard(candidateState = candidateState)
            }

            Text(
                text = stringResource(R.string.vpn_settings_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // 分应用匹配绑定下拉（null=跟随YAML，""=强制跟随全局，其他=强制绑定方案）
            val bindingSelectedLabel =
                when (appMatchProfileOverride) {
                    null -> null
                    "" -> "跟随全局"
                    else -> appMatchProfileOverride
                }
            OverrideDropdown(
                label = "分应用匹配方案绑定",
                selected = bindingSelectedLabel,
                options = listOf("跟随全局") + availableAppMatchProfiles,
                onSelect = { selected ->
                    appMatchProfileOverride =
                        when (selected) {
                            null -> null
                            "跟随全局" -> ""
                            else -> selected
                        }
                },
            )

            // Rule mode dropdown
            val configuredRuleMode = candidateState?.configCacheState?.configuredRuleMode
            OverrideDropdown(
                label = stringResource(R.string.vpn_rule_mode),
                selected = ruleMode?.name,
                options = M2mRuleMode.entries.map { it.name },
                defaultLabelOverride = configuredRuleMode?.let { "跟随配置 (${it.name})" },
                onSelect = { selected -> ruleMode = M2mRuleMode.entries.firstOrNull { it.name == selected } },
            )

            // Log level dropdown
            OverrideDropdown(
                label = stringResource(R.string.vpn_log_level),
                selected = logLevel?.name,
                options = M2mLogLevel.entries.map { it.name },
                onSelect = { selected -> logLevel = M2mLogLevel.entries.firstOrNull { it.name == selected } },
            )

            // UDP relay toggle
            SettingToggle(
                label = stringResource(R.string.vpn_udp_relay),
                description = stringResource(R.string.vpn_udp_relay_desc),
                checked = udpRelay,
                onCheckedChange = { udpRelay = it },
            )

            // IPv6 leak protection toggle
            SettingToggle(
                label = stringResource(R.string.vpn_ipv6_leak_protection),
                description = stringResource(R.string.vpn_ipv6_leak_protection_desc),
                checked = ipv6,
                onCheckedChange = { ipv6 = it },
            )

            // DNS hijack toggle
            SettingToggle(
                label = stringResource(R.string.vpn_dns_hijack),
                description = stringResource(R.string.vpn_dns_hijack_desc),
                checked = dnsHijack,
                onCheckedChange = { dnsHijack = it },
            )
        }
    }
}

@Composable
private fun CandidateConfigPreviewCard(candidateState: M2mCandidateState) {
    val context = LocalContext.current
    val config = candidateState.config
    val matchDetail by produceState(
        initialValue = "正在检测当前网络条件…",
        key1 = config.whenCondition,
        key2 = config.deny,
    ) {
        value =
            withContext(Dispatchers.IO) {
                NetworkChecker.getMatchedConditions(context, config.whenCondition, config.deny)
            }
    }

    ElevatedCard(shape = RoundedCornerShape(16.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "配置地址与规则预览（只读）",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Row {
                    if (candidateState.configCacheState.isCached) {
                        TextButton(
                            onClick = {
                                context.startActivity(
                                    M2mYamlViewerActivity.intent(context, config.name),
                                )
                            },
                        ) {
                            Text("查看 YAML")
                        }
                    }
                    TextButton(
                        onClick = {
                            copyTextSafely(
                                context = context,
                                label = "configUrl",
                                text = config.configUrl,
                                successMsg = "已复制配置地址",
                            )
                        },
                    ) {
                        Text("复制 URL")
                    }
                }
            }

            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                SelectionContainer {
                    Text(
                        text = config.configUrl,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            HorizontalDivider()

            PreviewLine("优先级", "P${candidateState.effectivePriority}")
            PreviewLine("启用状态", if (config.enabled) "已启用" else "已禁用")
            PreviewLine("when 条件", config.whenCondition?.takeIf { it.isNotBlank() } ?: "（未限制，默认命中）")
            PreviewLine("deny 条件", config.deny?.takeIf { it.isNotBlank() } ?: "（无）")
            PreviewLine(
                "自动刷新",
                if (config.refreshIntervalMs > 0) "${config.refreshIntervalMs / 60_000} 分钟" else "关闭",
            )
            PreviewLine("忽略 TLS 证书", if (config.insecure) "是" else "否")

            HorizontalDivider()

            Text(
                text = "当前网络匹配预览",
                style = MaterialTheme.typography.labelLarge,
                color = if (candidateState.networkMatched) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
            Surface(
                color =
                    if (candidateState.networkMatched) MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
                    else MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = matchDetail,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color =
                        if (candidateState.networkMatched) MaterialTheme.colorScheme.onSecondaryContainer
                        else MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(12.dp),
                )
            }
        }
    }
}

@Composable
private fun PreviewLine(label: String, value: String) {
    Row(
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.Top,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 12.dp),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun SettingToggle(
    label: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = label)
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OverrideDropdown(
    label: String,
    selected: String?,
    options: List<String>,
    defaultLabelOverride: String? = null,
    onSelect: (String?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val defaultLabel = defaultLabelOverride ?: stringResource(R.string.vpn_override_default)

    ExposedDropdownMenuBox(expanded = expanded, onExpandedChange = { expanded = it }) {
        OutlinedTextField(
            value = selected ?: defaultLabel,
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier.menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable).fillMaxWidth(),
        )
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }, modifier = Modifier.exposedDropdownSize()) {
            DropdownMenuItem(
                text = { Text(defaultLabel) },
                onClick = { onSelect(null); expanded = false },
            )
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(option) },
                    onClick = { onSelect(option); expanded = false },
                )
            }
        }
    }
}
