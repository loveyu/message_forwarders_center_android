import { useCallback, useEffect, useRef, useState } from "react"
import { useSearchParams } from "react-router"
import {
  App as AntdApp,
  Button,
  Card,
  Input,
  Popconfirm,
  Select,
  Space,
  Switch,
  Tabs,
  Tag,
  Typography,
} from "antd"
import {
  ClearOutlined,
  CodeOutlined,
  PauseCircleOutlined,
  PlayCircleOutlined,
  ReloadOutlined,
} from "@ant-design/icons"
import { useMutation } from "@tanstack/react-query"
import { CodeBlock } from "@/components/CodeBlock"
import { debugApi } from "@/core/api/endpoints"
import type { LogItem } from "@/core/api/types"
import { useAppStore } from "@/core/store/app"
import { LogFilesPanel } from "./logs/LogFilesPanel"

const LEVEL_COLORS: Record<string, string> = {
  DEBUG: "default",
  INFO: "blue",
  WARN: "orange",
  ERROR: "red",
}

const MAX_CLIENT_LOGS = 1_500

export default function LogsPage() {
  const { message } = AntdApp.useApp()
  const [searchParams] = useSearchParams()
  const token = useAppStore((s) => s.token)
  const authPromptOpen = useAppStore((s) => s.authPromptOpen)

  const [items, setItems] = useState<LogItem[]>([])
  const [activeTab, setActiveTab] = useState<string>("live")
  const [appLogLevel, setAppLogLevel] = useState<string>("INFO")
  const [totalBuffered, setTotalBuffered] = useState<number>(0)
  const [polling, setPolling] = useState(true)
  const [autoScroll, setAutoScroll] = useState(true)
  const [wrapContext, setWrapContext] = useState(true)
  const [expandedContextIds, setExpandedContextIds] = useState<Record<number, boolean>>({})
  const [minLevel, setMinLevel] = useState<string | undefined>(undefined)
  const [tagFilter, setTagFilter] = useState(() => searchParams.get("tag") || "")
  const [keyword, setKeyword] = useState(() => searchParams.get("q") || "")
  const [debouncedTagFilter, setDebouncedTagFilter] = useState(tagFilter)
  const [debouncedKeyword, setDebouncedKeyword] = useState(keyword)
  const [loading, setLoading] = useState(false)

  const lastIdRef = useRef<number>(0)
  const fetchEpochRef = useRef<number>(0)
  const listRef = useRef<HTMLDivElement | null>(null)

  useEffect(() => {
    const t = window.setTimeout(() => setDebouncedTagFilter(tagFilter), 300)
    return () => window.clearTimeout(t)
  }, [tagFilter])

  useEffect(() => {
    const t = window.setTimeout(() => setDebouncedKeyword(keyword), 300)
    return () => window.clearTimeout(t)
  }, [keyword])

  const fetchLogs = useCallback(
    async (reset: boolean) => {
      if (!token || authPromptOpen) return
      const epoch = reset ? ++fetchEpochRef.current : fetchEpochRef.current
      if (reset) setLoading(true)
      try {
        const res = await debugApi.getLogs({
          sinceId: reset ? 0 : lastIdRef.current,
          level: minLevel,
          tag: debouncedTagFilter.trim() || undefined,
          q: debouncedKeyword.trim() || undefined,
          limit: reset ? 300 : 200,
        })
        if (fetchEpochRef.current !== epoch) return
        setAppLogLevel(res.logLevel)
        setTotalBuffered(res.totalBuffered)
        if (reset) {
          setItems(res.items)
        } else if (res.items.length > 0) {
          setItems((prev) => {
            const merged = [...prev, ...res.items]
            return merged.length > MAX_CLIENT_LOGS ? merged.slice(-MAX_CLIENT_LOGS) : merged
          })
        }
        if (res.lastLogId > lastIdRef.current || reset) {
          lastIdRef.current = res.lastLogId
        }
      } catch (err) {
        if (reset && fetchEpochRef.current === epoch) {
          message.error(err instanceof Error ? err.message : "加载日志失败")
        }
      } finally {
        if (reset && fetchEpochRef.current === epoch) setLoading(false)
      }
    },
    [token, authPromptOpen, minLevel, debouncedTagFilter, debouncedKeyword, message],
  )

  useEffect(() => {
    if (activeTab !== "live") return
    lastIdRef.current = 0
    void fetchLogs(true)
  }, [activeTab, fetchLogs])

  useEffect(() => {
    if (!polling || !token || authPromptOpen || activeTab !== "live") return
    const timer = window.setInterval(() => {
      if (!document.hidden) {
        void fetchLogs(false)
      }
    }, 2_000)
    return () => window.clearInterval(timer)
  }, [polling, token, authPromptOpen, activeTab, fetchLogs])

  useEffect(() => {
    if (autoScroll && listRef.current) {
      listRef.current.scrollTop = listRef.current.scrollHeight
    }
  }, [items, autoScroll])

  const levelMutation = useMutation({
    mutationFn: (level: string) => debugApi.setLogLevel(level),
    onSuccess: (res) => {
      setAppLogLevel(res.logLevel)
      message.success(`App 日志等级已切换为 ${res.logLevel}`)
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "切换失败"),
  })

  const clearMutation = useMutation({
    mutationFn: () => debugApi.runAction("clearLogs"),
    onSuccess: () => {
      setItems([])
      lastIdRef.current = 0
      message.success("已清空内存日志")
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "清空失败"),
  })

  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex flex-wrap items-baseline gap-x-2 gap-y-0.5">
          <Typography.Title level={4} className="!mb-0">
            日志与文件
          </Typography.Title>
          {activeTab === "live" && (
            <Typography.Text type="secondary" className="text-xs font-normal">
              显示 {items.length} 条 · 设备缓冲 {totalBuffered} 条
            </Typography.Text>
          )}
        </div>
        {activeTab === "live" && (
          <Space wrap>
            <span className="text-xs opacity-70">App 等级:</span>
            <Select
              size="small"
              value={appLogLevel}
              loading={levelMutation.isPending}
              onChange={(v) => levelMutation.mutate(v)}
              style={{ width: 95 }}
              options={["DEBUG", "INFO", "WARN", "ERROR"].map((l) => ({ label: l, value: l }))}
            />
            <Button
              size="small"
              icon={polling ? <PauseCircleOutlined /> : <PlayCircleOutlined />}
              onClick={() => setPolling((p) => !p)}
            >
              {polling ? "暂停轮询" : "继续轮询"}
            </Button>
            <Button size="small" icon={<ReloadOutlined />} loading={loading} onClick={() => fetchLogs(true)}>
              重新拉取
            </Button>
            <Popconfirm
              title="确认清空设备内存日志？"
              onConfirm={() => clearMutation.mutate()}
            >
              <Button
                size="small"
                danger
                icon={<ClearOutlined />}
                loading={clearMutation.isPending}
              >
                清空设备日志
              </Button>
            </Popconfirm>
          </Space>
        )}
      </div>

      <Tabs
        activeKey={activeTab}
        onChange={setActiveTab}
        items={[
          {
            key: "live",
            label: "实时内存日志",
            children: (
              <Card size="small">
        <div className="mb-3 flex flex-wrap items-center gap-2">
          <Select
            allowClear
            placeholder="最低级别"
            value={minLevel}
            onChange={setMinLevel}
            className="min-w-[110px] flex-1 sm:w-[120px] sm:flex-none"
            options={["DEBUG", "INFO", "WARN", "ERROR"].map((l) => ({ label: l, value: l }))}
          />
          <Input
            allowClear
            placeholder="Tag 过滤 (逗号分隔, 如 RULE,CONFIG)"
            value={tagFilter}
            onChange={(e) => setTagFilter(e.target.value)}
            className="w-full sm:w-[240px]"
          />
          <Input
            allowClear
            placeholder="关键词搜索"
            value={keyword}
            onChange={(e) => setKeyword(e.target.value)}
            className="w-full sm:w-[220px]"
          />
          <Space size={6}>
            <Switch size="small" checked={autoScroll} onChange={setAutoScroll} />
            <Typography.Text className="text-xs">自动滚动底部</Typography.Text>
          </Space>
          <Space size={6}>
            <Switch size="small" checked={wrapContext} onChange={setWrapContext} />
            <Typography.Text className="text-xs">强制换行</Typography.Text>
          </Space>
        </div>

        <div
          ref={listRef}
          className="mono h-[60vh] min-h-72 overflow-auto rounded border border-black/10 bg-black/[0.02] p-2 text-xs leading-5 md:h-[calc(100vh-260px)] md:min-h-80 dark:border-white/10 dark:bg-white/[0.02]"
        >
          {items.length === 0 ? (
            <div className="py-12 text-center opacity-50">暂无匹配的日志</div>
          ) : (
            items.map((log) => (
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
                {log.context && (
                  <div className="mt-1">
                    <div className="mb-1 flex items-center justify-end">
                      <Button
                        size="small"
                        type="link"
                        icon={<CodeOutlined />}
                        className="!h-4 !px-1 !text-[11px]"
                        onClick={() =>
                          setExpandedContextIds((prev) => ({
                            ...prev,
                            [log.id]: !prev[log.id],
                          }))
                        }
                      >
                        {expandedContextIds[log.id] ? "切回精简视图" : "高亮 / 格式化查看"}
                      </Button>
                    </div>
                    {expandedContextIds[log.id] ? (
                      <CodeBlock
                        value={log.context}
                        language="auto"
                        title="Context"
                        compact
                        defaultWrap={wrapContext}
                        maxHeight="260px"
                      />
                    ) : (
                      <pre
                        className={`m-0 overflow-x-auto rounded bg-black/5 p-1.5 text-[11px] dark:bg-white/5 ${
                          wrapContext ? "whitespace-pre-wrap break-all" : "whitespace-pre"
                        }`}
                      >
                        {log.context}
                      </pre>
                    )}
                  </div>
                )}
              </div>
            ))
          )}
        </div>
              </Card>
            ),
          },
          {
            key: "files",
            label: "日志文件",
            children: <LogFilesPanel />,
          },
        ]}
      />
    </div>
  )
}
