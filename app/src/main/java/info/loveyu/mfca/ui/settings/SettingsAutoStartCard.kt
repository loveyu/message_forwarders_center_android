package info.loveyu.mfca.ui.settings

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

@Composable
fun AutoStartCard(
    autoStart: Boolean,
    onAutoStartChange: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val isXiaomi = remember { isXiaomiDevice() }
    var batteryIgnored by remember { mutableStateOf(isBatteryOptimizationIgnored(context)) }
    var exactAlarmAllowed by remember { mutableStateOf(canScheduleExactAlarms(context)) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                batteryIgnored = isBatteryOptimizationIgnored(context)
                exactAlarmAllowed = canScheduleExactAlarms(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("开机自启动", style = MaterialTheme.typography.titleMedium)
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text =
                            if (batteryIgnored) {
                                "系统电池优化白名单：已放行"
                            } else {
                                "系统电池优化白名单：未放行（重启及休眠保活易被拦截）"
                            },
                        style = MaterialTheme.typography.bodySmall,
                        color =
                            if (batteryIgnored) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                    )
                    Text(
                        text =
                            if (exactAlarmAllowed) {
                                "精确闹钟（休眠心跳）：已允许"
                            } else {
                                "精确闹钟（休眠心跳）：未允许（熄屏易被对齐延迟导致 MQTT 断连）"
                            },
                        style = MaterialTheme.typography.bodySmall,
                        color =
                            if (exactAlarmAllowed) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                    )
                }
                Switch(checked = autoStart, onCheckedChange = onAutoStartChange)
            }

            Text(
                text =
                    if (isXiaomi) {
                        "HyperOS/MIUI 的「省电策略无限制」不等同于 Android 原生电池优化白名单，建议分别放行「原生电池优化」「小米省电策略」与「精确闹钟」，并在应用设置中开启自启动。"
                    } else {
                        "建议同时放行系统电池优化白名单与「闹钟和提醒」权限，并在系统应用设置中允许后台运行与自启动。"
                    },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (!batteryIgnored || !exactAlarmAllowed) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!batteryIgnored) {
                        OutlinedButton(
                            onClick = { requestIgnoreBatteryOptimization(context) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (isXiaomi) "原生电池优化" else "忽略电池优化")
                        }
                    }
                    if (!exactAlarmAllowed) {
                        OutlinedButton(
                            onClick = { requestExactAlarmPermission(context) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("允许精确闹钟")
                        }
                    }
                }
            }

            if (isXiaomi) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = { openXiaomiBatteryStrategy(context) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("小米省电策略")
                    }
                    OutlinedButton(
                        onClick = { openAppDetailsSettings(context) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("系统应用设置")
                    }
                }
            } else {
                OutlinedButton(
                    onClick = { openAppDetailsSettings(context) },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("系统自启/省电设置")
                }
            }
        }
    }
}

internal fun isXiaomiDevice(): Boolean {
    val manufacturer = Build.MANUFACTURER.orEmpty().lowercase()
    val brand = Build.BRAND.orEmpty().lowercase()
    return manufacturer == "xiaomi" || brand in setOf("xiaomi", "redmi", "poco")
}

private fun isBatteryOptimizationIgnored(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

private fun canScheduleExactAlarms(context: Context): Boolean {
    val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
    return am.canScheduleExactAlarms()
}

/**
 * 请求加入 Android 原生电池优化白名单。
 *
 * 优先定向至 `com.android.settings`（AOSP 原生弹窗），避免在 HyperOS/MIUI 上被
 * `com.miui.securitycenter` 以更高优先级劫持到仅修改小米省电策略的页面。
 */
@SuppressLint("BatteryLife")
internal fun requestIgnoreBatteryOptimization(
    context: Context,
    showToastOnFailure: Boolean = true,
): Boolean {
    val pkgUri = Uri.parse("package:${context.packageName}")
    val candidates =
        listOf(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = pkgUri
                setPackage("com.android.settings")
            },
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = pkgUri
            },
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
        )
    for (intent in candidates) {
        if (runCatching { context.startActivity(intent) }.isSuccess) {
            return true
        }
    }
    if (showToastOnFailure) {
        Toast.makeText(context, "无法打开电池优化设置，请手动在系统设置中放行", Toast.LENGTH_SHORT).show()
    }
    return false
}

/** 打开小米安全中心的省电策略页（控制小米 Millet 无限制策略），不可用时回退应用详情页。 */
@SuppressLint("BatteryLife")
private fun openXiaomiBatteryStrategy(context: Context) {
    val intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            setPackage("com.miui.securitycenter")
        }
    runCatching { context.startActivity(intent) }
        .onFailure { openAppDetailsSettings(context) }
}

private fun requestExactAlarmPermission(context: Context) {
    val candidates =
        listOf(
            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = Uri.parse("package:${context.packageName}")
            },
            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM),
        )
    for (intent in candidates) {
        if (runCatching { context.startActivity(intent) }.isSuccess) {
            return
        }
    }
    openAppDetailsSettings(context)
}

private fun openAppDetailsSettings(context: Context) {
    val intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
        }
    runCatching { context.startActivity(intent) }
        .onFailure { Toast.makeText(context, "无法打开系统应用设置", Toast.LENGTH_SHORT).show() }
}
