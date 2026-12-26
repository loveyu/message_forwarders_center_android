package info.loveyu.mfca.m2m.util

import android.os.ParcelFileDescriptor
import info.loveyu.mfca.m2m.core.M2mBridgeProcessManager
import info.loveyu.mfca.m2m.core.M2mManager
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.models.PreparedM2mArtifacts
import info.loveyu.mfca.m2m.process.M2mProcessManager
import info.loveyu.mfca.m2m.service.MfcaM2mService
import info.loveyu.mfca.plugin.M2mPluginCore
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

/**
 * 在独立后台线程中逆序释放当前服务实例持有的底层资源；仅当仍为进程内最新服务实例代次时
 * 才允许清理全局运行态与 SocketProtector，防止旧实例异步销毁误伤新实例。
 */
internal fun MfcaM2mService.dispatchDestroyCleanupAsync(clearState: Boolean) {
    // 避免 onRevoke() 后系统紧接着回调 onDestroy() 重复派发清理线程或传入 null 误杀新实例
    if (!destroyCleanupDispatched.compareAndSet(false, true)) return
    val tunToClose = tunInterface
    tunInterface = null
    val coreGen = activeCoreGeneration
    val bridgeGen = activeBridgeGeneration
    activeCoreGeneration = null
    activeBridgeGeneration = null
    Thread({
        // 按严格逆序停止：仅停本实例预分配/持有的 generation，绝不以 null 盲杀并发新会话
        if (bridgeGen != null) {
            M2mBridgeProcessManager.stop(expectedGeneration = bridgeGen)
        }
        MfcaM2mTunHelper.close(tunToClose)
        if (coreGen != null) {
            M2mProcessManager.stop(expectedGeneration = coreGen)
        }
        physicalNetworkTracker.unregister()
        // 仅当本实例仍为最新代次、无活跃核心、无在途启动且全局 protector 仍属本实例时清理全局状态
        val myProtector = ownedProtector
        ownedProtector = null
        if (
            isLatestServiceInstance() &&
            M2mProcessManager.current() == null &&
            !M2mProcessManager.isStarting() &&
            (myProtector == null || M2mPluginCore.socketProtector === myProtector)
        ) {
            if (myProtector != null && M2mPluginCore.socketProtector === myProtector) {
                M2mPluginCore.socketProtector = null
            }
            M2mManager.onTunDestroyed()
            if (clearState) {
                M2mManager.clearRunningCandidate(M2mRuntimeStatus.idle, "m2m 已停止")
            }
        }
    }, "m2m-destroy-cleanup").apply {
        isDaemon = true
        start()
    }
}
