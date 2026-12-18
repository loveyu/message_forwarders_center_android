import { useMemo, useState, type ReactNode } from "react"
import { App as AntdApp } from "antd"
import CodeMirror, { EditorView, type Extension } from "@uiw/react-codemirror"
import { json } from "@codemirror/lang-json"
import { yaml } from "@codemirror/lang-yaml"
import { oneDark } from "@codemirror/theme-one-dark"
import { useAppStore } from "@/core/store/app"
import { CodeBlockToolbar } from "./CodeBlockToolbar"
import {
  copyCodeText,
  detectCodeLanguage,
  formatStructuredValue,
  formatTextSize,
  hasExpandableString,
  tryParseAnyJson,
  tryParseFormUrlEncoded,
  type CodeFormatMode,
  type CodeLanguage,
  type ResolvedCodeLanguage,
} from "./codeFormatters"

export interface CodeBlockProps {
  /** 要展示的内容，支持字符串或 JSON 对象/数组。 */
  value: unknown
  /** 指定高亮语言，默认 auto 自动检测 JSON / YAML / FORM / TEXT。 */
  language?: CodeLanguage
  /** 工具栏左侧标题或标签。 */
  title?: ReactNode
  /** 编辑器最大高度，超出后内部滚动。 */
  maxHeight?: string
  /** 是否默认开启强制自动换行，默认 true。 */
  defaultWrap?: boolean
  /** 当传入 JSON 字符串时是否默认美化格式化，默认 true。 */
  defaultFormatted?: boolean
  /** 是否显示行号与代码折叠槽，默认 true。 */
  showLineNumbers?: boolean
  /** 紧凑模式（用于嵌套卡片/步骤内部）。 */
  compact?: boolean
  /** 空值占位文案。 */
  emptyText?: string
  /** 附加外层类名。 */
  className?: string
}

const LANGUAGE_LABELS: Record<ResolvedCodeLanguage, string> = {
  json: "JSON",
  yaml: "YAML",
  form: "FORM",
  text: "TEXT",
}

function buildViewerTheme(compact: boolean, wordWrap: boolean): Extension {
  return EditorView.theme({
    "&": {
      fontSize: compact ? "11.5px" : "12px",
      backgroundColor: "transparent",
    },
    "&.cm-focused": {
      outline: "none",
    },
    ".cm-scroller": {
      fontFamily:
        'ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, "Liberation Mono", monospace',
      lineHeight: compact ? "1.5" : "1.6",
      overflow: "auto",
    },
    ".cm-content": {
      padding: compact ? "6px 0" : "8px 0",
    },
    ".cm-line": {
      padding: "0 10px",
      ...(wordWrap
        ? {
            overflowWrap: "anywhere",
            wordBreak: "break-all",
          }
        : {}),
    },
    ".cm-gutters": {
      borderRight: "1px solid rgba(128, 128, 128, 0.14)",
      backgroundColor: "transparent",
      fontSize: "11px",
      userSelect: "none",
    },
    ".cm-lineNumbers .cm-gutterElement": {
      minWidth: "28px",
      padding: "0 6px 0 8px",
      opacity: 0.55,
    },
    ".cm-foldGutter .cm-gutterElement": {
      padding: "0 4px 0 0",
      opacity: 0.65,
    },
  })
}

/**
 * 通用只读代码与结构化数据展示组件。
 * 基于 CodeMirror 6，支持语法高亮、代码折叠、强制换行、JSON/截断 JSON/HTTP 表单格式转换、递归解码与一键复制。
 */
export function CodeBlock({
  value,
  language = "auto",
  title,
  maxHeight = "320px",
  defaultWrap = true,
  defaultFormatted = true,
  showLineNumbers = true,
  compact = false,
  emptyText = "(空内容)",
  className = "",
}: CodeBlockProps) {
  const { message } = AntdApp.useApp()
  const resolvedTheme = useAppStore((s) => s.resolvedTheme)

  const [wordWrap, setWordWrap] = useState(defaultWrap)
  const [prevValue, setPrevValue] = useState<unknown>(value)
  const [userFormatMode, setUserFormatMode] = useState<CodeFormatMode | null>(null)
  const [recursiveDecode, setRecursiveDecode] = useState(false)
  const [copied, setCopied] = useState(false)

  // 切换数据源时重置手动视图模式与递归解码开关，避免复用抽屉实例时跨记录串状态
  if (!Object.is(prevValue, value)) {
    setPrevValue(value)
    setUserFormatMode(null)
    setRecursiveDecode(false)
  }

  // 分析原始内容：识别对象/JSON/截断 JSON 与 HTTP x-www-form-urlencoded 表单数据，并缓存一次 pretty 结果供复用
  const analyzed = useMemo(() => {
    if (value === null || value === undefined || value === "") {
      return {
        isEmpty: true,
        isStringInput: typeof value === "string",
        rawText: "",
        prettyJsonText: "",
        isValidJson: false,
        isTruncated: false,
        isValidForm: false,
        isStructured: false,
        parsedData: undefined as unknown,
        hasExpandable: false,
        resolvedLang: (language === "auto" ? "text" : language) as ResolvedCodeLanguage,
      }
    }

    if (typeof value !== "string") {
      const pretty = JSON.stringify(value, null, 2) ?? ""
      return {
        isEmpty: false,
        isStringInput: false,
        rawText: "",
        prettyJsonText: pretty,
        isValidJson: true,
        isTruncated: false,
        isValidForm: false,
        isStructured: true,
        parsedData: value,
        hasExpandable: hasExpandableString(value),
        resolvedLang: (language === "auto" ? "json" : language) as ResolvedCodeLanguage,
      }
    }

    const parsedJson = tryParseAnyJson(value, language !== "json")
    const parsedForm =
      !parsedJson.ok && language === "auto" ? tryParseFormUrlEncoded(value) : { ok: false }
    const isStructured = parsedJson.ok || parsedForm.ok
    const parsedData = parsedJson.ok ? parsedJson.value : parsedForm.value
    const resolvedLang: ResolvedCodeLanguage =
      language === "auto"
        ? parsedJson.ok
          ? "json"
          : parsedForm.ok
            ? "form"
            : detectCodeLanguage(value)
        : language

    return {
      isEmpty: false,
      isStringInput: true,
      rawText: value,
      prettyJsonText: parsedJson.ok ? (JSON.stringify(parsedJson.value, null, 2) ?? "") : "",
      isValidJson: parsedJson.ok,
      isTruncated: Boolean(parsedJson.truncated || parsedForm.truncated),
      isValidForm: parsedForm.ok,
      isStructured,
      parsedData,
      hasExpandable: isStructured ? hasExpandableString(parsedData) : false,
      resolvedLang,
    }
  }, [value, language])

  // 表单编码与截断 JSON 始终允许回看原文；普通 JSON 字符串仅在原文与 pretty 不同时显示原文按钮
  const canShowRaw = useMemo(() => {
    if (analyzed.isValidForm || analyzed.isTruncated) return true
    if (!analyzed.isValidJson || !analyzed.isStringInput) return false
    return analyzed.rawText.trim() !== analyzed.prettyJsonText
  }, [analyzed])

  const defaultMode: CodeFormatMode = useMemo(() => {
    if (!analyzed.isStructured || !defaultFormatted) return "raw"
    return analyzed.isValidForm ? "raw" : "pretty"
  }, [analyzed.isStructured, analyzed.isValidForm, defaultFormatted])

  const activeMode: CodeFormatMode = useMemo(() => {
    if (!analyzed.isStructured) return "raw"
    const target = userFormatMode ?? defaultMode
    if (target === "compact" && !analyzed.isValidJson) return defaultMode
    if (target === "raw" && !canShowRaw) return defaultMode
    return target
  }, [analyzed, userFormatMode, defaultMode, canShowRaw])

  const isRecursiveActive =
    analyzed.isStructured && analyzed.hasExpandable && recursiveDecode && activeMode !== "raw"

  const displayText = useMemo(() => {
    if (analyzed.isEmpty) return ""
    if (!analyzed.isStructured) return analyzed.rawText
    // 复用 analyzed 阶段已计算好的 prettyJsonText，避免重复 JSON.stringify
    if (activeMode === "pretty" && !isRecursiveActive && analyzed.prettyJsonText) {
      return analyzed.prettyJsonText
    }
    return formatStructuredValue(analyzed.rawText, analyzed.parsedData, activeMode, isRecursiveActive)
  }, [analyzed, activeMode, isRecursiveActive])

  const displayLang: "json" | "yaml" | "text" = useMemo(() => {
    if (analyzed.isStructured) {
      if (activeMode === "yaml") return "yaml"
      if (activeMode === "raw") return analyzed.isValidJson ? "json" : "text"
      return "json"
    }
    return analyzed.resolvedLang === "form" ? "text" : analyzed.resolvedLang
  }, [analyzed.isStructured, analyzed.isValidJson, analyzed.resolvedLang, activeMode])

  const langBadge = useMemo(() => {
    if (analyzed.isValidForm) {
      const base = analyzed.isTruncated ? "FORM (截断)" : "FORM"
      if (activeMode === "yaml") return `${base} → YAML`
      if (activeMode === "raw") return base
      return `${base} → JSON`
    }
    if (analyzed.isValidJson) {
      const base = analyzed.isTruncated ? "JSON (截断)" : "JSON"
      return activeMode === "yaml" ? `${base} → YAML` : base
    }
    return LANGUAGE_LABELS[analyzed.resolvedLang]
  }, [
    analyzed.isValidForm,
    analyzed.isValidJson,
    analyzed.isTruncated,
    analyzed.resolvedLang,
    activeMode,
  ])

  const lineCount = useMemo(
    () => (displayText ? displayText.split(/\r?\n/).length : 0),
    [displayText],
  )
  const sizeLabel = useMemo(() => (displayText ? formatTextSize(displayText) : ""), [displayText])

  const extensions = useMemo(() => {
    const exts: Extension[] = [buildViewerTheme(compact, wordWrap)]
    if (displayLang === "json") {
      exts.push(json())
    } else if (displayLang === "yaml") {
      exts.push(yaml())
    }
    if (wordWrap) {
      exts.push(EditorView.lineWrapping)
    }
    return exts
  }, [displayLang, compact, wordWrap])

  const handleToggleRecursiveDecode = () => {
    const next = !recursiveDecode
    setRecursiveDecode(next)
    if (next && activeMode === "raw") {
      setUserFormatMode("pretty")
    }
  }

  const handleCopy = async () => {
    if (!displayText) return
    const ok = await copyCodeText(displayText)
    if (ok) {
      setCopied(true)
      message.success("已复制到剪贴板")
      window.setTimeout(() => setCopied(false), 1500)
    } else {
      message.error("复制失败，请手动选中复制")
    }
  }

  return (
    <div
      className={`min-w-0 max-w-full overflow-hidden rounded-md border border-black/12 bg-black/[0.02] dark:border-white/12 dark:bg-[#282c34] ${className}`}
    >
      <CodeBlockToolbar
        title={title}
        compact={compact}
        isEmpty={analyzed.isEmpty}
        langBadge={langBadge}
        lineCount={lineCount}
        sizeLabel={sizeLabel}
        isStructured={analyzed.isStructured}
        isValidJson={analyzed.isValidJson}
        isValidForm={analyzed.isValidForm}
        hasExpandable={analyzed.hasExpandable}
        canShowRaw={canShowRaw}
        activeMode={activeMode}
        isRecursiveActive={isRecursiveActive}
        wordWrap={wordWrap}
        copied={copied}
        onSelectMode={setUserFormatMode}
        onToggleRecursiveDecode={handleToggleRecursiveDecode}
        onToggleWordWrap={() => setWordWrap((w) => !w)}
        onCopy={() => void handleCopy()}
      />

      {analyzed.isEmpty ? (
        <div className="mono px-3 py-2 text-xs opacity-50">{emptyText}</div>
      ) : (
        <CodeMirror
          value={displayText}
          height="auto"
          maxHeight={maxHeight}
          theme={resolvedTheme === "dark" ? oneDark : "light"}
          extensions={extensions}
          editable={false}
          readOnly
          basicSetup={{
            lineNumbers: showLineNumbers,
            foldGutter: showLineNumbers && displayLang !== "text",
            highlightActiveLine: false,
            highlightActiveLineGutter: false,
            bracketMatching: true,
            autocompletion: false,
            history: false,
            allowMultipleSelections: false,
            searchKeymap: true,
            tabSize: 2,
          }}
        />
      )}
    </div>
  )
}
