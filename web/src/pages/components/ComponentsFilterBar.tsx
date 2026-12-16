import { Button, Card, Input, Select } from "antd"
import { SearchOutlined } from "@ant-design/icons"
import type { ComponentTypeSummary } from "@/core/api/types"
import { getTypeMeta, type HealthFilter } from "./componentHelpers"

export interface ComponentStats {
  total: number
  running: number
  error: number
  stopped: number
  problem: number
  disabled: number
}

interface ComponentsFilterBarProps {
  stats: ComponentStats
  typeEntries: Array<[string, ComponentTypeSummary]>
  selectedType: string | undefined
  healthFilter: HealthFilter
  keyword: string
  onSelectType: (type: string | undefined) => void
  onChangeHealth: (filter: HealthFilter) => void
  onChangeKeyword: (keyword: string) => void
  onClearAll: () => void
}

export function ComponentsFilterBar({
  stats,
  typeEntries,
  selectedType,
  healthFilter,
  keyword,
  onSelectType,
  onChangeHealth,
  onChangeKeyword,
  onClearAll,
}: ComponentsFilterBarProps) {
  const toggleHealthFilter = (target: HealthFilter) => {
    onChangeHealth(healthFilter === target ? "all" : target)
  }

  return (
    <>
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
                card.key === "all" ? onChangeHealth("all") : toggleHealthFilter(card.key)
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

      <Card size="small">
        <div className="flex flex-col gap-2.5">
          <div className="flex flex-wrap items-center gap-1.5">
            <button
              type="button"
              onClick={() => onSelectType(undefined)}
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
                  onClick={() => onSelectType(active ? undefined : type)}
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

          <div className="flex flex-wrap items-center gap-2">
            <Input
              allowClear
              prefix={<SearchOutlined />}
              placeholder="搜索 ID / 名称 / URL / Topic / 错误信息"
              value={keyword}
              onChange={(e) => onChangeKeyword(e.target.value)}
              className="w-full sm:w-[320px]"
            />
            <Select<HealthFilter>
              value={healthFilter}
              onChange={onChangeHealth}
              className="w-full sm:w-[170px]"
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
              <Button size="small" type="link" onClick={onClearAll}>
                清空筛选
              </Button>
            )}
          </div>
        </div>
      </Card>
    </>
  )
}
