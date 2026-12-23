package info.loveyu.mfca.tools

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

/** 单次文件探针执行结果。 */
internal data class AppFileProbeOutcome(
    val resolvedPath: String,
    val exists: Boolean?,
    val sizeBytes: Long?,
    val lastModifiedMs: Long?,
    val ageSeconds: Long?,
    val fresh: Boolean?,
    val storagePermissionMissing: Boolean = false,
)

/** 综合状态评估结果：明确区分目标失效、探针前提异常与正常状态。 */
internal data class AppStatusEvaluation(
    val status: String,
    val summary: String,
    val invalidTarget: Boolean,
    val probeWarning: String?,
)

/**
 * 程序运行状态底层纯探针与评估器（无 Android 上下文依赖，便于单元测试）：
 * - 日期模板展开与跨天过渡窗口回退；
 * - 目标失效 / 自身探针权限异常 / 运行态异常分层评估；
 * - 有界预算的本地 TCP 探活。
 */
internal object AppCheckProbes {
    private const val ONE_DAY_MS = 86_400_000L
    private const val TCP_TIMEOUT_MS = 1_500L
    private val PLACEHOLDER_REGEX = Regex("\\{([^{}]+)\\}")

    private val tcpProbeExecutor =
        ThreadPoolExecutor(
            4,
            4,
            30L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(64),
            { r -> Thread(r, "app-check-tcp").apply { isDaemon = true } },
        ).apply { allowCoreThreadTimeOut(true) }

    /** 将路径模板中的 `{yyyyMMdd}` 等日期占位符展开为指定时间字符串。 */
    fun resolveDatePathTemplate(template: String, nowMs: Long = System.currentTimeMillis()): String {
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

    /** 判断路径是否指向外部共享存储（Android 11+ 读取其他应用文件需 MANAGE_EXTERNAL_STORAGE）。 */
    fun requiresExternalStorageAccess(path: String): Boolean {
        val normalized = path.trim()
        return normalized.startsWith("/storage/") || normalized.startsWith("/sdcard/")
    }

    /**
     * 执行文件存在性与新鲜度探针：
     * - 当日路径不存在、模板含日期占位符且配置了 `maxFileAgeSeconds > 0` 时，
     *   自动回退检查前一日展开路径；若前一日文件仍在允许新鲜度窗口内，视为正常活跃，避免零点跨天误报。
     */
    fun probeFile(
        template: String,
        maxFileAgeSeconds: Long,
        nowMs: Long,
        storagePermissionGranted: Boolean,
    ): AppFileProbeOutcome {
        val todayPath = resolveDatePathTemplate(template, nowMs)
        if (!storagePermissionGranted && requiresExternalStorageAccess(todayPath)) {
            return AppFileProbeOutcome(
                resolvedPath = todayPath,
                exists = null,
                sizeBytes = null,
                lastModifiedMs = null,
                ageSeconds = null,
                fresh = null,
                storagePermissionMissing = true,
            )
        }

        val todayOutcome = inspectSingleFile(todayPath, maxFileAgeSeconds, nowMs)
        if (todayOutcome.exists == true) return todayOutcome

        // 零点跨天容错：当日文件尚未创建但前一日文件仍在 maxFileAgeSeconds 内活跃时回退采信前一日文件
        if (maxFileAgeSeconds > 0L && PLACEHOLDER_REGEX.containsMatchIn(template)) {
            val yesterdayPath = resolveDatePathTemplate(template, nowMs - ONE_DAY_MS)
            if (yesterdayPath.isNotEmpty() && yesterdayPath != todayPath) {
                val yesterdayOutcome = inspectSingleFile(yesterdayPath, maxFileAgeSeconds, nowMs)
                if (yesterdayOutcome.exists == true && yesterdayOutcome.fresh == true) {
                    return yesterdayOutcome
                }
            }
        }

        return todayOutcome
    }

    private fun inspectSingleFile(
        path: String,
        maxFileAgeSeconds: Long,
        nowMs: Long,
    ): AppFileProbeOutcome {
        val file = File(path)
        val exists = runCatching { file.exists() }.getOrDefault(false)
        if (!exists) {
            return AppFileProbeOutcome(
                resolvedPath = path,
                exists = false,
                sizeBytes = null,
                lastModifiedMs = null,
                ageSeconds = null,
                fresh = false,
            )
        }
        val size = runCatching { file.length() }.getOrNull()
        val modMs = runCatching { file.lastModified() }.getOrNull()?.takeIf { it > 0L }
        val age = modMs?.let { ((nowMs - it) / 1000L).coerceAtLeast(0L) }
        val fresh =
            if (maxFileAgeSeconds > 0L && age != null) {
                age <= maxFileAgeSeconds
            } else {
                true
            }
        return AppFileProbeOutcome(
            resolvedPath = path,
            exists = true,
            sizeBytes = size,
            lastModifiedMs = modMs,
            ageSeconds = age,
            fresh = fresh,
        )
    }

    /** 根据包状态与各探针结果计算综合健康态、目标失效标记与自身探针告警。 */
    fun evaluate(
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
        fileStorageMissing: Boolean = false,
        tcpConfigured: Boolean,
        tcpReachable: Boolean?,
    ): AppStatusEvaluation {
        val issues = mutableListOf<String>()
        val probeIssues = mutableListOf<String>()
        val okSignals = mutableListOf<String>()

        if (hasPackage) {
            if (!installed) {
                return AppStatusEvaluation("stopped", "应用未安装", invalidTarget = true, probeWarning = null)
            }
            if (!appEnabled) {
                return AppStatusEvaluation("stopped", "应用已被禁用", invalidTarget = true, probeWarning = null)
            }
            if (forceStopped) {
                return AppStatusEvaluation("stopped", "应用处于系统强停态", invalidTarget = false, probeWarning = null)
            }
        }

        if (checkNotification && hasPackage) {
            if (!notifConnected) {
                probeIssues.add("通知监听未连接")
            } else if (ongoingCount > 0) {
                okSignals.add("常驻通知×$ongoingCount")
            } else {
                issues.add("无常驻前台通知")
            }
        }

        if (fileConfigured) {
            when {
                fileStorageMissing -> probeIssues.add("缺少所有文件访问权限")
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

        val probeWarning = probeIssues.takeIf { it.isNotEmpty() }?.joinToString(" · ")
        val (status, summary) =
            when {
                issues.isEmpty() && probeIssues.isEmpty() && okSignals.isNotEmpty() ->
                    "healthy" to okSignals.joinToString(" · ")
                issues.isEmpty() && probeIssues.isEmpty() ->
                    "healthy" to "应用已安装且未强停"
                // 仅有自身探针权限/连接问题时降级为 warning，不把目标应用误判为 stopped
                issues.isEmpty() && probeIssues.isNotEmpty() ->
                    "warning" to (okSignals + probeIssues).joinToString(" · ")
                okSignals.isNotEmpty() ->
                    "warning" to (okSignals + issues + probeIssues).joinToString(" · ")
                else ->
                    "stopped" to (issues + probeIssues).joinToString(" · ")
            }
        return AppStatusEvaluation(
            status = status,
            summary = summary,
            invalidTarget = false,
            probeWarning = probeWarning,
        )
    }

    /** 受单条超时与单次检查总预算双重约束的 TCP 探活（同时约束 DNS 解析与建连耗时）。 */
    fun probeTcpWithBudget(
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
}
