import { useCallback, useEffect, useRef, useState } from "react"
import { Alert, App as AntdApp, Button, Empty, Space, Tabs } from "antd"
import { PlusOutlined } from "@ant-design/icons"
import { DebugApiError } from "@/core/api/client"
import { debugApi } from "@/core/api/endpoints"
import type { TerminalEnvData, TerminalSessionInfo } from "@/core/api/terminalTypes"
import { useAppStore } from "@/core/store/app"
import { TerminalHeaderBar } from "./terminal/TerminalHeaderBar"
import { TermuxExecDrawer } from "./terminal/TermuxExecDrawer"
import { XtermViewport, type XtermViewportHandle } from "./terminal/XtermViewport"

/** Web 控制台交互式终端页（与手机原生 TerminalActivity 共享后端 PTY 会话池）。 */
export default function TerminalPage() {
  const { message, modal } = AntdApp.useApp()
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)
  const [env, setEnv] = useState<TerminalEnvData | undefined>(undefined)
  const [sessions, setSessions] = useState<TerminalSessionInfo[]>([])
  const [activeId, setActiveId] = useState<string>("")
  const [loading, setLoading] = useState(false)
  const [creating, setCreating] = useState(false)
  const [fontSize, setFontSize] = useState(14)
  const [drawerOpen, setDrawerOpen] = useState(false)
  const viewportRef = useRef<XtermViewportHandle | null>(null)
  const sessionsRef = useRef<TerminalSessionInfo[]>(sessions)
  sessionsRef.current = sessions
  const initializedRef = useRef(false)
  const loadSeqRef = useRef(0)

  const createSession = useCallback(async () => {
    setCreating(true)
    try {
      const size = viewportRef.current?.getSize() ?? { rows: 28, cols: 100 }
      const created = await debugApi.createTerminalSession({
        rows: size.rows,
        cols: size.cols,
      })
      setSessions((prev) => [...prev, created])
      setActiveId(created.id)
    } catch (err) {
      if (!(err instanceof DebugApiError && err.status === 401)) {
        message.error(err instanceof Error ? err.message : "创建终端会话失败")
      }
    } finally {
      setCreating(false)
    }
  }, [message])

  const loadAll = useCallback(
    async (autoCreateIfEmpty: boolean) => {
      if (!token || authRequired) return
      const seq = ++loadSeqRef.current
      setLoading(true)
      try {
        const [envData, listData] = await Promise.all([
          debugApi.getTerminalEnv(),
          debugApi.listTerminalSessions(),
        ])
        if (seq !== loadSeqRef.current) return
        setEnv(envData)
        setSessions(listData.sessions)
        if (listData.sessions.length > 0) {
          setActiveId((prev) => {
            if (prev && listData.sessions.some((s) => s.id === prev)) return prev
            const alive = listData.sessions.find((s) => s.alive)
            return alive?.id ?? listData.sessions[0].id
          })
        } else if (autoCreateIfEmpty && envData.ptyAvailable) {
          await createSession()
        } else {
          setActiveId("")
        }
      } catch (err) {
        if (seq === loadSeqRef.current && !(err instanceof DebugApiError && err.status === 401)) {
          message.error(err instanceof Error ? err.message : "加载终端状态失败")
        }
      } finally {
        if (seq === loadSeqRef.current) setLoading(false)
      }
    },
    [token, authRequired, createSession, message],
  )

  useEffect(() => {
    if (!token || authRequired) return
    if (initializedRef.current) return
    initializedRef.current = true
    void loadAll(true)
  }, [token, authRequired, loadAll])

  const handleCloseSession = async (targetKey: string) => {
    try {
      await debugApi.closeTerminalSession(targetKey)
      const next = sessionsRef.current.filter((s) => s.id !== targetKey)
      const fallbackId = next[next.length - 1]?.id ?? ""
      sessionsRef.current = next
      setSessions(next)
      setActiveId((prev) => (prev === targetKey ? fallbackId : prev))
    } catch (err) {
      if (!(err instanceof DebugApiError && err.status === 401)) {
        message.error(err instanceof Error ? err.message : "关闭会话失败")
      }
    }
  }

  const activeSession = sessions.find((s) => s.id === activeId)

  return (
    <div className="flex h-[calc(100vh-112px)] min-h-[520px] flex-col gap-3">
      <TerminalHeaderBar
        env={env}
        activeSession={activeSession}
        hasActiveSession={Boolean(activeId)}
        loading={loading}
        creating={creating}
        onRunQuickCommand={(cmd) => viewportRef.current?.sendText(cmd)}
        onFontSizeDelta={(delta) => setFontSize((v) => Math.max(10, Math.min(22, v + delta)))}
        onCopy={() => {
          void viewportRef.current?.copySelectionOrVisible().then((res) => {
            if (res.ok) {
              message.success(
                res.source === "selection"
                  ? `已复制选中内容 (${res.length} 字)`
                  : `无选区，已复制当前屏 (${res.length} 字)`,
              )
            } else {
              message.warning("终端暂无可复制内容")
            }
          })
        }}
        onClear={() => viewportRef.current?.clear()}
        onOpenDrawer={() => setDrawerOpen(true)}
        onRefresh={() => void loadAll(false)}
        onCreateSession={() => void createSession()}
      />

      {env && !env.ptyAvailable && (
        <Alert
          type="error"
          showIcon
          title={`设备端 PTY 原生库未就绪: ${env.ptyError ?? "unknown"}`}
        />
      )}

      <div className="flex min-h-0 flex-1 flex-col rounded-lg border border-black/10 bg-[#0d1117] p-2 dark:border-white/10">
        {sessions.length > 0 && (
          <Tabs
            type="editable-card"
            hideAdd
            size="small"
            activeKey={activeId}
            onChange={setActiveId}
            onEdit={(targetKey, action) => {
              if (action === "remove" && typeof targetKey === "string") {
                const target = sessions.find((s) => s.id === targetKey)
                if (target?.alive) {
                  modal.confirm({
                    title: `确认关闭运行中的终端「${target.title}」？`,
                    content: "关闭后将终止该共享 PTY 会话内的运行进程。",
                    okText: "关闭会话",
                    okButtonProps: { danger: true },
                    cancelText: "取消",
                    onOk: () => handleCloseSession(targetKey),
                  })
                } else {
                  void handleCloseSession(targetKey)
                }
              }
            }}
            className="mb-1 [&_.ant-tabs-nav]:!mb-1"
            items={sessions.map((s) => ({
              key: s.id,
              label: (
                <Space size={4}>
                  <span
                    className={`inline-block h-2 w-2 rounded-full ${
                      s.alive ? "bg-emerald-400" : "bg-amber-400"
                    }`}
                  />
                  <span className="text-xs">{s.title}</span>
                </Space>
              ),
            }))}
          />
        )}

        <div className="min-h-0 flex-1">
          {activeId ? (
            <XtermViewport
              ref={viewportRef}
              sessionId={activeId}
              fontSize={fontSize}
              onSessionExit={() => void loadAll(false)}
              onCopySuccess={(source, len) =>
                message.success(
                  source === "selection"
                    ? `已复制选中内容 (${len} 字)`
                    : `已复制当前屏 (${len} 字)`,
                )
              }
              onError={(msg) => message.warning(msg)}
            />
          ) : (
            <div className="flex h-full items-center justify-center">
              <Empty
                description={<span className="text-white/60">暂无终端会话</span>}
                image={Empty.PRESENTED_IMAGE_SIMPLE}
              >
                <Button
                  type="primary"
                  icon={<PlusOutlined />}
                  loading={creating}
                  onClick={() => void createSession()}
                >
                  新建本地终端
                </Button>
              </Empty>
            </div>
          )}
        </div>
      </div>

      <TermuxExecDrawer
        open={drawerOpen}
        env={env}
        onClose={() => setDrawerOpen(false)}
        onEnvUpdated={(next) => setEnv(next)}
      />
    </div>
  )
}
