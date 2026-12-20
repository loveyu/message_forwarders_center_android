package info.loveyu.mfca.config.models

import org.junit.Assert.assertEquals
import org.junit.Test

class ClipboardRelayConfigTest {

    @Test
    fun thresholdBytesUsesDefault50Kb() {
        val cfg = ClipboardRelayConfig()
        assertEquals(50, cfg.thresholdKb)
        assertEquals(50 * 1024, cfg.thresholdBytes)
    }

    @Test
    fun thresholdBytesClampsToMin1KbAndMax256Kb() {
        assertEquals(1 * 1024, ClipboardRelayConfig(thresholdKb = 0).thresholdBytes)
        assertEquals(1 * 1024, ClipboardRelayConfig(thresholdKb = -10).thresholdBytes)
        assertEquals(128 * 1024, ClipboardRelayConfig(thresholdKb = 128).thresholdBytes)
        assertEquals(256 * 1024, ClipboardRelayConfig(thresholdKb = 256).thresholdBytes)
        assertEquals(256 * 1024, ClipboardRelayConfig(thresholdKb = 1024).thresholdBytes)
    }
}
