package info.loveyu.mfca.ui.popup

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * 后台弹窗相关权限检查与设置页跳转工具。
 */
internal object PopupPermissionHelper {
    /** 检查是否已授予悬浮窗权限（原生 Android 及部分 ROM 的后台启动豁免条件）。 */
    fun canDrawOverlays(context: Context): Boolean = Settings.canDrawOverlays(context)

    /** 检查是否属于常见带独立「后台弹出界面」开关的国产 ROM（同时比对 manufacturer 与 brand）。 */
    fun hasCustomBackgroundPopupSetting(): Boolean {
        val m = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase()
        return m.contains("xiaomi") ||
            m.contains("redmi") ||
            m.contains("poco") ||
            m.contains("oppo") ||
            m.contains("oneplus") ||
            m.contains("realme") ||
            m.contains("vivo") ||
            m.contains("iqoo")
    }

    /** 跳转到系统「显示在其他应用上层」授权页。 */
    fun openOverlayPermissionSettings(context: Context) {
        val intent =
            Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}"),
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        runCatching { context.startActivity(intent) }.onFailure { openAppDetailsSettings(context) }
    }

    /** 尽量跳转国产 ROM 的「后台弹出界面 / 应用权限」页面，失败则回退到应用详情页。 */
    fun openBackgroundPopupSettings(context: Context) {
        val m = "${Build.MANUFACTURER} ${Build.BRAND}".lowercase()
        val candidates = mutableListOf<Intent>()

        if (m.contains("xiaomi") || m.contains("redmi") || m.contains("poco")) {
            candidates +=
                Intent("miui.intent.action.APP_PERM_EDITOR").apply {
                    component =
                        ComponentName(
                            "com.miui.securitycenter",
                            "com.miui.permcenter.permissions.PermissionsEditorActivity",
                        )
                    putExtra("extra_pkgname", context.packageName)
                }
        }
        if (m.contains("vivo") || m.contains("iqoo")) {
            candidates +=
                Intent().apply {
                    component =
                        ComponentName(
                            "com.vivo.permissionmanager",
                            "com.vivo.permissionmanager.activity.SoftPermissionDetailActivity",
                        )
                    putExtra("packagename", context.packageName)
                }
        }

        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val launched = runCatching { context.startActivity(intent) }.isSuccess
            if (launched) return
        }
        openAppDetailsSettings(context)
    }

    /** 跳转到系统应用详情页。 */
    fun openAppDetailsSettings(context: Context) {
        val intent =
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        runCatching { context.startActivity(intent) }
    }
}
