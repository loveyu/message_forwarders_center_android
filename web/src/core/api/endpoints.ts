import type {
  M2mCandidateConfigData,
  M2mConnectionsData,
  M2mDnsQueryData,
  M2mProvidersData,
  M2mProxiesData,
} from "./m2mRuntimeTypes"
import type {
  ShellRuntimeType,
  TerminalEnvData,
  TerminalExecResultData,
  TerminalOutputData,
  TerminalSessionInfo,
  TerminalSessionsListData,
} from "./terminalTypes"
import { debugRequest } from "./client"
import type {
  AppCheckRunData,
  AppCheckTarget,
  AppCheckTargetsListData,
  AppMonitorsData,
  BluetoothScanData,
  BluetoothScanMode,
  CellScanData,
  InstalledAppsData,
  WifiScanData,
} from "./toolsTypes"
import type {
  BackupsData,
  CapturedNotificationStatus,
  CapturedNotificationsData,
  ComponentsData,
  ConfigApplyData,
  ConfigGetData,
  ConfigValidationData,
  DebugStatusData,
  InjectTraceData,
  LogFileContentData,
  LogFilesListData,
  LogsData,
  M2mData,
  M2mLogSource,
  M2mLogsData,
  NetworkData,
  NotificationDeleteResult,
  NotificationTimeRange,
  NotifyHistoryData,
  PluginConfigContentData,
  PluginConfigRefreshData,
  PluginsData,
  RuleTraceDetail,
  RuleTracesData,
  ScreenshotData,
  ScreenshotSize,
  ScriptDetailData,
  ScriptRefreshData,
  ScriptRuleItem,
  ScriptRunData,
  ScriptsListData,
  ScriptValidateData,
  SettingsSnapshot,
  TraceDeleteResult,
  WifiStatusData,
} from "./types"

type SignalOpt = { signal?: AbortSignal }

export type ConfigDownloadData =
  | (ConfigApplyData & { applied?: true; yaml?: string })
  | {
      downloaded: boolean
      url: string
      insecure: boolean
      length: number
      persisted: boolean
      applied: false
      backupFile?: string
      validation: ConfigValidationData
      yaml: string
      elapsedMs?: number
    }

export type ConfigRestoreData =
  | (ConfigApplyData & { applied?: true; yaml?: string })
  | {
      fileName: string
      restored: boolean
      persisted: boolean
      applied: false
      yaml: string
      elapsedMs?: number
    }

export const debugApi = {
  getStatus: (tokenOverride?: string, opt?: SignalOpt) =>
    debugRequest<DebugStatusData>("/api/debug/status", { tokenOverride, signal: opt?.signal }),

  getComponents: (
    params?: {
      summary?: boolean
      type?: string
      enabled?: boolean
      running?: boolean
      hasError?: boolean
      q?: string
    },
    opt?: SignalOpt,
  ) => debugRequest<ComponentsData>("/api/debug/components", { query: params, signal: opt?.signal }),

  getNetwork: (params?: { refresh?: boolean; when?: string; deny?: string }, opt?: SignalOpt) =>
    debugRequest<NetworkData>("/api/debug/network", { query: params, signal: opt?.signal }),

  getM2m: (opt?: SignalOpt) => debugRequest<M2mData>("/api/debug/m2m", { signal: opt?.signal }),

  getM2mLogs: (
    params: {
      source: M2mLogSource
      name?: string
      onlyStderr?: boolean
      q?: string
      limit?: number
      sinceMeta?: string
    },
    opt?: SignalOpt,
  ) =>
    debugRequest<M2mLogsData>("/api/debug/m2m/logs", {
      query: params,
      signal: opt?.signal,
    }),

  clearM2mLogs: (source: M2mLogSource, name?: string) =>
    debugRequest<{ source: M2mLogSource; cleared: boolean }>("/api/debug/m2m/logs/clear", {
      method: "POST",
      body: name ? { source, name } : { source },
    }),

  getLogs: (
    params?: {
      sinceId?: number
      level?: string
      tag?: string
      q?: string
      limit?: number
    },
    opt?: SignalOpt,
  ) => debugRequest<LogsData>("/api/debug/logs", { query: params, signal: opt?.signal }),

  setLogLevel: (level: string) =>
    debugRequest<{ logLevel: string }>("/api/debug/log-level", {
      method: "POST",
      body: { level },
    }),

  getConfig: (opt?: SignalOpt) =>
    debugRequest<ConfigGetData>("/api/debug/config", { signal: opt?.signal }),

  validateConfig: (yaml: string) =>
    debugRequest<ConfigValidationData>("/api/debug/config/validate", {
      method: "POST",
      body: { yaml },
      timeoutMs: 30_000,
    }),

  applyConfig: (params: { yaml: string; persist: boolean; configUrl?: string }) =>
    debugRequest<ConfigApplyData>("/api/debug/config/apply", {
      method: "POST",
      body: params,
      timeoutMs: 60_000,
    }),

  downloadConfig: (params: {
    url?: string
    insecure?: boolean
    apply: boolean
    persist: boolean
    backup: boolean
  }) =>
    debugRequest<ConfigDownloadData>("/api/debug/config/download", {
      method: "POST",
      body: params,
      timeoutMs: 60_000,
    }),

  getBackups: (opt?: SignalOpt) =>
    debugRequest<BackupsData>("/api/debug/config/backups", { signal: opt?.signal }),

  restoreBackup: (params: { fileName: string; apply: boolean; persist: boolean }) =>
    debugRequest<ConfigRestoreData>("/api/debug/config/backups/restore", {
      method: "POST",
      body: params,
      timeoutMs: 60_000,
    }),

  getSettings: (opt?: SignalOpt) =>
    debugRequest<SettingsSnapshot>("/api/debug/settings", { signal: opt?.signal }),

  updateSettings: (patch: Record<string, unknown>) =>
    debugRequest<{ updated: string[]; settings: SettingsSnapshot }>("/api/debug/settings", {
      method: "POST",
      body: patch,
    }),

  runAction: (action: string, extra?: Record<string, unknown>, timeoutMs = 30_000) =>
    debugRequest<Record<string, unknown>>("/api/debug/action", {
      method: "POST",
      body: { action, ...extra },
      timeoutMs,
    }),

  inject: (params: {
    source?: string
    ruleName?: string
    data?: string
    headers?: Record<string, string>
    dryRun: boolean
    executeCalls: boolean
    yaml?: string
  }) =>
    debugRequest<InjectTraceData>("/api/debug/inject", {
      method: "POST",
      body: params,
      timeoutMs: 60_000,
    }),

  getScreenshot: (params: { size: ScreenshotSize; format?: string; quality?: number }) =>
    debugRequest<ScreenshotData>("/api/debug/screenshot", { query: params, timeoutMs: 30_000 }),

  getPlugins: (opt?: SignalOpt) =>
    debugRequest<PluginsData>("/api/debug/plugins", { signal: opt?.signal }),

  getPluginConfig: (params: { kind: "input" | "output"; slot: number }, opt?: SignalOpt) =>
    debugRequest<PluginConfigContentData>("/api/debug/plugins/config", {
      query: params,
      signal: opt?.signal,
    }),

  refreshPluginConfigs: (params?: { kind?: "input" | "output"; slot?: number }) =>
    debugRequest<PluginConfigRefreshData>("/api/debug/action", {
      method: "POST",
      body: { action: "refreshPluginConfigs", ...params },
      timeoutMs: 60_000,
    }),

  getLogFiles: (opt?: SignalOpt) =>
    debugRequest<LogFilesListData>("/api/debug/log-files", { signal: opt?.signal }),

  getLogFileContent: (
    params: {
      id: string
      direction?: "tail" | "backward" | "forward"
      offset?: number
      limit?: number
    },
    opt?: SignalOpt,
  ) =>
    debugRequest<LogFileContentData>("/api/debug/log-files/content", {
      query: params,
      signal: opt?.signal,
    }),

  clearLogFile: (id: string) =>
    debugRequest<{ id: string; cleared: boolean; fileSize: number }>("/api/debug/log-files/clear", {
      method: "POST",
      body: { id },
    }),

  deleteLogFile: (id: string) =>
    debugRequest<{ deleted: string[]; deletedCount: number; failed: Array<{ id: string; error: string }> }>(
      "/api/debug/log-files/delete",
      {
        method: "POST",
        body: { id },
      },
    ),

  getNotifyHistory: (
    params?: {
      q?: string
      sourceRule?: string
      outputName?: string
      timeRange?: NotificationTimeRange
      limit?: number
      offset?: number
    },
    opt?: SignalOpt,
  ) =>
    debugRequest<NotifyHistoryData>("/api/debug/notifications/history", {
      query: params,
      signal: opt?.signal,
    }),

  deleteNotifyHistory: (
    params:
      | { id?: number; ids?: number[] }
      | {
          mode: "filtered"
          q?: string
          sourceRule?: string
          outputName?: string
          timeRange?: NotificationTimeRange
        },
  ) =>
    debugRequest<NotificationDeleteResult>("/api/debug/notifications/history/delete", {
      method: "POST",
      body: params,
    }),

  getCapturedNotifications: (
    params?: {
      q?: string
      status?: CapturedNotificationStatus
      packageName?: string
      timeRange?: NotificationTimeRange
      limit?: number
      offset?: number
    },
    opt?: SignalOpt,
  ) =>
    debugRequest<CapturedNotificationsData>("/api/debug/notifications/captured", {
      query: params,
      signal: opt?.signal,
    }),

  deleteCapturedNotifications: (
    params:
      | { id?: number; ids?: number[] }
      | {
          mode: "filtered"
          q?: string
          status?: CapturedNotificationStatus
          packageName?: string
          timeRange?: NotificationTimeRange
        },
  ) =>
    debugRequest<NotificationDeleteResult>("/api/debug/notifications/captured/delete", {
      method: "POST",
      body: params,
    }),

  getTraces: (
    params?: {
      q?: string
      source?: string
      ruleName?: string
      outputName?: string
      status?: string
      timeRange?: NotificationTimeRange
      limit?: number
      offset?: number
    },
    opt?: SignalOpt,
  ) => debugRequest<RuleTracesData>("/api/debug/traces", { query: params, signal: opt?.signal }),

  getTraceDetail: (params: { id?: number; traceId?: string }, opt?: SignalOpt) =>
    debugRequest<RuleTraceDetail>("/api/debug/traces/detail", {
      query: params,
      signal: opt?.signal,
    }),

  deleteTraces: (
    params:
      | { id?: number; ids?: number[] }
      | { mode: "all" }
      | {
          mode: "filtered"
          q?: string
          source?: string
          ruleName?: string
          outputName?: string
          status?: string
          timeRange?: NotificationTimeRange
        },
  ) =>
    debugRequest<TraceDeleteResult>("/api/debug/traces/delete", {
      method: "POST",
      body: params,
    }),

  scanWifi: (params?: { refresh?: boolean }, opt?: SignalOpt) =>
    debugRequest<WifiScanData>("/api/debug/tools/wifi-scan", {
      query: params,
      signal: opt?.signal,
    }),

  scanCellTowers: (params?: { refresh?: boolean }, opt?: SignalOpt) =>
    debugRequest<CellScanData>("/api/debug/tools/cell-scan", {
      query: params,
      signal: opt?.signal,
      timeoutMs: 15_000,
    }),

  getBluetoothStatus: (opt?: SignalOpt) =>
    debugRequest<BluetoothScanData>("/api/debug/tools/bluetooth", { signal: opt?.signal }),

  startBluetoothScan: (params?: { mode?: BluetoothScanMode; durationMs?: number }) =>
    debugRequest<BluetoothScanData>("/api/debug/tools/bluetooth/start", {
      method: "POST",
      body: params ?? {},
    }),

  stopBluetoothScan: () =>
    debugRequest<BluetoothScanData>("/api/debug/tools/bluetooth/stop", {
      method: "POST",
      body: {},
    }),

  listAppCheckTargets: (opt?: SignalOpt) =>
    debugRequest<AppCheckTargetsListData>("/api/debug/tools/app-check/targets", {
      signal: opt?.signal,
    }),

  listInstalledApps: (params?: { includeSystem?: boolean; q?: string }, opt?: SignalOpt) =>
    debugRequest<InstalledAppsData>("/api/debug/tools/installed-apps", {
      query: params,
      signal: opt?.signal,
    }),

  upsertAppCheckTarget: (target: Partial<AppCheckTarget>) =>
    debugRequest<{ target: AppCheckTarget } & AppCheckTargetsListData>(
      "/api/debug/tools/app-check/targets",
      {
        method: "POST",
        body: target,
      },
    ),

  deleteAppCheckTarget: (id: string) =>
    debugRequest<{ deleted: boolean; id: string } & AppCheckTargetsListData>(
      "/api/debug/tools/app-check/targets/delete",
      {
        method: "POST",
        body: { id },
      },
    ),

  runAppCheck: (params?: {
    includeDisabled?: boolean
    name?: string
    packageName?: string
    checkNotification?: boolean
    filePathTemplate?: string
    maxFileAgeSeconds?: number
    tcpHost?: string
    tcpPort?: number
  }) =>
    debugRequest<AppCheckRunData>("/api/debug/tools/app-check/run", {
      method: "POST",
      body: params ?? {},
      timeoutMs: 20_000,
    }),

  listAppMonitors: (opt?: SignalOpt) =>
    debugRequest<AppMonitorsData>("/api/debug/tools/app-check/monitors", {
      signal: opt?.signal,
    }),

  runAppMonitorAction: (params: {
    inputName: string
    targetId: string
    action: "recheck" | "test_warning_popup" | "test_online_popup" | "clear_snooze"
    forcePopup?: boolean
  }) =>
    debugRequest<{
      action: string
      inputName: string
      targetId: string
      monitors?: AppMonitorsData
    }>("/api/debug/tools/app-check/monitors/action", {
      method: "POST",
      body: params,
      timeoutMs: 20_000,
    }),

  getM2mProxies: (opt?: SignalOpt) =>
    debugRequest<M2mProxiesData>("/api/debug/m2m/proxies", { signal: opt?.signal }),

  selectM2mProxy: (group: string, name: string) =>
    debugRequest<{ group: string; name: string }>("/api/debug/m2m/proxies/select", {
      method: "POST",
      body: { group, name },
    }),

  testM2mProxyDelay: (name: string, timeoutMs = 5000) =>
    debugRequest<{ name: string; delay: number }>("/api/debug/m2m/proxies/delay", {
      method: "POST",
      body: { name, timeoutMs },
      timeoutMs: Math.max(timeoutMs + 5000, 10_000),
    }),

  getM2mProviders: (opt?: SignalOpt) =>
    debugRequest<M2mProvidersData>("/api/debug/m2m/providers", { signal: opt?.signal }),

  updateM2mProvider: (name: string, type: "Proxy" | "Rule") =>
    debugRequest<{ name: string; type: string }>("/api/debug/m2m/providers/update", {
      method: "POST",
      body: { name, type },
      timeoutMs: 35_000,
    }),

  healthcheckM2mProvider: (name: string) =>
    debugRequest<{ name: string }>("/api/debug/m2m/providers/healthcheck", {
      method: "POST",
      body: { name },
      timeoutMs: 35_000,
    }),

  getM2mConnections: (opt?: SignalOpt) =>
    debugRequest<M2mConnectionsData>("/api/debug/m2m/connections", { signal: opt?.signal }),

  closeM2mConnections: (params: { id?: string; all?: boolean }) =>
    debugRequest<{ closedAll?: boolean; closedId?: string }>("/api/debug/m2m/connections/close", {
      method: "POST",
      body: params,
    }),

  getM2mCandidateConfig: (name?: string, opt?: SignalOpt) =>
    debugRequest<M2mCandidateConfigData>("/api/debug/m2m/candidate-config", {
      query: name ? { name } : undefined,
      signal: opt?.signal,
    }),

  queryM2mDns: (name: string, type = "A", opt?: SignalOpt) =>
    debugRequest<M2mDnsQueryData>("/api/debug/m2m/dns/query", {
      query: { name, type },
      timeoutMs: 12_000,
      signal: opt?.signal,
    }),

  setM2mLogLevel: (level: "debug" | "info" | "warning" | "error" | "silent") =>
    debugRequest<{ level: string }>("/api/debug/m2m/log-level", {
      method: "POST",
      body: { level },
    }),

  getScripts: (opt?: SignalOpt) =>
    debugRequest<ScriptsListData>("/api/debug/scripts", { signal: opt?.signal }),

  getScriptDetail: (name: string, opt?: SignalOpt) =>
    debugRequest<ScriptDetailData>("/api/debug/scripts", {
      query: { name },
      signal: opt?.signal,
    }),

  saveScript: (params: { name: string; content: string; rule?: Omit<ScriptRuleItem, "name"> }) =>
    debugRequest<{ name: string }>("/api/debug/scripts/save", {
      method: "POST",
      body: params,
    }),

  deleteScript: (name: string) =>
    debugRequest<{ deleted: boolean }>("/api/debug/scripts/delete", {
      method: "POST",
      body: { name },
    }),

  runScript: (params: {
    name?: string
    script?: string
    event?: Record<string, unknown>
    config?: Record<string, unknown>
    timeoutMs?: number
  }) =>
    debugRequest<ScriptRunData>("/api/debug/scripts/run", {
      method: "POST",
      body: params,
      timeoutMs: Math.max((params.timeoutMs ?? 15_000) + 5_000, 20_000),
    }),

  validateScript: (params: { name?: string; script?: string }) =>
    debugRequest<ScriptValidateData>("/api/debug/scripts/validate", {
      method: "POST",
      body: params,
      timeoutMs: 10_000,
    }),

  refreshScripts: (name?: string) =>
    debugRequest<ScriptRefreshData>("/api/debug/scripts/refresh", {
      method: "POST",
      body: name ? { name } : {},
      timeoutMs: 60_000,
    }),

  getWifiStatus: (opt?: SignalOpt) =>
    debugRequest<WifiStatusData>("/api/debug/wifi/status", { signal: opt?.signal }),

  getTerminalEnv: (opt?: SignalOpt) =>
    debugRequest<TerminalEnvData>("/api/debug/terminal/env", { signal: opt?.signal }),

  updateTerminalConfig: (params: {
    defaultRuntime?: ShellRuntimeType
    packageName?: string
    serviceClass?: string
    runCommandAction?: string
    permission?: string
    workDir?: string
  }) =>
    debugRequest<TerminalEnvData>("/api/debug/terminal/config", {
      method: "POST",
      body: params,
    }),

  listTerminalSessions: (opt?: SignalOpt) =>
    debugRequest<TerminalSessionsListData>("/api/debug/terminal/sessions", { signal: opt?.signal }),

  createTerminalSession: (params?: {
    title?: string
    cwd?: string
    rows?: number
    cols?: number
  }) =>
    debugRequest<TerminalSessionInfo>("/api/debug/terminal/sessions", {
      method: "POST",
      body: params ?? {},
    }),

  readTerminalOutput: (
    params: { id: string; cursor: number; waitMs?: number },
    opt?: SignalOpt,
  ) =>
    debugRequest<TerminalOutputData>("/api/debug/terminal/sessions/output", {
      query: params,
      signal: opt?.signal,
      timeoutMs: Math.max((params.waitMs ?? 0) + 10_000, 15_000),
    }),

  writeTerminalInput: (params: { id: string; data?: string; dataBase64?: string }) =>
    debugRequest<{ id: string; written: number }>("/api/debug/terminal/sessions/input", {
      method: "POST",
      body: params,
    }),

  resizeTerminalSession: (params: { id: string; rows: number; cols: number }) =>
    debugRequest<TerminalSessionInfo>("/api/debug/terminal/sessions/resize", {
      method: "POST",
      body: params,
    }),

  closeTerminalSession: (id: string) =>
    debugRequest<{ id: string; closed: boolean }>("/api/debug/terminal/sessions/close", {
      method: "POST",
      body: { id },
    }),

  execTerminalCommand: (params: {
    command: string
    runtime?: ShellRuntimeType
    args?: string[]
    stdin?: string
    env?: Record<string, string>
    workingDir?: string
    timeoutMs?: number
    background?: boolean
  }) =>
    debugRequest<TerminalExecResultData>("/api/debug/terminal/exec", {
      method: "POST",
      body: params,
      timeoutMs: Math.max((params.timeoutMs ?? 15_000) + 5_000, 20_000),
    }),

  installCliPlugin: (params: { source: string; proxy?: string }) =>
    debugRequest<TerminalEnvData>("/api/debug/terminal/cli-plugin/install", {
      method: "POST",
      body: params,
      timeoutMs: 120_000,
    }),
}
