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
    activeVpnInternalPort?: number
    activeProxyPorts?: number[]
    failedProxyPort?: number | null
    portConflictReason?: string | null
    suggestedLocalPort?: number | null
  }
  runtime: {
    logLevel: string
    lastLogId: number
    bufferedLogCount: number
    screenOn: boolean
    batteryOptimizationIgnored?: boolean
    exactAlarmAllowed?: boolean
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
  priority?: number
  when?: string | null
  deny?: string | null
  networkMatched?: boolean
  matchReason?: string | null
  selected: boolean
  available: boolean
  availabilityReason: string | null
  accessControlMode: string
  packageCount: number
  boundAppMatchProfile?: string | null
  effectiveAppMatchProfile?: string | null
  coreReady: boolean
  coreVersion: string | null
  configCached: boolean
  configLastUpdatedMs: number | null
}

export interface M2mDnsRuleStatus {
  name: string
  enabled: boolean
  when: string | null
  deny: string | null
  direct: boolean
  matched: boolean
  reason: string | null
  hostsCount: number
  nameserverPolicyCount: number
}

export interface M2mEffectiveDnsData {
  configuredCount: number
  matchedRuleCount: number
  fingerprint: string
  outOfSync: boolean
  hosts: Record<string, string[]>
  nameserverPolicy: Record<string, string[]>
  directRules: string[]
  rules: M2mDnsRuleStatus[]
}

export interface M2mData {
  hasVpnConfig: boolean
  enabled: boolean
  runtimeStatus: string
  statusMessage: string
  activeCandidateName: string | null
  runningCandidateName: string | null
  activeRuleMode?: string | null
  configuredRuleMode?: string | null
  activeLogLevel?: string | null
  activeAccessControlMode?: string | null
  activeAccessControlPackageCount?: number
  activeAppMatchProfileName?: string | null
  activeAppMatchProfileBound?: boolean
  selectedAppMatchProfileName?: string | null
  appMatchProfiles?: Array<{
    name: string
    mode: string
    packageCount: number
    overridden: boolean
    selected: boolean
  }>
  appLogLevel?: string
  isRuntimeOutOfSync: boolean
  needsRestart?: boolean
  restartReason?: string | null
  switchMode?: "auto" | "manual"
  manualCandidateName?: string | null
  pendingSwitchCandidateName?: string | null
  lastSwitchReason?: string | null
  lastSwitchAtMs?: number | null
  currentNetworkSummary?: string
  coreReady: boolean
  coreVersion: string | null
  dns?: M2mEffectiveDnsData
  traffic?: {
    totalRxBytes: number
    totalTxBytes: number
    rxSpeed: number
    txSpeed: number
  }
  candidates: M2mCandidate[]
}

export interface M2mBatchResultItem {
  name: string
  success: boolean
  message: string
}

export interface M2mBatchResponse {
  results?: M2mBatchResultItem[]
  summary?: { total: number; succeeded: number; failed: number }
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

export type M2mLogSource = "m2m" | "bridge" | "syncthing" | "udp2raw"

export interface M2mLogLine {
  text: string
  isStderr: boolean
}

export interface M2mLogsData {
  source: M2mLogSource
  label: string
  running: boolean
  hasEverStarted: boolean
  stdoutSize: number
  stderrSize: number
  stdoutModifiedMs: number
  stderrModifiedMs: number
  metaKey?: string
  notModified?: boolean
  totalCount?: number
  stderrCount?: number
  instances?: string[]
  activeInstance?: string
  items: M2mLogLine[]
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

export * from "./traceNotificationTypes"
export * from "./m2mRuntimeTypes"
export * from "./scriptTypes"
