package info.loveyu.mfca.m2m.util

import android.os.ParcelFileDescriptor
import info.loveyu.mfca.m2m.core.M2mBridgeProcessManager
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.PreparedM2mArtifacts
import info.loveyu.mfca.m2m.process.M2mProcessManager
import info.loveyu.mfca.m2m.service.MfcaM2mService
import info.loveyu.mfca.util.LogManager
import kotlinx.coroutines.launch

/**
 * 封装 [MfcaM2mService] 启动核心插件与 TUN bridge 的代际预占、异常退出回调和失败回收。
 */
internal suspend fun MfcaM2mService.startCoreProcessLocked(
    artifacts: PreparedM2mArtifacts,
    sessionId: Long,
): M2mProcessManager.RunningCore? {
    val coreGen = M2mProcessManager.reserveGeneration()
    activeCoreGeneration = coreGen
    return M2mProcessManager.start(
        context = this,
        artifacts = artifacts,
        generation = coreGen,
        onUnexpectedExit = { exitCode, tail ->
            serviceScope.launch {
                handleUnexpectedRuntimeExit(artifacts.candidate.name, sessionId, "m2m exited ($exitCode): $tail")
            }
        },
    ).onSuccess { running ->
        M2mManager.setPortConflictDiagnosis(running.portConflictDiagnosis)
    }.getOrElse { error ->
        if (activeCoreGeneration == coreGen) activeCoreGeneration = null
        val conflict = error as? M2mPortConflictException
        M2mManager.setPortConflictDiagnosis(conflict?.diagnosis)
        handleRuntimeFailureLocked(artifacts.candidate.name, sessionId, error.message ?: "Failed to start m2m")
        null
    }
}

internal suspend fun MfcaM2mService.startBridgeProcessLocked(
    artifacts: PreparedM2mArtifacts,
    tun: ParcelFileDescriptor,
    coreGeneration: Long,
    sessionId: Long,
): M2mBridgeProcessManager.RunningProcess? {
    val bridgeGen = M2mBridgeProcessManager.reserveGeneration()
    activeBridgeGeneration = bridgeGen
    return M2mBridgeProcessManager.start(
        context = this,
        artifacts = artifacts,
        tunInterface = tun,
        generation = bridgeGen,
        onUnexpectedExit = { exitCode, tail ->
            serviceScope.launch {
                handleUnexpectedRuntimeExit(artifacts.candidate.name, sessionId, "m2m bridge exited ($exitCode): $tail")
            }
        },
    ).getOrElse { error ->
        if (activeBridgeGeneration == bridgeGen) activeBridgeGeneration = null
        LogManager.logError("VPN", "Failed to start bridge: ${error.message}")
        closeTunInterface()
        M2mProcessManager.stop(expectedGeneration = coreGeneration)
        activeCoreGeneration = null
        M2mManager.onTunDestroyed()
        handleRuntimeFailureLocked(artifacts.candidate.name, sessionId, error.message ?: "Failed to start m2m bridge")
        null
    }
}
