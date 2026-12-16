import { debugRequest } from "./client"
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
  NetworkData,
  NotificationDeleteResult,
  NotificationTimeRange,
  NotifyHistoryData,
  PluginsData,
  RuleTraceDetail,
  RuleTracesData,
  ScreenshotData,
  ScreenshotSize,
  SettingsSnapshot,
  TraceDeleteResult,
} from "./types"

export const debugApi = {
  getStatus: (tokenOverride?: string) =>
    debugRequest<DebugStatusData>("/api/debug/status", { tokenOverride }),

  getComponents: (params?: {
    summary?: boolean
    type?: string
    enabled?: boolean
    running?: boolean
    hasError?: boolean
    q?: string
  }) => debugRequest<ComponentsData>("/api/debug/components", { query: params }),

  getNetwork: (params?: { refresh?: boolean; when?: string; deny?: string }) =>
    debugRequest<NetworkData>("/api/debug/network", { query: params }),

  getM2m: () => debugRequest<M2mData>("/api/debug/m2m"),

  getLogs: (params?: {
    sinceId?: number
    level?: string
    tag?: string
    q?: string
    limit?: number
  }) => debugRequest<LogsData>("/api/debug/logs", { query: params }),

  setLogLevel: (level: string) =>
    debugRequest<{ logLevel: string }>("/api/debug/log-level", {
      method: "POST",
      body: { level },
    }),

  getConfig: () => debugRequest<ConfigGetData>("/api/debug/config"),

  validateConfig: (yaml: string) =>
    debugRequest<ConfigValidationData>("/api/debug/config/validate", {
      method: "POST",
      body: { yaml },
    }),

  applyConfig: (params: { yaml: string; persist: boolean; configUrl?: string }) =>
    debugRequest<ConfigApplyData>("/api/debug/config/apply", {
      method: "POST",
      body: params,
    }),

  downloadConfig: (params: {
    url?: string
    insecure?: boolean
    apply: boolean
    persist: boolean
    backup: boolean
  }) =>
    debugRequest<ConfigApplyData & { yaml?: string }>("/api/debug/config/download", {
      method: "POST",
      body: params,
    }),

  getBackups: () => debugRequest<BackupsData>("/api/debug/config/backups"),

  restoreBackup: (params: { fileName: string; apply: boolean; persist: boolean }) =>
    debugRequest<ConfigApplyData & { yaml?: string }>("/api/debug/config/backups/restore", {
      method: "POST",
      body: params,
    }),

  getSettings: () => debugRequest<SettingsSnapshot>("/api/debug/settings"),

  updateSettings: (patch: Record<string, unknown>) =>
    debugRequest<{ updated: string[]; settings: SettingsSnapshot }>("/api/debug/settings", {
      method: "POST",
      body: patch,
    }),

  runAction: (action: string, extra?: Record<string, unknown>) =>
    debugRequest<Record<string, unknown>>("/api/debug/action", {
      method: "POST",
      body: { action, ...extra },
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
    }),

  getScreenshot: (params: { size: ScreenshotSize; format?: string; quality?: number }) =>
    debugRequest<ScreenshotData>("/api/debug/screenshot", { query: params }),

  getPlugins: () => debugRequest<PluginsData>("/api/debug/plugins"),

  getLogFiles: () => debugRequest<LogFilesListData>("/api/debug/log-files"),

  getLogFileContent: (params: {
    id: string
    direction?: "tail" | "backward" | "forward"
    offset?: number
    limit?: number
  }) => debugRequest<LogFileContentData>("/api/debug/log-files/content", { query: params }),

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

  getNotifyHistory: (params?: {
    q?: string
    sourceRule?: string
    outputName?: string
    timeRange?: NotificationTimeRange
    limit?: number
    offset?: number
  }) => debugRequest<NotifyHistoryData>("/api/debug/notifications/history", { query: params }),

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

  getCapturedNotifications: (params?: {
    q?: string
    status?: CapturedNotificationStatus
    packageName?: string
    timeRange?: NotificationTimeRange
    limit?: number
    offset?: number
  }) =>
    debugRequest<CapturedNotificationsData>("/api/debug/notifications/captured", { query: params }),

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

  getTraces: (params?: {
    q?: string
    source?: string
    ruleName?: string
    outputName?: string
    status?: string
    timeRange?: NotificationTimeRange
    limit?: number
    offset?: number
  }) => debugRequest<RuleTracesData>("/api/debug/traces", { query: params }),

  getTraceDetail: (params: { id?: number; traceId?: string }) =>
    debugRequest<RuleTraceDetail>("/api/debug/traces/detail", { query: params }),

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
}
