package info.loveyu.mfca.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import info.loveyu.mfca.ui.popup.PopupPermissionHelper

/**
 * 后台弹窗权限引导卡片（悬浮窗权限 + 国产 ROM「后台弹出界面」跳转）。
 */
@Composable
fun PopupPermissionCard() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var canOverlay by remember { mutableStateOf(PopupPermissionHelper.canDrawOverlays(context)) }
    var canNotify by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val hasCustomBgPopup = remember { PopupPermissionHelper.hasCustomBackgroundPopupSetting() }

    DisposableEffect(lifecycleOwner) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    canOverlay = PopupPermissionHelper.canDrawOverlays(context)
                    canNotify =
                        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                        PackageManager.PERMISSION_GRANTED
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("后台弹出界面与悬浮窗")
                Text(
                    text = if (canOverlay) "悬浮窗已授权" else "悬浮窗未授权",
                    style = MaterialTheme.typography.bodySmall,
                    color =
                        if (canOverlay) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                )
            }
            Text(
                text =
                    if (hasCustomBgPopup) {
                        "用于在后台弹出脚本提示框或网页窗口；请同时在系统权限中开启「后台弹出界面」。"
                    } else {
                        "用于在后台弹出脚本提示框或网页窗口；未授权或锁屏时将自动降级为高优先级通知。"
                    },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text =
                    if (canNotify) {
                        "通知兜底权限：已授权"
                    } else {
                        "通知兜底权限：未授权（后台弹窗被拦截或锁屏时无法发送兜底通知）"
                    },
                style = MaterialTheme.typography.bodySmall,
                color =
                    if (canNotify) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { PopupPermissionHelper.openOverlayPermissionSettings(context) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("悬浮窗权限")
                }
                if (hasCustomBgPopup) {
                    OutlinedButton(
                        onClick = { PopupPermissionHelper.openBackgroundPopupSettings(context) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("后台弹出界面")
                    }
                }
            }
            if (!canNotify) {
                OutlinedButton(
                    onClick = {
                        info.loveyu.mfca.ui.notification.NotificationSettingsNavigator
                            .openAppNotificationSettings(context)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("开启通知兜底权限")
                }
            }
        }
    }
}
