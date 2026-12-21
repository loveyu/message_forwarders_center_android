import { Card, Input, Select, Tag } from "antd"
import { SearchOutlined } from "@ant-design/icons"
import type { NotificationTimeRange, RuleTracesData } from "@/core/api/types"
import { TRACE_STATUS_META } from "./traceHelpers"

interface TracesFilterCardProps {
  data?: RuleTracesData
  allStatusCount: number
  statusFilter?: string
  keyword: string
  sourceFilter?: string
  ruleFilter?: string
  outputFilter?: string
  timeRange: NotificationTimeRange
  onStatusChange: (status?: string) => void
  onKeywordChange: (keyword: string) => void
  onSourceChange: (source?: string) => void
  onRuleChange: (rule?: string) => void
  onOutputChange: (output?: string) => void
  onTimeRangeChange: (range: NotificationTimeRange) => void
}

/** 调用链列表页状态标签栏与多维筛选卡片。 */
export function TracesFilterCard({
  data,
  allStatusCount,
  statusFilter,
  keyword,
  sourceFilter,
  ruleFilter,
  outputFilter,
  timeRange,
  onStatusChange,
  onKeywordChange,
  onSourceChange,
  onRuleChange,
  onOutputChange,
  onTimeRangeChange,
}: TracesFilterCardProps) {
  const statusEntries = Object.entries(TRACE_STATUS_META).filter(
    ([key]) => (data?.statusCounts[key] ?? 0) > 0 || statusFilter === key,
  )

  return (
    <Card size="small">
      <div className="flex flex-col gap-2.5">
        {statusEntries.length > 0 && (
          <div className="flex flex-wrap items-center gap-1.5">
            <Tag.CheckableTag checked={!statusFilter} onChange={() => onStatusChange(undefined)}>
              全部 ({allStatusCount})
            </Tag.CheckableTag>
            {statusEntries.map(([key, meta]) => (
              <Tag.CheckableTag
                key={key}
                checked={statusFilter === key}
                onChange={(checked) => onStatusChange(checked ? key : undefined)}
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
            onChange={(e) => onKeywordChange(e.target.value)}
            className="w-full sm:w-[240px]"
          />
          <Select
            allowClear
            placeholder="筛选 Input 源"
            value={sourceFilter}
            onChange={onSourceChange}
            className="min-w-[140px] flex-1 sm:w-[160px] sm:flex-none"
            options={(data?.filters.sources ?? []).map((s) => ({ label: s, value: s }))}
          />
          <Select
            allowClear
            placeholder="筛选规则"
            value={ruleFilter}
            onChange={onRuleChange}
            className="min-w-[140px] flex-1 sm:w-[170px] sm:flex-none"
            options={(data?.filters.rules ?? []).map((r) => ({ label: r, value: r }))}
          />
          <Select
            allowClear
            placeholder="筛选输出"
            value={outputFilter}
            onChange={onOutputChange}
            className="min-w-[140px] flex-1 sm:w-[170px] sm:flex-none"
            options={(data?.filters.outputs ?? []).map((o) => ({ label: o, value: o }))}
          />
          <Select<NotificationTimeRange>
            value={timeRange}
            onChange={onTimeRangeChange}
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
  )
}
