package info.loveyu.mfca.tools

import android.app.Notification
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.service.notification.StatusBarNotification
import info.loveyu.mfca.input.notification.NotificationCaptureService
import java.io.File

/**
 * 程序运行状态检查与本地检查清单管理：
 * 结合包安装/强停态（FLAG_STOPPED）、常驻前台通知、文件新鲜度（支持日期占位符与跨天回退）与本地 TCP 端口探活。
 */
internal object AppRuntimeCheckTool {

    private const val STORE_FILE_NAME = "app_check_targets.json"
    internal const val MAX_TARGETS = 100
    private const val TCP_TOTAL_BUDGET_MS = 10_000L
    private val fileLock = Any()

    @Volatile
    private var cachedTargets: List<AppCheckTarget>? = null

    // ── 持久化检查清单 CRUD ──

    fun listTargets(context: Context): List<AppCheckTarget> {
        cachedTargets?.let { return it }
        val file = storeFile(context)
        synchronized(fileLock) {
            cachedTargets?.let { return it }
            val loaded = if (file.exists()) AppCheckTargetStore.readTargets(file) else emptyList()
            cachedTargets = loaded
            return loaded
        }
    }

    fun upsertTarget(context: Context, target: AppCheckTarget): List<AppCheckTarget> {
        val file = storeFile(context)
        val updated =
            synchronized(fileLock) {
                val list =
                    (cachedTargets ?: if (file.exists()) AppCheckTargetStore.readTargets(file) else emptyList())
                        .toMutableList()
                val idx = list.indexOfFirst { it.id == target.id }
                if (idx >= 0) {
                    list[idx] = target
                } else {
                    if (list.size >= MAX_TARGETS) {
                        throw IllegalArgumentException("检查项数量已达上限（最多 $MAX_TARGETS 项）")
                    }
                    list.add(target)
                }
                AppCheckTargetStore.writeTargetsAtomic(file, list)
                list.toList().also { cachedTargets = it }
            }
        LocalAppCheckScheduler.onTargetsChanged(context.applicationContext, updated)
        return updated
    }

    fun deleteTarget(context: Context, id: String): Pair<Boolean, List<AppCheckTarget>> {
        val file = storeFile(context)
        val result =
            synchronized(fileLock) {
                val current = cachedTargets ?: if (file.exists()) AppCheckTargetStore.readTargets(file) else emptyList()
                if (current.isEmpty()) return false to emptyList()
                val list = current.toMutableList()
                val removed = list.removeAll { it.id == id }
                val snapshot = list.toList()
                if (removed) {
                    AppCheckTargetStore.writeTargetsAtomic(file, snapshot)
                    cachedTargets = snapshot
                }
                removed to snapshot
            }
        if (result.first) {
            LocalAppCheckScheduler.onTargetsChanged(context.applicationContext, result.second)
        }
        return result
    }

    /** 快捷启用/禁用单条本地检查项（供通知动作与卡片一键禁用失效项调用）。 */
    fun setTargetEnabled(context: Context, id: String, enabled: Boolean): Boolean {
        val file = storeFile(context)
        val updated =
            synchronized(fileLock) {
                val current = cachedTargets ?: if (file.exists()) AppCheckTargetStore.readTargets(file) else emptyList()
                val list = current.toMutableList()
                val idx = list.indexOfFirst { it.id == id }
                if (idx < 0) return false
                list[idx] = list[idx].copy(enabled = enabled)
                val snapshot = list.toList()
                AppCheckTargetStore.writeTargetsAtomic(file, snapshot)
                cachedTargets = snapshot
                snapshot
            }
        LocalAppCheckScheduler.onTargetsChanged(context.applicationContext, updated)
        return true
    }

    // ── 检查执行 ──

    fun hasExternalStorageAccess(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

    fun runChecks(
        context: Context,
        customTargets: List<AppCheckTarget>? = null,
        includeDisabled: Boolean = false,
    ): AppCheckRunResult {
        val appCtx = context.applicationContext
        val nowMs = System.currentTimeMillis()
        val notifEnabled = NotificationCaptureService.isNotificationAccessEnabled(appCtx)
        if (notifEnabled && !NotificationCaptureService.isConnected) {
            // 已授权但系统回收或升级后断连时自动请求重绑，减少误报
            NotificationCaptureService.requestRebindIfNeeded(appCtx)
        }
        val notifConnected = NotificationCaptureService.isConnected
        val storageGranted = hasExternalStorageAccess()
        val activeSbns = NotificationCaptureService.getActiveStatusBarNotifications()
        val sbnByPkg = activeSbns.groupBy { it.packageName.orEmpty() }

        val targets =
            customTargets
                ?: listTargets(appCtx).filter { includeDisabled || it.enabled }

        val tcpDeadlineMs = System.currentTimeMillis() + TCP_TOTAL_BUDGET_MS
        val results =
            targets.map { target ->
                checkSingleTarget(
                    context = appCtx,
                    target = target,
                    pkgNotifications = sbnByPkg[target.packageName].orEmpty(),
                    notifConnected = notifConnected,
                    storageGranted = storageGranted,
                    nowMs = nowMs,
                    tcpDeadlineMs = tcpDeadlineMs,
                )
            }
        val ongoingApps = collectOngoingApps(appCtx, sbnByPkg)

        val runResult =
            AppCheckRunResult(
                checkedAtMs = nowMs,
                notificationAccessEnabled = notifEnabled,
                notificationServiceConnected = notifConnected,
                results = results,
                ongoingApps = ongoingApps,
                storagePermissionGranted = storageGranted,
            )
        // 手动或 API 检查本地清单时同步刷新内存缓存与状态栏通知
        if (customTargets == null) {
            LocalAppCheckScheduler.onExternalCheckCompleted(appCtx, runResult)
        }
        return runResult
    }

    /** 列出本机已安装应用（默认过滤系统内置应用，便于快速选取包名）。 */
    fun listInstalledApps(
        context: Context,
        includeSystem: Boolean = false,
        query: String = "",
    ): List<InstalledAppItem> {
        val pm = context.applicationContext.packageManager
        val q = query.trim().lowercase()
        val packages = runCatching { pm.getInstalledPackages(0) }.getOrDefault(emptyList())
        return packages
            .mapNotNull { pkgInfo ->
                val appInfo = pkgInfo.applicationInfo ?: return@mapNotNull null
                val isSys = isSystemApplication(appInfo)
                if (!includeSystem && isSys) return@mapNotNull null
                val appName =
                    runCatching { pm.getApplicationLabel(appInfo).toString().trim() }
                        .getOrDefault(pkgInfo.packageName)
                if (q.isNotEmpty() &&
                    !appName.lowercase().contains(q) &&
                    !pkgInfo.packageName.lowercase().contains(q)
                ) {
                    return@mapNotNull null
                }
                InstalledAppItem(
                    packageName = pkgInfo.packageName,
                    appName = appName.ifEmpty { pkgInfo.packageName },
                    versionName = pkgInfo.versionName,
                    systemApp = isSys,
                )
            }
            .sortedWith(compareBy<InstalledAppItem> { it.systemApp }.thenBy { it.appName.lowercase() })
    }

    // ── 兼容测试的纯逻辑转发入口 ──

    internal fun resolveDatePathTemplate(template: String, nowMs: Long = System.currentTimeMillis()): String =
        AppCheckProbes.resolveDatePathTemplate(template, nowMs)

    internal fun evaluateStatus(
        hasPackage: Boolean,
        installed: Boolean,
        appEnabled: Boolean,
        forceStopped: Boolean,
        checkNotification: Boolean,
        notifConnected: Boolean,
        ongoingCount: Int,
        fileConfigured: Boolean,
        fileExists: Boolean?,
        fileFresh: Boolean?,
        tcpConfigured: Boolean,
        tcpReachable: Boolean?,
        fileStorageMissing: Boolean = false,
    ): Pair<String, String> {
        val eval =
            AppCheckProbes.evaluate(
                hasPackage = hasPackage,
                installed = installed,
                appEnabled = appEnabled,
                forceStopped = forceStopped,
                checkNotification = checkNotification,
                notifConnected = notifConnected,
                ongoingCount = ongoingCount,
                fileConfigured = fileConfigured,
                fileExists = fileExists,
                fileFresh = fileFresh,
                fileStorageMissing = fileStorageMissing,
                tcpConfigured = tcpConfigured,
                tcpReachable = tcpReachable,
            )
        return eval.status to eval.summary
    }

    internal fun probeTcpWithBudget(
        host: String,
        port: Int,
        remainingBudgetMs: Long,
        singleTimeoutMs: Long = 1_500L,
    ): Triple<Boolean, Long?, String?> =
        AppCheckProbes.probeTcpWithBudget(host, port, remainingBudgetMs, singleTimeoutMs)

    // ── 内部探针实现 ──

    private fun isSystemApplication(appInfo: ApplicationInfo): Boolean =
        (appInfo.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0

    private fun checkSingleTarget(
        context: Context,
        target: AppCheckTarget,
        pkgNotifications: List<StatusBarNotification>,
        notifConnected: Boolean,
        storageGranted: Boolean,
        nowMs: Long,
        tcpDeadlineMs: Long,
    ): AppCheckTargetResult {
        val hasPkg = target.packageName.isNotBlank()
        var installed = false
        var versionName: String? = null
        var appEnabled = false
        var forceStopped = false

        if (hasPkg) {
            try {
                val pkgInfo = context.packageManager.getPackageInfo(target.packageName, 0)
                val appInfo = pkgInfo.applicationInfo
                installed = true
                versionName = pkgInfo.versionName
                appEnabled = appInfo?.enabled == true
                forceStopped = appInfo != null && (appInfo.flags and ApplicationInfo.FLAG_STOPPED) != 0
            } catch (_: PackageManager.NameNotFoundException) {
                installed = false
            } catch (_: Exception) {
                installed = false
            }
        }

        val ongoingList = pkgNotifications.filter { isOngoingNotification(it) }
        val titles =
            (ongoingList.ifEmpty { pkgNotifications })
                .mapNotNull { extractNotificationSummary(it) }
                .distinct()
                .take(4)

        val fileOutcome =
            if (target.filePathTemplate.isNotBlank()) {
                AppCheckProbes.probeFile(
                    template = target.filePathTemplate,
                    maxFileAgeSeconds = target.maxFileAgeSeconds,
                    nowMs = nowMs,
                    storagePermissionGranted = storageGranted,
                )
            } else {
                null
            }

        val tcpConfigured = target.tcpPort in 1..65535
        var tcpReachable: Boolean? = null
        var tcpLatencyMs: Long? = null
        var tcpError: String? = null
        if (tcpConfigured) {
            val host = target.tcpHost.ifBlank { "127.0.0.1" }
            val remainingMs = tcpDeadlineMs - System.currentTimeMillis()
            val (ok, latency, err) = AppCheckProbes.probeTcpWithBudget(host, target.tcpPort, remainingMs)
            tcpReachable = ok
            tcpLatencyMs = latency
            tcpError = err
        }

        val eval =
            AppCheckProbes.evaluate(
                hasPackage = hasPkg,
                installed = installed,
                appEnabled = appEnabled,
                forceStopped = forceStopped,
                checkNotification = target.checkNotification,
                notifConnected = notifConnected,
                ongoingCount = ongoingList.size,
                fileConfigured = fileOutcome != null,
                fileExists = fileOutcome?.exists,
                fileFresh = fileOutcome?.fresh,
                fileStorageMissing = fileOutcome?.storagePermissionMissing == true,
                tcpConfigured = tcpConfigured,
                tcpReachable = tcpReachable,
            )

        return AppCheckTargetResult(
            target = target,
            status = eval.status,
            summary = eval.summary,
            installed = installed,
            versionName = versionName,
            appEnabled = appEnabled,
            forceStopped = forceStopped,
            ongoingNotificationCount = ongoingList.size,
            activeNotificationCount = pkgNotifications.size,
            notificationTitles = titles,
            resolvedFilePath = fileOutcome?.resolvedPath,
            fileExists = fileOutcome?.exists,
            fileSizeBytes = fileOutcome?.sizeBytes,
            fileLastModifiedMs = fileOutcome?.lastModifiedMs,
            fileAgeSeconds = fileOutcome?.ageSeconds,
            fileFresh = fileOutcome?.fresh,
            tcpReachable = tcpReachable,
            tcpLatencyMs = tcpLatencyMs,
            tcpError = tcpError,
            checkedAtMs = nowMs,
            invalidTarget = eval.invalidTarget,
            probeWarning = eval.probeWarning,
        )
    }

    private fun collectOngoingApps(
        context: Context,
        sbnByPkg: Map<String, List<StatusBarNotification>>,
    ): List<OngoingAppItem> {
        val pm = context.packageManager
        val list = mutableListOf<OngoingAppItem>()
        for ((pkg, sbns) in sbnByPkg) {
            if (pkg.isBlank()) continue
            val ongoing = sbns.filter { isOngoingNotification(it) }
            if (ongoing.isEmpty()) continue
            val appInfo = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
            val appName =
                appInfo?.let { runCatching { pm.getApplicationLabel(it).toString() }.getOrNull() }
                    ?: pkg
            val isSys = appInfo?.let { isSystemApplication(it) } ?: false
            val titles = ongoing.mapNotNull { extractNotificationSummary(it) }.distinct().take(3)
            val latest = ongoing.maxOfOrNull { it.postTime } ?: 0L
            list.add(
                OngoingAppItem(
                    packageName = pkg,
                    appName = appName,
                    systemApp = isSys,
                    ongoingCount = ongoing.size,
                    totalCount = sbns.size,
                    titles = titles,
                    latestPostTimeMs = latest,
                ),
            )
        }
        return list.sortedWith(
            compareBy<OngoingAppItem> { it.systemApp }
                .thenByDescending { it.ongoingCount }
                .thenBy { it.appName },
        )
    }

    private fun isOngoingNotification(sbn: StatusBarNotification): Boolean {
        if (sbn.isOngoing) return true
        val flags = sbn.notification?.flags ?: 0
        return (flags and Notification.FLAG_FOREGROUND_SERVICE) != 0
    }

    private fun extractNotificationSummary(sbn: StatusBarNotification): String? {
        val extras = sbn.notification?.extras ?: return null
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        return when {
            title.isNotEmpty() && text.isNotEmpty() -> "$title: $text".take(100)
            title.isNotEmpty() -> title.take(100)
            text.isNotEmpty() -> text.take(100)
            else -> null
        }
    }

    private fun storeFile(context: Context): File = File(context.applicationContext.filesDir, STORE_FILE_NAME)
}
