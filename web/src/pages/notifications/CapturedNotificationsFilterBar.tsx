import { Button, Card, Input, Select } from "antd"
import { SearchOutlined } from "@ant-design/icons"
import type {
  CapturedAppOption,
  CapturedNotificationStatus,
  NotificationTimeRange,
} from "@/core/api/types"
import { NotificationBatchActions } from "./NotificationBatchActions"
import {
  CAPTURED_STATUS_META,
  CAPTURED_STATUS_ORDER,
  TIME_RANGE_OPTIONS,
} from "./notificationHelpers"

interface CapturedNotificationsFilterBarProps {
  keywordInput: string
  timeRange: NotificationTimeRange
  statusFilter?: CapturedNotificationStatus
  packageName?: string
  apps: CapturedAppOption[]
  hasFilters: boolean
  matched: number
  total: number
  selectedCount: number
  deletingSelected: boolean
  clearingFiltered: boolean
  clearDisabled: boolean
  refreshing: boolean
  onKeywordInputChange: (val: string) => void
  onTimeRangeChange: (val: NotificationTimeRange) => void
  onStatusChange: (val?: CapturedNotificationStatus) => void
  onPackageNameChange: (val?: string) => void
  onResetFilters: () => void
  onDeleteSelected: () => void
  onClearFiltered: () => void
  onRefresh: () => void
}

/** 捕获通知列表顶部的筛选条件与批量操作卡片。 */
export function CapturedNotificationsFilterBar({
  keywordInput,
  timeRange,
  statusFilter,
  packageName,
  apps,
  hasFilters,
  matched,
  total,
  selectedCount,
  deletingSelected,
  clearingFiltered,
  clearDisabled,
  refreshing,
  onKeywordInputChange,
  onTimeRangeChange,
  onStatusChange,
  onPackageNameChange,
  onResetFilters,
  onDeleteSelected,
  onClearFiltered,
  onRefresh,
}: CapturedNotificationsFilterBarProps) {
  return (
    <Card size="small">
      <div className="flex flex-col gap-2.5 lg:flex-row lg:flex-wrap lg:items-center lg:justify-between">
        <div className="flex flex-wrap items-center gap-2">
          <Input
            allowClear
            prefix={<SearchOutlined />}
            placeholder="搜索应用 / 包名 / 标题 / 内容"
            value={keywordInput}
            onChange={(e) => onKeywordInputChange(e.target.value)}
            className="w-full sm:w-[250px]"
          />
          <Select<NotificationTimeRange>
            value={timeRange}
            onChange={onTimeRangeChange}
            className="min-w-[120px] flex-1 sm:w-[120px] sm:flex-none"
            options={TIME_RANGE_OPTIONS}
          />
          <Select<CapturedNotificationStatus>
            allowClear
            placeholder="处理状态"
            value={statusFilter}
            onChange={onStatusChange}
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
            onChange={onPackageNameChange}
            className="w-full sm:w-[220px]"
            options={apps.map((app) => ({
              label:
                app.appName && app.appName !== app.packageName
                  ? `${app.appName} (${app.packageName})`
                  : app.packageName,
              value: app.packageName,
            }))}
          />
          {hasFilters && (
            <Button size="small" type="link" onClick={onResetFilters}>
              重置筛选
            </Button>
          )}
        </div>

        <NotificationBatchActions
          entityLabel="捕获通知"
          matched={matched}
          total={total}
          hasFilters={hasFilters}
          selectedCount={selectedCount}
          deletingSelected={deletingSelected}
          clearingFiltered={clearingFiltered}
          clearDisabled={clearDisabled}
          refreshing={refreshing}
          onDeleteSelected={onDeleteSelected}
          onClearFiltered={onClearFiltered}
          onRefresh={onRefresh}
        />
      </div>
    </Card>
  )
}
