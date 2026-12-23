package info.loveyu.mfca.input.appmonitor

import info.loveyu.mfca.config.ConfigLoader
import info.loveyu.mfca.config.models.AppMonitorEmitEvent
import info.loveyu.mfca.config.models.AppMonitorPopupConfig
import info.loveyu.mfca.config.models.AppMonitorPopupFieldConfig
import info.loveyu.mfca.config.models.AppMonitorPopupMode
import info.loveyu.mfca.config.models.AppMonitorTargetConfig
import info.loveyu.mfca.tools.AppCheckTargetResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppMonitorPolicyTest {

    private fun fakeResult(
        target: AppMonitorTargetConfig,
        status: String,
        summary: String,
        nowMs: Long = 1_000_000L,
    ): AppCheckTargetResult =
        AppCheckTargetResult(
            target = target.toAppCheckTarget(),
            status = status,
            summary = summary,
            installed = true,
            versionName = "1.0",
            appEnabled = true,
            forceStopped = false,
            ongoingNotificationCount = if (status == "healthy") 1 else 0,
            activeNotificationCount = if (status == "healthy") 1 else 0,
            notificationTitles = emptyList(),
            resolvedFilePath = null,
            fileExists = null,
            fileSizeBytes = null,
            fileLastModifiedMs = null,
            fileAgeSeconds = null,
            fileFresh = null,
            tcpReachable = null,
            tcpLatencyMs = null,
            tcpError = null,
            checkedAtMs = nowMs,
        )

    @Test
    fun `parses inputs appMonitor with schema validation and custom popup copy`() {
        val yaml =
            """
            version: "0.1"
            inputs:
              appMonitor:
                - name: app_monitor
                  deviceName: mobile-k50
                  checkInterval: 5m
                  targets:
                    - id: gpslogger
                      name: GPSLogger
                      packageName: com.mendhak.gpslogger
                      checkInterval: 2m
                      checkNotification: false
                      filePathTemplate: "/storage/emulated/0/Documents/GpsLogger/{yyyyMMdd}.gpx"
                      maxFileAgeSeconds: 3600
                      emitEvent: onChange
                      popup:
                        enabled: true
                        mode: periodic
                        repeatInterval: 15m
                        notifyOnRecover: true
                        snoozeDuration: 45m
                        showOpenApp: true
                        showRecheck: true
                        showSnooze: true
                        openAppLabel: "启动 {name}"
                        recheckLabel: "刷新状态"
                        snoozeLabel: "静音 {snoozeMinutes}m"
                        onlineTitle: "[在线] {name}"
                        onlineMessage: "{name} 活跃：{summary}"
                        warningTitle: "[告警] {name} 掉线"
                        warningMessage: "{name} 异常：{summary}"
                        fields:
                          - key: "状态"
                            value: "{statusText}"
                          - key: "包名"
                            value: "{packageName}"
            """.trimIndent()

        val cfg = ConfigLoader.loadConfig(yaml)
        assertEquals(1, cfg.inputs.appMonitor.size)
        val mon = cfg.inputs.appMonitor[0]
        assertEquals("app_monitor", mon.name)
        assertEquals("mobile-k50", mon.deviceName)
        assertEquals(300_000L, mon.checkIntervalMs)
        assertEquals(1, mon.targets.size)

        val target = mon.targets[0]
        assertEquals("gpslogger", target.id)
        assertEquals(120_000L, target.effectiveCheckIntervalMs(mon.checkIntervalMs))
        assertFalse(target.checkNotification)
        assertEquals(3600L, target.maxFileAgeSeconds)
        assertEquals(AppMonitorEmitEvent.ON_CHANGE, target.emitEvent)

        val popup = target.popup
        assertNotNull(popup)
        assertEquals(AppMonitorPopupMode.PERIODIC, popup!!.mode)
        assertEquals(900_000L, popup.repeatIntervalMs)
        assertEquals(2_700_000L, popup.snoozeDurationMs)
        assertTrue(popup.notifyOnRecover)
        assertEquals("[在线] {name}", popup.onlineTitle)
        assertEquals("[告警] {name} 掉线", popup.warningTitle)
        assertEquals(2, popup.fields.size)
    }

    @Test
    fun `onError mode repeats warning by repeatInterval, respects snooze, and notifies recovery`() {
        val popup =
            AppMonitorPopupConfig(
                enabled = true,
                mode = AppMonitorPopupMode.ON_ERROR,
                repeatIntervalMs = 600_000L,
                notifyOnRecover = true,
                snoozeDurationMs = 1_800_000L,
            )
        val target = AppMonitorTargetConfig(id = "sync", name = "Syncthing", packageName = "com.sync", popup = popup)
        var state = AppMonitorTargetState()

        // 1. 首次健康 -> 不弹窗
        val r0 = fakeResult(target, "healthy", "常驻通知×1", nowMs = 100_000L)
        val d0 = AppMonitorPolicy.evaluatePopupDecision(popup, state, r0, 100_000L)
        assertNull(d0)
        state = AppMonitorPolicy.nextState(state, r0, d0, 100_000L)

        // 2. 检测到异常 -> 立即弹 WARNING
        val r1 = fakeResult(target, "stopped", "无常驻前台通知", nowMs = 200_000L)
        val d1 = AppMonitorPolicy.evaluatePopupDecision(popup, state, r1, 200_000L)
        assertEquals(AppMonitorPopupKind.WARNING, d1)
        state = AppMonitorPolicy.nextState(state, r1, d1, 200_000L)

        // 3. 冷却期内仍异常 -> 不复弹
        val r2 = fakeResult(target, "stopped", "无常驻前台通知", nowMs = 500_000L)
        val d2 = AppMonitorPolicy.evaluatePopupDecision(popup, state, r2, 500_000L)
        assertNull(d2)
        state = AppMonitorPolicy.nextState(state, r2, d2, 500_000L)

        // 4. 达到 repeatInterval -> 再次弹 WARNING
        val r3 = fakeResult(target, "stopped", "无常驻前台通知", nowMs = 800_000L)
        val d3 = AppMonitorPolicy.evaluatePopupDecision(popup, state, r3, 800_000L)
        assertEquals(AppMonitorPopupKind.WARNING, d3)
        state = AppMonitorPolicy.nextState(state, r3, d3, 800_000L)

        // 5. 用户点击暂缓静音 30m -> 静音期内即使满 repeatInterval 也不弹
        state = state.copy(snoozedUntilMs = 2_600_000L)
        val r4 = fakeResult(target, "stopped", "无常驻前台通知", nowMs = 1_600_000L)
        assertNull(AppMonitorPolicy.evaluatePopupDecision(popup, state, r4, 1_600_000L))

        // 6. 恢复健康 -> 弹一次 RECOVER 且自动清除静音
        val r5 = fakeResult(target, "healthy", "常驻通知×1", nowMs = 1_700_000L)
        val d5 = AppMonitorPolicy.evaluatePopupDecision(popup, state, r5, 1_700_000L)
        assertEquals(AppMonitorPopupKind.RECOVER, d5)
        state = AppMonitorPolicy.nextState(state, r5, d5, 1_700_000L)
        assertEquals(0L, state.snoozedUntilMs)

        // 7. 恢复后再次异常 -> 立即提醒（不受旧静音影响）
        val r6 = fakeResult(target, "stopped", "无常驻前台通知", nowMs = 1_750_000L)
        assertEquals(AppMonitorPopupKind.WARNING, AppMonitorPolicy.evaluatePopupDecision(popup, state, r6, 1_750_000L))
    }

    @Test
    fun `periodic mode shows online status periodically and immediate warning on drop`() {
        val popup =
            AppMonitorPopupConfig(
                enabled = true,
                mode = AppMonitorPopupMode.PERIODIC,
                repeatIntervalMs = 600_000L,
            )
        val target = AppMonitorTargetConfig(id = "gps", name = "GPSLogger", packageName = "com.gps", popup = popup)
        var state = AppMonitorTargetState()

        // 1. 首检健康 -> 弹 ONLINE 告知在线
        val r1 = fakeResult(target, "healthy", "文件活跃", nowMs = 100_000L)
        val d1 = AppMonitorPolicy.evaluatePopupDecision(popup, state, r1, 100_000L)
        assertEquals(AppMonitorPopupKind.ONLINE, d1)
        state = AppMonitorPolicy.nextState(state, r1, d1, 100_000L)

        // 2. 周期未到且仍健康 -> 不弹
        val r2 = fakeResult(target, "healthy", "文件活跃", nowMs = 400_000L)
        assertNull(AppMonitorPolicy.evaluatePopupDecision(popup, state, r2, 400_000L))

        // 3. 周期到达且仍健康 -> 弹 ONLINE
        val r3 = fakeResult(target, "healthy", "文件活跃", nowMs = 700_000L)
        val d3 = AppMonitorPolicy.evaluatePopupDecision(popup, state, r3, 700_000L)
        assertEquals(AppMonitorPopupKind.ONLINE, d3)
        state = AppMonitorPolicy.nextState(state, r3, d3, 700_000L)

        // 4. 周期未到但刚掉线 -> 立即弹 WARNING
        val r4 = fakeResult(target, "stopped", "文件更新超时", nowMs = 760_000L)
        val d4 = AppMonitorPolicy.evaluatePopupDecision(popup, state, r4, 760_000L)
        assertEquals(AppMonitorPopupKind.WARNING, d4)
    }

    @Test
    fun `buildPopupRequest renders custom copy, fields, and action labels`() {
        val popup =
            AppMonitorPopupConfig(
                enabled = true,
                mode = AppMonitorPopupMode.PERIODIC,
                snoozeDurationMs = 1_800_000L,
                openAppLabel = "打开 {name}",
                recheckLabel = "马上重检",
                snoozeLabel = "暂缓 {snoozeMinutes} 分钟",
                warningTitle = "⚠ {name} 离线",
                warningMessage = "{name} ({packageName}) 当前状态：{summary}",
                fields = listOf(AppMonitorPopupFieldConfig("状态", "{statusText}")),
            )
        val target = AppMonitorTargetConfig(id = "sync", name = "Syncthing", packageName = "com.sync", popup = popup)
        val result = fakeResult(target, "stopped", "无常驻前台通知", nowMs = 1_700_000_000_000L)

        val req =
            AppMonitorPolicy.buildPopupRequest(
                inputName = "app_monitor",
                target = target,
                popup = popup,
                result = result,
                kind = AppMonitorPopupKind.WARNING,
                nowMs = result.checkedAtMs,
            )

        assertEquals("⚠ Syncthing 离线", req.title)
        assertEquals("Syncthing (com.sync) 当前状态：无常驻前台通知", req.message)
        assertEquals(1, req.fields.size)
        assertEquals("异常/未运行", req.fields[0].value)
        assertEquals(listOf("open_app", "recheck", "snooze"), req.actions.map { it.id })
        assertEquals("打开 Syncthing", req.actions[0].label)
        assertTrue(req.actions[0].primary)
        assertEquals("暂缓 30 分钟", req.actions[2].label)
    }

    @Test
    fun `shouldEmitEvent matches all four strategies`() {
        assertFalse(AppMonitorPolicy.shouldEmitEvent(AppMonitorEmitEvent.ON_CHANGE, null, "healthy"))
        assertTrue(AppMonitorPolicy.shouldEmitEvent(AppMonitorEmitEvent.ON_CHANGE, null, "stopped"))
        assertTrue(AppMonitorPolicy.shouldEmitEvent(AppMonitorEmitEvent.ON_CHANGE, "healthy", "stopped"))
        assertFalse(AppMonitorPolicy.shouldEmitEvent(AppMonitorEmitEvent.ON_CHANGE, "stopped", "stopped"))
        assertTrue(AppMonitorPolicy.shouldEmitEvent(AppMonitorEmitEvent.ON_CHANGE, "stopped", "healthy"))

        assertFalse(AppMonitorPolicy.shouldEmitEvent(AppMonitorEmitEvent.ON_ERROR, "healthy", "healthy"))
        assertTrue(AppMonitorPolicy.shouldEmitEvent(AppMonitorEmitEvent.ON_ERROR, "stopped", "stopped"))
        assertTrue(AppMonitorPolicy.shouldEmitEvent(AppMonitorEmitEvent.ALWAYS, "healthy", "healthy"))
        assertFalse(AppMonitorPolicy.shouldEmitEvent(AppMonitorEmitEvent.NEVER, "healthy", "stopped"))
    }

    @Test
    fun `failureThreshold debounces transient warnings and hides openApp action for invalid targets`() {
        val popup = AppMonitorPopupConfig(enabled = true, mode = AppMonitorPopupMode.ON_ERROR)
        val target =
            AppMonitorTargetConfig(
                id = "gps",
                name = "GPSLogger",
                packageName = "com.mendhak.gpslogger",
                failureThreshold = 2,
                popup = popup,
            )
        val transientErr = fakeResult(target, "stopped", "文件更新超时", nowMs = 100_000L)
        var state = AppMonitorTargetState()

        // 第 1 次瞬时异常未达阈值 -> 不弹
        val d1 = AppMonitorPolicy.evaluatePopupDecision(popup, state, transientErr, 100_000L, failureThreshold = 2)
        assertNull(d1)
        state = AppMonitorPolicy.nextState(state, transientErr, d1, 100_000L)

        // 第 2 次连续异常达到阈值 -> 弹 WARNING
        val d2 = AppMonitorPolicy.evaluatePopupDecision(popup, state, transientErr, 200_000L, failureThreshold = 2)
        assertEquals(AppMonitorPopupKind.WARNING, d2)

        // 未安装（invalidTarget=true）立即触发且不生成「打开应用」按钮
        val invalidRes = transientErr.copy(installed = false, appEnabled = false, summary = "应用未安装", invalidTarget = true)
        assertEquals(
            AppMonitorPopupKind.WARNING,
            AppMonitorPolicy.evaluatePopupDecision(popup, AppMonitorTargetState(), invalidRes, 300_000L, failureThreshold = 3),
        )
        val req = AppMonitorPolicy.buildPopupRequest("app_monitor", target, popup, invalidRes, AppMonitorPopupKind.WARNING, 300_000L)
        assertFalse(req.actions.any { it.id == AppMonitorPolicy.ACTION_OPEN_APP })
    }
}
