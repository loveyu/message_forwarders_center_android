import { useCallback, useEffect, useMemo, useRef, useState } from "react"
import { App as AntdApp, Button, Card, Input, Select, Space, Tag } from "antd"
import { PauseCircleOutlined, PlayCircleOutlined, ReloadOutlined } from "@ant-design/icons"
import { debugApi } from "@/core/api/endpoints"
import type { LogItem, PluginSlotItem } from "@/core/api/types"
import { useAppStore } from "@/core/store/app"

const LEVEL_COLORS: Record<string, string> = {
  DEBUG: "default",
  INFO: "blue",
  WARN: "orange",
  ERROR: "red",
}

const ALL_PLUGIN_TAGS = [
  "PluginManager",
  "VPN",
  "UDP2RAW",
  "CLI_PLUGIN",
  "SYNCTHING_MGR",
  "SYNCTHING_PROC",
  "SYNCTHING_CFG",
  "SYNCTHING_BACKUP",
  "SYNCTHING_OUT",
  "Input.Plugin",
  "Output.Plugin",
  ...Array.from({ length: 10 }, (_, i) => `Input.Plugin.${i}`),
  ...Array.from({ length: 10 }, (_, i) => `Output.Plugin.${i}`),
].join(",")

export function PluginLogsCard({ slots }: { slots: PluginSlotItem[] }) {
  const { message } = AntdApp.useApp()
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)

  const [selectedTag, setSelectedTag] = useState<string>("ALL")
  const [keyword, setKeyword] = useState("")
  const [debouncedKeyword, setDebouncedKeyword] = useState("")
  const [polling, setPolling] = useState(true)
  const [logs, setLogs] = useState<LogItem[]>([])
  const [logsLoading, setLogsLoading] = useState(false)
  const lastLogIdRef = useRef<number>(0)
  const fetchEpochRef = useRef<number>(0)
  const inFlightRef = useRef<boolean>(false)
  const abortRef = useRef<AbortController | null>(null)
  const logBoxRef = useRef<HTMLDivElement | null>(null)

  useEffect(() => {
    const timer = window.setTimeout(() => setDebouncedKeyword(keyword), 300)
    return () => window.clearTimeout(timer)
  }, [keyword])

  useEffect(() => {
    return () => {
      fetchEpochRef.current += 1
      inFlightRef.current = false
      abortRef.current?.abort()
      abortRef.current = null
    }
  }, [])

  const tagOptions = useMemo(() => {
    const opts = [
      { label: "全部插件日志", value: "ALL" },
      { label: "PluginManager (安装/管理)", value: "PluginManager" },
      { label: "VPN (m2m 核心插件/调度)", value: "VPN" },
      { label: "UDP2RAW (udp2raw 核心插件)", value: "UDP2RAW" },
      { label: "CLI_PLUGIN (终端扩展核心插件)", value: "CLI_PLUGIN" },
      {
        label: "Syncthing (插件/进程/备份/规则)",
        value: "SYNCTHING_MGR,SYNCTHING_PROC,SYNCTHING_CFG,SYNCTHING_BACKUP,SYNCTHING_OUT",
      },
    ]
    slots.forEach((s) => {
      const prefix = s.kind === "input" ? "Input" : "Output"
      opts.push({
        label: `${prefix} Slot ${s.slot} (${s.pluginName})`,
        value: `${prefix}.Plugin.${s.slot},${prefix}.Plugin`,
      })
    })
    return opts
  }, [slots])

  const fetchPluginLogs = useCallback(
    async (reset: boolean) => {
      if (!token || authRequired) return
      if (!reset && inFlightRef.current) return
      const epoch = reset ? ++fetchEpochRef.current : fetchEpochRef.current
      if (reset) abortRef.current?.abort()
      const controller = new AbortController()
      abortRef.current = controller
      inFlightRef.current = true
      if (reset) setLogsLoading(true)
      let needReloadAfterReset = false
      try {
        const res = await debugApi.getLogs(
          {
            sinceId: reset ? 0 : lastLogIdRef.current,
            tag: selectedTag === "ALL" ? ALL_PLUGIN_TAGS : selectedTag,
            q: debouncedKeyword.trim() || undefined,
            limit: reset ? 200 : 150,
          },
          { signal: controller.signal },
        )
        if (fetchEpochRef.current !== epoch) return
        if (reset) {
          setLogs(res.items)
          lastLogIdRef.current = res.lastLogId
        } else if (res.totalBuffered === 0) {
          setLogs([])
          lastLogIdRef.current = 0
        } else if (res.lastLogId > 0 && res.lastLogId < lastLogIdRef.current) {
          // 设备进程重启导致日志 ID 回绕，重置游标并重拉
          lastLogIdRef.current = 0
          needReloadAfterReset = true
        } else {
          if (res.items.length > 0) {
            setLogs((prev) => {
              const maxId = prev.length > 0 ? prev[prev.length - 1].id : 0
              const fresh = res.items.filter((item) => item.id > maxId)
              if (fresh.length === 0) return prev
              return [...prev, ...fresh].slice(-800)
            })
          }
          if (res.lastLogId > lastLogIdRef.current) {
            lastLogIdRef.current = res.lastLogId
          }
        }
      } catch (err) {
        if (controller.signal.aborted || (err instanceof DOMException && err.name === "AbortError")) {
          return
        }
        if (reset && fetchEpochRef.current === epoch) {
          message.error(err instanceof Error ? err.message : "拉取插件日志失败")
        }
      } finally {
        if (abortRef.current === controller) {
          abortRef.current = null
        }
        if (fetchEpochRef.current === epoch) {
          inFlightRef.current = false
          if (reset) setLogsLoading(false)
          if (needReloadAfterReset) {
            void fetchPluginLogs(true)
          }
        }
      }
    },
    [token, authRequired, selectedTag, debouncedKeyword, message],
  )

  useEffect(() => {
    lastLogIdRef.current = 0
    void fetchPluginLogs(true)
  }, [fetchPluginLogs])

  useEffect(() => {
    if (!polling || !token || authRequired) return
    const timer = window.setInterval(() => {
      if (!document.hidden) void fetchPluginLogs(false)
    }, 2_000)
    const onVisible = () => {
      if (!document.hidden) void fetchPluginLogs(false)
    }
    document.addEventListener("visibilitychange", onVisible)
    return () => {
      window.clearInterval(timer)
      document.removeEventListener("visibilitychange", onVisible)
    }
  }, [polling, token, authRequired, fetchPluginLogs])

  useEffect(() => {
    if (logBoxRef.current) {
      logBoxRef.current.scrollTop = logBoxRef.current.scrollHeight
    }
  }, [logs])

  return (
    <Card
      size="small"
      title={`插件实时日志 (${logs.length} 条)`}
      extra={
        <Space size="small">
          <Button
            size="small"
            icon={polling ? <PauseCircleOutlined /> : <PlayCircleOutlined />}
            onClick={() => setPolling((p) => !p)}
          >
            {polling ? "暂停" : "继续"}
          </Button>
          <Button
            size="small"
            icon={<ReloadOutlined />}
            loading={logsLoading}
            onClick={() => void fetchPluginLogs(true)}
          >
            重拉
          </Button>
        </Space>
      }
    >
      <div className="mb-2.5 flex flex-wrap items-center gap-2">
        <Select
          size="small"
          value={selectedTag}
          onChange={setSelectedTag}
          options={tagOptions}
          className="w-full sm:w-[220px]"
        />
        <Input
          size="small"
          allowClear
          placeholder="关键词过滤"
          value={keyword}
          onChange={(e) => setKeyword(e.target.value)}
          className="w-full sm:w-[200px]"
        />
      </div>
      <div
        ref={logBoxRef}
        className="mono h-72 overflow-auto rounded border border-black/10 bg-black/[0.02] p-2 text-xs leading-5 dark:border-white/10 dark:bg-white/[0.02]"
      >
        {logs.length === 0 ? (
          <div className="py-10 text-center opacity-50">
            暂无插件日志（开启 DEBUG 日志等级可查看每条事件处理轨迹）
          </div>
        ) : (
          logs.map((log) => (
            <div
              key={log.id}
              className="border-b border-black/5 py-1 last:border-b-0 dark:border-white/5"
            >
              <span className="mr-2 opacity-50">#{log.id}</span>
              <span className="mr-2 opacity-60">{log.timestamp}</span>
              <Tag
                color={LEVEL_COLORS[log.level] || "default"}
                className="!mr-1.5 !px-1 !text-[11px] !leading-4"
              >
                {log.level}
              </Tag>
              <Tag className="!mr-1.5 !px-1 !text-[11px] !leading-4">{log.tag}</Tag>
              <span className="break-all whitespace-pre-wrap">{log.message}</span>
            </div>
          ))
        )}
      </div>
    </Card>
  )
}
