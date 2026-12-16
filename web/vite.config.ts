import { existsSync, readFileSync } from "node:fs"
import { resolve } from "node:path"
import { fileURLToPath } from "node:url"
import { defineConfig, loadEnv } from "vite"
import react from "@vitejs/plugin-react"
import tailwindcss from "@tailwindcss/vite"

const rootDir = fileURLToPath(new URL(".", import.meta.url))
const srcDir = resolve(rootDir, "src")
const apkAssetsWebDir = resolve(rootDir, "../app/src/main/assets/web")

/** 从仓库根目录 .fg-debug.env 解析本地调试配置（与 scripts/fg-debug.py 共享）。 */
function loadRepoDebugEnv(): Record<string, string> {
  const envFile = resolve(rootDir, "../.fg-debug.env")
  if (!existsSync(envFile)) return {}
  const result: Record<string, string> = {}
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

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, rootDir, "")
  const repoDebugEnv = loadRepoDebugEnv()
  const proxyTarget =
    env.VITE_PROXY_TARGET ||
    env.FG_DEBUG_URL ||
    repoDebugEnv.FG_DEBUG_URL ||
    (env.FG_DEBUG_PORT || repoDebugEnv.FG_DEBUG_PORT
      ? `http://127.0.0.1:${env.FG_DEBUG_PORT || repoDebugEnv.FG_DEBUG_PORT}`
      : "http://127.0.0.1:27345")

  return {
    plugins: [react(), tailwindcss()],
    resolve: {
      alias: {
        "@": srcDir,
      },
    },
    base: "/",
    server: {
      port: Number(env.VITE_DEV_PORT) || 17325,
      host: env.VITE_HOST === "false" ? false : env.VITE_HOST || true,
      proxy: {
        "/api/debug": {
          target: proxyTarget,
          changeOrigin: true,
          configure(proxy) {
            proxy.on("error", (err, _req, res) => {
              if ("writeHead" in res && !res.headersSent) {
                res.writeHead(502, { "Content-Type": "application/json; charset=utf-8" })
                res.end(
                  JSON.stringify({
                    ok: false,
                    error: `无法连接手机调试 API (${proxyTarget}): ${err.message}。请确认手机端已开启「远程调试 API」且端口/IP 一致。`,
                  }),
                )
              }
            })
          },
        },
      },
    },
    build: {
      outDir: apkAssetsWebDir,
      emptyOutDir: true,
      sourcemap: false,
      assetsDir: "static",
      chunkSizeWarningLimit: 1200,
      rollupOptions: {
        output: {
          manualChunks(id) {
            if (!id.includes("node_modules")) return undefined
            if (id.includes("react-router") || id.includes("scheduler")) return "react"
            if (id.includes("/react-dom/") || /node_modules\/react\//.test(id)) return "react"
            if (id.includes("antd") || id.includes("@ant-design") || id.includes("rc-")) {
              return "antd"
            }
            if (id.includes("codemirror") || id.includes("@lezer")) return "codemirror"
            return "vendor"
          },
        },
      },
    },
  }
})
