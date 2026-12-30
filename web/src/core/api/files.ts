import { DebugApiError, debugRawFetch, debugRequest } from "./client"
import type { ApiEnvelope } from "./types"

export interface DebugFileRoot {
  key: string
  label: string
  path: string
}

export interface DebugFileItem {
  name: string
  path: string
  isDirectory: boolean
  size: number
  modifiedMs: number
}

export interface DebugFileListData {
  root: string
  path: string
  absPath: string
  exists: boolean
  roots: DebugFileRoot[]
  items: DebugFileItem[]
}

export interface DebugFileUploadResult {
  root: string
  path: string
  absPath: string
  size: number
  modifiedMs: number
}

export async function listDebugFiles(
  root: string,
  path: string,
  signal?: AbortSignal,
): Promise<DebugFileListData> {
  return debugRequest<DebugFileListData>("/api/debug/files/list", {
    query: { root, path },
    signal,
  })
}

export async function deleteDebugFile(
  root: string,
  path: string,
): Promise<{ root: string; path: string; deleted: boolean }> {
  return debugRequest("/api/debug/files/delete", {
    method: "POST",
    body: { root, path },
  })
}

export const MAX_DEBUG_UPLOAD_BYTES = 256 * 1024 * 1024
const TRANSFER_TIMEOUT_MS = 120_000
const BLOB_REVOKE_DELAY_MS = 60_000

export async function uploadDebugFile(
  root: string,
  path: string,
  file: File,
): Promise<DebugFileUploadResult> {
  const qs = new URLSearchParams({ root, path }).toString()
  const res = await debugRawFetch(`/api/debug/files/upload?${qs}`, {
    method: "POST",
    headers: {
      Accept: "application/json",
      "Content-Type": file.type || "application/octet-stream",
    },
    body: file,
    timeoutMs: TRANSFER_TIMEOUT_MS,
  })
  const payload = (await res.json().catch(() => null)) as ApiEnvelope<DebugFileUploadResult> | null
  if (!res.ok || !payload || !payload.ok || !payload.data) {
    throw new DebugApiError(
      payload?.error ?? `上传失败 (HTTP ${res.status})`,
      res.status,
    )
  }
  return payload.data
}

export async function downloadDebugFile(root: string, path: string, filename: string): Promise<void> {
  const qs = new URLSearchParams({ root, path }).toString()
  const res = await debugRawFetch(`/api/debug/files/download?${qs}`, {
    timeoutMs: TRANSFER_TIMEOUT_MS,
  })
  if (!res.ok) {
    const payload = (await res.json().catch(() => null)) as { error?: string } | null
    throw new DebugApiError(payload?.error || `下载失败 (HTTP ${res.status})`, res.status)
  }
  const blob = await res.blob()
  const url = URL.createObjectURL(blob)
  const a = document.createElement("a")
  a.href = url
  a.download = filename
  document.body.appendChild(a)
  a.click()
  a.remove()
  window.setTimeout(() => URL.revokeObjectURL(url), BLOB_REVOKE_DELAY_MS)
}
