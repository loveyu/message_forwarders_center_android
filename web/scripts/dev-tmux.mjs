/**
 * 在后台 tmux session（flowgate-web-dev）中管理本地 Vite 开发服务器。
 *
 * 用法：
 *   pnpm --dir web dev:tmux [start|stop|restart|status|logs] [端口]
 *
 * 环境变量：
 *   FG_DEBUG_URL / VITE_PROXY_TARGET / FG_DEBUG_PORT / VITE_DEV_PORT / VITE_HOST
 *   （同时自动兼容仓库根目录 .fg-debug.env，与 scripts/fg-debug.py 共享）
 */
import { spawnSync } from "node:child_process"
import { resolve } from "node:path"
import process from "node:process"
import { fileURLToPath } from "node:url"
import { loadEnv } from "vite"
import { resolveDebugProxyTarget } from "./debug-target.mjs"

const ROOT = fileURLToPath(new URL("..", import.meta.url))
const REPO_ROOT = resolve(ROOT, "..")
const SESSION = "flowgate-web-dev"
const VALID_ACTIONS = new Set(["start", "stop", "restart", "status", "logs"])

Object.assign(process.env, loadEnv("development", ROOT, ""))

const args = process.argv.slice(2).filter((arg) => arg !== "--")
let action = "start"
let port = Number(process.env.VITE_DEV_PORT) || 17325

for (const arg of args) {
  if (VALID_ACTIONS.has(arg)) {
    action = arg
  } else if (/^\d+$/.test(arg)) {
    port = Number(arg)
  } else {
    console.error(`错误：未知参数 "${arg}"。用法：dev-tmux.mjs [start|stop|restart|status|logs] [端口]`)
    process.exit(1)
  }
}

if (!Number.isInteger(port) || port < 1 || port > 65535) {
  console.error(`错误：无效端口号 "${port}"（有效范围 1~65535）`)
  process.exit(1)
}

if (process.platform === "win32") {
  console.error("错误：tmux 不支持 Windows，请直接使用 `pnpm --dir web dev`。")
  process.exit(1)
}
if (spawnSync("tmux", ["-V"], { encoding: "utf-8" }).status !== 0) {
  console.error("错误：未安装 tmux（请先安装 tmux）")
  process.exit(1)
}

function tmux(tmuxArgs, inherit = false) {
  return spawnSync("tmux", tmuxArgs, {
    cwd: ROOT,
    encoding: "utf-8",
    stdio: inherit ? "inherit" : "pipe",
  })
}

function sessionExists() {
  return tmux(["has-session", "-t", SESSION]).status === 0
}

async function portAlive(targetPort) {
  try {
    const res = await fetch(`http://127.0.0.1:${targetPort}/`, {
      signal: AbortSignal.timeout(1500),
    })
    return res.status < 500
  } catch {
    return false
  }
}

function shellEscape(val) {
  return `'${String(val).replace(/'/g, "'\\''")}'`
}

async function doStart() {
  if (sessionExists()) {
    console.log(`已在运行：tmux session「${SESSION}」已存在 -> http://localhost:${port}/`)
    console.log(`查看日志：tmux attach -t ${SESSION}（或运行 pnpm --dir web dev:tmux restart）`)
    return
  }

  if (await portAlive(port)) {
    console.error(`错误：端口 ${port} 已被其他进程占用，请改用其他端口或手动释放后重试。`)
    process.exit(1)
  }

  const forwardEnv = {
    VITE_DEV_PORT: String(port),
    VITE_HOST: process.env.VITE_HOST ?? "",
    VITE_PROXY_TARGET: process.env.VITE_PROXY_TARGET ?? "",
    FG_DEBUG_URL: process.env.FG_DEBUG_URL ?? "",
    FG_DEBUG_PORT: process.env.FG_DEBUG_PORT ?? "",
    FG_ADB_SERIAL: process.env.FG_ADB_SERIAL ?? "",
    FG_ADB_CONNECT: process.env.FG_ADB_CONNECT ?? "",
    FG_ADB_AUTO_CONNECT: process.env.FG_ADB_AUTO_CONNECT ?? "",
    FG_DEBUG_PACKAGE: process.env.FG_DEBUG_PACKAGE ?? "",
    FG_DISABLE_ADB: process.env.FG_DISABLE_ADB ?? "",
  }
  const envPrefix = Object.entries(forwardEnv)
    .filter(([, v]) => v !== "")
    .map(([k, v]) => `${k}=${shellEscape(v)}`)
    .join(" ")

  const viteBin = resolve(ROOT, "node_modules/vite/bin/vite.js")
  const cmd = `${envPrefix} ${shellEscape(process.execPath)} ${shellEscape(viteBin)} --port ${port} --strictPort`

  const res = tmux(["new-session", "-d", "-s", SESSION, "-c", ROOT, cmd])
  if (res.status !== 0) {
    console.error(`启动 tmux session 失败：${res.stderr || res.stdout}`)
    process.exit(1)
  }

  for (let i = 0; i < 15; i++) {
    if (await portAlive(port)) {
      const resolved = resolveDebugProxyTarget({
        env: process.env,
        repoRoot: REPO_ROOT,
        setupForward: false,
      })
      console.log(`已启动：tmux session「${SESSION}」`)
      console.log(`访问地址：http://localhost:${port}/`)
      console.log(`初始代理：${resolved.summary}（Vite 内置 10s 健康检查，自动在 ADB / IP+端口间探测切换）`)
      if (resolved.warning) {
        console.warn(`警告：${resolved.warning}`)
      }
      console.log(`查看输出：tmux attach -t ${SESSION}（脱离按 Ctrl+B 再按 D）`)
      return
    }
    if (!sessionExists()) {
      console.error(`启动失败：tmux session「${SESSION}」已异常退出。`)
      process.exit(1)
    }
    await new Promise((r) => setTimeout(r, 500))
  }

  console.error(`错误：端口 ${port} 在等待超时后仍未就绪，请查看输出：tmux attach -t ${SESSION}`)
  process.exit(1)
}

function doStop() {
  if (sessionExists()) {
    tmux(["kill-session", "-t", SESSION])
    console.log(`已停止：tmux session「${SESSION}」`)
  } else {
    console.log(`未运行：tmux session「${SESSION}」不存在`)
  }
}

async function doStatus() {
  const running = sessionExists() ? "运行中" : "未运行"
  const alive = (await portAlive(port)) ? "存活" : "未响应"
  console.log(`session：${SESSION}（${running}）`)
  console.log(`地址：http://localhost:${port}/（${alive}）`)
}

function doLogs() {
  if (!sessionExists()) {
    console.log(`未运行：tmux session「${SESSION}」不存在`)
    process.exit(1)
  }
  const out = tmux(["capture-pane", "-t", SESSION, "-p", "-S", "-80"])
  process.stdout.write(out.stdout || "")
}

switch (action) {
  case "start":
    await doStart()
    break
  case "stop":
    doStop()
    break
  case "restart":
    doStop()
    await new Promise((r) => setTimeout(r, 600))
    await doStart()
    break
  case "logs":
    doLogs()
    break
  default:
    await doStatus()
}
