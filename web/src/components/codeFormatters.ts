export type CodeLanguage = "auto" | "json" | "yaml" | "text"
export type ResolvedCodeLanguage = "json" | "yaml" | "text"
export type JsonFormatMode = "pretty" | "compact" | "raw" | "expanded"

export interface JsonParseResult {
  ok: boolean
  value?: unknown
}

/**
 * 尝试将文本解析为 JSON。
 * 当 strictContainer 为 true 时仅把对象/数组视为 JSON，避免纯数字或布尔词被误判。
 */
export function tryParseJson(text: string, strictContainer = true): JsonParseResult {
  const trimmed = text.trim()
  if (!trimmed) return { ok: false }
  if (strictContainer && !trimmed.startsWith("{") && !trimmed.startsWith("[")) {
    return { ok: false }
  }
  try {
    const parsed: unknown = JSON.parse(trimmed)
    if (strictContainer && (typeof parsed !== "object" || parsed === null)) {
      return { ok: false }
    }
    return { ok: true, value: parsed }
  } catch {
    return { ok: false }
  }
}

/** 递归检测并展开 JSON 内部嵌套的 JSON 字符串字段（如 decode/transform 输出中的转义 JSON）。 */
export function expandNestedJson(
  value: unknown,
  depth = 0,
): { value: unknown; expanded: boolean } {
  if (depth > 8) return { value, expanded: false }

  if (typeof value === "string") {
    const parsed = tryParseJson(value, true)
    if (parsed.ok) {
      const inner = expandNestedJson(parsed.value, depth + 1)
      return { value: inner.value, expanded: true }
    }
    return { value, expanded: false }
  }

  if (Array.isArray(value)) {
    let anyExpanded = false
    const next = value.map((item) => {
      const res = expandNestedJson(item, depth + 1)
      if (res.expanded) anyExpanded = true
      return res.value
    })
    return { value: anyExpanded ? next : value, expanded: anyExpanded }
  }

  if (value !== null && typeof value === "object") {
    let anyExpanded = false
    const entries = Object.entries(value as Record<string, unknown>)
    const next: Record<string, unknown> = {}
    for (const [k, v] of entries) {
      const res = expandNestedJson(v, depth + 1)
      if (res.expanded) anyExpanded = true
      next[k] = res.value
    }
    return { value: anyExpanded ? next : value, expanded: anyExpanded }
  }

  return { value, expanded: false }
}

/** 判断 JSON 值内部是否包含可展开的嵌套 JSON 字符串。 */
export function hasNestedJsonString(value: unknown, depth = 0): boolean {
  if (depth > 8) return false
  if (typeof value === "string") {
    return tryParseJson(value, true).ok
  }
  if (Array.isArray(value)) {
    return value.some((item) => hasNestedJsonString(item, depth + 1))
  }
  if (value !== null && typeof value === "object") {
    return Object.values(value as Record<string, unknown>).some((v) =>
      hasNestedJsonString(v, depth + 1),
    )
  }
  return false
}

const YAML_LINE_RE = /^\s*(?:-\s+\S|[A-Za-z_][\w.-]*\s*:(?:\s+.*|\s*$))/
const JSON_LIKE_KEY_RE = /^\s*\{\s*"[^"]+"\s*:/

/**
 * 启发式判断文本语言：
 * 1. 合法 JSON 对象/数组 -> json
 * 2. 被后端 preview 截断但明显为 JSON 的文本（如以 `{"key":` 或 `[{"key":` 开头）-> json（仅高亮，不强行 parse）
 * 3. 多行 YAML 结构 -> yaml
 * 4. 其余回退为 text
 */
export function detectCodeLanguage(text: string): ResolvedCodeLanguage {
  const trimmed = text.trim()
  if (!trimmed) return "text"

  if (tryParseJson(trimmed, true).ok) {
    return "json"
  }

  if (
    JSON_LIKE_KEY_RE.test(trimmed) ||
    (trimmed.startsWith("[") && /^\[\s*\{\s*"[^"]+"\s*:/.test(trimmed))
  ) {
    return "json"
  }

  const lines = trimmed
    .split(/\r?\n/)
    .map((line) => line.trimEnd())
    .filter((line) => line.trim() !== "" && !line.trimStart().startsWith("#"))

  if (lines.length >= 2) {
    const matched = lines.filter((line) => YAML_LINE_RE.test(line)).length
    if (matched >= 2 && matched / lines.length >= 0.6) {
      return "yaml"
    }
  }

  return "text"
}

/** 按指定模式格式化 JSON 文本或对象。 */
export function formatJsonValue(
  rawText: string,
  parsedValue: unknown,
  mode: JsonFormatMode,
): string {
  switch (mode) {
    case "raw":
      return rawText
    case "compact":
      return JSON.stringify(parsedValue)
    case "expanded": {
      const { value } = expandNestedJson(parsedValue)
      return JSON.stringify(value, null, 2)
    }
    case "pretty":
    default:
      return JSON.stringify(parsedValue, null, 2)
  }
}

/** 格式化字节大小展示（UTF-8 估算）。 */
export function formatTextSize(text: string): string {
  const bytes = new TextEncoder().encode(text).length
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`
}

/**
 * 复制文本到剪贴板，兼容局域网非 HTTPS 环境下 navigator.clipboard 不可用的场景。
 */
export async function copyCodeText(text: string): Promise<boolean> {
  if (navigator.clipboard && window.isSecureContext) {
    try {
      await navigator.clipboard.writeText(text)
      return true
    } catch {
      // 回退到 execCommand
    }
  }

  try {
    const textarea = document.createElement("textarea")
    textarea.value = text
    textarea.setAttribute("readonly", "")
    textarea.style.position = "fixed"
    textarea.style.opacity = "0"
    textarea.style.pointerEvents = "none"
    document.body.appendChild(textarea)
    textarea.select()
    const ok = document.execCommand("copy")
    document.body.removeChild(textarea)
    return ok
  } catch {
    return false
  }
}
