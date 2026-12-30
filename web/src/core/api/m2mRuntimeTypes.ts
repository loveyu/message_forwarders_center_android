export interface M2mProxyDelayRecord {
  time: string
  delay: number
}

export interface M2mProxyInfo {
  name: string
  type: string
  alive: boolean
  now: string
  all: string[]
  udp: boolean
  isGroup: boolean
  isSelectable: boolean
  lastDelay: number | null
  history: M2mProxyDelayRecord[]
}

export interface M2mProxiesData {
  apiReady: boolean
  groups: M2mProxyInfo[]
  nodes: M2mProxyInfo[]
}

export interface M2mSubscriptionInfo {
  upload: number
  download: number
  total: number
  expire: number
}

export interface M2mProviderDetail {
  name: string
  type: "Proxy" | "Rule"
  vehicleType: "HTTP" | "File" | "Compatible"
  updatedAt: string
  proxyCount: number
  ruleCount: number
  subscriptionUrl: string
  subscriptionInfo: M2mSubscriptionInfo | null
  proxies: M2mProxyInfo[]
}

export interface M2mProvidersData {
  apiReady: boolean
  providers: M2mProviderDetail[]
}

export interface M2mConnectionItem {
  id: string
  host: string
  destinationIp: string
  destinationPort: string
  sourceIp: string
  sourcePort: string
  network: string
  type: string
  rule: string
  rulePayload: string
  chains: string[]
  upload: number
  download: number
  start: string
  process: string
}

export interface M2mConnectionsData {
  apiReady: boolean
  downloadTotal: number
  uploadTotal: number
  memory: number
  connections: M2mConnectionItem[]
}

export interface M2mCandidateConfigData {
  name: string
  variant?: "source" | "runtime"
  fileName: string
  filePath: string
  sizeBytes: number
  lineCount: number
  lastUpdatedMs: number | null
  configUrl: string
  content: string
}

export interface M2mDnsAnswer {
  name: string
  type: number
  ttl: number
  data: string
}

export interface M2mDnsQueryData {
  status: number
  questionName: string
  questionType: string
  answers: M2mDnsAnswer[]
}
