import { useCallback, useEffect, useImperativeHandle, useRef, forwardRef } from "react"
import { FitAddon } from "@xterm/addon-fit"
import { Terminal } from "@xterm/xterm"
import "@xterm/xterm/css/xterm.css"
import { DebugApiError } from "@/core/api/client"
import { debugApi } from "@/core/api/endpoints"
import { useAppStore } from "@/core/store/app"
import { copyTerminalText, extractTerminalVisibleText } from "./clipboard"

export interface XtermViewportHandle {
  sendText: (text: string) => void
  clear: () => void
  focus: () => void
  copySelectionOrVisible: () => Promise<{ ok: boolean; source: "selection" | "screen"; length: number }>
  getSize: () => { rows: number; cols: number }
}

interface XtermViewportProps {
  sessionId: string
  fontSize: number
  onSessionExit?: (sessionId: string, exitCode: number | null) => void
  onCopySuccess?: (source: "selection" | "screen", length: number) => void
  onError?: (message: string) => void
}

function decodeBase64(b64: string): Uint8Array {
  const binary = atob(b64)
  const out = new Uint8Array(binary.length)
  for (let i = 0; i < binary.length; i += 1) {
    out[i] = binary.charCodeAt(i)
  }
  return out
}

function encodeBase64(text: string): string {
  const bytes = new TextEncoder().encode(text)
  let binary = ""
  for (let i = 0; i < bytes.length; i += 1) {
    binary += String.fromCharCode(bytes[i])
  }
  return btoa(binary)
}

/**
 * 基于 `@xterm/xterm` 的 Web 终端视口：
 * - 通过事件唤醒长轮询读取手机端 PTY 输出（含重连历史回放）；
 * - 串行合包发送用户输入，保证高频击键与粘贴不乱序。
 */
export const XtermViewport = forwardRef<XtermViewportHandle, XtermViewportProps>(
  function XtermViewport({ sessionId, fontSize, onSessionExit, onCopySuccess, onError }, ref) {
    const token = useAppStore((s) => s.token)
    const authRequired = useAppStore((s) => s.authRequired)
    const containerRef = useRef<HTMLDivElement | null>(null)
    const termRef = useRef<Terminal | null>(null)
    const fitRef = useRef<FitAddon | null>(null)
    const inputBufferRef = useRef<string>("")
    const flushingRef = useRef<boolean>(false)
    const sessionIdRef = useRef<string>(sessionId)
    const onExitRef = useRef(onSessionExit)
    const onCopyRef = useRef(onCopySuccess)
    const onErrorRef = useRef(onError)

    useEffect(() => {
      if (sessionIdRef.current !== sessionId) {
        inputBufferRef.current = ""
      }
      sessionIdRef.current = sessionId
    }, [sessionId])

    useEffect(() => {
      onExitRef.current = onSessionExit
      onCopyRef.current = onCopySuccess
      onErrorRef.current = onError
    }, [onSessionExit, onCopySuccess, onError])

    const flushInput = useCallback(async () => {
      if (flushingRef.current) return
      flushingRef.current = true
      try {
        while (inputBufferRef.current.length > 0) {
          const targetId = sessionIdRef.current
          const chunk = inputBufferRef.current
          inputBufferRef.current = ""
          await debugApi.writeTerminalInput({
            id: targetId,
            dataBase64: encodeBase64(chunk),
          })
        }
      } catch (err) {
        if (
          !(err instanceof DebugApiError && err.status === 401) &&
          !useAppStore.getState().authRequired
        ) {
          onErrorRef.current?.(err instanceof Error ? err.message : "发送终端输入失败")
        }
      } finally {
        flushingRef.current = false
        if (inputBufferRef.current.length > 0) {
          void flushInput()
        }
      }
    }, [])

    const enqueueInput = useCallback(
      (data: string) => {
        if (!data) return
        inputBufferRef.current += data
        void flushInput()
      },
      [flushInput],
    )

    useImperativeHandle(
      ref,
      () => ({
        sendText(text: string) {
          enqueueInput(text)
          termRef.current?.focus()
        },
        clear() {
          termRef.current?.clear()
        },
        focus() {
          termRef.current?.focus()
        },
        async copySelectionOrVisible() {
          const term = termRef.current
          if (!term) return { ok: false, source: "screen", length: 0 }
          const selected = term.getSelection()
          const source: "selection" | "screen" = selected ? "selection" : "screen"
          const text = selected || extractTerminalVisibleText(term)
          if (!text) return { ok: false, source, length: 0 }
          const ok = await copyTerminalText(text)
          if (ok && selected) term.clearSelection()
          return { ok, source, length: text.length }
        },
        getSize() {
          const t = termRef.current
          return { rows: t?.rows ?? 28, cols: t?.cols ?? 100 }
        },
      }),
      [enqueueInput],
    )

    // 初始化 xterm 实例并监听尺寸变化
    useEffect(() => {
      const el = containerRef.current
      if (!el) return

      const term = new Terminal({
        cursorBlink: true,
        fontSize,
        fontFamily: "ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace",
        scrollback: 8000,
        theme: {
          background: "#0d1117",
          foreground: "#e6edf3",
          cursor: "#58a6ff",
          selectionBackground: "#264f78",
        },
      })
      const fitAddon = new FitAddon()
      term.loadAddon(fitAddon)
      term.open(el)
      termRef.current = term
      fitRef.current = fitAddon

      const syncResize = () => {
        fitAddon.fit()
        if (term.rows > 0 && term.cols > 0 && sessionIdRef.current) {
          void debugApi
            .resizeTerminalSession({
              id: sessionIdRef.current,
              rows: term.rows,
              cols: term.cols,
            })
            .catch(() => {})
        }
      }

      const dataDisp = term.onData((data) => {
        enqueueInput(data)
      })

      // 支持 Ctrl+Shift+C / Cmd+C（有选区）直接复制，兼容非 HTTPS 局域网页面
      term.attachCustomKeyEventHandler((ev) => {
        if (ev.type !== "keydown") return true
        const key = ev.key.toLowerCase()
        const isCopyShortcut =
          (ev.ctrlKey && ev.shiftKey && key === "c") ||
          (ev.metaKey && !ev.ctrlKey && key === "c" && term.hasSelection())
        if (isCopyShortcut) {
          const selected = term.getSelection()
          if (selected) {
            void copyTerminalText(selected).then((ok) => {
              if (ok) {
                term.clearSelection()
                onCopyRef.current?.("selection", selected.length)
              }
            })
          }
          return false
        }
        return true
      })

      // 拦截浏览器「复制」事件，保证右键或菜单复制也能拿到 xterm 选区
      const handleDomCopy = (e: ClipboardEvent) => {
        if (!el.contains(document.activeElement) && document.activeElement !== el) return
        const selected = term.getSelection()
        if (!selected) return
        e.preventDefault()
        e.clipboardData?.setData("text/plain", selected)
        onCopyRef.current?.("selection", selected.length)
      }
      document.addEventListener("copy", handleDomCopy)

      // 鼠标右键点击且有选区时直接复制，贴合常见终端习惯
      const handleContextMenu = (e: MouseEvent) => {
        const selected = term.getSelection()
        if (!selected) return
        e.preventDefault()
        void copyTerminalText(selected).then((ok) => {
          if (ok) {
            term.clearSelection()
            onCopyRef.current?.("selection", selected.length)
          }
        })
      }
      el.addEventListener("contextmenu", handleContextMenu)

      let resizeTimer: number | null = null
      const scheduleResize = () => {
        if (resizeTimer !== null) window.clearTimeout(resizeTimer)
        resizeTimer = window.setTimeout(() => {
          resizeTimer = null
          syncResize()
        }, 80)
      }

      const observer = new ResizeObserver(scheduleResize)
      observer.observe(el)
      window.addEventListener("resize", scheduleResize)
      requestAnimationFrame(() => {
        fitAddon.fit()
        term.focus()
      })

      return () => {
        if (resizeTimer !== null) window.clearTimeout(resizeTimer)
        observer.disconnect()
        window.removeEventListener("resize", scheduleResize)
        document.removeEventListener("copy", handleDomCopy)
        el.removeEventListener("contextmenu", handleContextMenu)
        dataDisp.dispose()
        term.dispose()
        termRef.current = null
        fitRef.current = null
      }
      // fontSize 变更由下方单独 effect 更新，避免重建 Terminal 丢失屏幕内容
      // eslint-disable-next-line react-hooks/exhaustive-deps
    }, [])

    useEffect(() => {
      const term = termRef.current
      const fit = fitRef.current
      if (!term || !fit) return
      term.options.fontSize = fontSize
      fit.fit()
      if (term.rows > 0 && term.cols > 0 && sessionId) {
        void debugApi
          .resizeTerminalSession({ id: sessionId, rows: term.rows, cols: term.cols })
          .catch(() => {})
      }
    }, [fontSize, sessionId])

    // 切换 sessionId 或鉴权恢复时重置画布并启动长轮询输出流
    useEffect(() => {
      const term = termRef.current
      const fit = fitRef.current
      if (!term || !sessionId || !token || authRequired) return

      term.reset()
      inputBufferRef.current = ""
      if (fit) {
        fit.fit()
        if (term.rows > 0 && term.cols > 0) {
          void debugApi
            .resizeTerminalSession({ id: sessionId, rows: term.rows, cols: term.cols })
            .catch(() => {})
        }
      }

      const controller = new AbortController()
      let cursor = 0
      let firstLoad = true

      const pollLoop = async () => {
        while (!controller.signal.aborted) {
          if (useAppStore.getState().authRequired) break
          try {
            const chunk = await debugApi.readTerminalOutput(
              {
                id: sessionId,
                cursor,
                waitMs: firstLoad ? 0 : 10_000,
              },
              { signal: controller.signal },
            )
            if (controller.signal.aborted) break
            firstLoad = false
            cursor = chunk.nextOffset
            if (chunk.dataBase64) {
              term.write(decodeBase64(chunk.dataBase64))
            }
            if (!chunk.alive) {
              term.writeln(
                `\r\n\u001b[33m[终端会话已退出，exitCode=${chunk.exitCode ?? "unknown"}]\u001b[0m`,
              )
              onExitRef.current?.(sessionId, chunk.exitCode)
              break
            }
          } catch (err) {
            if (controller.signal.aborted) break
            // 鉴权失效时立即退出轮询，避免 401 无限刷屏 Toast
            if (
              (err instanceof DebugApiError && err.status === 401) ||
              useAppStore.getState().authRequired
            ) {
              break
            }
            const msg = err instanceof Error ? err.message : String(err)
            // 会话被关闭或不存在时停止轮询
            if (
              (err instanceof DebugApiError && err.status === 404) ||
              msg.includes("不存在") ||
              msg.includes("404")
            ) {
              onExitRef.current?.(sessionId, null)
              break
            }
            onErrorRef.current?.(msg)
            await new Promise((r) => window.setTimeout(r, 1500))
          }
        }
      }

      void pollLoop()
      return () => {
        controller.abort()
      }
    }, [sessionId, token, authRequired])

    return (
      <div
        ref={containerRef}
        className="h-full w-full overflow-hidden rounded-md bg-[#0d1117] p-2"
        onClick={() => termRef.current?.focus()}
      />
    )
  },
)
