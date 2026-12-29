package info.loveyu.mfca.ui.main

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import info.loveyu.mfca.input.InputManager
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.ui.theme.MfcaTheme

class MainActivity : ComponentActivity() {
    val pendingNotifyId = mutableIntStateOf(-1)
    val pendingHighlight = mutableStateOf(false)
    val pendingTab = mutableStateOf<BottomTab?>(null)
    val pendingClipboardFilter = mutableStateOf<String?>(null)
    val pendingClipboardQuery = mutableStateOf<String?>(null)

    companion object {
        const val EXTRA_INITIAL_TAB = "tab"
        const val EXTRA_CLIPBOARD_FILTER = "clipboard_filter"
        const val EXTRA_CLIPBOARD_QUERY = "clipboard_query"

        /** 解析主页底部 Tab 名称（支持枚举名及常用简写）。 */
        fun parseTab(raw: String?): BottomTab? {
            return when (raw?.trim()?.lowercase()) {
                "home" -> BottomTab.HOME
                "notify", "notifications", "notify_history", "notify-history" -> BottomTab.NOTIFY_HISTORY
                "clipboard", "clipboard_history", "clipboard-history" -> BottomTab.CLIPBOARD_HISTORY
                "vpn", "m2m" -> BottomTab.VPN
                else -> null
            }
        }
    }

    private var lastPromptedPermissionSignature: String? = null

    private val runtimePermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val grantedAny = results.values.any { it }
        if (grantedAny && ForwardService.isServiceAlive()) {
            LinkManager.refreshNetworkState()
            InputManager.restartSystemInputs()
        }
        val denied = results.filterValues { !it }.keys.toList()
        if (denied.isNotEmpty()) {
            ConfigPermissionHelper.showSettingsGuideIfPermanentlyDenied(this, denied)
        }
        requestBackgroundLocationIfNeeded()
    }

    private val backgroundLocationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        if (ForwardService.isServiceAlive()) LinkManager.refreshNetworkState()
    }

    private var backgroundLocationPrompted = false
    private var deferNextResumePrompts = false
    private var resumePromptBlocked = false

    private fun requestBackgroundLocationIfNeeded() {
        if (backgroundLocationPrompted) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
                && ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.ACCESS_BACKGROUND_LOCATION
                )
                != PackageManager.PERMISSION_GRANTED
            ) {
                backgroundLocationPrompted = true
                backgroundLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            }
        }
    }

    internal fun requestMissingConfigPermissions(config: info.loveyu.mfca.config.models.AppConfig? = ForwardService.currentConfig) {
        // 本轮前台已拉起所有文件访问或电池优化弹窗时，推迟运行时权限请求至下一次 onResume，防多弹窗叠压
        if (deferNextResumePrompts || resumePromptBlocked) return
        val missing = ConfigPermissionHelper.missingRuntimePermissions(this, config)
        if (missing.isEmpty()) {
            requestBackgroundLocationIfNeeded()
            return
        }
        val signature = missing.sorted().joinToString(",")
        if (signature == lastPromptedPermissionSignature) return
        lastPromptedPermissionSignature = signature
        runtimePermissionsLauncher.launch(missing.toTypedArray())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        if (savedInstanceState == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                val launched =
                    runCatching {
                        startActivity(
                            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                                data = android.net.Uri.parse("package:$packageName")
                            },
                        )
                    }.isSuccess ||
                        runCatching {
                            startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                        }.isSuccess
                if (launched) {
                    deferNextResumePrompts = true
                }
            }
        }

        handleIntentInternal(intent)

        setContent {
            MfcaTheme {
                MainContent(
                    activity = this@MainActivity,
                    pendingNotifyId = pendingNotifyId,
                    pendingHighlight = pendingHighlight,
                    pendingTab = pendingTab,
                    pendingClipboardFilter = pendingClipboardFilter,
                    pendingClipboardQuery = pendingClipboardQuery,
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        ensureServiceRunning()
        if (deferNextResumePrompts) {
            deferNextResumePrompts = false
            resumePromptBlocked = true
            return
        }
        resumePromptBlocked = promptBatteryOptimization()
        if (!resumePromptBlocked) {
            requestMissingConfigPermissions()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntentInternal(intent)
    }

    private fun handleIntentInternal(intent: Intent?) {
        val notifyId = intent?.getIntExtra("notify_id", -1) ?: -1
        val highlight = intent?.getBooleanExtra("highlight", false) ?: false
        if (highlight && notifyId != -1) {
            pendingNotifyId.intValue = notifyId
            pendingHighlight.value = true
        }
        parseTab(intent?.getStringExtra(EXTRA_INITIAL_TAB))?.let { tab ->
            pendingTab.value = tab
        }
        intent?.getStringExtra(EXTRA_CLIPBOARD_FILTER)?.let { pendingClipboardFilter.value = it }
        if (intent?.hasExtra(EXTRA_CLIPBOARD_QUERY) == true) {
            pendingClipboardQuery.value = intent.getStringExtra(EXTRA_CLIPBOARD_QUERY) ?: ""
        }
    }

    internal fun startServer() {
        startForegroundService(Intent(this, ForwardService::class.java).apply {
            action = ForwardService.ACTION_START
        })
    }

    internal fun stopServer() {
        startService(Intent(this, ForwardService::class.java).apply {
            action = ForwardService.ACTION_STOP
        })
    }
}
