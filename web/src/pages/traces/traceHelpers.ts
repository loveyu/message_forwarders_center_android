export interface TraceStatusMeta {
  label: string
  color: string
  hex: string
}

export const TRACE_STATUS_META: Record<string, TraceStatusMeta> = {
  sent: { label: "已发送", color: "success", hex: "#52c41a" },
  enqueued: { label: "已入队", color: "processing", hex: "#1677ff" },
  dispatching: { label: "发送中", color: "cyan", hex: "#13c2c2" },
  skipped: { label: "已跳过", color: "warning", hex: "#faad14" },
  partial: { label: "部分成功", color: "gold", hex: "#d48806" },
  error: { label: "失败/异常", color: "error", hex: "#ff4d4f" },
  no_rule: { label: "无匹配规则", color: "default", hex: "#8c8c8c" },
  paused: { label: "接收已暂停", color: "default", hex: "#8c8c8c" },
  dropped: { label: "插件丢弃", color: "orange", hex: "#fa8c16" },
}

export const OUTPUT_STATUS_META: Record<string, TraceStatusMeta> = {
  sent: { label: "已发送", color: "success", hex: "#52c41a" },
  dispatched: { label: "已分发", color: "success", hex: "#52c41a" },
  enqueued: { label: "已入队", color: "processing", hex: "#1677ff" },
  dispatching: { label: "发送中", color: "cyan", hex: "#13c2c2" },
  dry_run: { label: "演练通过", color: "green", hex: "#52c41a" },
  skipped_unavailable: { label: "不可用跳过", color: "warning", hex: "#faad14" },
  skipped_forwarding_paused: { label: "转发暂停跳过", color: "default", hex: "#8c8c8c" },
  dropped_by_plugin: { label: "插件丢弃", color: "orange", hex: "#fa8c16" },
  send_failed: { label: "发送失败", color: "error", hex: "#ff4d4f" },
  enqueue_failed: { label: "入队失败", color: "error", hex: "#ff4d4f" },
  queue_not_found: { label: "队列不存在", color: "error", hex: "#ff4d4f" },
  not_found: { label: "输出未定义", color: "error", hex: "#ff4d4f" },
}

export function getTraceStatusMeta(status: string): TraceStatusMeta {
  return TRACE_STATUS_META[status] ?? { label: status, color: "default", hex: "#8c8c8c" }
}

export function getOutputStatusMeta(status: string): TraceStatusMeta {
  return OUTPUT_STATUS_META[status] ?? { label: status, color: "default", hex: "#8c8c8c" }
}

export function formatTraceTime(ms: number): string {
  if (!ms) return "-"
  const d = new Date(ms)
  const pad = (n: number, len = 2) => String(n).padStart(len, "0")
  return `${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}.${pad(d.getMilliseconds(), 3)}`
}

export function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`
}
