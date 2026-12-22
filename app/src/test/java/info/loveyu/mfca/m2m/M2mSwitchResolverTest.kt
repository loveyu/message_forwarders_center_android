package info.loveyu.mfca.m2m

import info.loveyu.mfca.config.models.M2mAccessControlMode
import info.loveyu.mfca.config.models.M2mInputConfig
import info.loveyu.mfca.m2m.core.M2mSwitchCoordinator
import info.loveyu.mfca.m2m.core.M2mSwitchResolver
import info.loveyu.mfca.m2m.models.M2mCandidateState
import info.loveyu.mfca.m2m.models.M2mConfigCacheState
import info.loveyu.mfca.m2m.models.M2mCoreState
import info.loveyu.mfca.m2m.models.M2mRuntimeStatus
import info.loveyu.mfca.m2m.models.M2mSwitchMode
import info.loveyu.mfca.m2m.models.M2mUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class M2mSwitchResolverTest {

    private fun candidate(
        name: String,
        priority: Int = 0,
        enabled: Boolean = true,
        networkMatched: Boolean = true,
        isCached: Boolean = true,
    ): M2mCandidateState =
        M2mCandidateState(
            config =
                M2mInputConfig(
                    name = name,
                    configUrl = "https://example.com/$name.yaml",
                    enabled = enabled,
                    priority = priority,
                ),
            effectiveAccessControlMode = M2mAccessControlMode.acceptAll,
            effectivePackages = emptyList(),
            coreState = M2mCoreState(isReady = true),
            configCacheState = M2mConfigCacheState(isCached = isCached),
            isAvailable = enabled && networkMatched && isCached,
            networkMatched = networkMatched,
            effectivePriority = priority,
        )

    @Test
    fun `auto mode picks highest priority then config order`() {
        val sorted =
            M2mSwitchResolver.sortByPriority(
                listOf(
                    candidate("low", priority = 10),
                    candidate("highA", priority = 100),
                    candidate("highB", priority = 100),
                    candidate("denied", priority = 200, networkMatched = false),
                ),
            )
        val decision =
            M2mSwitchResolver.resolve(
                sortedCandidates = sorted,
                switchMode = M2mSwitchMode.auto,
                manualCandidateName = null,
                manualNetworkFingerprint = null,
                currentNetworkFingerprint = "wifi|office|aa:bb",
                runningCandidateName = "low",
            )
        assertEquals("highA", decision.activeCandidateName)
        assertEquals(M2mSwitchMode.auto, decision.effectiveMode)
        assertNull(decision.prefetchCandidateName)
    }

    @Test
    fun `auto mode keeps matched fallback and prefetches uncached higher priority candidate`() {
        val sorted =
            M2mSwitchResolver.sortByPriority(
                listOf(
                    candidate("best", priority = 100, isCached = false),
                    candidate("fallback", priority = 50, isCached = true),
                ),
            )
        val decision =
            M2mSwitchResolver.resolve(
                sortedCandidates = sorted,
                switchMode = M2mSwitchMode.auto,
                manualCandidateName = null,
                manualNetworkFingerprint = null,
                currentNetworkFingerprint = "wifi|office|aa:bb",
                runningCandidateName = "fallback",
            )
        assertEquals("fallback", decision.activeCandidateName)
        assertEquals("best", decision.prefetchCandidateName)
    }

    @Test
    fun `manual mode persists only within same network fingerprint`() {
        val sorted =
            M2mSwitchResolver.sortByPriority(
                listOf(
                    candidate("high", priority = 100),
                    candidate("low", priority = 10),
                ),
            )
        val sameNet =
            M2mSwitchResolver.resolve(
                sortedCandidates = sorted,
                switchMode = M2mSwitchMode.manual,
                manualCandidateName = "low",
                manualNetworkFingerprint = "wifi|office|aa:bb",
                currentNetworkFingerprint = "wifi|office|aa:bb",
                runningCandidateName = "low",
            )
        assertEquals(M2mSwitchMode.manual, sameNet.effectiveMode)
        assertEquals("low", sameNet.activeCandidateName)
        assertFalse(sameNet.resetManualToAuto)

        val changedNet =
            M2mSwitchResolver.resolve(
                sortedCandidates = sorted,
                switchMode = M2mSwitchMode.manual,
                manualCandidateName = "low",
                manualNetworkFingerprint = "wifi|office|aa:bb",
                currentNetworkFingerprint = "mobile||",
                runningCandidateName = "low",
            )
        assertEquals(M2mSwitchMode.auto, changedNet.effectiveMode)
        assertEquals("high", changedNet.activeCandidateName)
        assertTrue(changedNet.resetManualToAuto)
    }

    @Test
    fun `manual mode resets to auto when manual candidate becomes denied`() {
        val sorted =
            M2mSwitchResolver.sortByPriority(
                listOf(
                    candidate("high", priority = 100, networkMatched = true),
                    candidate("deniedManual", priority = 10, networkMatched = false),
                ),
            )
        val decision =
            M2mSwitchResolver.resolve(
                sortedCandidates = sorted,
                switchMode = M2mSwitchMode.manual,
                manualCandidateName = "deniedManual",
                manualNetworkFingerprint = "wifi|office|aa:bb",
                currentNetworkFingerprint = "wifi|office|aa:bb",
                runningCandidateName = "deniedManual",
            )
        assertEquals(M2mSwitchMode.auto, decision.effectiveMode)
        assertEquals("high", decision.activeCandidateName)
        assertTrue(decision.resetManualToAuto)
    }

    @Test
    fun `auto mode returns null when no candidate matches network`() {
        val sorted =
            M2mSwitchResolver.sortByPriority(
                listOf(
                    candidate("a", priority = 100, networkMatched = false),
                    candidate("b", priority = 50, enabled = false, networkMatched = true),
                ),
            )
        val decision =
            M2mSwitchResolver.resolve(
                sortedCandidates = sorted,
                switchMode = M2mSwitchMode.auto,
                manualCandidateName = null,
                manualNetworkFingerprint = null,
                currentNetworkFingerprint = "mobile||",
                runningCandidateName = "a",
            )
        assertNull(decision.activeCandidateName)
    }

    @Test
    fun `debounce pauses only when network is active and skips debounce when offline`() {
        val coordinator = M2mSwitchCoordinator(debounceMs = 5_000L)
        val onlineRunning =
            M2mUiState(
                isEnabled = true,
                runtimeStatus = M2mRuntimeStatus.running,
                runningCandidateName = "wifi_cand",
                hasActiveNetwork = true,
                switchMode = M2mSwitchMode.auto,
            )

        // 有网但无命中规则时进入 5 秒防抖，不立即停服
        val (rem1, rebuild1) = coordinator.checkDebounceLocked(onlineRunning, targetCandidateName = null, nowMs = 1_000L)
        assertEquals(5_000L, rem1)
        assertTrue(rebuild1)

        val (rem2, _) = coordinator.checkDebounceLocked(onlineRunning, targetCandidateName = null, nowMs = 4_000L)
        assertEquals(2_000L, rem2)

        val (rem3, _) = coordinator.checkDebounceLocked(onlineRunning, targetCandidateName = null, nowMs = 6_000L)
        assertEquals(0L, rem3)

        // 地铁短暂无网络时不进入暂停防抖，取消待切换倒计时并保持原运行态
        val offlineRunning = onlineRunning.copy(hasActiveNetwork = false)
        val (offlineRem, _) = coordinator.checkDebounceLocked(offlineRunning, targetCandidateName = null, nowMs = 7_000L)
        assertEquals(0L, offlineRem)
        assertNull(coordinator.pendingTargetKey)
    }

    @Test
    fun `auto mode fails over to next healthy candidate when top candidate is in cooldown`() {
        val sorted =
            M2mSwitchResolver.sortByPriority(
                listOf(
                    candidate("primary", priority = 100),
                    candidate("backup", priority = 50),
                ),
            )
        val degraded =
            M2mSwitchResolver.resolve(
                sortedCandidates = sorted,
                switchMode = M2mSwitchMode.auto,
                manualCandidateName = null,
                manualNetworkFingerprint = null,
                currentNetworkFingerprint = "wifi|office|aa:bb",
                runningCandidateName = null,
                cooldownCandidates = setOf("primary"),
            )
        assertEquals("backup", degraded.activeCandidateName)
        assertTrue(degraded.reason.contains("降级"))

        // 当全部匹配候选均在冷却中时，仍回退到最高优候选而不是返回 null
        val allCooled =
            M2mSwitchResolver.resolve(
                sortedCandidates = sorted,
                switchMode = M2mSwitchMode.auto,
                manualCandidateName = null,
                manualNetworkFingerprint = null,
                currentNetworkFingerprint = "wifi|office|aa:bb",
                runningCandidateName = null,
                cooldownCandidates = setOf("primary", "backup"),
            )
        assertEquals("primary", allCooled.activeCandidateName)
    }

    @Test
    fun `coordinator cooldown expires by time and clears automatically on network change`() {
        val coordinator = M2mSwitchCoordinator(debounceMs = 5_000L)
        coordinator.markCandidateCooldown("bad_node", nowMs = 1_000L, durationMs = 10_000L)
        assertEquals(
            setOf("bad_node"),
            coordinator.activeCooldownNamesForNetwork("wifi|home|11", nowMs = 5_000L),
        )
        // 切网时自动清除旧网络下的故障冷却
        assertEquals(
            emptySet<String>(),
            coordinator.activeCooldownNamesForNetwork("mobile||", nowMs = 6_000L),
        )

        // 到期后自动失效
        coordinator.markCandidateCooldown("bad_node_2", nowMs = 10_000L, durationMs = 5_000L)
        assertEquals(setOf("bad_node_2"), coordinator.activeCooldownNames(nowMs = 14_999L))
        assertEquals(emptySet<String>(), coordinator.activeCooldownNames(nowMs = 15_000L))
    }
}
