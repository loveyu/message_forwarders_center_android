package info.loveyu.mfca.input.notification

import info.loveyu.mfca.config.ConfigLoader
import info.loveyu.mfca.config.models.NotificationInputConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationInputSelfFilterTest {

    private fun sampleEvent(isSelfOutputNotify: Boolean = false) =
        CapturedNotificationEvent(
            notifyId = 100,
            packageName = "info.loveyu.mfca.debug",
            appName = "FlowGate DEBUG",
            title = "测试通知",
            content = "正文",
            uniqueId = "info.loveyu.mfca.debug:100",
            postTime = 1_700_000_000_000L,
            iconMd5 = null,
            iconBase64 = null,
            isSelfOutputNotify = isSelfOutputNotify,
        )

    @Test
    fun `excludeSelfNotifyOutput drops self NotifyOutput notifications before history`() {
        val selfOutputEvent = sampleEvent(isSelfOutputNotify = true)
        val selfOtherEvent = sampleEvent(isSelfOutputNotify = false)

        val dropAllSelf = NotificationInputConfig(name = "sys", includeSelf = false)
        assertTrue(shouldDiscardBeforeHistory(dropAllSelf, selfOutputEvent, isSelf = true))
        assertFalse(shouldDiscardBeforeHistory(dropAllSelf, selfOtherEvent, isSelf = false))

        val includeSelfDropOutput =
            NotificationInputConfig(
                name = "sys",
                includeSelf = true,
                excludeSelfNotifyOutput = true,
            )
        assertTrue(shouldDiscardBeforeHistory(includeSelfDropOutput, selfOutputEvent, isSelf = true))
        assertFalse(shouldDiscardBeforeHistory(includeSelfDropOutput, selfOtherEvent, isSelf = true))

        val includeSelfAll =
            NotificationInputConfig(
                name = "sys",
                includeSelf = true,
                excludeSelfNotifyOutput = false,
            )
        assertFalse(shouldDiscardBeforeHistory(includeSelfAll, selfOutputEvent, isSelf = true))
    }

    @Test
    fun `config parser reads excludeSelfNotifyOutput flag`() {
        val yaml =
            """
            version: "0.1"
            inputs:
              notification:
                - name: system_notify
                  includeSelf: true
                  excludeSelfNotifyOutput: true
            """.trimIndent()
        val cfg = ConfigLoader.loadConfig(yaml)
        val noti = cfg.inputs.notification.single()
        assertTrue(noti.includeSelf)
        assertTrue(noti.excludeSelfNotifyOutput)
    }
}
