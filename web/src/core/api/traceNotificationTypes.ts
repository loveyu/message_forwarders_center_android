import type { RuleTraceItem } from "./types"

export interface PluginSlotStats {
  callCount: number
  modifyCount: number
  passCount: number
  dropCount: number
  errorCount: number
  totalTimeMs: number
  avgTimeMs: number
}

export interface PluginSlotItem {
  kind: "input" | "output"
  slot: number
  pluginName: string
  loaded: boolean
  installed: boolean
  configuredUrl: string
  configUrl?: string
  configCached?: boolean
  configSizeBytes?: number
  configUpdatedMs?: number
  configError?: string | null
  installedPath: string
  installedSizeBytes: number
  installedModifiedMs: number
  capabilities: string[]
  boundComponents: string[]
  error: string | null
  stats: PluginSlotStats
}

export interface PluginConfigRefreshItem {
  kind: "input" | "output"
  slot: number
  pluginName: string
  success: boolean
  pushed: boolean
  sizeBytes: number
  updatedMs: number
  error: string | null
}

export interface PluginConfigRefreshData {
  action: string
  refreshedCount: number
  failedCount: number
  totalCount: number
  items: PluginConfigRefreshItem[]
}

export interface PluginConfigContentData {
  kind: "input" | "output"
  slot: number
  pluginName: string
  loaded: boolean
  configUrl: string
  hasConfigHeaders: boolean
  cached: boolean
  cachePath: string
  sizeBytes: number
  updatedMs: number
  error: string | null
  content: string | null
}

export interface CorePluginItem {
  name: string
  pluginName: string
  installed: boolean
  loaded: boolean
  running: boolean
  runtimeStatus: string
  statusMessage: string
  activeCandidate: string | null
  version: string | null
  configuredUrl: string
  installedPath: string
  installedSizeBytes: number
  installedModifiedMs: number
  boundComponents: string[]
  error: string | null
}

export interface PluginsData {
  abi: string
  downloadProxy: string
  summary: {
    totalSlots: number
    loadedSlots: number
    totalCalls: number
    totalModify: number
    totalDrop: number
    totalPass: number
    totalErrors: number
  }
  input: PluginSlotItem[]
  output: PluginSlotItem[]
  core?: CorePluginItem[]
}

export interface LogFileItem {
  id: string
  group: string
  groupLabel: string
  name: string
  relativePath: string
  sizeBytes: number
  lastModifiedMs: number
  isActive: boolean
}

export interface LogFilesListData {
  fileLoggingEnabled: boolean
  activeLogFile: string | null
  totalCount: number
  totalSizeBytes: number
  files: LogFileItem[]
}

export interface LogFileContentData {
  id: string
  group: string
  groupLabel: string
  name: string
  fileSize: number
  startOffset: number
  endOffset: number
  hasMoreBefore: boolean
  hasMoreAfter: boolean
  content: string
}

export type NotificationTimeRange = "all" | "today" | "week" | "month"

export type CapturedNotificationStatus = "forwarded" | "ignored" | "deduped" | "dropped"

export interface NotifyHistoryItem {
  id: number
  notifyId: number
  title: string
  content: string
  rawData: string | null
  outputName: string
  channel: string
  tag: string | null
  group: string | null
  iconUrl: string | null
  sourceRule: string | null
  sourceInput: string | null
  popup: boolean
  persistent: boolean
  createdAt: number
}

export interface NotifyHistoryData {
  total: number
  matched: number
  limit: number
  offset: number
  filters: {
    sourceRules: string[]
    outputNames: string[]
  }
  items: NotifyHistoryItem[]
}

export interface CapturedAppOption {
  packageName: string
  appName: string
}

export interface CapturedNotificationItem {
  id: number
  uniqueId: string
  notifyId: number
  packageName: string
  appName: string
  title: string
  content: string
  iconMd5: string | null
  status: CapturedNotificationStatus | string
  postTime: number
}

export interface CapturedNotificationsData {
  total: number
  matched: number
  limit: number
  offset: number
  hasNotificationAccess: boolean
  listenerConnected: boolean
  statusCounts: Record<CapturedNotificationStatus, number>
  filters: {
    apps: CapturedAppOption[]
  }
  items: CapturedNotificationItem[]
}

export interface NotificationDeleteResult {
  mode: "ids" | "filtered"
  deletedCount: number
}

export type TraceStatus =
  | "sent"
  | "enqueued"
  | "dispatching"
  | "skipped"
  | "partial"
  | "error"
  | "no_rule"
  | "paused"
  | "dropped"

export interface TraceTimelineEvent {
  atMs: number
  stage: string
  status: string
  ruleName?: string
  stepIndex?: number
  target?: string
  detail?: string
}

export interface RuleTraceListItem {
  id: number
  traceId: string
  createdAt: number
  elapsedMs: number
  source: string
  triggerType: string
  status: TraceStatus | string
  ruleNames: string[]
  outputNames: string[]
  summary: string
  inputSize: number
  inputPreview: string
}

export interface RuleTraceDetailPayload {
  traceId?: string
  source?: string
  triggerType?: string
  createdAt?: number
  elapsedMs?: number
  inputSize?: number
  inputPreview?: string
  inputHeaders?: Record<string, string>
  matchedRuleCount?: number
  rules?: RuleTraceItem[]
  events?: TraceTimelineEvent[]
  /** 详情超过后端 256KB 落盘上限被截断时为 true。 */
  truncated?: boolean
  originalDetailLength?: number
}

export interface RuleTraceDetail extends RuleTraceListItem {
  detail: RuleTraceDetailPayload
}

export interface RuleTracesData {
  total: number
  matched: number
  limit: number
  offset: number
  captureEnabled: boolean
  captureActive: boolean
  maxRecords: number
  statusCounts: Record<string, number>
  filters: {
    sources: string[]
    rules: string[]
    outputs: string[]
  }
  items: RuleTraceListItem[]
}

export interface TraceDeleteResult {
  mode: "ids" | "filtered" | "all"
  deletedCount: number
}
