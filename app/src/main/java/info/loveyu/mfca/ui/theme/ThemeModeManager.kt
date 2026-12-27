package info.loveyu.mfca.ui.theme

import android.content.Context
import android.graphics.drawable.ColorDrawable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

object ThemeModeManager {
    private val _themeMode = MutableStateFlow("auto")
    val themeMode: StateFlow<String> = _themeMode

    private val lightSurfaceColor = 0xFFFDFCFF.toInt()
    private val darkSurfaceColor = 0xFF1A1C1E.toInt()

    fun initialize(context: Context) {
        val prefs = context.getSharedPreferences("mfca_prefs", Context.MODE_PRIVATE)
        _themeMode.value = prefs.getString("theme_mode", "auto") ?: "auto"
    }

    fun setThemeMode(mode: String, context: Context) {
        val prefs = context.getSharedPreferences("mfca_prefs", Context.MODE_PRIVATE)
        prefs.edit().putString("theme_mode", mode).apply()
        _themeMode.value = mode
    }

    fun isDarkTheme(context: Context): Boolean {
        val nightMode = context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK
        val systemDark = nightMode == android.content.res.Configuration.UI_MODE_NIGHT_YES
        return when (_themeMode.value) {
            "light" -> false
            "dark" -> true
            else -> systemDark
        }
    }

    fun applyWindowBackground(activity: android.app.Activity) {
        // 透明/半透明悬浮与弹窗 Activity 保留主题透明背景，避免覆写为不透明色块导致闪白/遮挡
        val attrs = activity.obtainStyledAttributes(intArrayOf(android.R.attr.windowIsTranslucent))
        val isTranslucent =
            try {
                attrs.getBoolean(0, false)
            } finally {
                attrs.recycle()
            }
        if (isTranslucent) return
        val isDark = isDarkTheme(activity)
        val color = if (isDark) darkSurfaceColor else lightSurfaceColor
        activity.window.setBackgroundDrawable(ColorDrawable(color))
    }
}
