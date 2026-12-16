package info.loveyu.mfca.output

import info.loveyu.mfca.output.internal.BroadcastOutput
import info.loveyu.mfca.queue.QueueItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class BroadcastOutputTest {

    @Test
    fun `parseExplicitSpec reads action package receiver and extras from json payload`() {
        val item =
            QueueItem(
                data =
                    """
                    {
                      "package": "com.mendhak.gpslogger",
                      "receiver": "com.mendhak.gpslogger.TaskerReceiver",
                      "action": "com.mendhak.gpslogger.TASKER_COMMAND",
                      "extras": {
                        "switchprofile": "公司配置",
                        "immediate": true
                      }
                    }
                    """.trimIndent()
                        .toByteArray(),
            )

        val spec = BroadcastOutput.parseExplicitSpec(item, mapOf("mode" to "explicit"))
        assertNotNull(spec)
        assertEquals("com.mendhak.gpslogger.TASKER_COMMAND", spec!!.action)
        assertEquals("com.mendhak.gpslogger", spec.packageName)
        assertEquals("com.mendhak.gpslogger.TaskerReceiver", spec.receiver)
        assertEquals("公司配置", spec.extras["switchprofile"])
        assertEquals(true, spec.extras["immediate"])
    }

    @Test
    fun `parseExplicitSpec falls back to static options and lets dynamic extras override`() {
        val item =
            QueueItem(
                data = """{"extras":{"switchprofile":"驾车记录"}}""".toByteArray(),
            )
        val options =
            mapOf(
                "mode" to "explicit",
                "action" to "com.mendhak.gpslogger.TASKER_COMMAND",
                "package" to "com.mendhak.gpslogger",
                "receiver" to "com.mendhak.gpslogger.TaskerReceiver",
                "extras" to mapOf("switchprofile" to "日常记录", "source" to "flowgate"),
            )

        val spec = BroadcastOutput.parseExplicitSpec(item, options)
        assertNotNull(spec)
        assertEquals("com.mendhak.gpslogger.TASKER_COMMAND", spec!!.action)
        assertEquals("驾车记录", spec.extras["switchprofile"])
        assertEquals("flowgate", spec.extras["source"])
    }

    @Test
    fun `parseExplicitSpec returns null when action missing`() {
        val item = QueueItem(data = """{"extras":{"k":"v"}}""".toByteArray())
        assertNull(BroadcastOutput.parseExplicitSpec(item, mapOf("mode" to "explicit")))
    }
}
