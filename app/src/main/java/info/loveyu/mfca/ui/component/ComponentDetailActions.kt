package info.loveyu.mfca.ui.component

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import info.loveyu.mfca.ui.log.UnifiedLogActivity
import info.loveyu.mfca.ui.log.UnifiedLogSource
import info.loveyu.mfca.ui.notification.CapturedNotificationsActivity
import info.loveyu.mfca.ui.notification.NotificationSettingsNavigator
import info.loveyu.mfca.ui.tools.ToolsActivity

/** 组件详情抽屉底部快捷跳转动作（程序状态管理 / Syncthing / 通知捕获与权限 / UDP2RAW 日志）。 */
@Composable
internal fun ComponentQuickActionsSection(
    component: ComponentStatus,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val isAppCheck =
        component.id == "local_app_check" || component.details.startsWith("Type: appMonitor")
    val isSyncthing = component.id == "syncthing_core"
    val isNotificationInput =
        component.type == ComponentType.SYSTEM_INPUT && component.details.startsWith("Type: notification")
    val notifDisconnected = isNotificationInput && component.details.contains("Listener Connected: false")

    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (isAppCheck || isSyncthing) {
            val route = if (isAppCheck) ToolsActivity.ROUTE_APP_CHECK else ToolsActivity.ROUTE_SYNCTHING
            val label = if (isAppCheck) "打开程序状态检查管理" else "打开 Syncthing 管理"
            FilledTonalButton(
                onClick = {
                    onDismiss()
                    context.startActivity(
                        Intent(context, ToolsActivity::class.java).apply {
                            putExtra(ToolsActivity.EXTRA_INITIAL_ROUTE, route)
                        },
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(label)
            }
        }

        if (isNotificationInput) {
            if (notifDisconnected) {
                FilledTonalButton(
                    onClick = {
                        onDismiss()
                        NotificationSettingsNavigator.openNotificationListenerSettings(context)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Default.Notifications, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("开启通知使用权")
                }
            }
            OutlinedButton(
                onClick = {
                    onDismiss()
                    context.startActivity(Intent(context, CapturedNotificationsActivity::class.java))
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.AutoMirrored.Filled.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("查看捕获通知记录")
            }
        }

        if (component.type == ComponentType.UDP2RAW) {
            TextButton(
                onClick = {
                    context.startActivity(
                        UnifiedLogActivity.intent(
                            context,
                            UnifiedLogSource.UDP2RAW,
                            udp2rawName = component.name,
                        ),
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Default.Info, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("查看进程日志")
            }
        }
    }
}
