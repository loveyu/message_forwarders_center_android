import { useCallback, useEffect, useMemo, useState } from "react"
import { useNavigate, useSearchParams } from "react-router"
import { Alert, App as AntdApp, Button } from "antd"
import { keepPreviousData, useMutation, useQuery, useQueryClient } from "@tanstack/react-query"
import { debugApi } from "@/core/api/endpoints"
import type {
  CapturedNotificationItem,
  CapturedNotificationStatus,
  NotificationTimeRange,
} from "@/core/api/types"
import { useAppStore } from "@/core/store/app"
import { CapturedNotificationDetailDrawer } from "./CapturedNotificationDetailDrawer"
import { CapturedNotificationsFilterBar } from "./CapturedNotificationsFilterBar"
import { CapturedNotificationsTable } from "./CapturedNotificationsTable"
import { CapturedStatusSummary } from "./CapturedStatusSummary"
import {
  buildCapturedPlainText,
  buildCapturedRecordJson,
  copyToClipboard,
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
  const [searchParams, setSearchParams] = useSearchParams()
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)

  const isActiveTab = searchParams.get("tab") === "captured"
  const rawPage = isActiveTab ? Number(searchParams.get("page")) : 1
  const page = Number.isInteger(rawPage) && rawPage > 0 ? rawPage : 1
  const rawId = isActiveTab ? Number(searchParams.get("id")) : NaN
  const activeRecordId = Number.isInteger(rawId) && rawId > 0 ? rawId : null

  const [keywordInput, setKeywordInput] = useState("")
  const [keyword, setKeyword] = useState("")
  const [timeRange, setTimeRange] = useState<NotificationTimeRange>("all")
  const [statusFilter, setStatusFilter] = useState<CapturedNotificationStatus | undefined>(
    undefined,
  )
  const [packageName, setPackageName] = useState<string | undefined>(undefined)
  const [pageSize, setPageSize] = useState(50)
  const [selectedIds, setSelectedIds] = useState<number[]>([])

  const setPage = useCallback(
    (nextPage: number) => {
      setSearchParams(
        (prev) => {
          if (prev.get("tab") !== "captured") return prev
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
    (record: CapturedNotificationItem | null) => {
      setSearchParams(
        (prev) => {
          const params = new URLSearchParams(prev)
          params.set("tab", "captured")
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
    queryFn: ({ signal }) => debugApi.getCapturedNotifications(queryParams, { signal }),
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

  const hasFilters = Boolean(keyword || statusFilter || packageName || timeRange !== "all")

  const deleteIdsMutation = useMutation({
    mutationFn: (ids: number[]) => debugApi.deleteCapturedNotifications({ ids }),
    onSuccess: (res, ids) => {
      if (res.deletedCount === 0) {
        message.info("未找到可删除的捕获通知（可能已被清理）")
      } else if (res.deletedCount < ids.length) {
        message.warning(`已删除 ${res.deletedCount} / ${ids.length} 条捕获通知`)
      } else {
        message.success(`已删除 ${res.deletedCount} 条捕获通知`)
      }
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
      if (res.deletedCount === 0) {
        message.info("没有可清理的捕获通知")
      } else {
        message.success(`已清理 ${res.deletedCount} 条捕获通知`)
      }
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

  const clearPending = listQ.isPlaceholderData || keywordInput.trim() !== keyword

  return (
    <div className="flex flex-col gap-3">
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

      <CapturedNotificationsFilterBar
        keywordInput={keywordInput}
        timeRange={timeRange}
        statusFilter={statusFilter}
        packageName={packageName}
        apps={listQ.data?.filters.apps ?? []}
        hasFilters={hasFilters}
        matched={matched}
        total={total}
        selectedCount={selectedIds.length}
        deletingSelected={deleteIdsMutation.isPending}
        clearingFiltered={clearFilteredMutation.isPending}
        clearDisabled={clearPending}
        refreshing={listQ.isFetching}
        onKeywordInputChange={setKeywordInput}
        onTimeRangeChange={(v) => {
          setTimeRange(v)
          setPage(1)
        }}
        onStatusChange={(v) => {
          setStatusFilter(v)
          setPage(1)
        }}
        onPackageNameChange={(v) => {
          setPackageName(v)
          setPage(1)
        }}
        onResetFilters={resetFilters}
        onDeleteSelected={() => deleteIdsMutation.mutate(selectedIds)}
        onClearFiltered={() => clearFilteredMutation.mutate()}
        onRefresh={() => void listQ.refetch()}
      />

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
