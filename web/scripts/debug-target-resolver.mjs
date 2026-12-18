/**
 * 调试 API 目标解析、ADB 调试状态诊断与错误响应构造模块。
 *
 * 自动识别与故障切换策略：
 * - 若显式指定了环境变量 `VITE_PROXY_TARGET` / `FG_DEBUG_URL`（非 "auto"）：
 *   优先探测该 IP+端口；若不可达且未禁用 ADB，则自动回退至在线 ADB 端口转发。
 * - 若未显式指定（或设为 "auto"）：
 *   优先检测在线 ADB 设备，读取持久化调试端口并自动建立 `adb forward`；
 *   若无可用 ADB 设备或不可达，则回退至仓库根目录 `.fg-debug.env` 的 `FG_DEBUG_URL` → `FG_DEBUG_PORT` → 默认本地端口。
 */
import { spawnSync } from "node:child_process"
import { existsSync, readFileSync } from "node:fs"
import { resolve } from "node:path"
import {
  ensureAdbConnected,
  parseAdbDevices,
  resolveInitialAdbReconnectConfig,
  runAdbAsync,
  sortAdbSerials,
} from "./adb-reconnect.mjs"
import { probeDebugTargetHealth } from "./debug-proxy-http.mjs"

const DEFAULT_DEBUG_PACKAGE = "info.loveyu.mfca.debug"
const DEFAULT_DEBUG_PORT = 27345
const ADB_TIMEOUT_MS = 3000
const ANDROID_PACKAGE_PATTERN = /^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$/

export function sanitizeDebugPackage(raw) {
  const trimmed = String(raw || "").trim()
  return ANDROID_PACKAGE_PATTERN.test(trimmed) ? trimmed : DEFAULT_DEBUG_PACKAGE
}

/** 从仓库根目录 `.fg-debug.env` 解析本地调试配置（与 scripts/fg-debug.py 共享）。 */
export function loadRepoDebugEnv(repoRoot) {
  const envFile = resolve(repoRoot, ".fg-debug.env")
  if (!existsSync(envFile)) return {}
  let content = ""
  try {
    content = readFileSync(envFile, "utf-8")
  } catch {
    return {}
  }
  const result = {}
  const lines = content.split(/\r?\n/)
  for (const raw of lines) {
    const line = raw.trim()
    if (!line || line.startsWith("#")) continue
    const cleaned = line.startsWith("export ") ? line.slice(7).trim() : line
    const idx = cleaned.indexOf("=")
    if (idx <= 0) continue
    const key = cleaned.slice(0, idx).trim()
    const value = cleaned
      .slice(idx + 1)
      .trim()
      .replace(/^["']|["']$/g, "")
    if (key) result[key] = value
  }
  return result
}

function normalizeUrl(raw) {
  const trimmed = String(raw || "").trim()
  if (!trimmed) return ""
  const withScheme = /^https?:\/\//i.test(trimmed) ? trimmed : `http://${trimmed}`
  return withScheme.replace(/\/+$/, "")
}

function parsePort(raw) {
  const n = Number(String(raw || "").trim())
  return Number.isInteger(n) && n > 0 && n <= 65535 ? n : 0
}

function pickOnlineSerial(stdout, preferredSerial, configuredTargets = []) {
  const serials = parseAdbDevices(stdout)
    .filter((d) => d.state === "device")
    .map((d) => d.serial)

  if (serials.length === 0) return null
  if (preferredSerial) {
    return serials.includes(preferredSerial) ? preferredSerial : null
  }
  return sortAdbSerials(serials, configuredTargets)[0] || null
}

function parsePrefsXml(xml) {
  const content = String(xml || "")
  if (!content.includes("<map")) return null
  const portMatch = content.match(/name="debug_api_port"\s+value="(\d+)"/)
  const expiresMatch = content.match(/name="debug_api_expires_at_ms"\s+value="(\d+)"/)
  const tokenMatch = content.match(/name="debug_api_token"[^>]*>([^<]*)<\/string>/)
  const port = portMatch ? Number(portMatch[1]) : 0
  const expiresAtMs = expiresMatch ? Number(expiresMatch[1]) : 0
  const token = tokenMatch ? tokenMatch[1].trim() : ""
  return {
    port: Number.isInteger(port) && port > 0 && port <= 65535 ? port : 0,
    expiresAtMs: Number.isFinite(expiresAtMs) && expiresAtMs > 0 ? expiresAtMs : 0,
    token,
  }
}

/**
 * 依据手机端 `mfca_prefs.xml` 判断远程调试 API 状态：
 * - `disabled`: 从未开启、手动关闭或已自动关闭（`debug_api_expires_at_ms <= 0` 或 prefs 文件尚未创建）
 * - `expired`: 配置中仍有历史到期时间，但已超过当前时间
 * - `enabled`: 配置处于有效期内（若仍无法访问，多为 App 未启动或服务异常退出）
 * - `unknown`: 无法通过 `run-as` 读取配置（例如非 debuggable 包或未安装）
 */
function classifyAdbDebugApiState({ prefOk, prefOutput = "", prefs, now = Date.now() }) {
  if (prefOk) {
    if (!prefs) return "unknown"
    if (prefs.port <= 0 || prefs.expiresAtMs <= 0) return "disabled"
    if (prefs.expiresAtMs <= now) return "expired"
    return "enabled"
  }
  if (/No such file or directory/i.test(prefOutput)) {
    return "disabled"
  }
  return "unknown"
}

function buildAdbDebugApiWarning(serial, debugApiState) {
  switch (debugApiState) {
    case "disabled":
      return `已通过 ADB 连接设备 ${serial}，但手机端「远程调试 API」未开启，请在 App「设置 → 系统设置 → 远程调试 API」开启。`
    case "expired":
      return `已通过 ADB 连接设备 ${serial}，但手机端「远程调试 API」已过期，请在 App「设置 → 系统设置 → 远程调试 API」重新开启。`
    case "enabled":
      return `已通过 ADB 连接设备 ${serial}，但手机端调试 API 服务未响应（App 可能未启动或已退出），请打开 FlowGate 并确认「设置 → 系统设置 → 远程调试 API」处于开启状态。`
    default:
      return `已通过 ADB 连接设备 ${serial}，但无法连接手机端调试 API，请确认手机端已开启「设置 → 系统设置 → 远程调试 API」。`
  }
}

/** 根据当前探测状态生成代理 502 结构化错误响应，区分 ADB 已连但未开调试 API 与无设备场景。 */
export function buildProxyErrorResponse(state, targetBase, err) {
  const errMsg = err instanceof Error ? err.message : err ? String(err) : ""
  const effectiveTarget = state?.target || targetBase || ""

  if (state?.mode === "adb" && state.serial) {
    const debugApiState = state.debugApiState || "unknown"
    if (debugApiState === "disabled") {
      return {
        ok: false,
        error: `已通过 ADB 连接设备 (${state.serial})，但手机端「远程调试 API」未开启。请在手机 App「设置 → 系统设置 → 远程调试 API」中开启开关后重试。`,
        details: {
          code: "ADB_DEBUG_API_DISABLED",
          serial: state.serial,
          target: effectiveTarget,
          debugApiState,
        },
      }
    }
    if (debugApiState === "expired") {
      return {
        ok: false,
        error: `已通过 ADB 连接设备 (${state.serial})，但手机端「远程调试 API」已过期关闭。请在手机 App「设置 → 系统设置 → 远程调试 API」中重新开启。`,
        details: {
          code: "ADB_DEBUG_API_EXPIRED",
          serial: state.serial,
          target: effectiveTarget,
          debugApiState,
        },
      }
    }
    const detailSuffix = effectiveTarget && errMsg ? ` (${effectiveTarget}: ${errMsg})` : ""
    return {
      ok: false,
      error:
        debugApiState === "enabled"
          ? `已通过 ADB 连接设备 (${state.serial})，但手机端调试 API 服务未响应${detailSuffix}。请确认 FlowGate App 已启动，且「设置 → 系统设置 → 远程调试 API」处于开启状态。`
          : `已通过 ADB 连接设备 (${state.serial})，但无法连接手机端调试 API${detailSuffix}。请确认手机端已开启「设置 → 系统设置 → 远程调试 API」。`,
      details: {
        code: "ADB_DEBUG_API_UNREACHABLE",
        serial: state.serial,
        target: effectiveTarget,
        debugApiState,
      },
    }
  }

  if (state?.mode === "adb-error") {
    return {
      ok: false,
      error:
        state.warning ||
        `ADB 端口转发失败 (${effectiveTarget || state.serial || "unknown"})${errMsg ? `: ${errMsg}` : ""}。请检查 USB/无线 ADB 连接后重试。`,
      details: {
        code: "ADB_FORWARD_FAILED",
        serial: state.serial || null,
        target: effectiveTarget,
      },
    }
  }

  const targetHint = effectiveTarget ? ` (${effectiveTarget})` : ""
  const reasonHint = errMsg ? `: ${errMsg}` : ""
  if (state?.mode === "default") {
    return {
      ok: false,
      error: `无法连接手机调试 API${targetHint}${reasonHint}。未检测到在线 ADB 设备，请检查 USB/无线 ADB 连接，或在手机端开启「远程调试 API」。`,
      details: {
        code: "NO_ADB_DEVICE",
        target: effectiveTarget,
      },
    }
  }

  return {
    ok: false,
    error: `无法连接手机调试 API${targetHint}${reasonHint}。已触发自动探测，请稍后重试或确认手机端已开启「远程调试 API」。`,
    details: {
      code: "DEBUG_API_UNREACHABLE",
      target: effectiveTarget,
    },
  }
}

function runAdbSync(args) {
  return spawnSync("adb", args, {
    encoding: "utf-8",
    timeout: ADB_TIMEOUT_MS,
  })
}

function isAdbEnabled(env, repoDebugEnv) {
  const disableAdb = (env.FG_DISABLE_ADB || repoDebugEnv.FG_DISABLE_ADB || "").trim()
  return !["1", "true", "yes"].includes(disableAdb.toLowerCase())
}

/** 同步解析初始代理目标（供 dev-tmux 启动提示等同步场景使用）。 */
export function resolveDebugProxyTarget({ env = {}, repoRoot, setupForward = true }) {
  const repoDebugEnv = loadRepoDebugEnv(repoRoot)
  const explicitUrl = (env.VITE_PROXY_TARGET || env.FG_DEBUG_URL || "").trim()

  if (explicitUrl && explicitUrl.toLowerCase() !== "auto") {
    const target = normalizeUrl(explicitUrl)
    return { target, mode: "url", summary: `${target}（直连）` }
  }

  if (isAdbEnabled(env, repoDebugEnv)) {
    const preferredSerial = (env.FG_ADB_SERIAL || repoDebugEnv.FG_ADB_SERIAL || "").trim()
    const { adbTargets } = resolveInitialAdbReconnectConfig(env, repoDebugEnv)
    const devRes = runAdbSync(["devices"])
    const serial =
      !devRes.error && devRes.status === 0
        ? pickOnlineSerial(devRes.stdout, preferredSerial, adbTargets)
        : null
    if (serial) {
      const pkg = sanitizeDebugPackage(env.FG_DEBUG_PACKAGE || repoDebugEnv.FG_DEBUG_PACKAGE)
      const envPort = parsePort(env.FG_DEBUG_PORT || repoDebugEnv.FG_DEBUG_PORT)
      const prefRes = runAdbSync([
        "-s",
        serial,
        "shell",
        "run-as",
        pkg,
        "cat",
        "shared_prefs/mfca_prefs.xml",
      ])
      const prefOk = !prefRes.error && prefRes.status === 0
      const prefs = prefOk ? parsePrefsXml(prefRes.stdout) : null
      const debugApiState = classifyAdbDebugApiState({
        prefOk,
        prefOutput: `${prefRes.stdout || ""}\n${prefRes.stderr || ""}`,
        prefs,
      })
      const port = envPort || prefs?.port || 0
      if (port > 0) {
        const target = `http://127.0.0.1:${port}`
        if (setupForward) {
          const fwdRes = runAdbSync(["-s", serial, "forward", `tcp:${port}`, `tcp:${port}`])
          if (fwdRes.error || fwdRes.status !== 0) {
            const msg = (fwdRes.stderr || fwdRes.stdout || fwdRes.error?.message || "unknown").trim()
            return {
              target,
              mode: "adb-error",
              serial,
              port,
              debugApiState,
              summary: `${target}（ADB 转发失败: ${msg}）`,
              warning: `ADB 端口转发失败（设备 ${serial}, 端口 ${port}）: ${msg}`,
            }
          }
        }
        return {
          target,
          mode: "adb",
          serial,
          port,
          token: prefs?.token || "",
          debugApiState,
          summary: `${target}（ADB 自动转发，设备 ${serial}）`,
          warning:
            debugApiState === "disabled" || debugApiState === "expired"
              ? buildAdbDebugApiWarning(serial, debugApiState)
              : undefined,
        }
      }
      return {
        target: "",
        mode: "adb",
        serial,
        port: 0,
        token: prefs?.token || "",
        debugApiState,
        summary: `ADB 设备 ${serial}（远程调试 API 未开启）`,
        warning: buildAdbDebugApiWarning(serial, debugApiState),
      }
    }
  }

  const repoUrl = normalizeUrl(repoDebugEnv.FG_DEBUG_URL)
  if (repoUrl) {
    return { target: repoUrl, mode: "env-url", summary: `${repoUrl}（.fg-debug.env 直连）` }
  }

  const fallbackPort = parsePort(env.FG_DEBUG_PORT || repoDebugEnv.FG_DEBUG_PORT) || DEFAULT_DEBUG_PORT
  const target = `http://127.0.0.1:${fallbackPort}`
  return { target, mode: "default", port: fallbackPort, summary: `${target}（默认本地端口）` }
}

async function resolveAdbSerialCandidate(serial, env, repoDebugEnv) {
  const pkg = sanitizeDebugPackage(env.FG_DEBUG_PACKAGE || repoDebugEnv.FG_DEBUG_PACKAGE)
  const envPort = parsePort(env.FG_DEBUG_PORT || repoDebugEnv.FG_DEBUG_PORT)
  const prefRes = await runAdbAsync([
    "-s",
    serial,
    "shell",
    "run-as",
    pkg,
    "cat",
    "shared_prefs/mfca_prefs.xml",
  ])
  const prefs = prefRes.ok ? parsePrefsXml(prefRes.stdout) : null
  const debugApiState = classifyAdbDebugApiState({
    prefOk: prefRes.ok,
    prefOutput: `${prefRes.stdout || ""}\n${prefRes.stderr || ""}`,
    prefs,
  })
  const port = envPort || prefs?.port || 0
  if (port <= 0) {
    return {
      target: "",
      mode: "adb",
      serial,
      port: 0,
      token: prefs?.token || "",
      debugApiState,
      summary: `ADB 设备 ${serial}（远程调试 API 未开启）`,
      warning: buildAdbDebugApiWarning(serial, debugApiState),
    }
  }

  const target = `http://127.0.0.1:${port}`
  const fwdRes = await runAdbAsync(["-s", serial, "forward", `tcp:${port}`, `tcp:${port}`])
  if (!fwdRes.ok) {
    const msg = (fwdRes.stderr || fwdRes.stdout || fwdRes.error || "unknown").trim()
    return {
      target,
      mode: "adb-error",
      serial,
      port,
      debugApiState,
      summary: `${target}（ADB 转发失败: ${msg}）`,
      warning: `ADB 端口转发失败（设备 ${serial}, 端口 ${port}）: ${msg}`,
    }
  }

  return {
    target,
    mode: "adb",
    serial,
    port,
    token: prefs?.token || "",
    debugApiState,
    summary: `${target}（ADB 自动转发，设备 ${serial}）`,
    warning: buildAdbDebugApiWarning(serial, debugApiState),
  }
}

/**
 * 异步自动探测当前可用的最佳代理目标（按优先级尝试健康探测，全部不可达时保留首选候选）。
 * 支持多 ADB 设备优先级（USB > 局域网直连 > 本机转发）与断线自动 `adb connect`。
 */
export async function probeBestDebugTarget({
  env = {},
  repoRoot,
  adbReconnectConfig,
  forceReconnect = false,
}) {
  const repoDebugEnv = loadRepoDebugEnv(repoRoot)
  const explicitRaw = (env.VITE_PROXY_TARGET || env.FG_DEBUG_URL || "").trim()
  const hasExplicitUrl = Boolean(explicitRaw && explicitRaw.toLowerCase() !== "auto")

  const initialReconnect = adbReconnectConfig || resolveInitialAdbReconnectConfig(env, repoDebugEnv)
  let adbDevices = []
  let reconnected = []
  let firstUnhealthy = null

  const tryCandidate = async (candidate) => {
    if (!candidate) return null
    if (!firstUnhealthy) firstUnhealthy = candidate
    if (!candidate.target || candidate.mode === "adb-error") return null
    if (await probeDebugTargetHealth(candidate.target)) {
      return { ...candidate, healthy: true, warning: undefined, adbDevices, reconnected }
    }
    return null
  }

  // 1. 若命令行/web/.env 显式指定了 IP+端口，优先探测该直连地址
  if (hasExplicitUrl) {
    const target = normalizeUrl(explicitRaw)
    const hit = await tryCandidate({ target, mode: "url", summary: `${target}（直连）` })
    if (hit) return hit
  }

  // 2. 自动识别/重连 ADB 设备，按 USB > 局域网 > 回环转发 顺序逐个建立转发并探活
  if (isAdbEnabled(env, repoDebugEnv)) {
    const preferredSerial = (env.FG_ADB_SERIAL || repoDebugEnv.FG_ADB_SERIAL || "").trim()
    const adbState = await ensureAdbConnected({
      adbAutoConnect: initialReconnect.adbAutoConnect,
      adbTargets: initialReconnect.adbTargets,
      knownLanIps: initialReconnect.knownLanIps || [],
      preferredSerial,
      forceReconnect,
    })
    adbDevices = adbState.devices
    reconnected = adbState.reconnected

    for (const serial of adbState.onlineSerials) {
      const candidate = await resolveAdbSerialCandidate(serial, env, repoDebugEnv)
      const hit = await tryCandidate(candidate)
      if (hit) return hit
    }
  }

  // 3. 回退到 .fg-debug.env 中配置的 IP+端口（每次重读，修改文件无需重启 Vite）
  const repoUrl = normalizeUrl(repoDebugEnv.FG_DEBUG_URL)
  if (repoUrl) {
    const hit = await tryCandidate({
      target: repoUrl,
      mode: "env-url",
      summary: `${repoUrl}（.fg-debug.env 直连）`,
    })
    if (hit) return hit
  }

  // 4. 兜底本地端口
  const fallbackPort = parsePort(env.FG_DEBUG_PORT || repoDebugEnv.FG_DEBUG_PORT) || DEFAULT_DEBUG_PORT
  const fallbackTarget = `http://127.0.0.1:${fallbackPort}`
  const fallbackCandidate = {
    target: fallbackTarget,
    mode: "default",
    port: fallbackPort,
    summary: `${fallbackTarget}（默认本地端口）`,
  }
  const hit = await tryCandidate(fallbackCandidate)
  if (hit) return hit

  return { ...(firstUnhealthy || fallbackCandidate), healthy: false, adbDevices, reconnected }
}
