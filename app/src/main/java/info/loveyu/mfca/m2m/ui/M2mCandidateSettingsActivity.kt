package info.loveyu.mfca.m2m.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import info.loveyu.mfca.R
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.core.M2mStateStore
import info.loveyu.mfca.m2m.models.M2mCandidateState
import info.loveyu.mfca.m2m.models.M2mLogLevel
import info.loveyu.mfca.m2m.models.M2mRuleMode
import info.loveyu.mfca.ui.theme.MfcaTheme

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
                val uiState by M2mManager.state.collectAsStateWithLifecycle()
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
                    TextButton(
                        onClick = { onSave(appMatchProfileOverride, ruleMode, logLevel, udpRelay, ipv6, dnsHijack) },
                    ) {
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
            val configuredRuleMode = candidateState?.configCacheState?.configuredRuleMode
            OverrideDropdown(
                label = stringResource(R.string.vpn_rule_mode),
                selected = ruleMode?.name,
                options = M2mRuleMode.entries.map { it.name },
                defaultLabelOverride = configuredRuleMode?.let { "跟随配置 (${it.name})" },
                onSelect = { selected -> ruleMode = M2mRuleMode.entries.firstOrNull { it.name == selected } },
            )
            OverrideDropdown(
                label = stringResource(R.string.vpn_log_level),
                selected = logLevel?.name,
                options = M2mLogLevel.entries.map { it.name },
                onSelect = { selected -> logLevel = M2mLogLevel.entries.firstOrNull { it.name == selected } },
            )
            SettingToggle(
                label = stringResource(R.string.vpn_udp_relay),
                description = stringResource(R.string.vpn_udp_relay_desc),
                checked = udpRelay,
                onCheckedChange = { udpRelay = it },
            )
            SettingToggle(
                label = stringResource(R.string.vpn_ipv6_leak_protection),
                description = stringResource(R.string.vpn_ipv6_leak_protection_desc),
                checked = ipv6,
                onCheckedChange = { ipv6 = it },
            )
            SettingToggle(
                label = stringResource(R.string.vpn_dns_hijack),
                description = stringResource(R.string.vpn_dns_hijack_desc),
                checked = dnsHijack,
                onCheckedChange = { dnsHijack = it },
            )
        }
    }
}
