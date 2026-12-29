const FOLDER_ID_ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"

export function generateFolderId(): string {
  const part = () => {
    let out = ""
    for (let i = 0; i < 5; i++) {
      out += FOLDER_ID_ALPHABET[Math.floor(Math.random() * FOLDER_ID_ALPHABET.length)]
    }
    return out
  }
  return `${part()}-${part()}`
}

export function normalizeDeviceId(raw: string): string {
  const trimmed = raw.trim()
  const stripped = trimmed.toLowerCase().startsWith("syncthing://")
    ? trimmed.slice("syncthing://".length).split(/[?/]/)[0]
    : trimmed
  const clean = stripped.toUpperCase().replace(/[\s-]+/g, "")
  if (clean.length === 56) {
    return clean.match(/.{1,7}/g)?.join("-") ?? clean
  }
  return stripped.toUpperCase().replace(/\s+/g, "")
}

export function isLikelyValidDeviceId(raw: string): boolean {
  const compact = normalizeDeviceId(raw).replace(/-/g, "")
  return /^[A-Z2-7]{52,56}$/.test(compact)
}

export function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes < 0) return "-"
  if (bytes < 1024) return `${bytes} B`
  const kb = bytes / 1024
  if (kb < 1024) return `${kb.toFixed(1)} KB`
  const mb = kb / 1024
  if (mb < 1024) return `${mb.toFixed(1)} MB`
  return `${(mb / 1024).toFixed(2)} GB`
}

export function formatRate(bps: number): string {
  if (!Number.isFinite(bps) || bps <= 0) return "0 B/s"
  return `${formatBytes(bps)}/s`
}

export function formatUptime(sec: number): string {
  if (!Number.isFinite(sec) || sec <= 0) return "-"
  const d = Math.floor(sec / 86400)
  const h = Math.floor((sec % 86400) / 3600)
  const m = Math.floor((sec % 3600) / 60)
  const s = Math.floor(sec % 60)
  if (d > 0) return `${d}天 ${h}小时`
  if (h > 0) return `${h}小时 ${m}分`
  if (m > 0) return `${m}分 ${s}秒`
  return `${s}秒`
}

export function formatShortIso(raw?: string | null): string {
  const text = raw?.trim() ?? ""
  if (!text || text.startsWith("0001-") || text.startsWith("1970-01-01")) return "-"
  const idx = text.indexOf("T")
  if (idx < 0) return text
  return `${text.slice(0, idx)} ${text.slice(idx + 1, idx + 9)}`
}

export function folderTypeLabel(type: string): string {
  switch (type) {
    case "sendreceive":
      return "发送与接收"
    case "sendonly":
      return "仅发送"
    case "receiveonly":
      return "仅接收"
    case "receiveencrypted":
      return "接收加密"
    default:
      return type || "未知"
  }
}

export function folderStateInfo(state: string, paused: boolean): { text: string; color: string } {
  if (paused || state === "paused") return { text: "已暂停", color: "default" }
  switch (state) {
    case "idle":
      return { text: "已同步", color: "success" }
    case "scanning":
      return { text: "扫描中", color: "processing" }
    case "syncing":
      return { text: "同步中", color: "processing" }
    case "sync-preparing":
    case "scan-waiting":
    case "sync-waiting":
      return { text: "等待中", color: "warning" }
    case "error":
      return { text: "错误", color: "error" }
    default:
      return { text: state || "未知", color: "default" }
  }
}

export function diskActionInfo(action: string): { text: string; color: string } {
  switch (action.toLowerCase()) {
    case "added":
      return { text: "新增", color: "success" }
    case "modified":
      return { text: "修改", color: "processing" }
    case "deleted":
      return { text: "删除", color: "error" }
    default:
      return { text: action || "变更", color: "default" }
  }
}
