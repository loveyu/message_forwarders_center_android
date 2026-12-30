package info.loveyu.mfca.debug

import android.content.Context
import android.content.Intent
import android.net.VpnService
import androidx.core.content.ContextCompat
import fi.iki.elonen.NanoHTTPD.Response.Status
import info.loveyu.mfca.config.models.M2mAccessControlMode
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.service.MfcaM2mService
import org.json.JSONArray
import org.json.JSONObject

/**
 * 远程调试 API 的 M2M 控制动作处理器（启停、重启、切自动、批量检查/下载、回滚与状态快照）。
 */
internal class DebugApiM2mControlHandlers(private val context: Context) {

    /** 处理 `m2m*` 动作；非 M2M 动作返回 null，由外层继续分发。 */
    fun handleAction(
        action: String,
        query: Map<String, String>,
        json: JSONObject?,
        extra: JSONObject,
    ): ActionDispatchResult? {
        return when (action) {
            "m2mStart" -> ActionDispatchResult(handleStartOrRestart(query, json, restart = false, extra = extra))
            "m2mRestart" -> ActionDispatchResult(handleStartOrRestart(query, json, restart = true, extra = extra))
            "m2mStop" -> {
                M2mManager.setEnabled(false)
                // 使用 stopService 避免 Android 8+ 后台/未启动时 startService 抛 IllegalStateException
                context.stopService(Intent(context, MfcaM2mService::class.java))
                putM2mSnapshot(extra)
                ActionDispatchResult(null)
            }
            "m2mSetAuto" -> {
                M2mManager.switchToAutoMode()
                if (M2mManager.state.value.isEnabled) {
                    MfcaM2mService.sync(context)
                }
                putM2mSnapshot(extra)
                ActionDispatchResult(null)
            }
            "m2mBatchDownload" -> {
                putBatchResults(extra, M2mManager.downloadAllConfigs(context))
                putM2mSnapshot(extra)
                ActionDispatchResult(null)
            }
            "m2mBatchValidate" -> {
                putBatchResults(extra, M2mManager.validateAllCachedConfigs(context))
                putM2mSnapshot(extra)
                ActionDispatchResult(null)
            }
            "m2mBatchTest" -> {
                putBatchResults(extra, M2mManager.testAllConfigUrls(context))
                putM2mSnapshot(extra)
                ActionDispatchResult(null)
            }
            "m2mRollback" -> ActionDispatchResult(handleRollback(query, json, extra))
            else -> null
        }
    }

    internal data class ActionDispatchResult(val errorResult: ApiResult?)

    private fun handleStartOrRestart(
        query: Map<String, String>,
        json: JSONObject?,
        restart: Boolean,
        extra: JSONObject,
    ): ApiResult? {
        val state = M2mManager.state.value
        if (!state.hasVpnConfig) {
            return ApiResult.error(Status.BAD_REQUEST, "当前配置未包含 M2M / VPN 配置，无法启动")
        }
        val candidate =
            query["candidate"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: json?.optString("candidate")?.trim()?.takeIf { it.isNotEmpty() }
        val targetCandidate =
            if (candidate != null) {
                state.candidates.firstOrNull { it.config.name == candidate }
                    ?: return ApiResult.error(Status.BAD_REQUEST, "未找到 M2M 候选配置: $candidate")
            } else {
                null
            }
        // 在任何持久化状态写入前先校验系统 VPN 权限，确保返回 409 时不脏写 switchMode
        val targetMode = targetCandidate?.effectiveAccessControlMode ?: state.activeAccessControlMode
        val isProxyOnly = targetMode == M2mAccessControlMode.proxyOnly
        if (!isProxyOnly && VpnService.prepare(context) != null) {
            return ApiResult.error(
                Status.CONFLICT,
                "尚未授予系统 VPN 权限，请先在手机 App 内手动开启一次并允许授权",
            )
        }
        if (shouldSelectManualCandidateForAction(restart, candidate, state.activeCandidateName)) {
            val selectResult = M2mManager.selectManualCandidate(candidate!!)
            if (selectResult.isFailure) {
                return ApiResult.error(
                    Status.CONFLICT,
                    selectResult.exceptionOrNull()?.message ?: "候选在当前环境不可用",
                )
            }
        }
        M2mManager.clearAllCandidateCooldowns()
        val dispatchResult =
            runCatching {
                if (restart && M2mManager.state.value.isEnabled) {
                    MfcaM2mService.sync(context, forceRestart = true)
                } else {
                    ContextCompat.startForegroundService(context, MfcaM2mService.enableIntent(context))
                }
            }
        if (dispatchResult.isFailure) {
            val err = dispatchResult.exceptionOrNull()
            return ApiResult.error(
                Status.CONFLICT,
                "启动 M2M 服务失败（可能受系统后台前台服务限制）: ${err?.message ?: err?.javaClass?.simpleName}",
            )
        }
        extra.put("dispatched", true)
        putM2mSnapshot(extra)
        return null
    }

    private fun handleRollback(
        query: Map<String, String>,
        json: JSONObject?,
        extra: JSONObject,
    ): ApiResult? {
        val state = M2mManager.state.value
        val target =
            (query["target"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: json?.optString("target")?.trim()?.takeIf { it.isNotEmpty() }
                ?: "auto")
                .lowercase()
        if (target !in setOf("auto", "config", "core")) {
            return ApiResult.error(Status.BAD_REQUEST, "target 仅支持 auto, config 或 core")
        }
        val candidate =
            query["candidate"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: json?.optString("candidate")?.trim()?.takeIf { it.isNotEmpty() }
                ?: state.runningCandidateName
                ?: state.activeCandidateName

        val canRollbackCandidate =
            candidate != null &&
                state.candidates.firstOrNull { it.config.name == candidate }?.configCacheState?.canRollback == true
        var actualTarget: String? = null
        if (target == "config" || (target == "auto" && canRollbackCandidate)) {
            val targetName =
                candidate ?: return ApiResult.error(Status.BAD_REQUEST, "缺少 candidate 参数且当前无活跃候选")
            val res = M2mManager.rollbackCandidateConfig(context, targetName)
            if (res.isFailure) {
                return ApiResult.error(
                    Status.INTERNAL_ERROR,
                    res.exceptionOrNull()?.message ?: "回滚候选配置失败",
                )
            }
            if (res.getOrDefault(false)) {
                actualTarget = "config"
                extra.put("candidate", targetName)
            } else if (target == "config") {
                return ApiResult.error(Status.CONFLICT, "候选 $targetName 没有可回滚的历史可用配置")
            }
        }
        if (actualTarget == null && (target == "core" || target == "auto")) {
            if (!M2mManager.state.value.coreState.hasBackup) {
                val msg =
                    if (target == "auto") {
                        "当前没有可回滚的历史配置或核心备份"
                    } else {
                        "当前没有可回滚的核心备份 (.so.bak)"
                    }
                return ApiResult.error(Status.CONFLICT, msg)
            }
            val res = M2mManager.rollbackCorePlugin(context)
            if (res.isFailure) {
                return ApiResult.error(
                    Status.INTERNAL_ERROR,
                    res.exceptionOrNull()?.message ?: "回滚核心插件失败",
                )
            }
            actualTarget = "core"
        }

        M2mManager.clearAllCandidateCooldowns()
        val restarted = M2mManager.state.value.isEnabled
        if (restarted) {
            MfcaM2mService.sync(context, forceRestart = true)
        }
        extra.put("rolledBack", true)
        extra.put("target", actualTarget)
        extra.put("restarted", restarted)
        putM2mSnapshot(extra)
        return null
    }

    private fun putBatchResults(target: JSONObject, results: List<M2mManager.M2mBatchResult>) {
        val arr = JSONArray()
        results.forEach { item ->
            arr.put(
                JSONObject().apply {
                    put("name", item.name)
                    put("success", item.success)
                    put("message", item.message)
                },
            )
        }
        val okCount = results.count { it.success }
        target.put("results", arr)
        target.put(
            "summary",
            JSONObject().apply {
                put("total", results.size)
                put("succeeded", okCount)
                put("failed", results.size - okCount)
            },
        )
    }

    private fun putM2mSnapshot(target: JSONObject) {
        val state = M2mManager.state.value
        target.put(
            "m2m",
            JSONObject().apply {
                put("hasVpnConfig", state.hasVpnConfig)
                put("enabled", state.isEnabled)
                put("runtimeStatus", state.runtimeStatus.name)
                put("statusMessage", state.statusMessage)
                put("activeCandidateName", state.activeCandidateName ?: JSONObject.NULL)
                put("runningCandidateName", state.runningCandidateName ?: JSONObject.NULL)
                put("switchMode", state.switchMode.name)
                put("manualCandidateName", state.manualCandidateName ?: JSONObject.NULL)
                put("pendingSwitchCandidateName", state.pendingSwitchCandidateName ?: JSONObject.NULL)
                put("lastSwitchReason", state.lastSwitchReason ?: JSONObject.NULL)
                put("canRollbackActiveConfig", state.canRollbackActiveConfig)
                put("hasCoreBackup", state.coreState.hasBackup)
                put("cooldownCandidates", JSONArray(state.cooldownCandidates.sorted()))
                put("activeVpnInternalPort", state.activeVpnInternalPort)
                put("activeProxyPorts", JSONArray(state.activeProxyPorts))
                put("failedProxyPort", state.failedProxyPort ?: JSONObject.NULL)
                put("portConflictReason", state.portConflictReason ?: JSONObject.NULL)
                put("suggestedLocalPort", state.suggestedLocalPort ?: JSONObject.NULL)
            },
        )
    }

    companion object {
        /** `m2mRestart` 指定的候选与当前活跃候选一致时直接原地重启，避免将 `auto` 篡改为 `manual`。 */
        internal fun shouldSelectManualCandidateForAction(
            restart: Boolean,
            requestedCandidate: String?,
            activeCandidateName: String?,
        ): Boolean = requestedCandidate != null && !(restart && requestedCandidate == activeCandidateName)
    }
}
