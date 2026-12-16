import { useEffect, useMemo, useState } from "react"
import { useNavigate } from "react-router"
import { Alert, App as AntdApp, Button, Card, Input, Select } from "antd"
import { SearchOutlined } from "@ant-design/icons"
import { keepPreviousData, useMutation, useQuery, useQueryClient } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import type {
  CapturedNotificationItem,
  CapturedNotificationStatus,
  NotificationTimeRange,
} from "@/core/api/types"
import { useAppStore } from "@/core/store/app"
import { CapturedNotificationDetailDrawer } from "./CapturedNotificationDetailDrawer"
import { CapturedNotificationsTable } from "./CapturedNotificationsTable"
import { CapturedStatusSummary } from "./CapturedStatusSummary"
import { NotificationBatchActions } from "./NotificationBatchActions"
import {
  buildCapturedPlainText,
  buildCapturedRecordJson,
  CAPTURED_STATUS_META,
  CAPTURED_STATUS_ORDER,
  copyToClipboard,
  TIME_RANGE_OPTIONS,
} from "./notificationHelpers"

interface CapturedNotificationsPanelProps {
  autoRefresh: boolean
  onTotalChange?: (total: number) => void
}

export function CapturedNotificationsPanel({
  autoRefresh,
  onTotalChange,
}: CapturedNotificationsPanelProps) {
  const { message } = AntdApp.useApp()
  const navigate = useNavigate()
  const queryClient = useQueryClient()
  const token = useAppStore((s) => s.token)

  const [keywordInput, setKeywordInput] = useState("")
  const [keyword, setKeyword] = useState("")
  const [timeRange, setTimeRange] = useState<NotificationTimeRange>("all")
  const [statusFilter, setStatusFilter] = useState<CapturedNotificationStatus | undefined>(
    undefined,
  )
  const [packageName, setPackageName] = useState<string | undefined>(undefined)
  const [page, setPage] = useState(1)
  const [pageSize, setPageSize] = useState(50)
  const [selectedIds, setSelectedIds] = useState<number[]>([])
  const [activeRecord, setActiveRecord] = useState<CapturedNotificationItem | null>(null)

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
      status: statusFilter,
      packageName,
      timeRange,
      limit: pageSize,
      offset: (page - 1) * pageSize,
    }),
    [keyword, statusFilter, packageName, timeRange, page, pageSize],
  )

  const listQ = useQuery({
    queryKey: ["notifications", "captured", queryParams],
    queryFn: () => debugApi.getCapturedNotifications(queryParams),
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

  const hasFilters = Boolean(keyword || statusFilter || packageName || timeRange !== "all")

  const deleteIdsMutation = useMutation({
    mutationFn: (ids: number[]) => debugApi.deleteCapturedNotifications({ ids }),
    onSuccess: (res, ids) => {
      message.success(`已删除 ${res.deletedCount} 条捕获通知`)
      setSelectedIds((prev) => prev.filter((id) => !ids.includes(id)))
      if (activeRecord && ids.includes(activeRecord.id)) {
        setActiveRecord(null)
      }
      void queryClient.invalidateQueries({ queryKey: ["notifications", "captured"] })
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "删除失败"),
  })

  const clearFilteredMutation = useMutation({
    mutationFn: () =>
      debugApi.deleteCapturedNotifications({
        mode: "filtered",
        q: keyword || undefined,
        status: statusFilter,
        packageName,
        timeRange,
      }),
    onSuccess: (res) => {
      message.success(`已清理 ${res.deletedCount} 条捕获通知`)
      setSelectedIds([])
      setActiveRecord(null)
      setPage(1)
      void queryClient.invalidateQueries({ queryKey: ["notifications", "captured"] })
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "清理失败"),
  })

  const handleCopy = async (text: string, label: string) => {
    const ok = await copyToClipboard(text)
    if (ok) message.success(`已复制${label}`)
    else message.error("复制失败")
  }

  const handleTestInRuleLab = (record: CapturedNotificationItem) => {
    navigate("/rule-lab", {
      state: {
        source: "notification",
        data: buildCapturedRecordJson(record),
      },
    })
  }

  const resetFilters = () => {
    setKeywordInput("")
    setKeyword("")
    setTimeRange("all")
    setStatusFilter(undefined)
    setPackageName(undefined)
    setPage(1)
    setSelectedIds([])
  }

  const matched = listQ.data?.matched ?? 0
  const total = listQ.data?.total ?? 0

  return (
    <div className="space-y-3">
      <CapturedStatusSummary
        hasNotificationAccess={listQ.data?.hasNotificationAccess}
        listenerConnected={listQ.data?.listenerConnected}
        statusCounts={listQ.data?.statusCounts}
        fallbackTotal={total}
        selectedStatus={statusFilter}
        onSelectStatus={(next) => {
          setStatusFilter(next)
          setPage(1)
        }}
      />

      <Card size="small">
        <div className="flex flex-col gap-2.5 lg:flex-row lg:flex-wrap lg:items-center lg:justify-between">
          <div className="flex flex-wrap items-center gap-2">
            <Input
              allowClear
              prefix={<SearchOutlined />}
              placeholder="搜索应用 / 包名 / 标题 / 内容"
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
            <Select<CapturedNotificationStatus>
              allowClear
              placeholder="处理状态"
              value={statusFilter}
              onChange={(v) => {
                setStatusFilter(v)
                setPage(1)
              }}
              className="min-w-[125px] flex-1 sm:w-[125px] sm:flex-none"
              options={CAPTURED_STATUS_ORDER.map((k) => ({
                label: CAPTURED_STATUS_META[k].label,
                value: k,
              }))}
            />
            <Select
              allowClear
              showSearch
              optionFilterProp="label"
              placeholder="来源应用"
              value={packageName}
              onChange={(v) => {
                setPackageName(v)
                setPage(1)
              }}
              className="w-full sm:w-[220px]"
              options={(listQ.data?.filters.apps ?? []).map((app) => ({
                label:
                  app.appName && app.appName !== app.packageName
                    ? `${app.appName} (${app.packageName})`
                    : app.packageName,
                value: app.packageName,
              }))}
            />
            {hasFilters && (
              <Button size="small" type="link" onClick={resetFilters}>
                重置筛选
              </Button>
            )}
          </div>

          <NotificationBatchActions
            entityLabel="捕获通知"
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
          title="加载捕获通知失败"
          description={listQ.error instanceof Error ? listQ.error.message : "无法连接到手机调试 API"}
          action={
            <Button size="small" onClick={() => void listQ.refetch()}>
              重试
            </Button>
          }
        />
      )}

      <CapturedNotificationsTable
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
        onCopyText={(r) => void handleCopy(buildCapturedPlainText(r), "文本")}
        onCopyJson={(r) => void handleCopy(buildCapturedRecordJson(r), "JSON")}
        onFilterByApp={(pkg) => {
          setPackageName(pkg)
          setPage(1)
        }}
        onToggleStatus={(next) => {
          setStatusFilter((prev) => (prev === next ? undefined : next))
          setPage(1)
        }}
        onDeleteOne={(id) => deleteIdsMutation.mutate([id])}
      />

      <CapturedNotificationDetailDrawer
        record={activeRecord}
        deleting={deleteIdsMutation.isPending}
        onFilterByApp={(pkg) => {
          setPackageName(pkg)
          setPage(1)
        }}
        onTestInRuleLab={handleTestInRuleLab}
        onDelete={(id) => deleteIdsMutation.mutate([id])}
        onClose={() => setActiveRecord(null)}
      />
    </div>
  )
}
