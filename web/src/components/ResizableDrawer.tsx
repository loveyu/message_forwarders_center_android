import { useEffect, useRef, useState } from "react"
import { Drawer, Tooltip, type DrawerProps } from "antd"
import { useIsMobile } from "@/core/hooks/useIsMobile"

const DEFAULT_MIN_WIDTH = 440
const DEFAULT_MAX_WIDTH = 1800
const VIEWPORT_MARGIN = 64

function resolveDefaultWidth(defaultWidth: number | (() => number)): number {
  return typeof defaultWidth === "function" ? defaultWidth() : defaultWidth
}

function getViewportWidth(): number {
  return typeof window === "undefined" ? DEFAULT_MAX_WIDTH : window.innerWidth
}

function clampWidth(
  width: number,
  minWidth: number,
  maxWidth: number,
  viewportWidth = getViewportWidth(),
): number {
  const maxAllowed = Math.max(minWidth, Math.min(viewportWidth - VIEWPORT_MARGIN, maxWidth))
  return Math.max(minWidth, Math.min(Math.round(width), maxAllowed))
}

function readStoredWidth(
  storageKey: string,
  defaultWidth: number | (() => number),
  minWidth: number,
  maxWidth: number,
): number {
  try {
    const raw = window.localStorage.getItem(storageKey)
    const parsed = raw ? Number(raw) : NaN
    if (Number.isFinite(parsed) && parsed >= minWidth) {
      return Math.min(Math.round(parsed), maxWidth)
    }
  } catch {
    // 忽略本地存储异常
  }
  return clampWidth(resolveDefaultWidth(defaultWidth), minWidth, maxWidth)
}

function writeStoredWidth(storageKey: string, width: number): void {
  try {
    window.localStorage.setItem(storageKey, String(width))
  } catch {
    // 忽略本地存储异常
  }
}

export interface ResizableDrawerProps extends Omit<DrawerProps, "size" | "resizable"> {
  /** localStorage 持久化键名，用于记住当前抽屉上次拖动的宽度 */
  storageKey: string
  /** PC 端默认宽度（像素或计算函数） */
  defaultWidth: number | (() => number)
  /** PC 端允许拖动的最小宽度，默认 440px */
  minWidth?: number
  /** PC 端允许拖动的最大宽度，默认 1800px */
  maxWidth?: number
}

/**
 * PC 端支持左边缘拖动调宽与宽度持久化的通用详情抽屉，移动端自动回退为全屏宽度。
 */
export function ResizableDrawer({
  storageKey,
  defaultWidth,
  minWidth = DEFAULT_MIN_WIDTH,
  maxWidth = DEFAULT_MAX_WIDTH,
  extra,
  styles,
  ...rest
}: ResizableDrawerProps) {
  const isMobile = useIsMobile()
  const [viewportWidth, setViewportWidth] = useState<number>(getViewportWidth)
  const [preferredWidth, setPreferredWidth] = useState<number>(() =>
    readStoredWidth(storageKey, defaultWidth, minWidth, maxWidth),
  )
  const latestWidthRef = useRef(preferredWidth)

  // 监听视口缩放，仅钳制当前展示宽度而不覆写持久化偏好
  useEffect(() => {
    const onWindowResize = () => setViewportWidth(window.innerWidth)
    window.addEventListener("resize", onWindowResize)
    return () => window.removeEventListener("resize", onWindowResize)
  }, [])

  const displayWidth = clampWidth(preferredWidth, minWidth, maxWidth, viewportWidth)

  const handleResize = (size: number) => {
    const next = clampWidth(size, minWidth, maxWidth, viewportWidth)
    latestWidthRef.current = next
    setPreferredWidth(next)
  }

  const handleResizeEnd = () => {
    if (!isMobile) {
      writeStoredWidth(storageKey, latestWidthRef.current)
    }
  }

  const resetDrawerWidth = () => {
    const next = clampWidth(resolveDefaultWidth(defaultWidth), minWidth, maxWidth, viewportWidth)
    latestWidthRef.current = next
    setPreferredWidth(next)
    if (!isMobile) {
      writeStoredWidth(storageKey, next)
    }
  }

  const widthResetButton = (
    <Tooltip title="拖动左边缘可调整抽屉宽度，点击此处恢复默认宽度">
      <button
        type="button"
        onClick={resetDrawerWidth}
        className="mono cursor-pointer rounded border border-black/10 bg-transparent px-2 py-0.5 text-xs text-black/55 transition-colors hover:border-blue-400 hover:text-blue-500 dark:border-white/15 dark:text-white/55"
      >
        {displayWidth}px
      </button>
    </Tooltip>
  )

  const mergedExtra = isMobile ? (
    extra
  ) : extra ? (
    <div className="flex items-center gap-2">
      {extra}
      {widthResetButton}
    </div>
  ) : (
    widthResetButton
  )

  const mergedStyles: DrawerProps["styles"] = isMobile
    ? styles
    : typeof styles === "function"
      ? (info) => ({ dragger: { width: 6 }, ...styles(info) })
      : { dragger: { width: 6 }, ...styles }

  return (
    <Drawer
      {...rest}
      size={isMobile ? "100%" : displayWidth}
      resizable={
        isMobile
          ? undefined
          : {
              onResize: handleResize,
              onResizeEnd: handleResizeEnd,
            }
      }
      styles={mergedStyles}
      extra={mergedExtra}
    />
  )
}
