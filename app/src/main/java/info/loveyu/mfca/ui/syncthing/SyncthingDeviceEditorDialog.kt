@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package info.loveyu.mfca.ui.syncthing

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.widget.Toast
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import info.loveyu.mfca.syncthing.SyncthingDeviceConfig
import info.loveyu.mfca.syncthing.SyncthingFolderDetail
import info.loveyu.mfca.syncthing.SyncthingFormatHelper

private val COMPRESSION_MODES = listOf("metadata", "always", "never")

/** 全屏新建/编辑远端设备界面（支持扫码录入 Device ID、共享目录勾选与可折叠高级选项）。 */
@Composable
internal fun SyncthingDeviceEditorDialog(
    initial: SyncthingDeviceConfig,
    initialSharedFolderIds: Set<String>,
    isNew: Boolean,
    busy: Boolean,
    availableFolders: List<SyncthingFolderDetail>,
    onDismiss: () -> Unit,
    onSave: (SyncthingDeviceConfig, Set<String>) -> Unit,
    onDelete: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    var deviceId by remember(initial) { mutableStateOf(initial.deviceId) }
    var name by remember(initial) { mutableStateOf(initial.name) }
    var addressesText by remember(initial) { mutableStateOf(initial.addresses.joinToString(", ")) }
    var compression by remember(initial) { mutableStateOf(initial.compression) }
    var paused by remember(initial) { mutableStateOf(initial.paused) }
    var introducer by remember(initial) { mutableStateOf(initial.introducer) }
    var autoAcceptFolders by remember(initial) { mutableStateOf(initial.autoAcceptFolders) }
    var untrusted by remember(initial) { mutableStateOf(initial.untrusted) }
    var maxSendText by remember(initial) { mutableStateOf(initial.maxSendKbps.toString()) }
    var maxRecvText by remember(initial) { mutableStateOf(initial.maxRecvKbps.toString()) }
    var sharedFolders by remember(initialSharedFolderIds) { mutableStateOf(initialSharedFolderIds) }
    var showAdvanced by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    val qrLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == Activity.RESULT_OK) {
                val scanned = res.data?.getStringExtra(SyncthingQrScanActivity.EXTRA_SCANNED_ID)
                if (!scanned.isNullOrBlank()) deviceId = scanned
            }
        }
    val cameraPermLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                qrLauncher.launch(SyncthingQrScanActivity.createIntent(context))
            } else {
                Toast.makeText(context, "未授予相机权限，无法扫码", Toast.LENGTH_SHORT).show()
            }
        }

    val normalizedId = SyncthingFormatHelper.normalizeDeviceId(deviceId)
    val idValid = SyncthingFormatHelper.isLikelyValidDeviceId(normalizedId)

    fun submit() {
        onSave(
            initial.copy(
                deviceId = normalizedId,
                name = name.trim(),
                addresses = SyncthingFormatHelper.parseCsvList(addressesText, listOf("dynamic")),
                compression = compression,
                paused = paused,
                introducer = introducer,
                autoAcceptFolders = autoAcceptFolders,
                untrusted = untrusted,
                maxSendKbps = maxSendText.toIntOrNull()?.coerceAtLeast(0) ?: 0,
                maxRecvKbps = maxRecvText.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            ),
            sharedFolders,
        )
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(if (isNew) "添加远端设备" else "编辑设备") },
                    navigationIcon = { IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, contentDescription = "关闭") } },
                    actions = { TextButton(enabled = !busy && idValid, onClick = ::submit) { Text("保存") } },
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
                    value = deviceId,
                    onValueChange = { deviceId = it },
                    enabled = isNew,
                    label = { Text("Device ID") },
                    supportingText = {
                        if (isNew && deviceId.isNotBlank() && !idValid) {
                            Text("Device ID 应为 56 位 Base32 字符（可用 - 分隔）")
                        }
                    },
                    isError = isNew && deviceId.isNotBlank() && !idValid,
                    trailingIcon = {
                        if (isNew) {
                            TextButton(
                                onClick = {
                                    val granted =
                                        ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                                            PackageManager.PERMISSION_GRANTED
                                    if (granted) {
                                        qrLauncher.launch(SyncthingQrScanActivity.createIntent(context))
                                    } else {
                                        cameraPermLauncher.launch(Manifest.permission.CAMERA)
                                    }
                                },
                            ) { Text("扫码") }
                        }
                    },
                    singleLine = false,
                    maxLines = 2,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("设备名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (availableFolders.isNotEmpty()) {
                    Text("共享目录", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Column {
                        availableFolders.forEach { f ->
                            val checked = f.config.id in sharedFolders
                            Row(
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .clickable {
                                            sharedFolders = if (!checked) sharedFolders + f.config.id else sharedFolders - f.config.id
                                        }
                                        .padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(checked = checked, onCheckedChange = { next ->
                                    sharedFolders = if (next) sharedFolders + f.config.id else sharedFolders - f.config.id
                                })
                                Text(f.displayLabel, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }

                EditorSwitchRow("暂停同步", paused) { paused = it }

                HorizontalDivider()
                TextButton(onClick = { showAdvanced = !showAdvanced }) {
                    Text(if (showAdvanced) "收起高级选项" else "展开高级选项（地址、压缩、限速、介绍人）")
                }

                if (showAdvanced) {
                    OutlinedTextField(
                        value = addressesText,
                        onValueChange = { addressesText = it },
                        label = { Text("连接地址（逗号分隔，默认 dynamic）") },
                        placeholder = { Text("dynamic, tcp://192.168.1.2:22000") },
                        singleLine = false,
                        maxLines = 2,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("传输压缩", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        COMPRESSION_MODES.forEach { mode ->
                            FilterChip(
                                selected = compression == mode,
                                onClick = { compression = mode },
                                label = { Text(SyncthingFormatHelper.compressionLabel(mode)) },
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = maxSendText,
                            onValueChange = { maxSendText = it.filter(Char::isDigit) },
                            label = { Text("上传限速(KB/s)") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = maxRecvText,
                            onValueChange = { maxRecvText = it.filter(Char::isDigit) },
                            label = { Text("下载限速(KB/s)") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                    }
                    EditorSwitchRow("设为介绍人（Introducer）", introducer) { introducer = it }
                    EditorSwitchRow("自动接受此设备共享的目录", autoAcceptFolders) { autoAcceptFolders = it }
                    EditorSwitchRow("不受信任（仅发送加密数据）", untrusted) { untrusted = it }
                }

                if (!isNew && onDelete != null) {
                    HorizontalDivider()
                    TextButton(onClick = { showDeleteConfirm = true }) {
                        Text("移除此设备", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }

    if (showDeleteConfirm && onDelete != null) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("确认移除设备") },
            text = { Text("将断开并移除设备「${initial.name.ifBlank { initial.deviceId.take(7) }}」，不会删除本地文件。确定继续吗？") },
            confirmButton = {
                TextButton(onClick = { showDeleteConfirm = false; onDelete() }) {
                    Text("确认移除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { showDeleteConfirm = false }) { Text("取消") } },
        )
    }
}
