export function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(2)} MB`
  return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`
}

export function delayColor(delay: number | null, alive: boolean): string {
  if (!alive) return "red"
  if (delay == null) return "default"
  if (delay < 300) return "green"
  if (delay < 800) return "orange"
  return "red"
}
