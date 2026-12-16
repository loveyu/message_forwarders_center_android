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
  "Input.Plugin",
  "Output.Plugin",
  ...Array.from({ length: 10 }, (_, i) => `Input.Plugin.${i}`),
  ...Array.from({ length: 10 }, (_, i) => `Output.Plugin.${i}`),
].join(",")

export function PluginLogsCard({ slots }: { slots: PluginSlotItem[] }) {
  const { message } = AntdApp.useApp()
  const token = useAppStore((s) => s.token)

  const [selectedTag, setSelectedTag] = useState<string>("ALL")
  const [keyword, setKeyword] = useState("")
  const [polling, setPolling] = useState(true)
  const [logs, setLogs] = useState<LogItem[]>([])
  const [logsLoading, setLogsLoading] = useState(false)
  const lastLogIdRef = useRef<number>(0)
  const logBoxRef = useRef<HTMLDivElement | null>(null)

  const tagOptions = useMemo(() => {
    const opts = [
      { label: "全部插件日志", value: "ALL" },
      { label: "PluginManager (安装/管理)", value: "PluginManager" },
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
      if (!token) return
      if (reset) setLogsLoading(true)
      try {
        const res = await debugApi.getLogs({
          sinceId: reset ? 0 : lastLogIdRef.current,
          tag: selectedTag === "ALL" ? ALL_PLUGIN_TAGS : selectedTag,
          q: keyword.trim() || undefined,
          limit: reset ? 200 : 150,
        })
        if (reset) {
          setLogs(res.items)
        } else if (res.items.length > 0) {
          setLogs((prev) => [...prev, ...res.items].slice(-800))
        }
        if (res.lastLogId > lastLogIdRef.current || reset) {
          lastLogIdRef.current = res.lastLogId
        }
      } catch (err) {
        if (reset) message.error(err instanceof Error ? err.message : "拉取插件日志失败")
      } finally {
        if (reset) setLogsLoading(false)
      }
    },
    [token, selectedTag, keyword, message],
  )

  useEffect(() => {
    lastLogIdRef.current = 0
    void fetchPluginLogs(true)
  }, [fetchPluginLogs])

  useEffect(() => {
    if (!polling || !token) return
    const timer = window.setInterval(() => {
      if (!document.hidden) void fetchPluginLogs(false)
    }, 2_000)
    return () => window.clearInterval(timer)
  }, [polling, token, fetchPluginLogs])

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
