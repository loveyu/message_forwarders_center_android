import { debugRawFetch, debugRequest, DebugApiError } from "./client"
import type {
  SyncthingCompletionResponse,
  SyncthingConnectionsResponse,
  SyncthingControlMode,
  SyncthingDbStatus,
  SyncthingDeviceConfig,
  SyncthingDeviceStats,
  SyncthingDiskChangeEvent,
  SyncthingFolderConfig,
  SyncthingFolderStats,
  SyncthingOptionsConfig,
  SyncthingOverviewBundle,
  SyncthingPendingDevice,
  SyncthingPendingFolder,
  SyncthingPluginStatusData,
  SyncthingSystemError,
  SyncthingSystemStatus,
} from "./syncthingTypes"

const ST_PROXY_PREFIX = "/api/debug/syncthing-ui"
const OVERVIEW_CONCURRENCY = 4
const ST_DEFAULT_TIMEOUT_MS = 15_000

function isAbortError(err: unknown): boolean {
  return err instanceof DOMException && err.name === "AbortError"
}

/** 有界并发执行器：避免多目录/多设备轮询瞬间打满手机端 NanoHTTPD 32 线程池。 */
async function runWithConcurrency<T>(
  items: T[],
  limit: number,
  worker: (item: T) => Promise<void>,
  signal?: AbortSignal,
): Promise<void> {
  if (items.length === 0) return
  if (signal?.aborted) throw new DOMException("Aborted", "AbortError")
  let idx = 0
  const runners = Array.from({ length: Math.min(limit, items.length) }, async () => {
    while (idx < items.length) {
      if (signal?.aborted) throw new DOMException("Aborted", "AbortError")
      const current = items[idx++]
      await worker(current)
    }
  })
  await Promise.all(runners)
}

async function stRequest<T>(
  path: string,
  options: {
    method?: "GET" | "POST" | "PUT" | "PATCH" | "DELETE"
    body?: unknown
    signal?: AbortSignal
    timeoutMs?: number
  } = {},
): Promise<T> {
  const { method = "GET", body, signal, timeoutMs = ST_DEFAULT_TIMEOUT_MS } = options
  const headers: Record<string, string> = { Accept: "application/json" }
  let payload: string | undefined
  if (body !== undefined) {
    headers["Content-Type"] = "application/json; charset=utf-8"
    payload = JSON.stringify(body)
  }
  const ctrl = new AbortController()
  let timedOut = false
  const onOuterAbort = () => ctrl.abort()
  if (signal) {
    if (signal.aborted) {
      throw new DOMException("Aborted", "AbortError")
    }
    signal.addEventListener("abort", onOuterAbort, { once: true })
  }
  const timer =
    timeoutMs > 0
      ? window.setTimeout(() => {
          timedOut = true
          ctrl.abort()
        }, timeoutMs)
      : null
  try {
    const resp = await debugRawFetch(`${ST_PROXY_PREFIX}${path}`, {
      method,
      headers,
      body: payload,
      signal: ctrl.signal,
    })
    const text = await resp.text()
    if (!resp.ok) {
      throw new DebugApiError(text.trim() || `Syncthing API 错误 (HTTP ${resp.status})`, resp.status)
    }
    if (!text.trim()) return undefined as T
    try {
      return JSON.parse(text) as T
    } catch {
      throw new DebugApiError("Syncthing API 返回非 JSON 响应", resp.status)
    }
  } catch (err) {
    if (timedOut) {
      throw new DebugApiError(`Syncthing API 请求超时 (${timeoutMs}ms)`, 408)
    }
    throw err
  } finally {
    if (timer !== null) window.clearTimeout(timer)
    if (signal) signal.removeEventListener("abort", onOuterAbort)
  }
}

export const syncthingApi = {
  // ── FlowGate 插件与生命周期控制 ──────────────────────────────────────────

  getPluginStatus: (detail = false, signal?: AbortSignal) =>
    debugRequest<SyncthingPluginStatusData>("/api/debug/syncthing/status", {
      query: { detail },
      signal,
    }),

  runPluginAction: (action: string, extra?: Record<string, unknown>, timeoutMs = 45_000) =>
    debugRequest<SyncthingPluginStatusData>("/api/debug/syncthing/action", {
      method: "POST",
      body: { action, ...extra },
      timeoutMs,
    }),

  setControlMode: (mode: SyncthingControlMode) =>
    syncthingApi.runPluginAction("set_mode", { mode }),

  setProxyEnabled: (enabled: boolean) =>
    syncthingApi.runPluginAction("set_proxy", { enabled, debounced: false }),

  exportBackup: (params: { outputPath?: string; password?: string; includeIndexDb: boolean }) =>
    debugRequest<{ outputPath: string; sizeBytes: number; encrypted: boolean; includedIndexDb: boolean; fileCount: number }>(
      "/api/debug/syncthing/export",
      { method: "POST", body: params, timeoutMs: 120_000 },
    ),

  importBackup: (params: { sourcePath?: string; password?: string }) =>
    debugRequest<{ sourcePath: string; encrypted: boolean; restoredIndexDb: boolean; guiPort: number; backupDir: string | null }>(
      "/api/debug/syncthing/import",
      { method: "POST", body: params, timeoutMs: 120_000 },
    ),

  issueUiTicket: () =>
    debugRequest<{ ticket: string; expiresInSec: number; url: string }>("/api/debug/syncthing/ui-ticket", {
      method: "POST",
      body: {},
    }),

  // ── Syncthing v2 原生 REST API 管理 ──────────────────────────────────────

  async fetchOverview(signal?: AbortSignal): Promise<SyncthingOverviewBundle> {
    let systemStatus!: SyncthingSystemStatus
    let connections!: SyncthingConnectionsResponse
    let errorsResp: { errors?: SyncthingSystemError[] | null } = {}
    let folders: SyncthingFolderConfig[] = []
    let devices: SyncthingDeviceConfig[] = []
    let options!: SyncthingOptionsConfig
    let folderStats: Record<string, SyncthingFolderStats> = {}
    let deviceStats: Record<string, SyncthingDeviceStats> = {}
    let pendingDevMap: Record<string, { name?: string; address?: string; time?: string }> = {}
    let pendingFolderMap: Record<
      string,
      { offeredBy?: Record<string, { label?: string; time?: string; receiveEncrypted?: boolean }> }
    > = {}

    // 首波 10 个核心接口通过有界并发池（4 并发）拉取，避免瞬时挤压手机端 NanoHTTPD 32 线程池
    const phase1Tasks: Array<() => Promise<void>> = [
      async () => {
        systemStatus = await stRequest<SyncthingSystemStatus>("/rest/system/status", { signal })
      },
      async () => {
        connections = await stRequest<SyncthingConnectionsResponse>("/rest/system/connections", { signal })
      },
      async () => {
        errorsResp = await stRequest<{ errors?: SyncthingSystemError[] | null }>("/rest/system/error", { signal })
      },
      async () => {
        folders = await stRequest<SyncthingFolderConfig[]>("/rest/config/folders", { signal })
      },
      async () => {
        devices = await stRequest<SyncthingDeviceConfig[]>("/rest/config/devices", { signal })
      },
      async () => {
        options = await stRequest<SyncthingOptionsConfig>("/rest/config/options", { signal })
      },
      async () => {
        folderStats = await stRequest<Record<string, SyncthingFolderStats>>("/rest/stats/folder", { signal }).catch(
          (err): Record<string, SyncthingFolderStats> => {
            if (isAbortError(err)) throw err
            return {}
          },
        )
      },
      async () => {
        deviceStats = await stRequest<Record<string, SyncthingDeviceStats>>("/rest/stats/device", { signal }).catch(
          (err): Record<string, SyncthingDeviceStats> => {
            if (isAbortError(err)) throw err
            return {}
          },
        )
      },
      async () => {
        pendingDevMap = await stRequest<Record<string, { name?: string; address?: string; time?: string }>>(
          "/rest/cluster/pending/devices",
          { signal },
        ).catch((err): Record<string, { name?: string; address?: string; time?: string }> => {
          if (isAbortError(err)) throw err
          return {}
        })
      },
      async () => {
        pendingFolderMap = await stRequest<
          Record<string, { offeredBy?: Record<string, { label?: string; time?: string; receiveEncrypted?: boolean }> }>
        >("/rest/cluster/pending/folders", { signal }).catch((err) => {
          if (isAbortError(err)) throw err
          return {}
        })
      },
    ]
    await runWithConcurrency(phase1Tasks, OVERVIEW_CONCURRENCY, (task) => task(), signal)

    const myId = systemStatus.myID
    const localDeviceName = devices.find((d) => d.deviceID === myId)?.name ?? ""
    const devNameById = new Map(devices.map((d) => [d.deviceID, d.name || d.deviceID.slice(0, 7)]))

    const folderStatuses: Record<string, SyncthingDbStatus> = {}
    await runWithConcurrency(
      folders.filter((f) => !f.paused),
      OVERVIEW_CONCURRENCY,
      async (f) => {
        try {
          folderStatuses[f.id] = await stRequest<SyncthingDbStatus>(
            `/rest/db/status?folder=${encodeURIComponent(f.id)}`,
            { signal },
          )
        } catch (err) {
          if (err instanceof DOMException && err.name === "AbortError") throw err
          // 单个目录探活失败不阻塞整体视图
        }
      },
      signal,
    )

    const deviceCompletions: Record<string, SyncthingCompletionResponse> = {}
    await runWithConcurrency(
      devices.filter((d) => d.deviceID !== myId && !d.paused && connections.connections?.[d.deviceID]?.connected),
      OVERVIEW_CONCURRENCY,
      async (d) => {
        try {
          deviceCompletions[d.deviceID] = await stRequest<SyncthingCompletionResponse>(
            `/rest/db/completion?device=${encodeURIComponent(d.deviceID)}`,
            { signal },
          )
        } catch (err) {
          if (err instanceof DOMException && err.name === "AbortError") throw err
          // 忽略单个设备完成度失败
        }
      },
      signal,
    )

    const pendingDevices: SyncthingPendingDevice[] = Object.entries(pendingDevMap || {}).map(([deviceID, v]) => ({
      deviceID,
      name: v?.name ?? "",
      address: v?.address ?? "",
      time: v?.time ?? "",
    }))

    const pendingFolders: SyncthingPendingFolder[] = []
    for (const [folderID, entry] of Object.entries(pendingFolderMap || {})) {
      for (const [devID, offer] of Object.entries(entry?.offeredBy || {})) {
        pendingFolders.push({
          folderID,
          label: offer?.label || folderID,
          offeredByDeviceID: devID,
          offeredByDeviceName: devNameById.get(devID) ?? devID.slice(0, 7),
          time: offer?.time ?? "",
          receiveEncrypted: Boolean(offer?.receiveEncrypted),
        })
      }
    }

    return {
      systemStatus,
      connections,
      systemErrors: errorsResp?.errors ?? [],
      folders,
      folderStatuses,
      folderStats,
      devices,
      deviceStats,
      deviceCompletions,
      pendingDevices,
      pendingFolders,
      options,
      localDeviceName,
      fetchedAtMonoMs: performance.now(),
    }
  },

  fetchRecentChanges: async (limit = 100, signal?: AbortSignal): Promise<SyncthingDiskChangeEvent[]> => {
    const list = await stRequest<SyncthingDiskChangeEvent[]>(
      `/rest/events/disk?since=0&limit=${limit}&timeout=0`,
      { signal },
    )
    return Array.isArray(list) ? [...list].reverse() : []
  },

  upsertFolder: async (folder: SyncthingFolderConfig, isNew: boolean, myDeviceId: string) => {
    let effectiveMyId = myDeviceId.trim()
    if (!effectiveMyId) {
      const st = await stRequest<SyncthingSystemStatus>("/rest/system/status")
      effectiveMyId = st.myID?.trim() ?? ""
    }
    if (!effectiveMyId) {
      throw new Error("无法获取本机 Device ID，已中止保存目录以防配置损坏")
    }
    // 编辑已有目录时前置 GET 严格 Fail-Closed，严禁静默回退空对象覆盖高级配置
    const base = isNew
      ? await stRequest<SyncthingFolderConfig>("/rest/config/defaults/folder").catch(() => ({} as SyncthingFolderConfig))
      : await stRequest<SyncthingFolderConfig>(`/rest/config/folders/${encodeURIComponent(folder.id)}`)
    const mergedDevices = new Map<string, { deviceID: string; introducedBy?: string; encryptionPassword?: string }>()
    mergedDevices.set(effectiveMyId, { deviceID: effectiveMyId, introducedBy: "", encryptionPassword: "" })
    for (const d of folder.devices) {
      if (d.deviceID) mergedDevices.set(d.deviceID, { introducedBy: "", encryptionPassword: "", ...d })
    }
    const payload = { ...base, ...folder, devices: Array.from(mergedDevices.values()) }
    return stRequest<void>(`/rest/config/folders/${encodeURIComponent(folder.id)}`, { method: "PUT", body: payload })
  },

  deleteFolder: (folderId: string) =>
    stRequest<void>(`/rest/config/folders/${encodeURIComponent(folderId)}`, { method: "DELETE" }),

  setFolderPaused: (folderId: string, paused: boolean) =>
    stRequest<void>(`/rest/config/folders/${encodeURIComponent(folderId)}`, { method: "PATCH", body: { paused } }),

  scanFolder: (folderId?: string) =>
    stRequest<void>(folderId ? `/rest/db/scan?folder=${encodeURIComponent(folderId)}` : "/rest/db/scan", { method: "POST" }),

  revertFolder: (folderId: string) =>
    stRequest<void>(`/rest/db/revert?folder=${encodeURIComponent(folderId)}`, { method: "POST" }),

  overrideFolder: (folderId: string) =>
    stRequest<void>(`/rest/db/override?folder=${encodeURIComponent(folderId)}`, { method: "POST" }),

  getFolderIgnores: (folderId: string) =>
    stRequest<{ ignore?: string[] | null }>(`/rest/db/ignores?folder=${encodeURIComponent(folderId)}`),

  saveFolderIgnores: (folderId: string, ignore: string[]) =>
    stRequest<void>(`/rest/db/ignores?folder=${encodeURIComponent(folderId)}`, { method: "POST", body: { ignore } }),

  getFolderErrors: (folderId: string) =>
    stRequest<{ errors?: Array<{ path: string; error: string }> | null }>(`/rest/folder/errors?folder=${encodeURIComponent(folderId)}`),

  upsertDevice: async (device: SyncthingDeviceConfig, sharedFolderIds: string[] | null, isNew: boolean) => {
    // 编辑已有设备时前置 GET 严格 Fail-Closed，严禁静默回退空对象覆盖高级配置
    const base = isNew
      ? await stRequest<SyncthingDeviceConfig>("/rest/config/defaults/device").catch(() => ({} as SyncthingDeviceConfig))
      : await stRequest<SyncthingDeviceConfig>(`/rest/config/devices/${encodeURIComponent(device.deviceID)}`)
    await stRequest<void>(`/rest/config/devices/${encodeURIComponent(device.deviceID)}`, {
      method: "PUT",
      body: { ...base, ...device },
    })
    if (sharedFolderIds) {
      const targetSet = new Set(sharedFolderIds)
      const allFolders = await stRequest<SyncthingFolderConfig[]>("/rest/config/folders")
      await runWithConcurrency(allFolders, OVERVIEW_CONCURRENCY, async (f) => {
        const has = f.devices.some((d) => d.deviceID === device.deviceID)
        const want = targetSet.has(f.id)
        if (has === want) return
        const nextDevices = want
          ? [...f.devices, { deviceID: device.deviceID, introducedBy: "", encryptionPassword: "" }]
          : f.devices.filter((d) => d.deviceID !== device.deviceID)
        await stRequest<void>(`/rest/config/folders/${encodeURIComponent(f.id)}`, {
          method: "PATCH",
          body: { devices: nextDevices },
        })
      })
    }
  },

  deleteDevice: (deviceId: string) =>
    stRequest<void>(`/rest/config/devices/${encodeURIComponent(deviceId)}`, { method: "DELETE" }),

  setDevicePaused: (deviceId: string, paused: boolean) =>
    stRequest<void>(`/rest/config/devices/${encodeURIComponent(deviceId)}`, { method: "PATCH", body: { paused } }),

  setAllPaused: (paused: boolean) =>
    stRequest<void>(paused ? "/rest/system/pause" : "/rest/system/resume", { method: "POST" }),

  dismissPendingDevice: (deviceId: string) =>
    stRequest<void>(`/rest/cluster/pending/devices?device=${encodeURIComponent(deviceId)}`, { method: "DELETE" }),

  dismissPendingFolder: (folderId: string, deviceId: string) =>
    stRequest<void>(
      `/rest/cluster/pending/folders?folder=${encodeURIComponent(folderId)}&device=${encodeURIComponent(deviceId)}`,
      { method: "DELETE" },
    ),

  clearSystemErrors: () => stRequest<void>("/rest/system/error/clear", { method: "POST" }),

  saveOptions: async (options: Partial<SyncthingOptionsConfig>, localDeviceName: string, myDeviceId: string) => {
    await stRequest<void>("/rest/config/options", { method: "PATCH", body: options })
    if (myDeviceId && localDeviceName.trim()) {
      await stRequest<void>(`/rest/config/devices/${encodeURIComponent(myDeviceId)}`, {
        method: "PATCH",
        body: { name: localDeviceName.trim() },
      })
    }
  },
}
