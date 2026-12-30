import { useAppStore } from "@/core/store/app"
import type { ApiEnvelope } from "./types"

export class DebugApiError extends Error {
  readonly status: number
  readonly details?: Record<string, unknown>

  constructor(message: string, status: number, details?: Record<string, unknown>) {
    super(message)
    this.name = "DebugApiError"
    this.status = status
    this.details = details
  }
}

export interface DebugApiConnectionHint {
  alertType: "warning" | "error"
  title: string
  tagText: string
  tagColor: "warning" | "error"
}

/** 依据代理层返回的错误码区分「ADB 已连但调试 API 未开/已过期」与普通连接异常。 */
export function getDebugApiConnectionHint(error: unknown): DebugApiConnectionHint | null {
  if (!(error instanceof DebugApiError)) return null
  const code = error.details?.code
  if (code === "ADB_DEBUG_API_DISABLED") {
    return {
      alertType: "warning",
      title: "ADB 已连接，但远程调试 API 未开启",
      tagText: "调试 API 未开启",
      tagColor: "warning",
    }
  }
  if (code === "ADB_DEBUG_API_EXPIRED") {
    return {
      alertType: "warning",
      title: "ADB 已连接，但远程调试 API 已过期",
      tagText: "调试 API 已过期",
      tagColor: "warning",
    }
  }
  if (code === "ADB_DEBUG_API_UNREACHABLE") {
    return {
      alertType: "warning",
      title: "ADB 已连接，但手机调试 API 未响应",
      tagText: "调试 API 未响应",
      tagColor: "warning",
    }
  }
  return null
}

const DEFAULT_TIMEOUT_MS = 15_000

export interface RequestOptions {
  method?: "GET" | "POST"
  query?: Record<string, string | number | boolean | undefined | null>
  body?: unknown
  tokenOverride?: string
  signal?: AbortSignal
  timeoutMs?: number
}

export interface RawFetchInit extends RequestInit {
  timeoutMs?: number
}

/**
 * 统一处理二进制/流式调试 API 请求（附加 Bearer Token、可选超时与 AbortSignal 组合、强制认证态熔断与 401 统一弹窗）。
 */
export async function debugRawFetch(input: string, init: RawFetchInit = {}): Promise<Response> {
  const appState = useAppStore.getState()
  if (appState.authRequired) {
    throw new DebugApiError("未授权：请检查或重新输入调试 Token", 401)
  }
  const { timeoutMs = 0, signal, ...fetchInit } = init
  const token = appState.token.trim()
  const headers = new Headers(fetchInit.headers)
  if (token) {
    headers.set("Authorization", `Bearer ${token}`)
  }

  let response: Response
  if (timeoutMs > 0) {
    const controller = new AbortController()
    let timedOut = false
    const onExternalAbort = () => controller.abort(signal?.reason)
    if (signal) {
      if (signal.aborted) {
        controller.abort(signal.reason)
      } else {
        signal.addEventListener("abort", onExternalAbort, { once: true })
      }
    }
    const timer = window.setTimeout(() => {
      timedOut = true
      controller.abort()
    }, timeoutMs)
    try {
      response = await fetch(input, { ...fetchInit, headers, signal: controller.signal })
    } catch (err) {
      if (signal?.aborted && !timedOut) throw err
      if (timedOut) {
        throw new DebugApiError(`请求超时 (${Math.round(timeoutMs / 1000)}s)，请检查设备连接`, 0)
      }
      throw new DebugApiError(
        `无法连接到调试服务: ${err instanceof Error ? err.message : String(err)}`,
        0,
      )
    } finally {
      window.clearTimeout(timer)
      signal?.removeEventListener("abort", onExternalAbort)
    }
  } else {
    response = await fetch(input, { ...fetchInit, headers, signal })
  }

  if (response.status === 401) {
    useAppStore.getState().requireAuth()
    throw new DebugApiError("未授权：请检查或重新输入调试 Token", 401)
  }
  return response
}

/**
 * 统一请求调试 API（自动附加 Bearer Token、超时与 AbortSignal 取消、解析 {ok, data, error, details} 信封，
 * 并在 401 时触发强制认证弹窗）。
 */
export async function debugRequest<T>(path: string, options: RequestOptions = {}): Promise<T> {
  const {
    method = "GET",
    query,
    body,
    tokenOverride,
    signal,
    timeoutMs = DEFAULT_TIMEOUT_MS,
  } = options
  const appState = useAppStore.getState()
  if (!tokenOverride && appState.authRequired) {
    // 处于强制认证态时统一熔断非校验请求，避免后台轮询反复向手机发送 401 请求
    throw new DebugApiError("未授权：请检查或重新输入调试 Token", 401)
  }
  const token = (tokenOverride ?? appState.token).trim()

  const search = new URLSearchParams()
  if (query) {
    for (const [k, v] of Object.entries(query)) {
      if (v !== undefined && v !== null && v !== "") {
        search.set(k, String(v))
      }
    }
  }
  const qs = search.toString()
  const url = qs ? `${path}?${qs}` : path

  const headers: Record<string, string> = {
    Accept: "application/json",
  }
  if (token) {
    headers.Authorization = `Bearer ${token}`
  }

  let payload: string | undefined
  if (body !== undefined) {
    if (typeof body === "string") {
      headers["Content-Type"] = "text/plain; charset=utf-8"
      payload = body
    } else {
      headers["Content-Type"] = "application/json; charset=utf-8"
      payload = JSON.stringify(body)
    }
  }

  const controller = new AbortController()
  let timedOut = false
  const onExternalAbort = () => controller.abort(signal?.reason)
  if (signal) {
    if (signal.aborted) {
      controller.abort(signal.reason)
    } else {
      signal.addEventListener("abort", onExternalAbort, { once: true })
    }
  }
  const timer =
    timeoutMs > 0
      ? window.setTimeout(() => {
          timedOut = true
          controller.abort()
        }, timeoutMs)
      : null

  let response: Response
  try {
    response = await fetch(url, { method, headers, body: payload, signal: controller.signal })
  } catch (err) {
    if (signal?.aborted && !timedOut) {
      throw err
    }
    if (timedOut) {
      throw new DebugApiError(`请求超时 (${Math.round(timeoutMs / 1000)}s)，请检查设备连接`, 0)
    }
    throw new DebugApiError(
      `无法连接到调试服务: ${err instanceof Error ? err.message : String(err)}`,
      0,
    )
  } finally {
    if (timer !== null) window.clearTimeout(timer)
    signal?.removeEventListener("abort", onExternalAbort)
  }

  if (response.status === 401) {
    if (!tokenOverride) {
      useAppStore.getState().requireAuth()
    }
    throw new DebugApiError("未授权：请检查或重新输入调试 Token", 401)
  }

  let envelope: ApiEnvelope<T>
  try {
    envelope = (await response.json()) as ApiEnvelope<T>
  } catch {
    throw new DebugApiError(
      response.status >= 500
        ? `调试服务不可达或代理连接失败 (HTTP ${response.status})`
        : `响应解析失败 (HTTP ${response.status})`,
      response.status,
    )
  }

  if (!response.ok || !envelope.ok || envelope.data === undefined) {
    throw new DebugApiError(
      envelope.error || `请求失败 (HTTP ${response.status})`,
      response.status,
      envelope.details,
    )
  }

  return envelope.data
}
