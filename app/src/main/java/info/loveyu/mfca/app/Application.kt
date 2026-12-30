package info.loveyu.mfca.app

import android.app.Activity
import android.app.Application
import android.os.Process
import android.os.StrictMode
import info.loveyu.mfca.BuildConfig
import info.loveyu.mfca.debug.DebugApiManager
import info.loveyu.mfca.debug.DebugScreenshotHelper
import info.loveyu.mfca.link.LinkManager
import info.loveyu.mfca.service.ForwardService
import info.loveyu.mfca.ui.theme.ThemeModeManager
import info.loveyu.mfca.util.LogManager
import info.loveyu.mfca.util.Preferences

class Application : Application() {

    private var lastActivityResumeTime = 0L

    override fun onCreate() {
        super.onCreate()
        // 无头后台服务子进程无 UI 也不复用主进程日志流，跳过无关初始化以降低常驻内存与跨进程日志竞争
        if (isHeadlessServiceProcess()) {
            return
        }
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectNetwork()
                    .detectDiskWrites()
                    .penaltyLog()
                    .build(),
            )
        }
        val isMainProcess = getProcessName() == packageName
        // 仅主进程初始化文件日志与远程调试 API，避免 :cli / :popup 等独立子进程并发写日志目录或争抢调试端口
        if (isMainProcess) {
            val preferences = Preferences(this)
            LogManager.init(this, preferences)
            DebugApiManager.init(this)
        }
        ThemeModeManager.initialize(this)
        installCrashLogging()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: android.os.Bundle?) {
                ThemeModeManager.applyWindowBackground(activity)
            }

            override fun onActivityResumed(activity: Activity) {
                if (!isMainProcess) return
                DebugScreenshotHelper.onActivityResumed(activity)
                if (ForwardService.isServiceAlive()) {
                    LinkManager.refreshNetworkState()
                } else {
                    // 服务未运行时 LinkNetworkMonitor 未注册，回到前台先失效网络缓存防止读取停服前陈旧快照
                    info.loveyu.mfca.util.network.NetworkChecker.invalidateCache()
                }
                if (!DebugApiManager.expireIfNeeded(stopDelayMs = 0L) && DebugApiManager.state.value.isRunning) {
                    DebugApiManager.refreshNetworkAddresses()
                }
                // 任意 Activity 回到前台时触发 tick，确保状态最新
                ForwardService.triggerTick()
                lastActivityResumeTime = System.currentTimeMillis()
            }

            override fun onActivityStarted(activity: Activity) {
                if (isMainProcess) DebugScreenshotHelper.onActivityStarted(activity)
            }
            override fun onActivityPaused(activity: Activity) {
                if (isMainProcess) DebugScreenshotHelper.onActivityPaused(activity)
            }
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: android.os.Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {
                if (isMainProcess) DebugScreenshotHelper.onActivityDestroyed(activity)
            }
        })
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (getProcessName() != packageName) return
        LogManager.logWarn("APP", "onTrimMemory(level=$level)")
        flushLogsAsync()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (getProcessName() != packageName) return
        LogManager.logWarn("APP", "onLowMemory()")
        flushLogsAsync()
    }

    private fun isHeadlessServiceProcess(): Boolean {
        val proc = getProcessName() ?: return false
        return proc == "$packageName:syncthing" ||
            proc == "$packageName:cli" ||
            proc == "$packageName:udp2rawtest" ||
            proc == "$packageName:udp2rawclienttest"
    }

    private fun flushLogsAsync() {
        Thread({ LogManager.flushAndSync() }, "mfca-memory-flush").apply {
            isDaemon = true
            start()
        }
    }

    private fun installCrashLogging() {
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            LogManager.writeExitEventSync(
                ctx = this,
                event = "uncaught-exception",
                reason = "${throwable::class.java.name}: ${throwable.message ?: "no-message"}",
                throwable = throwable,
                extras = mapOf(
                    "thread" to thread.name,
                    "serviceAlive" to ForwardService.isServiceAlive().toString(),
                    "serviceRunning" to ForwardService.isRunning.toString(),
                    "lastActivityResumeTime" to lastActivityResumeTime.toString()
                )
            )
            if (previousHandler != null) {
                previousHandler.uncaughtException(thread, throwable)
            } else {
                Process.killProcess(Process.myPid())
            }
        }
    }
}
