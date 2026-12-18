export type CodeLanguage = "auto" | "json" | "yaml" | "text"
export type ResolvedCodeLanguage = "json" | "yaml" | "form" | "text"
export type CodeFormatMode = "pretty" | "compact" | "yaml" | "raw"

export interface JsonParseResult {
  ok: boolean
  value?: unknown
  truncated?: boolean
  truncatedInfo?: string
}

export interface FormParseResult {
  ok: boolean
  value?: Record<string, string | string[]>
  truncated?: boolean
  truncatedInfo?: string
}

const TRUNCATED_SUFFIX_RE = /(\.{3}\(truncated,\s*total=\d+\s*bytes\))$/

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

/** 清理被截断在字符串末尾的残缺反斜杠或半个 \uXXXX 转义，避免闭合引号失败。 */
function stripDanglingJsonEscape(str: string): string {
  // 处理末尾残缺的 \u、\u1、\u12、\u123
  const partialUnicode = str.match(/\\u[0-9a-fA-F]{0,3}$/)
  if (partialUnicode) {
    // 确认该 \u 前不是被偶数个反斜杠转义掉的字面量 \\u
    let backslashes = 0
    for (let i = str.length - partialUnicode[0].length - 1; i >= 0 && str[i] === "\\"; i--) {
      backslashes++
    }
    if (backslashes % 2 === 0) {
      return str.slice(0, str.length - partialUnicode[0].length)
    }
  }
  // 处理末尾奇数个反斜杠
  let trailingSlashes = 0
  for (let i = str.length - 1; i >= 0 && str[i] === "\\"; i--) {
    trailingSlashes++
  }
  return trailingSlashes % 2 === 1 ? str.slice(0, -1) : str
}

/** 扫描 JSON 片段，返回未闭合容器栈、是否位于字符串内、当前字符串起始下标及最后一个顶层/同级逗号位置。 */
function scanJsonPrefix(prefix: string): {
  stack: Array<"{" | "[">
  inString: boolean
  stringStart: number
  commaPositions: number[]
} {
  const stack: Array<"{" | "["> = []
  const commaPositions: number[] = []
  let inString = false
  let escaped = false
  let stringStart = -1

  for (let i = 0; i < prefix.length; i++) {
    const ch = prefix[i]
    if (inString) {
      if (escaped) {
        escaped = false
      } else if (ch === "\\") {
        escaped = true
      } else if (ch === '"') {
        inString = false
        stringStart = -1
      }
      continue
    }

    if (ch === '"') {
      inString = true
      stringStart = i
    } else if (ch === "{" || ch === "[") {
      stack.push(ch)
    } else if (ch === "}" || ch === "]") {
      stack.pop()
    } else if (ch === ",") {
      commaPositions.push(i)
    }
  }
  return { stack, inString, stringStart, commaPositions }
}

function closeJsonStack(stack: Array<"{" | "[">): string {
  let closing = ""
  for (let i = stack.length - 1; i >= 0; i--) {
    closing += stack[i] === "{" ? "}" : "]"
  }
  return closing
}

const TRAILING_PRIMITIVE_RE = /([:[,]\s*)(-?\d+(?:\.\d*)?(?:[eE][+-]?\d*)?|[a-zA-Z]+)$/
const COMPLETE_JSON_LITERALS = new Set(["true", "false", "null"])

/** 在未闭合的对象/数组末尾追加截断标记，避免截断在键名或回退后静默产生空对象或无提示丢失字段。 */
function appendTruncatedMarker(
  base: string,
  suffix: string,
  stack: Array<"{" | "[">,
): string {
  const cleaned = base.replace(/,\s*$/, "")
  const top = stack[stack.length - 1]
  if (top === "{") {
    const sep = cleaned.endsWith("{") ? "" : ","
    return `${cleaned}${sep}"__truncated__":${JSON.stringify(suffix)}`
  }
  if (top === "[") {
    const sep = cleaned.endsWith("[") ? "" : ","
    return `${cleaned}${sep}${JSON.stringify(suffix)}`
  }
  return cleaned
}

/**
 * 对后端预览截断的 JSON（以 `...(truncated, total=N bytes)` 结尾）进行容错闭合解析，
 * 便于前端格式化展示、转 YAML 与递归解码，同时在截断位置保留截断提示。
 */
export function tryParseTruncatedJson(text: string): JsonParseResult {
  const trimmed = text.trim()
  const match = trimmed.match(TRUNCATED_SUFFIX_RE)
  if (!match) return { ok: false }
  if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return { ok: false }

  const suffix = match[1]
  const rawPrefix = trimmed.slice(0, trimmed.length - suffix.length)
  if (!rawPrefix) return { ok: false }

  const tryCloseCandidate = (candidate: string, withMarker = false): unknown | undefined => {
    const scan = scanJsonPrefix(candidate)
    if (scan.inString || scan.stack.length === 0) return undefined
    const body = withMarker
      ? appendTruncatedMarker(candidate, suffix, scan.stack)
      : candidate.replace(/,\s*$/, "")
    const closing = closeJsonStack(scan.stack)
    try {
      const parsed: unknown = JSON.parse(body + closing)
      if (typeof parsed === "object" && parsed !== null) return parsed
    } catch {
      return undefined
    }
    return undefined
  }

  const scan = scanJsonPrefix(rawPrefix)
  const candidates: Array<{ text: string; withMarker: boolean }> = []

  if (scan.inString) {
    const safePrefix = stripDanglingJsonEscape(rawPrefix)
    // 判断截断的字符串是否为对象 key（前面最近的非空白字符为 `{` 或 `,` 且位于对象内）
    const beforeStr = rawPrefix.slice(0, scan.stringStart).trimEnd()
    const inObject = scan.stack[scan.stack.length - 1] === "{"
    const isObjectKey = inObject && (beforeStr.endsWith("{") || beforeStr.endsWith(","))

    if (isObjectKey) {
      // 丢弃残缺 key，在当前对象补充 __truncated__ 提示
      candidates.push({ text: beforeStr, withMarker: true })
    } else {
      // 字符串值内部被截断：直接把截断提示留在值末尾并闭合引号
      candidates.push({ text: `${safePrefix}${suffix}"`, withMarker: false })
    }
  } else {
    const t = rawPrefix.trimEnd()
    if (t.endsWith(":")) {
      candidates.push({ text: `${t}${JSON.stringify(suffix)}`, withMarker: false })
    } else {
      const primMatch = t.match(TRAILING_PRIMITIVE_RE)
      if (primMatch && !COMPLETE_JSON_LITERALS.has(primMatch[2])) {
        // 截断在数字或残缺关键字中间：转为带截断标记的字符串，避免伪造完整数值
        const head = t.slice(0, t.length - primMatch[2].length)
        candidates.push({ text: `${head}${JSON.stringify(primMatch[2] + suffix)}`, withMarker: false })
      } else {
        candidates.push({ text: t, withMarker: true })
      }
    }
  }

  // 若直接闭合失败，逐步回退到最近的逗号处重新闭合并附加截断提示（最多回退 5 次）
  for (let i = scan.commaPositions.length - 1, steps = 0; i >= 0 && steps < 5; i--, steps++) {
    candidates.push({ text: rawPrefix.slice(0, scan.commaPositions[i]), withMarker: true })
  }

  for (const cand of candidates) {
    const parsed = tryCloseCandidate(cand.text, cand.withMarker)
    if (parsed !== undefined) {
      return { ok: true, value: parsed, truncated: true, truncatedInfo: suffix }
    }
  }
  return { ok: false }
}

/** 统一解析合法 JSON 或后端截断的 JSON。 */
export function tryParseAnyJson(text: string, strictContainer = true): JsonParseResult {
  const strict = tryParseJson(text, strictContainer)
  if (strict.ok) return strict
  return tryParseTruncatedJson(text)
}

/** 尝试将单个字符串字段解码为结构化数据（JSON / 截断 JSON / URL 编码表单）。 */
function tryDecodeEmbeddedString(text: string): { ok: boolean; value?: unknown } {
  const jsonRes = tryParseAnyJson(text, true)
  if (jsonRes.ok) return { ok: true, value: jsonRes.value }
  const formRes = tryParseFormUrlEncoded(text)
  if (formRes.ok) return { ok: true, value: formRes.value }
  return { ok: false }
}

/** 递归检测并展开值内部嵌套的编码字符串（JSON、截断 JSON、URL 编码表单）。 */
export function expandNestedValues(
  value: unknown,
  depth = 0,
): { value: unknown; expanded: boolean } {
  if (depth > 8) return { value, expanded: false }

  if (typeof value === "string") {
    const decoded = tryDecodeEmbeddedString(value)
    if (decoded.ok) {
      const inner = expandNestedValues(decoded.value, depth + 1)
      return { value: inner.value, expanded: true }
    }
    return { value, expanded: false }
  }

  if (Array.isArray(value)) {
    let anyExpanded = false
    const next = value.map((item) => {
      const res = expandNestedValues(item, depth + 1)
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
      const res = expandNestedValues(v, depth + 1)
      if (res.expanded) anyExpanded = true
      next[k] = res.value
    }
    return { value: anyExpanded ? next : value, expanded: anyExpanded }
  }

  return { value, expanded: false }
}

/** 判断结构化值内部是否包含可递归解码的字符串（JSON / 截断 JSON / URL 编码表单）。 */
export function hasExpandableString(value: unknown, depth = 0): boolean {
  if (depth > 8) return false
  if (typeof value === "string") {
    return tryDecodeEmbeddedString(value).ok
  }
  if (Array.isArray(value)) {
    return value.some((item) => hasExpandableString(item, depth + 1))
  }
  if (value !== null && typeof value === "object") {
    return Object.values(value as Record<string, unknown>).some((v) =>
      hasExpandableString(v, depth + 1),
    )
  }
  return false
}

const YAML_LINE_RE = /^\s*(?:-\s+\S|[A-Za-z_][\w.-]*\s*:(?:\s+.*|\s*$))/
const JSON_LIKE_KEY_RE = /^\s*\{\s*"[^"]+"\s*:/
const URL_SCHEME_RE = /^[a-z][a-z0-9+.-]*:\/\//i
const FORM_KEY_RE = /^[^=\s&]+$/
const PERCENT_ENCODED_RE = /%[0-9a-fA-F]{2}/

/**
 * 尝试将单行 HTTP application/x-www-form-urlencoded 文本解析为键值对象（兼容后端截断后缀）。
 * 同名键自动合并为数组；要求不含换行、非完整 URL，且至少含 2 个键值对（或单键值对含百分号编码）以避免普通文本误判。
 */
export function tryParseFormUrlEncoded(text: string): FormParseResult {
  const trimmed = text.trim()
  if (!trimmed || /[\r\n]/.test(trimmed)) return { ok: false }
  if (trimmed.startsWith("{") || trimmed.startsWith("[") || URL_SCHEME_RE.test(trimmed)) {
    return { ok: false }
  }

  const truncMatch = trimmed.match(TRUNCATED_SUFFIX_RE)
  const truncatedInfo = truncMatch ? truncMatch[1] : undefined
  const body = truncatedInfo ? trimmed.slice(0, trimmed.length - truncatedInfo.length) : trimmed
  if (!body) return { ok: false }

  const rawPairs = body.split("&")
  // 允许末尾存在单个尾随 `&`（如 `a=1&b=2&`）
  if (rawPairs.length > 1 && rawPairs[rawPairs.length - 1] === "") {
    rawPairs.pop()
  }

  // 截断发生在最后一个键名处（尚未出现 `=`）时，剥离残缺键名并补 __truncated__ 标记
  let danglingTruncatedKey = false
  if (truncatedInfo && rawPairs.length > 1 && !rawPairs[rawPairs.length - 1].includes("=")) {
    const last = rawPairs[rawPairs.length - 1]
    if (!FORM_KEY_RE.test(last)) return { ok: false }
    rawPairs.pop()
    danglingTruncatedKey = true
  }
  if (rawPairs.length === 0) return { ok: false }

  for (const pair of rawPairs) {
    const eqIdx = pair.indexOf("=")
    if (eqIdx <= 0) return { ok: false }
    const rawKey = pair.slice(0, eqIdx)
    if (!FORM_KEY_RE.test(rawKey)) return { ok: false }
  }

  // 单键值对仅在包含 URL 百分号编码时视为 form-urlencoded，避免普通 `k=v` 文本被误判
  if (rawPairs.length === 1 && !PERCENT_ENCODED_RE.test(rawPairs[0])) {
    return { ok: false }
  }

  const parseSource = rawPairs.join("&")
  const params = new URLSearchParams(parseSource)
  // 使用无原型对象存储键值，防止 `__proto__` 等特殊字段名被原型 setter 静默吞掉
  const result = Object.create(null) as Record<string, string | string[]>
  let count = 0
  let lastKey: string | null = null
  for (const [k, v] of params.entries()) {
    count++
    lastKey = k
    if (k in result) {
      const existing = result[k]
      result[k] = Array.isArray(existing) ? [...existing, v] : [existing, v]
    } else {
      result[k] = v
    }
  }
  if (count === 0) return { ok: false }

  if (truncatedInfo) {
    if (danglingTruncatedKey || !lastKey) {
      result["__truncated__"] = truncatedInfo
    } else {
      const lastVal = result[lastKey]
      if (Array.isArray(lastVal)) {
        lastVal[lastVal.length - 1] = `${lastVal[lastVal.length - 1]}${truncatedInfo}`
      } else {
        result[lastKey] = `${lastVal}${truncatedInfo}`
      }
    }
  }

  return truncatedInfo
    ? { ok: true, value: result, truncated: true, truncatedInfo }
    : { ok: true, value: result }
}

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

/**
 * 启发式判断文本语言：
 * 1. 合法 JSON 对象/数组 -> json
 * 2. 合法 application/x-www-form-urlencoded -> form
 * 3. 被后端 preview 截断但明显为 JSON 的文本（如以 `{"key":` 或 `[{"key":` 开头）-> json（仅高亮，不强行 parse）
 * 4. 多行 YAML 结构 -> yaml
 * 5. 其余回退为 text
 */
export function detectCodeLanguage(text: string): ResolvedCodeLanguage {
  const trimmed = text.trim()
  if (!trimmed) return "text"

  if (tryParseJson(trimmed, true).ok) {
    return "json"
  }

  if (tryParseFormUrlEncoded(trimmed).ok) {
    return "form"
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

/** 按指定模式格式化结构化数据（JSON / 截断 JSON / URL 编码表单），支持递归解码嵌套字符串。 */
export function formatStructuredValue(
  rawText: string,
  parsedValue: unknown,
  mode: CodeFormatMode,
  recursiveDecode = false,
): string {
  if (mode === "raw") return rawText
  const targetValue = recursiveDecode ? expandNestedValues(parsedValue).value : parsedValue
  switch (mode) {
    case "compact":
      return JSON.stringify(targetValue)
    case "yaml":
      return toYamlString(targetValue)
    case "pretty":
    default:
      return JSON.stringify(targetValue, null, 2)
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
