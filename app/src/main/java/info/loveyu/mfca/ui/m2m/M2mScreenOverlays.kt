package info.loveyu.mfca.ui.m2m

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mCandidateState
import info.loveyu.mfca.m2m.models.M2mUiState
import info.loveyu.mfca.m2m.util.M2mPortDiagnostics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

@Composable
internal fun M2mNavigationEntryCard(
    title: String,
    subtitle: String,
    contentDescription: String,
    onClick: () -> Unit,
) {
    ElevatedCard(
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
    ) {
        Row(
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = contentDescription,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun M2mScreenOverlays(
    uiState: M2mUiState,
    scope: CoroutineScope,
    visibleCandidates: List<M2mCandidateState>,
    hiddenCandidates: List<M2mCandidateState>,
    workingConfigCandidateName: String?,
    configActionError: String?,
    configActionErrorCandidateName: String?,
    showDownloadProxySheet: Boolean,
    downloadProxyText: String,
    onDownloadProxyTextChange: (String) -> Unit,
    onDismissDownloadProxySheet: () -> Unit,
    showGlobalPortSheet: Boolean,
    globalPortText: String,
    globalPortError: Boolean,
    onGlobalPortTextChange: (String) -> Unit,
    onGlobalPortErrorChange: (Boolean) -> Unit,
    onDismissGlobalPortSheet: () -> Unit,
    showAppMatchProfileSheet: Boolean,
    onDismissAppMatchProfileSheet: () -> Unit,
    showCandidatesSheet: Boolean,
    onOpenHiddenSheet: () -> Unit,
    onDismissCandidatesSheet: () -> Unit,
    showHiddenSheet: Boolean,
    onDismissHiddenSheet: () -> Unit,
    batchSheetTitle: String?,
    batchWorking: Boolean,
    batchResults: List<M2mManager.M2mBatchResult>,
    onDismissBatchSheet: () -> Unit,
    onDownloadConfig: (String) -> Unit,
    onDeleteConfig: (String) -> Unit,
) {
    if (showDownloadProxySheet) {
        DownloadProxySheet(
            proxyText = downloadProxyText,
            onProxyTextChange = onDownloadProxyTextChange,
            onDismiss = onDismissDownloadProxySheet,
            onSave = {
                val proxy = downloadProxyText.trim().takeIf { it.isNotBlank() }
                onDismissDownloadProxySheet()
                scope.launch(Dispatchers.IO) { M2mManager.setDownloadProxyOverride(proxy) }
            },
        )
    }

    if (showGlobalPortSheet) {
        GlobalPortSheet(
            portText = globalPortText,
            portError = globalPortError,
            onPortTextChange = onGlobalPortTextChange,
            onDismiss = onDismissGlobalPortSheet,
            onSave = {
                val parsedPorts = M2mPortDiagnostics.parsePortListInput(globalPortText)
                if (parsedPorts == null) {
                    onGlobalPortErrorChange(true)
                    return@GlobalPortSheet
                }
                onDismissGlobalPortSheet()
                scope.launch(Dispatchers.IO) { M2mManager.setGlobalLocalPorts(parsedPorts) }
            },
        )
    }

    if (showAppMatchProfileSheet) {
        AppMatchProfileSheet(
            uiState = uiState,
            onDismiss = onDismissAppMatchProfileSheet,
        )
    }

    if (showCandidatesSheet) {
        CandidatesSwitchSheet(
            uiState = uiState,
            visibleCandidates = visibleCandidates,
            hiddenCount = hiddenCandidates.size,
            workingCandidateName = workingConfigCandidateName,
            configActionError = configActionError,
            configActionErrorCandidateName = configActionErrorCandidateName,
            onDownloadConfig = onDownloadConfig,
            onDeleteConfig = onDeleteConfig,
            onOpenHidden = onOpenHiddenSheet,
            onDismiss = onDismissCandidatesSheet,
        )
    }

    if (showHiddenSheet) {
        HiddenCandidatesSheet(
            candidates = hiddenCandidates,
            onDismiss = onDismissHiddenSheet,
        )
    }

    batchSheetTitle?.let { title ->
        BatchResultSheet(
            title = title,
            isWorking = batchWorking,
            results = batchResults,
            onDismiss = {
                if (!batchWorking) onDismissBatchSheet()
            },
        )
    }
}
