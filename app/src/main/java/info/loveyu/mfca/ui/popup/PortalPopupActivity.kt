package info.loveyu.mfca.ui.popup

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Bundle
import android.webkit.WebView
import info.loveyu.mfca.util.LogManager

/**
 * 独立 `:popup` 进程弹窗 Activity。
 *
 * 仅在需要绑定特定未认证 WiFi `Network` 时使用，避免影响主进程 `ForwardService` 长连接。
 */
class PortalPopupActivity : PopupActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // 独立进程必须使用独立 WebView 数据目录，否则与主进程同时打开 WebView 会触发数据目录锁崩溃
        ensureWebViewDataDirSuffix()
        bindRequestedNetwork(intent)
        super.onCreate(savedInstanceState)
    }

    override fun onNewIntent(intent: Intent) {
        bindRequestedNetwork(intent)
        super.onNewIntent(intent)
    }

    private companion object {
        @Volatile
        private var dataDirSuffixSet = false

        fun ensureWebViewDataDirSuffix() {
            if (dataDirSuffixSet) return
            runCatching { WebView.setDataDirectorySuffix("popup") }
            dataDirSuffixSet = true
        }
    }

    override fun onDestroy() {
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.bindProcessToNetwork(null)
        }
        super.onDestroy()
    }

    private fun bindRequestedNetwork(targetIntent: Intent?) {
        val handle = parseRequest(targetIntent, consumeFile = false)?.networkHandle ?: return
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            @Suppress("DEPRECATION")
            val target = cm.allNetworks.firstOrNull { it.networkHandle == handle }
            if (target != null) {
                cm.bindProcessToNetwork(target)
                LogManager.logInfo("POPUP", "PortalPopup bound to networkHandle=$handle")
            } else {
                LogManager.logWarn("POPUP", "PortalPopup networkHandle=$handle not found")
            }
        }
    }
}
