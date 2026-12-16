import type {
  CapturedNotificationItem,
  CapturedNotificationStatus,
  NotificationTimeRange,
} from "@/core/api/types"

export const TIME_RANGE_OPTIONS: Array<{ label: string; value: NotificationTimeRange }> = [
  { label: "全部时间", value: "all" },
  { label: "今天", value: "today" },
  { label: "近 7 天", value: "week" },
  { label: "近 30 天", value: "month" },
]

export const CAPTURED_STATUS_ORDER: CapturedNotificationStatus[] = [
  "forwarded",
  "ignored",
  "deduped",
  "dropped",
]

export const CAPTURED_STATUS_META: Record<
  CapturedNotificationStatus,
  { label: string; tagColor: string; accent: string; activeRing: string }
> = {
  forwarded: {
    label: "已转发",
    tagColor: "success",
    accent: "text-emerald-600 dark:text-emerald-400",
    activeRing: "border-emerald-500 ring-1 ring-emerald-500/30",
  },
  ignored: {
    label: "已忽略",
    tagColor: "default",
    accent: "text-black/60 dark:text-white/60",
    activeRing: "border-slate-400 ring-1 ring-slate-400/30",
  },
  deduped: {
    label: "已去重",
    tagColor: "purple",
    accent: "text-purple-600 dark:text-purple-400",
    activeRing: "border-purple-500 ring-1 ring-purple-500/30",
  },
  dropped: {
    label: "已拦截",
    tagColor: "error",
    accent: "text-red-600 dark:text-red-400",
    activeRing: "border-red-500 ring-1 ring-red-500/30",
  },
}

export function getCapturedStatusMeta(status: string) {
  if (status in CAPTURED_STATUS_META) {
    return CAPTURED_STATUS_META[status as CapturedNotificationStatus]
  }
  return CAPTURED_STATUS_META.forwarded
}

export function formatDateTime(ms: number): string {
  if (!Number.isFinite(ms) || ms <= 0) return "-"
  const d = new Date(ms)
  const pad = (n: number) => String(n).padStart(2, "0")
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`
}

export function formatRelativeTime(ms: number): string {
  if (!Number.isFinite(ms) || ms <= 0) return "-"
  const diffSec = Math.floor((Date.now() - ms) / 1000)
  if (diffSec < 60) return "刚刚"
  const diffMin = Math.floor(diffSec / 60)
  if (diffMin < 60) return `${diffMin} 分钟前`
  const diffHour = Math.floor(diffMin / 60)
  if (diffHour < 24) return `${diffHour} 小时前`
  const diffDay = Math.floor(diffHour / 24)
  if (diffDay < 30) return `${diffDay} 天前`
  return formatDateTime(ms).slice(0, 10)
}

const URL_REGEX = /https?:\/\/[^\s<>"'()[\]{}]+/gi

export function extractUrls(text: string): string[] {
  if (!text) return []
  const matches = text.match(URL_REGEX) ?? []
  const cleaned = matches
    .map((u) => u.replace(/[.,;:!?，。；：！？]+$/g, ""))
    .filter((u) => u.length > 8)
  return Array.from(new Set(cleaned))
}

export function formatPrettyRawData(raw: string): string {
  const trimmed = raw.trim()
  if (!trimmed) return ""
  try {
    return JSON.stringify(JSON.parse(trimmed), null, 2)
  } catch {
    return raw
  }
}

export function buildCapturedPlainText(record: CapturedNotificationItem): string {
  if (record.title && record.content) return `${record.title}\n${record.content}`
  return record.title || record.content || ""
}

export function buildCapturedRecordJson(record: CapturedNotificationItem): string {
  return JSON.stringify(
    {
      appName: record.appName,
      packageName: record.packageName,
      title: record.title,
      content: record.content,
      uniqueId: record.uniqueId,
      notifyId: record.notifyId,
      status: record.status,
      postTime: record.postTime,
    },
    null,
    2,
  )
}

export async function copyToClipboard(text: string): Promise<boolean> {
  try {
    await navigator.clipboard.writeText(text)
    return true
  } catch {
    return false
  }
}
