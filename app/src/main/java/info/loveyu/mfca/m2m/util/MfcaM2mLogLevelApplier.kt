package info.loveyu.mfca.m2m.util

import info.loveyu.mfca.m2m.models.M2mLogLevel
import info.loveyu.mfca.util.LogManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.concurrent.atomic.AtomicReference

/**
 * 负责在 m2m 启动完成后通过本地 REST API (`PATCH /configs`) 补同步待生效的 log-level。
 */
internal object MfcaM2mLogLevelApplier {
    private data class PendingTarget(
        val apiPort: Int,
        val apiSecret: String?,
        val logLevel: M2mLogLevel,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingRef = AtomicReference<PendingTarget?>(null)
    private val activeJobRef = AtomicReference<Job?>(null)

    fun setPending(apiPort: Int, apiSecret: String?, logLevel: M2mLogLevel?) {
        pendingRef.set(
            if (apiPort > 0 && logLevel != null) PendingTarget(apiPort, apiSecret, logLevel) else null,
        )
    }

    fun clearPending() {
        pendingRef.set(null)
        activeJobRef.getAndSet(null)?.cancel()
    }

    fun tryApplyPending() {
        val target = pendingRef.getAndSet(null) ?: return
        val port = target.apiPort
        val secret = target.apiSecret
        val level = target.logLevel
        val job =
            scope.launch {
                val selfJob = coroutineContext[Job]
                try {
                    val maxAttempts = 5
                    val delayMs = 1000L
                    var lastError: String? = null
                    for (attempt in 1..maxAttempts) {
                        var conn: HttpURLConnection? = null
                        try {
                            val url = URL("http://127.0.0.1:$port/configs")
                            conn = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
                            conn.requestMethod = "PATCH"
                            conn.doOutput = true
                            conn.connectTimeout = 2000
                            conn.readTimeout = 2000
                            conn.setRequestProperty("Content-Type", "application/json")
                            if (!secret.isNullOrBlank()) {
                                conn.setRequestProperty("Authorization", "Bearer $secret")
                            }
                            val body = """{"log-level": "${level.name}"}"""
                            conn.outputStream.use { it.write(body.toByteArray()) }
                            val code = conn.responseCode
                            if (code in 200..299) {
                                LogManager.logDebug("VPN", "Applied log-level via API: ${level.name}")
                                return@launch
                            }
                            lastError = "HTTP $code"
                            if (code != 502) {
                                val error =
                                    runCatching { conn.errorStream?.bufferedReader()?.use { it.readText() } }
                                        .getOrNull()
                                        .orEmpty()
                                LogManager.logWarn("VPN", "Failed to apply log-level via API: $lastError $error")
                                return@launch
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            lastError = e.message
                            if (attempt < maxAttempts) {
                                delay(delayMs)
                                continue
                            }
                        } finally {
                            conn?.disconnect()
                        }
                        if (attempt < maxAttempts) {
                            delay(delayMs)
                        }
                    }
                    LogManager.logWarn("VPN", "Failed to apply log-level after $maxAttempts attempts: $lastError")
                } finally {
                    activeJobRef.compareAndSet(selfJob, null)
                }
            }
        activeJobRef.getAndSet(job)?.cancel()
    }
}
