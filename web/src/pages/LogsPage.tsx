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
  Typography,
} from "antd"
import {
  ClearOutlined,
  PauseCircleOutlined,
  PlayCircleOutlined,
  ReloadOutlined,
} from "@ant-design/icons"
import { useMutation } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import type { LogItem } from "@/core/api/types"
import { useAppStore } from "@/core/store/app"
import { LogFilesPanel } from "./logs/LogFilesPanel"
import { LogLineRow } from "./logs/LogLineRow"
import { M2mLogsPanel } from "./logs/M2mLogsPanel"

const MAX_CLIENT_LOGS = 1_500

export default function LogsPage() {
  const { message } = AntdApp.useApp()
  const [searchParams] = useSearchParams()
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)

  const [items, setItems] = useState<LogItem[]>([])
  const [activeTab, setActiveTab] = useState<string>(() => {
    const tab = searchParams.get("tab")
    if (
      tab === "m2m" ||
      tab === "bridge" ||
      tab === "syncthing" ||
      tab === "udp2raw" ||
      tab === "files"
    ) {
      return tab
    }
    return "live"
  })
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
  const inFlightRef = useRef<boolean>(false)
  const abortRef = useRef<AbortController | null>(null)
  const listRef = useRef<HTMLDivElement | null>(null)

  useEffect(() => {
    return () => {
      fetchEpochRef.current += 1
      inFlightRef.current = false
      abortRef.current?.abort()
      abortRef.current = null
    }
  }, [])

  const handleToggleExpand = useCallback((id: number) => {
    setExpandedContextIds((prev) => ({
      ...prev,
      [id]: !prev[id],
    }))
  }, [])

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
      if (!token || authRequired) return
      if (!reset && inFlightRef.current) return
      const epoch = reset ? ++fetchEpochRef.current : fetchEpochRef.current
      if (reset) abortRef.current?.abort()
      const controller = new AbortController()
      abortRef.current = controller
      inFlightRef.current = true
      if (reset) setLoading(true)
      let needReloadAfterReset = false
      try {
        const res = await debugApi.getLogs(
          {
            sinceId: reset ? 0 : lastIdRef.current,
            level: minLevel,
            tag: debouncedTagFilter.trim() || undefined,
            q: debouncedKeyword.trim() || undefined,
            limit: reset ? 300 : 200,
          },
          { signal: controller.signal },
        )
        if (fetchEpochRef.current !== epoch) return
        setAppLogLevel(res.logLevel)
        setTotalBuffered(res.totalBuffered)
        if (reset) {
          setItems(res.items)
          lastIdRef.current = res.lastLogId
        } else if (res.totalBuffered === 0) {
          setItems([])
          lastIdRef.current = 0
        } else if (res.lastLogId > 0 && res.lastLogId < lastIdRef.current) {
          // 设备进程重启导致自增日志 ID 回绕，重置游标并重拉当前缓冲
          lastIdRef.current = 0
          needReloadAfterReset = true
        } else {
          if (res.items.length > 0) {
            setItems((prev) => {
              const maxId = prev.length > 0 ? prev[prev.length - 1].id : 0
              const fresh = res.items.filter((item) => item.id > maxId)
              if (fresh.length === 0) return prev
              const merged = [...prev, ...fresh]
              return merged.length > MAX_CLIENT_LOGS ? merged.slice(-MAX_CLIENT_LOGS) : merged
            })
          }
          if (res.lastLogId > lastIdRef.current) {
            lastIdRef.current = res.lastLogId
          }
        }
      } catch (err) {
        if (controller.signal.aborted || (err instanceof DOMException && err.name === "AbortError")) {
          return
        }
        if (reset && fetchEpochRef.current === epoch) {
          message.error(err instanceof Error ? err.message : "加载日志失败")
        }
      } finally {
        if (abortRef.current === controller) {
          abortRef.current = null
        }
        if (fetchEpochRef.current === epoch) {
          inFlightRef.current = false
          if (reset) setLoading(false)
          if (needReloadAfterReset) {
            void fetchLogs(true)
          }
        }
      }
    },
    [token, authRequired, minLevel, debouncedTagFilter, debouncedKeyword, message],
  )

  useEffect(() => {
    if (activeTab !== "live") {
      fetchEpochRef.current += 1
      inFlightRef.current = false
      abortRef.current?.abort()
      abortRef.current = null
      setLoading(false)
      return
    }
    lastIdRef.current = 0
    void fetchLogs(true)
  }, [activeTab, fetchLogs])

  useEffect(() => {
    if (!polling || !token || authRequired || activeTab !== "live") return
    const timer = window.setInterval(() => {
      if (!document.hidden) {
        void fetchLogs(false)
      }
    }, 2_000)
    const onVisible = () => {
      if (!document.hidden) {
        void fetchLogs(false)
      }
    }
    document.addEventListener("visibilitychange", onVisible)
    return () => {
      window.clearInterval(timer)
      document.removeEventListener("visibilitychange", onVisible)
    }
  }, [polling, token, authRequired, activeTab, fetchLogs])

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
      fetchEpochRef.current += 1
      inFlightRef.current = false
      abortRef.current?.abort()
      abortRef.current = null
      setLoading(false)
      setItems([])
      setTotalBuffered(0)
      lastIdRef.current = 0
      message.success("已清空内存日志")
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "清空失败"),
  })

  return (
    <div className="flex flex-col gap-3 md:h-[calc(100dvh-88px)] md:overflow-hidden">
      <div className="flex shrink-0 flex-wrap items-center justify-between gap-2 md:min-h-8">
        <div className="flex flex-wrap items-baseline gap-x-2 gap-y-0.5">
          <Typography.Title level={4} className="!mb-0 hidden md:block">
            日志与文件
          </Typography.Title>
          {activeTab === "live" && (
            <Typography.Text type="secondary" className="text-xs font-normal tabular-nums">
              显示 {items.length} 条 · 设备缓冲 {totalBuffered} 条
            </Typography.Text>
          )}
        </div>
        {activeTab === "live" && (
          <Space wrap size={6}>
            <span className="text-xs opacity-70">等级:</span>
            <Select
              size="small"
              aria-label="App 日志等级"
              value={appLogLevel}
              loading={levelMutation.isPending}
              onChange={(v) => levelMutation.mutate(v)}
              style={{ width: 88 }}
              options={["DEBUG", "INFO", "WARN", "ERROR"].map((l) => ({ label: l, value: l }))}
            />
            <Button
              size="small"
              icon={polling ? <PauseCircleOutlined /> : <PlayCircleOutlined />}
              onClick={() => setPolling((p) => !p)}
            >
              {polling ? "暂停" : "继续"}
            </Button>
            <Button size="small" icon={<ReloadOutlined />} loading={loading} onClick={() => fetchLogs(true)}>
              刷新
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
                清空
              </Button>
            </Popconfirm>
          </Space>
        )}
      </div>

      <Tabs
        className="logs-page-tabs flex-1"
        activeKey={activeTab}
        onChange={setActiveTab}
        items={[
          {
            key: "live",
            label: "实时内存日志",
            children: (
              <Card size="small" className="logs-fill-card">
        <div className="mb-2.5 flex shrink-0 flex-wrap items-center gap-2">
          <div className="w-[116px] shrink-0">
            <Select
              size="small"
              allowClear
              aria-label="最低日志级别"
              placeholder="最低级别"
              value={minLevel}
              onChange={setMinLevel}
              className="w-full"
              options={["DEBUG", "INFO", "WARN", "ERROR"].map((l) => ({ label: l, value: l }))}
            />
          </div>
          <div className="min-w-[160px] flex-1 sm:w-[220px] sm:flex-none">
            <Input
              size="small"
              allowClear
              placeholder="Tag 过滤 (逗号分隔, 如 RULE,CONFIG)"
              value={tagFilter}
              onChange={(e) => setTagFilter(e.target.value)}
            />
          </div>
          <div className="w-full sm:w-[200px] sm:flex-none">
            <Input
              size="small"
              allowClear
              placeholder="关键词搜索"
              value={keyword}
              onChange={(e) => setKeyword(e.target.value)}
            />
          </div>
          <Space size={6}>
            <Switch
              size="small"
              aria-label="自动滚动底部"
              checked={autoScroll}
              onChange={setAutoScroll}
            />
            <Typography.Text className="text-xs">自动滚动底部</Typography.Text>
          </Space>
          <Space size={6}>
            <Switch
              size="small"
              aria-label="强制换行"
              checked={wrapContext}
              onChange={setWrapContext}
            />
            <Typography.Text className="text-xs">强制换行</Typography.Text>
          </Space>
        </div>

        <div
          ref={listRef}
          className="mono h-[60vh] min-h-72 overflow-auto rounded border border-black/10 bg-black/[0.02] p-2 text-xs leading-5 md:h-auto md:min-h-0 md:flex-1 dark:border-white/10 dark:bg-white/[0.02]"
        >
          {items.length === 0 ? (
            <div className="py-12 text-center opacity-50">暂无匹配的日志</div>
          ) : (
            items.map((log) => (
              <LogLineRow
                key={log.id}
                log={log}
                expanded={Boolean(expandedContextIds[log.id])}
                wrapContext={wrapContext}
                onToggleExpand={handleToggleExpand}
              />
            ))
          )}
        </div>
              </Card>
            ),
          },
          {
            key: "m2m",
            label: "m2m 日志",
            children: <M2mLogsPanel source="m2m" active={activeTab === "m2m"} />,
          },
          {
            key: "bridge",
            label: "Bridge 日志",
            children: <M2mLogsPanel source="bridge" active={activeTab === "bridge"} />,
          },
          {
            key: "syncthing",
            label: "Syncthing 日志",
            children: <M2mLogsPanel source="syncthing" active={activeTab === "syncthing"} />,
          },
          {
            key: "udp2raw",
            label: "udp2raw 日志",
            children: <M2mLogsPanel source="udp2raw" active={activeTab === "udp2raw"} />,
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
