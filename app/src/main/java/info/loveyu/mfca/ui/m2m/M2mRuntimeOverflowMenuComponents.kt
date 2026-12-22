package info.loveyu.mfca.ui.m2m

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.R
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mUiState
import info.loveyu.mfca.m2m.service.MfcaM2mService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 核心维护网格分组：下载/重下核心、回滚上一核心与删除核心。 */
@Composable
internal fun M2mCoreMaintenanceGroup(
    uiState: M2mUiState,
    coreActionWorking: Boolean,
    scope: CoroutineScope,
    onDismiss: () -> Unit,
    onCoreActionWorkingChange: (Boolean) -> Unit,
    onCoreActionErrorChange: (String?) -> Unit,
) {
    val context = LocalContext.current
    val showCoreDownload = uiState.hasVpnConfig && uiState.m2mCoreUrl.isNotBlank()
    val showCoreRollback = uiState.hasVpnConfig && uiState.coreState.hasBackup
    val showCoreDelete = uiState.hasVpnConfig && uiState.coreState.isReady
    if (!showCoreDownload && !showCoreRollback && !showCoreDelete) return

    val runCoreAction: (Boolean, suspend () -> Result<Unit>) -> Unit = { restartAfterSuccess, action ->
        onDismiss()
        onCoreActionWorkingChange(true)
        onCoreActionErrorChange(null)
        scope.launch {
            val result =
                withContext(Dispatchers.IO) {
                    val res = action()
                    M2mManager.refresh()
                    res
                }
            result
                .onSuccess {
                    if (restartAfterSuccess && M2mManager.state.value.isEnabled) {
                        MfcaM2mService.sync(context, forceRestart = true)
                    }
                }
                .onFailure { e -> onCoreActionErrorChange(e.message ?: e.toString()) }
            onCoreActionWorkingChange(false)
        }
    }

    val coreItemCount = listOf(showCoreDownload, showCoreRollback, showCoreDelete).count { it }
    MenuGroup(title = "核心维护") {
        MenuGridRow {
            if (showCoreDownload) {
                SheetGridItem(
                    label =
                        stringResource(
                            if (uiState.coreState.isReady) R.string.vpn_core_redownload
                            else R.string.vpn_core_download,
                        ),
                    enabled = !coreActionWorking && !uiState.isBusy,
                    isLoading = coreActionWorking,
                    onClick = { runCoreAction(false) { M2mManager.downloadCorePlugin(context) } },
                )
            }
            if (showCoreRollback) {
                SheetGridItem(
                    label = "回滚上一核心",
                    enabled = !coreActionWorking && !uiState.isBusy,
                    onClick = { runCoreAction(true) { M2mManager.rollbackCorePlugin(context) } },
                )
            }
            if (showCoreDelete) {
                SheetGridItem(
                    label = stringResource(R.string.vpn_core_delete),
                    enabled = !coreActionWorking && !uiState.isBusy,
                    isDanger = true,
                    onClick = { runCoreAction(false) { M2mManager.deleteCorePlugin(context) } },
                )
            }
            repeat((3 - coreItemCount).coerceAtLeast(0)) {
                Spacer(modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
internal fun MenuGroup(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        content()
    }
}

@Composable
internal fun MenuGridRow(content: @Composable RowScope.() -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

@Composable
internal fun RowScope.SheetGridItem(
    label: String,
    enabled: Boolean = true,
    isDanger: Boolean = false,
    isLoading: Boolean = false,
    onClick: () -> Unit,
) {
    val containerColor =
        when {
            !enabled -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
            isDanger -> MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f)
            else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
        }
    val contentColor =
        when {
            !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
            isDanger -> MaterialTheme.colorScheme.error
            else -> MaterialTheme.colorScheme.onSurface
        }
    val shape = RoundedCornerShape(10.dp)
    Surface(
        shape = shape,
        color = containerColor,
        modifier = Modifier.weight(1f).clip(shape).clickable(enabled = enabled, onClick = onClick),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 12.dp),
        ) {
            if (isLoading) {
                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            } else {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyMedium,
                    color = contentColor,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
