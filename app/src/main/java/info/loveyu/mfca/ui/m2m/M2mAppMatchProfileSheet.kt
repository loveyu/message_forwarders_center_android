@file:OptIn(ExperimentalMaterial3Api::class)

package info.loveyu.mfca.ui.m2m

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.config.models.M2mAccessControlMode
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mUiState
import info.loveyu.mfca.m2m.ui.M2mAppSelectActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AppMatchProfileSheet(
    uiState: M2mUiState,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var showCreateDialog by remember { mutableStateOf(false) }
    var newProfileName by remember { mutableStateOf("") }
    var newProfileMode by remember { mutableStateOf(M2mAccessControlMode.include) }
    var createError by remember { mutableStateOf<String?>(null) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier =
                Modifier.fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .navigationBarsPadding()
                    .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(text = "全局分应用匹配方案", style = MaterialTheme.typography.titleMedium)
                TextButton(
                    onClick = {
                        newProfileName = ""
                        newProfileMode = M2mAccessControlMode.include
                        createError = null
                        showCreateDialog = true
                    },
                ) {
                    Text("新增方案")
                }
            }
            if (uiState.activeAppMatchProfileBound) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text =
                            "当前运行候选已强制绑定方案「${uiState.activeAppMatchProfileName ?: "-"}」，切换全局方案不会影响它。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
            if (uiState.appMatchProfiles.isEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.6f),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = "YAML 中尚未定义 appMatchProfiles，当前默认使用全部应用（acceptAll）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    )
                }
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(uiState.appMatchProfiles, key = { it.name }) { profile ->
                        val modeLabel =
                            when (profile.mode) {
                                M2mAccessControlMode.acceptAll -> "全部应用"
                                M2mAccessControlMode.include -> "仅选中 (${profile.packages.size})"
                                M2mAccessControlMode.exclude -> "排除选中 (${profile.packages.size})"
                                M2mAccessControlMode.proxyOnly -> "纯代理（不启动 VPN，仅提供服务）"
                            }
                        Surface(
                            color =
                                if (profile.isSelected) {
                                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainerLow
                                },
                            shape = RoundedCornerShape(12.dp),
                            modifier =
                                Modifier.fillMaxWidth().clickable {
                                    scope.launch(Dispatchers.IO) {
                                        M2mManager.selectGlobalAppMatchProfile(profile.name)
                                    }
                                },
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    RadioButton(
                                        selected = profile.isSelected,
                                        onClick = {
                                            scope.launch(Dispatchers.IO) {
                                                M2mManager.selectGlobalAppMatchProfile(profile.name)
                                            }
                                        },
                                    )
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            Text(
                                                text = profile.name,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.Medium,
                                            )
                                            if (!profile.isEditable) {
                                                Surface(
                                                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                                                    shape = RoundedCornerShape(6.dp),
                                                ) {
                                                    Text(
                                                        text = "内置",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                                    )
                                                }
                                            } else if (profile.isCustomOnly) {
                                                Surface(
                                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                                    shape = RoundedCornerShape(6.dp),
                                                ) {
                                                    Text(
                                                        text = "本地",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                                    )
                                                }
                                            } else if (profile.isOverridden) {
                                                Surface(
                                                    color = MaterialTheme.colorScheme.tertiaryContainer,
                                                    shape = RoundedCornerShape(6.dp),
                                                ) {
                                                    Text(
                                                        text = "已覆盖",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                                    )
                                                }
                                            }
                                        }
                                        Text(
                                            text = modeLabel,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                if (profile.isEditable) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        if (profile.isCustomOnly) {
                                            TextButton(
                                                onClick = {
                                                    scope.launch(Dispatchers.IO) {
                                                        M2mManager.deleteCustomAppMatchProfile(profile.name)
                                                    }
                                                },
                                            ) {
                                                Text(
                                                    "删除",
                                                    style = MaterialTheme.typography.labelMedium,
                                                    color = MaterialTheme.colorScheme.error,
                                                )
                                            }
                                        } else if (profile.isOverridden) {
                                            TextButton(
                                                onClick = {
                                                    scope.launch(Dispatchers.IO) {
                                                        M2mManager.resetAppMatchProfile(profile.name)
                                                    }
                                                },
                                            ) {
                                                Text("恢复默认", style = MaterialTheme.typography.labelMedium)
                                            }
                                        }
                                        TextButton(
                                            onClick = {
                                                context.startActivity(
                                                    M2mAppSelectActivity.profileIntent(context, profile.name),
                                                )
                                            },
                                        ) {
                                            Text("编辑", style = MaterialTheme.typography.labelMedium)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        AlertDialog(
            onDismissRequest = { showCreateDialog = false },
            title = { Text("新增分应用匹配方案") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = newProfileName,
                        onValueChange = {
                            newProfileName = it
                            createError = null
                        },
                        label = { Text("方案名称") },
                        supportingText = {
                            Text(
                                text = createError ?: "与 YAML 中同名方案将默认覆盖其配置",
                                color =
                                    if (createError != null) MaterialTheme.colorScheme.error
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                        isError = createError != null,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            M2mAccessControlMode.include to "仅包含",
                            M2mAccessControlMode.exclude to "排除",
                        ).forEach { (mode, label) ->
                            FilterChip(
                                selected = newProfileMode == mode,
                                onClick = { newProfileMode = mode },
                                label = { Text(label) },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val trimmed = newProfileName.trim()
                        val mode = newProfileMode
                        scope.launch {
                            val res = withContext(Dispatchers.IO) { M2mManager.createAppMatchProfile(trimmed, mode) }
                            res.onSuccess {
                                showCreateDialog = false
                                if (mode == M2mAccessControlMode.include || mode == M2mAccessControlMode.exclude) {
                                    context.startActivity(M2mAppSelectActivity.profileIntent(context, trimmed))
                                }
                            }.onFailure { err ->
                                createError = err.message ?: "创建失败"
                            }
                        }
                    },
                ) {
                    Text(
                        if (newProfileMode == M2mAccessControlMode.include ||
                            newProfileMode == M2mAccessControlMode.exclude
                        ) {
                            "创建并选应用"
                        } else {
                            "创建"
                        },
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showCreateDialog = false }) {
                    Text("取消")
                }
            },
        )
    }
}
