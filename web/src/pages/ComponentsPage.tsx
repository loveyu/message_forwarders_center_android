import { lazy, Suspense, useCallback, useMemo, useState } from "react"
import { useSearchParams } from "react-router"
import {
  Alert,
  App as AntdApp,
  Button,
  Segmented,
  Space,
  Spin,
  Switch,
  Tooltip,
  Typography,
} from "antd"
import {
  ApartmentOutlined,
  AppstoreOutlined,
  ReloadOutlined,
  UnorderedListOutlined,
  WifiOutlined,
} from "@ant-design/icons"
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query"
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
import { ComponentsTableView } from "./components/ComponentsTableView"

const ComponentsFlowView = lazy(() =>
  import("./components/ComponentsFlowView").then((m) => ({ default: m.ComponentsFlowView })),
)

type ViewMode = "table" | "cards" | "flow"

export default function ComponentsPage() {
  const { message } = AntdApp.useApp()
  const queryClient = useQueryClient()
  const [searchParams, setSearchParams] = useSearchParams()
  const token = useAppStore((s) => s.token)

  const activeTraceId = searchParams.get("traceId")
  const viewParam = searchParams.get("view")
  const viewMode: ViewMode =
    viewParam === "flow" || activeTraceId ? "flow" : viewParam === "cards" ? "cards" : "table"

  const [selectedType, setSelectedType] = useState<string | undefined>(undefined)
  const [healthFilter, setHealthFilter] = useState<HealthFilter>("all")
  const [keyword, setKeyword] = useState("")
  const [autoRefresh, setAutoRefresh] = useState(true)
  const [activeKey, setActiveKey] = useState<string | null>(null)

  const compQ = useQuery({
    queryKey: ["components", "all"],
    queryFn: () => debugApi.getComponents(),
    enabled: Boolean(token),
    retry: false,
    refetchInterval: autoRefresh ? 5_000 : false,
  })

  const traceDetailQ = useQuery({
    queryKey: ["trace-detail", activeTraceId],
    queryFn: () => debugApi.getTraceDetail({ traceId: activeTraceId! }),
    enabled: Boolean(token && activeTraceId),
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

  const handleChangeViewMode = (next: ViewMode) => {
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
    const kw = keyword.trim().toLowerCase()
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
  }, [allItems, selectedType, healthFilter, keyword])

  const matchedKeySet = useMemo(
    () => new Set(filteredItems.map((item) => getComponentKey(item))),
    [filteredItems],
  )
  const hasActiveFilter = Boolean(selectedType || healthFilter !== "all" || keyword.trim())

  const handleCopyLink = useCallback(
    async (link: string) => {
      try {
        await navigator.clipboard.writeText(link)
        message.success(`已复制：${link}`)
      } catch {
        message.error("复制失败，请在详情中手动复制")
      }
    },
    [message],
  )

  return (
    <div className="space-y-3">
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex flex-wrap items-baseline gap-2.5">
          <Typography.Title level={4} className="!mb-0">
            组件状态
          </Typography.Title>
          <Typography.Text type="secondary" className="text-xs">
            显示 {filteredItems.length} / {stats.total}
          </Typography.Text>
        </div>

        <Space wrap size={8}>
          <Space size={6}>
            <Switch size="small" checked={autoRefresh} onChange={setAutoRefresh} />
            <Typography.Text type="secondary" className="text-xs">
              自动刷新 (5s)
            </Typography.Text>
          </Space>
          <Segmented
            size="small"
            value={viewMode}
            onChange={(v) => handleChangeViewMode(v as ViewMode)}
            options={[
              { label: "列表", value: "table", icon: <UnorderedListOutlined /> },
              { label: "分组卡片", value: "cards", icon: <AppstoreOutlined /> },
              { label: "流程图", value: "flow", icon: <ApartmentOutlined /> },
            ]}
          />
          <Tooltip title="触发手机端重新评估网络条件 (when / deny)">
            <Button
              size="small"
              icon={<WifiOutlined />}
              loading={refreshNetworkMutation.isPending}
              onClick={() => refreshNetworkMutation.mutate()}
            >
              刷新网络
            </Button>
          </Tooltip>
          <Button
            size="small"
            icon={<ReloadOutlined />}
            loading={compQ.isFetching}
            onClick={() => compQ.refetch()}
          >
            刷新
          </Button>
        </Space>
      </div>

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
          onCopyLink={(link) => void handleCopyLink(link)}
        />
      ) : viewMode === "cards" ? (
        <ComponentsCardView
          items={filteredItems}
          loading={compQ.isPending || (compQ.isFetching && allItems.length === 0)}
          onSelect={setActiveKey}
          onCopyLink={(link) => void handleCopyLink(link)}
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
            activeTraceId={activeTraceId}
            traceDetail={traceDetailQ.data ?? null}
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
