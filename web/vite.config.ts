import { resolve } from "node:path"
import { fileURLToPath } from "node:url"
import { defineConfig, loadEnv } from "vite"
import react from "@vitejs/plugin-react"
import tailwindcss from "@tailwindcss/vite"
import { createDebugProxyPlugin } from "./scripts/debug-target.mjs"

const rootDir = fileURLToPath(new URL(".", import.meta.url))
const repoRoot = resolve(rootDir, "..")
const srcDir = resolve(rootDir, "src")
const apkAssetsWebDir = resolve(rootDir, "../app/src/main/assets/web")

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, rootDir, "")

  return {
    plugins: [react(), tailwindcss(), createDebugProxyPlugin({ env, repoRoot })],
    resolve: {
      alias: {
        "@": srcDir,
      },
    },
    base: "/",
    server: {
      port: Number(env.VITE_DEV_PORT) || 17325,
      host: env.VITE_HOST === "false" ? false : env.VITE_HOST || true,
    },
    build: {
      outDir: apkAssetsWebDir,
      emptyOutDir: true,
      sourcemap: false,
      assetsDir: "static",
      chunkSizeWarningLimit: 1200,
      rollupOptions: {
        input: {
          main: resolve(rootDir, "index.html"),
          terminalEmbed: resolve(rootDir, "terminal-embed.html"),
        },
        output: {
          manualChunks(id) {
            if (!id.includes("node_modules")) return undefined
            if (id.includes("react-router") || id.includes("scheduler")) return "react"
            if (id.includes("/react-dom/") || /node_modules\/react\//.test(id)) return "react"
            if (id.includes("antd") || id.includes("@ant-design") || id.includes("rc-")) {
              return "antd"
            }
            if (id.includes("@xyflow")) return "xyflow"
            if (id.includes("codemirror") || id.includes("@lezer")) return "codemirror"
            if (id.includes("@xterm")) return "xterm"
            return "vendor"
          },
        },
      },
    },
  }
})
