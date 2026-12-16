import { useMemo, useState, type ReactNode } from "react"
import { App as AntdApp, Button, Tooltip } from "antd"
import {
  AlignLeftOutlined,
  BranchesOutlined,
  CheckOutlined,
  CompressOutlined,
  CopyOutlined,
  FileTextOutlined,
  MenuUnfoldOutlined,
} from "@ant-design/icons"
import CodeMirror, { EditorView, type Extension } from "@uiw/react-codemirror"
import { json } from "@codemirror/lang-json"
import { yaml } from "@codemirror/lang-yaml"
import { oneDark } from "@codemirror/theme-one-dark"
import { useAppStore } from "@/core/store/app"
import {
  copyCodeText,
  detectCodeLanguage,
  formatJsonValue,
  formatTextSize,
  hasNestedJsonString,
  tryParseJson,
  type CodeLanguage,
  type JsonFormatMode,
  type ResolvedCodeLanguage,
} from "./codeFormatters"

export interface CodeBlockProps {
  /** 要展示的内容，支持字符串或 JSON 对象/数组。 */
  value: unknown
  /** 指定高亮语言，默认 auto 自动检测 JSON / YAML / TEXT。 */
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
 * 基于 CodeMirror 6，支持语法高亮、代码折叠、强制换行、JSON 美化/压缩/嵌套展开与一键复制。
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
  const [formatMode, setFormatMode] = useState<JsonFormatMode>(
    defaultFormatted ? "pretty" : "raw",
  )
  const [copied, setCopied] = useState(false)

  // 分析原始内容：区分对象输入与字符串输入，判断是否合法 JSON 以及是否含嵌套 JSON 字符串
  const analyzed = useMemo(() => {
    if (value === null || value === undefined || value === "") {
      return {
        isEmpty: true,
        isStringInput: typeof value === "string",
        rawText: "",
        isValidJson: false,
        parsedJson: undefined as unknown,
        hasNestedJson: false,
        resolvedLang: (language === "auto" ? "text" : language) as ResolvedCodeLanguage,
      }
    }

    if (typeof value !== "string") {
      const pretty = JSON.stringify(value, null, 2) ?? ""
      return {
        isEmpty: false,
        isStringInput: false,
        rawText: pretty,
        isValidJson: true,
        parsedJson: value,
        hasNestedJson: hasNestedJsonString(value),
        resolvedLang: (language === "auto" ? "json" : language) as ResolvedCodeLanguage,
      }
    }

    const parsed = tryParseJson(value, language !== "json")
    const resolvedLang: ResolvedCodeLanguage =
      language === "auto" ? (parsed.ok ? "json" : detectCodeLanguage(value)) : language

    return {
      isEmpty: false,
      isStringInput: true,
      rawText: value,
      isValidJson: parsed.ok,
      parsedJson: parsed.value,
      hasNestedJson: parsed.ok ? hasNestedJsonString(parsed.value) : false,
      resolvedLang,
    }
  }, [value, language])

  // 当原始字符串本身与 pretty 结果不同时，才需要展示“原文”切换按钮
  const rawDiffersFromPretty = useMemo(() => {
    if (!analyzed.isValidJson || !analyzed.isStringInput) return false
    const pretty = JSON.stringify(analyzed.parsedJson, null, 2)
    return analyzed.rawText.trim() !== pretty
  }, [analyzed])

  const activeMode: JsonFormatMode = useMemo(() => {
    if (!analyzed.isValidJson) return "raw"
    if (formatMode === "expanded" && !analyzed.hasNestedJson) return "pretty"
    if (formatMode === "raw" && !rawDiffersFromPretty) return "pretty"
    return formatMode
  }, [analyzed.isValidJson, analyzed.hasNestedJson, formatMode, rawDiffersFromPretty])

  const displayText = useMemo(() => {
    if (analyzed.isEmpty) return ""
    if (!analyzed.isValidJson) return analyzed.rawText
    return formatJsonValue(analyzed.rawText, analyzed.parsedJson, activeMode)
  }, [analyzed, activeMode])

  const lineCount = useMemo(
    () => (displayText ? displayText.split(/\r?\n/).length : 0),
    [displayText],
  )
  const sizeLabel = useMemo(() => (displayText ? formatTextSize(displayText) : ""), [displayText])

  const extensions = useMemo(() => {
    const exts: Extension[] = [buildViewerTheme(compact, wordWrap)]
    if (analyzed.resolvedLang === "json") {
      exts.push(json())
    } else if (analyzed.resolvedLang === "yaml") {
      exts.push(yaml())
    }
    if (wordWrap) {
      exts.push(EditorView.lineWrapping)
    }
    return exts
  }, [analyzed.resolvedLang, compact, wordWrap])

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
      <div
        className={`flex flex-wrap items-center justify-between gap-1.5 border-b border-black/10 bg-black/[0.03] px-2 dark:border-white/10 dark:bg-white/[0.04] ${
          compact ? "py-0.5" : "py-1"
        }`}
      >
        <div className="flex min-w-0 items-center gap-1.5 text-[11px]">
          {title && <span className="font-medium">{title}</span>}
          <span className="mono rounded bg-black/8 px-1.5 py-0 text-[10px] font-medium opacity-75 dark:bg-white/10">
            {LANGUAGE_LABELS[analyzed.resolvedLang]}
          </span>
          {!analyzed.isEmpty && (
            <span className="mono text-[10px] opacity-55">
              {lineCount} 行 · {sizeLabel}
            </span>
          )}
        </div>

        {!analyzed.isEmpty && (
          <div className="flex flex-wrap items-center gap-0.5">
            {analyzed.isValidJson && (
              <>
                <Tooltip title="格式化缩进显示">
                  <Button
                    size="small"
                    type={activeMode === "pretty" ? "primary" : "text"}
                    ghost={activeMode === "pretty"}
                    icon={<AlignLeftOutlined />}
                    className="!h-5 !px-1.5 !text-[11px]"
                    onClick={() => setFormatMode("pretty")}
                  >
                    格式化
                  </Button>
                </Tooltip>
                <Tooltip title="压缩为单行 JSON">
                  <Button
                    size="small"
                    type={activeMode === "compact" ? "primary" : "text"}
                    ghost={activeMode === "compact"}
                    icon={<CompressOutlined />}
                    className="!h-5 !px-1.5 !text-[11px]"
                    onClick={() => setFormatMode("compact")}
                  >
                    压缩
                  </Button>
                </Tooltip>
                {analyzed.hasNestedJson && (
                  <Tooltip title="递归展开内部转义的 JSON 字符串">
                    <Button
                      size="small"
                      type={activeMode === "expanded" ? "primary" : "text"}
                      ghost={activeMode === "expanded"}
                      icon={<BranchesOutlined />}
                      className="!h-5 !px-1.5 !text-[11px]"
                      onClick={() =>
                        setFormatMode((prev) => (prev === "expanded" ? "pretty" : "expanded"))
                      }
                    >
                      解嵌套
                    </Button>
                  </Tooltip>
                )}
                {rawDiffersFromPretty && (
                  <Tooltip title="查看未格式化的原始文本">
                    <Button
                      size="small"
                      type={activeMode === "raw" ? "primary" : "text"}
                      ghost={activeMode === "raw"}
                      icon={<FileTextOutlined />}
                      className="!h-5 !px-1.5 !text-[11px]"
                      onClick={() => setFormatMode("raw")}
                    >
                      原文
                    </Button>
                  </Tooltip>
                )}
              </>
            )}

            <Tooltip title={wordWrap ? "已开启强制换行，点击切换为横向滚动" : "点击开启强制换行"}>
              <Button
                size="small"
                type={wordWrap ? "primary" : "text"}
                ghost={wordWrap}
                icon={<MenuUnfoldOutlined />}
                className="!h-5 !px-1.5 !text-[11px]"
                onClick={() => setWordWrap((w) => !w)}
              >
                换行
              </Button>
            </Tooltip>

            <Tooltip title="复制当前内容">
              <Button
                size="small"
                type="text"
                icon={copied ? <CheckOutlined className="text-emerald-500" /> : <CopyOutlined />}
                className="!h-5 !px-1.5 !text-[11px]"
                onClick={() => void handleCopy()}
              >
                复制
              </Button>
            </Tooltip>
          </div>
        )}
      </div>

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
            foldGutter: showLineNumbers && analyzed.resolvedLang !== "text",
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
