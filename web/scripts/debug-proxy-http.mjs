/**
 * 本地调试代理 HTTP 与网络辅助模块：
 * - 非回环本机 IP 检测与 X-Forwarded-For / X-Real-IP 转发头构造
 * - 调试 API 探活（`/api/debug/health`）与内部 JSON 请求（自动续期等）
 * - 请求体与 Bearer Token 解析
 */
import http from "node:http"
import https from "node:https"
import os from "node:os"

export const PROXY_PREFIX = "/api/debug"
export const HEALTH_PROBE_PATH = `${PROXY_PREFIX}/health`
export const HEALTH_PROBE_TIMEOUT_MS = 2000

const VIRTUAL_IFACE_PATTERN =
  /^(lo|docker|br-|veth|virbr|vmnet|vboxnet|wg|tailscale|tun|tap|utun|zt|cni|flannel|kube)/i

export function normalizeIp(raw) {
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

export function isLoopbackIp(ip) {
  const normalized = normalizeIp(ip).toLowerCase()
  if (!normalized) return true
  return (
    normalized === "::1" ||
    normalized === "0:0:0:0:0:0:0:1" ||
    normalized === "localhost" ||
    normalized.startsWith("127.")
  )
}

export function isRfc1918Ip(ip) {
  const normalized = normalizeIp(ip)
  const parts = normalized.split(".")
  if (parts.length !== 4) return false
  const octets = parts.map((p) => (/^\d{1,3}$/.test(p) ? Number(p) : -1))
  if (octets.some((n) => n < 0 || n > 255)) return false
  const [a, b] = octets
  return a === 10 || (a === 172 && b >= 16 && b <= 31) || (a === 192 && b === 168)
}

export function isLinkLocalIp(ip) {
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

export function buildForwardedHeaders(baseHeaders, peerAddress) {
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
        res.on("error", () => finish(false))
        res.on("aborted", () => finish(false))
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
export function requestDebugJson(
  targetUrl,
  path,
  { method = "GET", token = "", body, timeoutMs = 4000, maxBytes = 1024 * 1024 } = {},
) {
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
      let receivedBytes = 0
      res.setEncoding("utf-8")
      res.on("data", (chunk) => {
        receivedBytes += Buffer.byteLength(chunk)
        if (receivedBytes > maxBytes) {
          req.destroy()
          finish({ ok: false, statusCode: 0, data: null })
          return
        }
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
      res.on("error", () => finish({ ok: false, statusCode: 0, data: null }))
      res.on("aborted", () => finish({ ok: false, statusCode: 0, data: null }))
      res.on("close", () => finish({ ok: false, statusCode: 0, data: null }))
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

export function extractBearerToken(headers) {
  const auth = String(headers?.authorization || "").trim()
  const match = auth.match(/^Bearer\s+(.+)$/i)
  return match ? match[1].trim() : ""
}

/** 先执行 URL 路径归一化再判断是否命中 `/api/debug` 前缀，拦截 `/api/debug/../...` 绕过。 */
export function isProxyRequestPath(reqUrl) {
  try {
    const pathname = new URL(String(reqUrl || ""), "http://localhost").pathname
    return pathname === PROXY_PREFIX || pathname.startsWith(`${PROXY_PREFIX}/`)
  } catch {
    return false
  }
}

/**
 * 校验 `/__fg_proxy/*` 管理端点来源安全边界：
 * - 仅允许本机 loopback 或局域网 RFC1918 私网 IP 访问，阻断公网未授权调用
 * - 拒绝跨站 `Sec-Fetch-Site: cross-site` 或非同源 `Origin`
 * - POST 强制 `Content-Type: application/json`，阻断简单请求 CSRF
 */
export function validateProxyAdminRequest(req) {
  const remoteIp = normalizeIp(req.socket?.remoteAddress)
  if (!remoteIp || (!isLoopbackIp(remoteIp) && !isRfc1918Ip(remoteIp))) {
    return { ok: false, statusCode: 403, error: "仅允许本机或局域网（RFC1918）访问开发代理配置接口" }
  }

  const secFetchSite = String(req.headers?.["sec-fetch-site"] || "").toLowerCase()
  if (secFetchSite === "cross-site") {
    return { ok: false, statusCode: 403, error: "拒绝跨站访问开发代理配置接口" }
  }

  const origin = String(req.headers?.origin || "").trim()
  const host = String(req.headers?.host || "").trim().toLowerCase()
  if (origin) {
    try {
      const originHost = new URL(origin).host.toLowerCase()
      if (!host || originHost !== host) {
        return { ok: false, statusCode: 403, error: "拒绝非同源 Origin 访问开发代理配置接口" }
      }
    } catch {
      return { ok: false, statusCode: 403, error: "无效的 Origin 请求头" }
    }
  }

  if (req.method === "POST") {
    const contentType = String(req.headers?.["content-type"] || "").toLowerCase()
    if (!contentType.startsWith("application/json")) {
      return { ok: false, statusCode: 415, error: "Content-Type 必须为 application/json" }
    }
  }

  return { ok: true, statusCode: 200, error: "" }
}

export function readJsonBody(req, maxBytes = 16 * 1024) {
  return new Promise((resolveBody, rejectBody) => {
    let raw = ""
    let size = 0
    let tooLarge = false
    let settled = false
    const finishResolve = (value) => {
      if (!settled) {
        settled = true
        resolveBody(value)
      }
    }
    const finishReject = (err) => {
      if (!settled) {
        settled = true
        rejectBody(err)
      }
    }

    req.setEncoding("utf-8")
    req.on("data", (chunk) => {
      size += Buffer.byteLength(chunk)
      if (size > maxBytes) {
        tooLarge = true
        raw = ""
        return
      }
      if (!tooLarge) {
        raw += chunk
      }
    })
    req.on("end", () => {
      if (tooLarge) {
        const err = new Error("请求体过大")
        err.statusCode = 413
        finishReject(err)
        return
      }
      if (!raw.trim()) {
        finishResolve({})
        return
      }
      try {
        finishResolve(JSON.parse(raw))
      } catch {
        const err = new Error("JSON 格式无效")
        err.statusCode = 400
        finishReject(err)
      }
    })
    req.on("aborted", () => finishReject(new Error("请求已中止")))
    req.on("error", finishReject)
  })
}
