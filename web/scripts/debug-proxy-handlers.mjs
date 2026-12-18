/**
 * Vite 开发代理 HTTP 请求处理模块：
 * - `/__fg_proxy/config` 本机配置管理处理器（含来源/CSRF 校验与目标数量上限）
 * - `/api/debug/*` 上游请求转发、超时、连接异常清理与幂等自动重探重试
 */
import http from "node:http"
import https from "node:https"
import { MAX_ADB_TARGETS, parseAdbTargetList } from "./adb-reconnect.mjs"
import {
  buildForwardedHeaders,
  extractBearerToken,
  readJsonBody,
  validateProxyAdminRequest,
} from "./debug-proxy-http.mjs"
import { buildProxyErrorResponse } from "./debug-target-resolver.mjs"

const UPSTREAM_REQUEST_TIMEOUT_MS = 30_000

export function writeJsonResponse(res, statusCode, payload) {
  if (!res.headersSent) {
    res.writeHead(statusCode, { "Content-Type": "application/json; charset=utf-8" })
    res.end(JSON.stringify(payload))
  } else if (!res.writableEnded) {
    res.end()
  }
}

/** 处理 `/__fg_proxy/config` 管理接口的 GET / POST 请求。 */
export async function handleProxyAdminConfig(req, res, ctx) {
  const guard = validateProxyAdminRequest(req)
  if (!guard.ok) {
    writeJsonResponse(res, guard.statusCode, { ok: false, error: guard.error })
    return
  }

  if (req.method === "GET") {
    const payload = await ctx.buildProxyConfigPayload()
    writeJsonResponse(res, 200, payload)
    return
  }

  if (req.method === "POST") {
    try {
      const body = await readJsonBody(req)
      if (typeof body.adbAutoConnect === "boolean") {
        ctx.setAdbAutoConnect(body.adbAutoConnect)
      }
      if (body.adbTargets !== undefined) {
        const rawParts = Array.isArray(body.adbTargets)
          ? body.adbTargets.map((v) => String(v || "").trim()).filter(Boolean)
          : String(body.adbTargets || "")
              .split(/[\s,;]+/)
              .filter(Boolean)
        if (rawParts.length > MAX_ADB_TARGETS) {
          writeJsonResponse(res, 400, {
            ok: false,
            error: `ADB 目标数量不能超过 ${MAX_ADB_TARGETS} 个`,
          })
          return
        }
        const parsed = parseAdbTargetList(body.adbTargets, MAX_ADB_TARGETS)
        if (rawParts.length > 0 && parsed.length === 0) {
          writeJsonResponse(res, 400, {
            ok: false,
            error: "ADB 目标格式无效，请输入端口号（如 15553）或 host:port，多个用逗号分隔",
          })
          return
        }
        ctx.setAdbTargets(parsed)
      }
      await ctx.refreshTarget("界面更新配置", true)
      void ctx.checkAndAutoExtend()
      const payload = await ctx.buildProxyConfigPayload()
      writeJsonResponse(res, 200, payload)
    } catch (err) {
      const statusCode = typeof err?.statusCode === "number" ? err.statusCode : 400
      writeJsonResponse(res, statusCode, {
        ok: false,
        error: err instanceof Error ? err.message : "更新代理配置失败",
      })
    }
    return
  }

  writeJsonResponse(res, 405, { ok: false, error: "Method Not Allowed" })
}

/** 将单个 `/api/debug/*` 请求转发至上游调试 API，带超时、错误隔离与幂等重探重试。 */
export function forwardProxyRequest(req, res, targetBase, allowRetry, ctx) {
  const reqUrl = req.url || ""
  const isIdempotent = req.method === "GET" || req.method === "HEAD"
  const reqBearerToken = extractBearerToken(req.headers)

  let upstreamUrl
  try {
    upstreamUrl = new URL(reqUrl, targetBase)
  } catch (err) {
    writeJsonResponse(res, 502, {
      ok: false,
      error: `无效的调试 API 目标 (${targetBase}): ${err instanceof Error ? err.message : String(err)}`,
    })
    return
  }

  let clientAborted = false
  let activeProxyRes = null
  const client = upstreamUrl.protocol === "https:" ? https : http
  const headers = buildForwardedHeaders(
    { ...req.headers, host: upstreamUrl.host },
    req.socket?.remoteAddress,
  )

  const proxyReq = client.request(
    upstreamUrl,
    { method: req.method, headers, timeout: UPSTREAM_REQUEST_TIMEOUT_MS },
    (proxyRes) => {
      activeProxyRes = proxyRes
      proxyRes.on("error", () => {
        writeJsonResponse(res, 502, { ok: false, error: "上游调试 API 响应连接意外中断" })
      })
      const statusCode = proxyRes.statusCode ?? 500
      if (reqBearerToken && statusCode >= 200 && statusCode < 300) {
        ctx.onValidToken(reqBearerToken)
      }
      if (statusCode < 500) {
        ctx.onUpstreamRecovered()
      }
      res.writeHead(proxyRes.statusCode || 502, proxyRes.headers)
      proxyRes.pipe(res)
    },
  )

  proxyReq.on("timeout", () => {
    proxyReq.destroy(new Error("upstream request timeout"))
  })

  proxyReq.on("error", async (err) => {
    if (clientAborted) return
    try {
      ctx.onUpstreamError(err)
      const nextState = await ctx.refreshTarget("请求失败触发重探", true)

      // 幂等 GET/HEAD 请求在重探恢复健康后透明重试 1 次，避免首屏误报 502
      if (allowRetry && isIdempotent && !res.headersSent && !clientAborted && nextState?.healthy) {
        forwardProxyRequest(req, res, nextState.target, false, ctx)
        return
      }

      writeJsonResponse(
        res,
        502,
        buildProxyErrorResponse(nextState || ctx.getCurrent(), targetBase, err),
      )
    } catch (innerErr) {
      writeJsonResponse(res, 502, {
        ok: false,
        error: innerErr instanceof Error ? innerErr.message : "代理异常处理失败",
      })
    }
  })

  res.on("close", () => {
    if (!res.writableEnded) {
      clientAborted = true
      proxyReq.destroy()
      activeProxyRes?.destroy()
    }
  })

  if (isIdempotent) {
    proxyReq.end()
  } else {
    req.pipe(proxyReq)
  }
}
