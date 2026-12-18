import type { Plugin } from "vite"

export type AdbDebugApiState = "disabled" | "expired" | "enabled" | "unknown"

export interface AdbDeviceEntry {
  serial: string
  state: string
}

export interface AdbReconnectConfig {
  adbAutoConnect?: boolean
  adbTargets?: string[]
  knownLanIps?: string[]
}

export interface DebugProxyResolution {
  target: string
  mode: "url" | "adb" | "adb-error" | "env-url" | "default"
  serial?: string
  port?: number
  token?: string
  debugApiState?: AdbDebugApiState
  adbDevices?: AdbDeviceEntry[]
  reconnected?: string[]
  summary: string
  warning?: string
  healthy?: boolean
}

export function detectLocalNonLoopbackIp(): string

export function loadRepoDebugEnv(repoRoot: string): Record<string, string>

export function resolveDebugProxyTarget(options: {
  env?: Record<string, string | undefined>
  repoRoot: string
  setupForward?: boolean
}): DebugProxyResolution

export function probeDebugTargetHealth(targetUrl: string, timeoutMs?: number): Promise<boolean>

export function probeBestDebugTarget(options: {
  env?: Record<string, string | undefined>
  repoRoot: string
  adbReconnectConfig?: AdbReconnectConfig
  forceReconnect?: boolean
}): Promise<DebugProxyResolution & { healthy: boolean }>

export function createDebugProxyPlugin(options: {
  env?: Record<string, string | undefined>
  repoRoot: string
  intervalMs?: number
}): Plugin
