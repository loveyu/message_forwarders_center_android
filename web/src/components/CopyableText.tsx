import { useEffect, useRef, useState, type MouseEvent } from "react"
import { App as AntdApp, Tooltip, Typography } from "antd"
import { CheckOutlined, CopyOutlined } from "@ant-design/icons"
import { copyCodeText } from "./codeTextUtils"

interface CopyableTextProps {
  text: string
  type?: "secondary" | "success" | "warning" | "danger"
  className?: string
  /** 复制成功提示标签（不传则提示“已复制到剪贴板”） */
  label?: string
}

/**
 * 可复制文本组件：复用 `copyCodeText`（含局域网 HTTP 隐藏 textarea 同步回退），
 * 仅在真实复制成功时切换对勾状态并给出反馈提示，替代 Antd `Typography.Text copyable`。
 */
export function CopyableText({ text, type, className, label }: CopyableTextProps) {
  const { message } = AntdApp.useApp()
  const [copied, setCopied] = useState(false)
  const timerRef = useRef<number | null>(null)

  useEffect(() => {
    return () => {
      if (timerRef.current !== null) {
        window.clearTimeout(timerRef.current)
      }
    }
  }, [])

  const handleCopy = (e: MouseEvent<HTMLButtonElement>) => {
    e.stopPropagation()
    void copyCodeText(text).then((ok) => {
      if (ok) {
        setCopied(true)
        message.success(label ? `已复制${label}` : "已复制到剪贴板")
        if (timerRef.current !== null) window.clearTimeout(timerRef.current)
        timerRef.current = window.setTimeout(() => {
          timerRef.current = null
          setCopied(false)
        }, 1500)
      } else {
        message.error("复制失败，请手动选中复制")
      }
    })
  }

  return (
    <span className="inline-flex max-w-full items-start gap-1">
      <Typography.Text type={type} className={className}>
        {text}
      </Typography.Text>
      <Tooltip title={copied ? "已复制" : "复制"}>
        <button
          type="button"
          aria-label="复制"
          onClick={handleCopy}
          className="mt-0.5 inline-flex shrink-0 cursor-pointer items-center border-0 bg-transparent p-0 text-xs text-blue-500 transition-colors hover:text-blue-400"
        >
          {copied ? <CheckOutlined className="text-emerald-500" /> : <CopyOutlined />}
        </button>
      </Tooltip>
    </span>
  )
}
