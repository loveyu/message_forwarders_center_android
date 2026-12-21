import { useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from "react"
import { App as AntdApp, Button, Tooltip } from "antd"
import {
  AlignLeftOutlined,
  CheckOutlined,
  CompressOutlined,
  CopyOutlined,
  MenuUnfoldOutlined,
} from "@ant-design/icons"
import CodeMirror, { EditorView, type Extension } from "@uiw/react-codemirror"
import { yaml } from "@codemirror/lang-yaml"
import { json } from "@codemirror/lang-json"
import { oneDark } from "@codemirror/theme-one-dark"
import { useAppStore } from "@/core/store/app"
import { copyCodeText, tryParseJson } from "./codeFormatters"
import { quickjsExtensions } from "./quickjsLanguage"

interface CodeEditorProps {
  value: string
  onChange?: (val: string) => void
  language: "yaml" | "json" | "javascript"
  height?: string
  /** 开启后编辑器容器使用 flex-1 占满父容器剩余高度并支持内部滚动。 */
  fillHeight?: boolean
  readOnly?: boolean
  placeholder?: string
  /** 是否显示顶部工具栏（语言标签、强制换行、JSON 格式化/压缩、复制）。 */
  showToolbar?: boolean
  /** 工具栏左侧自定义标题。 */
  title?: ReactNode
  /** 工具栏额外右侧状态/操作内容。 */
  toolbarExtra?: ReactNode
  /** 是否默认开启强制自动换行，默认 false（编辑配置时保持行对齐，可一键切换）。 */
  defaultWrap?: boolean
}

function buildEditorWrapTheme(wordWrap: boolean, fillHeight: boolean): Extension {
  return EditorView.theme({
    "&": fillHeight ? { height: "100%", maxHeight: "100%" } : {},
    "&.cm-focused": {
      outline: "none",
    },
    ".cm-scroller": fillHeight ? { overflow: "auto", height: "100%" } : {},
    ".cm-line": wordWrap
      ? {
          overflowWrap: "anywhere",
          wordBreak: "break-all",
        }
      : {},
  })
}

/** CodeMirror 6 轻量封装，自动跟随全局亮暗主题，支持强制换行与 JSON 格式化工具栏。 */
export function CodeEditor({
  value,
  onChange,
  language,
  height = "460px",
  fillHeight = false,
  readOnly = false,
  placeholder,
  showToolbar = false,
  title,
  toolbarExtra,
  defaultWrap = false,
}: CodeEditorProps) {
  const { message } = AntdApp.useApp()
  const resolvedTheme = useAppStore((s) => s.resolvedTheme)
  const [wordWrap, setWordWrap] = useState(defaultWrap)
  const [copied, setCopied] = useState(false)
  const copyTimerRef = useRef<number | null>(null)
  const onChangeRef = useRef(onChange)
  onChangeRef.current = onChange

  useEffect(() => {
    return () => {
      if (copyTimerRef.current !== null) {
        window.clearTimeout(copyTimerRef.current)
      }
    }
  }, [])

  const basicSetup = useMemo(
    () => ({
      lineNumbers: true,
      foldGutter: true,
      highlightActiveLine: !readOnly,
      tabSize: 2,
    }),
    [readOnly],
  )

  const handleEditorChange = useCallback((val: string) => {
    onChangeRef.current?.(val)
  }, [])

  const extensions = useMemo(() => {
    const exts: Extension[] = [buildEditorWrapTheme(wordWrap, fillHeight)]
    if (language === "yaml") {
      exts.unshift(yaml())
    } else if (language === "json") {
      exts.unshift(json())
    } else if (language === "javascript") {
      exts.unshift(...quickjsExtensions())
    }
    if (wordWrap) {
      exts.push(EditorView.lineWrapping)
    }
    return exts
  }, [language, wordWrap, fillHeight])

  const handleFormatJson = (compact: boolean) => {
    if (!onChange) return
    const parsed = tryParseJson(value, false)
    if (!parsed.ok) {
      message.error("当前内容不是合法的 JSON，无法格式化")
      return
    }
    onChange(compact ? JSON.stringify(parsed.value) : JSON.stringify(parsed.value, null, 2))
  }

  const handleCopy = async () => {
    if (!value) return
    const ok = await copyCodeText(value)
    if (ok) {
      setCopied(true)
      message.success("已复制到剪贴板")
      if (copyTimerRef.current !== null) window.clearTimeout(copyTimerRef.current)
      copyTimerRef.current = window.setTimeout(() => {
        copyTimerRef.current = null
        setCopied(false)
      }, 1500)
    } else {
      message.error("复制失败，请手动选中复制")
    }
  }

  return (
    <div
      className={
        fillHeight
          ? "flex min-h-0 max-w-full flex-1 flex-col overflow-hidden rounded-md border border-black/15 dark:border-white/15"
          : "min-w-0 max-w-full overflow-hidden rounded-md border border-black/15 dark:border-white/15"
      }
    >
      {showToolbar && (
        <div className="flex shrink-0 flex-wrap items-center justify-between gap-1.5 border-b border-black/10 bg-black/[0.03] px-2 py-1 dark:border-white/10 dark:bg-white/[0.04]">
          <div className="flex min-w-0 items-center gap-1.5 text-[11px]">
            {title && <span className="font-medium">{title}</span>}
            <span className="mono rounded bg-black/8 px-1.5 py-0 text-[10px] font-medium uppercase opacity-75 dark:bg-white/10">
              {language}
            </span>
            {toolbarExtra}
          </div>
          <div className="flex flex-wrap items-center gap-0.5">
            {language === "json" && !readOnly && onChange && (
              <>
                <Tooltip title="格式化 JSON">
                  <Button
                    size="small"
                    type="text"
                    icon={<AlignLeftOutlined />}
                    className="!h-5 !px-1.5 !text-[11px]"
                    onClick={() => handleFormatJson(false)}
                  >
                    格式化
                  </Button>
                </Tooltip>
                <Tooltip title="压缩为单行 JSON">
                  <Button
                    size="small"
                    type="text"
                    icon={<CompressOutlined />}
                    className="!h-5 !px-1.5 !text-[11px]"
                    onClick={() => handleFormatJson(true)}
                  >
                    压缩
                  </Button>
                </Tooltip>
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
            <Tooltip title="复制内容">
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
        </div>
      )}
      <div className={fillHeight ? "relative min-h-0 flex-1 overflow-hidden" : undefined}>
        <div className={fillHeight ? "absolute inset-0" : undefined}>
          <CodeMirror
            className={fillHeight ? "h-full" : undefined}
            style={fillHeight ? { height: "100%" } : undefined}
            value={value}
            height={fillHeight ? "100%" : height}
            theme={resolvedTheme === "dark" ? oneDark : "light"}
            extensions={extensions}
            editable={!readOnly}
            readOnly={readOnly}
            placeholder={placeholder}
            basicSetup={basicSetup}
            onChange={handleEditorChange}
          />
        </div>
      </div>
    </div>
  )
}
