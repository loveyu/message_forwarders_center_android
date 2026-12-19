package info.loveyu.mfca.m2m

import info.loveyu.mfca.config.models.M2mAccessControlMode
import info.loveyu.mfca.config.models.M2mInputConfig
import info.loveyu.mfca.m2m.core.M2mSwitchResolver
import info.loveyu.mfca.m2m.models.M2mCandidateState
import info.loveyu.mfca.m2m.models.M2mConfigCacheState
import info.loveyu.mfca.m2m.models.M2mCoreState
import info.loveyu.mfca.m2m.models.M2mSwitchMode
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
}
