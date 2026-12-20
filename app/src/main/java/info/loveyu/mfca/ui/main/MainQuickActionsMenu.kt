package info.loveyu.mfca.ui.main

import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.ContentPasteGo
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import info.loveyu.mfca.R
import info.loveyu.mfca.service.ForwardServiceNotificationDelegate

/** 首页顶部栏常驻的快捷入口按钮：始终展示全部快捷入口，复用通知栏同源 Intent 触发。 */
@Composable
fun MainQuickActionsMenu() {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(false) }

    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(
                imageVector = Icons.Default.Bolt,
                contentDescription = "快捷入口",
            )
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
        ) {
            DropdownMenuItem(
                text = { Text(stringResource(R.string.notification_action_send_clipboard)) },
                leadingIcon = { Icon(Icons.Default.ContentPasteGo, contentDescription = null) },
                onClick = {
                    expanded = false
                    context.startActivity(
                        ForwardServiceNotificationDelegate.createSendClipboardIntent(context),
                    )
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.notification_action_send_image)) },
                leadingIcon = { Icon(Icons.Default.Image, contentDescription = null) },
                onClick = {
                    expanded = false
                    context.startActivity(
                        ForwardServiceNotificationDelegate.createSendImageIntent(context),
                    )
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.notification_action_status)) },
                leadingIcon = { Icon(Icons.Default.Info, contentDescription = null) },
                onClick = {
                    expanded = false
                    context.startActivity(
                        ForwardServiceNotificationDelegate.createStatusIntent(context),
                    )
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.notification_action_input_method)) },
                leadingIcon = { Icon(Icons.Default.Keyboard, contentDescription = null) },
                onClick = {
                    expanded = false
                    context.startActivity(
                        ForwardServiceNotificationDelegate.createInputMethodIntent(context),
                    )
                },
            )
        }
    }
}
