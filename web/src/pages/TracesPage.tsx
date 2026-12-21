import { useCallback, useEffect, useMemo, useState } from "react"
import { useNavigate, useSearchParams } from "react-router"
import { Alert, App as AntdApp, Button, Popconfirm, Space, Switch, Tag, Typography } from "antd"
import { DeleteOutlined, ReloadOutlined } from "@ant-design/icons"
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import type { NotificationTimeRange } from "@/core/api/types"
import { useAppStore } from "@/core/store/app"
import { TraceDetailDrawer } from "./traces/TraceDetailDrawer"
import { TracesFilterCard } from "./traces/TracesFilterCard"
import { TracesTable } from "./traces/TracesTable"

const PAGE_SIZE = 50

export default function TracesPage() {
  const { message } = AntdApp.useApp()
  const navigate = useNavigate()
  const [searchParams, setSearchParams] = useSearchParams()
  const queryClient = useQueryClient()
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)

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
    queryFn: ({ signal }) => debugApi.getTraces(queryParams, { signal }),
    enabled: Boolean(token) && !authRequired,
    refetchInterval: autoRefresh && !authRequired ? 3_000 : false,
    retry: false,
  })

  // 切筛选、翻页或轮询淘汰旧记录时裁剪勾选集合，避免误删不可见记录
  const currentItems = tracesQ.data?.items
  useEffect(() => {
    if (!currentItems) return
    const visibleIds = new Set<React.Key>(currentItems.map((item) => item.id))
    setSelectedRowKeys((prev) => {
      if (prev.length === 0) return prev
      const next = prev.filter((k) => visibleIds.has(k))
      return next.length === prev.length ? prev : next
    })
  }, [currentItems])

  // 末页删空或总条数缩小时自动回退页码
  useEffect(() => {
    if (tracesQ.isFetching || !tracesQ.data) return
    if (page > 1 && (page - 1) * PAGE_SIZE >= tracesQ.data.matched) {
      setPage(Math.max(1, Math.ceil(tracesQ.data.matched / PAGE_SIZE)))
    }
  }, [tracesQ.isFetching, tracesQ.data, page])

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
        setPage(1)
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
  const allStatusCount = useMemo(
    () => Object.values(data?.statusCounts ?? {}).reduce((sum, n) => sum + n, 0),
    [data?.statusCounts],
  )

  return (
    <div className="flex flex-col gap-3">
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
            disabled={(data?.total ?? 0) === 0 || deleteMutation.isPending}
            onConfirm={() => deleteMutation.mutate({ mode: "all" })}
          >
            <Button
              size="small"
              danger
              icon={<DeleteOutlined />}
              disabled={(data?.total ?? 0) === 0 || deleteMutation.isPending}
              loading={deleteMutation.isPending && deleteMutation.variables?.mode === "all"}
            >
              清空
            </Button>
          </Popconfirm>
        </Space>
      </div>

      <TracesFilterCard
        data={data}
        allStatusCount={allStatusCount}
        statusFilter={statusFilter}
        keyword={keyword}
        sourceFilter={sourceFilter}
        ruleFilter={ruleFilter}
        outputFilter={outputFilter}
        timeRange={timeRange}
        onStatusChange={(v) => {
          setStatusFilter(v)
          setPage(1)
        }}
        onKeywordChange={(v) => {
          setKeyword(v)
          setPage(1)
        }}
        onSourceChange={(v) => {
          setSourceFilter(v)
          setPage(1)
        }}
        onRuleChange={(v) => {
          setRuleFilter(v)
          setPage(1)
        }}
        onOutputChange={(v) => {
          setOutputFilter(v)
          setPage(1)
        }}
        onTimeRangeChange={(v) => {
          setTimeRange(v)
          setPage(1)
        }}
      />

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
