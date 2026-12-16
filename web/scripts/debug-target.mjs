/**
 * 本地开发调试 API 代理目标解析与动态健康检查插件。
 *
 * 自动识别与故障切换策略：
 * - 若显式指定了环境变量 `VITE_PROXY_TARGET` / `FG_DEBUG_URL`（非 "auto"）：
 *   优先探测该 IP+端口；若不可达且未禁用 ADB，则自动回退至在线 ADB 端口转发。
 * - 若未显式指定（或设为 "auto"）：
 *   优先检测在线 ADB 设备，读取持久化调试端口并自动建立 `adb forward`；
 *   若无可用 ADB 设备或不可达，则回退至仓库根目录 `.fg-debug.env` 的 `FG_DEBUG_URL` → `FG_DEBUG_PORT` → 默认本地端口。
 * - Vite dev server 运行期间每 10 秒执行一次健康检查；当前目标不可达时自动重新探测并热切换，无需重启 Vite。
 */
import { execFile, spawnSync } from "node:child_process"
import { existsSync, readFileSync } from "node:fs"
import http from "node:http"
import https from "node:https"
import os from "node:os"
import { resolve } from "node:path"

const DEFAULT_DEBUG_PACKAGE = "info.loveyu.mfca.debug"
const DEFAULT_DEBUG_PORT = 27345
const ADB_TIMEOUT_MS = 3000
const HEALTH_PROBE_TIMEOUT_MS = 2000
const HEALTH_CHECK_INTERVAL_MS = 10_000
const AUTO_EXTEND_THRESHOLD_SEC = 10 * 60
const AUTO_EXTEND_MINUTES = 60
const AUTO_EXTEND_CHECK_INTERVAL_MS = 60_000
const AUTO_EXTEND_IDLE_TIMEOUT_MS = 6 * 60 * 60 * 1000
const PROXY_PREFIX = "/api/debug"
const HEALTH_PROBE_PATH = `${PROXY_PREFIX}/health`
const VIRTUAL_IFACE_PATTERN = /^(lo|docker|br-|veth|virbr|vmnet|vboxnet|wg|tailscale|tun|tap|utun|zt|cni|flannel|kube)/i

function normalizeIp(raw) {
  let cleaned = String(raw || "").trim()
  if (!cleaned) return ""
  if (cleaned.startsWith("::ffff:") || cleaned.startsWith("::FFFF:")) {
    cleaned = cleaned.slice(7)
  }
  const zoneIdx = cleaned.indexOf("%")
  if (zoneIdx > 0) {
    cleaned = cleaned.slice(0, zoneIdx)
  }
  return cleaned
}

function isLoopbackIp(ip) {
  const normalized = normalizeIp(ip).toLowerCase()
  if (!normalized) return true
  return (
    normalized === "::1" ||
    normalized === "0:0:0:0:0:0:0:1" ||
    normalized === "localhost" ||
    normalized.startsWith("127.")
  )
}

function isLinkLocalIp(ip) {
  const normalized = normalizeIp(ip).toLowerCase()
  return normalized.startsWith("169.254.") || normalized.startsWith("fe80:")
}

/**
 * 检测本机首选非 local（非回环/非 link-local）IP，用于 Vite 代理转发 X-Forwarded-For / X-Real-IP。
 * 优先物理网卡 IPv4，其次其他非回环 IPv4，最后回退非 link-local IPv6。
 */
export function detectLocalNonLoopbackIp() {
  const interfaces = os.networkInterfaces()
  const primaryIpv4 = []
  const fallbackIpv4 = []
  const fallbackIpv6 = []

  for (const [ifaceName, entries] of Object.entries(interfaces)) {
    if (!entries) continue
    const isVirtual = VIRTUAL_IFACE_PATTERN.test(ifaceName)
    for (const entry of entries) {
      if (!entry || entry.internal) continue
      const ip = normalizeIp(entry.address)
      if (!ip || isLoopbackIp(ip) || isLinkLocalIp(ip)) continue
      const isIpv4 = entry.family === "IPv4" || entry.family === 4
      if (isIpv4) {
        if (isVirtual) {
          fallbackIpv4.push(ip)
        } else {
          primaryIpv4.push(ip)
        }
      } else {
        fallbackIpv6.push(ip)
      }
    }
  }

  return primaryIpv4[0] || fallbackIpv4[0] || fallbackIpv6[0] || ""
}

function buildForwardedHeaders(baseHeaders, peerAddress) {
  const headers = { ...baseHeaders }
  const peerIp = normalizeIp(peerAddress)
  const effectiveIp = !isLoopbackIp(peerIp) ? peerIp : detectLocalNonLoopbackIp() || peerIp
  if (!effectiveIp) return headers

  const existingXff = String(headers["x-forwarded-for"] || "")
    .split(",")
    .map((part) => normalizeIp(part))
    .filter((ip) => ip && !isLoopbackIp(ip))

  if (existingXff.length === 0) {
    headers["x-forwarded-for"] = effectiveIp
  } else if (existingXff[existingXff.length - 1] !== effectiveIp) {
    headers["x-forwarded-for"] = `${existingXff.join(", ")}, ${effectiveIp}`
  } else {
    headers["x-forwarded-for"] = existingXff.join(", ")
  }

  const existingRealIp = normalizeIp(headers["x-real-ip"])
  if (!existingRealIp || isLoopbackIp(existingRealIp)) {
    headers["x-real-ip"] = existingXff[0] || effectiveIp
  }
  return headers
}

/** 从仓库根目录 `.fg-debug.env` 解析本地调试配置（与 scripts/fg-debug.py 共享）。 */
export function loadRepoDebugEnv(repoRoot) {
  const envFile = resolve(repoRoot, ".fg-debug.env")
  if (!existsSync(envFile)) return {}
  const result = {}
  const lines = readFileSync(envFile, "utf-8").split(/\r?\n/)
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

function pickOnlineSerial(stdout, preferredSerial) {
  const serials = (stdout || "")
    .split(/\r?\n/)
    .slice(1)
    .map((line) => line.trim())
    .filter(Boolean)
    .map((line) => line.split(/\s+/))
    .filter((parts) => parts.length >= 2 && parts[1] === "device")
    .map((parts) => parts[0])

  if (serials.length === 0) return null
  if (preferredSerial) {
    return serials.includes(preferredSerial) ? preferredSerial : null
  }
  // 优先选择 USB 设备（不带冒号），否则取首个在线设备（含无线 ADB）
  return serials.find((s) => !s.includes(":")) || serials[0]
}

function parsePrefsXml(xml) {
  const portMatch = (xml || "").match(/name="debug_api_port"\s+value="(\d+)"/)
  const expiresMatch = (xml || "").match(/name="debug_api_expires_at_ms"\s+value="(\d+)"/)
  const tokenMatch = (xml || "").match(/name="debug_api_token"[^>]*>([^<]*)<\/string>/)
  const port = portMatch ? Number(portMatch[1]) : 0
  const expiresAtMs = expiresMatch ? Number(expiresMatch[1]) : 0
  const token = tokenMatch ? tokenMatch[1].trim() : ""
  if (!Number.isInteger(port) || port <= 0) return null
  return { port, expiresAtMs, token }
}

function runAdbSync(args) {
  return spawnSync("adb", args, {
    encoding: "utf-8",
    timeout: ADB_TIMEOUT_MS,
  })
}

function runAdbAsync(args) {
  return new Promise((resolveResult) => {
    execFile("adb", args, { encoding: "utf-8", timeout: ADB_TIMEOUT_MS }, (error, stdout, stderr) => {
      resolveResult({
        ok: !error,
        stdout: stdout || "",
        stderr: stderr || "",
        error: error ? error.message : "",
      })
    })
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
    const devRes = runAdbSync(["devices"])
    const serial =
      !devRes.error && devRes.status === 0 ? pickOnlineSerial(devRes.stdout, preferredSerial) : null
    if (serial) {
      const pkg =
        (env.FG_DEBUG_PACKAGE || repoDebugEnv.FG_DEBUG_PACKAGE || "").trim() ||
        DEFAULT_DEBUG_PACKAGE
      const envPort = parsePort(env.FG_DEBUG_PORT || repoDebugEnv.FG_DEBUG_PORT)
      let prefs = null
      if (!envPort) {
        const prefRes = runAdbSync([
          "-s",
          serial,
          "shell",
          "run-as",
          pkg,
          "cat",
          "shared_prefs/mfca_prefs.xml",
        ])
        if (!prefRes.error && prefRes.status === 0) {
          prefs = parsePrefsXml(prefRes.stdout)
        }
      }
      const port = envPort || prefs?.port || 0
      if (port > 0) {
        const expired = prefs ? prefs.expiresAtMs > 0 && prefs.expiresAtMs <= Date.now() : false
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
          summary: `${target}（ADB 自动转发，设备 ${serial}）`,
          warning: expired
            ? `检测到设备 ${serial} 的远程调试 API 已过期，请在 App「设置 → 系统设置 → 远程调试 API」重新开启。`
            : undefined,
        }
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

/**
 * 探测目标调试 API 是否存活：请求专用免鉴权探活端点 `/api/debug/health`。
 * 新版服务端返回 200 OK；若连接旧版 APK 返回 401，也一并视为服务存活以保持向后兼容。
 */
export function probeDebugTargetHealth(targetUrl, timeoutMs = HEALTH_PROBE_TIMEOUT_MS) {
  return new Promise((resolveHealth) => {
    let parsed
    try {
      parsed = new URL(HEALTH_PROBE_PATH, targetUrl)
    } catch {
      resolveHealth(false)
      return
    }
    const client = parsed.protocol === "https:" ? https : http
    let settled = false
    const finish = (healthy) => {
      if (!settled) {
        settled = true
        resolveHealth(healthy)
      }
    }

    const probeHeaders = buildForwardedHeaders({}, "")
    const req = client.request(
      parsed,
      { method: "GET", timeout: timeoutMs, headers: probeHeaders },
      (res) => {
        res.resume()
        finish((res.statusCode ?? 500) < 500)
      },
    )
    req.on("timeout", () => {
      req.destroy()
      finish(false)
    })
    req.on("error", () => finish(false))
    req.end()
  })
}

/** 向调试 API 发送内部 JSON 请求（用于状态查询与自动续期）。 */
function requestDebugJson(targetUrl, path, { method = "GET", token = "", body, timeoutMs = 4000 } = {}) {
  return new Promise((resolveResult) => {
    let parsed
    try {
      parsed = new URL(path, targetUrl)
    } catch {
      resolveResult({ ok: false, statusCode: 0, data: null })
      return
    }
    const client = parsed.protocol === "https:" ? https : http
    const payload = body !== undefined ? JSON.stringify(body) : null
    const baseHeaders = { Accept: "application/json" }
    if (token) {
      baseHeaders.Authorization = `Bearer ${token}`
    }
    if (payload !== null) {
      baseHeaders["Content-Type"] = "application/json"
      baseHeaders["Content-Length"] = Buffer.byteLength(payload)
    }
    const headers = buildForwardedHeaders(baseHeaders, "")

    let settled = false
    const finish = (result) => {
      if (!settled) {
        settled = true
        resolveResult(result)
      }
    }

    const req = client.request(parsed, { method, timeout: timeoutMs, headers }, (res) => {
      let raw = ""
      res.setEncoding("utf-8")
      res.on("data", (chunk) => {
        raw += chunk
      })
      res.on("end", () => {
        const statusCode = res.statusCode ?? 0
        let data = null
        try {
          data = raw ? JSON.parse(raw) : null
        } catch {
          data = null
        }
        finish({ ok: statusCode >= 200 && statusCode < 300, statusCode, data })
      })
    })
    req.on("timeout", () => {
      req.destroy()
      finish({ ok: false, statusCode: 0, data: null })
    })
    req.on("error", () => finish({ ok: false, statusCode: 0, data: null }))
    if (payload !== null) {
      req.write(payload)
    }
    req.end()
  })
}

function extractBearerToken(headers) {
  const auth = String(headers?.authorization || "").trim()
  const match = auth.match(/^Bearer\s+(.+)$/i)
  return match ? match[1].trim() : ""
}

async function resolveAdbCandidateAsync(env, repoDebugEnv) {
  if (!isAdbEnabled(env, repoDebugEnv)) return null
  const preferredSerial = (env.FG_ADB_SERIAL || repoDebugEnv.FG_ADB_SERIAL || "").trim()
  const devRes = await runAdbAsync(["devices"])
  if (!devRes.ok) return null

  const serial = pickOnlineSerial(devRes.stdout, preferredSerial)
  if (!serial) return null

  const pkg =
    (env.FG_DEBUG_PACKAGE || repoDebugEnv.FG_DEBUG_PACKAGE || "").trim() || DEFAULT_DEBUG_PACKAGE
  const envPort = parsePort(env.FG_DEBUG_PORT || repoDebugEnv.FG_DEBUG_PORT)
  let prefs = null
  if (!envPort) {
    const prefRes = await runAdbAsync([
      "-s",
      serial,
      "shell",
      "run-as",
      pkg,
      "cat",
      "shared_prefs/mfca_prefs.xml",
    ])
    if (prefRes.ok) {
      prefs = parsePrefsXml(prefRes.stdout)
    }
  }
  const port = envPort || prefs?.port || 0
  if (port <= 0) return null

  const fwdRes = await runAdbAsync(["-s", serial, "forward", `tcp:${port}`, `tcp:${port}`])
  if (!fwdRes.ok) return null

  const expired = prefs ? prefs.expiresAtMs > 0 && prefs.expiresAtMs <= Date.now() : false
  const target = `http://127.0.0.1:${port}`
  return {
    target,
    mode: "adb",
    serial,
    port,
    token: prefs?.token || "",
    summary: `${target}（ADB 自动转发，设备 ${serial}）`,
    warning: expired
      ? `检测到设备 ${serial} 的远程调试 API 已过期，请在 App「设置 → 系统设置 → 远程调试 API」重新开启。`
      : undefined,
  }
}

/**
 * 异步自动探测当前可用的最佳代理目标（按优先级尝试健康探测，全部不可达时保留首选候选）。
 */
export async function probeBestDebugTarget({ env = {}, repoRoot }) {
  const repoDebugEnv = loadRepoDebugEnv(repoRoot)
  const explicitRaw = (env.VITE_PROXY_TARGET || env.FG_DEBUG_URL || "").trim()
  const hasExplicitUrl = Boolean(explicitRaw && explicitRaw.toLowerCase() !== "auto")

  const candidates = []
  const seenTargets = new Set()
  const pushCandidate = (candidate) => {
    if (!candidate || !candidate.target || seenTargets.has(candidate.target)) return
    seenTargets.add(candidate.target)
    candidates.push(candidate)
  }

  // 1. 若命令行/web/.env 显式指定了 IP+端口，优先探测该直连地址
  if (hasExplicitUrl) {
    const target = normalizeUrl(explicitRaw)
    pushCandidate({ target, mode: "url", summary: `${target}（直连）` })
  }

  // 2. 自动识别在线 ADB 设备并建立端口转发（显式直连失败时也可自动回退到 ADB）
  const adbCandidate = await resolveAdbCandidateAsync(env, repoDebugEnv)
  if (adbCandidate) {
    pushCandidate(adbCandidate)
  }

  // 3. 回退到 .fg-debug.env 中配置的 IP+端口（每次重读，修改文件无需重启 Vite）
  const repoUrl = normalizeUrl(repoDebugEnv.FG_DEBUG_URL)
  if (repoUrl) {
    pushCandidate({ target: repoUrl, mode: "env-url", summary: `${repoUrl}（.fg-debug.env 直连）` })
  }

  // 4. 兜底本地端口
  const fallbackPort = parsePort(env.FG_DEBUG_PORT || repoDebugEnv.FG_DEBUG_PORT) || DEFAULT_DEBUG_PORT
  const fallbackTarget = `http://127.0.0.1:${fallbackPort}`
  pushCandidate({
    target: fallbackTarget,
    mode: "default",
    port: fallbackPort,
    summary: `${fallbackTarget}（默认本地端口）`,
  })

  for (const candidate of candidates) {
    if (await probeDebugTargetHealth(candidate.target)) {
      return { ...candidate, healthy: true }
    }
  }

  return { ...candidates[0], healthy: false }
}

/**
 * 创建 Vite 动态调试 API 代理插件：
 * - 启动时自动识别 ADB / IP+端口并代理 `/api/debug/*`
 * - 每 10 秒执行健康检查，不可达或切换网络/USB 时自动重新探测并热切换目标
 */
export function createDebugProxyPlugin({
  env = {},
  repoRoot,
  intervalMs = HEALTH_CHECK_INTERVAL_MS,
}) {
  return {
    name: "flowgate-debug-proxy",
    apply: "serve",
    configureServer(server) {
      let current = {
        ...resolveDebugProxyTarget({ env, repoRoot, setupForward: true }),
        healthy: false,
      }
      let initialized = false
      let probePromise = null
      let lastLogSignature = ""
      let lastValidToken = ""
      let lastActivityAt = Date.now()
      let lastAutoExtendCheckAt = 0
      let autoExtendBusy = false
      let idlePauseLogged = false

      const resolveAutoExtendToken = () => {
        if (lastValidToken) return lastValidToken
        if (current.token) return current.token
        const repoDebugEnv = loadRepoDebugEnv(repoRoot)
        return (env.FG_DEBUG_TOKEN || repoDebugEnv.FG_DEBUG_TOKEN || "").trim()
      }

      const checkAndAutoExtend = async () => {
        if (autoExtendBusy || !current.healthy) return
        const now = Date.now()
        if (now - lastAutoExtendCheckAt < AUTO_EXTEND_CHECK_INTERVAL_MS) return

        // 仅在最近 6 小时活跃窗口内自动续期，避免 Vite 长期空挂导致调试 API 永不过期
        if (now - lastActivityAt > AUTO_EXTEND_IDLE_TIMEOUT_MS) {
          if (!idlePauseLogged) {
            idlePauseLogged = true
            server.config.logger.info(
              "[flowgate-debug-proxy] 超过 6 小时无访问，暂停自动续期（下次访问后自动恢复）",
              { timestamp: true },
            )
          }
          return
        }

        const token = resolveAutoExtendToken()
        if (!token) return

        autoExtendBusy = true
        lastAutoExtendCheckAt = now
        try {
          const statusRes = await requestDebugJson(current.target, `${PROXY_PREFIX}/status`, {
            token,
          })
          if (statusRes.statusCode === 401) {
            lastValidToken = ""
            return
          }
          const remainSec = statusRes.data?.data?.debugApi?.remainingSec
          if (typeof remainSec === "number" && remainSec > 0 && remainSec <= AUTO_EXTEND_THRESHOLD_SEC) {
            const extendRes = await requestDebugJson(current.target, `${PROXY_PREFIX}/action`, {
              method: "POST",
              token,
              body: { action: "extendDebugApi", minutes: AUTO_EXTEND_MINUTES },
            })
            if (extendRes.ok) {
              server.config.logger.info(
                `[flowgate-debug-proxy] 远程调试 API 剩余 ${remainSec}s，已自动续期 ${AUTO_EXTEND_MINUTES} 分钟`,
                { timestamp: true },
              )
            }
          }
        } finally {
          autoExtendBusy = false
        }
      }

      const logState = (prefix, state) => {
        const statusText = state.healthy ? "健康" : "暂不可达"
        const signature = `${state.target}|${state.mode}|${state.healthy}|${state.warning || ""}`
        if (signature === lastLogSignature) return
        lastLogSignature = signature
        server.config.logger.info(
          `[flowgate-debug-proxy] ${prefix}: ${state.summary} [${statusText}]`,
          { timestamp: true },
        )
        if (state.warning) {
          server.config.logger.warn(`[flowgate-debug-proxy] ${state.warning}`, { timestamp: true })
        }
      }

      const refreshTarget = async (reason, forceRediscover = false) => {
        if (probePromise) return probePromise
        probePromise = (async () => {
          try {
            // 当前目标已经健康且未强制重探时，只需验证当前目标仍存活
            if (initialized && !forceRediscover && current.healthy) {
              const stillHealthy = await probeDebugTargetHealth(current.target)
              if (stillHealthy) return current
              current = { ...current, healthy: false }
              logState("健康检查异常，开始重新探测", current)
            }

            const prevTarget = current.target
            const prevHealthy = current.healthy
            const next = await probeBestDebugTarget({ env, repoRoot })
            current = next
            initialized = true

            if (next.target !== prevTarget) {
              logState(`已切换代理目标（${reason}）`, next)
            } else if (next.healthy !== prevHealthy || !lastLogSignature) {
              logState(next.healthy ? `目标已就绪（${reason}）` : `目标检测（${reason}）`, next)
            }
            return current
          } finally {
            probePromise = null
          }
        })()
        return probePromise
      }

      // 启动时立即探测一次，并每 10 秒定期健康检查（健康时每分钟检查一次是否需要自动续期）
      void refreshTarget("启动探测", true).then(() => checkAndAutoExtend())
      const timer = setInterval(() => {
        void refreshTarget("10s 健康检查", !current.healthy).then(() => checkAndAutoExtend())
      }, intervalMs)
      timer.unref?.()

      server.httpServer?.once("close", () => {
        clearInterval(timer)
      })

      server.middlewares.use(async (req, res, next) => {
        const reqUrl = req.url || ""
        if (reqUrl !== PROXY_PREFIX && !reqUrl.startsWith(`${PROXY_PREFIX}/`) && !reqUrl.startsWith(`${PROXY_PREFIX}?`)) {
          return next()
        }

        if (!reqUrl.startsWith(HEALTH_PROBE_PATH)) {
          lastActivityAt = Date.now()
          idlePauseLogged = false
        }

        if (!initialized && probePromise) {
          await probePromise
        }

        const isIdempotent = req.method === "GET" || req.method === "HEAD"
        const reqBearerToken = extractBearerToken(req.headers)

        const forwardOnce = (targetBase, allowRetry) => {
          let upstreamUrl
          try {
            upstreamUrl = new URL(reqUrl, targetBase)
          } catch (err) {
            res.writeHead(502, { "Content-Type": "application/json; charset=utf-8" })
            res.end(
              JSON.stringify({
                ok: false,
                error: `无效的调试 API 目标 (${targetBase}): ${err instanceof Error ? err.message : String(err)}`,
              }),
            )
            return
          }

          const client = upstreamUrl.protocol === "https:" ? https : http
          const headers = buildForwardedHeaders(
            { ...req.headers, host: upstreamUrl.host },
            req.socket?.remoteAddress,
          )
          const proxyReq = client.request(
            upstreamUrl,
            { method: req.method, headers },
            (proxyRes) => {
              const statusCode = proxyRes.statusCode ?? 500
              if (reqBearerToken && statusCode >= 200 && statusCode < 300) {
                lastValidToken = reqBearerToken
              }
              if (!current.healthy && statusCode < 500) {
                current = { ...current, healthy: true }
                logState("请求恢复正常", current)
              }
              res.writeHead(proxyRes.statusCode || 502, proxyRes.headers)
              proxyRes.pipe(res)
            },
          )

          proxyReq.on("error", async (err) => {
            current = { ...current, healthy: false }
            logState(`代理请求失败 (${err.code || err.message})`, current)
            const nextState = await refreshTarget("请求失败触发重探", true)

            // 幂等 GET/HEAD 请求在重探恢复健康后透明重试 1 次，避免首屏误报 502
            if (allowRetry && isIdempotent && !res.headersSent && !req.destroyed && nextState?.healthy) {
              forwardOnce(nextState.target, false)
              return
            }

            if (!res.headersSent) {
              res.writeHead(502, { "Content-Type": "application/json; charset=utf-8" })
              res.end(
                JSON.stringify({
                  ok: false,
                  error: `无法连接手机调试 API (${targetBase}): ${err.message}。已触发自动探测，请稍后重试或确认手机端已开启「远程调试 API」。`,
                }),
              )
            } else if (!res.writableEnded) {
              res.end()
            }
          })

          req.on("aborted", () => proxyReq.destroy())
          if (isIdempotent) {
            proxyReq.end()
          } else {
            req.pipe(proxyReq)
          }
        }

        forwardOnce(current.target, true)
      })
    },
  }
}
