package info.loveyu.mfca.m2m

import info.loveyu.mfca.m2m.process.M2mProcessManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class M2mProcessManagerTest {
    @Test
    fun buildArgs_usesWorkDirAndProfile() {
        val args = M2mProcessManager.buildArgs(
            workDir = File("/tmp/work"),
            profileFile = File("/tmp/profile.yaml"),
        )

        assertEquals(
            listOf("-d", "/tmp/work", "-f", "/tmp/profile.yaml"),
            args,
        )
    }

    @Test
    fun closeAllConnectionsIfReady_invokesHookOnlyWhenPortValidAndSwallowsFailures() {
        val originalHook = M2mProcessManager.closeAllConnectionsHook
        val calls = mutableListOf<Pair<Int, String>>()
        try {
            M2mProcessManager.closeAllConnectionsHook = { port, secret ->
                calls.add(port to secret)
                Result.failure(RuntimeException("connection refused"))
            }
            M2mProcessManager.closeAllConnectionsIfReady(0, "sec")
            assertEquals(0, calls.size)

            M2mProcessManager.closeAllConnectionsIfReady(19090, "sec-1")
            assertEquals(listOf(19090 to "sec-1"), calls)
        } finally {
            M2mProcessManager.closeAllConnectionsHook = originalHook
        }
    }

    @Test
    fun stop_withMismatchedGeneration_doesNothingWhenIdle() {
        val gen1 = M2mProcessManager.reserveGeneration()
        val gen2 = M2mProcessManager.reserveGeneration()
        // 过期代次停机不会影响已分配的新代次
        assertNull(M2mProcessManager.stop(expectedGeneration = gen1))
        assertNull(M2mProcessManager.stop(expectedGeneration = gen2))
    }

    @Test
    fun detectStartupFatalError_identifiesBindConflictAndIgnoresNormalLogs() {
        val normalLog =
            """
            2026-12-22T18:12:11+08:00 [info] Start initial configuration in progress
            2026-12-22T18:12:11+08:00 [warning] PrivateProxy provider is Classical
            """.trimIndent()
        assertNull(M2mProcessManager.detectStartupFatalError(normalLog))

        val bindErrorLog =
            """
            2026-12-22T18:12:11+08:00 [info] Start initial configuration in progress
            2026-12-22T18:12:11+08:00 [error] Start Mixed(http+socks) server error: listen tcp 127.0.0.1:47890: bind: address already in use
            """.trimIndent()
        val detected = M2mProcessManager.detectStartupFatalError(bindErrorLog)
        assertEquals(
            "2026-12-22T18:12:11+08:00 [error] Start Mixed(http+socks) server error: listen tcp 127.0.0.1:47890: bind: address already in use",
            detected,
        )
    }
}
