const YAML_KEYWORD_RE = /^(?:true|false|null|yes|no|on|off|~)$/i
const YAML_NUMBER_RE = /^[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?$|^0x[0-9a-fA-F]+$/
const YAML_UNSAFE_START_RE = /^[-?:,[\]{}#&*!|>'"%@`]/
const YAML_UNSAFE_INNER_RE = /(?::(?:\s|$)|(?:^|\s)#|[\t\r\n"\\])/

function formatYamlScalar(value: string): string {
  if (value === "") return '""'
  if (
    value !== value.trim() ||
    YAML_KEYWORD_RE.test(value) ||
    YAML_NUMBER_RE.test(value) ||
    YAML_UNSAFE_START_RE.test(value) ||
    YAML_UNSAFE_INNER_RE.test(value)
  ) {
    return JSON.stringify(value)
  }
  return value
}

function formatYamlKey(key: string): string {
  return /^[A-Za-z0-9_.-]+$/.test(key) && !YAML_KEYWORD_RE.test(key) ? key : JSON.stringify(key)
}

/** 将结构化 JS 值序列化为易读的 YAML 文本（无外部依赖）。 */
export function toYamlString(value: unknown, indent = 0): string {
  const pad = " ".repeat(indent)

  if (value === null || value === undefined) return "null"
  if (typeof value === "boolean" || typeof value === "number") return String(value)
  if (typeof value === "string") return formatYamlScalar(value)

  if (Array.isArray(value)) {
    if (value.length === 0) return "[]"
    return value
      .map((item) => {
        const isComplex = item !== null && typeof item === "object"
        if (!isComplex) {
          return `${pad}- ${toYamlString(item, indent + 2)}`
        }
        const nested = toYamlString(item, indent + 2)
        if (nested === "{}" || nested === "[]") {
          return `${pad}- ${nested}`
        }
        return `${pad}-\n${nested}`
      })
      .join("\n")
  }

  if (typeof value === "object") {
    const entries = Object.entries(value as Record<string, unknown>)
    if (entries.length === 0) return "{}"
    return entries
      .map(([k, v]) => {
        const keyStr = formatYamlKey(k)
        const isComplex = v !== null && typeof v === "object"
        if (!isComplex) {
          return `${pad}${keyStr}: ${toYamlString(v, indent + 2)}`
        }
        const nested = toYamlString(v, indent + 2)
        if (nested === "{}" || nested === "[]") {
          return `${pad}${keyStr}: ${nested}`
        }
        return `${pad}${keyStr}:\n${nested}`
      })
      .join("\n")
  }

  return JSON.stringify(String(value))
}

/** 线性计算文本行数，避免大文本 split 分配整份行数组。 */
export function countTextLines(text: string): number {
  if (!text) return 0
  let lines = 1
  for (let i = 0; i < text.length; i++) {
    if (text.charCodeAt(i) === 10) lines++
  }
  return lines
}

/** 线性计算 UTF-8 字节数，避免 TextEncoder 整份分配 Uint8Array。 */
export function getUtf8ByteLength(text: string): number {
  let bytes = 0
  for (let i = 0; i < text.length; i++) {
    const code = text.charCodeAt(i)
    if (code < 0x80) {
      bytes += 1
    } else if (code < 0x800) {
      bytes += 2
    } else if (code >= 0xd800 && code <= 0xdbff && i + 1 < text.length) {
      const next = text.charCodeAt(i + 1)
      if (next >= 0xdc00 && next <= 0xdfff) {
        bytes += 4
        i++
      } else {
        bytes += 3
      }
    } else {
      bytes += 3
    }
  }
  return bytes
}

/** 格式化字节大小展示（精确 UTF-8 字节计数）。 */
export function formatTextSize(text: string): string {
  const bytes = getUtf8ByteLength(text)
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`
}

/**
 * 复制文本到剪贴板，兼容局域网非 HTTPS 环境下 navigator.clipboard 不可用的场景。
 */
export async function copyCodeText(text: string): Promise<boolean> {
  if (!text) return false

  if (navigator.clipboard && window.isSecureContext) {
    try {
      await navigator.clipboard.writeText(text)
      return true
    } catch {
      // 安全上下文下 await 失败后已丢失瞬态用户手势，不再异步回退 execCommand。
      return false
    }
  }

  const prevActive = document.activeElement instanceof HTMLElement ? document.activeElement : null
  const container =
    prevActive?.closest<HTMLElement>('[role="dialog"], .ant-drawer-content, .ant-modal-content') ??
    document.body

  const textarea = document.createElement("textarea")
  try {
    textarea.value = text
    textarea.readOnly = true
    textarea.setAttribute("aria-hidden", "true")
    textarea.style.position = "fixed"
    textarea.style.top = "0"
    textarea.style.left = "-9999px"
    textarea.style.fontSize = "16px"
    container.appendChild(textarea)
    textarea.focus({ preventScroll: true })
    textarea.select()
    textarea.setSelectionRange(0, textarea.value.length)
    return document.execCommand("copy")
  } catch {
    return false
  } finally {
    textarea.remove()
    prevActive?.focus({ preventScroll: true })
  }
}
