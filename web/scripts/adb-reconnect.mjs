/**
 * ADB 设备发现、TCP 快速预检、智能优先级排序与断线自动重连。
 *
 * 优先级策略：
 * 1. USB 直连设备（序列号不含 ":"）
 * 2. 局域网/非回环网络 ADB 设备（如 10.x.x.x:5555、192.168.x.x:5555）
 * 3. 本机回环转发 ADB 设备（如默认的 127.0.0.1:15553 或界面动态修改的转发端口）
 */
import { execFile } from "node:child_process"
import net from "node:net"

export const DEFAULT_ADB_CONNECT_TARGET = "127.0.0.1:15553"
export const MAX_ADB_TARGETS = 10
const ADB_CMD_TIMEOUT_MS = 4000
const TCP_PROBE_TIMEOUT_MS = 500
const HOST_PORT_PATTERN = /^[a-zA-Z0-9][a-zA-Z0-9._-]*:\d{1,5}$/

export function runAdbAsync(args, timeoutMs = ADB_CMD_TIMEOUT_MS) {
  return new Promise((resolveResult) => {
    execFile("adb", args, { encoding: "utf-8", timeout: timeoutMs }, (error, stdout, stderr) => {
      resolveResult({
        ok: !error,
        stdout: stdout || "",
        stderr: stderr || "",
        error: error ? error.message : "",
      })
    })
  })
}

/** 解析 `adb devices` 输出为 `{ serial, state }[]`。 */
export function parseAdbDevices(stdout) {
  return (stdout || "")
    .split(/\r?\n/)
    .slice(1)
    .map((line) => line.trim())
    .filter(Boolean)
    .map((line) => line.split(/\s+/))
    .filter((parts) => parts.length >= 2)
    .map((parts) => ({ serial: parts[0], state: parts[1] }))
}

/**
 * 规范化单个 ADB 目标地址：
 * - 纯数字端口（如 "15553"）自动补全为 "127.0.0.1:15553"
 * - 合法 "host:port" 原样保留（校验端口 1-65535）
 * - 非法输入返回空字符串
 */
export function normalizeAdbTarget(raw) {
  const cleaned = String(raw || "").trim()
  if (!cleaned) return ""
  if (/^\d{1,5}$/.test(cleaned)) {
    const port = Number(cleaned)
    return port >= 1 && port <= 65535 ? `127.0.0.1:${port}` : ""
  }
  if (!HOST_PORT_PATTERN.test(cleaned)) return ""
  const idx = cleaned.lastIndexOf(":")
  const host = cleaned.slice(0, idx)
  const port = Number(cleaned.slice(idx + 1))
  if (!host || !Number.isInteger(port) || port < 1 || port > 65535) return ""
  return `${host}:${port}`
}

/** 解析逗号/空格/换行分隔的 ADB 目标列表并去重（支持最大数量上限）。 */
export function parseAdbTargetList(input, maxTargets = MAX_ADB_TARGETS) {
  const parts = Array.isArray(input)
    ? input
    : String(input || "")
        .split(/[\s,;]+/)
        .filter(Boolean)
  const seen = new Set()
  const result = []
  for (const raw of parts) {
    const normalized = normalizeAdbTarget(raw)
    if (normalized && !seen.has(normalized)) {
      seen.add(normalized)
      result.push(normalized)
      if (maxTargets > 0 && result.length >= maxTargets) break
    }
  }
  return result
}

export function isLoopbackTarget(serial) {
  const s = String(serial || "").toLowerCase()
  return s.startsWith("127.") || s.startsWith("localhost:") || s.startsWith("[::1]:")
}

function getSerialPriority(serial, configuredTargets) {
  // 0: USB 直连；1: 局域网非回环网络设备；2: 用户显式配置的回环转发目标；3: 其它回环设备
  if (!serial.includes(":")) return 0
  if (!isLoopbackTarget(serial)) return 1
  if (configuredTargets.includes(serial)) return 2
  return 3
}

/** 对在线 ADB 序列号按「USB > 局域网直连 > 本机转发」排序。 */
export function sortAdbSerials(serials, configuredTargets = []) {
  return [...serials].sort((a, b) => {
    const pa = getSerialPriority(a, configuredTargets)
    const pb = getSerialPriority(b, configuredTargets)
    if (pa !== pb) return pa - pb
    const ia = configuredTargets.indexOf(a)
    const ib = configuredTargets.indexOf(b)
    if (ia !== -1 && ib !== -1) return ia - ib
    if (ia !== -1) return -1
    if (ib !== -1) return 1
    return a.localeCompare(b)
  })
}

/** 从环境变量 / .fg-debug.env 解析初始 ADB 自动重连配置（默认 127.0.0.1:15553）。 */
export function resolveInitialAdbReconnectConfig(env = {}, repoDebugEnv = {}) {
  const rawEnabled = String(
    env.FG_ADB_AUTO_CONNECT ?? repoDebugEnv.FG_ADB_AUTO_CONNECT ?? "true",
  ).trim()
  const adbAutoConnect = !["0", "false", "no", "off"].includes(rawEnabled.toLowerCase())

  const rawTargets = String(env.FG_ADB_CONNECT ?? repoDebugEnv.FG_ADB_CONNECT ?? "").trim()
  let adbTargets = parseAdbTargetList(rawTargets)

  if (adbTargets.length === 0) {
    const serialHint = String(env.FG_ADB_SERIAL ?? repoDebugEnv.FG_ADB_SERIAL ?? "").trim()
    if (serialHint.includes(":")) {
      adbTargets = parseAdbTargetList(serialHint)
    }
  }

  if (adbTargets.length === 0) {
    adbTargets = [DEFAULT_ADB_CONNECT_TARGET]
  }

  return { adbAutoConnect, adbTargets }
}

/** 轻量 TCP 端口连通性预检，避免对不可达 IP 调用 `adb connect` 长时间阻塞。 */
export function probeTcpReachable(hostPort, timeoutMs = TCP_PROBE_TIMEOUT_MS) {
  return new Promise((resolveReachable) => {
    const idx = hostPort.lastIndexOf(":")
    if (idx <= 0) {
      resolveReachable(false)
      return
    }
    const host = hostPort.slice(0, idx)
    const port = Number(hostPort.slice(idx + 1))
    if (!host || !Number.isInteger(port) || port < 1 || port > 65535) {
      resolveReachable(false)
      return
    }

    let settled = false
    const socket = net.createConnection({ host, port })
    const finish = (reachable) => {
      if (!settled) {
        settled = true
        socket.destroy()
        resolveReachable(reachable)
      }
    }

    socket.setTimeout(timeoutMs)
    socket.once("connect", () => finish(true))
    socket.once("timeout", () => finish(false))
    socket.once("error", () => finish(false))
  })
}

/**
 * 构建完整重连候选清单：
 * 1. 用户配置的目标（先非回环局域网地址，再回环转发地址）
 * 2. 最近从手机 `/api/debug/status` 获知的局域网 IP 的 `:5555`（同局域网自动直连）
 */
export function buildReconnectCandidates(adbTargets = [], knownLanIps = []) {
  const lanCandidates = []
  const loopbackCandidates = []
  const seen = new Set()

  const add = (addr) => {
    const normalized = normalizeAdbTarget(addr)
    if (!normalized || seen.has(normalized)) return
    seen.add(normalized)
    if (isLoopbackTarget(normalized)) {
      loopbackCandidates.push(normalized)
    } else {
      lanCandidates.push(normalized)
    }
  }

  for (const target of adbTargets) add(target)
  for (const ip of knownLanIps) {
    if (ip && !ip.startsWith("127.")) {
      add(`${ip}:5555`)
    }
  }

  return [...lanCandidates, ...loopbackCandidates]
}

/**
 * 对离线或未连接的 TCP 可达候选执行 `adb connect` 自愈。
 * 返回最新在线设备列表与本次触发的重连结果日志。
 */
export async function ensureAdbConnected({
  adbAutoConnect = true,
  adbTargets = [DEFAULT_ADB_CONNECT_TARGET],
  knownLanIps = [],
  preferredSerial = "",
  forceReconnect = false,
} = {}) {
  const devRes = await runAdbAsync(["devices"])
  if (!devRes.ok) {
    return { devices: [], onlineSerials: [], reconnected: [] }
  }

  let devices = parseAdbDevices(devRes.stdout)
  const deviceMap = new Map(devices.map((d) => [d.serial, d.state]))
  const onlineBefore = devices.filter((d) => d.state === "device").map((d) => d.serial)

  if (!adbAutoConnect) {
    const filtered = preferredSerial
      ? onlineBefore.filter((s) => s === preferredSerial)
      : sortAdbSerials(onlineBefore, adbTargets)
    return { devices, onlineSerials: filtered, reconnected: [] }
  }

  // 若已有在线设备且未要求强制重探（例如当前已有健康设备），仅当无在线设备或强制重探时才尝试补连候选
  const needReconnect = forceReconnect || onlineBefore.length === 0
  const reconnected = []

  if (needReconnect) {
    const candidates = buildReconnectCandidates(adbTargets, knownLanIps)
    const pendingCandidates = candidates.filter((addr) => deviceMap.get(addr) !== "device")

    if (pendingCandidates.length > 0) {
      // 并发做 500ms TCP 预检，只对真正可达的端口发起 adb connect
      const reachability = await Promise.all(
        pendingCandidates.map(async (addr) => ({
          addr,
          reachable: await probeTcpReachable(addr),
        })),
      )

      for (const { addr, reachable } of reachability) {
        if (!reachable) continue
        if (deviceMap.get(addr) === "offline") {
          await runAdbAsync(["disconnect", addr])
        }
        const connRes = await runAdbAsync(["connect", addr], 5000)
        const combined = `${connRes.stdout} ${connRes.stderr}`.trim()
        if (connRes.ok && /connected to|already connected/i.test(combined)) {
          reconnected.push(addr)
        }
      }

      if (reconnected.length > 0) {
        const refreshed = await runAdbAsync(["devices"])
        if (refreshed.ok) {
          devices = parseAdbDevices(refreshed.stdout)
        }
      }
    }
  }

  const onlineAll = devices.filter((d) => d.state === "device").map((d) => d.serial)
  const onlineSerials = preferredSerial
    ? onlineAll.filter((s) => s === preferredSerial)
    : sortAdbSerials(onlineAll, adbTargets)

  return { devices, onlineSerials, reconnected }
}
