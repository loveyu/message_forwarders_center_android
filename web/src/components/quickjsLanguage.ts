import {
  autocompletion,
  type Completion,
  type CompletionContext,
  type CompletionResult,
} from "@codemirror/autocomplete"
import { javascript, javascriptLanguage } from "@codemirror/lang-javascript"
import { syntaxTree } from "@codemirror/language"
import { linter, type Diagnostic } from "@codemirror/lint"
import type { Extension } from "@uiw/react-codemirror"
import { DebugApiError } from "@/core/api/client"
import type { ScriptRunData } from "@/core/api/types"

/** 兼容旧版手机端 `/scripts/run` 返回 HTTP 500 时，从 DebugApiError.details 中还原日志与耗时。 */
export function extractScriptRunFromError(err: unknown): ScriptRunData | null {
  if (!(err instanceof DebugApiError) || !err.details) return null
  const d = err.details
  if (typeof d.scriptOk !== "boolean" && !Array.isArray(d.logs)) return null
  return {
    scriptOk: false,
    output: typeof d.output === "string" ? d.output : undefined,
    logs: Array.isArray(d.logs) ? d.logs.map((x) => String(x)) : [],
    error: typeof d.error === "string" ? d.error : err.message,
    durationMs: typeof d.durationMs === "number" ? d.durationMs : 0,
  }
}

export interface LocalSyntaxCheckResult {
  valid: boolean
  error?: string
  line?: number
  column?: number
}

const HOST_MEMBERS: Record<string, Completion[]> = {
  net: [
    {
      label: "getCurrentWifi",
      type: "method",
      detail: "() => WifiEvent | null",
      info: "获取当前活跃 WiFi 状态（ssid / bssid / ip / validated / captivePortal / networkHandle）",
      apply: "getCurrentWifi()",
    },
    {
      label: "reportConnectivity",
      type: "method",
      detail: "(networkHandle?, hasConnectivity?) => boolean",
      info: "通知系统重新探测指定 WiFi 的网络连通性（Portal 认证通过后快速解除 CAPTIVE_PORTAL）",
      apply: "reportConnectivity(handle, true)",
    },
  ],
  http: [
    {
      label: "get",
      type: "method",
      detail: "(url, opts?) => HttpResponse",
      info: "同步发起 GET 请求（自动绑定当前 WiFi networkHandle；opts 支持 headers / timeoutMs / followRedirects / insecureSsl / networkHandle）",
      apply: "get(",
    },
    {
      label: "post",
      type: "method",
      detail: "(url, body, opts?) => HttpResponse",
      info: "同步发起 POST 请求（opts 支持 contentType / headers / timeoutMs / followRedirects / networkHandle）",
      apply: "post(",
    },
    {
      label: "request",
      type: "method",
      detail: "(opts) => HttpResponse",
      info: "通用同步 HTTP 请求（opts: { method, url, body, contentType, headers, timeoutMs, followRedirects, insecureSsl, networkHandle }）",
      apply: "request({ method: \"GET\", url: \"\" })",
    },
  ],
  storage: [
    {
      label: "get",
      type: "method",
      detail: "(key, opts?) => string | null",
      info: "读取脚本持久化键值（opts: { shared?: boolean }）",
      apply: "get(",
    },
    {
      label: "set",
      type: "method",
      detail: "(key, val, opts?) => void",
      info: "写入脚本持久化键值（val 为 null 时删除）",
      apply: "set(",
    },
    {
      label: "remove",
      type: "method",
      detail: "(key, opts?) => void",
      info: "删除指定键",
      apply: "remove(",
    },
    {
      label: "keys",
      type: "method",
      detail: "(prefix?, opts?) => string[]",
      info: "按前缀列出已保存的键名",
      apply: "keys(",
    },
  ],
  ui: [
    {
      label: "notify",
      type: "method",
      detail: "({ title, message, url?, tag? }) => void",
      info: "发送系统通知",
      apply: "notify({ title: \"\", message: \"\" })",
    },
    {
      label: "showPopup",
      type: "method",
      detail: "(opts) => PopupResult",
      info: "弹出交互卡片/网页弹窗（mode: card | html | url）",
      apply: "showPopup({ mode: \"card\", title: \"\", message: \"\" })",
    },
    {
      label: "openUrl",
      type: "method",
      detail: "(url) => boolean",
      info: "调用系统浏览器打开指定 URL",
      apply: "openUrl(",
    },
  ],
  log: [
    { label: "debug", type: "method", detail: "(...args) => void", info: "写入 DEBUG 级别 SCRIPT 日志" },
    { label: "info", type: "method", detail: "(...args) => void", info: "写入 INFO 级别 SCRIPT 日志" },
    { label: "warn", type: "method", detail: "(...args) => void", info: "写入 WARN 级别 SCRIPT 日志" },
    { label: "error", type: "method", detail: "(...args) => void", info: "写入 ERROR 级别 SCRIPT 日志" },
  ],
  console: [
    { label: "log", type: "method", detail: "(...args) => void", info: "输出调试日志到试跑结果" },
    { label: "warn", type: "method", detail: "(...args) => void", info: "输出警告日志" },
    { label: "error", type: "method", detail: "(...args) => void", info: "输出错误日志" },
  ],
  event: [
    { label: "event", type: "property", detail: "string", info: "事件类型：wifi_captive_portal / wifi_available / wifi_validated / wifi_bssid_changed / wifi_lost" },
    { label: "ssid", type: "property", detail: "string | null", info: "WiFi SSID" },
    { label: "bssid", type: "property", detail: "string | null", info: "WiFi AP BSSID" },
    { label: "ip", type: "property", detail: "string | null", info: "WiFi 网卡 IPv4 地址" },
    { label: "validated", type: "property", detail: "boolean", info: "是否已通过系统外网验证" },
    { label: "captivePortal", type: "property", detail: "boolean", info: "是否处于 Captive Portal 状态" },
    { label: "networkHandle", type: "property", detail: "number", info: "Android Network Handle（供 http/net 绑定网卡）" },
    { label: "timestamp", type: "property", detail: "number", info: "事件触发时间戳（毫秒）" },
  ],
  JSON: [
    { label: "parse", type: "method", detail: "(text) => any", info: "解析 JSON 字符串" },
    { label: "stringify", type: "method", detail: "(value, replacer?, space?) => string", info: "序列化为 JSON 字符串" },
  ],
  Object: [
    { label: "keys", type: "method", detail: "(obj) => string[]" },
    { label: "values", type: "method", detail: "(obj) => any[]" },
    { label: "entries", type: "method", detail: "(obj) => [string, any][]" },
    { label: "assign", type: "method", detail: "(target, ...sources) => object" },
  ],
  Date: [
    { label: "now", type: "method", detail: "() => number", info: "当前 Unix 时间戳（毫秒）" },
  ],
}

const GLOBAL_COMPLETIONS: Completion[] = [
  // FlowGate 宿主对象
  { label: "event", type: "variable", detail: "WifiEvent | null", info: "当前触发事件的上下文对象" },
  { label: "config", type: "variable", detail: "Record<string, any>", info: "来自主 YAML scripts[].config 的配置对象" },
  { label: "net", type: "namespace", detail: "FlowGate API", info: "WiFi 状态查询与连通性重探" },
  { label: "http", type: "namespace", detail: "FlowGate API", info: "支持绑定 WiFi 网卡的同步 HTTP 客户端" },
  { label: "storage", type: "namespace", detail: "FlowGate API", info: "脚本持久化 KV 存储" },
  { label: "ui", type: "namespace", detail: "FlowGate API", info: "系统通知、弹窗与打开链接" },
  { label: "log", type: "namespace", detail: "FlowGate API", info: "写入 FlowGate SCRIPT 运行日志" },
  { label: "console", type: "namespace", detail: "QuickJS", info: "输出日志到试跑结果" },
  { label: "globalThis", type: "variable", detail: "object" },
  // 常用 ES 关键词与内置对象
  ...[
    "const",
    "let",
    "var",
    "function",
    "return",
    "if",
    "else",
    "for",
    "while",
    "do",
    "switch",
    "case",
    "default",
    "break",
    "continue",
    "try",
    "catch",
    "finally",
    "throw",
    "new",
    "typeof",
    "instanceof",
    "in",
    "of",
    "true",
    "false",
    "null",
    "undefined",
  ].map((kw): Completion => ({ label: kw, type: "keyword" })),
  { label: "JSON", type: "namespace", detail: "built-in" },
  { label: "Date", type: "class", detail: "built-in" },
  { label: "Math", type: "namespace", detail: "built-in" },
  { label: "RegExp", type: "class", detail: "built-in" },
  { label: "Object", type: "class", detail: "built-in" },
  { label: "Array", type: "class", detail: "built-in" },
  { label: "String", type: "class", detail: "built-in" },
  { label: "Number", type: "class", detail: "built-in" },
  { label: "Boolean", type: "class", detail: "built-in" },
  { label: "Error", type: "class", detail: "built-in" },
  { label: "encodeURIComponent", type: "function", detail: "(str) => string" },
  { label: "decodeURIComponent", type: "function", detail: "(str) => string" },
  { label: "parseInt", type: "function", detail: "(str, radix?) => number" },
  { label: "parseFloat", type: "function", detail: "(str) => number" },
]

function quickjsCompletionSource(context: CompletionContext): CompletionResult | null {
  // 优先匹配 `obj.prop` 形式的宿主 API 成员补全
  const memberMatch = context.matchBefore(/\b([A-Za-z_$][\w$]*)\.([A-Za-z_$][\w$]*)?$/)
  if (memberMatch) {
    const dotIdx = memberMatch.text.indexOf(".")
    const objName = memberMatch.text.slice(0, dotIdx)
    const members = HOST_MEMBERS[objName]
    if (members) {
      return {
        from: memberMatch.from + dotIdx + 1,
        options: members,
        validFor: /^[\w$]*$/,
      }
    }
  }

  const word = context.matchBefore(/[A-Za-z_$][\w$]*/)
  if (!word || (word.from === word.to && !context.explicit)) return null
  return {
    from: word.from,
    options: GLOBAL_COMPLETIONS,
    validFor: /^[\w$]*$/,
  }
}

const FUNCTION_ANCESTOR_NODES = new Set([
  "FunctionDeclaration",
  "FunctionExpression",
  "ArrowFunction",
  "MethodDeclaration",
])

function isInsideFunction(node: { parent: { name: string; parent: unknown } | null }): boolean {
  let curr = node.parent as { name: string; parent: unknown } | null
  while (curr) {
    if (FUNCTION_ANCESTOR_NODES.has(curr.name)) return true
    curr = curr.parent as { name: string; parent: unknown } | null
  }
  return false
}

function collectQuickJsDiagnostics(code: string, tree?: ReturnType<typeof syntaxTree>): Diagnostic[] {
  const trimmed = code.trim()
  if (!trimmed) return []

  const diagnostics: Diagnostic[] = []
  const ast = tree ?? javascriptLanguage.parser.parse(code)
  ast.iterate({
    enter(node) {
      if (node.type.isError) {
        const from = node.from
        const to = Math.max(node.to, Math.min(node.from + 1, code.length))
        diagnostics.push({
          from,
          to,
          severity: "error",
          message: "JavaScript 语法错误（请检查括号、引号或语句完整性）",
        })
        return
      }
      if (node.name === "ImportDeclaration" || node.name === "ExportDeclaration") {
        diagnostics.push({
          from: node.from,
          to: Math.max(node.to, Math.min(node.from + 1, code.length)),
          severity: "error",
          message: "QuickJS 独立脚本不支持 ES Module 的 import / export 语法",
        })
        return
      }
      if (node.name === "ReturnStatement" && !isInsideFunction(node.node)) {
        diagnostics.push({
          from: node.from,
          to: Math.max(node.to, Math.min(node.from + 1, code.length)),
          severity: "error",
          message: "QuickJS 脚本顶层不支持 return 语句（请包裹在函数内或直接使用表达式返回值）",
        })
      }
    },
  })

  // AST 无错误时再通过 JS 引擎补充校验重复声明、非法正则等细粒度语法
  if (diagnostics.length === 0) {
    try {
      new Function(code)
    } catch (err) {
      diagnostics.push({
        from: 0,
        to: Math.min(code.length, 1),
        severity: "error",
        message: err instanceof Error ? err.message : String(err),
      })
    }
  }

  return diagnostics
}

/**
 * 浏览器本地即时校验 QuickJS 脚本语法（与编辑器 linter 及 QuickJS Script 编译语义保持一致，绝不执行代码）。
 */
export function validateQuickJsLocally(code: string): LocalSyntaxCheckResult {
  if (!code.trim()) {
    return { valid: false, error: "脚本内容不能为空" }
  }
  const diagnostics = collectQuickJsDiagnostics(code)
  if (diagnostics.length > 0) {
    const first = diagnostics[0]
    const prefix = code.slice(0, first.from)
    const lines = prefix.split("\n")
    return {
      valid: false,
      error: first.message,
      line: lines.length,
      column: lines[lines.length - 1].length + 1,
    }
  }
  return { valid: true }
}

function quickjsLinter(): Extension {
  return linter(
    (view) => {
      const code = view.state.doc.toString()
      if (!code.trim()) return []
      return collectQuickJsDiagnostics(code, syntaxTree(view.state))
    },
    { delay: 300 },
  )
}

/** QuickJS 专用 CodeMirror 扩展：JS 语法高亮 + 关键词与宿主 API 自动补全 + 本地语法校验波浪线。 */
export function quickjsExtensions(): Extension[] {
  return [
    javascript(),
    autocompletion({
      override: [quickjsCompletionSource],
      activateOnTyping: true,
    }),
    quickjsLinter(),
  ]
}
