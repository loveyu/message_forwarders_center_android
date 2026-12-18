import { useCallback, useEffect, useMemo, useState } from "react"
import { useNavigate, useSearchParams } from "react-router"
import {
  Alert,
  App as AntdApp,
  Button,
  Card,
  Input,
  Popconfirm,
  Select,
  Space,
  Switch,
  Tag,
  Typography,
} from "antd"
import { DeleteOutlined, ReloadOutlined, SearchOutlined } from "@ant-design/icons"
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import type { NotificationTimeRange } from "@/core/api/types"
import { useAppStore } from "@/core/store/app"
import { TraceDetailDrawer } from "./traces/TraceDetailDrawer"
import { TRACE_STATUS_META } from "./traces/traceHelpers"
import { TracesTable } from "./traces/TracesTable"

const PAGE_SIZE = 50

export default function TracesPage() {
  const { message } = AntdApp.useApp()
  const navigate = useNavigate()
  const [searchParams, setSearchParams] = useSearchParams()
  const queryClient = useQueryClient()
  const token = useAppStore((s) => s.token)
  const authPromptOpen = useAppStore((s) => s.authPromptOpen)

  const [keyword, setKeyword] = useState("")
  const [debouncedKeyword, setDebouncedKeyword] = useState("")
  const [sourceFilter, setSourceFilter] = useState<string | undefined>(undefined)
  const [ruleFilter, setRuleFilter] = useState<string | undefined>(undefined)
  const [outputFilter, setOutputFilter] = useState<string | undefined>(undefined)
  const [statusFilter, setStatusFilter] = useState<string | undefined>(undefined)
  const [timeRange, setTimeRange] = useState<NotificationTimeRange>("all")
  const [page, setPage] = useState(1)
  const [autoRefresh, setAutoRefresh] = useState(true)
  const [selectedRowKeys, setSelectedRowKeys] = useState<React.Key[]>([])

  useEffect(() => {
    const t = window.setTimeout(() => setDebouncedKeyword(keyword), 300)
    return () => window.clearTimeout(t)
  }, [keyword])

  const activeTraceId = searchParams.get("traceId")?.trim() || null
  const setActiveTraceId = useCallback(
    (traceId: string | null) => {
      setSearchParams(
        (prev) => {
          const next = new URLSearchParams(prev)
          if (traceId) {
            next.set("traceId", traceId)
          } else {
            next.delete("traceId")
          }
          return next
        },
        { replace: true },
      )
    },
    [setSearchParams],
  )

  const queryParams = useMemo(
    () => ({
      q: debouncedKeyword.trim() || undefined,
      source: sourceFilter,
      ruleName: ruleFilter,
      outputName: outputFilter,
      status: statusFilter,
      timeRange,
      limit: PAGE_SIZE,
      offset: (page - 1) * PAGE_SIZE,
    }),
    [debouncedKeyword, sourceFilter, ruleFilter, outputFilter, statusFilter, timeRange, page],
  )

  const tracesQ = useQuery({
    queryKey: ["traces", queryParams],
    queryFn: () => debugApi.getTraces(queryParams),
    enabled: Boolean(token) && !authPromptOpen,
    refetchInterval: autoRefresh && !authPromptOpen ? 3_000 : false,
  })

  const toggleCaptureMutation = useMutation({
    mutationFn: (enabled: boolean) => debugApi.updateSettings({ debugTraceEnabled: enabled }),
    onSuccess: (_, enabled) => {
      message.success(enabled ? "已开启实时调用链采集" : "已暂停实时调用链采集")
      void queryClient.invalidateQueries({ queryKey: ["traces"] })
      void queryClient.invalidateQueries({ queryKey: ["settings"] })
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "切换失败"),
  })

  const deleteMutation = useMutation({
    mutationFn: (payload: { mode: "all" } | { mode: "ids"; ids: number[]; traceIds: string[] }) =>
      payload.mode === "all"
        ? debugApi.deleteTraces({ mode: "all" })
        : debugApi.deleteTraces({ ids: payload.ids }),
    onSuccess: (res, payload) => {
      message.success(`已删除 ${res.deletedCount} 条调用链记录`)
      setSelectedRowKeys([])
      if (payload.mode === "all") {
        setActiveTraceId(null)
        queryClient.removeQueries({ queryKey: ["trace-detail"] })
      } else {
        if (activeTraceId && payload.traceIds.includes(activeTraceId)) {
          setActiveTraceId(null)
        }
        payload.traceIds.forEach((tid) => {
          queryClient.removeQueries({ queryKey: ["trace-detail", tid] })
        })
      }
      void queryClient.invalidateQueries({ queryKey: ["traces"] })
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "删除失败"),
  })

  const data = tracesQ.data
  const statusEntries = Object.entries(TRACE_STATUS_META).filter(
    ([key]) => (data?.statusCounts[key] ?? 0) > 0 || statusFilter === key,
  )

  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex flex-wrap items-center gap-2.5">
          <Typography.Title level={4} className="!m-0">
            调用链记录
          </Typography.Title>
          {data && (
            <Tag color={data.captureActive ? "success" : "default"} className="!m-0">
              {data.captureActive ? "SQLite 采集中" : "采集已暂停"}
            </Tag>
          )}
          <Typography.Text type="secondary" className="text-xs">
            共 {data?.total ?? 0} 条（上限 {data?.maxRecords ?? 500}）
          </Typography.Text>
        </div>

        <Space wrap size={8}>
          <Space size={6}>
            <Switch
              size="small"
              checked={data?.captureEnabled ?? true}
              loading={toggleCaptureMutation.isPending}
              onChange={(v) => toggleCaptureMutation.mutate(v)}
            />
            <span className="text-xs">实时采集</span>
          </Space>
          <Space size={6}>
            <Switch size="small" checked={autoRefresh} onChange={setAutoRefresh} />
            <span className="text-xs">自动刷新 (3s)</span>
          </Space>
          <Button
            size="small"
            icon={<ReloadOutlined />}
            loading={tracesQ.isFetching}
            onClick={() => void tracesQ.refetch()}
          >
            刷新
          </Button>
          {selectedRowKeys.length > 0 && (
            <Popconfirm
              title={`确认删除选中的 ${selectedRowKeys.length} 条调用链记录？`}
              onConfirm={() => {
                const ids = selectedRowKeys.map(Number)
                const idSet = new Set(ids)
                const traceIds = (data?.items ?? [])
                  .filter((item) => idSet.has(item.id))
                  .map((item) => item.traceId)
                deleteMutation.mutate({ mode: "ids", ids, traceIds })
              }}
            >
              <Button
                size="small"
                danger
                icon={<DeleteOutlined />}
                loading={deleteMutation.isPending}
              >
                删除选中 ({selectedRowKeys.length})
              </Button>
            </Popconfirm>
          )}
          <Popconfirm
            title="确认清空全部调用链 SQLite 记录？"
            onConfirm={() => deleteMutation.mutate({ mode: "all" })}
          >
            <Button
              size="small"
              danger
              icon={<DeleteOutlined />}
              disabled={(data?.total ?? 0) === 0}
            >
              清空
            </Button>
          </Popconfirm>
        </Space>
      </div>

      <Card size="small">
        <div className="space-y-2.5">
          {statusEntries.length > 0 && (
            <div className="flex flex-wrap items-center gap-1.5">
              <Tag.CheckableTag
                checked={!statusFilter}
                onChange={() => {
                  setStatusFilter(undefined)
                  setPage(1)
                }}
              >
                全部 ({data?.matched ?? 0})
              </Tag.CheckableTag>
              {statusEntries.map(([key, meta]) => (
                <Tag.CheckableTag
                  key={key}
                  checked={statusFilter === key}
                  onChange={(checked) => {
                    setStatusFilter(checked ? key : undefined)
                    setPage(1)
                  }}
                >
                  {meta.label} ({data?.statusCounts[key] ?? 0})
                </Tag.CheckableTag>
              ))}
            </div>
          )}

          <div className="flex flex-wrap items-center gap-2">
            <Input
              allowClear
              prefix={<SearchOutlined />}
              placeholder="搜索摘要 / 输入内容 / Trace ID"
              value={keyword}
              onChange={(e) => {
                setKeyword(e.target.value)
                setPage(1)
              }}
              className="w-full sm:w-[240px]"
            />
            <Select
              allowClear
              placeholder="筛选 Input 源"
              value={sourceFilter}
              onChange={(v) => {
                setSourceFilter(v)
                setPage(1)
              }}
              className="min-w-[140px] flex-1 sm:w-[160px] sm:flex-none"
              options={(data?.filters.sources ?? []).map((s) => ({ label: s, value: s }))}
            />
            <Select
              allowClear
              placeholder="筛选规则"
              value={ruleFilter}
              onChange={(v) => {
                setRuleFilter(v)
                setPage(1)
              }}
              className="min-w-[140px] flex-1 sm:w-[170px] sm:flex-none"
              options={(data?.filters.rules ?? []).map((r) => ({ label: r, value: r }))}
            />
            <Select
              allowClear
              placeholder="筛选输出"
              value={outputFilter}
              onChange={(v) => {
                setOutputFilter(v)
                setPage(1)
              }}
              className="min-w-[140px] flex-1 sm:w-[170px] sm:flex-none"
              options={(data?.filters.outputs ?? []).map((o) => ({ label: o, value: o }))}
            />
            <Select<NotificationTimeRange>
              value={timeRange}
              onChange={(v) => {
                setTimeRange(v)
                setPage(1)
              }}
              className="min-w-[110px] flex-1 sm:w-[110px] sm:flex-none"
              options={[
                { label: "全部时间", value: "all" },
                { label: "今天", value: "today" },
                { label: "近 7 天", value: "week" },
                { label: "近 30 天", value: "month" },
              ]}
            />
          </div>
        </div>
      </Card>

      {tracesQ.isError && (
        <Alert
          type="error"
          showIcon
          title="加载调用链失败"
          description={tracesQ.error instanceof Error ? tracesQ.error.message : "未知错误"}
        />
      )}

      <TracesTable
        items={data?.items ?? []}
        loading={tracesQ.isPending}
        page={page}
        pageSize={PAGE_SIZE}
        total={data?.matched ?? 0}
        selectedRowKeys={selectedRowKeys}
        onSelectChange={setSelectedRowKeys}
        onPageChange={setPage}
        onOpenDetail={setActiveTraceId}
        onOpenFlow={(traceId) =>
          navigate(`/components?view=flow&traceId=${encodeURIComponent(traceId)}`)
        }
      />

      <TraceDetailDrawer traceId={activeTraceId} onClose={() => setActiveTraceId(null)} />
    </div>
  )
}
