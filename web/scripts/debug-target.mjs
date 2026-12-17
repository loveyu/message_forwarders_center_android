/**
 * 本地开发调试 API 动态代理插件入口。
 *
 * - HTTP/探活工具位于 `debug-proxy-http.mjs`
 * - 目标解析、ADB 状态诊断与错误响应位于 `debug-target-resolver.mjs`
 * - 本文件提供 `createDebugProxyPlugin` 并统一 re-export 对外公开 API，保持调用方兼容
 */
import http from "node:http"
import https from "node:https"
import {
  DEFAULT_ADB_CONNECT_TARGET,
  parseAdbDevices,
  parseAdbTargetList,
  resolveInitialAdbReconnectConfig,
  runAdbAsync,
} from "./adb-reconnect.mjs"
import {
  HEALTH_PROBE_PATH,
  PROXY_PREFIX,
  buildForwardedHeaders,
  detectLocalNonLoopbackIp,
  extractBearerToken,
  isLinkLocalIp,
  isLoopbackIp,
  normalizeIp,
  probeDebugTargetHealth,
  readJsonBody,
  requestDebugJson,
} from "./debug-proxy-http.mjs"
import {
  buildProxyErrorResponse,
  loadRepoDebugEnv,
  probeBestDebugTarget,
  resolveDebugProxyTarget,
} from "./debug-target-resolver.mjs"

export {
  detectLocalNonLoopbackIp,
  loadRepoDebugEnv,
  probeBestDebugTarget,
  probeDebugTargetHealth,
  resolveDebugProxyTarget,
}

const HEALTH_CHECK_INTERVAL_MS = 10_000
const AUTO_EXTEND_THRESHOLD_SEC = 10 * 60
const AUTO_EXTEND_MINUTES = 60
const AUTO_EXTEND_CHECK_INTERVAL_MS = 60_000
const AUTO_EXTEND_IDLE_TIMEOUT_MS = 6 * 60 * 60 * 1000
const PROXY_ADMIN_PREFIX = "/__fg_proxy"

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
      const initialAdbCfg = resolveInitialAdbReconnectConfig(env, loadRepoDebugEnv(repoRoot))
      let adbAutoConnect = initialAdbCfg.adbAutoConnect
      let adbTargets = initialAdbCfg.adbTargets
      let knownLanIps = []
      let latestAdbDevices = []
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
          const statusData = statusRes.data?.data
          const lanList = statusData?.debugApi?.lanAddresses
          if (Array.isArray(lanList) && lanList.length > 0) {
            knownLanIps = lanList
              .map((ip) => normalizeIp(ip))
              .filter((ip) => ip && !isLoopbackIp(ip) && !isLinkLocalIp(ip))
              .slice(0, 5)
          }
          const remainSec = statusData?.debugApi?.remainingSec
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
        const signature = `${state.target}|${state.serial || ""}|${state.mode}|${state.healthy}|${state.warning || ""}`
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
            const prevSerial = current.serial
            const prevHealthy = current.healthy
            const next = await probeBestDebugTarget({
              env,
              repoRoot,
              adbReconnectConfig: { adbAutoConnect, adbTargets, knownLanIps },
              forceReconnect: forceRediscover || !current.healthy,
            })
            current = next
            if (Array.isArray(next.adbDevices)) {
              latestAdbDevices = next.adbDevices
            }
            if (Array.isArray(next.reconnected) && next.reconnected.length > 0) {
              server.config.logger.info(
                `[flowgate-debug-proxy] ADB 自动重连成功: ${next.reconnected.join(", ")}`,
                { timestamp: true },
              )
            }
            initialized = true

            if (next.target !== prevTarget || next.serial !== prevSerial) {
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

      const buildProxyConfigPayload = async () => {
        const devRes = await runAdbAsync(["devices"])
        if (devRes.ok) {
          latestAdbDevices = parseAdbDevices(devRes.stdout)
        }
        return {
          ok: true,
          data: {
            adbAutoConnect,
            adbTargets,
            defaultTarget: DEFAULT_ADB_CONNECT_TARGET,
            knownLanIps,
            adbDevices: latestAdbDevices,
            current: {
              target: current.target || "",
              mode: current.mode,
              serial: current.serial || null,
              debugApiState: current.debugApiState || null,
              summary: current.summary,
              healthy: Boolean(current.healthy),
              warning: current.warning || null,
            },
          },
        }
      }

      server.middlewares.use(async (req, res, next) => {
        const reqUrl = req.url || ""
        const pathname = reqUrl.split("?")[0]

        // Vite 开发代理运行时配置管理接口（供 Web 设置页动态调整 ADB 自动重连地址与触发重探）
        if (pathname === `${PROXY_ADMIN_PREFIX}/config`) {
          if (req.method === "GET") {
            const payload = await buildProxyConfigPayload()
            res.writeHead(200, { "Content-Type": "application/json; charset=utf-8" })
            res.end(JSON.stringify(payload))
            return
          }
          if (req.method === "POST") {
            try {
              const body = await readJsonBody(req)
              if (typeof body.adbAutoConnect === "boolean") {
                adbAutoConnect = body.adbAutoConnect
              }
              if (body.adbTargets !== undefined) {
                const rawEmpty = Array.isArray(body.adbTargets)
                  ? body.adbTargets.every((v) => !String(v || "").trim())
                  : !String(body.adbTargets || "").trim()
                const parsed = parseAdbTargetList(body.adbTargets)
                if (!rawEmpty && parsed.length === 0) {
                  res.writeHead(400, { "Content-Type": "application/json; charset=utf-8" })
                  res.end(
                    JSON.stringify({
                      ok: false,
                      error: "ADB 目标格式无效，请输入端口号（如 15553）或 host:port，多个用逗号分隔",
                    }),
                  )
                  return
                }
                adbTargets = parsed
              }
              await refreshTarget("界面更新配置", true)
              void checkAndAutoExtend()
              const payload = await buildProxyConfigPayload()
              res.writeHead(200, { "Content-Type": "application/json; charset=utf-8" })
              res.end(JSON.stringify(payload))
            } catch (err) {
              res.writeHead(400, { "Content-Type": "application/json; charset=utf-8" })
              res.end(
                JSON.stringify({
                  ok: false,
                  error: err instanceof Error ? err.message : "更新代理配置失败",
                }),
              )
            }
            return
          }
          res.writeHead(405, { "Content-Type": "application/json; charset=utf-8" })
          res.end(JSON.stringify({ ok: false, error: "Method Not Allowed" }))
          return
        }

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
                current = {
                  ...current,
                  healthy: true,
                  warning: undefined,
                  debugApiState: current.mode === "adb" ? "enabled" : current.debugApiState,
                }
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
              res.end(JSON.stringify(buildProxyErrorResponse(nextState || current, targetBase, err)))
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

        if (!current.target) {
          const nextState = await refreshTarget("请求触发重探", true)
          if (nextState?.healthy && nextState.target) {
            forwardOnce(nextState.target, false)
            return
          }
          res.writeHead(502, { "Content-Type": "application/json; charset=utf-8" })
          res.end(JSON.stringify(buildProxyErrorResponse(nextState || current, "", null)))
          return
        }

        forwardOnce(current.target, true)
      })
    },
  }
}
