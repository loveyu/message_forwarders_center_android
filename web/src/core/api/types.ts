export interface ApiEnvelope<T> {
  ok: boolean
  data?: T
  error?: string
  details?: Record<string, unknown>
}

export interface DebugStatusData {
  app: {
    packageName: string
    versionName: string
    gitBranch: string
    buildTime: string
    isDebug: boolean
  }
  service: {
    alive: boolean
    running: boolean
    starting: boolean
    receivingEnabled: boolean
    forwardingEnabled: boolean
    wakeLockEnabled: boolean
    wifiLockEnabled: boolean
    receivedCount: number
    forwardedCount: number
    linkCount: number
    inputCount: number
    outputCount: number
    hasConfig: boolean
    configUrl: string
  }
  m2m: {
    hasVpnConfig: boolean
    enabled: boolean
    runtimeStatus: string
    statusMessage: string
    activeCandidateName: string | null
    runningCandidateName: string | null
  }
  runtime: {
    logLevel: string
    lastLogId: number
    bufferedLogCount: number
    screenOn: boolean
    currentActivity: string | null
  }
  debugApi: {
    port: number
    expiresAtMs: number
    remainingSec: number
    lanAddresses: string[]
  }
}

export interface ComponentUpstreamLink {
  linkId: string
  connected: boolean
  networkEnabled: boolean
  type: string
}

export interface ComponentItem {
  id: string
  name: string
  type: string
  enabled: boolean
  running: boolean
  notEnabledReason?: string
  details?: string
  error?: string
  copyableLinks?: string[]
  upstreamLinks?: ComponentUpstreamLink[]
}

export interface ComponentTypeSummary {
  total: number
  enabled: number
  running: number
  errors: number
}

export interface ComponentTopologyEdge {
  fromKey: string
  toKey: string
  kind:
    | "link_in"
    | "rule_from"
    | "rule_to"
    | "rule_error"
    | "output_queue"
    | "output_fail_queue"
    | "output_link"
    | string
  label?: string
}

export interface ComponentTopology {
  edges: ComponentTopologyEdge[]
  sourceMap: Record<string, string[]>
}

export interface ComponentsData {
  total: number
  matched: number
  enabledCount: number
  runningCount: number
  errorCount: number
  byType: Record<string, ComponentTypeSummary>
  items?: ComponentItem[]
  problemItems?: ComponentItem[]
  topology?: ComponentTopology
}

export interface CellTowerItem {
  type: "NR" | "LTE" | "WCDMA" | "GSM" | string
  id: string
  cellId: number
  tacOrLac: number | null
  pciOrPsc: number | null
  dbm: number | null
  operatorName: string | null
  mcc: string | null
  mnc: string | null
  registered: boolean
}

export interface NetworkData {
  networkType: string | null
  ssid: string | null
  bssid: string | null
  ipAddress: string | null
  allLocalIpv4: string[]
  allLocalIpv6?: string[]
  cellPermissionGranted?: boolean
  cellTowers?: CellTowerItem[]
  screenOn: boolean
  evaluation?: {
    when?: string
    deny?: string
    enabled: boolean
    reason: string | null
    detail: string
  }
}

export interface M2mCandidate {
  name: string
  enabled: boolean
  selected: boolean
  available: boolean
  availabilityReason: string | null
  accessControlMode: string
  packageCount: number
  coreReady: boolean
  coreVersion: string | null
  configCached: boolean
  configLastUpdatedMs: number | null
}

export interface M2mData {
  hasVpnConfig: boolean
  enabled: boolean
  runtimeStatus: string
  statusMessage: string
  activeCandidateName: string | null
  runningCandidateName: string | null
  isRuntimeOutOfSync: boolean
  coreReady: boolean
  coreVersion: string | null
  traffic?: {
    totalRxBytes: number
    totalTxBytes: number
    rxSpeed: number
    txSpeed: number
  }
  candidates: M2mCandidate[]
}

export interface LogItem {
  id: number
  timestamp: string
  level: string
  tag: string
  message: string
  context?: string
}

export interface LogsData {
  logLevel: string
  totalBuffered: number
  lastLogId: number
  matchedCount: number
  count: number
  truncated: boolean
  items: LogItem[]
}

export interface ConfigGetData {
  hasConfig: boolean
  configUrl: string
  yaml: string
}

export interface ConfigValidationData {
  valid: boolean
  errors: string[]
  warnings: string[]
  summary?: Record<string, unknown>
}

export interface ConfigApplyData {
  applied: boolean
  applyError?: string
  persisted: boolean
  isRunning: boolean
  elapsedMs: number
  warnings: string[]
  componentTotal: number
  componentRunning: number
  componentErrors: ComponentItem[]
  downloaded?: boolean
  url?: string
  backupFile?: string
  restoredFrom?: string
}

export interface BackupItem {
  fileName: string
  displayName: string
  timestampMs: number
  sizeBytes: number
}

export interface BackupsData {
  count: number
  items: BackupItem[]
}

export interface SettingsSnapshot {
  autoStart: boolean
  showTabLabel: boolean
  insecureConfigDownload: boolean
  themeMode: "auto" | "light" | "dark"
  logLevel: "DEBUG" | "INFO" | "WARN" | "ERROR"
  logToFile: boolean
  logToLogcatAll: boolean
  maxLogLines: number
  receivingEnabled: boolean
  forwardingEnabled: boolean
  wakeLockEnabled: boolean
  wifiLockEnabled: boolean
  configUrl: string
  backupCount: number
  iconCache: {
    count: number
    sizeBytes: number
  }
  debugApi: {
    running: boolean
    port: number
    expiresAtMs: number
    remainingSec: number
    lanAddresses: string[]
  }
  debugTraceEnabled?: boolean
  debugTraceMaxRecords?: number
}

export interface OutputTraceItem {
  name: string
  found: boolean
  type?: string
  available: boolean
  queueName?: string
  status: string
  reason?: string
  elapsedMs?: number
  dataLength: number
  dataPreview?: string
  headers?: Record<string, string>
}

export interface StepTraceItem {
  stepIndex: number
  call?: Record<string, unknown>
  decode?: Record<string, unknown>
  detect?: Record<string, unknown>
  enrich?: Record<string, unknown>
  filter?: Record<string, unknown>
  transform?: Record<string, unknown>
  skipped: boolean
  breakTriggered: boolean
  outputs: OutputTraceItem[]
}

export interface RuleTraceItem {
  ruleName: string
  stepCount: number
  error?: string
  steps: StepTraceItem[]
}

export interface InjectTraceData {
  source: string
  dryRun: boolean
  executeCalls: boolean
  elapsedMs: number
  matchedRuleCount: number
  temporaryConfig: boolean
  droppedByInputPlugin?: boolean
  inputPluginApplied?: boolean
  afterInputPluginData?: string
  rules: RuleTraceItem[]
}

export type ScreenshotSize = "small" | "medium" | "large" | "original"

export interface ScreenshotData {
  activity: string
  resumed: boolean
  size: ScreenshotSize
  format: string
  mimeType: string
  originalWidth: number
  originalHeight: number
  width: number
  height: number
  sizeBytes: number
  elapsedMs: number
  base64: string
}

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
  installedPath: string
  installedSizeBytes: number
  installedModifiedMs: number
  capabilities: string[]
  boundComponents: string[]
  error: string | null
  stats: PluginSlotStats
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
  traceId: string
  source: string
  triggerType: string
  createdAt: number
  elapsedMs: number
  inputSize: number
  inputPreview: string
  inputHeaders: Record<string, string>
  matchedRuleCount: number
  rules: RuleTraceItem[]
  events: TraceTimelineEvent[]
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
