import type { ReactNode } from "react"
import { Button, Tooltip } from "antd"
import {
  AlignLeftOutlined,
  BranchesOutlined,
  CheckOutlined,
  CodeOutlined,
  CompressOutlined,
  CopyOutlined,
  FileTextOutlined,
  MenuUnfoldOutlined,
} from "@ant-design/icons"
import type { CodeFormatMode } from "./codeFormatters"

export interface CodeBlockToolbarProps {
  title?: ReactNode
  compact: boolean
  isEmpty: boolean
  langBadge: string
  lineCount: number
  sizeLabel: string
  isStructured: boolean
  isValidJson: boolean
  isValidForm: boolean
  hasExpandable: boolean
  canShowRaw: boolean
  activeMode: CodeFormatMode
  isRecursiveActive: boolean
  wordWrap: boolean
  copied: boolean
  onSelectMode: (mode: CodeFormatMode) => void
  onToggleRecursiveDecode: () => void
  onToggleWordWrap: () => void
  onCopy: () => void
}

/** CodeBlock 顶部工具栏：展示语言徽标、行数体积与格式转换/递归解码/换行/复制操作。 */
export function CodeBlockToolbar({
  title,
  compact,
  isEmpty,
  langBadge,
  lineCount,
  sizeLabel,
  isStructured,
  isValidJson,
  isValidForm,
  hasExpandable,
  canShowRaw,
  activeMode,
  isRecursiveActive,
  wordWrap,
  copied,
  onSelectMode,
  onToggleRecursiveDecode,
  onToggleWordWrap,
  onCopy,
}: CodeBlockToolbarProps) {
  return (
    <div
      className={`flex flex-wrap items-center justify-between gap-1.5 border-b border-black/10 bg-black/[0.03] px-2 dark:border-white/10 dark:bg-white/[0.04] ${
        compact ? "py-0.5" : "py-1"
      }`}
    >
      <div className="flex min-w-0 items-center gap-1.5 text-[11px]">
        {title && <span className="font-medium">{title}</span>}
        <span className="mono rounded bg-black/8 px-1.5 py-0 text-[10px] font-medium opacity-75 dark:bg-white/10">
          {langBadge}
        </span>
        {!isEmpty && (
          <span className="mono text-[10px] opacity-55">
            {lineCount} 行 · {sizeLabel}
          </span>
        )}
      </div>

      {!isEmpty && (
        <div className="flex flex-wrap items-center gap-0.5">
          {isStructured && (
            <>
              <Tooltip title={isValidForm ? "转为格式化 JSON 显示" : "格式化缩进显示"}>
                <Button
                  size="small"
                  type={activeMode === "pretty" ? "primary" : "text"}
                  ghost={activeMode === "pretty"}
                  icon={<AlignLeftOutlined />}
                  className="!h-5 !px-1.5 !text-[11px]"
                  onClick={() => onSelectMode("pretty")}
                >
                  {isValidForm ? "JSON" : "格式化"}
                </Button>
              </Tooltip>
              <Tooltip title="转为 YAML 格式显示">
                <Button
                  size="small"
                  type={activeMode === "yaml" ? "primary" : "text"}
                  ghost={activeMode === "yaml"}
                  icon={<CodeOutlined />}
                  className="!h-5 !px-1.5 !text-[11px]"
                  onClick={() => onSelectMode("yaml")}
                >
                  YAML
                </Button>
              </Tooltip>
              {isValidJson && (
                <Tooltip title="压缩为单行 JSON">
                  <Button
                    size="small"
                    type={activeMode === "compact" ? "primary" : "text"}
                    ghost={activeMode === "compact"}
                    icon={<CompressOutlined />}
                    className="!h-5 !px-1.5 !text-[11px]"
                    onClick={() => onSelectMode("compact")}
                  >
                    压缩
                  </Button>
                </Tooltip>
              )}
              {hasExpandable && (
                <Tooltip title="递归解码内部嵌套的 JSON、截断 JSON 与 URL 编码表单字符串（可与 JSON/YAML 视图组合）">
                  <Button
                    size="small"
                    type={isRecursiveActive ? "primary" : "text"}
                    ghost={isRecursiveActive}
                    icon={<BranchesOutlined />}
                    className="!h-5 !px-1.5 !text-[11px]"
                    onClick={onToggleRecursiveDecode}
                  >
                    递归解码
                  </Button>
                </Tooltip>
              )}
              {canShowRaw && (
                <Tooltip title="查看未转换的原始文本">
                  <Button
                    size="small"
                    type={activeMode === "raw" ? "primary" : "text"}
                    ghost={activeMode === "raw"}
                    icon={<FileTextOutlined />}
                    className="!h-5 !px-1.5 !text-[11px]"
                    onClick={() => onSelectMode("raw")}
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
              onClick={onToggleWordWrap}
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
              onClick={onCopy}
            >
              复制
            </Button>
          </Tooltip>
        </div>
      )}
    </div>
  )
}
