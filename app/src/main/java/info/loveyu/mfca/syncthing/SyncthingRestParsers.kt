package info.loveyu.mfca.syncthing

import org.json.JSONArray
import org.json.JSONObject

/** Syncthing REST API JSON 序列化与反序列化纯逻辑（无 Android 依赖，便于单元测试）。 */
internal object SyncthingRestParsers {
    fun mergeFolderJson(base: JSONObject, folder: SyncthingFolderConfig, myDeviceId: String): JSONObject {
        val out = JSONObject(base.toString())
        out.put("id", folder.id.trim())
        out.put("label", folder.label.trim())
        out.put("path", folder.path.trim())
        out.put("type", folder.type)
        out.put("paused", folder.paused)
        out.put("ignorePerms", folder.ignorePerms)
        out.put("ignoreDelete", folder.ignoreDelete)
        out.put("rescanIntervalS", folder.rescanIntervalS.coerceAtLeast(0))
        out.put("fsWatcherEnabled", folder.fsWatcherEnabled)
        out.put("fsWatcherDelayS", folder.fsWatcherDelayS.coerceAtLeast(1))
        out.put("order", folder.order)
        out.put(
            "minDiskFree",
            JSONObject()
                .put("value", folder.minDiskFreeValue.coerceAtLeast(0.0))
                .put("unit", folder.minDiskFreeUnit.ifBlank { "%" }),
        )
        val verObj = out.optJSONObject("versioning")?.let { JSONObject(it.toString()) } ?: JSONObject()
        verObj.put("type", folder.versioningType)
        val paramsObj = JSONObject()
        folder.versioningParams.forEach { (k, v) -> if (v.isNotBlank()) paramsObj.put(k, v) }
        verObj.put("params", paramsObj)
        out.put("versioning", verObj)

        val devList = LinkedHashMap<String, SyncthingFolderDeviceRef>()
        if (myDeviceId.isNotBlank()) {
            devList[myDeviceId] = SyncthingFolderDeviceRef(myDeviceId)
        }
        folder.devices.forEach { ref ->
            if (ref.deviceId.isNotBlank()) devList[ref.deviceId] = ref
        }
        val devArr = JSONArray()
        devList.values.forEach { ref ->
            devArr.put(
                JSONObject()
                    .put("deviceID", ref.deviceId)
                    .put("introducedBy", ref.introducedBy)
                    .put("encryptionPassword", ref.encryptionPassword),
            )
        }
        out.put("devices", devArr)
        return out
    }

    fun mergeDeviceJson(base: JSONObject, device: SyncthingDeviceConfig): JSONObject {
        val out = JSONObject(base.toString())
        out.put("deviceID", device.deviceId)
        out.put("name", device.name.trim())
        out.put("addresses", JSONArray(device.addresses.ifEmpty { listOf("dynamic") }))
        out.put("compression", device.compression)
        out.put("introducer", device.introducer)
        out.put("skipIntroductionRemovals", device.skipIntroductionRemovals)
        out.put("autoAcceptFolders", device.autoAcceptFolders)
        out.put("paused", device.paused)
        out.put("untrusted", device.untrusted)
        out.put("maxSendKbps", device.maxSendKbps.coerceAtLeast(0))
        out.put("maxRecvKbps", device.maxRecvKbps.coerceAtLeast(0))
        return out
    }

    fun parseFolderConfigs(arr: JSONArray): List<SyncthingFolderConfig> =
        buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val f = arr.optJSONObject(i) ?: continue
                val id = f.optString("id").takeIf { it.isNotBlank() } ?: continue
                val minDisk = f.optJSONObject("minDiskFree")
                val ver = f.optJSONObject("versioning")
                val verParams = linkedMapOf<String, String>()
                ver?.optJSONObject("params")?.let { p ->
                    val ks = p.keys()
                    while (ks.hasNext()) {
                        val k = ks.next()
                        verParams[k] = p.optString(k, "")
                    }
                }
                val devs = mutableListOf<SyncthingFolderDeviceRef>()
                val dArr = f.optJSONArray("devices")
                if (dArr != null) {
                    for (j in 0 until dArr.length()) {
                        val d = dArr.optJSONObject(j) ?: continue
                        val dId = d.optString("deviceID").takeIf { it.isNotBlank() } ?: continue
                        devs.add(
                            SyncthingFolderDeviceRef(
                                deviceId = dId,
                                encryptionPassword = d.optString("encryptionPassword", ""),
                                introducedBy = d.optString("introducedBy", ""),
                            ),
                        )
                    }
                }
                add(
                    SyncthingFolderConfig(
                        id = id,
                        label = f.optString("label", ""),
                        path = f.optString("path", ""),
                        type = f.optString("type", "sendreceive"),
                        paused = f.optBoolean("paused", false),
                        ignorePerms = f.optBoolean("ignorePerms", true),
                        ignoreDelete = f.optBoolean("ignoreDelete", false),
                        rescanIntervalS = f.optInt("rescanIntervalS", 3600),
                        fsWatcherEnabled = f.optBoolean("fsWatcherEnabled", true),
                        fsWatcherDelayS = f.optInt("fsWatcherDelayS", 10),
                        order = f.optString("order", "random"),
                        minDiskFreeValue = minDisk?.optDouble("value", 1.0) ?: 1.0,
                        minDiskFreeUnit = minDisk?.optString("unit", "%") ?: "%",
                        versioningType = ver?.optString("type", "") ?: "",
                        versioningParams = verParams,
                        devices = devs,
                    ),
                )
            }
        }

    fun parseDeviceConfigs(arr: JSONArray): List<SyncthingDeviceConfig> =
        buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val d = arr.optJSONObject(i) ?: continue
                val id = d.optString("deviceID").takeIf { it.isNotBlank() } ?: continue
                val addrs = mutableListOf<String>()
                val aArr = d.optJSONArray("addresses")
                if (aArr != null) {
                    for (j in 0 until aArr.length()) {
                        aArr.optString(j).takeIf { it.isNotBlank() }?.let { addrs.add(it) }
                    }
                }
                add(
                    SyncthingDeviceConfig(
                        deviceId = id,
                        name = d.optString("name", ""),
                        addresses = addrs.ifEmpty { listOf("dynamic") },
                        compression = d.optString("compression", "metadata"),
                        introducer = d.optBoolean("introducer", false),
                        skipIntroductionRemovals = d.optBoolean("skipIntroductionRemovals", false),
                        autoAcceptFolders = d.optBoolean("autoAcceptFolders", false),
                        paused = d.optBoolean("paused", false),
                        untrusted = d.optBoolean("untrusted", false),
                        maxSendKbps = d.optInt("maxSendKbps", 0),
                        maxRecvKbps = d.optInt("maxRecvKbps", 0),
                    ),
                )
            }
        }

    fun parsePendingDevices(obj: JSONObject?): List<SyncthingPendingDevice> {
        if (obj == null) return emptyList()
        return buildList {
            val keys = obj.keys()
            while (keys.hasNext()) {
                val id = keys.next()
                val v = obj.optJSONObject(id) ?: continue
                add(
                    SyncthingPendingDevice(
                        deviceId = id,
                        name = v.optString("name", ""),
                        address = v.optString("address", ""),
                        time = v.optString("time", ""),
                    ),
                )
            }
        }
    }

    fun parsePendingFolders(obj: JSONObject?, deviceNames: Map<String, String>): List<SyncthingPendingFolder> {
        if (obj == null) return emptyList()
        return buildList {
            val fKeys = obj.keys()
            while (fKeys.hasNext()) {
                val folderId = fKeys.next()
                val folderObj = obj.optJSONObject(folderId) ?: continue
                val offeredBy = folderObj.optJSONObject("offeredBy") ?: continue
                val dKeys = offeredBy.keys()
                while (dKeys.hasNext()) {
                    val devId = dKeys.next()
                    val offer = offeredBy.optJSONObject(devId) ?: continue
                    add(
                        SyncthingPendingFolder(
                            folderId = folderId,
                            label = offer.optString("label", "").ifBlank { folderId },
                            offeredByDeviceId = devId,
                            offeredByDeviceName = deviceNames[devId] ?: devId.take(7),
                            time = offer.optString("time", ""),
                            receiveEncrypted = offer.optBoolean("receiveEncrypted", false),
                        ),
                    )
                }
            }
        }
    }

    fun parseSystemErrors(obj: JSONObject?): List<SyncthingSystemError> {
        val arr = obj?.optJSONArray("errors") ?: return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val msg = item.optString("message", "").trim()
                if (msg.isNotEmpty()) {
                    add(SyncthingSystemError(whenTime = item.optString("when", ""), message = msg))
                }
            }
        }
    }

    fun parseOptions(obj: JSONObject?, localDeviceName: String): SyncthingOptionsConfig {
        if (obj == null) return SyncthingOptionsConfig(localDeviceName = localDeviceName)
        fun readStrList(key: String, fallback: List<String>): List<String> {
            val arr = obj.optJSONArray(key) ?: return fallback
            return List(arr.length()) { arr.optString(it, "") }.filter { it.isNotBlank() }.ifEmpty { fallback }
        }
        return SyncthingOptionsConfig(
            localDeviceName = localDeviceName,
            globalAnnounceEnabled = obj.optBoolean("globalAnnounceEnabled", true),
            localAnnounceEnabled = obj.optBoolean("localAnnounceEnabled", true),
            relaysEnabled = obj.optBoolean("relaysEnabled", true),
            natEnabled = obj.optBoolean("natEnabled", true),
            maxSendKbps = obj.optInt("maxSendKbps", 0),
            maxRecvKbps = obj.optInt("maxRecvKbps", 0),
            limitBandwidthInLan = obj.optBoolean("limitBandwidthInLan", false),
            listenAddresses = readStrList("listenAddresses", listOf("default")),
            globalAnnounceServers = readStrList("globalAnnounceServers", listOf("default")),
            reconnectionIntervalS = obj.optInt("reconnectionIntervalS", 60),
            keepTemporariesH = obj.optInt("keepTemporariesH", 24),
        )
    }

    fun countHealthyEntries(obj: JSONObject?): Pair<Int, Int> {
        if (obj == null) return 0 to 0
        var ok = 0
        var total = 0
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optJSONObject(k) ?: continue
            total++
            if (v.isNull("error") || v.optString("error", "").isBlank()) ok++
        }
        return ok to total
    }
}
