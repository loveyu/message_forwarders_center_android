package info.loveyu.mfca.syncthing

import android.content.Context
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/**
 * Syncthing 全量管理 REST API 客户端（面向原生管理界面）：
 * 覆盖概览聚合、目录/设备 CRUD、忽略规则、待接受请求、最近磁盘变更、错误清理与核心选项修改。
 */
internal object SyncthingRestAdminClient {
    private const val DETAIL_BUDGET_MS = 4_000L

    private fun resolveConn(context: Context): Pair<Int, String> {
        val appCtx = context.applicationContext
        val port = SyncthingPluginManager.runningGuiPort(appCtx)
        val key = SyncthingConfigHelper.getOrCreateApiKey(appCtx)
        return port to key
    }

    // ── 仪表盘全量快照与最近变更 ───────────────────────────────────────────────

    fun fetchDashboardSnapshot(
        context: Context,
        previous: SyncthingDashboardSnapshot? = null,
    ): Result<SyncthingDashboardSnapshot> =
        runCatching {
            val (port, key) = resolveConn(context)
            fetchDashboardSnapshot(port, key, previous)
        }

    internal fun fetchDashboardSnapshot(
        guiPort: Int,
        apiKey: String,
        previous: SyncthingDashboardSnapshot? = null,
    ): SyncthingDashboardSnapshot {
        val nowMonoMs = System.nanoTime() / 1_000_000L
        val deltaMs = if (previous != null) (nowMonoMs - previous.fetchedAtMs).coerceAtLeast(0L) else 0L

        val sysStatus =
            SyncthingRestClient.getJsonObject(guiPort, apiKey, listOf("rest", "system", "status"))
                ?: throw IllegalStateException("无法连接本地 Syncthing REST API (127.0.0.1:$guiPort)")
        val connectionsObj = SyncthingRestClient.getJsonObject(guiPort, apiKey, listOf("rest", "system", "connections"))
        val errorsObj = SyncthingRestClient.getJsonObject(guiPort, apiKey, listOf("rest", "system", "error"))
        val foldersArr = SyncthingRestClient.getJsonArray(guiPort, apiKey, listOf("rest", "config", "folders")) ?: JSONArray()
        val devicesArr = SyncthingRestClient.getJsonArray(guiPort, apiKey, listOf("rest", "config", "devices")) ?: JSONArray()
        val optionsObj = SyncthingRestClient.getJsonObject(guiPort, apiKey, listOf("rest", "config", "options"))
        val folderStatsObj = SyncthingRestClient.getJsonObject(guiPort, apiKey, listOf("rest", "stats", "folder"))
        val deviceStatsObj = SyncthingRestClient.getJsonObject(guiPort, apiKey, listOf("rest", "stats", "device"))
        val pendingDevObj = SyncthingRestClient.getJsonObject(guiPort, apiKey, listOf("rest", "cluster", "pending", "devices"))
        val pendingFolderObj = SyncthingRestClient.getJsonObject(guiPort, apiKey, listOf("rest", "cluster", "pending", "folders"))

        val myId = sysStatus.optString("myID", "")
        val allDevices = SyncthingRestParsers.parseDeviceConfigs(devicesArr)
        val localDeviceName = allDevices.firstOrNull { it.deviceId == myId }?.name.orEmpty()
        val deviceNameMap = allDevices.associate { it.deviceId to it.name.ifBlank { it.deviceId.take(7) } }

        val folderConfigs = SyncthingRestParsers.parseFolderConfigs(foldersArr)
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DETAIL_BUDGET_MS)

        val folderDetails =
            folderConfigs.map { cfg ->
                val db =
                    if (!cfg.paused && System.nanoTime() < deadlineNs) {
                        SyncthingRestClient.getJsonObject(
                            guiPort,
                            apiKey,
                            listOf("rest", "db", "status"),
                            query = mapOf("folder" to cfg.id),
                            httpClient = SyncthingRestClient.pingClient,
                        )
                    } else {
                        null
                    }
                val st = folderStatsObj?.optJSONObject(cfg.id)
                val lastFile = st?.optJSONObject("lastFile")
                SyncthingFolderDetail(
                    config = cfg,
                    state = if (cfg.paused) "paused" else db?.optString("state", "unknown") ?: "unknown",
                    globalFiles = db?.optLong("globalFiles", 0L) ?: 0L,
                    globalDirectories = db?.optLong("globalDirectories", 0L) ?: 0L,
                    globalBytes = db?.optLong("globalBytes", 0L) ?: 0L,
                    localFiles = db?.optLong("localFiles", 0L) ?: 0L,
                    localDirectories = db?.optLong("localDirectories", 0L) ?: 0L,
                    localBytes = db?.optLong("localBytes", 0L) ?: 0L,
                    needFiles = db?.optLong("needFiles", 0L) ?: 0L,
                    needDirectories = db?.optLong("needDirectories", 0L) ?: 0L,
                    needDeletes = db?.optLong("needDeletes", 0L) ?: 0L,
                    needBytes = db?.optLong("needBytes", 0L) ?: 0L,
                    needTotalItems = db?.optLong("needTotalItems", 0L) ?: 0L,
                    inSyncBytes = db?.optLong("inSyncBytes", 0L) ?: 0L,
                    receiveOnlyTotalItems = db?.optLong("receiveOnlyTotalItems", 0L) ?: 0L,
                    receiveOnlyChangedBytes = db?.optLong("receiveOnlyChangedBytes", 0L) ?: 0L,
                    errors = db?.optInt("errors", 0) ?: 0,
                    pullErrors = db?.optInt("pullErrors", 0) ?: 0,
                    error = SyncthingFormatHelper.optStringSafe(db, "error"),
                    invalid = SyncthingFormatHelper.optStringSafe(db, "invalid"),
                    watchError = SyncthingFormatHelper.optStringSafe(db, "watchError"),
                    ignorePatterns = db?.optBoolean("ignorePatterns", false) ?: false,
                    lastScan = SyncthingFormatHelper.optStringSafe(st, "lastScan"),
                    lastFileAt = SyncthingFormatHelper.optStringSafe(lastFile, "at"),
                    lastFileName = SyncthingFormatHelper.optStringSafe(lastFile, "filename"),
                    lastFileDeleted = lastFile?.optBoolean("deleted", false) ?: false,
                )
            }

        val prevDevicesById = previous?.devices?.associateBy { it.config.deviceId }.orEmpty()
        val connsMap = connectionsObj?.optJSONObject("connections")
        val remoteDevices =
            allDevices
                .filter { it.deviceId != myId }
                .map { cfg ->
                    val conn = connsMap?.optJSONObject(cfg.deviceId)
                    val connected = conn?.optBoolean("connected", false) ?: false
                    val inBytes = conn?.optLong("inBytesTotal", 0L) ?: 0L
                    val outBytes = conn?.optLong("outBytesTotal", 0L) ?: 0L
                    val prev = prevDevicesById[cfg.deviceId]
                    val inBps = if (prev != null) SyncthingFormatHelper.computeRateBps(prev.inBytesTotal, inBytes, deltaMs) else 0L
                    val outBps = if (prev != null) SyncthingFormatHelper.computeRateBps(prev.outBytesTotal, outBytes, deltaMs) else 0L

                    val comp =
                        if (connected && !cfg.paused && System.nanoTime() < deadlineNs) {
                            SyncthingRestClient.getJsonObject(
                                guiPort,
                                apiKey,
                                listOf("rest", "db", "completion"),
                                query = mapOf("device" to cfg.deviceId),
                                httpClient = SyncthingRestClient.pingClient,
                            )
                        } else {
                            null
                        }
                    val devStat = deviceStatsObj?.optJSONObject(cfg.deviceId)
                    val sharedIds = folderConfigs.filter { f -> f.devices.any { it.deviceId == cfg.deviceId } }.map { it.id }

                    SyncthingDeviceDetail(
                        config = cfg,
                        connected = connected,
                        paused = cfg.paused || (conn?.optBoolean("paused", false) ?: false),
                        address = SyncthingFormatHelper.optStringSafe(conn, "address"),
                        connectionType = SyncthingFormatHelper.optStringSafe(conn, "type"),
                        isLocal = conn?.optBoolean("isLocal", false) ?: false,
                        clientVersion = SyncthingFormatHelper.optStringSafe(conn, "clientVersion"),
                        inBytesTotal = inBytes,
                        outBytesTotal = outBytes,
                        inBps = inBps,
                        outBps = outBps,
                        completionPercent = comp?.optDouble("completion", 100.0)?.toInt()?.coerceIn(0, 100) ?: 100,
                        needItems = comp?.optLong("needItems", 0L) ?: 0L,
                        needBytes = comp?.optLong("needBytes", 0L) ?: 0L,
                        lastSeen = SyncthingFormatHelper.optStringSafe(devStat, "lastSeen"),
                        sharedFolderIds = sharedIds,
                    )
                }
                .sortedWith(compareByDescending<SyncthingDeviceDetail> { it.connected }.thenBy { it.displayName.lowercase() })

        val totalObj = connectionsObj?.optJSONObject("total")
        val totalIn = totalObj?.optLong("inBytesTotal", 0L) ?: 0L
        val totalOut = totalObj?.optLong("outBytesTotal", 0L) ?: 0L
        val totalInBps =
            if (previous != null) SyncthingFormatHelper.computeRateBps(previous.overview.totalInBytes, totalIn, deltaMs) else 0L
        val totalOutBps =
            if (previous != null) SyncthingFormatHelper.computeRateBps(previous.overview.totalOutBytes, totalOut, deltaMs) else 0L

        val (discOk, discTotal) = SyncthingRestParsers.countHealthyEntries(sysStatus.optJSONObject("discoveryStatus"))
        val (listenOk, listenTotal) = SyncthingRestParsers.countHealthyEntries(sysStatus.optJSONObject("connectionServiceStatus"))

        val overview =
            SyncthingSystemOverview(
                myId = myId,
                localDeviceName = localDeviceName,
                uptimeSec = sysStatus.optLong("uptime", 0L),
                allocBytes = sysStatus.optLong("alloc", 0L),
                sysBytes = sysStatus.optLong("sys", 0L),
                goroutines = sysStatus.optInt("goroutines", 0),
                discoveryEnabled = sysStatus.optBoolean("discoveryEnabled", true),
                discoveryOk = discOk,
                discoveryTotal = discTotal,
                listenersOk = listenOk,
                listenersTotal = listenTotal,
                totalInBytes = totalIn,
                totalOutBytes = totalOut,
                totalInBps = totalInBps,
                totalOutBps = totalOutBps,
                tildePath = SyncthingFormatHelper.optStringSafe(sysStatus, "tilde", "/storage/emulated/0"),
            )

        return SyncthingDashboardSnapshot(
            overview = overview,
            folders = folderDetails,
            devices = remoteDevices,
            pendingDevices = SyncthingRestParsers.parsePendingDevices(pendingDevObj),
            pendingFolders = SyncthingRestParsers.parsePendingFolders(pendingFolderObj, deviceNameMap),
            systemErrors = SyncthingRestParsers.parseSystemErrors(errorsObj),
            options = SyncthingRestParsers.parseOptions(optionsObj, localDeviceName),
            fetchedAtMs = nowMonoMs,
        )
    }

    fun fetchRecentChanges(context: Context, limit: Int = 100): Result<List<SyncthingDiskChange>> =
        runCatching {
            val (port, key) = resolveConn(context)
            val arr =
                SyncthingRestClient.getJsonArray(
                    port,
                    key,
                    listOf("rest", "events", "disk"),
                    query = mapOf("since" to "0", "limit" to limit.toString(), "timeout" to "0"),
                ) ?: return@runCatching emptyList()
            val list = ArrayList<SyncthingDiskChange>(arr.length())
            for (i in 0 until arr.length()) {
                val ev = arr.optJSONObject(i) ?: continue
                val data = ev.optJSONObject("data") ?: continue
                val folderId = data.optString("folderID", data.optString("folder", ""))
                list.add(
                    SyncthingDiskChange(
                        id = ev.optLong("id", i.toLong()),
                        time = ev.optString("time", ""),
                        eventType = ev.optString("type", ""),
                        action = data.optString("action", ""),
                        folderId = folderId,
                        folderLabel = data.optString("label", "").ifBlank { folderId },
                        path = data.optString("path", ""),
                        itemType = data.optString("type", "file"),
                        modifiedBy = data.optString("modifiedBy", ""),
                    ),
                )
            }
            list.reversed()
        }

    // ── 目录管理写操作 ────────────────────────────────────────────────────────

    fun upsertFolder(context: Context, folder: SyncthingFolderConfig, isNew: Boolean, myDeviceId: String): Result<Unit> =
        runCatching {
            require(folder.id.isNotBlank()) { "目录 ID 不能为空" }
            require(folder.path.isNotBlank()) { "目录路径不能为空" }
            val (port, key) = resolveConn(context)
            val effectiveMyId = myDeviceId.trim().ifEmpty { SyncthingRestClient.fetchDeviceId(port, key).orEmpty() }
            require(effectiveMyId.isNotBlank()) { "无法获取本机 Device ID，已中止保存目录以防配置损坏" }
            val base =
                if (isNew) {
                    SyncthingRestClient.getJsonObject(port, key, listOf("rest", "config", "defaults", "folder")) ?: JSONObject()
                } else {
                    SyncthingRestClient.getJsonObject(port, key, listOf("rest", "config", "folders", folder.id))
                        ?: throw IllegalStateException("读取现有目录配置失败，已中止保存以防覆盖高级设置")
                }
            val merged = SyncthingRestParsers.mergeFolderJson(base, folder, effectiveMyId)
            SyncthingRestClient.request(port, key, "PUT", listOf("rest", "config", "folders", folder.id), bodyJson = merged.toString())
                .getOrThrow()
        }

    fun deleteFolder(context: Context, folderId: String): Result<Unit> =
        runCatching {
            val (port, key) = resolveConn(context)
            SyncthingRestClient.request(port, key, "DELETE", listOf("rest", "config", "folders", folderId)).getOrThrow()
        }

    fun setFolderPaused(context: Context, folderId: String, paused: Boolean): Result<Unit> =
        runCatching {
            val (port, key) = resolveConn(context)
            val body = JSONObject().put("paused", paused).toString()
            SyncthingRestClient.request(port, key, "PATCH", listOf("rest", "config", "folders", folderId), bodyJson = body).getOrThrow()
        }

    fun scanFolder(context: Context, folderId: String? = null): Result<Unit> =
        runCatching {
            val (port, key) = resolveConn(context)
            val query = if (folderId.isNullOrBlank()) emptyMap() else mapOf("folder" to folderId)
            SyncthingRestClient.request(port, key, "POST", listOf("rest", "db", "scan"), query = query, bodyJson = "").getOrThrow()
        }

    fun revertFolder(context: Context, folderId: String): Result<Unit> =
        runCatching {
            val (port, key) = resolveConn(context)
            SyncthingRestClient.request(port, key, "POST", listOf("rest", "db", "revert"), query = mapOf("folder" to folderId), bodyJson = "")
                .getOrThrow()
        }

    fun overrideFolder(context: Context, folderId: String): Result<Unit> =
        runCatching {
            val (port, key) = resolveConn(context)
            SyncthingRestClient.request(port, key, "POST", listOf("rest", "db", "override"), query = mapOf("folder" to folderId), bodyJson = "")
                .getOrThrow()
        }

    fun fetchFolderIgnores(context: Context, folderId: String): Result<List<String>> =
        runCatching {
            val (port, key) = resolveConn(context)
            val obj =
                SyncthingRestClient.getJsonObject(port, key, listOf("rest", "db", "ignores"), query = mapOf("folder" to folderId))
                    ?: throw IllegalStateException("读取目录忽略规则失败，请稍后重试")
            val arr = obj.optJSONArray("ignore") ?: return@runCatching emptyList()
            List(arr.length()) { arr.optString(it, "") }
        }

    fun saveFolderIgnores(context: Context, folderId: String, lines: List<String>): Result<Unit> =
        runCatching {
            val (port, key) = resolveConn(context)
            val body = JSONObject().put("ignore", JSONArray(lines)).toString()
            SyncthingRestClient.request(port, key, "POST", listOf("rest", "db", "ignores"), query = mapOf("folder" to folderId), bodyJson = body)
                .getOrThrow()
        }

    fun fetchFolderErrors(context: Context, folderId: String): Result<List<SyncthingFolderErrorItem>> =
        runCatching {
            val (port, key) = resolveConn(context)
            val obj =
                SyncthingRestClient.getJsonObject(port, key, listOf("rest", "folder", "errors"), query = mapOf("folder" to folderId))
                    ?: return@runCatching emptyList()
            val arr = obj.optJSONArray("errors") ?: return@runCatching emptyList()
            List(arr.length()) { idx ->
                val item = arr.optJSONObject(idx)
                SyncthingFolderErrorItem(
                    path = item?.optString("path", "").orEmpty(),
                    error = item?.optString("error", "").orEmpty(),
                )
            }
        }

    // ── 设备、待接受请求与系统选项写操作 ────────────────────────────────────────

    fun upsertDevice(context: Context, device: SyncthingDeviceConfig, sharedFolderIds: Set<String>?, isNew: Boolean): Result<Unit> =
        runCatching {
            val normalizedId = SyncthingFormatHelper.normalizeDeviceId(device.deviceId)
            require(SyncthingFormatHelper.isLikelyValidDeviceId(normalizedId)) { "Device ID 格式无效，请检查后重试" }
            val (port, key) = resolveConn(context)
            val base =
                if (isNew) {
                    SyncthingRestClient.getJsonObject(port, key, listOf("rest", "config", "defaults", "device")) ?: JSONObject()
                } else {
                    SyncthingRestClient.getJsonObject(port, key, listOf("rest", "config", "devices", normalizedId))
                        ?: throw IllegalStateException("读取现有设备配置失败，已中止保存以防覆盖高级设置")
                }
            val merged = SyncthingRestParsers.mergeDeviceJson(base, device.copy(deviceId = normalizedId))
            SyncthingRestClient.request(port, key, "PUT", listOf("rest", "config", "devices", normalizedId), bodyJson = merged.toString())
                .getOrThrow()
            if (sharedFolderIds != null) {
                syncDeviceFolderShares(port, key, normalizedId, sharedFolderIds)
            }
        }

    fun deleteDevice(context: Context, deviceId: String): Result<Unit> =
        runCatching {
            val (port, key) = resolveConn(context)
            SyncthingRestClient.request(port, key, "DELETE", listOf("rest", "config", "devices", deviceId)).getOrThrow()
        }

    fun setDevicePaused(context: Context, deviceId: String, paused: Boolean): Result<Unit> =
        runCatching {
            val (port, key) = resolveConn(context)
            val body = JSONObject().put("paused", paused).toString()
            SyncthingRestClient.request(port, key, "PATCH", listOf("rest", "config", "devices", deviceId), bodyJson = body).getOrThrow()
        }

    fun setAllPaused(context: Context, paused: Boolean): Result<Unit> =
        runCatching {
            val (port, key) = resolveConn(context)
            check(SyncthingRestClient.setPausedAll(port, key, paused)) { "执行全局${if (paused) "暂停" else "恢复"}失败" }
        }

    fun dismissPendingDevice(context: Context, deviceId: String): Result<Unit> =
        runCatching {
            val (port, key) = resolveConn(context)
            SyncthingRestClient.request(port, key, "DELETE", listOf("rest", "cluster", "pending", "devices"), query = mapOf("device" to deviceId))
                .getOrThrow()
        }

    fun dismissPendingFolder(context: Context, folderId: String, deviceId: String): Result<Unit> =
        runCatching {
            val (port, key) = resolveConn(context)
            SyncthingRestClient.request(
                port,
                key,
                "DELETE",
                listOf("rest", "cluster", "pending", "folders"),
                query = mapOf("folder" to folderId, "device" to deviceId),
            ).getOrThrow()
        }

    fun clearSystemErrors(context: Context): Result<Unit> =
        runCatching {
            val (port, key) = resolveConn(context)
            SyncthingRestClient.request(port, key, "POST", listOf("rest", "system", "error", "clear"), bodyJson = "").getOrThrow()
        }

    fun saveOptions(context: Context, options: SyncthingOptionsConfig, myDeviceId: String): Result<Unit> =
        runCatching {
            val (port, key) = resolveConn(context)
            val patch =
                JSONObject().apply {
                    put("globalAnnounceEnabled", options.globalAnnounceEnabled)
                    put("localAnnounceEnabled", options.localAnnounceEnabled)
                    put("relaysEnabled", options.relaysEnabled)
                    put("natEnabled", options.natEnabled)
                    put("maxSendKbps", options.maxSendKbps.coerceAtLeast(0))
                    put("maxRecvKbps", options.maxRecvKbps.coerceAtLeast(0))
                    put("limitBandwidthInLan", options.limitBandwidthInLan)
                    put("listenAddresses", JSONArray(options.listenAddresses.ifEmpty { listOf("default") }))
                    put("globalAnnounceServers", JSONArray(options.globalAnnounceServers.ifEmpty { listOf("default") }))
                    put("reconnectionIntervalS", options.reconnectionIntervalS.coerceAtLeast(5))
                    put("keepTemporariesH", options.keepTemporariesH.coerceAtLeast(0))
                }
            SyncthingRestClient.request(port, key, "PATCH", listOf("rest", "config", "options"), bodyJson = patch.toString()).getOrThrow()
            if (myDeviceId.isNotBlank() && options.localDeviceName.isNotBlank()) {
                val namePatch = JSONObject().put("name", options.localDeviceName.trim()).toString()
                SyncthingRestClient.request(port, key, "PATCH", listOf("rest", "config", "devices", myDeviceId), bodyJson = namePatch)
                    .getOrThrow()
            }
        }

    private fun syncDeviceFolderShares(guiPort: Int, apiKey: String, deviceId: String, targetFolderIds: Set<String>) {
        val foldersArr =
            SyncthingRestClient.getJsonArray(guiPort, apiKey, listOf("rest", "config", "folders"))
                ?: throw IllegalStateException("读取目录列表失败，共享目录变更未同步")
        for (i in 0 until foldersArr.length()) {
            val f = foldersArr.optJSONObject(i) ?: continue
            val folderId = f.optString("id").takeIf { it.isNotBlank() } ?: continue
            val devicesArr = f.optJSONArray("devices") ?: JSONArray()
            var hasDevice = false
            val updated = JSONArray()
            for (j in 0 until devicesArr.length()) {
                val d = devicesArr.optJSONObject(j) ?: continue
                if (d.optString("deviceID") == deviceId) {
                    hasDevice = true
                    if (folderId in targetFolderIds) updated.put(d)
                } else {
                    updated.put(d)
                }
            }
            val shouldHave = folderId in targetFolderIds
            if (shouldHave && !hasDevice) {
                updated.put(JSONObject().put("deviceID", deviceId).put("introducedBy", "").put("encryptionPassword", ""))
            }
            if (shouldHave != hasDevice) {
                val patch = JSONObject().put("devices", updated).toString()
                SyncthingRestClient.request(guiPort, apiKey, "PATCH", listOf("rest", "config", "folders", folderId), bodyJson = patch)
                    .getOrThrow()
            }
        }
    }
}
