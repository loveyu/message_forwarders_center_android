import type { WifiScanItem } from "@/core/api/toolsTypes"

export type WifiGroupMode = "ssid" | "radio" | "flat"
export type WifiBandFilter = "all" | "2.4G" | "5G"

export interface WifiScanGroup {
  key: string
  title: string
  subtitle: string
  bestLevelDbm: number
  connected: boolean
  bands: string[]
  securities: string[]
  items: WifiScanItem[]
}

function sortWifiItems(items: WifiScanItem[]): WifiScanItem[] {
  return [...items].sort((a, b) => {
    if (a.connected !== b.connected) return a.connected ? -1 : 1
    if (a.levelDbm !== b.levelDbm) return b.levelDbm - a.levelDbm
    return a.bssid.localeCompare(b.bssid)
  })
}

export function computeRadioClusterKey(bssid: string): string {
  const parts = bssid.toLowerCase().split(":")
  if (parts.length !== 6) return bssid.toLowerCase()
  const b0 = Number.parseInt(parts[0], 16)
  const b5 = Number.parseInt(parts[5], 16)
  if (Number.isNaN(b0) || Number.isNaN(b5)) return bssid.toLowerCase()
  if ((b0 & 0x02) !== 0) {
    return `xx:${parts.slice(1).join(":")}`
  }
  const highNibble = (b5 >>> 4).toString(16)
  return `${parts.slice(0, 5).join(":")}:${highNibble}x`
}

export function groupWifiBySsid(items: WifiScanItem[]): WifiScanGroup[] {
  const buckets = new Map<string, WifiScanItem[]>()
  for (const item of items) {
    const key = item.ssid?.trim() || "<隐藏网络>"
    const list = buckets.get(key)
    if (list) list.push(item)
    else buckets.set(key, [item])
  }
  return Array.from(buckets.entries())
    .map(([ssid, list]) => {
      const sorted = sortWifiItems(list)
      const best = sorted[0]
      return {
        key: `ssid:${ssid}`,
        title: ssid,
        subtitle: sorted.length > 1 ? `${sorted.length} 个 AP · 最强 ${best.bssid}` : best.bssid,
        bestLevelDbm: best.levelDbm,
        connected: sorted.some((x) => x.connected),
        bands: Array.from(new Set(sorted.map((x) => x.band))),
        securities: Array.from(new Set(sorted.map((x) => x.security))),
        items: sorted,
      }
    })
    .sort((a, b) => {
      if (a.connected !== b.connected) return a.connected ? -1 : 1
      if (a.bestLevelDbm !== b.bestLevelDbm) return b.bestLevelDbm - a.bestLevelDbm
      return a.title.localeCompare(b.title)
    })
}

export function groupWifiByRadio(items: WifiScanItem[]): WifiScanGroup[] {
  const buckets = new Map<string, WifiScanItem[]>()
  for (const item of items) {
    const key = computeRadioClusterKey(item.bssid)
    const list = buckets.get(key)
    if (list) list.push(item)
    else buckets.set(key, [item])
  }
  return Array.from(buckets.entries())
    .map(([clusterKey, list]) => {
      const sorted = sortWifiItems(list)
      const best = sorted[0]
      const ssids = Array.from(new Set(sorted.map((x) => x.ssid?.trim() || "<隐藏网络>")))
      const title =
        ssids.length === 1
          ? ssids[0]
          : ssids.length <= 3
            ? ssids.join(" / ")
            : `${ssids.slice(0, 2).join(" / ")} 等 ${ssids.length} 个 SSID`
      return {
        key: `radio:${clusterKey}`,
        title,
        subtitle: `MAC族 ${clusterKey} · ${sorted.length} 个射频`,
        bestLevelDbm: best.levelDbm,
        connected: sorted.some((x) => x.connected),
        bands: Array.from(new Set(sorted.map((x) => x.band))),
        securities: Array.from(new Set(sorted.map((x) => x.security))),
        items: sorted,
      }
    })
    .sort((a, b) => {
      if (a.connected !== b.connected) return a.connected ? -1 : 1
      if (a.bestLevelDbm !== b.bestLevelDbm) return b.bestLevelDbm - a.bestLevelDbm
      return a.title.localeCompare(b.title)
    })
}

export function formatWifiChannel(item: Pick<WifiScanItem, "frequencyMhz" | "channel">): string {
  return item.channel ? `${item.frequencyMhz} MHz (CH${item.channel})` : `${item.frequencyMhz} MHz`
}

export function formatCacheAge(scannedAtMs: number, latestSeenAtMs: number | null): string | null {
  if (!latestSeenAtMs || scannedAtMs <= latestSeenAtMs) return null
  const ageSec = Math.floor((scannedAtMs - latestSeenAtMs) / 1000)
  if (ageSec < 120) return null
  const mins = Math.floor(ageSec / 60)
  return mins >= 60 ? `缓存距今 ${Math.floor(mins / 60)} 小时 ${mins % 60} 分` : `缓存距今 ${mins} 分钟`
}

export function signalTagColor(dbm: number, strong = -60, mid = -75): string {
  if (dbm >= strong) return "green"
  if (dbm >= mid) return "blue"
  return "orange"
}
