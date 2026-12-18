package info.loveyu.mfca.tools

import android.app.Notification
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.service.notification.StatusBarNotification
import info.loveyu.mfca.input.notification.NotificationCaptureService
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * 程序运行状态检查与本地检查清单管理：
 * 结合包安装/强停态（FLAG_STOPPED）、常驻前台通知、文件新鲜度（支持日期占位符）与本地 TCP 端口探活。
 */
internal object AppRuntimeCheckTool {

    private const val STORE_FILE_NAME = "app_check_targets.json"
    internal const val MAX_TARGETS = 100
    private const val TCP_TIMEOUT_MS = 1_500L
    private const val TCP_TOTAL_BUDGET_MS = 10_000L
    private val PLACEHOLDER_REGEX = Regex("\\{([^{}]+)\\}")
    private val fileLock = Any()
    private val tcpProbeExecutor =
        ThreadPoolExecutor(
            4,
            4,
            30L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(64),
            { r -> Thread(r, "app-check-tcp").apply { isDaemon = true } },
        ).apply { allowCoreThreadTimeOut(true) }

    // ── 持久化检查清单 CRUD ──

    fun listTargets(context: Context): List<AppCheckTarget> {
        val file = storeFile(context)
        synchronized(fileLock) {
            if (!file.exists()) return emptyList()
            return readTargetsLocked(file)
        }
    }

    fun upsertTarget(context: Context, target: AppCheckTarget): List<AppCheckTarget> {
        val file = storeFile(context)
        synchronized(fileLock) {
            val list = if (file.exists()) readTargetsLocked(file).toMutableList() else mutableListOf()
            val idx = list.indexOfFirst { it.id == target.id }
            if (idx >= 0) {
                list[idx] = target
            } else {
                if (list.size >= MAX_TARGETS) {
                    throw IllegalArgumentException("检查项数量已达上限（最多 $MAX_TARGETS 项）")
                }
                list.add(target)
            }
            writeTargetsLocked(file, list)
            return list
        }
    }

    fun deleteTarget(context: Context, id: String): Pair<Boolean, List<AppCheckTarget>> {
        val file = storeFile(context)
        synchronized(fileLock) {
            if (!file.exists()) return false to emptyList()
            val list = readTargetsLocked(file).toMutableList()
            val removed = list.removeAll { it.id == id }
            if (removed) {
                writeTargetsLocked(file, list)
            }
            return removed to list
        }
    }

    // ── 检查执行 ──

    fun runChecks(
        context: Context,
        customTargets: List<AppCheckTarget>? = null,
        includeDisabled: Boolean = false,
    ): AppCheckRunResult {
        val appCtx = context.applicationContext
        val nowMs = System.currentTimeMillis()
        val notifEnabled = NotificationCaptureService.isNotificationAccessEnabled(appCtx)
        val notifConnected = NotificationCaptureService.isConnected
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
                    nowMs = nowMs,
                    tcpDeadlineMs = tcpDeadlineMs,
                )
            }
        val ongoingApps = collectOngoingApps(appCtx, sbnByPkg)

        return AppCheckRunResult(
            checkedAtMs = nowMs,
            notificationAccessEnabled = notifEnabled,
            notificationServiceConnected = notifConnected,
            results = results,
            ongoingApps = ongoingApps,
        )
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
                val appName = runCatching { pm.getApplicationLabel(appInfo).toString().trim() }.getOrDefault(pkgInfo.packageName)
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

    private fun isSystemApplication(appInfo: ApplicationInfo): Boolean =
        (appInfo.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0

    /** 将路径模板中的 `{yyyyMMdd}` 等日期占位符展开为当前时间字符串。 */
    internal fun resolveDatePathTemplate(template: String, nowMs: Long = System.currentTimeMillis()): String {
        val trimmed = template.trim()
        if (trimmed.isEmpty()) return ""
        val date = Date(nowMs)
        return PLACEHOLDER_REGEX.replace(trimmed) { match ->
            val pattern = match.groupValues[1]
            try {
                SimpleDateFormat(pattern, Locale.US).format(date)
            } catch (_: Exception) {
                match.value
            }
        }
    }

    /** 根据包状态与各探针结果计算综合健康态与摘要。 */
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
    ): Pair<String, String> {
        val issues = mutableListOf<String>()
        val okSignals = mutableListOf<String>()

        if (hasPackage) {
            if (!installed) return "stopped" to "应用未安装"
            if (!appEnabled) return "stopped" to "应用已被禁用"
            if (forceStopped) return "stopped" to "应用处于系统强停态"
        }

        if (checkNotification && hasPackage) {
            if (!notifConnected) {
                issues.add("通知监听未连接")
            } else if (ongoingCount > 0) {
                okSignals.add("常驻通知×$ongoingCount")
            } else {
                issues.add("无常驻前台通知")
            }
        }

        if (fileConfigured) {
            when {
                fileExists != true -> issues.add("目标文件不存在")
                fileFresh == false -> issues.add("文件更新超时")
                else -> okSignals.add("文件活跃")
            }
        }

        if (tcpConfigured) {
            if (tcpReachable == true) {
                okSignals.add("端口存活")
            } else {
                issues.add("端口不可达")
            }
        }

        return when {
            issues.isEmpty() && okSignals.isNotEmpty() -> "healthy" to okSignals.joinToString(" · ")
            issues.isEmpty() -> "healthy" to "应用已安装且未强停"
            okSignals.isNotEmpty() -> "warning" to (okSignals + issues).joinToString(" · ")
            else -> "stopped" to issues.joinToString(" · ")
        }
    }

    // ── 内部探针实现 ──

    private fun checkSingleTarget(
        context: Context,
        target: AppCheckTarget,
        pkgNotifications: List<StatusBarNotification>,
        notifConnected: Boolean,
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
                val pm = context.packageManager
                val pkgInfo = pm.getPackageInfo(target.packageName, 0)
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

        val resolvedPath =
            if (target.filePathTemplate.isNotBlank()) {
                resolveDatePathTemplate(target.filePathTemplate, nowMs)
            } else {
                null
            }
        var fileExists: Boolean? = null
        var fileSize: Long? = null
        var fileModifiedMs: Long? = null
        var fileAgeSec: Long? = null
        var fileFresh: Boolean? = null

        if (resolvedPath != null) {
            val file = File(resolvedPath)
            val exists = runCatching { file.exists() }.getOrDefault(false)
            fileExists = exists
            if (exists) {
                fileSize = runCatching { file.length() }.getOrNull()
                val modMs = runCatching { file.lastModified() }.getOrNull()?.takeIf { it > 0L }
                fileModifiedMs = modMs
                val age = modMs?.let { ((nowMs - it) / 1000L).coerceAtLeast(0L) }
                fileAgeSec = age
                fileFresh =
                    if (target.maxFileAgeSeconds > 0L && age != null) {
                        age <= target.maxFileAgeSeconds
                    } else {
                        true
                    }
            } else {
                fileFresh = false
            }
        }

        val tcpConfigured = target.tcpPort in 1..65535
        var tcpReachable: Boolean? = null
        var tcpLatencyMs: Long? = null
        var tcpError: String? = null
        if (tcpConfigured) {
            val host = target.tcpHost.ifBlank { "127.0.0.1" }
            val remainingMs = tcpDeadlineMs - System.currentTimeMillis()
            val (ok, latency, err) = probeTcpWithBudget(host, target.tcpPort, remainingMs)
            tcpReachable = ok
            tcpLatencyMs = latency
            tcpError = err
        }

        val (status, summary) =
            evaluateStatus(
                hasPackage = hasPkg,
                installed = installed,
                appEnabled = appEnabled,
                forceStopped = forceStopped,
                checkNotification = target.checkNotification,
                notifConnected = notifConnected,
                ongoingCount = ongoingList.size,
                fileConfigured = resolvedPath != null,
                fileExists = fileExists,
                fileFresh = fileFresh,
                tcpConfigured = tcpConfigured,
                tcpReachable = tcpReachable,
            )

        return AppCheckTargetResult(
            target = target,
            status = status,
            summary = summary,
            installed = installed,
            versionName = versionName,
            appEnabled = appEnabled,
            forceStopped = forceStopped,
            ongoingNotificationCount = ongoingList.size,
            activeNotificationCount = pkgNotifications.size,
            notificationTitles = titles,
            resolvedFilePath = resolvedPath,
            fileExists = fileExists,
            fileSizeBytes = fileSize,
            fileLastModifiedMs = fileModifiedMs,
            fileAgeSeconds = fileAgeSec,
            fileFresh = fileFresh,
            tcpReachable = tcpReachable,
            tcpLatencyMs = tcpLatencyMs,
            tcpError = tcpError,
            checkedAtMs = nowMs,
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

    private fun readTargetsLocked(file: File): List<AppCheckTarget> = AppCheckTargetStore.readTargets(file)

    /** 受单条超时与单次检查总预算双重约束的 TCP 探活（同时约束 DNS 解析与建连耗时）。 */
    internal fun probeTcpWithBudget(
        host: String,
        port: Int,
        remainingBudgetMs: Long,
        singleTimeoutMs: Long = TCP_TIMEOUT_MS,
    ): Triple<Boolean, Long?, String?> {
        if (remainingBudgetMs <= 0L) {
            return Triple(false, null, "超出单次检查总超时预算")
        }
        val effectiveTimeoutMs = minOf(singleTimeoutMs, remainingBudgetMs).coerceAtLeast(100L)
        val socket = Socket()
        val start = System.currentTimeMillis()
        val future =
            try {
                tcpProbeExecutor.submit(
                    Callable {
                        socket.use { s ->
                            val addr = InetSocketAddress(host, port)
                            if (addr.isUnresolved) {
                                throw IOException("无法解析主机: $host")
                            }
                            s.connect(addr, effectiveTimeoutMs.toInt())
                        }
                        (System.currentTimeMillis() - start).coerceAtLeast(0L)
                    },
                )
            } catch (e: Exception) {
                runCatching { socket.close() }
                return Triple(false, null, e.message ?: "探活任务提交失败")
            }
        return try {
            val latency = future.get(effectiveTimeoutMs + 150L, TimeUnit.MILLISECONDS)
            Triple(true, latency, null)
        } catch (_: TimeoutException) {
            runCatching { socket.close() }
            future.cancel(true)
            Triple(false, null, "连接超时 (${effectiveTimeoutMs}ms)")
        } catch (e: ExecutionException) {
            val cause = e.cause ?: e
            Triple(false, null, cause.message ?: cause::class.java.simpleName)
        } catch (e: Exception) {
            runCatching { socket.close() }
            future.cancel(true)
            Triple(false, null, e.message ?: e::class.java.simpleName)
        }
    }

    private fun writeTargetsLocked(file: File, targets: List<AppCheckTarget>) =
        AppCheckTargetStore.writeTargetsAtomic(file, targets)
}
