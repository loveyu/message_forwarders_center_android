import { FitAddon } from "@xterm/addon-fit"
import { Terminal } from "@xterm/xterm"
import "@xterm/xterm/css/xterm.css"

interface AndroidTerminalBridge {
  onTerminalReady: () => void
  sendInputBase64: (b64: string) => void
  onTerminalResize: (rows: number, cols: number) => void
  notifyModifierConsumed: () => void
  copyToClipboard: (text: string, source: string) => void
  openTextSelector: (text: string) => void
}

interface EmbeddedTermHandle {
  writeBase64: (b64: string) => void
  reset: () => void
  setFontSize: (size: number) => void
  setModifiers: (ctrl: boolean, alt: boolean) => void
  focus: () => void
  copySelectionOrVisible: () => void
  openTextSelector: () => void
}

declare global {
  interface Window {
    FlowGateTerminalBridge?: AndroidTerminalBridge
    __fgTerm?: EmbeddedTermHandle
  }
}

function encodeBase64(text: string): string {
  const bytes = new TextEncoder().encode(text)
  let binary = ""
  for (let i = 0; i < bytes.length; i += 1) {
    binary += String.fromCharCode(bytes[i])
  }
  return btoa(binary)
}

function decodeBase64(b64: string): Uint8Array {
  const binary = atob(b64)
  const out = new Uint8Array(binary.length)
  for (let i = 0; i < binary.length; i += 1) {
    out[i] = binary.charCodeAt(i)
  }
  return out
}

const container = document.getElementById("terminal-root")
if (container) {
  const term = new Terminal({
    cursorBlink: true,
    fontSize: 13,
    fontFamily: "ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace",
    scrollback: 5000,
    theme: {
      background: "#0d1117",
      foreground: "#e6edf3",
      cursor: "#58a6ff",
      selectionBackground: "#264f78",
    },
  })
  const fitAddon = new FitAddon()
  term.loadAddon(fitAddon)
  term.open(container)

  let ctrlSticky = false
  let altSticky = false

  const syncSize = () => {
    fitAddon.fit()
    window.FlowGateTerminalBridge?.onTerminalResize(term.rows, term.cols)
  }

  const extractVisibleText = (): string => {
    const buf = term.buffer.active
    const start = buf.viewportY
    const end = Math.min(buf.length, start + term.rows)
    const lines: string[] = []
    for (let y = start; y < end; y += 1) {
      const line = buf.getLine(y)
      if (!line) continue
      const text = line.translateToString(true)
      if (line.isWrapped && lines.length > 0) {
        lines[lines.length - 1] += text
      } else {
        lines.push(text)
      }
    }
    while (lines.length > 0 && lines[lines.length - 1].trim() === "") {
      lines.pop()
    }
    return lines.join("\n")
  }

  const extractBufferText = (maxLines: number): string => {
    const buf = term.buffer.active
    const end = buf.length
    const start = Math.max(0, end - maxLines)
    const lines: string[] = []
    for (let y = start; y < end; y += 1) {
      const line = buf.getLine(y)
      if (!line) continue
      const text = line.translateToString(true)
      if (line.isWrapped && lines.length > 0) {
        lines[lines.length - 1] += text
      } else {
        lines.push(text)
      }
    }
    while (lines.length > 0 && lines[lines.length - 1].trim() === "") {
      lines.pop()
    }
    return lines.join("\n")
  }

  const openSelector = () => {
    const text = extractBufferText(400)
    window.FlowGateTerminalBridge?.openTextSelector(text)
  }

  // 移动端长按终端静止 450ms 自动切入原生选字视图（带系统水滴手柄精准选词复制）
  let longPressTimer: number | null = null
  let touchStartX = 0
  let touchStartY = 0
  const cancelLongPress = () => {
    if (longPressTimer !== null) {
      window.clearTimeout(longPressTimer)
      longPressTimer = null
    }
  }
  container.addEventListener(
    "touchstart",
    (e) => {
      cancelLongPress()
      if (e.touches.length !== 1) return
      touchStartX = e.touches[0].clientX
      touchStartY = e.touches[0].clientY
      longPressTimer = window.setTimeout(() => {
        longPressTimer = null
        openSelector()
      }, 450)
    },
    { passive: true },
  )
  container.addEventListener(
    "touchmove",
    (e) => {
      if (longPressTimer === null || e.touches.length !== 1) return
      const dx = Math.abs(e.touches[0].clientX - touchStartX)
      const dy = Math.abs(e.touches[0].clientY - touchStartY)
      if (dx > 12 || dy > 12) cancelLongPress()
    },
    { passive: true },
  )
  container.addEventListener("touchend", cancelLongPress, { passive: true })
  container.addEventListener("touchcancel", cancelLongPress, { passive: true })

  const triggerCopy = () => {
    const selected = term.getSelection()
    if (selected) {
      window.FlowGateTerminalBridge?.copyToClipboard(selected, "selection")
      term.clearSelection()
      return
    }
    const visible = extractVisibleText()
    window.FlowGateTerminalBridge?.copyToClipboard(visible, "screen")
  }

  // 拦截系统长按「复制」菜单事件，把 xterm.js 内部选区同步写入系统剪贴板
  document.addEventListener("copy", (e) => {
    const selected = term.getSelection()
    if (!selected) return
    e.preventDefault()
    e.clipboardData?.setData("text/plain", selected)
    window.FlowGateTerminalBridge?.copyToClipboard(selected, "selection")
  })

  // 外接键盘支持 Ctrl+Shift+C 直接复制
  term.attachCustomKeyEventHandler((ev) => {
    if (ev.type === "keydown" && ev.ctrlKey && ev.shiftKey && ev.key.toLowerCase() === "c") {
      triggerCopy()
      return false
    }
    return true
  })

  term.onData((data) => {
    let payload = data
    let consumed = false
    if (ctrlSticky && data.length === 1) {
      const code = data.toUpperCase().charCodeAt(0)
      if (code >= 64 && code <= 95) {
        payload = String.fromCharCode(code - 64)
        consumed = true
      }
    }
    if (altSticky && data.length > 0) {
      payload = `\u001b${payload}`
      consumed = true
    }
    if (consumed) {
      ctrlSticky = false
      altSticky = false
      window.FlowGateTerminalBridge?.notifyModifierConsumed()
    }
    window.FlowGateTerminalBridge?.sendInputBase64(encodeBase64(payload))
  })

  let resizeTimer: number | null = null
  const scheduleFit = () => {
    if (resizeTimer !== null) window.clearTimeout(resizeTimer)
    resizeTimer = window.setTimeout(() => {
      resizeTimer = null
      syncSize()
    }, 60)
  }

  new ResizeObserver(scheduleFit).observe(container)
  window.addEventListener("resize", scheduleFit)

  window.__fgTerm = {
    writeBase64(b64: string) {
      if (!b64) return
      term.write(decodeBase64(b64))
    },
    reset() {
      term.reset()
    },
    setFontSize(size: number) {
      term.options.fontSize = Math.max(10, Math.min(22, size))
      scheduleFit()
    },
    setModifiers(ctrl: boolean, alt: boolean) {
      ctrlSticky = ctrl
      altSticky = alt
    },
    focus() {
      term.focus()
    },
    copySelectionOrVisible() {
      triggerCopy()
    },
    openTextSelector() {
      openSelector()
    },
  }

  requestAnimationFrame(() => {
    syncSize()
    window.FlowGateTerminalBridge?.onTerminalReady()
  })
}
