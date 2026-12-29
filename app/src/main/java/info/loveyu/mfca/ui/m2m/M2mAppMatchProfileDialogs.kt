package info.loveyu.mfca.ui.m2m

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.config.models.M2mAccessControlMode

internal data class PendingProfileAction(
    val name: String,
    val isDelete: Boolean,
)

/** 新增分应用匹配方案弹窗。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CreateAppMatchProfileDialog(
    name: String,
    mode: M2mAccessControlMode,
    error: String?,
    onNameChange: (String) -> Unit,
    onModeChange: (M2mAccessControlMode) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新增分应用匹配方案") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = onNameChange,
                    label = { Text("方案名称") },
                    supportingText = {
                        Text(
                            text = error ?: "与 YAML 中同名方案将默认覆盖其配置",
                            color =
                                if (error != null) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    isError = error != null,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        M2mAccessControlMode.include to "仅包含",
                        M2mAccessControlMode.exclude to "排除",
                    ).forEach { (itemMode, label) ->
                        FilterChip(
                            selected = mode == itemMode,
                            onClick = { onModeChange(itemMode) },
                            label = { Text(label) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(
                    if (mode == M2mAccessControlMode.include || mode == M2mAccessControlMode.exclude) {
                        "创建并选应用"
                    } else {
                        "创建"
                    },
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/** 删除自定义方案或恢复默认配置的二次确认弹窗。 */
@Composable
internal fun ConfirmAppMatchProfileActionDialog(
    action: PendingProfileAction,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (action.isDelete) "确认删除匹配方案" else "确认恢复默认配置") },
        text = {
            Text(
                if (action.isDelete) {
                    "将永久删除本地分应用方案「${action.name}」，确定继续吗？"
                } else {
                    "将放弃本地对方案「${action.name}」的自定义覆盖并恢复为 YAML 默认配置，确定继续吗？"
                },
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(
                    if (action.isDelete) "确认删除" else "确认恢复",
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
