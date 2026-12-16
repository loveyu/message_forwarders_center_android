import { useEffect, useMemo, useState } from "react"
import { Alert, App as AntdApp, Button, Card, Input, Select, Space } from "antd"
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
  const token = useAppStore((s) => s.token)

  const [keywordInput, setKeywordInput] = useState("")
  const [keyword, setKeyword] = useState("")
  const [timeRange, setTimeRange] = useState<NotificationTimeRange>("all")
  const [sourceRule, setSourceRule] = useState<string | undefined>(undefined)
  const [outputName, setOutputName] = useState<string | undefined>(undefined)
  const [page, setPage] = useState(1)
  const [pageSize, setPageSize] = useState(50)
  const [selectedIds, setSelectedIds] = useState<number[]>([])
  const [activeRecord, setActiveRecord] = useState<NotifyHistoryItem | null>(null)

  useEffect(() => {
    const timer = window.setTimeout(() => {
      setKeyword(keywordInput.trim())
      setPage(1)
    }, 250)
    return () => window.clearTimeout(timer)
  }, [keywordInput])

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
    queryFn: () => debugApi.getNotifyHistory(queryParams),
    enabled: Boolean(token),
    placeholderData: keepPreviousData,
    refetchInterval: autoRefresh ? 5_000 : false,
    retry: false,
  })

  useEffect(() => {
    if (listQ.data?.total != null) {
      onTotalChange?.(listQ.data.total)
    }
  }, [listQ.data?.total, onTotalChange])

  const hasFilters = Boolean(keyword || sourceRule || outputName || timeRange !== "all")

  const deleteIdsMutation = useMutation({
    mutationFn: (ids: number[]) => debugApi.deleteNotifyHistory({ ids }),
    onSuccess: (res, ids) => {
      message.success(`已删除 ${res.deletedCount} 条推送通知记录`)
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
      message.success(`已清理 ${res.deletedCount} 条推送通知记录`)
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

  const matched = listQ.data?.matched ?? 0
  const total = listQ.data?.total ?? 0

  return (
    <div className="space-y-3">
      <Card size="small">
        <div className="flex flex-wrap items-center justify-between gap-2">
          <Space wrap size={8}>
            <Input
              allowClear
              prefix={<SearchOutlined />}
              placeholder="搜索标题 / 正文 / 原始数据"
              value={keywordInput}
              onChange={(e) => setKeywordInput(e.target.value)}
              style={{ width: 250 }}
            />
            <Select<NotificationTimeRange>
              value={timeRange}
              onChange={(v) => {
                setTimeRange(v)
                setPage(1)
              }}
              style={{ width: 120 }}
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
              style={{ width: 170 }}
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
              style={{ width: 160 }}
              options={(listQ.data?.filters.outputNames ?? []).map((o) => ({ label: o, value: o }))}
            />
            {hasFilters && (
              <Button size="small" type="link" onClick={resetFilters}>
                重置筛选
              </Button>
            )}
          </Space>

          <NotificationBatchActions
            entityLabel="推送记录"
            matched={matched}
            total={total}
            hasFilters={hasFilters}
            selectedCount={selectedIds.length}
            deletingSelected={deleteIdsMutation.isPending}
            clearingFiltered={clearFilteredMutation.isPending}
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
        loading={listQ.isPending}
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
