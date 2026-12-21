import { useCallback, useEffect, useMemo, useState } from "react"
import { useSearchParams } from "react-router"
import { Alert, App as AntdApp, Button, Card, Input, Select } from "antd"
import { SearchOutlined } from "@ant-design/icons"
import { keepPreviousData, useMutation, useQuery, useQueryClient } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import type { NotificationTimeRange, NotifyHistoryItem } from "@/core/api/types"
import { useAppStore } from "@/core/store/app"
import { NotificationBatchActions } from "./NotificationBatchActions"
import { NotifyHistoryTable } from "./NotifyHistoryTable"
import { NotifyRecordDetailDrawer } from "./NotifyRecordDetailDrawer"
import { copyToClipboard, TIME_RANGE_OPTIONS } from "./notificationHelpers"

interface NotifyHistoryPanelProps {
  autoRefresh: boolean
  onTotalChange?: (total: number) => void
}

export function NotifyHistoryPanel({ autoRefresh, onTotalChange }: NotifyHistoryPanelProps) {
  const { message } = AntdApp.useApp()
  const queryClient = useQueryClient()
  const [searchParams, setSearchParams] = useSearchParams()
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)

  const isActiveTab = searchParams.get("tab") !== "captured"
  const rawPage = isActiveTab ? Number(searchParams.get("page")) : 1
  const page = Number.isInteger(rawPage) && rawPage > 0 ? rawPage : 1
  const rawId = isActiveTab ? Number(searchParams.get("id")) : NaN
  const activeRecordId = Number.isInteger(rawId) && rawId > 0 ? rawId : null

  const [keywordInput, setKeywordInput] = useState("")
  const [keyword, setKeyword] = useState("")
  const [timeRange, setTimeRange] = useState<NotificationTimeRange>("all")
  const [sourceRule, setSourceRule] = useState<string | undefined>(undefined)
  const [outputName, setOutputName] = useState<string | undefined>(undefined)
  const [pageSize, setPageSize] = useState(50)
  const [selectedIds, setSelectedIds] = useState<number[]>([])

  const setPage = useCallback(
    (nextPage: number) => {
      setSearchParams(
        (prev) => {
          if (prev.get("tab") === "captured") return prev
          const params = new URLSearchParams(prev)
          if (nextPage <= 1) params.delete("page")
          else params.set("page", String(nextPage))
          return params
        },
        { replace: true },
      )
    },
    [setSearchParams],
  )

  const setActiveRecord = useCallback(
    (record: NotifyHistoryItem | null) => {
      setSearchParams(
        (prev) => {
          const params = new URLSearchParams(prev)
          params.delete("tab")
          if (record) params.set("id", String(record.id))
          else params.delete("id")
          return params
        },
        { replace: true },
      )
    },
    [setSearchParams],
  )

  useEffect(() => {
    const trimmed = keywordInput.trim()
    if (trimmed === keyword) return
    const timer = window.setTimeout(() => {
      setKeyword(trimmed)
      setPage(1)
    }, 250)
    return () => window.clearTimeout(timer)
  }, [keywordInput, keyword, setPage])

  const queryParams = useMemo(
    () => ({
      q: keyword || undefined,
      sourceRule,
      outputName,
      timeRange,
      limit: pageSize,
      offset: (page - 1) * pageSize,
    }),
    [keyword, sourceRule, outputName, timeRange, page, pageSize],
  )

  const listQ = useQuery({
    queryKey: ["notifications", "history", queryParams],
    queryFn: ({ signal }) => debugApi.getNotifyHistory(queryParams, { signal }),
    enabled: Boolean(token) && !authRequired,
    placeholderData: keepPreviousData,
    refetchInterval: autoRefresh && !authRequired ? 5_000 : false,
    retry: false,
  })

  useEffect(() => {
    if (listQ.data?.total != null) {
      onTotalChange?.(listQ.data.total)
    }
  }, [listQ.data?.total, onTotalChange])

  // 切换筛选或刷新导致当前页记录变化时，自动裁剪已选 ID，避免误删不可见记录
  const currentItems = listQ.data?.items
  const activeRecord = useMemo(
    () => (activeRecordId != null ? (currentItems?.find((r) => r.id === activeRecordId) ?? null) : null),
    [activeRecordId, currentItems],
  )
  useEffect(() => {
    if (!currentItems) return
    const visibleIds = new Set(currentItems.map((item) => item.id))
    setSelectedIds((prev) => {
      if (prev.length === 0) return prev
      const next = prev.filter((id) => visibleIds.has(id))
      return next.length === prev.length ? prev : next
    })
  }, [currentItems])

  // 末页删空或总条数缩小时自动回退页码，避免滞留空页
  const matched = listQ.data?.matched ?? 0
  const total = listQ.data?.total ?? 0
  useEffect(() => {
    if (listQ.isPlaceholderData || listQ.isFetching || !listQ.data) return
    if (page > 1 && (page - 1) * pageSize >= matched) {
      setPage(Math.max(1, Math.ceil(matched / pageSize)))
    }
  }, [listQ.isPlaceholderData, listQ.isFetching, listQ.data, page, pageSize, matched, setPage])

  const hasFilters = Boolean(keyword || sourceRule || outputName || timeRange !== "all")

  const deleteIdsMutation = useMutation({
    mutationFn: (ids: number[]) => debugApi.deleteNotifyHistory({ ids }),
    onSuccess: (res, ids) => {
      if (res.deletedCount === 0) {
        message.info("未找到可删除的推送通知记录（可能已被清理）")
      } else if (res.deletedCount < ids.length) {
        message.warning(`已删除 ${res.deletedCount} / ${ids.length} 条推送通知记录`)
      } else {
        message.success(`已删除 ${res.deletedCount} 条推送通知记录`)
      }
      setSelectedIds((prev) => prev.filter((id) => !ids.includes(id)))
      if (activeRecord && ids.includes(activeRecord.id)) {
        setActiveRecord(null)
      }
      void queryClient.invalidateQueries({ queryKey: ["notifications", "history"] })
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "删除失败"),
  })

  const clearFilteredMutation = useMutation({
    mutationFn: () =>
      debugApi.deleteNotifyHistory({
        mode: "filtered",
        q: keyword || undefined,
        sourceRule,
        outputName,
        timeRange,
      }),
    onSuccess: (res) => {
      if (res.deletedCount === 0) {
        message.info("没有可清理的推送通知记录")
      } else {
        message.success(`已清理 ${res.deletedCount} 条推送通知记录`)
      }
      setSelectedIds([])
      setActiveRecord(null)
      setPage(1)
      void queryClient.invalidateQueries({ queryKey: ["notifications", "history"] })
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "清理失败"),
  })

  const handleCopyContent = async (record: NotifyHistoryItem) => {
    const ok = await copyToClipboard(record.content || record.title)
    if (ok) message.success("已复制通知内容")
    else message.error("复制失败")
  }

  const resetFilters = () => {
    setKeywordInput("")
    setKeyword("")
    setTimeRange("all")
    setSourceRule(undefined)
    setOutputName(undefined)
    setPage(1)
    setSelectedIds([])
  }

  const clearPending = listQ.isPlaceholderData || keywordInput.trim() !== keyword

  return (
    <div className="flex flex-col gap-3">
      <Card size="small">
        <div className="flex flex-col gap-2.5 lg:flex-row lg:flex-wrap lg:items-center lg:justify-between">
          <div className="flex flex-wrap items-center gap-2">
            <Input
              allowClear
              prefix={<SearchOutlined />}
              placeholder="搜索标题 / 正文 / 原始数据"
              value={keywordInput}
              onChange={(e) => setKeywordInput(e.target.value)}
              className="w-full sm:w-[250px]"
            />
            <Select<NotificationTimeRange>
              value={timeRange}
              onChange={(v) => {
                setTimeRange(v)
                setPage(1)
              }}
              className="min-w-[120px] flex-1 sm:w-[120px] sm:flex-none"
              options={TIME_RANGE_OPTIONS}
            />
            <Select
              allowClear
              showSearch
              placeholder="来源规则"
              value={sourceRule}
              onChange={(v) => {
                setSourceRule(v)
                setPage(1)
              }}
              className="min-w-[140px] flex-1 sm:w-[170px] sm:flex-none"
              options={(listQ.data?.filters.sourceRules ?? []).map((r) => ({ label: r, value: r }))}
            />
            <Select
              allowClear
              showSearch
              placeholder="输出名称"
              value={outputName}
              onChange={(v) => {
                setOutputName(v)
                setPage(1)
              }}
              className="w-full sm:w-[160px]"
              options={(listQ.data?.filters.outputNames ?? []).map((o) => ({ label: o, value: o }))}
            />
            {hasFilters && (
              <Button size="small" type="link" onClick={resetFilters}>
                重置筛选
              </Button>
            )}
          </div>

          <NotificationBatchActions
            entityLabel="推送记录"
            matched={matched}
            total={total}
            hasFilters={hasFilters}
            selectedCount={selectedIds.length}
            deletingSelected={deleteIdsMutation.isPending}
            clearingFiltered={clearFilteredMutation.isPending}
            clearDisabled={clearPending}
            refreshing={listQ.isFetching}
            onDeleteSelected={() => deleteIdsMutation.mutate(selectedIds)}
            onClearFiltered={() => clearFilteredMutation.mutate()}
            onRefresh={() => void listQ.refetch()}
          />
        </div>
      </Card>

      {listQ.isError && (
        <Alert
          type="error"
          showIcon
          title="加载推送通知记录失败"
          description={listQ.error instanceof Error ? listQ.error.message : "无法连接到手机调试 API"}
          action={
            <Button size="small" onClick={() => void listQ.refetch()}>
              重试
            </Button>
          }
        />
      )}

      <NotifyHistoryTable
        items={listQ.data?.items ?? []}
        loading={listQ.isPending || listQ.isPlaceholderData}
        hasFilters={hasFilters}
        page={page}
        pageSize={pageSize}
        total={matched}
        selectedIds={selectedIds}
        onSelectIds={setSelectedIds}
        onPageChange={(nextPage, nextSize) => {
          setPage(nextSize !== pageSize ? 1 : nextPage)
          setPageSize(nextSize)
          setSelectedIds([])
        }}
        onSelectRecord={setActiveRecord}
        onCopyContent={(r) => void handleCopyContent(r)}
        onFilterByOutput={(output) => {
          setOutputName(output)
          setPage(1)
        }}
        onFilterByRule={(rule) => {
          setSourceRule(rule)
          setPage(1)
        }}
        onDeleteOne={(id) => deleteIdsMutation.mutate([id])}
      />

      <NotifyRecordDetailDrawer
        record={activeRecord}
        deleting={deleteIdsMutation.isPending}
        onFilterByRule={(rule) => {
          setSourceRule(rule)
          setPage(1)
        }}
        onFilterByOutput={(output) => {
          setOutputName(output)
          setPage(1)
        }}
        onDelete={(id) => deleteIdsMutation.mutate([id])}
        onClose={() => setActiveRecord(null)}
      />
    </div>
  )
}
