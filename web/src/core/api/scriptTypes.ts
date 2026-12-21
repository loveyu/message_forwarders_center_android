export interface ScriptRuleItem {
  name: string
  enabled: boolean
  events: string[]
  ssid?: string
  ssids?: string[]
  wifiGroups?: string[]
  captivePortalOnly: boolean
  timeoutMs?: number
}

export interface ScriptSummaryItem {
  name: string
  source: "config" | "local" | "override"
  enabled: boolean
  events: string[]
  ssid?: string
  ssids?: string[]
  wifiGroups?: string[]
  captivePortalOnly: boolean
  timeoutMs: number
  hasConfig: boolean
  sizeBytes: number
}

export interface ScriptsListData {
  scripts: string[]
  rules: ScriptRuleItem[]
  items?: ScriptSummaryItem[]
  networkGroups?: string[]
}

export interface ScriptDetailData {
  name: string
  source: "config" | "local" | "override"
  content: string
  timeoutMs: number
  config: Record<string, unknown> | null
  rule: ScriptRuleItem
}

export interface ScriptRunData {
  scriptOk: boolean
  output?: string
  logs: string[]
  error?: string
  durationMs: number
}

export interface ScriptValidateData {
  valid: boolean
  error?: string
  durationMs: number
}

export interface WifiEventSnapshot {
  event: string
  ssid: string | null
  bssid: string | null
  ip: string | null
  validated: boolean
  captivePortal: boolean
  networkHandle: number
  timestamp: number
}

export interface WifiStatusData {
  current: WifiEventSnapshot | null
  lastEvent: WifiEventSnapshot | null
}
