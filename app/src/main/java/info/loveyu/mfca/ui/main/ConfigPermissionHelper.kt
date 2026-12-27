package info.loveyu.mfca.ui.main

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import info.loveyu.mfca.config.models.AppConfig

/**
 * 按当前配置动态计算所需运行时权限与引导说明，避免后台 Service 缺权却无法弹窗的问题。
 */
internal object ConfigPermissionHelper {

    /**
     * 计算当前配置依赖的全部 Android 运行时权限（不含后台定位，后台定位须在前台定位授予后单独申请）。
     */
    fun requiredRuntimePermissions(
        config: AppConfig?,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): List<String> {
        val perms = linkedSetOf<String>()
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            perms += Manifest.permission.POST_NOTIFICATIONS
            perms += Manifest.permission.NEARBY_WIFI_DEVICES
        }
        perms += Manifest.permission.ACCESS_FINE_LOCATION

        if (config != null) {
            for (sys in config.inputs.system) {
                if (sys.sms.received) perms += Manifest.permission.RECEIVE_SMS
                if (sys.sms.sent) perms += Manifest.permission.READ_SMS
                if (sys.call.incoming || sys.call.outgoing) {
                    perms += Manifest.permission.READ_PHONE_STATE
                    perms += Manifest.permission.READ_CALL_LOG
                    perms += Manifest.permission.READ_CONTACTS
                }
                if (sys.cellTower.enabled) {
                    perms += Manifest.permission.READ_PHONE_STATE
                    perms += Manifest.permission.ACCESS_FINE_LOCATION
                }
                if (sys.network.bluetooth && sdkInt >= Build.VERSION_CODES.S) {
                    perms += Manifest.permission.BLUETOOTH_CONNECT
                }
            }
            if (config.quickSettings.sendImage) {
                if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
                    perms += Manifest.permission.READ_MEDIA_IMAGES
                } else {
                    perms += Manifest.permission.READ_EXTERNAL_STORAGE
                }
            }
        }
        return perms.toList()
    }

    fun missingRuntimePermissions(context: Context, config: AppConfig?): List<String> =
        filterMissingPermissions(
            required = requiredRuntimePermissions(config),
            isGranted = { perm ->
                ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
            },
            sdkInt = Build.VERSION.SDK_INT,
        )

    /** 过滤缺失权限；Android 14+ 下选择性照片授权 `READ_MEDIA_VISUAL_USER_SELECTED` 视为已满足相册读取需求。 */
    internal fun filterMissingPermissions(
        required: List<String>,
        isGranted: (String) -> Boolean,
        sdkInt: Int = Build.VERSION.SDK_INT,
    ): List<String> =
        required.filterNot { perm ->
            isGranted(perm) ||
                (perm == Manifest.permission.READ_MEDIA_IMAGES &&
                    sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                    isGranted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED))
        }

    fun permissionDisplayName(permission: String): String =
        when (permission) {
            Manifest.permission.POST_NOTIFICATIONS -> "通知显示"
            Manifest.permission.ACCESS_FINE_LOCATION -> "精确位置（WiFi/基站）"
            Manifest.permission.NEARBY_WIFI_DEVICES -> "附近 WiFi 设备"
            Manifest.permission.RECEIVE_SMS -> "接收短信"
            Manifest.permission.READ_SMS -> "读取短信（已发短信）"
            Manifest.permission.READ_PHONE_STATE -> "电话状态（通话/基站）"
            Manifest.permission.READ_CALL_LOG -> "通话记录（来去电号码）"
            Manifest.permission.READ_CONTACTS -> "通讯录（通话联系人名称与头像）"
            Manifest.permission.BLUETOOTH_CONNECT -> "蓝牙连接状态"
            Manifest.permission.BLUETOOTH_SCAN -> "附近蓝牙设备扫描"
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_EXTERNAL_STORAGE,
            -> "相册图片读取"
            else -> permission.substringAfterLast('.')
        }

    /**
     * 若有权限被系统拒绝且不再弹出（如 MIUI 敏感短信/通话权限），展示一次说明弹窗引导前往应用权限页。
     */
    fun showSettingsGuideIfPermanentlyDenied(activity: Activity, deniedPermissions: List<String>) {
        if (deniedPermissions.isEmpty() || activity.isFinishing || activity.isDestroyed) return
        val actuallyMissing =
            filterMissingPermissions(
                required = deniedPermissions,
                isGranted = { perm ->
                    ContextCompat.checkSelfPermission(activity, perm) == PackageManager.PERMISSION_GRANTED
                },
                sdkInt = Build.VERSION.SDK_INT,
            )
        val permanentlyDenied =
            actuallyMissing.filter { perm ->
                !ActivityCompat.shouldShowRequestPermissionRationale(activity, perm)
            }
        if (permanentlyDenied.isEmpty()) return

        val names = permanentlyDenied.joinToString("\n") { "• ${permissionDisplayName(it)}" }
        AlertDialog.Builder(activity)
            .setTitle("需要开启系统权限")
            .setMessage("当前配置依赖以下权限，请前往应用权限管理手动开启：\n\n$names")
            .setPositiveButton("去开启") { _, _ ->
                try {
                    activity.startActivity(
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.parse("package:${activity.packageName}")
                        },
                    )
                } catch (_: Exception) {
                }
            }
            .setNegativeButton("稍后", null)
            .show()
    }
}
