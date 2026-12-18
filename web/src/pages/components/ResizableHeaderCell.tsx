import { useEffect, useRef, type ThHTMLAttributes } from "react"

export interface ResizableHeaderCellProps extends ThHTMLAttributes<HTMLTableCellElement> {
  resizableWidth?: number
  minWidth?: number
  maxWidth?: number
  onResizeWidth?: (width: number) => void
  onResizeEnd?: (width: number) => void
  onResetWidth?: () => void
}

/** 支持右边缘拖拽调宽与双击复位的表头单元格。 */
export function ResizableHeaderCell({
  resizableWidth,
  minWidth = 80,
  maxWidth = 960,
  onResizeWidth,
  onResizeEnd,
  onResetWidth,
  children,
  className,
  style,
  ...restProps
}: ResizableHeaderCellProps) {
  const cleanupRef = useRef<(() => void) | null>(null)

  useEffect(() => {
    return () => {
      cleanupRef.current?.()
    }
  }, [])

  if (!resizableWidth || !onResizeWidth) {
    return (
      <th className={className} style={style} {...restProps}>
        {children}
      </th>
    )
  }

  const handlePointerDown = (e: React.PointerEvent<HTMLSpanElement>) => {
    // 仅响应鼠标主按键或触控/笔按压，避免右键触发上下文菜单吞掉 pointerup 导致全局光标与监听器泄漏
    if (e.pointerType === "mouse" && e.button !== 0) return
    e.preventDefault()
    e.stopPropagation()

    cleanupRef.current?.()

    const startX = e.clientX
    const startWidth = resizableWidth
    let latestWidth = startWidth
    document.body.style.userSelect = "none"
    document.body.style.cursor = "col-resize"

    const onMove = (moveEvent: PointerEvent) => {
      const next = Math.max(
        minWidth,
        Math.min(maxWidth, Math.round(startWidth + moveEvent.clientX - startX)),
      )
      latestWidth = next
      onResizeWidth(next)
    }

    const cleanup = () => {
      document.body.style.userSelect = ""
      document.body.style.cursor = ""
      window.removeEventListener("pointermove", onMove)
      window.removeEventListener("pointerup", onFinish)
      window.removeEventListener("pointercancel", onFinish)
      window.removeEventListener("blur", onFinish)
      cleanupRef.current = null
    }

    const onFinish = () => {
      cleanup()
      onResizeEnd?.(latestWidth)
    }

    cleanupRef.current = cleanup
    window.addEventListener("pointermove", onMove)
    window.addEventListener("pointerup", onFinish)
    window.addEventListener("pointercancel", onFinish)
    window.addEventListener("blur", onFinish)
  }

  return (
    <th
      {...restProps}
      className={`${className ?? ""} relative select-none`.trim()}
      style={style}
    >
      {children}
      <span
        role="separator"
        aria-orientation="vertical"
        title="拖动调整列宽，双击恢复默认"
        onPointerDown={handlePointerDown}
        onClick={(e) => e.stopPropagation()}
        onDoubleClick={(e) => {
          e.stopPropagation()
          onResetWidth?.()
        }}
        className="group absolute top-0 right-0 bottom-0 z-10 flex w-2.5 cursor-col-resize items-center justify-center"
      >
        <span className="h-3/5 w-[2px] rounded-full bg-black/10 transition-colors group-hover:bg-blue-500 dark:bg-white/15" />
      </span>
    </th>
  )
}
