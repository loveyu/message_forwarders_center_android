package info.loveyu.mfca.ui.main

import android.content.Context
import android.content.Intent
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.lifecycleScope
import info.loveyu.mfca.ui.main.MainActivity
import info.loveyu.mfca.R
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.util.AppStatusManager
import info.loveyu.mfca.util.Preferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class BottomTab(
    val icon: ImageVector,
    val labelResId: Int
) {
    HOME(Icons.Default.Home, R.string.tab_home),
    NOTIFY_HISTORY(Icons.Default.Notifications, R.string.tab_notify_history),
    CLIPBOARD_HISTORY(Icons.Default.ContentPaste, R.string.tab_clipboard_history),
    VPN(Icons.Default.Security, R.string.tab_vpn),
}

fun MainActivity.ensureServiceRunning() {
    if (!ForwardService.isServiceAlive()) {
        val appCtx = applicationContext
        lifecycleScope.launch {
            val isRunning = withContext(Dispatchers.IO) {
                AppStatusManager.loadStatus(appCtx).isRunning
            }
            if (!ForwardService.isServiceAlive()) {
                val intent = Intent(appCtx, ForwardService::class.java).apply {
                    action = if (isRunning) ForwardService.ACTION_START else ForwardService.ACTION_INIT
                }
                runCatching { appCtx.startForegroundService(intent) }.onFailure { e ->
                    info.loveyu.mfca.util.LogManager.logWarn(
                        "SERVICE",
                        "MainActivity 启动 ForwardService 受限: ${e.message}",
                    )
                }
            }
        }
    } else {
        ForwardService.refreshNotification()
    }
}

private const val BATTERY_OPT_PROMPT_VERSION = 2

fun MainActivity.promptBatteryOptimization(): Boolean {
    val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
    if (pm.isIgnoringBatteryOptimizations(packageName)) return false
    val prefs = Preferences(this)
    if (prefs.batteryOptPromptedVersion >= BATTERY_OPT_PROMPT_VERSION) return false
    val launched = info.loveyu.mfca.ui.settings.requestIgnoreBatteryOptimization(this, showToastOnFailure = false)
    if (launched) {
        prefs.batteryOptPrompted = true
        prefs.batteryOptPromptedVersion = BATTERY_OPT_PROMPT_VERSION
    }
    return launched
}

@Composable
fun MainBottomBar(
    tabs: List<BottomTab>,
    selectedTab: BottomTab,
    showTabLabel: Boolean,
    onTabSelected: (BottomTab) -> Unit,
) {
    NavigationBar {
        tabs.forEach { tab ->
            NavigationBarItem(
                icon = { Icon(tab.icon, contentDescription = null) },
                label = if (showTabLabel) { { Text(stringResource(tab.labelResId)) } } else null,
                selected = selectedTab == tab,
                onClick = { onTabSelected(tab) },
            )
        }
    }
}
