@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.m2m

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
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
import info.loveyu.mfca.m2m.models.M2mUiState
import info.loveyu.mfca.m2m.ui.GeoManageActivity
import info.loveyu.mfca.m2m.ui.M2mAppSelectActivity
import info.loveyu.mfca.m2m.ui.M2mProvidersActivity
import info.loveyu.mfca.m2m.ui.M2mSwitchHistoryActivity
import info.loveyu.mfca.ui.log.UnifiedLogActivity
import info.loveyu.mfca.ui.log.UnifiedLogSource

@Composable
internal fun M2mRuntimeOverflowMenu(
    uiState: M2mUiState,
    coreActionWorking: Boolean,
    onCoreActionWorkingChange: (Boolean) -> Unit,
    onCoreActionErrorChange: (String?) -> Unit,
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
                                context.startActivity(UnifiedLogActivity.intent(context, UnifiedLogSource.M2M))
                            },
                        )
                        SheetGridItem(
                            label = stringResource(R.string.vpn_view_bridge_log),
                            onClick = {
                                dismiss()
                                context.startActivity(
                                    UnifiedLogActivity.intent(context, UnifiedLogSource.BRIDGE),
                                )
                            },
                        )
                        SheetGridItem(
                            label = "切换记录",
                            onClick = {
                                dismiss()
                                context.startActivity(
                                    Intent(context, M2mSwitchHistoryActivity::class.java),
                                )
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

                M2mCoreMaintenanceGroup(
                    uiState = uiState,
                    coreActionWorking = coreActionWorking,
                    scope = scope,
                    onDismiss = dismiss,
                    onCoreActionWorkingChange = onCoreActionWorkingChange,
                    onCoreActionErrorChange = onCoreActionErrorChange,
                )
            }
        }
    }
}
