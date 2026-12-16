import { useCallback, useMemo, useState } from "react"
import {
  Alert,
  App as AntdApp,
  Button,
  Card,
  Input,
  Segmented,
  Select,
  Space,
  Switch,
  Tooltip,
  Typography,
} from "antd"
import {
  AppstoreOutlined,
  ReloadOutlined,
  SearchOutlined,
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
import { ComponentsTableView } from "./components/ComponentsTableView"

type ViewMode = "table" | "cards"

export default function ComponentsPage() {
  const { message } = AntdApp.useApp()
  const queryClient = useQueryClient()
  const token = useAppStore((s) => s.token)

  const [selectedType, setSelectedType] = useState<string | undefined>(undefined)
  const [healthFilter, setHealthFilter] = useState<HealthFilter>("all")
  const [keyword, setKeyword] = useState("")
  const [viewMode, setViewMode] = useState<ViewMode>("table")
  const [autoRefresh, setAutoRefresh] = useState(true)
  const [activeKey, setActiveKey] = useState<string | null>(null)

  const compQ = useQuery({
    queryKey: ["components", "all"],
    queryFn: () => debugApi.getComponents(),
    enabled: Boolean(token),
    retry: false,
    refetchInterval: autoRefresh ? 5_000 : false,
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

  const toggleHealthFilter = (target: HealthFilter) => {
    setHealthFilter((prev) => (prev === target ? "all" : target))
  }

  return (
    <div className="space-y-3">
      {/* 顶部标题与控制栏 */}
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
            onChange={(v) => setViewMode(v as ViewMode)}
            options={[
              { label: "列表", value: "table", icon: <UnorderedListOutlined /> },
              { label: "分组卡片", value: "cards", icon: <AppstoreOutlined /> },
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

      {/* 紧凑状态 KPI 概览条（点击即筛选） */}
      <div className="grid grid-cols-2 gap-2.5 sm:grid-cols-4">
        {[
          {
            key: "all" as HealthFilter,
            label: "全部组件",
            value: stats.total,
            accent: "text-black/88 dark:text-white/90",
            activeRing: "border-blue-500 ring-1 ring-blue-500/30",
          },
          {
            key: "running" as HealthFilter,
            label: "运行中",
            value: stats.running,
            accent: "text-emerald-600 dark:text-emerald-400",
            activeRing: "border-emerald-500 ring-1 ring-emerald-500/30",
          },
          {
            key: "problem" as HealthFilter,
            label: "异常 / 未就绪",
            value: stats.problem,
            accent:
              stats.problem > 0
                ? "text-red-600 dark:text-red-400"
                : "text-black/45 dark:text-white/45",
            activeRing: "border-red-500 ring-1 ring-red-500/30",
          },
          {
            key: "disabled" as HealthFilter,
            label: "未启用（条件未满足）",
            value: stats.disabled,
            accent:
              stats.disabled > 0
                ? "text-amber-600 dark:text-amber-400"
                : "text-black/45 dark:text-white/45",
            activeRing: "border-amber-500 ring-1 ring-amber-500/30",
          },
        ].map((card) => {
          const active = healthFilter === card.key
          return (
            <button
              key={card.key}
              type="button"
              onClick={() =>
                card.key === "all" ? setHealthFilter("all") : toggleHealthFilter(card.key)
              }
              className={`flex cursor-pointer items-center justify-between rounded-lg border bg-[var(--app-header-bg)] px-3.5 py-2.5 text-left transition-all hover:border-blue-400 ${
                active ? card.activeRing : "border-black/10 dark:border-white/10"
              }`}
            >
              <span className="text-xs text-black/65 dark:text-white/65">{card.label}</span>
              <span className={`mono text-xl font-semibold ${card.accent}`}>{card.value}</span>
            </button>
          )
        })}
      </div>

      {/* 类型与条件筛选栏 */}
      <Card size="small">
        <div className="flex flex-col gap-2.5">
          <div className="flex flex-wrap items-center gap-1.5">
            <button
              type="button"
              onClick={() => setSelectedType(undefined)}
              className={`inline-flex cursor-pointer items-center gap-1.5 rounded-md border px-2.5 py-1 text-xs transition-colors ${
                !selectedType
                  ? "border-blue-500 bg-blue-500 text-white"
                  : "border-black/10 bg-transparent text-black/85 hover:border-blue-400 dark:border-white/15 dark:text-white/85"
              }`}
            >
              <span>全部类型</span>
              <span className="mono opacity-80">{stats.total}</span>
            </button>
            {typeEntries.map(([type, stat]) => {
              const meta = getTypeMeta(type)
              const active = selectedType === type
              return (
                <button
                  key={type}
                  type="button"
                  onClick={() => setSelectedType(active ? undefined : type)}
                  className={`inline-flex cursor-pointer items-center gap-1.5 rounded-md border px-2.5 py-1 text-xs transition-colors ${
                    active
                      ? "border-blue-500 bg-blue-500 text-white"
                      : "border-black/10 bg-transparent text-black/85 hover:border-blue-400 dark:border-white/15 dark:text-white/85"
                  }`}
                >
                  <span
                    className="h-2 w-2 rounded-full"
                    style={{ backgroundColor: active ? "#fff" : meta.dotColor }}
                  />
                  <span>{meta.label}</span>
                  <span className="mono opacity-80">
                    {stat.running}/{stat.total}
                  </span>
                  {stat.errors > 0 && (
                    <span className="rounded bg-red-500 px-1 text-[10px] text-white">
                      错{stat.errors}
                    </span>
                  )}
                </button>
              )
            })}
          </div>

          <Space wrap size={8}>
            <Input
              allowClear
              prefix={<SearchOutlined />}
              placeholder="搜索 ID / 名称 / URL / Topic / 错误信息"
              value={keyword}
              onChange={(e) => setKeyword(e.target.value)}
              style={{ width: 320 }}
            />
            <Select<HealthFilter>
              value={healthFilter}
              onChange={setHealthFilter}
              style={{ width: 170 }}
              options={[
                { label: "全部状态", value: "all" },
                { label: `运行中 (${stats.running})`, value: "running" },
                { label: `异常 / 未就绪 (${stats.problem})`, value: "problem" },
                { label: `仅异常 (${stats.error})`, value: "error" },
                { label: `启用但未就绪 (${stats.stopped})`, value: "stopped" },
                { label: `未启用 (${stats.disabled})`, value: "disabled" },
              ]}
            />
            {(selectedType || healthFilter !== "all" || keyword) && (
              <Button
                size="small"
                type="link"
                onClick={() => {
                  setSelectedType(undefined)
                  setHealthFilter("all")
                  setKeyword("")
                }}
              >
                清空筛选
              </Button>
            )}
          </Space>
        </div>
      </Card>

      {/* 请求失败提示（避免静默显示 0/0 空列表） */}
      {compQ.isError && (
        <Alert
          type="error"
          showIcon
          message="加载组件状态失败"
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

      {/* 主展示区：可拖宽表格 或 分组卡片 */}
      {viewMode === "table" ? (
        <ComponentsTableView
          items={filteredItems}
          loading={compQ.isPending || (compQ.isFetching && allItems.length === 0)}
          activeKey={activeKey}
          onSelect={setActiveKey}
          onCopyLink={(link) => void handleCopyLink(link)}
        />
      ) : (
        <ComponentsCardView
          items={filteredItems}
          loading={compQ.isPending || (compQ.isFetching && allItems.length === 0)}
          onSelect={setActiveKey}
          onCopyLink={(link) => void handleCopyLink(link)}
        />
      )}

      <ComponentDetailDrawer
        item={activeItem}
        allItems={allItems}
        onSelectItem={setActiveKey}
        onClose={() => setActiveKey(null)}
      />
    </div>
  )
}
