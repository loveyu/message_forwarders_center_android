package info.loveyu.mfca.config

import info.loveyu.mfca.input.notification.CapturedNotificationEvent
import info.loveyu.mfca.input.notification.NotificationDedupPreFilter
import info.loveyu.mfca.input.notification.NotificationIgnorePreFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UnifiedInputsConfigTest {

    private val yaml =
        """
        version: "0.1"
        plugin:
          input:
            - slot: 0
              url: "sdcard://mfca/plugins/libInput_plugin_slot_0_plugin.so"
        quickSettings:
          sendClipboard: true
          sendImage: true
          status: false
          inputMethodSwitcher: false
        inputs:
          system:
            - name: system_events
              deviceName: "xiaomi-k50"
              sms:
                received: true
                sent: true
              call:
                incoming: true
                outgoing: true
              network:
                wifi: true
                bluetooth: true
              wifiScan:
                enabled: true
                interval: 5m
              cellTower:
                enabled: true
                minInterval: 15s
                minSignalDelta: 5
              plugins:
                enabled: true
                front:
                  mode: serial
                  slots: [0]
          notification:
            - name: system_notify
              deviceName: "mobile-k50"
              extractIcon: true
              iconCornerRadius: 20
              historyLimit: 500
              iconUpload:
                enabled: true
                baseUrl: "https://t2.loveyu.info/api"
                token: "test-token"
                tag: "phone-notify-icon"
              ignoreFilter:
                - appName: "Automate"
                  regex: '/Running [\d]+ fibers/'
                - appName: "Gotify"
                  regex:
                    - '/尚东大门状态变更/u'
                  text:
                    - "Connected"
                    - "New Messages"
                - appName: "静音应用"
              dedupFilter:
                enabled: true
                strategy: exact
                timeWindow: 20s
                apps:
                  - packageName: "com.tencent."
                    strategy: titleOnly
                    timeWindow: 30
          action:
            - name: quick_actions
              deviceName: "mobile-k50"
        outputs:
          internal:
            - name: gpslogger_broadcast
              type: broadcast
              options:
                mode: explicit
          http:
            - name: t2_automate_forward
              url: "https://t2.loveyu.info/api/notify/message/automate-forward"
              method: POST
              successExpr: "data.code == 0"
        rules:
          - name: system_sms
            from: system_events
            pipeline:
              - transform:
                  filter: '"{data.route}" == "automate_forward"'
                  extract: "data.payload"
                to: [t2_automate_forward]
        """.trimIndent()

    @Test
    fun `unified 4-in-1 yaml passes schema validation and parses all new fields`() {
        val cfg = ConfigLoader.loadConfig(yaml)
        assertEquals(1, cfg.plugin.input.size)
        assertEquals(0, cfg.plugin.input[0].slot)

        assertTrue(cfg.quickSettings.sendClipboard)
        assertTrue(cfg.quickSettings.sendImage)
        assertFalse(cfg.quickSettings.status)
        assertFalse(cfg.quickSettings.inputMethodSwitcher)

        assertEquals(1, cfg.inputs.system.size)
        val sys = cfg.inputs.system[0]
        assertTrue(sys.sms.received && sys.sms.sent)
        assertTrue(sys.call.incoming && sys.call.outgoing)
        assertTrue(sys.network.wifi && sys.network.bluetooth)
        assertTrue(sys.wifiScan.enabled)
        assertEquals(300_000L, sys.wifiScan.intervalMs)
        assertTrue(sys.cellTower.enabled)
        assertEquals(15_000L, sys.cellTower.minIntervalMs)
        assertEquals(5, sys.cellTower.minSignalDelta)
        assertEquals(listOf(0), sys.plugins?.front?.slots)

        assertEquals(1, cfg.inputs.notification.size)
        val noti = cfg.inputs.notification[0]
        assertEquals("mobile-k50", noti.deviceName)
        assertNotNull(noti.iconUpload)
        assertEquals("https://t2.loveyu.info/api", noti.iconUpload?.baseUrl)
        assertEquals(3, noti.ignoreFilter.size)
        assertEquals(listOf("/Running [\\d]+ fibers/"), noti.ignoreFilter[0].regex)
        assertEquals(listOf("Connected", "New Messages"), noti.ignoreFilter[1].text)

        val filter = NotificationIgnorePreFilter(noti.ignoreFilter)
        fun event(app: String, title: String, content: String) =
            CapturedNotificationEvent(1, "pkg", app, title, content, "pkg:1", 0L, null, null)

        assertEquals("ignored", filter.shouldDrop(event("Automate", "Service", "Running 10 fibers")))
        assertEquals("ignored", filter.shouldDrop(event("Gotify", "尚东大门状态变更通知", "ok")))
        assertEquals("ignored", filter.shouldDrop(event("Gotify", "status", "connected to server")))
        assertEquals("ignored", filter.shouldDrop(event("静音应用", "任意标题", "任意正文")))
        assertNull(filter.shouldDrop(event("Gotify", "真正告警", "服务器宕机")))
        assertNull(filter.shouldDrop(event("微信", "Connected", "Running 10 fibers")))

        assertTrue(noti.dedupFilter.enabled)
        assertEquals(20, noti.dedupFilter.timeWindowSec)
        assertEquals(1, noti.dedupFilter.apps.size)
        assertEquals(30, noti.dedupFilter.apps[0].timeWindowSec)

        var nowMs = 1_000_000L
        val dedup = NotificationDedupPreFilter(noti.dedupFilter) { nowMs }
        fun pkgEvent(pkg: String, title: String, content: String) =
            CapturedNotificationEvent(1, pkg, pkg, title, content, "$pkg:1", nowMs, null, null)

        assertNull(dedup.shouldDrop(pkgEvent("com.example.a", "标题", "正文")))
        nowMs += 10_000L
        assertEquals("deduped", dedup.shouldDrop(pkgEvent("com.example.a", "标题", "正文")))
        assertNull(dedup.shouldDrop(pkgEvent("com.example.a", "标题", "不同正文")))
        nowMs += 25_000L
        assertNull(dedup.shouldDrop(pkgEvent("com.example.a", "标题", "不同正文")))

        // 前缀匹配 com.tencent. 使用 titleOnly + 30s
        assertNull(dedup.shouldDrop(pkgEvent("com.tencent.wework", "群聊", "消息1")))
        nowMs += 25_000L
        assertEquals("deduped", dedup.shouldDrop(pkgEvent("com.tencent.wework", "群聊", "消息2")))

        assertEquals(1, cfg.inputs.action.size)
        assertEquals("quick_actions", cfg.inputs.action[0].name)

        assertEquals("data.code == 0", cfg.outputs.http[0].successExpr)
    }
}
