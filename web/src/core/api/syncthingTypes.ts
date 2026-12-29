export type SyncthingControlMode = "auto" | "force_start" | "force_stop"

export interface SyncthingPluginStatusData {
  installed: boolean
  hasBackupSo: boolean
  loaded: boolean
  running: boolean
  pid: number
  version: string | null
  deviceId: string | null
  guiPort: number
  guiUrl: string
  soPath: string
  soSizeBytes: number
  homeDir: string
  logFile: string
  controlMode: SyncthingControlMode
  proxyEnabled: boolean
  configuredProxy: string
  effectiveProxy: string
  conditionMatched: boolean
  conditionReason: string | null
  connectedDevices: number
  totalDevices: number
  folderCount: number
  error: string | null
  updatedAtMs: number
}

export interface SyncthingFolderDeviceRef {
  deviceID: string
  introducedBy?: string
  encryptionPassword?: string
}

export interface SyncthingFolderConfig {
  id: string
  label: string
  path: string
  type: "sendreceive" | "sendonly" | "receiveonly" | "receiveencrypted" | string
  paused: boolean
  ignorePerms: boolean
  ignoreDelete: boolean
  rescanIntervalS: number
  fsWatcherEnabled: boolean
  fsWatcherDelayS: number
  order: string
  minDiskFree?: { value: number; unit: string }
  versioning?: { type: string; params?: Record<string, string> }
  devices: SyncthingFolderDeviceRef[]
  [key: string]: unknown
}

export interface SyncthingDbStatus {
  state: string
  globalFiles: number
  globalDirectories: number
  globalBytes: number
  localFiles: number
  localDirectories: number
  localBytes: number
  needFiles: number
  needDirectories: number
  needDeletes: number
  needBytes: number
  needTotalItems: number
  inSyncBytes: number
  receiveOnlyTotalItems: number
  receiveOnlyChangedBytes: number
  errors: number
  pullErrors: number
  error: string
  invalid: string
  watchError: string
  ignorePatterns: boolean
}

export interface SyncthingFolderStats {
  lastScan?: string
  lastFile?: { at?: string; filename?: string; deleted?: boolean }
}

export interface SyncthingDeviceConfig {
  deviceID: string
  name: string
  addresses: string[]
  compression: "metadata" | "always" | "never" | string
  introducer: boolean
  skipIntroductionRemovals: boolean
  autoAcceptFolders: boolean
  paused: boolean
  untrusted: boolean
  maxSendKbps: number
  maxRecvKbps: number
  [key: string]: unknown
}

export interface SyncthingConnectionEntry {
  at: string
  inBytesTotal: number
  outBytesTotal: number
  connected: boolean
  paused: boolean
  clientVersion: string
  address: string
  type: string
  isLocal: boolean
}

export interface SyncthingConnectionsResponse {
  total: { at: string; inBytesTotal: number; outBytesTotal: number }
  connections: Record<string, SyncthingConnectionEntry>
}

export interface SyncthingCompletionResponse {
  completion: number
  needBytes: number
  needItems: number
  remoteState?: string
}

export interface SyncthingDeviceStats {
  lastSeen?: string
  lastConnectionDurationS?: number
}

export interface SyncthingPendingDevice {
  deviceID: string
  name: string
  address: string
  time: string
}

export interface SyncthingPendingFolder {
  folderID: string
  label: string
  offeredByDeviceID: string
  offeredByDeviceName: string
  time: string
  receiveEncrypted: boolean
}

export interface SyncthingDiskChangeEvent {
  id: number
  time: string
  type: string
  data: {
    action: string
    folder?: string
    folderID?: string
    label?: string
    path: string
    type: string
    modifiedBy?: string
  }
}

export interface SyncthingSystemError {
  when: string
  message: string
}

export interface SyncthingSystemStatus {
  myID: string
  uptime: number
  alloc: number
  sys: number
  goroutines: number
  tilde: string
  discoveryEnabled: boolean
  discoveryStatus?: Record<string, { error: string | null }>
  connectionServiceStatus?: Record<string, { error: string | null }>
}

export interface SyncthingOptionsConfig {
  globalAnnounceEnabled: boolean
  localAnnounceEnabled: boolean
  relaysEnabled: boolean
  natEnabled: boolean
  maxSendKbps: number
  maxRecvKbps: number
  limitBandwidthInLan: boolean
  listenAddresses: string[]
  globalAnnounceServers: string[]
  reconnectionIntervalS: number
  keepTemporariesH: number
  [key: string]: unknown
}

export interface SyncthingOverviewBundle {
  systemStatus: SyncthingSystemStatus
  connections: SyncthingConnectionsResponse
  systemErrors: SyncthingSystemError[]
  folders: SyncthingFolderConfig[]
  folderStatuses: Record<string, SyncthingDbStatus>
  folderStats: Record<string, SyncthingFolderStats>
  devices: SyncthingDeviceConfig[]
  deviceStats: Record<string, SyncthingDeviceStats>
  deviceCompletions: Record<string, SyncthingCompletionResponse>
  pendingDevices: SyncthingPendingDevice[]
  pendingFolders: SyncthingPendingFolder[]
  options: SyncthingOptionsConfig
  localDeviceName: string
  fetchedAtMonoMs: number
}
