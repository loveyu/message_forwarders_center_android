import assert from "node:assert/strict"
import { readdirSync, readFileSync } from "node:fs"
import { join, relative, resolve } from "node:path"
import test from "node:test"
import { fileURLToPath } from "node:url"

const webRoot = resolve(fileURLToPath(new URL("..", import.meta.url)))

/**
 * 去除 CSS 块注释，避免注释中的示例语句干扰位置校验。
 */
function stripCssComments(css) {
  return css.replace(/\/\*[\s\S]*?\*\//g, "")
}

/** 递归枚举目录下所有 .ts/.tsx/.css 源码文件。 */
function collectSourceFiles(dir, out = []) {
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const full = join(dir, entry.name)
    if (entry.isDirectory()) {
      collectSourceFiles(full, out)
    } else if (/\.(tsx?|css)$/.test(entry.name)) {
      out.push(full)
    }
  }
  return out
}

test("global.css 必须在所有 @import 之前声明 @layer 且 utilities 位于 antd 之后", () => {
  const cssPath = resolve(webRoot, "src/styles/global.css")
  const raw = readFileSync(cssPath, "utf8")
  const cleaned = stripCssComments(raw)

  const layerMatch = cleaned.match(/@layer\s+([^;{]+);/)
  assert.ok(layerMatch, "global.css 缺少前置 @layer 层序声明")

  const layers = layerMatch[1]
    .split(",")
    .map((item) => item.trim())
    .filter(Boolean)

  const antdIdx = layers.indexOf("antd")
  const utilitiesIdx = layers.indexOf("utilities")
  assert.ok(antdIdx >= 0, "@layer 声明必须包含 antd")
  assert.ok(utilitiesIdx >= 0, "@layer 声明必须包含 utilities")
  assert.ok(
    antdIdx < utilitiesIdx,
    `@layer 中 antd 必须排在 utilities 之前，当前顺序: ${layers.join(", ")}`,
  )

  const firstImportIdx = cleaned.search(/@import\b/)
  assert.ok(firstImportIdx >= 0, "global.css 缺少 tailwindcss @import")
  assert.ok(
    layerMatch.index < firstImportIdx,
    "@layer 声明必须位于所有 @import 之前，否则 @import 会先注册 utilities 导致 antd 层覆盖 Tailwind 工具类",
  )
})

test("App.tsx 必须启用 StyleProvider layer 将 antd 样式纳入 antd 级联层", () => {
  const appPath = resolve(webRoot, "src/app/App.tsx")
  const content = readFileSync(appPath, "utf8")
  assert.match(
    content,
    /<StyleProvider\b[^>]*\blayer\b/,
    "App.tsx 必须使用 <StyleProvider layer>，否则 antd 未分层样式会覆盖所有 @layer utilities 工具类",
  )
})

test("web/src 全量源码不得使用 Tailwind space-y-*/space-x-*（含常量变量提取场景）", () => {
  const srcRoot = resolve(webRoot, "src")
  const violations = []
  for (const file of collectSourceFiles(srcRoot)) {
    const content = readFileSync(file, "utf8")
    const lines = content.split("\n")
    lines.forEach((line, idx) => {
      if (/\bspace-[xy]-[\w.[\]-]+/.test(line)) {
        violations.push(`${relative(webRoot, file)}:${idx + 1}: ${line.trim()}`)
      }
    })
  }
  assert.deepEqual(
    violations,
    [],
    `发现禁止使用的 Tailwind space-y-*/space-x-*（请改用 flex flex-col gap-* 或 flex gap-*）：\n${violations.join("\n")}`,
  )
})
