package info.loveyu.mfca.ui.m2m

import android.content.Intent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.R
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mUiState
import info.loveyu.mfca.m2m.ui.GeoManageActivity
import info.loveyu.mfca.m2m.ui.M2mAppSelectActivity
import info.loveyu.mfca.m2m.ui.M2mLogActivity
import info.loveyu.mfca.m2m.ui.M2mProvidersActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun M2mRuntimeOverflowMenu(
    uiState: M2mUiState,
    coreActionWorking: Boolean,
    onCoreActionWorkingChange: (Boolean) -> Unit,
    onCoreActionErrorChange: (String?) -> Unit,
    onShowHistorySheet: () -> Unit,
    onOpenDownloadProxySheet: () -> Unit,
    onOpenGlobalPortSheet: () -> Unit,
    onBatchDownloadAll: () -> Unit,
    onBatchValidateAll: () -> Unit,
    onBatchTestAll: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showOverflowMenu by remember { mutableStateOf(false) }

    Box {
        IconButton(onClick = { showOverflowMenu = true }) {
            Icon(
                imageVector = Icons.Default.MoreVert,
                contentDescription = stringResource(R.string.more_options),
            )
        }
        DropdownMenu(
            expanded = showOverflowMenu,
            onDismissRequest = { showOverflowMenu = false },
        ) {
            if (uiState.hasVpnConfig && uiState.m2mCoreUrl.isNotBlank()) {
                DropdownMenuItem(
                    text = {
                        if (coreActionWorking) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Text(
                                stringResource(
                                    if (uiState.coreState.isReady) R.string.vpn_core_redownload
                                    else R.string.vpn_core_download,
                                ),
                            )
                        }
                    },
                    onClick = {
                        showOverflowMenu = false
                        onCoreActionWorkingChange(true)
                        onCoreActionErrorChange(null)
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                M2mManager.downloadCorePlugin(context)
                            }
                            result.onFailure { e ->
                                onCoreActionErrorChange(e.message ?: e.toString())
                            }
                            M2mManager.refresh()
                            onCoreActionWorkingChange(false)
                        }
                    },
                    enabled = !coreActionWorking && !uiState.isBusy,
                )
            }
            if (uiState.hasVpnConfig && uiState.coreState.isReady) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.vpn_core_delete)) },
                    onClick = {
                        showOverflowMenu = false
                        onCoreActionWorkingChange(true)
                        onCoreActionErrorChange(null)
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                M2mManager.deleteCorePlugin(context)
                            }
                            result.onFailure { e ->
                                onCoreActionErrorChange(e.message ?: e.toString())
                            }
                            M2mManager.refresh()
                            onCoreActionWorkingChange(false)
                        }
                    },
                    enabled = !coreActionWorking && !uiState.isBusy,
                )
            }
            DropdownMenuItem(
                text = { Text("切换记录") },
                onClick = {
                    showOverflowMenu = false
                    onShowHistorySheet()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.vpn_view_log)) },
                onClick = {
                    showOverflowMenu = false
                    context.startActivity(M2mLogActivity.intent(context))
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.geo_manage_menu)) },
                onClick = {
                    showOverflowMenu = false
                    context.startActivity(Intent(context, GeoManageActivity::class.java))
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.providers_manage_menu)) },
                onClick = {
                    showOverflowMenu = false
                    context.startActivity(Intent(context, M2mProvidersActivity::class.java))
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.vpn_download_proxy)) },
                onClick = {
                    showOverflowMenu = false
                    onOpenDownloadProxySheet()
                },
            )
            DropdownMenuItem(
                text = { Text("全局本地端口") },
                onClick = {
                    showOverflowMenu = false
                    onOpenGlobalPortSheet()
                },
            )
            DropdownMenuItem(
                text = { Text("批量下载全部配置") },
                onClick = {
                    showOverflowMenu = false
                    onBatchDownloadAll()
                },
                enabled = uiState.hasVpnConfig && !uiState.isBusy,
            )
            DropdownMenuItem(
                text = { Text("批量校验全部配置") },
                onClick = {
                    showOverflowMenu = false
                    onBatchValidateAll()
                },
                enabled = uiState.hasVpnConfig,
            )
            DropdownMenuItem(
                text = { Text("批量测试全部 URL") },
                onClick = {
                    showOverflowMenu = false
                    onBatchTestAll()
                },
                enabled = uiState.hasVpnConfig,
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.vpn_global_exclude_packages)) },
                onClick = {
                    showOverflowMenu = false
                    context.startActivity(M2mAppSelectActivity.globalExcludeIntent(context))
                },
            )
        }
    }
}
