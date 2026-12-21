@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.m2m

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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
import info.loveyu.mfca.m2m.models.LogSource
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
    var showSheet by remember { mutableStateOf(false) }

    IconButton(onClick = { showSheet = true }) {
        Icon(
            imageVector = Icons.Default.MoreVert,
            contentDescription = stringResource(R.string.more_options),
        )
    }

    if (showSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val dismiss = { showSheet = false }
        val showCoreDownload = uiState.hasVpnConfig && uiState.m2mCoreUrl.isNotBlank()
        val showCoreDelete = uiState.hasVpnConfig && uiState.coreState.isReady

        ModalBottomSheet(onDismissRequest = dismiss, sheetState = sheetState) {
            Column(
                modifier =
                    Modifier.fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp)
                        .navigationBarsPadding()
                        .padding(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                MenuGroup(title = "日志与记录") {
                    MenuGridRow {
                        SheetGridItem(
                            label = stringResource(R.string.vpn_view_log),
                            onClick = {
                                dismiss()
                                context.startActivity(M2mLogActivity.intent(context, LogSource.M2M))
                            },
                        )
                        SheetGridItem(
                            label = stringResource(R.string.vpn_view_bridge_log),
                            onClick = {
                                dismiss()
                                context.startActivity(
                                    M2mLogActivity.intent(context, LogSource.BRIDGE),
                                )
                            },
                        )
                        SheetGridItem(
                            label = "切换记录",
                            onClick = {
                                dismiss()
                                onShowHistorySheet()
                            },
                        )
                    }
                }

                MenuGroup(title = "批量操作") {
                    MenuGridRow {
                        SheetGridItem(
                            label = "下载全部",
                            enabled = uiState.hasVpnConfig && !uiState.isBusy,
                            onClick = {
                                dismiss()
                                onBatchDownloadAll()
                            },
                        )
                        SheetGridItem(
                            label = "校验全部",
                            enabled = uiState.hasVpnConfig,
                            onClick = {
                                dismiss()
                                onBatchValidateAll()
                            },
                        )
                        SheetGridItem(
                            label = "测试全部",
                            enabled = uiState.hasVpnConfig,
                            onClick = {
                                dismiss()
                                onBatchTestAll()
                            },
                        )
                    }
                }

                MenuGroup(title = "配置与管理") {
                    MenuGridRow {
                        SheetGridItem(
                            label = stringResource(R.string.geo_manage_menu),
                            onClick = {
                                dismiss()
                                context.startActivity(Intent(context, GeoManageActivity::class.java))
                            },
                        )
                        SheetGridItem(
                            label = stringResource(R.string.providers_manage_menu),
                            onClick = {
                                dismiss()
                                context.startActivity(
                                    Intent(context, M2mProvidersActivity::class.java),
                                )
                            },
                        )
                        SheetGridItem(
                            label = stringResource(R.string.vpn_download_proxy),
                            onClick = {
                                dismiss()
                                onOpenDownloadProxySheet()
                            },
                        )
                    }
                    MenuGridRow {
                        SheetGridItem(
                            label = "本地端口",
                            onClick = {
                                dismiss()
                                onOpenGlobalPortSheet()
                            },
                        )
                        SheetGridItem(
                            label = "排除名单",
                            onClick = {
                                dismiss()
                                context.startActivity(
                                    M2mAppSelectActivity.globalExcludeIntent(context),
                                )
                            },
                        )
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }

                if (showCoreDownload || showCoreDelete) {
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
                                    onClick = {
                                        dismiss()
                                        onCoreActionWorkingChange(true)
                                        onCoreActionErrorChange(null)
                                        scope.launch {
                                            val result =
                                                withContext(Dispatchers.IO) {
                                                    val res = M2mManager.downloadCorePlugin(context)
                                                    M2mManager.refresh()
                                                    res
                                                }
                                            result.onFailure { e ->
                                                onCoreActionErrorChange(e.message ?: e.toString())
                                            }
                                            onCoreActionWorkingChange(false)
                                        }
                                    },
                                )
                            }
                            if (showCoreDelete) {
                                SheetGridItem(
                                    label = stringResource(R.string.vpn_core_delete),
                                    enabled = !coreActionWorking && !uiState.isBusy,
                                    isDanger = true,
                                    onClick = {
                                        dismiss()
                                        onCoreActionWorkingChange(true)
                                        onCoreActionErrorChange(null)
                                        scope.launch {
                                            val result =
                                                withContext(Dispatchers.IO) {
                                                    val res = M2mManager.deleteCorePlugin(context)
                                                    M2mManager.refresh()
                                                    res
                                                }
                                            result.onFailure { e ->
                                                onCoreActionErrorChange(e.message ?: e.toString())
                                            }
                                            onCoreActionWorkingChange(false)
                                        }
                                    },
                                )
                            }
                            if (showCoreDownload != showCoreDelete) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MenuGroup(title: String, content: @Composable () -> Unit) {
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
private fun MenuGridRow(content: @Composable RowScope.() -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

@Composable
private fun RowScope.SheetGridItem(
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
        modifier =
            Modifier.weight(1f).clip(shape).clickable(enabled = enabled, onClick = onClick),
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
