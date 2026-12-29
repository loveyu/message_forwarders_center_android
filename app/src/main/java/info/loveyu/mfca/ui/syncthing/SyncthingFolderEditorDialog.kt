@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package info.loveyu.mfca.ui.syncthing

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import info.loveyu.mfca.syncthing.SyncthingDeviceDetail
import info.loveyu.mfca.syncthing.SyncthingFolderConfig
import info.loveyu.mfca.syncthing.SyncthingFolderDeviceRef
import info.loveyu.mfca.syncthing.SyncthingFormatHelper

private val FOLDER_TYPES = listOf("sendreceive", "sendonly", "receiveonly", "receiveencrypted")
private val PULL_ORDERS = listOf("random", "alphabetic", "smallestFirst", "largestFirst", "oldestFirst", "newestFirst")

/** 全屏新建/编辑同步目录界面（支持 SAF 选目录、共享设备勾选与可折叠高级同步选项）。 */
@Composable
internal fun SyncthingFolderEditorDialog(
    initial: SyncthingFolderConfig,
    isNew: Boolean,
    busy: Boolean,
    availableDevices: List<SyncthingDeviceDetail>,
    onDismiss: () -> Unit,
    onSave: (SyncthingFolderConfig) -> Unit,
    onDelete: (() -> Unit)? = null,
) {
    var folderId by remember(initial) { mutableStateOf(initial.id.ifBlank { SyncthingFormatHelper.generateFolderId() }) }
    var label by remember(initial) { mutableStateOf(initial.label) }
    var path by remember(initial) { mutableStateOf(initial.path) }
    var type by remember(initial) { mutableStateOf(initial.type) }
    var paused by remember(initial) { mutableStateOf(initial.paused) }
    var ignorePerms by remember(initial) { mutableStateOf(initial.ignorePerms) }
    var ignoreDelete by remember(initial) { mutableStateOf(initial.ignoreDelete) }
    var fsWatcherEnabled by remember(initial) { mutableStateOf(initial.fsWatcherEnabled) }
    var fsWatcherDelayText by remember(initial) { mutableStateOf(initial.fsWatcherDelayS.toString()) }
    var rescanIntervalText by remember(initial) { mutableStateOf(initial.rescanIntervalS.toString()) }
    var order by remember(initial) { mutableStateOf(initial.order) }
    var minDiskFreeText by remember(initial) { mutableStateOf(initial.minDiskFreeValue.toString()) }
    var versioningType by remember(initial) { mutableStateOf(initial.versioningType) }
    var versioningParam by remember(initial) {
        mutableStateOf(
            when (initial.versioningType) {
                "trashcan" -> initial.versioningParams["cleanoutDays"] ?: "0"
                "simple" -> initial.versioningParams["keep"] ?: "5"
                "staggered" -> initial.versioningParams["maxAge"] ?: "31536000"
                else -> ""
            },
        )
    }
    var selectedDevices by remember(initial) { mutableStateOf(initial.devices.map { it.deviceId }.toSet()) }
    var showAdvanced by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    val dirPicker =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            val resolved = SyncthingFormatHelper.extractPathFromSafTreeUri(uri?.toString())
            if (!resolved.isNullOrBlank()) path = resolved
        }

    fun submit() {
        val existingRefs = initial.devices.associateBy { it.deviceId }
        val deviceRefs = selectedDevices.map { devId -> existingRefs[devId] ?: SyncthingFolderDeviceRef(deviceId = devId) }
        val verParams =
            when (versioningType) {
                "trashcan" -> mapOf("cleanoutDays" to versioningParam.ifBlank { "0" })
                "simple" -> mapOf("keep" to versioningParam.ifBlank { "5" })
                "staggered" -> mapOf("maxAge" to versioningParam.ifBlank { "31536000" })
                else -> emptyMap()
            }
        onSave(
            initial.copy(
                id = folderId.trim(),
                label = label.trim(),
                path = path.trim(),
                type = type,
                paused = paused,
                ignorePerms = ignorePerms,
                ignoreDelete = ignoreDelete,
                fsWatcherEnabled = fsWatcherEnabled,
                fsWatcherDelayS = fsWatcherDelayText.toIntOrNull()?.coerceAtLeast(1) ?: 10,
                rescanIntervalS = rescanIntervalText.toIntOrNull()?.coerceAtLeast(0) ?: 3600,
                order = order,
                minDiskFreeValue = minDiskFreeText.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 1.0,
                versioningType = versioningType,
                versioningParams = verParams,
                devices = deviceRefs,
            ),
        )
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(if (isNew) "添加同步目录" else "编辑目录") },
                    navigationIcon = { IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, contentDescription = "关闭") } },
                    actions = { TextButton(enabled = !busy && folderId.isNotBlank() && path.isNotBlank(), onClick = ::submit) { Text("保存") } },
                )
            },
        ) { innerPadding ->
            Column(
                modifier =
                    Modifier.fillMaxSize()
                        .padding(innerPadding)
                        .imePadding()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("目录名称（Label）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = folderId,
                    onValueChange = { folderId = it },
                    enabled = isNew,
                    label = { Text("目录 ID") },
                    singleLine = true,
                    trailingIcon = {
                        if (isNew) TextButton(onClick = { folderId = SyncthingFormatHelper.generateFolderId() }) { Text("随机") }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = path,
                    onValueChange = { path = it },
                    label = { Text("本地路径") },
                    placeholder = { Text("/storage/emulated/0/Documents/Sync") },
                    singleLine = true,
                    trailingIcon = { TextButton(onClick = { dirPicker.launch(null) }) { Text("选择") } },
                    modifier = Modifier.fillMaxWidth(),
                )

                Text("目录类型", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    FOLDER_TYPES.forEach { t ->
                        FilterChip(selected = type == t, onClick = { type = t }, label = { Text(SyncthingFormatHelper.folderTypeLabel(t)) })
                    }
                }

                if (availableDevices.isNotEmpty()) {
                    Text("共享设备", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Column {
                        availableDevices.forEach { dev ->
                            val checked = dev.config.deviceId in selectedDevices
                            Row(
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .clickable {
                                            selectedDevices = if (!checked) selectedDevices + dev.config.deviceId else selectedDevices - dev.config.deviceId
                                        }
                                        .padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(checked = checked, onCheckedChange = { next ->
                                    selectedDevices = if (next) selectedDevices + dev.config.deviceId else selectedDevices - dev.config.deviceId
                                })
                                Text(dev.displayName, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }

                EditorSwitchRow("暂停同步", paused) { paused = it }
                EditorSwitchRow("监听文件系统变更（实时同步）", fsWatcherEnabled) { fsWatcherEnabled = it }

                HorizontalDivider()
                TextButton(onClick = { showAdvanced = !showAdvanced }) {
                    Text(if (showAdvanced) "收起高级选项" else "展开高级选项（权限、扫描间隔、版本控制）")
                }

                if (showAdvanced) {
                    EditorSwitchRow("忽略文件权限（Android 推荐开启）", ignorePerms) { ignorePerms = it }
                    EditorSwitchRow("忽略远端删除操作", ignoreDelete) { ignoreDelete = it }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = rescanIntervalText,
                            onValueChange = { rescanIntervalText = it.filter(Char::isDigit) },
                            label = { Text("扫描间隔(秒)") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = fsWatcherDelayText,
                            onValueChange = { fsWatcherDelayText = it.filter(Char::isDigit) },
                            label = { Text("监听延迟(秒)") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                    }
                    OutlinedTextField(
                        value = minDiskFreeText,
                        onValueChange = { minDiskFreeText = it },
                        label = { Text("最小剩余空间 (${initial.minDiskFreeUnit.ifBlank { "%" }})") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("拉取顺序", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        PULL_ORDERS.forEach { o ->
                            FilterChip(selected = order == o, onClick = { order = o }, label = { Text(SyncthingFormatHelper.pullOrderLabel(o)) })
                        }
                    }
                    SyncthingVersioningSection(
                        versioningType = versioningType,
                        versioningParam = versioningParam,
                        onSelectType = { vt, defaultParam -> versioningType = vt; versioningParam = defaultParam },
                        onParamChange = { versioningParam = it },
                    )
                }

                if (!isNew && onDelete != null) {
                    HorizontalDivider()
                    TextButton(onClick = { showDeleteConfirm = true }) {
                        Text("移除此同步目录", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }

    if (showDeleteConfirm && onDelete != null) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("确认移除同步目录") },
            text = { Text("仅从 Syncthing 配置中移除「${initial.label.ifBlank { initial.id }}」，不会删除手机本地文件。确定继续吗？") },
            confirmButton = {
                TextButton(onClick = { showDeleteConfirm = false; onDelete() }) {
                    Text("确认移除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { showDeleteConfirm = false }) { Text("取消") } },
        )
    }
}
