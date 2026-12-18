/**
 * 本地开发调试 API 动态代理插件入口。
 *
 * - HTTP/探活工具位于 `debug-proxy-http.mjs`
 * - 目标解析、ADB 状态诊断与错误响应位于 `debug-target-resolver.mjs`
 * - 本文件提供 `createDebugProxyPlugin` 并统一 re-export 对外公开 API，保持调用方兼容
 */
import {
  DEFAULT_ADB_CONNECT_TARGET,
  parseAdbDevices,
  resolveInitialAdbReconnectConfig,
  runAdbAsync,
} from "./adb-reconnect.mjs"
import {
  forwardProxyRequest,
  handleProxyAdbScreenshot,
  handleProxyAdminConfig,
  writeJsonResponse,
} from "./debug-proxy-handlers.mjs"
import {
  HEALTH_PROBE_PATH,
  PROXY_PREFIX,
  detectLocalNonLoopbackIp,
  isLinkLocalIp,
  isLoopbackIp,
  isProxyRequestPath,
  normalizeIp,
  probeDebugTargetHealth,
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
const STATUS_POLL_PATH = `${PROXY_PREFIX}/status`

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
      // 启动阶段不执行同步 spawnSync("adb") 阻塞 Vite 监听，交由下方异步启动探测初始化
      let current = {
        target: "",
        mode: "default",
        summary: "正在初始化探测调试目标...",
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
        if (probePromise) {
          if (!forceRediscover) return probePromise
          // 若当前在途的是非强制探测，等待其结束后再用最新配置补跑一次强制重探，避免配置变更被静默吞掉
          await probePromise.catch(() => {})
          if (probePromise) return probePromise
        }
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
              // 切换目标或设备时立即清空旧设备的缓存 Token，避免向新目标泄露旧凭据
              lastValidToken = ""
              if (next.serial !== prevSerial) {
                knownLanIps = []
              }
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

      const handlerCtx = {
        buildProxyConfigPayload,
        refreshTarget,
        checkAndAutoExtend,
        setAdbAutoConnect: (v) => {
          adbAutoConnect = v
        },
        setAdbTargets: (v) => {
          adbTargets = v
        },
        getCurrent: () => current,
        onValidToken: (token) => {
          lastValidToken = token
        },
        onUpstreamRecovered: () => {
          if (!current.healthy) {
            current = {
              ...current,
              healthy: true,
              warning: undefined,
              debugApiState: current.mode === "adb" ? "enabled" : current.debugApiState,
            }
            logState("请求恢复正常", current)
          }
        },
        onUpstreamError: (err) => {
          current = { ...current, healthy: false }
          logState(`代理请求失败 (${err.code || err.message})`, current)
        },
      }

      server.middlewares.use(async (req, res, next) => {
        try {
          const reqUrl = req.url || ""
          const pathname = reqUrl.split("?")[0]

          if (pathname === `${PROXY_ADMIN_PREFIX}/config`) {
            await handleProxyAdminConfig(req, res, handlerCtx)
            return
          }

          if (pathname === `${PROXY_ADMIN_PREFIX}/adb-screenshot`) {
            await handleProxyAdbScreenshot(req, res, handlerCtx)
            return
          }

          if (!isProxyRequestPath(reqUrl)) {
            return next()
          }

          // 排除免鉴权探活与顶栏 5 秒只读状态轮询，避免后台空挂标签页架空 6 小时自动续期闲置上限
          const isPassivePoll =
            pathname === HEALTH_PROBE_PATH ||
            (req.method === "GET" && pathname === STATUS_POLL_PATH)
          if (!isPassivePoll) {
            lastActivityAt = Date.now()
            idlePauseLogged = false
          }

          if (!initialized && probePromise) {
            await probePromise
          }

          if (!current.target) {
            const nextState = await refreshTarget("请求触发重探", true)
            if (nextState?.healthy && nextState.target) {
              forwardProxyRequest(req, res, nextState.target, false, handlerCtx)
              return
            }
            writeJsonResponse(res, 502, buildProxyErrorResponse(nextState || current, "", null))
            return
          }

          forwardProxyRequest(req, res, current.target, true, handlerCtx)
        } catch (err) {
          writeJsonResponse(res, 500, {
            ok: false,
            error: err instanceof Error ? err.message : "开发代理内部错误",
          })
        }
      })
    },
  }
}
