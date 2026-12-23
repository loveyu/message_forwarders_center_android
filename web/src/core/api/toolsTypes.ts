import type { CellTowerItem } from "./types"

export interface WifiScanItem {
  ssid: string | null
  bssid: string
  levelDbm: number
  frequencyMhz: number
  channel: number | null
  band: string
  security: string
  capabilities: string
  connected: boolean
  seenAtMs: number | null
}

export interface WifiScanData {
  wifiEnabled: boolean
  locationPermissionGranted: boolean
  nearbyWifiPermissionGranted: boolean
  locationServiceEnabled: boolean
  activeScanTriggered: boolean
  scannedAtMs: number
  latestSeenAtMs: number | null
  connectedSsid: string | null
  connectedBssid: string | null
  count: number
  items: WifiScanItem[]
  note: string | null
}

export interface CellScanData {
  locationPermissionGranted: boolean
  phonePermissionGranted: boolean
  activeRefreshTriggered: boolean
  scannedAtMs: number
  operatorName: string | null
  registeredCount: number
  totalCount: number
  items: CellTowerItem[]
  note: string | null
}

export type BluetoothScanMode = "all" | "ble" | "classic"

export interface BluetoothDeviceItem {
  name: string | null
  address: string
  type: string
  rssi: number | null
  bonded: boolean
  connected: boolean
  source: string
  lastSeenMs: number
}

export interface BluetoothScanData {
  bluetoothEnabled: boolean
  connectPermissionGranted: boolean
  scanPermissionGranted: boolean
  scanning: boolean
  mode: BluetoothScanMode
  startedAtMs: number
  updatedAtMs: number
  elapsedMs: number
  durationMs: number
  connectedCount: number
  bondedCount: number
  discoveredCount: number
  connectedDevices: BluetoothDeviceItem[]
  bondedDevices: BluetoothDeviceItem[]
  discoveredDevices: BluetoothDeviceItem[]
  error: string | null
}

export interface AppCheckTarget {
  id: string
  name: string
  packageName: string
  checkNotification: boolean
  filePathTemplate: string
  maxFileAgeSeconds: number
  tcpHost: string
  tcpPort: number
  enabled: boolean
}

export interface AppCheckTargetResult {
  target: AppCheckTarget
  status: "healthy" | "warning" | "stopped" | string
  summary: string
  invalidTarget?: boolean
  probeWarning?: string | null
  installed: boolean
  versionName: string | null
  appEnabled: boolean
  forceStopped: boolean
  ongoingNotificationCount: number
  activeNotificationCount: number
  notificationTitles: string[]
  resolvedFilePath: string | null
  fileExists: boolean | null
  fileSizeBytes: number | null
  fileLastModifiedMs: number | null
  fileAgeSeconds: number | null
  fileFresh: boolean | null
  tcpReachable: boolean | null
  tcpLatencyMs: number | null
  tcpError: string | null
  checkedAtMs: number
}

export interface OngoingAppItem {
  packageName: string
  appName: string
  systemApp?: boolean
  ongoingCount: number
  totalCount: number
  titles: string[]
  latestPostTimeMs: number
}

export interface InstalledAppItem {
  packageName: string
  appName: string
  versionName: string | null
  systemApp: boolean
}

export interface InstalledAppsData {
  count: number
  apps: InstalledAppItem[]
}

export interface AppCheckRunData {
  checkedAtMs: number
  notificationAccessEnabled: boolean
  notificationServiceConnected: boolean
  storagePermissionGranted?: boolean
  results: AppCheckTargetResult[]
  ongoingApps: OngoingAppItem[]
}

export interface AppCheckTargetsListData {
  count: number
  targets: AppCheckTarget[]
}

export interface AppMonitorTargetSnapshot {
  inputName: string
  id: string
  name: string
  packageName: string
  enabled: boolean
  checkIntervalSec: number
  emitEvent: string
  failureThreshold?: number
  notifyOnError?: boolean
  popupEnabled: boolean
  popupMode: string
  repeatIntervalSec: number
  notifyOnRecover: boolean
  snoozeDurationSec: number
  lastStatus: string | null
  lastCheckAtMs: number
  lastPopupAtMs: number
  lastPopupKind: string | null
  snoozedUntilMs: number
  snoozeRemainingSec: number
  consecutiveAbnormalCount: number
  lastResult: AppCheckTargetResult | null
}

export interface AppMonitorInputSnapshot {
  inputName: string
  running: boolean
  defaultCheckIntervalSec: number
  targetCount: number
  targets: AppMonitorTargetSnapshot[]
}

export interface AppMonitorsData {
  checkedAtMs: number
  monitorCount: number
  targetCount: number
  monitors: AppMonitorInputSnapshot[]
  targets: AppMonitorTargetSnapshot[]
}
