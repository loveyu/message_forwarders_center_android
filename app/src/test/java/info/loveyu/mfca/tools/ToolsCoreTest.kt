package info.loveyu.mfca.tools

import info.loveyu.mfca.util.network.CellTowerInfo
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolsCoreTest {

    @Test
    fun wifiBandChannelAndSecurityParsing() {
        assertEquals("2.4G", WifiScanTool.resolveBand(2437))
        assertEquals("5G", WifiScanTool.resolveBand(5180))
        assertEquals("6G", WifiScanTool.resolveBand(6115))
        assertEquals(1, WifiScanTool.resolveChannel(2412))
        assertEquals(14, WifiScanTool.resolveChannel(2484))
        assertEquals(48, WifiScanTool.resolveChannel(5240))
        assertEquals("WPA3", WifiScanTool.parseSecurityLabel("[WPA2-PSK-CCMP][RSN-SAE-CCMP][ESS]"))
        assertEquals("WPA2", WifiScanTool.parseSecurityLabel("[WPA2-PSK-CCMP][ESS]"))
        assertEquals("OPEN", WifiScanTool.parseSecurityLabel("[ESS]"))
    }

    @Test
    fun wifiGroupingSupportsSsidAndPhysicalRadio() {
        val items =
            listOf(
                WifiScanItem("OP-KR", "62:da:1d:33:07:7b", -51, 2412, 1, "2.4G", "WPA2", "", false, null),
                WifiScanItem("OP-JP", "6e:da:1d:33:07:7b", -52, 2412, 1, "2.4G", "WPA2", "", false, null),
                WifiScanItem("tk-phone1", "90:fb:5d:9d:cb:96", -45, 2442, 7, "2.4G", "WPA2", "", false, null),
                WifiScanItem("tk-phone1", "90:fb:5d:9d:cb:97", -50, 5765, 153, "5G", "WPA2", "", true, null),
            )
        val bySsid = WifiGrouping.groupBySsid(items)
        assertEquals(3, bySsid.size)
        assertEquals("tk-phone1", bySsid.first().title)
        assertEquals(2, bySsid.first().items.size)
        assertTrue(bySsid.first().connected)

        val byRadio = WifiGrouping.groupByRadio(items)
        assertEquals(2, byRadio.size)
        val openWrt = byRadio.first { it.key.contains("da:1d:33:07:7b") }
        assertEquals(2, openWrt.items.size)
        assertTrue(openWrt.title.contains("OP-KR") && openWrt.title.contains("OP-JP"))
    }

    @Test
    fun bluetoothModeAndSourceMerging() {
        assertEquals("all", BluetoothScanTool.normalizeMode(null))
        assertEquals("all", BluetoothScanTool.normalizeMode("unknown"))
        assertEquals("ble", BluetoothScanTool.normalizeMode("BLE"))
        assertEquals("classic", BluetoothScanTool.normalizeMode(" Classic "))
        assertEquals("BLE+CLASSIC", BluetoothScanTool.mergeDiscoverySource("BLE_SCAN", "CLASSIC_SCAN"))
        assertEquals("BLE+CLASSIC", BluetoothScanTool.mergeDiscoverySource("CLASSIC_SCAN", "BLE_SCAN"))
        assertEquals("BLE+CLASSIC", BluetoothScanTool.mergeDiscoverySource("BLE+CLASSIC", "CLASSIC_SCAN"))
    }

    @Test
    fun resolveDatePathTemplateExpandsValidAndPreservesInvalidPattern() {
        val ts = 1_765_843_200_000L
        val expectedDay = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(ts))
        val resolved =
            AppRuntimeCheckTool.resolveDatePathTemplate(
                "/storage/emulated/0/Documents/GpsLogger/{yyyyMMdd}.gpx",
                nowMs = ts,
            )
        assertEquals("/storage/emulated/0/Documents/GpsLogger/$expectedDay.gpx", resolved)

        val invalid = AppRuntimeCheckTool.resolveDatePathTemplate("/tmp/{invalid_pattern_xyz}.log", nowMs = ts)
        assertEquals("/tmp/{invalid_pattern_xyz}.log", invalid)
    }

    @Test
    fun appCheckTargetJsonRoundTripAndValidation() {
        assertNull(AppCheckTarget.fromJson(JSONObject()))
        val raw =
            JSONObject().apply {
                put("id", "t1")
                put("name", "GPSLogger")
                put("packageName", "com.mendhak.gpslogger")
                put("checkNotification", true)
                put("filePathTemplate", "/sdcard/{yyyyMMdd}.gpx")
                put("maxFileAgeSeconds", -10)
                put("tcpHost", "127.0.0.1")
                put("tcpPort", 99999)
                put("enabled", true)
            }
        val parsed = AppCheckTarget.fromJson(raw)!!
        assertEquals("t1", parsed.id)
        assertEquals(0L, parsed.maxFileAgeSeconds)
        assertEquals(65535, parsed.tcpPort)
        assertEquals("GPSLogger", parsed.toJson().getString("name"))
    }

    @Test
    fun evaluateStatusCoversHealthyWarningAndStopped() {
        val (s1, msg1) =
            AppRuntimeCheckTool.evaluateStatus(
                hasPackage = true,
                installed = false,
                appEnabled = false,
                forceStopped = false,
                checkNotification = true,
                notifConnected = true,
                ongoingCount = 0,
                fileConfigured = false,
                fileExists = null,
                fileFresh = null,
                tcpConfigured = false,
                tcpReachable = null,
            )
        assertEquals("stopped", s1)
        assertTrue(msg1.contains("未安装"))

        val (s2, _) =
            AppRuntimeCheckTool.evaluateStatus(
                hasPackage = true,
                installed = true,
                appEnabled = true,
                forceStopped = false,
                checkNotification = true,
                notifConnected = true,
                ongoingCount = 1,
                fileConfigured = true,
                fileExists = true,
                fileFresh = false,
                tcpConfigured = false,
                tcpReachable = null,
            )
        assertEquals("warning", s2)

        val (s3, _) =
            AppRuntimeCheckTool.evaluateStatus(
                hasPackage = true,
                installed = true,
                appEnabled = true,
                forceStopped = false,
                checkNotification = true,
                notifConnected = true,
                ongoingCount = 1,
                fileConfigured = true,
                fileExists = true,
                fileFresh = true,
                tcpConfigured = true,
                tcpReachable = true,
            )
        assertEquals("healthy", s3)
    }

    @Test
    fun exportFormatterProducesValidFormatsForAllTools() {
        val wifiItems =
            listOf(
                WifiScanItem("Home, \"5G\"", "aa:bb:cc:dd:ee:01", -48, 5180, 36, "5G", "WPA3", "", true, null),
                WifiScanItem("Home, \"5G\"", "aa:bb:cc:dd:ee:02", -62, 2412, 1, "2.4G", "WPA2", "", false, null),
                WifiScanItem(null, "aa:bb:cc:dd:ee:03", -75, 2437, 6, "2.4G", "OPEN", "", false, null),
            )
        val wifiResult =
            WifiScanResult(
                wifiEnabled = true,
                locationPermissionGranted = true,
                nearbyWifiPermissionGranted = true,
                locationServiceEnabled = true,
                activeScanTriggered = true,
                scannedAtMs = 1_765_843_200_000L,
                latestSeenAtMs = null,
                connectedSsid = "Home, \"5G\"",
                connectedBssid = "aa:bb:cc:dd:ee:01",
                items = wifiItems,
                note = null,
            )
        val wifiFormats =
            ToolExportFormatter.buildWifiExports(
                wifiResult,
                wifiItems,
                WifiGrouping.groupBySsid(wifiItems),
                "ssid",
            ).associateBy { it.id }
        assertTrue(wifiFormats.getValue("wifi_csv").buildContent().contains("\"Home, \"\"5G\"\"\",aa:bb:cc:dd:ee:01"))
        assertEquals("Home, \"5G\"", wifiFormats.getValue("wifi_ssids").buildContent())
        assertEquals(3, wifiFormats.getValue("wifi_bssids").buildContent().lines().size)
        assertTrue(wifiFormats.getValue("wifi_grouped").buildContent().contains("×2"))
        assertEquals(3, JSONObject(wifiFormats.getValue("wifi_json").buildContent()).getJSONArray("items").length())

        val btDev = BluetoothDeviceItem("AirPods | Pro", "11:22:33:44:55:66", "BLE", -55, true, true, "CONNECTED", 1L)
        val btSnap =
            BluetoothScanSnapshot(true, true, true, false, "all", 0L, 1L, 0L, 8000L, listOf(btDev), listOf(btDev), emptyList(), null)
        val btFormats =
            ToolExportFormatter.buildBluetoothExports(btSnap, emptyList(), listOf(btDev)).associateBy { it.id }
        assertTrue(btFormats.getValue("bt_markdown").buildContent().contains("AirPods \\| Pro"))
        assertEquals("11:22:33:44:55:66", btFormats.getValue("bt_macs").buildContent())

        val cell = CellTowerInfo("NR", "nr:810719102", 810719102L, 1234, 56, -91, "中国电信", "460", "11", true)
        val cellResult = CellScanResult(true, true, true, 1L, "中国电信", 1, 1, listOf(cell), null)
        val cellFormats = ToolExportFormatter.buildCellExports(cellResult).associateBy { it.id }
        assertEquals("nr:810719102:-91", cellFormats.getValue("cell_compact").buildContent())
        assertEquals("nr:810719102", cellFormats.getValue("cell_ids").buildContent())
        assertTrue(cellFormats.getValue("cell_csv").buildContent().contains("registered,NR,nr:810719102,-91"))

        val target = AppCheckTarget("1", "FlowGate", "info.loveyu.mfca.debug")
        val checkItem =
            AppCheckTargetResult(
                target, "healthy", "正常", true, "1.0", true, false, 1, 1, listOf("运行中"),
                null, null, null, null, null, null, null, null, null, 1L,
            )
        val ongoing = OngoingAppItem("info.loveyu.mfca.debug", "FlowGate", false, 1, 1, listOf("L2 I9"), 1L)
        val appRun = AppCheckRunResult(1L, true, true, listOf(checkItem), listOf(ongoing))
        val appFormats = ToolExportFormatter.buildAppCheckExports(appRun, listOf(ongoing)).associateBy { it.id }
        assertEquals("info.loveyu.mfca.debug", appFormats.getValue("app_packages").buildContent())
        assertTrue(appFormats.getValue("app_text").buildContent().contains("[正常] FlowGate"))

        // 单条点击复制菜单核心格式
        val wifiItemCopy = ToolItemCopyFormatter.buildWifiItemCopies(wifiItems.first()).associateBy { it.id }
        assertEquals("aa:bb:cc:dd:ee:01", wifiItemCopy.getValue("wifi_item_bssid").buildContent())
        assertEquals("Home, \"5G\"", wifiItemCopy.getValue("wifi_item_ssid").buildContent())
        val btItemCopy = ToolItemCopyFormatter.buildBluetoothItemCopies(btDev).associateBy { it.id }
        assertEquals("11:22:33:44:55:66", btItemCopy.getValue("bt_item_mac").buildContent())
        val cellItemCopy = ToolItemCopyFormatter.buildCellItemCopies(cell).associateBy { it.id }
        assertEquals("810719102", cellItemCopy.getValue("cell_item_ci").buildContent())
        val ongoingCopy = ToolItemCopyFormatter.buildOngoingAppCopies(ongoing).associateBy { it.id }
        assertEquals("info.loveyu.mfca.debug", ongoingCopy.getValue("ongoing_pkg").buildContent())
    }

    @Test
    fun bluetoothGenerationGuardAndCapacityLimit() {
        BluetoothScanTool.resetForTest(gen = 2L)
        assertFalse(
            BluetoothScanTool.recordDiscoveredEntry(
                gen = 1L,
                address = "00:00:00:00:00:01",
                name = "OldSession",
                type = "BLE",
                rssi = -60,
                bonded = false,
                incomingSource = "BLE_SCAN",
                nowMs = 100L,
                maxEntries = 2,
            ),
        )
        assertEquals(0, BluetoothScanTool.discoveredSizeForTest())

        assertTrue(
            BluetoothScanTool.recordDiscoveredEntry(
                gen = 2L,
                address = "00:00:00:00:00:02",
                name = null,
                type = "BLE",
                rssi = -70,
                bonded = false,
                incomingSource = "BLE_SCAN",
                nowMs = 100L,
                maxEntries = 2,
            ),
        )
        assertTrue(
            BluetoothScanTool.recordDiscoveredEntry(
                gen = 2L,
                address = "00:00:00:00:00:03",
                name = null,
                type = "BLE",
                rssi = -71,
                bonded = false,
                incomingSource = "BLE_SCAN",
                nowMs = 200L,
                maxEntries = 2,
            ),
        )
        // 达到上限后忽略未命名新设备，但允许具名设备淘汰最旧未命名设备
        assertFalse(
            BluetoothScanTool.recordDiscoveredEntry(
                gen = 2L,
                address = "00:00:00:00:00:04",
                name = null,
                type = "BLE",
                rssi = -50,
                bonded = false,
                incomingSource = "BLE_SCAN",
                nowMs = 300L,
                maxEntries = 2,
            ),
        )
        assertTrue(
            BluetoothScanTool.recordDiscoveredEntry(
                gen = 2L,
                address = "00:00:00:00:00:05",
                name = "NamedDevice",
                type = "BLE",
                rssi = -55,
                bonded = false,
                incomingSource = "BLE_SCAN",
                nowMs = 400L,
                maxEntries = 2,
            ),
        )
        assertEquals(2, BluetoothScanTool.discoveredSizeForTest())
        BluetoothScanTool.resetForTest(gen = 0L)
    }

    @Test
    fun appCheckStoreAtomicWriteAndFailureCleanup() {
        val dir = Files.createTempDirectory("app-check-test").toFile()
        try {
            val file = File(dir, "targets.json")
            val target = AppCheckTarget("id-1", "Demo", "com.example.demo")
            AppCheckTargetStore.writeTargetsAtomic(file, listOf(target))
            assertEquals(1, AppCheckTargetStore.readTargets(file).size)
            assertTrue(dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })

            val badDir = File(dir, "nonexistent/nested/targets.json")
            var threw = false
            try {
                AppCheckTargetStore.writeTargetsAtomic(badDir, listOf(target))
            } catch (_: IOException) {
                threw = true
            }
            assertTrue(threw)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun tcpProbeRespectsTotalBudget() {
        val (ok, latency, err) = AppRuntimeCheckTool.probeTcpWithBudget("127.0.0.1", 1, remainingBudgetMs = 0L)
        assertFalse(ok)
        assertNull(latency)
        assertTrue(err.orEmpty().contains("总超时预算"))
    }

    @Test
    fun fileProbeFallsBackToYesterdayFileAcrossMidnightWithinMaxAge() {
        val dir = Files.createTempDirectory("app-check-midnight").toFile()
        try {
            // 构造凌晨 00:05 的时间点，仅有前一天 23:55 更新过的文件
            val sdf = SimpleDateFormat("yyyyMMdd HH:mm:ss", Locale.US)
            val nowMs = sdf.parse("20261224 00:05:00")!!.time
            val yesterdayFile = File(dir, "20261223.gpx").apply {
                writeText("<gpx/>")
                setLastModified(nowMs - 10 * 60_000L)
            }
            val template = "${dir.absolutePath}/{yyyyMMdd}.gpx"

            val outcome =
                AppCheckProbes.probeFile(
                    template = template,
                    maxFileAgeSeconds = 3600L,
                    nowMs = nowMs,
                    storagePermissionGranted = true,
                )
            assertEquals(yesterdayFile.absolutePath, outcome.resolvedPath)
            assertEquals(true, outcome.exists)
            assertEquals(true, outcome.fresh)

            // 超过 maxFileAgeSeconds 后不再采信前一天过期文件，应正常报告当日文件不存在
            yesterdayFile.setLastModified(nowMs - 7200 * 1000L)
            val expiredOutcome =
                AppCheckProbes.probeFile(
                    template = template,
                    maxFileAgeSeconds = 3600L,
                    nowMs = nowMs,
                    storagePermissionGranted = true,
                )
            assertEquals(File(dir, "20261224.gpx").absolutePath, expiredOutcome.resolvedPath)
            assertEquals(false, expiredOutcome.exists)
            assertEquals(false, expiredOutcome.fresh)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun evaluateSeparatesInvalidTargetAndProbeIssuesFromStopped() {
        val uninstalled =
            AppCheckProbes.evaluate(
                hasPackage = true,
                installed = false,
                appEnabled = false,
                forceStopped = false,
                checkNotification = true,
                notifConnected = true,
                ongoingCount = 0,
                fileConfigured = false,
                fileExists = null,
                fileFresh = null,
                tcpConfigured = false,
                tcpReachable = null,
            )
        assertEquals("stopped", uninstalled.status)
        assertTrue(uninstalled.invalidTarget)
        assertNull(uninstalled.probeWarning)

        // 通知监听未连接属于自身探针问题，不应把目标误判为 stopped
        val listenerDisconnected =
            AppCheckProbes.evaluate(
                hasPackage = true,
                installed = true,
                appEnabled = true,
                forceStopped = false,
                checkNotification = true,
                notifConnected = false,
                ongoingCount = 0,
                fileConfigured = false,
                fileExists = null,
                fileFresh = null,
                tcpConfigured = false,
                tcpReachable = null,
            )
        assertEquals("warning", listenerDisconnected.status)
        assertFalse(listenerDisconnected.invalidTarget)
        assertEquals("通知监听未连接", listenerDisconnected.probeWarning)

        // 缺少所有文件权限时显式记录探针提示
        val storageMissing =
            AppCheckProbes.evaluate(
                hasPackage = true,
                installed = true,
                appEnabled = true,
                forceStopped = false,
                checkNotification = false,
                notifConnected = true,
                ongoingCount = 0,
                fileConfigured = true,
                fileExists = null,
                fileFresh = null,
                fileStorageMissing = true,
                tcpConfigured = false,
                tcpReachable = null,
            )
        assertEquals("warning", storageMissing.status)
        assertEquals("缺少所有文件访问权限", storageMissing.probeWarning)
    }

    @Test
    fun localAppCheckSchedulerNotifiesInvalidOnceAndDebouncesRuntimeErrors() {
        val invalidTarget = AppCheckTarget("st", "Syncthing-Fork", "com.example.st")
        val invalidResult =
            AppCheckTargetResult(
                invalidTarget, "stopped", "应用未安装", false, null, false, false, 0, 0, emptyList(),
                null, null, null, null, null, null, null, null, null, 1_000L, invalidTarget = true,
            )
        // 失效项首次检出立即通知，状态不变时不重复刷屏
        val (s1, d1) = LocalAppCheckScheduler.evaluateTransition(LocalTargetAlertState(), invalidResult, immediateAlert = false)
        assertEquals(LocalNotificationDirective.ALERT, d1)
        val (s2, d2) = LocalAppCheckScheduler.evaluateTransition(s1, invalidResult, immediateAlert = false)
        assertEquals(LocalNotificationDirective.NONE, d2)
        assertEquals(2, s2.consecutiveAbnormalCount)

        // 一般运行异常（文件超时）按阈值防抖：第 1 次不通知，第 2 次触发，恢复时触发 RECOVER
        val gpsTarget = AppCheckTarget("gps", "GPSLogger", "com.mendhak.gpslogger", checkNotification = false)
        val timeoutResult =
            AppCheckTargetResult(
                gpsTarget, "stopped", "文件更新超时", true, "137", true, false, 0, 0, emptyList(),
                "/sdcard/20261223.gpx", true, 100L, 1L, 4000L, false, null, null, null, 2_000L,
            )
        val healthyResult = timeoutResult.copy(status = "healthy", summary = "文件活跃", fileFresh = true)

        val (g1, gd1) = LocalAppCheckScheduler.evaluateTransition(LocalTargetAlertState(), timeoutResult, immediateAlert = false, failureThreshold = 2)
        assertEquals(LocalNotificationDirective.NONE, gd1)
        val (g2, gd2) = LocalAppCheckScheduler.evaluateTransition(g1, timeoutResult, immediateAlert = false, failureThreshold = 2)
        assertEquals(LocalNotificationDirective.ALERT, gd2)
        val (g3, gd3) = LocalAppCheckScheduler.evaluateTransition(g2, healthyResult, immediateAlert = false, failureThreshold = 2)
        assertEquals(LocalNotificationDirective.RECOVER, gd3)
        assertNull(g3.notifiedSignature)

        // 停服或代次切换后拒绝回写状态与复活通知
        assertTrue(LocalAppCheckScheduler.isGenerationActive(isRunningFlag = true, currentGen = 3L, expectedGen = 3L))
        assertFalse(LocalAppCheckScheduler.isGenerationActive(isRunningFlag = false, currentGen = 3L, expectedGen = 3L))
        assertFalse(LocalAppCheckScheduler.isGenerationActive(isRunningFlag = true, currentGen = 4L, expectedGen = 3L))
    }

    @Test
    fun notificationIdsStayIsolatedWithinDedicatedRanges() {
        val keys = listOf("a", "b", "app_monitor:in:gps", "polygenelubricants")
        keys.forEach { key ->
            val fallbackId = info.loveyu.mfca.ui.popup.PopupManager.fallbackNotifId(key)
            val directId = info.loveyu.mfca.ui.popup.PopupManager.directNotifId(key)
            assertTrue(fallbackId in 5000..5899)
            assertTrue(directId in 5900..6799)
        }
    }
}
