import { lazy, Suspense, useCallback, useEffect, useMemo, useState } from "react"
import { useSearchParams } from "react-router"
import { Alert, App as AntdApp, Button, Spin } from "antd"
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query"
import { copyCodeText } from "@/components/codeFormatters"
import { debugApi } from "@/core/api/endpoints"
import { useAppStore } from "@/core/store/app"
import {
  getComponentHealth,
  getComponentKey,
  getTypeMeta,
  matchesHealthFilter,
  type HealthFilter,
} from "./components/componentHelpers"
import { ComponentDetailDrawer } from "./components/ComponentDetailDrawer"
import { ComponentsCardView } from "./components/ComponentsCardView"
import { ComponentsFilterBar } from "./components/ComponentsFilterBar"
import { ComponentsHeaderBar, type ComponentViewMode } from "./components/ComponentsHeaderBar"
import { ComponentsTableView } from "./components/ComponentsTableView"

const ComponentsFlowView = lazy(() =>
  import("./components/ComponentsFlowView").then((m) => ({ default: m.ComponentsFlowView })),
)

export default function ComponentsPage() {
  const { message } = AntdApp.useApp()
  const queryClient = useQueryClient()
  const [searchParams, setSearchParams] = useSearchParams()
  const token = useAppStore((s) => s.token)
  const authRequired = useAppStore((s) => s.authRequired)

  const activeTraceId = searchParams.get("traceId")
  const viewParam = searchParams.get("view")
  const viewMode: ComponentViewMode =
    viewParam === "flow" || activeTraceId ? "flow" : viewParam === "cards" ? "cards" : "table"

  const [selectedType, setSelectedType] = useState<string | undefined>(undefined)
  const [healthFilter, setHealthFilter] = useState<HealthFilter>("all")
  const [keyword, setKeyword] = useState("")
  const [debouncedKeyword, setDebouncedKeyword] = useState("")
  const [autoRefresh, setAutoRefresh] = useState(true)
  const activeKey = searchParams.get("detail")?.trim() || null

  const setActiveKey = useCallback(
    (nextKey: string | null) => {
      setSearchParams(
        (prev) => {
          const params = new URLSearchParams(prev)
          if (nextKey) {
            params.set("detail", nextKey)
          } else {
            params.delete("detail")
          }
          return params
        },
        { replace: true },
      )
    },
    [setSearchParams],
  )

  useEffect(() => {
    const t = window.setTimeout(() => setDebouncedKeyword(keyword), 180)
    return () => window.clearTimeout(t)
  }, [keyword])

  const compQ = useQuery({
    queryKey: ["components", "all"],
    queryFn: ({ signal }) => debugApi.getComponents(undefined, { signal }),
    enabled: Boolean(token) && !authRequired,
    retry: false,
    refetchInterval: autoRefresh && !authRequired ? 5_000 : false,
  })

  const traceDetailQ = useQuery({
    queryKey: ["trace-detail", activeTraceId],
    queryFn: ({ signal }) => debugApi.getTraceDetail({ traceId: activeTraceId! }, { signal }),
    enabled: Boolean(token && !authRequired && activeTraceId),
    retry: false,
  })

  const refreshNetworkMutation = useMutation({
    mutationFn: () => debugApi.runAction("refreshNetwork"),
    onSuccess: () => {
      message.success("已触发网络条件重新评估")
      void queryClient.invalidateQueries({ queryKey: ["components"] })
      void queryClient.invalidateQueries({ queryKey: ["network"] })
    },
    onError: (err) => message.error(err instanceof Error ? err.message : "刷新网络失败"),
  })

  const handleChangeViewMode = (next: ComponentViewMode) => {
    const nextParams = new URLSearchParams(searchParams)
    if (next === "table") nextParams.delete("view")
    else nextParams.set("view", next)
    if (next !== "flow") nextParams.delete("traceId")
    setSearchParams(nextParams, { replace: true })
  }

  const handleChangeTraceId = (nextTraceId: string | null) => {
    const nextParams = new URLSearchParams(searchParams)
    if (nextTraceId) {
      nextParams.set("view", "flow")
      nextParams.set("traceId", nextTraceId)
    } else {
      nextParams.delete("traceId")
    }
    setSearchParams(nextParams, { replace: true })
  }

  const allItems = useMemo(() => compQ.data?.items ?? [], [compQ.data])

  const activeItem = useMemo(
    () => (activeKey ? allItems.find((item) => getComponentKey(item) === activeKey) ?? null : null),
    [allItems, activeKey],
  )

  const stats = useMemo(() => {
    let running = 0
    let error = 0
    let stopped = 0
    let disabled = 0
    for (const item of allItems) {
      const h = getComponentHealth(item)
      if (h === "running") running++
      else if (h === "error") error++
      else if (h === "stopped") stopped++
      else disabled++
    }
    return {
      total: compQ.data?.total ?? allItems.length,
      running,
      error,
      stopped,
      problem: error + stopped,
      disabled,
    }
  }, [allItems, compQ.data?.total])

  const typeEntries = useMemo(() => {
    return Object.entries(compQ.data?.byType ?? {}).sort(
      (a, b) => getTypeMeta(a[0]).order - getTypeMeta(b[0]).order,
    )
  }, [compQ.data])

  const filteredItems = useMemo(() => {
    const kw = debouncedKeyword.trim().toLowerCase()
    return allItems.filter((item) => {
      if (selectedType && item.type !== selectedType) return false
      if (!matchesHealthFilter(item, healthFilter)) return false
      if (kw) {
        const hay =
          `${item.id} ${item.name} ${item.type} ${getTypeMeta(item.type).label} ${item.details ?? ""} ${item.error ?? ""} ${item.notEnabledReason ?? ""}`.toLowerCase()
        if (!hay.includes(kw)) return false
      }
      return true
    })
  }, [allItems, selectedType, healthFilter, debouncedKeyword])

  const matchedKeySet = useMemo(
    () => new Set(filteredItems.map((item) => getComponentKey(item))),
    [filteredItems],
  )
  const hasActiveFilter = Boolean(selectedType || healthFilter !== "all" || debouncedKeyword.trim())

  const handleCopyLink = useCallback(
    (link: string) => {
      void copyCodeText(link).then((ok) => {
        if (ok) message.success(`已复制：${link}`)
        else message.error("复制失败，请在详情中手动复制")
      })
    },
    [message],
  )

  return (
    <div className="flex flex-col gap-3">
      <ComponentsHeaderBar
        filteredCount={filteredItems.length}
        totalCount={stats.total}
        autoRefresh={autoRefresh}
        viewMode={viewMode}
        refreshingNetwork={refreshNetworkMutation.isPending}
        refreshingComponents={compQ.isFetching}
        onToggleAutoRefresh={setAutoRefresh}
        onChangeViewMode={handleChangeViewMode}
        onRefreshNetwork={() => refreshNetworkMutation.mutate()}
        onRefreshComponents={() => void compQ.refetch()}
      />

      <ComponentsFilterBar
        stats={stats}
        typeEntries={typeEntries}
        selectedType={selectedType}
        healthFilter={healthFilter}
        keyword={keyword}
        onSelectType={setSelectedType}
        onChangeHealth={setHealthFilter}
        onChangeKeyword={setKeyword}
        onClearAll={() => {
          setSelectedType(undefined)
          setHealthFilter("all")
          setKeyword("")
        }}
      />

      {compQ.isError && (
        <Alert
          type="error"
          showIcon
          title="加载组件状态失败"
          description={
            compQ.error instanceof Error ? compQ.error.message : "无法连接到手机调试 API"
          }
          action={
            <Button size="small" loading={compQ.isFetching} onClick={() => void compQ.refetch()}>
              立即重试
            </Button>
          }
        />
      )}

      {viewMode === "table" ? (
        <ComponentsTableView
          items={filteredItems}
          loading={compQ.isPending || (compQ.isFetching && allItems.length === 0)}
          activeKey={activeKey}
          onSelect={setActiveKey}
          onCopyLink={handleCopyLink}
        />
      ) : viewMode === "cards" ? (
        <ComponentsCardView
          items={filteredItems}
          loading={compQ.isPending || (compQ.isFetching && allItems.length === 0)}
          onSelect={setActiveKey}
          onCopyLink={handleCopyLink}
        />
      ) : (
        <Suspense
          fallback={
            <div className="flex h-64 items-center justify-center">
              <Spin size="large" />
            </div>
          }
        >
          <ComponentsFlowView
            allItems={allItems}
            topology={compQ.data?.topology}
            matchedKeys={matchedKeySet}
            hasActiveFilter={hasActiveFilter}
            autoRefresh={autoRefresh}
            activeTraceId={activeTraceId}
            traceDetail={traceDetailQ.data ?? null}
            traceError={traceDetailQ.isError ? traceDetailQ.error : null}
            onChangeTraceId={handleChangeTraceId}
            onSelectComponent={setActiveKey}
          />
        </Suspense>
      )}

      <ComponentDetailDrawer
        item={activeItem}
        allItems={allItems}
        traceDetail={viewMode === "flow" ? (traceDetailQ.data ?? null) : null}
        onSelectItem={setActiveKey}
        onClose={() => setActiveKey(null)}
      />
    </div>
  )
}
