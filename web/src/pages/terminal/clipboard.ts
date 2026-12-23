import type { Terminal } from "@xterm/xterm"

/**
 * 兼容 HTTP 非安全上下文（如局域网 `http://<手机IP>:<端口>`）的文本复制工具：
 * 优先调用 Clipboard API，不可用时回退至隐藏 textarea + execCommand("copy")。
 */
export async function copyTerminalText(text: string): Promise<boolean> {
  if (!text) return false
  // 仅在安全上下文中优先调用 Clipboard API，避免局域网 HTTP 跨 await 丢失用户手势激活态
  if (
    typeof window !== "undefined" &&
    window.isSecureContext &&
    typeof navigator !== "undefined" &&
    navigator.clipboard?.writeText
  ) {
    try {
      await navigator.clipboard.writeText(text)
      return true
    } catch {
      // 回退至同步 execCommand
    }
  }
  const textarea = document.createElement("textarea")
  textarea.value = text
  textarea.setAttribute("readonly", "")
  textarea.style.position = "fixed"
  textarea.style.top = "-9999px"
  textarea.style.left = "-9999px"
  document.body.appendChild(textarea)
  try {
    textarea.focus()
    textarea.select()
    return document.execCommand("copy")
  } catch {
    return false
  } finally {
    document.body.removeChild(textarea)
  }
}

/** 提取 xterm 当前可视窗口内的有效文本（自动合并换行并裁去末尾空行）。 */
export function extractTerminalVisibleText(term: Terminal): string {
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
